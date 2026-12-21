package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.assertions.LocatorAssertions;
import dev.andre.homecontrol.core.DeviceState;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Live updates over a network that loses connections without a word, as a phone's does while it sleeps: the browser
 * keeps such a stream open, so the page used to say "Live updates" while it showed an old state. The heartbeat is
 * short, so a page takes its stream for dead after five seconds instead of a minute.
 */
@TestPropertySource(properties = "home-control.events.heartbeat-interval=2s")
class LiveUpdatesE2eTest extends E2eApplicationTest {

    private static final Duration LONGER_THAN_SILENCE = Duration.ofSeconds(7);

    private FakeNetwork network;

    @BeforeEach
    void connectThroughTheNetwork() {
        network = new FakeNetwork(port);
    }

    @AfterEach
    void closeTheNetwork() {
        network.close();
    }

    private BrowserSession openThroughTheNetwork(String browser) {
        return Browsers.open(browser, network.baseUrl(), traceName);
    }

    private static void openDashboard(Page page) {
        page.navigate("/?device=living");
        assertThat(page.locator("#connection-status")).hasText("Live updates");
        assertThat(page.locator("#status-living")).hasText("CONNECTED");
    }

    /** The device disconnects; a page learns it only from a stream that still delivers. */
    private void disconnectTheLivingRoom() {
        fakeDevices.push("living", DeviceState.initial());
    }

    private static void assertPageIsLiveAgain(Page page) {
        assertThat(page.locator("#status-living")).hasText("DISCONNECTED");
        assertThat(page.locator("#connection-status")).hasText("Live updates");
    }

    /** What the browser does when its tab goes to the background or comes back; Playwright cannot. */
    private static void setHidden(Page page, boolean hidden) {
        page.evaluate("""
                hidden => {
                    Object.defineProperty(document, 'hidden', { value: hidden, configurable: true });
                    document.dispatchEvent(new Event('visibilitychange'));
                }
                """, hidden);
    }

    @BrowserTest
    void aStreamThatDiedWithoutAWordIsReplaced(String browser) {
        try (BrowserSession session = openThroughTheNetwork(browser)) {
            Page page = session.page();
            openDashboard(page);
            page.evaluate("""
                    () => {
                        window.announced = [];
                        document.addEventListener("homecontrol:stream", (e) => window.announced.push(e.detail.connected));
                    }
                    """);

            network.loseOpenStreams();
            disconnectTheLivingRoom();

            assertThat(page.locator("#status-living")).hasText("DISCONNECTED",
                    new LocatorAssertions.HasTextOptions().setTimeout(15_000));
            assertThat(page.locator("#connection-status")).hasText("Live updates");
            org.assertj.core.api.Assertions.assertThat(page.evaluate("() => window.announced.join()"))
                    .as("the header said Reconnecting… in between").isEqualTo("false,true");
            await().until(() -> network.streamsHeldOpen() == 1);
        }
    }

    /** Nothing happens in the house, but the heartbeats show the page that its stream is alive. */
    @BrowserTest
    void aQuietStreamWhoseHeartbeatsArriveIsKept(String browser) {
        try (BrowserSession session = openThroughTheNetwork(browser)) {
            openDashboard(session.page());

            await().during(LONGER_THAN_SILENCE).atMost(LONGER_THAN_SILENCE.plusSeconds(5))
                    .until(() -> network.streamsOpened() == 1 && network.streamsHeldOpen() == 1);
        }
    }

    @BrowserTest
    void aPageHiddenForAWhileClosesItsStreamUntilItIsShown(String browser) {
        try (BrowserSession session = openThroughTheNetwork(browser)) {
            Page page = session.page();
            page.clock().install();
            openDashboard(page);

            // A glance at another tab keeps the stream.
            long first = network.streamsOpened();
            setHidden(page, true);
            setHidden(page, false);
            await().during(Duration.ofSeconds(1))
                    .until(() -> network.streamsOpened() == first && network.streamsHeldOpen() == 1);

            setHidden(page, true);
            page.clock().fastForward(30_000);
            await().until(() -> network.streamsHeldOpen() == 0);
            long opened = network.streamsOpened();
            page.clock().fastForward(120_000);
            await().during(Duration.ofSeconds(1)).until(() -> network.streamsOpened() == opened);
            disconnectTheLivingRoom();
            assertThat(page.locator("#status-living")).hasText("CONNECTED");

            setHidden(page, false);

            assertPageIsLiveAgain(page);
            org.assertj.core.api.Assertions.assertThat(network.streamsOpened()).isEqualTo(opened + 1);
        }
    }

    /** Opened in a tab in the background, or restored with the browser: no event ever says that nobody sees it. */
    @BrowserTest
    void aPageOpenedOutOfSightClosesItsStreamAfterAWhileToo(String browser) {
        try (BrowserSession session = openThroughTheNetwork(browser)) {
            Page page = session.page();
            page.addInitScript("Object.defineProperty(document, 'hidden', { value: true, configurable: true });");
            page.clock().install();
            openDashboard(page);

            page.clock().fastForward(30_000);

            await().until(() -> network.streamsHeldOpen() == 0);
            disconnectTheLivingRoom();
            setHidden(page, false);
            assertPageIsLiveAgain(page);
        }
    }

    /** Timers stand still while a phone sleeps, so only the clock says how long the page was away. */
    @BrowserTest
    void aPageWokenFromSleepReplacesItsStreamAtOnce(String browser) {
        try (BrowserSession session = openThroughTheNetwork(browser)) {
            Page page = session.page();
            long asleep = System.currentTimeMillis() + 60_000;
            page.clock().install();
            openDashboard(page);
            page.clock().pauseAt(asleep);
            assertThat(page.locator("#connection-status")).hasText("Live updates");
            await().until(() -> network.streamsHeldOpen() == 1);
            long opened = network.streamsOpened();

            setHidden(page, true);
            network.loseOpenStreams();
            disconnectTheLivingRoom();
            page.clock().setSystemTime(asleep + Duration.ofMinutes(20).toMillis());
            setHidden(page, false);

            assertPageIsLiveAgain(page);
            org.assertj.core.api.Assertions.assertThat(network.streamsOpened()).isEqualTo(opened + 1);
        }
    }

    @BrowserTest
    void aNetworkThatComesBackGetsANewStreamAtOnce(String browser) {
        try (BrowserSession session = openThroughTheNetwork(browser)) {
            Page page = session.page();
            openDashboard(page);

            network.loseOpenStreams();
            disconnectTheLivingRoom();
            page.evaluate("() => window.dispatchEvent(new Event('online'))");

            assertPageIsLiveAgain(page);
        }
    }

    /** Playwright's browsers keep no page for the Back button, so the test sends the events of one that does. */
    @BrowserTest
    void aPageKeptForTheBackButtonClosesItsStreamUntilItIsShown(String browser) {
        try (BrowserSession session = openThroughTheNetwork(browser)) {
            Page page = session.page();
            openDashboard(page);

            page.evaluate("() => window.dispatchEvent(new PageTransitionEvent('pagehide', { persisted: true }))");
            await().until(() -> network.streamsHeldOpen() == 0);
            disconnectTheLivingRoom();
            page.evaluate("() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true }))");

            assertPageIsLiveAgain(page);
            org.assertj.core.api.Assertions.assertThat(network.streamsOpened()).isEqualTo(2);
        }
    }

    /** A page nobody sees does not go on asking a server that is down; shown again, it asks at once. */
    @BrowserTest
    void aHiddenPageStopsAskingAServerThatIsDown(String browser) {
        try (BrowserSession session = openThroughTheNetwork(browser)) {
            Page page = session.page();
            AtomicBoolean down = new AtomicBoolean(true);
            AtomicInteger asked = new AtomicInteger();
            page.route("**/events", route -> {
                asked.incrementAndGet();
                if (down.get()) {
                    route.fulfill(new Route.FulfillOptions().setStatus(502).setBody("Bad Gateway"));
                } else {
                    route.resume();
                }
            });
            page.clock().install();
            page.navigate("/?device=living");
            page.waitForCondition(() -> asked.get() >= 2);
            assertThat(page.locator("#connection-status")).hasText("Reconnecting…");

            setHidden(page, true);
            page.clock().fastForward(30_000);
            page.waitForTimeout(500);
            int whenHidden = asked.get();
            page.clock().fastForward(120_000);
            page.waitForTimeout(500);
            org.assertj.core.api.Assertions.assertThat(asked).hasValue(whenHidden);

            down.set(false);
            setHidden(page, false);

            assertThat(page.locator("#connection-status")).hasText("Live updates");
            org.assertj.core.api.Assertions.assertThat(asked).hasValue(whenHidden + 1);
        }
    }
}
