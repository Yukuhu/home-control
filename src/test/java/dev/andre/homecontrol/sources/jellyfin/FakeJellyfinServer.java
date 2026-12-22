package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.testsupport.FakeHttpServer;
import dev.andre.homecontrol.testsupport.Request;
import dev.andre.homecontrol.testsupport.Response;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

/** In-process Jellyfin: canned responses keyed by "METHOD /path", every request recorded. Unknown routes → 404. */
public final class FakeJellyfinServer implements AutoCloseable {

    public static final String SERVER_ID = "4e1a2b3c4d5e4f60718293a4b5c6d7e8";
    public static final String USER_ID = "a1b2c3d4e5f60718293a4b5c6d7e8f90";
    public static final String ACCESS_TOKEN = "6c1f0e5a9b8d4c7e8f2a3b4c5d6e7f80";

    public record Recorded(String method, String path, Map<String, String> query, Map<String, String> headers, String body) {
        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }
    }

    private final FakeHttpServer server;
    private final FakeJellyfinSeries series = new FakeJellyfinSeries();

    public FakeJellyfinServer() throws IOException {
        server = FakeHttpServer.start();
    }

    public URI url() {
        return server.url();
    }

    /** System info, AuthenticateByName and the user — enough to connect in password mode. */
    public FakeJellyfinServer withConnectableServer() {
        return respond("GET", "/System/Info/Public", 200, "system-info-public.json")
                .respond("POST", "/Users/AuthenticateByName", 200, "authenticate-by-name.json")
                .respond("GET", "/Users/" + USER_ID, 200, "user.json")
                .respondJson("POST", "/Sessions/Logout", 204, null);
    }

    public FakeJellyfinServer respond(String method, String path, int status, String fixture) {
        return respondBytes(method, path, status, Response.JSON,
                fixture == null ? new byte[0] : fixture(fixture).getBytes(StandardCharsets.UTF_8));
    }

    public FakeJellyfinServer respondJson(String method, String path, int status, String json) {
        return respondBytes(method, path, status, Response.JSON,
                json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8));
    }

    /** A redirect status also sends a Location off the server, which the client must not follow. */
    public FakeJellyfinServer respondBytes(String method, String path, int status, String contentType, byte[] body) {
        Response response = Response.of(status, contentType, body);
        server.respond(method, path, status >= 300 && status < 400
                ? response.withHeader("Location", "http://elsewhere.invalid/") : response);
        return this;
    }

    /** Holds every request for {@code itemId}'s primary image until {@code release} opens, then sends a small JPEG. */
    public FakeJellyfinServer holdImage(String itemId, CountDownLatch release) {
        server.hold("GET", "/Items/" + itemId + "/Images/Primary", release,
                Response.of(200, "image/jpeg", new byte[] {1, 2, 3}));
        return this;
    }

    /** Holds every Quick Connect approval until {@code release} opens, then answers {@code true}. */
    public FakeJellyfinServer holdQuickConnect(CountDownLatch release) {
        server.hold("POST", "/QuickConnect/Authorize", release, Response.of(200, Response.JSON, "true".getBytes(StandardCharsets.UTF_8)));
        return this;
    }

    /** Holds every password login until {@code release} opens, then answers as {@link #withConnectableServer} does. */
    public FakeJellyfinServer holdLogin(CountDownLatch release) {
        server.hold("POST", "/Users/AuthenticateByName", release, Response.of(200, Response.JSON,
                fixture("authenticate-by-name.json").getBytes(StandardCharsets.UTF_8)));
        return this;
    }

    /** Holds every sign-out until {@code release} opens, then answers as {@link #withConnectableServer} does. */
    public FakeJellyfinServer holdLogout(CountDownLatch release) {
        server.hold("POST", "/Sessions/Logout", release, Response.of(204, Response.JSON, new byte[0]));
        return this;
    }

    /**
     * Has the TV series Northern Lights ({@code item-series.json}, {@code series-episodes.json}) in the library and
     * answers searches, next up and lists of its episodes as Jellyfin does; its episode S2:E5 is half watched.
     */
    public FakeJellyfinServer withSeries() {
        series.answerOn(server);
        return this;
    }

    /** Marks these episodes of {@link #withSeries()} watched to their end, and every other one not begun. */
    public FakeJellyfinServer onlyWatched(String... episodeIds) {
        series.onlyWatched(List.of(episodeIds));
        return this;
    }

    /** Adds as many unwatched episodes to a season of {@link #withSeries()}, named {@code name} and a number. */
    public FakeJellyfinServer withMoreEpisodes(int season, int count, String name) {
        series.addEpisodes(season, count, name);
        return this;
    }

    /** Has as many TV series more for {@link #withSeries()} to find, named {@code name} and a number. */
    public FakeJellyfinServer withMoreSeries(int count, String name) {
        series.addSeries(count, name);
        return this;
    }

    /** Has the specials of {@link #withSeries()} air before {@code season}, as Jellyfin reads from their metadata. */
    public FakeJellyfinServer withSpecialsAiringBefore(int season) {
        series.specialsAirBefore(season);
        return this;
    }

    /** Leaves the series of {@link #withSeries()} without episodes, as a library does whose files are gone. */
    public FakeJellyfinServer withoutEpisodes() {
        series.removeEpisodes();
        return this;
    }

    public List<Recorded> requests(String method, String path) {
        return server.requests(method, path).stream().map(FakeJellyfinServer::recorded).toList();
    }

    public Recorded last(String method, String path) {
        List<Recorded> matching = requests(method, path);
        if (matching.isEmpty()) {
            throw new AssertionError("No " + method + " " + path + " received; got " + requests());
        }
        return matching.getLast();
    }

    public List<Recorded> requests() {
        return server.requests().stream().map(FakeJellyfinServer::recorded).toList();
    }

    public static String fixture(String name) {
        try (InputStream in = FakeJellyfinServer.class.getResourceAsStream("/fixtures/jellyfin/" + name)) {
            if (in == null) {
                throw new IllegalArgumentException("No fixture " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Recorded recorded(Request request) {
        return new Recorded(request.method(), request.path(), request.query(), request.headers(), request.body());
    }

    @Override
    public void close() {
        server.close();
    }
}
