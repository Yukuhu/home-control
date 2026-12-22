package dev.andre.homecontrol.sources.youtube;

import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.security.SecurityAudit;
import dev.andre.homecontrol.storage.JsonFileSourceSettings;
import dev.andre.homecontrol.storage.SecretStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Base64;
import java.util.EnumMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * One pending authorization at a time; device codes and browser PKCE verifiers stay in memory. The monitor guards that
 * state alone: calls to Google and the hooks run outside it, so {@link #status()}, which every setup render asks,
 * never waits for them. A grant is kept only while no start, sign-in or cancel came after the request it answers
 * ({@code generation}).
 */
public class YouTubeAuthorizationService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(YouTubeAuthorizationService.class);
    private static final Duration SLOW_DOWN_STEP = Duration.ofSeconds(5);

    public enum State { IDLE, PENDING, BROWSER_PENDING, CONNECTED, DENIED, EXPIRED, FAILED }

    private record BrowserRequest(String sessionId, String state, String verifier, URI redirectUri, Instant expiresAt) {
        @Override public String toString() { return "BrowserRequest[expiresAt=" + expiresAt + "]"; }
    }

    public record Status(State state, String userCode, URI verificationUrl, Instant expiresAt, String message) {
        static Status of(State state, String message) {
            return new Status(state, null, null, null, message);
        }
    }

    /** A choice of rails the household saves on Setup, which signing in to the same channel again brings back. */
    enum Choice { WATCH_LATER, PLAYLISTS }

    private final GoogleOAuthClient oauth;
    private final SecretStore secrets;
    private final GoogleTokens tokens;
    private final JsonFileSourceSettings settings;
    private final Clock clock;
    private final List<Runnable> connectedListeners = new CopyOnWriteArrayList<>();
    private final List<Runnable> restoredListeners = new CopyOnWriteArrayList<>();
    /** How often Setup saved each {@link Choice}; read and counted only under the settings' lock. */
    private final Map<Choice, Long> choices = new EnumMap<>(Choice.class);
    private final ScheduledExecutorService scheduler;

    private GoogleOAuthClient.DeviceCode pending;
    private BrowserRequest browser;
    private final SecureRandom random = new SecureRandom();
    private Duration interval;
    private Instant nextPollAt;
    private Status status = Status.of(State.IDLE, null);
    private long generation;
    /** Who asked for the sign-in of this generation: a device code is granted later, with no request to tell. */
    private String startedFrom;

    public YouTubeAuthorizationService(GoogleOAuthClient oauth, SecretStore secrets, GoogleTokens tokens,
                                       JsonFileSourceSettings settings, Clock clock, boolean backgroundPolling) {
        this.oauth = oauth;
        this.secrets = secrets;
        this.tokens = tokens;
        this.settings = settings;
        this.clock = clock;
        if (backgroundPolling) {
            scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                    .name("youtube-authorization").daemon(true).factory());
            scheduler.scheduleWithFixedDelay(this::tick, 1, 1, TimeUnit.SECONDS);
        } else {
            scheduler = null;
        }
    }

    public void onConnected(Runnable listener) {
        connectedListeners.add(listener);
    }

    /**
     * Runs {@code listener} after a grant brought back Watch Later or playlist choices: signing in to the channel
     * signed in before. Those choices are saved after the connect hooks, which list the account's rails at once.
     */
    public void onChoicesRestored(Runnable listener) {
        restoredListeners.add(listener);
    }

    /**
     * Setup saved {@code choice}: a grant whose channel lookup runs keeps it rather than bring back the earlier one.
     * Called with the settings' lock held since before the choice was written, so that a grant sees the choice and
     * this count together or neither of them.
     */
    void chosen(Choice choice) {
        synchronized (settings) {
            choices.merge(choice, 1L, Long::sum);
        }
    }

    /** {@code clientAddress} is where the request came from, for the security log's line once Google grants access. */
    public Status start(String clientAddress) {
        String clientId = secrets.secret(YouTubeSettings.CLIENT_ID).orElse(null);
        if (clientId == null || secrets.secret(YouTubeSettings.CLIENT_SECRET).isEmpty()) {
            throw new YouTubeException(ContentSourceException.Kind.NOT_CONFIGURED, "Save the OAuth client ID and secret first");
        }
        long requested;
        synchronized (this) {
            // The sign-in this one replaces ends now, not once Google answers: its code can no longer be granted.
            requested = ++generation;
            startedFrom = clientAddress;
            pending = null;
            browser = null;
            status = Status.of(State.IDLE, null);
        }
        GoogleOAuthClient.DeviceCode code = oauth.requestDeviceCode(clientId);
        synchronized (this) {
            if (generation != requested) {
                return status; // cancelled, or another sign-in started, while Google answered
            }
            pending = code;
            interval = code.interval();
            nextPollAt = clock.instant().plus(interval);
            status = new Status(State.PENDING, code.userCode(), code.verificationUrl(), code.expiresAt(), null);
            return status;
        }
    }

    public synchronized Status status() {
        if (browser != null && !clock.instant().isBefore(browser.expiresAt())) {
            finish(State.EXPIRED, "Sign-in expired. Start again.");
        }
        return status;
    }

    /** See {@link #start} for {@code clientAddress}. */
    public synchronized URI startBrowser(URI redirectUri, String sessionId, String clientAddress) {
        String clientId = secrets.secret(YouTubeSettings.CLIENT_ID).orElse(null);
        if (clientId == null || secrets.secret(YouTubeSettings.CLIENT_SECRET).isEmpty()) {
            throw new YouTubeException(ContentSourceException.Kind.NOT_CONFIGURED, "Save the OAuth client ID and secret first");
        }
        String state = randomToken();
        String verifier = randomToken();
        generation++;
        startedFrom = clientAddress;
        browser = new BrowserRequest(sessionId, state, verifier, redirectUri, clock.instant().plusSeconds(600));
        pending = null;
        status = Status.of(State.BROWSER_PENDING, "Complete sign-in on Google, or start again below.");
        try {
            String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
                    MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII)));
            return oauth.authorizationUrl(clientId, redirectUri, state, challenge);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    public void completeBrowser(String sessionId, String state, String code, String error) {
        BrowserRequest request;
        long current;
        String clientId;
        String clientSecret;
        synchronized (this) {
            request = browser;
            if (request == null || sessionId == null || !request.sessionId().equals(sessionId) || state == null
                    || !MessageDigest.isEqual(request.state().getBytes(StandardCharsets.UTF_8),
                            state.getBytes(StandardCharsets.UTF_8))) {
                throw new YouTubeException(ContentSourceException.Kind.INVALID_INPUT,
                        "This sign-in request is no longer valid. Start again from Setup in the same browser.");
            }
            browser = null; // single use, including failed exchanges and denied consent
            if (!clock.instant().isBefore(request.expiresAt())) {
                finish(State.EXPIRED, "Sign-in expired. Start again.");
                return;
            }
            if (error != null) {
                finish("access_denied".equals(error) ? State.DENIED : State.FAILED,
                        "access_denied".equals(error) ? "Access was denied on the Google page. Start again to retry."
                                : "Google could not complete sign-in. Check your OAuth client settings and try again.");
                return;
            }
            if (code == null || code.isBlank() || code.length() > 4096) {
                finish(State.FAILED, "Google did not return an authorization code. Start again.");
                return;
            }
            current = generation;
            clientId = secrets.secret(YouTubeSettings.CLIENT_ID).orElse(null);
            clientSecret = secrets.secret(YouTubeSettings.CLIENT_SECRET).orElse(null);
            if (clientId == null || clientSecret == null) {
                finish(State.FAILED, "The OAuth client was removed meanwhile. Save it again and start again.");
                return;
            }
        }
        GoogleOAuthClient.TokenPoll.Granted granted;
        try {
            granted = oauth.exchangeCode(clientId, clientSecret, code, request.redirectUri(), request.verifier());
        } catch (YouTubeException e) {
            synchronized (this) {
                if (generation == current) {
                    finish(State.FAILED, e.getMessage());
                }
            }
            return;
        }
        storeGrant(current, granted.accessToken(), granted.refreshToken());
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public synchronized void cancel() {
        generation++;
        pending = null;
        browser = null;
        status = Status.of(State.IDLE, null);
    }

    /**
     * Trouble on the way to Google, or all of Home Control's connections to it in use: the code stays valid, so the
     * next poll may well succeed. The status line for that, or empty when the failure ends the authorization.
     */
    private static Optional<String> stillTrying(ContentSourceException.Kind kind) {
        return switch (kind) {
            case UNREACHABLE, SERVER_ERROR -> Optional.of("Could not reach Google; still trying");
            case RATE_LIMITED -> Optional.of("Home Control is busy talking to Google; still trying");
            default -> Optional.empty();
        };
    }

    /** One poll if one is due. Returns true while the authorization is still pending. */
    public boolean pollOnce() {
        GoogleOAuthClient.DeviceCode code;
        synchronized (this) {
            if (pending == null) {
                return false;
            }
            Instant now = clock.instant();
            if (!now.isBefore(pending.expiresAt())) {
                return finish(State.EXPIRED, "The code expired before it was entered. Start again.");
            }
            if (now.isBefore(nextPollAt)) {
                return true;
            }
            code = pending;
        }
        String clientId = secrets.secret(YouTubeSettings.CLIENT_ID).orElse("");
        String clientSecret = secrets.secret(YouTubeSettings.CLIENT_SECRET).orElse("");
        GoogleOAuthClient.TokenPoll result;
        try {
            result = oauth.poll(clientId, clientSecret, code.deviceCode());
        } catch (YouTubeException e) {
            synchronized (this) {
                if (pending != code) {
                    return pending != null;
                }
                Optional<String> stillTrying = stillTrying(e.kind());
                if (stillTrying.isPresent()) {
                    nextPollAt = clock.instant().plus(interval);
                    status = new Status(State.PENDING, code.userCode(), code.verificationUrl(), code.expiresAt(),
                            stillTrying.get());
                    return true;
                }
                return finish(State.FAILED, e.getMessage());
            }
        }
        GoogleOAuthClient.TokenPoll.Granted granted;
        long current;
        synchronized (this) {
            if (pending != code) {
                return pending != null; // cancelled or restarted meanwhile
            }
            switch (result) {
                case GoogleOAuthClient.TokenPoll.Pending _ -> {
                    nextPollAt = clock.instant().plus(interval);
                    return true;
                }
                case GoogleOAuthClient.TokenPoll.SlowDown _ -> {
                    interval = interval.plus(SLOW_DOWN_STEP);
                    nextPollAt = clock.instant().plus(interval);
                    return true;
                }
                case GoogleOAuthClient.TokenPoll.Denied _ -> {
                    return finish(State.DENIED, "Access was denied on the Google page. Start again to retry.");
                }
                case GoogleOAuthClient.TokenPoll.Expired _ -> {
                    return finish(State.EXPIRED, "The code expired before it was entered. Start again.");
                }
                case GoogleOAuthClient.TokenPoll.Failed(var error) -> {
                    return finish(State.FAILED, "Google refused the authorization (" + error + ")");
                }
                case GoogleOAuthClient.TokenPoll.Granted grant -> {
                    pending = null; // used up: no later tick polls it again
                    granted = grant;
                    current = generation;
                }
            }
        }
        storeGrant(current, granted.accessToken(), granted.refreshToken());
        return false;
    }

    /**
     * Keeps the grant unless {@code expected} is no longer the current generation. The hooks run outside the monitor;
     * the status says CONNECTED only after the connect hooks, so the page that reloads on that shows the channel. Each
     * read and write of the settings holds their lock, as {@link YouTubeSetupService#update} does, so YouTube Cast
     * switches and the Lounge remote id saved meanwhile, such as a forgotten device's switch, are kept. When Google
     * names the channel signed in before, its Watch Later and playlist choices come back, each unless Setup saved one
     * of its kind during the channel lookup ({@link #chosen}), and the restore hooks run.
     */
    private void storeGrant(long expected, GoogleOAuthClient.AccessToken accessToken, String refreshToken) {
        YouTubeSettings previous;
        Map<Choice, Long> chosenBefore;
        synchronized (this) {
            if (generation != expected) {
                return; // cancelled, restarted or disconnected while Google answered: the grant is not kept
            }
            try {
                secrets.putSecrets(Map.of(YouTubeSettings.REFRESH_TOKEN, refreshToken));
                tokens.reset();
                tokens.prime(accessToken);
                synchronized (settings) {
                    previous = YouTubeSettings.read(settings);
                    chosenBefore = Map.copyOf(choices);
                    settings.put(YouTubeSettings.SOURCE_ID,
                            previous.withoutAccount().withConnection(clock.instant(), null, null));
                }
            } catch (RuntimeException e) {
                log.warn("Could not keep the YouTube authorization: {}", e.getMessage());
                finish(State.FAILED, "Home Control could not keep the authorization: " + e.getMessage());
                return;
            }
            SecurityAudit.sourceConnected(YouTubeSetupService.SOURCE_NAME, startedFrom);
        }
        tell(connectedListeners, "post-connect");
        // Restore rail choices only after Google confirms this is still the same channel.
        // Failed channel lookups leave an empty library instead of showing another account's data.
        boolean restored = false;
        synchronized (this) {
            if (generation != expected) {
                return;
            }
            synchronized (settings) {
                YouTubeSettings resolved = YouTubeSettings.read(settings);
                if (previous.channelId() != null && previous.channelId().equals(resolved.channelId())) {
                    YouTubeSettings restoring = resolved;
                    if (notChosenSince(chosenBefore, Choice.WATCH_LATER)) {
                        restoring = restoring.withWatchLater(previous.watchLater());
                    }
                    if (notChosenSince(chosenBefore, Choice.PLAYLISTS)) {
                        restoring = restoring.withPlaylists(previous.playlists());
                    }
                    if (!restoring.equals(resolved)) {
                        settings.put(YouTubeSettings.SOURCE_ID, restoring);
                        restored = true;
                    }
                }
            }
            finish(State.CONNECTED, "YouTube connected");
        }
        if (restored) {
            tell(restoredListeners, "post-restore");
        }
    }

    /** Whether Setup saved no {@code choice} since {@code before}; under the settings' lock. */
    private boolean notChosenSince(Map<Choice, Long> before, Choice choice) {
        return Objects.equals(choices.get(choice), before.get(choice));
    }

    private static void tell(List<Runnable> listeners, String step) {
        for (Runnable listener : listeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                log.warn("YouTube {} step failed: {}", step, e.getMessage());
            }
        }
    }

    private boolean finish(State state, String message) {
        pending = null;
        browser = null;
        status = Status.of(state, message);
        return false;
    }

    private void tick() {
        try {
            pollOnce();
        } catch (RuntimeException e) {
            log.warn("YouTube authorization poll failed: {}", e.getMessage());
        }
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }
}
