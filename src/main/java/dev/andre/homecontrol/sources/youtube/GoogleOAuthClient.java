package dev.andre.homecontrol.sources.youtube;

import dev.andre.homecontrol.core.content.ContentSourceException;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Google's OAuth 2.0 device and browser authorization grants. */
public class GoogleOAuthClient {

    private static final String CLIENT_ID = "client_id";
    private static final String SCOPE_PARAMETER = "scope";
    private static final String TOKEN_PATH = "/token";
    /** OAuth form field name; the credential itself is supplied by the caller. */
    private static final String CLIENT_CREDENTIAL_PARAMETER = "client_secret";
    private static final String GRANT_TYPE = "grant_type";
    private static final String REFRESH_TOKEN = "refresh_token";

    public static final String SCOPE = "https://www.googleapis.com/auth/youtube.readonly";
    public static final String DEVICE_GRANT = "urn:ietf:params:oauth:grant-type:device_code";
    static final URI DEFAULT_VERIFICATION_URL = URI.create("https://www.google.com/device");
    private static final Set<String> VERIFICATION_HOSTS = Set.of("google.com", "www.google.com");
    /** Google may ask for a shorter interval than this; polling faster than once a second earns slow_down answers. */
    static final Duration MINIMUM_POLL_INTERVAL = Duration.ofSeconds(1);
    /** The shape of OAuth's error codes (RFC 6749, RFC 8628, Google's): too narrow to quote a secret, code or token. */
    private static final Pattern ERROR_CODE = Pattern.compile("[a-z_]{1,64}");

    public record DeviceCode(String deviceCode, String userCode, URI verificationUrl, Instant expiresAt, Duration interval) {
        @Override
        public String toString() {
            return "DeviceCode[userCode=" + userCode + ", expiresAt=" + expiresAt + ", interval=" + interval + "]";
        }
    }

    public record AccessToken(String value, Instant expiresAt) {
        @Override
        public String toString() {
            return "AccessToken[expiresAt=" + expiresAt + "]";
        }
    }

    public sealed interface TokenPoll {
        record Granted(AccessToken accessToken, String refreshToken) implements TokenPoll {
            @Override
            public String toString() {
                return "Granted[" + accessToken + "]";
            }
        }

        record Pending() implements TokenPoll {
        }

        record SlowDown() implements TokenPoll {
        }

        record Denied() implements TokenPoll {
        }

        record Expired() implements TokenPoll {
        }

        /** Google's error code alone: its error_description is never kept, as it may quote what was submitted. */
        record Failed(String error) implements TokenPoll {
        }
    }

    private final YouTubeHttp http;
    private final URI base;
    private final Clock clock;
    private final Duration minimumPollInterval;

    public GoogleOAuthClient(YouTubeHttp http, URI oauthBaseUrl, Clock clock) {
        this(http, oauthBaseUrl, clock, MINIMUM_POLL_INTERVAL);
    }

    GoogleOAuthClient(YouTubeHttp http, URI oauthBaseUrl, Clock clock, Duration minimumPollInterval) {
        this.http = http;
        this.base = oauthBaseUrl;
        this.clock = clock;
        this.minimumPollInterval = minimumPollInterval;
    }

    public DeviceCode requestDeviceCode(String clientId) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put(CLIENT_ID, clientId);
        form.put(SCOPE_PARAMETER, SCOPE);
        YouTubeHttp.Response response = http.postForm(URI.create(base + "/device/code"), form, Map.of());
        if (!response.ok()) {
            throw failure(response);
        }
        JsonNode json = response.json();
        String deviceCode = json.path("device_code").asString("");
        String userCode = json.path("user_code").asString("");
        if (deviceCode.isBlank() || userCode.isBlank()) {
            throw new YouTubeException(ContentSourceException.Kind.BAD_RESPONSE, "Google did not return a device code");
        }
        return new DeviceCode(deviceCode, userCode, verificationUrl(json.path("verification_url").asString("")),
                clock.instant().plusSeconds(json.path("expires_in").asLong(1800)),
                atLeast(Duration.ofSeconds(json.path("interval").asLong(5)), minimumPollInterval));
    }

    /**
     * The page Setup asks the household to enter the code on, where they also sign in to Google. A mirror or proxy in
     * Google's place may not send them to a page of its own for that: only one of Google's is passed on.
     */
    private static URI verificationUrl(String answered) {
        try {
            URI url = new URI(answered);
            // The whole authority, so neither a user name nor a port can dress an address up.
            String authority = url.getRawAuthority();
            if ("https".equalsIgnoreCase(url.getScheme()) && authority != null
                    && VERIFICATION_HOSTS.contains(authority.toLowerCase(Locale.ROOT))) {
                return url;
            }
        } catch (URISyntaxException _) {
            // Not an address at all: replaced like any other that is not Google's.
        }
        return DEFAULT_VERIFICATION_URL;
    }

    private static Duration atLeast(Duration value, Duration floor) {
        return value.compareTo(floor) < 0 ? floor : value;
    }

    public URI authorizationUrl(String clientId, URI redirectUri, String state, String challenge) {
        return YouTubeHttp.uri(URI.create("https://accounts.google.com"), "/o/oauth2/v2/auth", Map.of(
                CLIENT_ID, clientId, "redirect_uri", redirectUri.toString(), "response_type", "code",
                SCOPE_PARAMETER, SCOPE, "access_type", "offline", "prompt", "consent select_account",
                "state", state, "code_challenge", challenge, "code_challenge_method", "S256"));
    }

    public TokenPoll.Granted exchangeCode(String clientId, String clientSecret, String code,
                                          URI redirectUri, String verifier) {
        YouTubeHttp.Response response = http.postForm(URI.create(base + TOKEN_PATH), Map.of(
                CLIENT_ID, clientId, CLIENT_CREDENTIAL_PARAMETER, clientSecret, "code", code,
                "redirect_uri", redirectUri.toString(), "code_verifier", verifier,
                GRANT_TYPE, "authorization_code"), Map.of());
        if (!response.ok()) {
            // Never echo Google's error description or its raw code: either may contain submitted credentials.
            throw new YouTubeException(ContentSourceException.Kind.BAD_RESPONSE,
                    "Google could not complete sign-in. Check the Web application client and callback URL, then try again.");
        }
        JsonNode json = response.json();
        String scope = json.path(SCOPE_PARAMETER).asString("");
        if (!scope.isBlank() && java.util.Arrays.stream(scope.split("\\s+")).noneMatch(SCOPE::equals)) {
            throw new YouTubeException(ContentSourceException.Kind.UNAUTHORIZED,
                    "YouTube read-only access was not granted. Sign in again and allow access to YouTube.");
        }
        String refresh = json.path(REFRESH_TOKEN).asString("");
        if (refresh.isBlank()) {
            throw new YouTubeException(ContentSourceException.Kind.BAD_RESPONSE,
                    "Google did not return offline access. Sign in again and accept the consent request.");
        }
        return new TokenPoll.Granted(accessToken(json), refresh);
    }

    public TokenPoll poll(String clientId, String clientSecret, String deviceCode) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put(CLIENT_ID, clientId);
        form.put(CLIENT_CREDENTIAL_PARAMETER, clientSecret);
        form.put("device_code", deviceCode);
        form.put(GRANT_TYPE, DEVICE_GRANT);
        YouTubeHttp.Response response = http.postForm(URI.create(base + TOKEN_PATH), form, Map.of());
        if (response.ok()) {
            JsonNode json = response.json();
            String refresh = json.path(REFRESH_TOKEN).asString("");
            if (refresh.isBlank()) {
                throw new YouTubeException(ContentSourceException.Kind.BAD_RESPONSE,
                        "Google did not return offline access. Start again and accept the consent request.");
            }
            return new TokenPoll.Granted(accessToken(json), refresh);
        }
        String error = errorCode(response);
        return switch (error) {
            case "authorization_pending" -> new TokenPoll.Pending();
            case "slow_down" -> new TokenPoll.SlowDown();
            case "access_denied" -> new TokenPoll.Denied();
            case "expired_token" -> new TokenPoll.Expired();
            case "" -> throw failure(response);
            case "invalid_client" -> throw failure(response);
            default -> new TokenPoll.Failed(error);
        };
    }

    public AccessToken refresh(String clientId, String clientSecret, String refreshToken) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put(CLIENT_ID, clientId);
        form.put(CLIENT_CREDENTIAL_PARAMETER, clientSecret);
        form.put(REFRESH_TOKEN, refreshToken);
        form.put(GRANT_TYPE, REFRESH_TOKEN);
        YouTubeHttp.Response response = http.postForm(URI.create(base + TOKEN_PATH), form, Map.of());
        if (response.ok()) {
            return accessToken(response.json());
        }
        if ("invalid_grant".equals(errorCode(response))) {
            throw new YouTubeException(ContentSourceException.Kind.REVOKED, "Google no longer accepts the saved YouTube"
                    + " authorization. It was revoked, or it expired after 7 days because the OAuth consent screen"
                    + " is still in “Testing”. Reconnect YouTube on the setup page.", "invalid_grant");
        }
        throw failure(response);
    }

    /** Asks Google to revoke {@code token}; a refusal throws, so a disconnect can say the grant is still valid there. */
    public void revoke(String token) {
        YouTubeHttp.Response response = http.postForm(URI.create(base + "/revoke"), Map.of("token", token), Map.of());
        if (!response.ok()) {
            throw failure(response);
        }
    }

    private AccessToken accessToken(JsonNode json) {
        String value = json.path("access_token").asString("");
        if (value.isBlank()) {
            throw new YouTubeException(ContentSourceException.Kind.BAD_RESPONSE, "Google did not return an access token");
        }
        return new AccessToken(value, clock.instant().plusSeconds(json.path("expires_in").asLong(3600)));
    }

    /**
     * Google's OAuth error code, or "" when there is none. Setup shows it, so only a code of OAuth's shape (lowercase
     * letters and underscores, as in {@code invalid_grant}) is returned. Any other text, which a misbehaving server
     * could send, might quote the client secret or device code that was posted, and counts as no code.
     */
    private static String errorCode(YouTubeHttp.Response response) {
        String error;
        try {
            error = response.json().path("error").asString("");
        } catch (YouTubeException _) {
            return "";
        }
        return ERROR_CODE.matcher(error).matches() ? error : "";
    }

    private static YouTubeException failure(YouTubeHttp.Response response) {
        String error = errorCode(response);
        if ("invalid_client".equals(error)) {
            String description = response.json().path("error_description").asString("").toLowerCase(Locale.ROOT);
            return new YouTubeException(ContentSourceException.Kind.UNAUTHORIZED, description.contains("client type")
                    ? "Google says this OAuth client cannot use the device flow. Create a client of type"
                    + " “TVs and Limited Input devices”."
                    : "Google rejected the client ID or client secret.", error);
        }
        if (!error.isEmpty()) {
            return new YouTubeException(ContentSourceException.Kind.BAD_RESPONSE, "Google refused the request (" + error + ")", error);
        }
        return new YouTubeException(response.status() >= 500 ? ContentSourceException.Kind.SERVER_ERROR
                : ContentSourceException.Kind.BAD_RESPONSE, "Google answered HTTP " + response.status());
    }
}
