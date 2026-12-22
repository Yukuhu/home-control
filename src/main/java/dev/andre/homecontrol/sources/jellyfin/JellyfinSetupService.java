package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.security.LoginContext;
import dev.andre.homecontrol.security.LoginService;
import dev.andre.homecontrol.storage.JsonFileSourceSettings;
import dev.andre.homecontrol.storage.SecretStore;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Connects, checks and disconnects the Jellyfin server; the only writer of its settings and token. The writes that a
 * link could undo, or that could undo a link, share the settings' lock: a connect's save, a disconnect's removal, a
 * player choice, {@link #link}, {@link #linkOwn} and {@link #forgetDevice}. No call to Jellyfin is made under it.
 */
public class JellyfinSetupService {

    public record ConnectRequest(String serverUrl, String deviceServerUrl, JellyfinSettings.AuthMode mode,
                                 String userName, String password, String apiKey,
                                 String loginPassword, String loginPasswordConfirmation) {
        @Override
        public String toString() {
            return "ConnectRequest[serverUrl=" + serverUrl + ", mode=" + mode + ", userName=" + userName + "]";
        }
    }

    private final JellyfinClient client;
    private final JsonFileSourceSettings sources;
    private final SecretStore secrets;
    private final LoginService login;
    private final List<Runnable> changeListeners = new CopyOnWriteArrayList<>();

    public JellyfinSetupService(JellyfinClient client, JsonFileSourceSettings sources, SecretStore secrets, LoginService login) {
        this.client = client;
        this.sources = sources;
        this.secrets = secrets;
        this.login = login;
    }

    public Optional<JellyfinSettings> settings() {
        return sources.get(JellyfinSettings.SOURCE_ID, JellyfinSettings.class, JellyfinSettings::fromVersionOne);
    }

    public Optional<JellyfinConnection> connection() {
        return settings().flatMap(settings -> secrets.secret(JellyfinSettings.TOKEN_SECRET)
                .map(token -> new JellyfinConnection(settings.serverUrl(), token, settings.deviceId(), settings.userId())));
    }

    /**
     * Runs {@code listener} after every connect and disconnect: the account, or the server, may be another now.
     * Running the returned {@link Runnable} removes the listener again.
     */
    public Runnable onChanged(Runnable listener) {
        changeListeners.add(listener);
        return () -> changeListeners.remove(listener);
    }

    public JellyfinSettings connect(ConnectRequest request, LoginContext context) {
        JellyfinSettings.AuthMode mode = request.mode() == null ? JellyfinSettings.AuthMode.PASSWORD : request.mode();
        // The login gate comes first, so a rejected request never touches Jellyfin and never learns whether its
        // other fields would have been valid.
        login.permitSecrets(context, request.loginPassword(), request.loginPasswordConfirmation());
        URI server = JellyfinClient.normalizeServerUrl(request.serverUrl());
        URI deviceServer = request.deviceServerUrl() == null || request.deviceServerUrl().isBlank()
                ? server : JellyfinClient.normalizeServerUrl(request.deviceServerUrl());
        if (request.userName() == null || request.userName().isBlank()) {
            throw new JellyfinException(ContentSourceException.Kind.INVALID_INPUT, "Enter the Jellyfin user name");
        }
        Optional<JellyfinSettings> previous = settings();
        Optional<String> previousToken = secrets.secret(JellyfinSettings.TOKEN_SECRET);
        String deviceId = previous.map(JellyfinSettings::deviceId)
                .orElseGet(() -> UUID.randomUUID().toString().replace("-", ""));

        JsonNode info = client.publicInfo(server);
        Grant grant = grant(mode, request, server, deviceId);
        String token = grant.token();
        JsonNode user = grant.user();
        if (token.isBlank() || user.path("Id").asString("").isBlank()) {
            throw new JellyfinException(ContentSourceException.Kind.BAD_RESPONSE, "Jellyfin did not return a usable login");
        }
        String receiver = user.path("Configuration").path("CastReceiverId").asString("");
        String userId = user.path("Id").asString("");
        try {
            login.storeSecrets(Map.of(JellyfinSettings.TOKEN_SECRET, token), request.loginPassword(),
                    request.loginPasswordConfirmation(), context);
        } catch (RuntimeException e) {
            if (mode == JellyfinSettings.AuthMode.PASSWORD) {
                revokeQuietly(new JellyfinConnection(server, token, deviceId, userId));
            }
            throw e;
        }
        JellyfinSettings next;
        synchronized (this) {
            // Read again under the settings' lock: a link made while Jellyfin was asked is kept.
            Optional<JellyfinSettings> current = settings();
            next = new JellyfinSettings(server, deviceServer, info.path("Id").asString(""),
                    info.path("ServerName").asString(""), info.path("Version").asString(""), userId,
                    user.path("Name").asString(request.userName().strip()), mode, deviceId,
                    receiver.isBlank() ? JellyfinSettings.DEFAULT_CAST_RECEIVER_ID : receiver,
                    current.map(JellyfinSettings::sessionLinks).orElse(Map.of()),
                    current.map(JellyfinSettings::players).orElse(Map.of()));
            sources.put(JellyfinSettings.SOURCE_ID, next);
        }
        previous.filter(old -> old.authMode() == JellyfinSettings.AuthMode.PASSWORD)
                .ifPresent(old -> previousToken.filter(oldToken -> !oldToken.equals(token))
                        .ifPresent(oldToken -> revokeQuietly(new JellyfinConnection(old.serverUrl(), oldToken, old.deviceId(), old.userId()))));
        changeListeners.forEach(Runnable::run);
        return next;
    }

    /** What Jellyfin granted: an access token and the user it belongs to. */
    private record Grant(String token, JsonNode user) {
    }

    /** A password login for the named user, or an API key checked by finding that user with it. */
    private Grant grant(JellyfinSettings.AuthMode mode, ConnectRequest request, URI server, String deviceId) {
        if (mode == JellyfinSettings.AuthMode.PASSWORD) {
            JsonNode authenticated = client.authenticateByName(server, deviceId, request.userName().strip(),
                    request.password() == null ? "" : request.password());
            return new Grant(authenticated.path("AccessToken").asString(""), authenticated.path("User"));
        }
        if (request.apiKey() == null || request.apiKey().isBlank()) {
            throw new JellyfinException(ContentSourceException.Kind.INVALID_INPUT, "Enter the Jellyfin API key");
        }
        String token = request.apiKey().strip();
        JsonNode user = findUser(client.get(new JellyfinConnection(server, token, deviceId, null), "/Users", Map.of()),
                request.userName().strip());
        return new Grant(token, user);
    }

    /** Session links and other non-secret changes. */
    public void save(JellyfinSettings settings) {
        sources.put(JellyfinSettings.SOURCE_ID, settings);
    }

    /** Saves which player a device uses for Jellyfin, under the settings' lock: a link made meanwhile is kept. */
    public synchronized void choosePlayer(String deviceId, JellyfinSettings.Player player) {
        JellyfinSettings settings = settings().orElseThrow(() ->
                new IllegalArgumentException("Connect Jellyfin before choosing a player"));
        save(settings.withPlayer(deviceId, player));
    }

    /** Pins a Jellyfin app (by its DeviceId) to one device; a blank device id unlinks it. */
    public synchronized void link(String jellyfinDeviceId, String deviceId) {
        JellyfinSettings settings = settings().orElseThrow(JellyfinException::notConnected);
        for (Map.Entry<String, String> entry : settings.sessionLinks().entrySet()) {
            if (entry.getValue().equals(jellyfinDeviceId)) {
                settings = settings.withSessionLink(entry.getKey(), null);
            }
        }
        if (deviceId != null && !deviceId.isBlank()) {
            settings = settings.withSessionLink(deviceId, jellyfinDeviceId);
        }
        save(settings);
    }

    /** What {@link #linkOwn} did: whether it wrote anything, and the device that lost the app, if another had it. */
    public record LinkChange(boolean changed, String movedFrom) {
    }

    /**
     * Makes a Jellyfin app the one of a device, as {@link #link} does, and says what moved; empty, with nothing
     * written, when the app is signed in as another user than Home Control. Nothing is written either when the
     * device already has this link. The read, both checks and the write happen under the settings' lock, so the user
     * is judged by the settings the link goes into: a connect as another user cannot come between them.
     */
    public synchronized Optional<LinkChange> linkOwn(String jellyfinDeviceId, String deviceId, String userId) {
        JellyfinSettings settings = settings().orElseThrow(JellyfinException::notConnected);
        if (!settings.isUser(userId)) {
            return Optional.empty();
        }
        if (jellyfinDeviceId.equals(settings.sessionLinks().get(deviceId))) {
            return Optional.of(new LinkChange(false, null));
        }
        String movedFrom = null;
        for (Map.Entry<String, String> entry : settings.sessionLinks().entrySet()) {
            if (entry.getValue().equals(jellyfinDeviceId)) {
                movedFrom = entry.getKey();
                settings = settings.withSessionLink(movedFrom, null);
            }
        }
        save(settings.withSessionLink(deviceId, jellyfinDeviceId));
        return Optional.of(new LinkChange(true, movedFrom));
    }

    /**
     * Removes the link and the player choice of a device that was forgotten, under the settings' lock: a link made
     * meanwhile for another device is kept. Writes nothing when Jellyfin is not connected, as a disconnect removed
     * every link and player choice, or when the device has neither. The sign-in of the device's own Jellyfin app is
     * Jellyfin's, and stays.
     */
    public synchronized void forgetDevice(String deviceId) {
        Optional<JellyfinSettings> current = settings();
        if (current.isEmpty() || (!current.get().sessionLinks().containsKey(deviceId)
                && !current.get().players().containsKey(deviceId))) {
            return;
        }
        save(current.get().withSessionLink(deviceId, null).withPlayer(deviceId, JellyfinSettings.Player.JELLYFIN));
    }

    public String check() {
        JellyfinSettings settings = settings().orElseThrow(JellyfinException::notConnected);
        JellyfinConnection connection = connection().orElseThrow(() ->
                new JellyfinException(ContentSourceException.Kind.UNAUTHORIZED, "The Jellyfin token is missing; reconnect Jellyfin"));
        JsonNode info = client.publicInfo(settings.serverUrl());
        JsonNode user = client.get(connection, "/Users/" + JellyfinClient.id(settings.userId()), Map.of());
        return "Connected to " + info.path("ServerName").asString("Jellyfin") + " (Jellyfin "
                + info.path("Version").asString("?") + ") as " + user.path("Name").asString(settings.userName());
    }

    /** True when there was a connection to end: for one of two at once, as Jellyfin's answer can take a while. */
    public boolean disconnect() {
        settings().filter(s -> s.authMode() == JellyfinSettings.AuthMode.PASSWORD)
                .flatMap(ignored -> connection())
                .ifPresent(this::revokeQuietly);
        boolean connected;
        synchronized (this) {
            connected = settings().isPresent();
            sources.remove(JellyfinSettings.SOURCE_ID); // under the settings' lock: no link writes them back
        }
        login.removeSecrets(List.of(JellyfinSettings.TOKEN_SECRET));
        changeListeners.forEach(Runnable::run);
        return connected;
    }

    private static JsonNode findUser(JsonNode users, String name) {
        for (JsonNode user : users) {
            if (user.path("Name").asString("").equalsIgnoreCase(name)) {
                return user;
            }
        }
        throw new JellyfinException(ContentSourceException.Kind.UNAUTHORIZED, "No Jellyfin user named '" + name + "'");
    }

    private void revokeQuietly(JellyfinConnection connection) {
        try {
            client.post(connection, "/Sessions/Logout", Map.of(), null);
        } catch (JellyfinException _) {
            // best effort: the token stays valid on the server until an admin removes the device
        }
    }
}
