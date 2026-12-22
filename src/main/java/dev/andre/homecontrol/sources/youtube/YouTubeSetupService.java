package dev.andre.homecontrol.sources.youtube;

import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.security.LoginContext;
import dev.andre.homecontrol.security.LoginService;
import dev.andre.homecontrol.security.SecurityAudit;
import dev.andre.homecontrol.storage.JsonFileSourceSettings;
import dev.andre.homecontrol.storage.SecretStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;

import java.util.LinkedHashMap;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * Connects, checks and disconnects the Google account. Every change of YouTube's settings goes through
 * {@link #update}, but a new grant's: {@link YouTubeAuthorizationService} saves that, and the grant's refresh token,
 * under the same lock.
 */
public class YouTubeSetupService {

    private static final Logger log = LoggerFactory.getLogger(YouTubeSetupService.class);
    /** The Google account in the security log. */
    static final String SOURCE_NAME = "YouTube";

    private static final Pattern CLIENT_ID_PATTERN =
            Pattern.compile("^\\d{6,20}-[a-z0-9]{8,64}\\.apps\\.googleusercontent\\.com$", Pattern.CASE_INSENSITIVE);
    private static final int MAX_CLIENT_SECRET_LENGTH = 200;
    private static final Pattern PLAYLIST_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{2,64}");
    private static final int MAX_SELECTED_PLAYLISTS = 20;

    public record ConnectRequest(String clientId, String clientSecret, String loginPassword,
                                 String loginPasswordConfirmation) {
        @Override
        public String toString() {
            return "ConnectRequest[clientId=" + clientId + "]";
        }
    }

    private final SecretStore secrets;
    private final LoginService login;
    private final JsonFileSourceSettings sourceSettings;
    private final GoogleOAuthClient oauth;
    private final GoogleTokens tokens;
    private final YouTubeAuthorizationService authorization;
    /** Serializes connecting, signing in and disconnecting; not the authorization's monitor: status() never waits. */
    private final Object changes = new Object();
    private final ObjectProvider<YouTubeAccount> account;
    private final QuotaLedger ledger;
    private final ObjectProvider<YouTubeContentSource> source;
    private final ObjectProvider<YouTubePlaylists> playlists;
    private final ObjectProvider<DeviceQueries> devices;
    private final List<Runnable> disconnectListeners = new CopyOnWriteArrayList<>();

    // Eleven distinct collaborators, four resolved lazily (the account and content source beans depend on this one).
    @SuppressWarnings("java:S107")
    public YouTubeSetupService(SecretStore secrets, LoginService login, JsonFileSourceSettings sourceSettings,
                               GoogleOAuthClient oauth, GoogleTokens tokens, YouTubeAuthorizationService authorization,
                               ObjectProvider<YouTubeAccount> account, QuotaLedger ledger,
                               ObjectProvider<YouTubeContentSource> source, ObjectProvider<YouTubePlaylists> playlists,
                               ObjectProvider<DeviceQueries> devices) {
        this.secrets = secrets;
        this.login = login;
        this.sourceSettings = sourceSettings;
        this.oauth = oauth;
        this.tokens = tokens;
        this.authorization = authorization;
        this.account = account;
        this.ledger = ledger;
        this.source = source;
        this.playlists = playlists;
        this.devices = devices;
    }

    public YouTubeSettings settings() {
        return YouTubeSettings.read(sourceSettings);
    }

    /**
     * Runs {@code listener} after every disconnect, once the account is forgotten here and before Google is asked to
     * revoke it. A listener that fails is logged and keeps neither the others nor the revoke from running.
     */
    public void onDisconnected(Runnable listener) {
        disconnectListeners.add(listener);
    }

    /**
     * Applies {@code change} to the stored settings and saves the result, unless it changes nothing; returns the
     * settings as stored then. Every change of YouTube's settings is made this way, or under the same lock, the
     * settings file's own, which a new grant's write also takes ({@link YouTubeAuthorizationService}). So no change
     * writes back what another has just changed, such as a forgotten device's YouTube Cast switch. Nothing that calls
     * Google is done under it.
     */
    public YouTubeSettings update(UnaryOperator<YouTubeSettings> change) {
        synchronized (sourceSettings) {
            YouTubeSettings current = settings();
            YouTubeSettings next = change.apply(current);
            if (!next.equals(current)) {
                sourceSettings.put(YouTubeSettings.SOURCE_ID, next);
            }
            return next;
        }
    }

    /**
     * Applies {@code change} to the settings while the account is still connected; true when it did. Under the lock
     * of {@link #update}, which a disconnect takes to clear the account once its tokens are gone, so a lookup that ends
     * during a disconnect cannot write its account back.
     */
    public boolean saveIfConnected(UnaryOperator<YouTubeSettings> change) {
        synchronized (sourceSettings) {
            if (!connected()) {
                return false;
            }
            update(change);
            return true;
        }
    }

    public boolean hasClient() {
        return tokens.hasClient();
    }

    public boolean connected() {
        return tokens.hasClient() && tokens.hasRefreshToken();
    }

    public boolean revoked() {
        return tokens.revoked();
    }

    public YouTubeAuthorizationService.Status connect(ConnectRequest request, LoginContext context) {
        synchronized (changes) {
            saveClient(request, context);
            return authorization.start(context.clientAddress());
        }
    }

    /** {@code callback} is this server's sign-in callback as the browser reaches it. */
    public URI connectBrowser(ConnectRequest request, URI callback, LoginContext context) {
        YouTubeOAuthCallback.requireSupported(callback);
        synchronized (changes) {
            saveClient(request, context);
            return authorizeBrowser(callback, context);
        }
    }

    /** The sign-in is bound to this browser session, so only the browser that started it can complete it. */
    public URI authorizeBrowser(URI callback, LoginContext context) {
        YouTubeOAuthCallback.requireSupported(callback);
        synchronized (changes) {
            return authorization.startBrowser(callback, context.sessionKey(), context.clientAddress());
        }
    }

    /** A browser without a session gets a fresh key, which matches no sign-in it started, and is refused. */
    public YouTubeAuthorizationService.Status completeBrowser(LoginContext context, String state, String code, String error) {
        authorization.completeBrowser(context.sessionKey(), state, code, error);
        return authorization.status();
    }

    private void saveClient(ConnectRequest request, LoginContext context) {
        String clientId = request.clientId() == null ? "" : request.clientId().strip();
        if (!CLIENT_ID_PATTERN.matcher(clientId).matches()) {
            throw new YouTubeException(ContentSourceException.Kind.INVALID_INPUT,
                    "That does not look like an OAuth client ID (it ends in .apps.googleusercontent.com)");
        }
        String clientSecret = request.clientSecret() == null ? "" : request.clientSecret().strip();
        boolean hadSecret = secrets.secret(YouTubeSettings.CLIENT_SECRET).isPresent();
        if (clientSecret.isBlank() && !hadSecret) {
            throw new YouTubeException(ContentSourceException.Kind.INVALID_INPUT, "Enter the client secret");
        }
        if (clientSecret.length() > MAX_CLIENT_SECRET_LENGTH) {
            throw new YouTubeException(ContentSourceException.Kind.INVALID_INPUT, "That client secret is too long");
        }
        boolean clientIdChanged = !clientId.equals(secrets.secret(YouTubeSettings.CLIENT_ID).orElse(null));
        Map<String, String> values = new LinkedHashMap<>();
        values.put(YouTubeSettings.CLIENT_ID, clientId);
        if (!clientSecret.isBlank()) {
            values.put(YouTubeSettings.CLIENT_SECRET, clientSecret);
        }
        login.storeSecrets(values, request.loginPassword(), request.loginPasswordConfirmation(), context);
        authorization.cancel();
        if (clientIdChanged && secrets.secret(YouTubeSettings.REFRESH_TOKEN).isPresent()
                && secrets.names().size() > 1) {
            login.removeSecrets(List.of(YouTubeSettings.REFRESH_TOKEN));
            tokens.reset();
            SecurityAudit.sourceDisconnected(SOURCE_NAME, context.clientAddress());
        }
    }

    public YouTubeAuthorizationService.Status authorize(LoginContext context) {
        synchronized (changes) {
            return authorization.start(context.clientAddress());
        }
    }

    public YouTubeAuthorizationService.Status authorizationStatus() {
        return authorization.status();
    }

    public void cancel() {
        authorization.cancel();
    }

    public String check() {
        tokens.invalidate();
        YouTubeAccount youTubeAccount = account.getIfAvailable();
        if (youTubeAccount == null) {
            tokens.accessToken();
            return "Google accepted the saved authorization";
        }
        String title = youTubeAccount.refreshChannel();
        QuotaLedger.Usage usage = ledger.usage();
        return "Connected as " + title + ". " + usage.units() + " of " + usage.dailyUnits() + " quota units used today.";
    }

    public List<YouTubePlaylists.PlaylistSummary> loadPlaylists() {
        YouTubePlaylists p = playlists.getIfAvailable();
        return p == null ? List.of() : p.mine();
    }

    public void choosePlaylists(List<String> playlistIds) {
        List<String> ids = playlistIds == null ? List.of() : playlistIds;
        if (ids.size() > MAX_SELECTED_PLAYLISTS) {
            throw new YouTubeException(ContentSourceException.Kind.INVALID_INPUT, "Choose at most " + MAX_SELECTED_PLAYLISTS + " playlists");
        }
        YouTubePlaylists p = playlists.getIfAvailable();
        Map<String, String> chosen = new LinkedHashMap<>();
        for (String id : ids) {
            if (id == null || !PLAYLIST_ID_PATTERN.matcher(id).matches()) {
                throw new YouTubeException(ContentSourceException.Kind.INVALID_INPUT, "Load your playlists again, then choose");
            }
            Optional<YouTubePlaylists.PlaylistSummary> loaded = p == null ? Optional.empty() : p.loaded(id);
            if (loaded.isEmpty()) {
                throw new YouTubeException(ContentSourceException.Kind.INVALID_INPUT, "Load your playlists again, then choose");
            }
            chosen.put(id, loaded.get().title());
        }
        choose(YouTubeAuthorizationService.Choice.PLAYLISTS, current -> current.withPlaylists(chosen));
    }

    public void setWatchLater(boolean enabled) {
        choose(YouTubeAuthorizationService.Choice.WATCH_LATER, current -> current.withWatchLater(enabled));
    }

    /**
     * Saves a choice of rails and tells the authorization, both under the lock of {@link #update}, so that a grant
     * that brings back the same channel's earlier choices keeps this one, also when it changes nothing stored.
     */
    private void choose(YouTubeAuthorizationService.Choice choice, UnaryOperator<YouTubeSettings> change) {
        synchronized (sourceSettings) {
            update(change);
            authorization.chosen(choice);
        }
    }

    /**
     * Switches best-effort YouTube Cast on or off for one device and returns its name (the id when it
     * is gone). Only registered Cast receivers can be switched on; switching off never checks, so a
     * forgotten device's entry can always be removed.
     */
    public String setLounge(String deviceId, boolean enabled) {
        if (deviceId == null || deviceId.isBlank()) {
            throw new YouTubeException(ContentSourceException.Kind.INVALID_INPUT, "Choose a device");
        }
        DeviceQueries registered = devices.getIfAvailable();
        Optional<Device> device = registered == null ? Optional.empty() : registered.device(deviceId);
        if (enabled) {
            if (device.isEmpty()) {
                throw new YouTubeException(ContentSourceException.Kind.INVALID_INPUT, "No device with id " + deviceId);
            }
            if (!registered.capabilities(deviceId).contains(Capability.CAST_RECEIVER)) {
                throw new YouTubeException(ContentSourceException.Kind.INVALID_INPUT, "Only Cast devices can use YouTube Cast");
            }
        }
        update(current -> current.withLoungeDevice(deviceId, enabled));
        return device.map(Device::name).orElse(deviceId);
    }

    /**
     * Switches YouTube Cast off for a device that was forgotten, so that a device added again under its id does not
     * find it on. Writes nothing when it was off. Through {@link #update}, so no other change of the settings, nor a
     * new grant, writes the switch back, and a connect or disconnect that waits for Google does not hold it up.
     */
    public void forgetDevice(String deviceId) {
        update(current -> current.withLoungeDevice(deviceId, false));
    }

    /** True when an account was signed in, and not only an OAuth client saved. */
    public boolean disconnect() {
        synchronized (changes) {
            boolean connected = connected();
            disconnectAccount();
            return connected;
        }
    }

    /**
     * Forgets the account here first, so a sign-in started meanwhile finds no client and a grant in flight is dropped;
     * then asks Google to revoke the token, which may take its time.
     */
    private void disconnectAccount() {
        authorization.cancel();
        Optional<String> refreshToken = secrets.secret(YouTubeSettings.REFRESH_TOKEN);
        login.removeSecrets(List.of(YouTubeSettings.CLIENT_ID, YouTubeSettings.CLIENT_SECRET, YouTubeSettings.REFRESH_TOKEN));
        update(YouTubeSettings::withoutAccount);
        tokens.reset();
        YouTubeContentSource contentSource = source.getIfAvailable();
        if (contentSource != null) {
            contentSource.forgetAccount();
        }
        for (Runnable listener : disconnectListeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                log.warn("YouTube post-disconnect step failed: {}", e.getMessage());
            }
        }
        refreshToken.ifPresent(token -> {
            try {
                oauth.revoke(token);
            } catch (YouTubeException e) {
                // Disconnected here all the same; the grant stays valid at Google until it is removed there.
                log.warn("Google did not revoke the YouTube authorization ({}); remove it in the Google account's"
                        + " third-party access settings", e.getMessage());
            }
        });
    }
}
