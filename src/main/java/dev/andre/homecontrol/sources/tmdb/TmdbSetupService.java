package dev.andre.homecontrol.sources.tmdb;

import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.security.LoginContext;
import dev.andre.homecontrol.security.LoginService;
import dev.andre.homecontrol.storage.JsonFileSourceSettings;
import dev.andre.homecontrol.storage.SecretStore;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;

/** Connects, checks and disconnects TMDB; the only writer of its settings and credential. */
public class TmdbSetupService {

    public record ConnectRequest(String credential, String loginPassword, String loginPasswordConfirmation) {
        @Override
        public String toString() {
            return "ConnectRequest[redacted]";
        }
    }

    private final TmdbClient client;
    private final JsonFileSourceSettings sources;
    private final SecretStore secrets;
    private final LoginService login;
    private final Clock clock;
    private final List<Runnable> changeListeners = new CopyOnWriteArrayList<>();

    public TmdbSetupService(TmdbClient client, JsonFileSourceSettings sources, SecretStore secrets,
                            LoginService login, Clock clock) {
        this.client = client;
        this.sources = sources;
        this.secrets = secrets;
        this.login = login;
        this.clock = clock;
    }

    /** Runs {@code listener} after every connect and disconnect: TMDB answers another key now, or none. */
    public void onChanged(Runnable listener) {
        changeListeners.add(listener);
    }

    public Optional<TmdbSettings> settings() {
        return sources.get(TmdbSettings.SOURCE_ID, TmdbSettings.class, TmdbSettings::fromVersionOne);
    }

    public Optional<TmdbCredential> credential() {
        if (settings().isEmpty()) {
            return Optional.empty();
        }
        return secrets.secret(TmdbSettings.CREDENTIAL_SECRET).flatMap(value -> {
            try {
                return Optional.of(TmdbCredential.parse(value));
            } catch (IllegalArgumentException _) {
                return Optional.empty();
            }
        });
    }

    public TmdbSettings connect(ConnectRequest request, LoginContext context) {
        TmdbCredential credential;
        try {
            credential = TmdbCredential.parse(request.credential());
        } catch (IllegalArgumentException e) {
            throw new TmdbException(ContentSourceException.Kind.INVALID_INPUT, e.getMessage());
        }
        login.permitSecrets(context, request.loginPassword(), request.loginPasswordConfirmation());
        validate(credential);
        login.storeSecrets(Map.of(TmdbSettings.CREDENTIAL_SECRET, credential.value()),
                request.loginPassword(), request.loginPasswordConfirmation(), context);
        TmdbSettings settings = new TmdbSettings(credential.kind(), clock.instant());
        sources.put(TmdbSettings.SOURCE_ID, settings);
        changeListeners.forEach(Runnable::run);
        return settings;
    }

    public String check() {
        TmdbCredential credential = credential().orElseThrow(() ->
                new TmdbException(ContentSourceException.Kind.INVALID_INPUT, "TMDB is not connected"));
        validate(credential);
        return "TMDB accepted the " + credential.describe();
    }

    /** True when there was a connection to end: for one of two at once. */
    public boolean disconnect() {
        login.removeSecrets(List.of(TmdbSettings.CREDENTIAL_SECRET));
        boolean ended = sources.remove(TmdbSettings.SOURCE_ID);
        changeListeners.forEach(Runnable::run);
        return ended;
    }

    private void validate(TmdbCredential credential) {
        var response = client.get(credential, "/authentication", Map.of());
        if (!response.path("success").asBoolean(false)) {
            throw new TmdbException(ContentSourceException.Kind.UNAUTHORIZED, "TMDB rejected the API key or read access token");
        }
    }
}
