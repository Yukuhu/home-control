package dev.andre.homecontrol.web;

import dev.andre.homecontrol.content.RailsChangedEvent;
import dev.andre.homecontrol.testsupport.EventStreamReader;
import dev.andre.homecontrol.testsupport.FullAppReset;
import dev.andre.homecontrol.testsupport.FullAppTest;
import org.apache.catalina.Context;
import org.apache.catalina.Manager;
import org.apache.catalina.Session;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;

import java.net.CookieManager;
import java.net.HttpCookie;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static dev.andre.homecontrol.sources.youtube.YouTubeHttp.form;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The server keeps a browser's session for a few idle hours only, while a login lasts 30 days: once the container has
 * expired the session, the browser's remembered login has to let it back in without anyone noticing.
 */
class SessionTimeoutEndToEndTest extends FullAppTest {

    private static final String PASSWORD = "household password";

    @Autowired
    ServletWebServerApplicationContext context;

    @Autowired
    EventStream stream;

    private final CookieManager cookies = new CookieManager();
    private final HttpClient browser = HttpClient.newBuilder().cookieHandler(cookies)
            .followRedirects(HttpClient.Redirect.NEVER).build();

    @BeforeEach
    void logIn() throws Exception {
        assertThat(post("/setup/password/set", form(Map.of("password", PASSWORD, "confirmation", PASSWORD))))
                .isEqualTo(302);
        assertThat(status("/setup")).isEqualTo(200);
    }

    @AfterEach
    void freshInstall() {
        browser.shutdownNow();
        FullAppReset.reset(context);
    }

    @Test
    void aSessionLastsHoursNotDays() {
        assertThat(sessions().findSessions()).isNotEmpty()
                .extracting(session -> Duration.ofSeconds(session.getMaxInactiveInterval()))
                .allSatisfy(timeout -> assertThat(timeout).isBetween(Duration.ofHours(1), Duration.ofHours(12)));
    }

    @Test
    void aBrowserWhoseSessionExpiredIsStillSignedIn() throws Exception {
        expireSessions();

        assertThat(status("/setup")).isEqualTo(200);

        expireSessions();
        assertThat(post("/devices/nope/key/HOME", "")).as("a key pressed after hours reaches the app").isEqualTo(404);
    }

    /** The proof that the session really is gone: without the remembered login, its cookie opens nothing. */
    @Test
    void theExpiredSessionAloneOpensNothing() throws Exception {
        cookies.getCookieStore().getCookies().stream().filter(cookie -> cookie.getName().equals("HOME_CONTROL_LOGIN"))
                .toList().forEach(cookie -> cookies.getCookieStore().remove(null, cookie));
        assertThat(status("/setup")).isEqualTo(200);

        expireSessions();

        assertThat(cookies.getCookieStore().getCookies()).extracting(HttpCookie::getName)
                .containsExactly("HOME_CONTROL_SESSION");
        assertThat(status("/setup")).isEqualTo(302);
    }

    /** A tab left open on a wall sends nothing for hours; its stream ends with its session, and the next one works. */
    @Test
    void anOpenTabsEventStreamReconnectsAfterItsSessionExpired() throws Exception {
        EventStreamReader before = events();
        expireSessions();

        stream.onRailsChanged(new RailsChangedEvent(List.of()));

        assertThat(before.awaitEnd(Duration.ofSeconds(5))).isTrue();
        EventStreamReader after = events();
        stream.onRailsChanged(new RailsChangedEvent(List.of("youtube/subscriptions")));
        await().until(() -> after.lines().stream().anyMatch(line -> line.contains("youtube/subscriptions")));
    }

    /** Opens the event stream as a page does, and waits for the end of its snapshot. */
    private EventStreamReader events() throws Exception {
        HttpResponse<Stream<String>> response = browser.send(request("/events").header("Accept", "text/event-stream")
                .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofLines());
        assertThat(response.statusCode()).isEqualTo(200);
        EventStreamReader reader = new EventStreamReader(response);
        await().until(() -> reader.lines().contains("event:rails"));
        return reader;
    }

    private int status(String path) throws Exception {
        return browser.send(request(path).header("Accept", "text/html").build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private int post(String path, String body) throws Exception {
        return browser.send(request(path).header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.discarding())
                .statusCode();
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + context.getWebServer().getPort() + path));
    }

    /** What Tomcat's background thread does to a session that has been idle for longer than its timeout. */
    private void expireSessions() {
        for (Session session : sessions().findSessions()) {
            session.expire();
        }
        assertThat(sessions().findSessions()).isEmpty();
    }

    private Manager sessions() {
        TomcatWebServer server = (TomcatWebServer) context.getWebServer();
        return ((Context) server.getTomcat().getHost().findChildren()[0]).getManager();
    }
}
