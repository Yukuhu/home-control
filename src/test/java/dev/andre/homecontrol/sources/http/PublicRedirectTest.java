package dev.andre.homecontrol.sources.http;

import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.content.ContentSourceException.Kind;
import dev.andre.homecontrol.sources.http.GuardedHttpClient.Profile;
import dev.andre.homecontrol.sources.http.GuardedHttpClient.Redirects;
import dev.andre.homecontrol.testsupport.FakeHttpServer;
import dev.andre.homecontrol.testsupport.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * A calendar's server on the internet may not send Home Control on into the household's network, where a GET can press
 * a router's or a camera's button. The fake is on loopback, so its address counts as public under the names that end
 * in .example, and as what it is, an address of the household, under the names that end in .lan.
 */
class PublicRedirectTest {

    private FakeHttpServer server;

    @BeforeEach
    void start() throws IOException {
        server = FakeHttpServer.start();
        server.respond("GET", "/calendar", Response.of(200, "text/calendar", "calendar"));
    }

    @AfterEach
    void stop() {
        server.close();
    }

    private static InetAddress[] resolve(String host) throws UnknownHostException {
        InetAddress fake = InetAddress.getByAddress(host, new byte[] {127, 0, 0, 1});
        return switch (host) {
            case "fixtures.example", "cdn.example", "nas.lan", "archive.lan" -> new InetAddress[] {fake};
            case "router.lan" -> new InetAddress[] {InetAddress.ofLiteral("192.168.1.1")};
            // Two addresses, of which the fake answers at the first: the other is the router, or one on the internet.
            case "both.example" -> new InetAddress[] {fake, InetAddress.ofLiteral("192.168.1.1")};
            case "both.lan" -> new InetAddress[] {fake, InetAddress.ofLiteral("2001:db8::1")};
            default -> throw new UnknownHostException(host);
        };
    }

    private static OutboundAddressPolicy policy(boolean allowLoopback) throws UnknownHostException {
        OutboundAddressPolicy policy = spy(new OutboundAddressPolicy(allowLoopback, PublicRedirectTest::resolve));
        doAnswer(call -> call.getArgument(0, InetAddress.class).toString().contains(".example/")
                || (boolean) call.callRealMethod()).when(policy).isPublic(any());
        return policy;
    }

    private static GuardedHttpClient client(Redirects redirects, OutboundAddressPolicy policy) {
        return new GuardedHttpClient(new Profile("the calendar", redirects, 3, 64, Duration.ofSeconds(1),
                Duration.ofSeconds(5), 1, new HttpUrls.Rules(true, false, true, false, 0)), policy,
                failure -> new ContentSourceException(failure.kind(), failure.describe("the calendar")));
    }

    private String at(String host, String path) {
        return "http://" + host + ":" + server.url().getPort() + path;
    }

    private void redirect(String path, String location) {
        server.respond("GET", path, Response.empty(302).withHeader("Location", location));
    }

    private static String fetch(String url) throws UnknownHostException {
        return fetch(url, policy(true));
    }

    private static String fetch(String url, OutboundAddressPolicy policy) {
        try (GuardedHttpClient client = client(Redirects.CHECKED, policy)) {
            return new String(client.send(OutboundRequest.get(URI.create(url))).body(), StandardCharsets.UTF_8);
        }
    }

    private void assertRefused(String url, String target) throws UnknownHostException {
        assertRefused(url, target, policy(true));
    }

    private void assertRefused(String url, String target, OutboundAddressPolicy policy) {
        ContentSourceException refused = catchThrowableOfType(ContentSourceException.class, () -> fetch(url, policy));
        assertThat(refused.kind()).isEqualTo(Kind.BLOCKED);
        assertThat(refused).hasMessage("Home Control does not connect to " + target
                + " (a public server redirected into your network)");
        assertThat(server.count("GET", "/reboot")).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"192.168.1.1", "10.0.0.1", "100.64.0.1", "[fd00::1]", "router.lan", "nas.lan", "both.lan",
            "both.example", "127.0.0.1", "[::1]"})
    void aPublicServerMayNotRedirectIntoTheNetwork(String target) throws UnknownHostException {
        redirect("/away", at(target, "/reboot"));

        assertRefused(at("fixtures.example", "/away"), target);
    }

    /** A calendar at a refused address is told how to allow loopback; a stranger's server must not get that advice. */
    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "169.254.169.254", "0.0.0.0"})
    void theReasonIsTheRedirectAlsoForAnAddressNoSourceMayReach(String target) throws UnknownHostException {
        redirect("/away", at(target, "/reboot"));
        InetAddress[] fake = resolve("fixtures.example");
        OutboundAddressPolicy noLoopback = policy(false);
        doReturn(fake).when(noLoopback).addresses("fixtures.example");

        assertRefused(at("fixtures.example", "/away"), target, noLoopback);
    }

    /** Trust in the LAN ends at the first public server of a chain: it chose what comes next, not the household. */
    @Test
    void norByWayOfAnotherPublicServerOrAfterALanServer() throws UnknownHostException {
        redirect("/lan-first", at("fixtures.example", "/hop"));
        redirect("/hop", at("cdn.example", "/away"));
        redirect("/away", at("router.lan", "/reboot"));

        assertRefused(at("nas.lan", "/lan-first"), "router.lan");
        assertThat(server.count("GET", "/away")).isEqualTo(1);
    }

    /** A name with a LAN address beside a public one is no pass: what counts is the address that answered. */
    @Test
    void norWhenThePublicServersNameAlsoHasALanAddress() throws UnknownHostException {
        redirect("/away", at("router.lan", "/reboot"));

        assertRefused(at("both.example", "/away"), "router.lan");
    }

    @Test
    void redirectsWithinTheLanOutOfItAndBetweenPublicServersKeepWorking() throws UnknownHostException {
        redirect("/to-lan", at("archive.lan", "/calendar"));
        redirect("/to-public", at("cdn.example", "/calendar"));
        redirect("/relative", "/calendar");

        assertThat(fetch(at("nas.lan", "/to-lan"))).isEqualTo("calendar");
        assertThat(fetch(at("nas.lan", "/to-public"))).isEqualTo("calendar");
        assertThat(fetch(at("nas.lan", "/relative"))).isEqualTo("calendar");
        assertThat(fetch(at("fixtures.example", "/to-public"))).isEqualTo("calendar");
        assertThat(fetch(at("fixtures.example", "/relative"))).isEqualTo("calendar");
    }

    /** A NAS that the router's DNS names with its IPv6 address on the internet as well, moving on to its HTTPS port. */
    @Test
    void aLanServerWithAPublicAddressTooMayRedirectToItself() throws UnknownHostException {
        redirect("/moved", at("both.lan", "/calendar"));

        assertThat(fetch(at("both.lan", "/moved"))).isEqualTo("calendar");
    }

    /** Workflows follow a redirect only within the same server, so there is nowhere else to be sent. */
    @Test
    void aSameOriginRedirectIsNotJudged() throws UnknownHostException {
        redirect("/moved", "/calendar");
        try (GuardedHttpClient client = client(Redirects.SAME_ORIGIN, policy(true))) {
            assertThat(client.send(OutboundRequest.get(URI.create(at("both.example", "/moved")))).status())
                    .isEqualTo(200);
        }
    }
}
