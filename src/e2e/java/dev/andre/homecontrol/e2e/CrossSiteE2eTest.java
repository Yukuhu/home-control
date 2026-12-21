package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Page;
import dev.andre.homecontrol.testsupport.FakeHttpServer;
import dev.andre.homecontrol.testsupport.Response;

import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.List;
import java.util.Map;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Another site's page (127.0.0.1, a different site from localhost) can link to Home Control but learns nothing from it:
 * not from the scripts, styles and images a page may load from anywhere, whose failure or success it can observe.
 */
class CrossSiteE2eTest extends E2eApplicationTest {

    private static final Map<String, Object> NOTHING = Map.of("script", "error", "image", "error", "style", "error",
            "themesKnown", false);
    private static final Map<String, Object> EVERYTHING = Map.of("script", "load", "image", "load", "style", "load",
            "themesKnown", true);

    @BrowserTest
    void anotherSitesPageCanLoadNeitherScriptsNorImages(String browser) throws IOException {
        onlyItsOwnPagesCanLoadFrom(baseUrl(), browser);
    }

    /**
     * A plain HTTP address on the LAN, where most households reach the app. Browsers send no Fetch Metadata there, so
     * the server answers, and its Cross-Origin-Resource-Policy makes the browser keep the answer from the page.
     */
    @BrowserTest
    void norFromAPlainHttpAddressOnTheLan(String browser) throws IOException {
        List<String> addresses = NetworkInterface.networkInterfaces().flatMap(NetworkInterface::inetAddresses)
                .filter(Inet4Address.class::isInstance).filter(InetAddress::isSiteLocalAddress)
                .map(InetAddress::getHostAddress).toList();
        assumeTrue(!addresses.isEmpty(), "This machine has no private IPv4 address");

        onlyItsOwnPagesCanLoadFrom("http://" + addresses.getFirst() + ":" + port, browser);
    }

    /**
     * An address where nothing answers, or a file that has moved, fails to load just like a refused one. So the app's
     * own page then loads the same files from the same address; it goes second, to leave nothing in the browser's cache
     * for the other site's page.
     */
    private void onlyItsOwnPagesCanLoadFrom(String app, String browser) throws IOException {
        try (FakeHttpServer elsewhere = FakeHttpServer.start()) {
            elsewhere.respond("GET", "/", Response.of(200, "text/html", "<!doctype html><title>Elsewhere</title>"));
            try (BrowserSession session = open(browser)) {
                Page page = session.page();
                page.navigate(elsewhere.url().toString());
                org.assertj.core.api.Assertions.assertThat(loaded(page, app)).isEqualTo(NOTHING);

                page.navigate(app + "/setup");
                org.assertj.core.api.Assertions.assertThat(loaded(page, app)).isEqualTo(EVERYTHING);
            }
        }
    }

    /** What the page in the browser gets when it loads the app's scripts, images and styles. */
    private static Object loaded(Page page, String app) {
        return page.evaluate("""
                async app => {
                    const load = (tag, attributes) => new Promise(resolve => {
                        const element = Object.assign(document.createElement(tag), attributes);
                        element.onload = () => resolve("load");
                        element.onerror = () => resolve("error");
                        document.body.append(element);
                    });
                    return {
                        script: await load("script", { src: app + "/themes/catalog.js" }),
                        image: await load("img", { src: app + "/icons/icon-192.png" }),
                        style: await load("link", { rel: "stylesheet", href: app + "/app.css" }),
                        themesKnown: "homeControlThemes" in globalThis,
                    };
                }
                """, app);
    }

    /**
     * Also once the page's service worker, which an HTTPS install has, passes the navigation on: Chromium then no
     * longer names a document as its destination. Google's sign-in comes back the same way.
     */
    @BrowserTest
    void aLinkOnAnotherSiteOpensTheDashboardWithAndWithoutTheServiceWorker(String browser) throws IOException {
        try (FakeHttpServer elsewhere = FakeHttpServer.start()) {
            elsewhere.respond("GET", "/", Response.of(200, "text/html",
                    "<!doctype html><title>Elsewhere</title><a href=\"" + baseUrl() + "/\">Home Control</a>"));
            try (BrowserSession session = open(browser)) {
                Page page = session.page();
                followTheLink(page, elsewhere);

                assumeTrue((Boolean) page.evaluate("() => 'serviceWorker' in navigator"),
                        "This browser does not expose service workers");
                // Localhost is a secure context; production registration deliberately requires HTTPS.
                page.evaluate("() => navigator.serviceWorker.register('/sw.js')");
                page.waitForFunction("() => Boolean(navigator.serviceWorker.controller)");
                followTheLink(page, elsewhere);
            }
        }
    }

    private static void followTheLink(Page page, FakeHttpServer elsewhere) {
        page.navigate(elsewhere.url().toString());
        page.locator("a").click();
        assertThat(page).hasTitle("Home Control");
        assertThat(page.locator("#rails")).isVisible();
    }
}
