package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.options.AriaRole;
import dev.andre.homecontrol.core.Action;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.awaitility.Awaitility.await;

class PlaySheetE2eTest extends E2eApplicationTest {

    @BrowserTest
    void anInvalidPreviewResponseExplainsTheFailureAndCannotPlay(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.route("**/route-preview?*", route -> route.fulfill(new Route.FulfillOptions()
                    .setContentType("application/json").setBody("null")));
            page.navigate("/?device=living");
            page.locator("button.tile[data-item='clip-1']").click();

            assertThat(page.locator("#sheet-route")).hasText("Cannot plan this right now");
            assertThat(page.locator("#sheet-play")).isDisabled();
            org.assertj.core.api.Assertions.assertThat(fakeDevices.recorded("living")).isEmpty();
        }
    }

    @BrowserTest
    void anInvalidPlaybackResponseClosesTheSheetAndAllowsAnotherAttempt(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.route("**/play-attempt", route -> route.fulfill(new Route.FulfillOptions()
                    .setContentType("application/json").setBody("null")));
            page.navigate("/?device=living");
            page.locator("button.tile[data-item='clip-1']").click();
            page.locator("#sheet-play").click();

            assertThat(page.locator("#toast .toast-text")).hasText("Cannot play this");
            assertThat(page.locator("#play-sheet")).not().hasAttribute("open", "");
            assertThat(page.locator("#sheet-play")).isEnabled();
            org.assertj.core.api.Assertions.assertThat(fakeDevices.recorded("living")).isEmpty();

            page.unroute("**/play-attempt");
            page.locator("button.tile[data-item='clip-1']").click();
            page.locator("#sheet-play").click();

            await().until(() -> fakeDevices.recorded("living").stream().anyMatch(Action.OpenAppLink.class::isInstance));
            assertThat(page.locator("#toast")).containsText("Open in the YouTube app on Living Room");
        }
    }

    @BrowserTest
    void anInvalidRetryResponseShowsAFailureWithoutSendingAnotherCommand(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=bedroom");
            page.locator("button.tile[data-item='clip-1']").click();
            page.locator("#sheet-play").click();
            assertThat(page.locator("#toast .toast-text")).containsText("Next: Cast with the Default Media Receiver");
            page.route("**/play-attempt", route -> route.fulfill(new Route.FulfillOptions()
                    .setContentType("application/json").setBody("null")));

            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Try Cast with the Default Media Receiver")).click();

            assertThat(page.locator("#toast .toast-text")).hasText("Cannot play this");
            assertThat(page.locator("#play-sheet")).not().hasAttribute("open", "");
            assertThat(page.locator("#sheet-play")).isEnabled();
            org.assertj.core.api.Assertions.assertThat(fakeDevices.recorded("bedroom"))
                    .noneMatch(Action.CastLoad.class::isInstance);
        }
    }

    @BrowserTest
    void showsThePlannedRouteBeforePlayingAndPlaysWithOneTap(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");
            page.locator("button.tile[data-item='clip-1']").click();

            assertThat(page.locator("#sheet-title")).hasText("Big Buck Bunny");
            assertThat(page.locator("#sheet-route")).hasText("Play on Living Room · Open in the YouTube app");
            org.assertj.core.api.Assertions.assertThat(fakeDevices.recorded("living")).isEmpty();

            page.locator("#sheet-play").click();

            await().until(() -> fakeDevices.recorded("living").stream().anyMatch(Action.OpenAppLink.class::isInstance));
            assertThat(page.locator("#toast")).containsText("Open in the YouTube app on Living Room");
            assertThat(page.locator("#play-sheet")).not().hasAttribute("open", "");
        }
    }

    /** A TV series plays one of its episodes; the sheet says which before anything runs. */
    @BrowserTest
    void namesTheEpisodeATvSeriesPlays(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.route("**/route-preview?*", route -> route.fulfill(new Route.FulfillOptions()
                    .setContentType("application/json").setBody("""
                            {"deviceId":"living","deviceName":"Living Room","playable":true,"alternatives":[],
                             "route":{"key":"jellyfin-session","description":"Play in the open Jellyfin app",
                                      "optimistic":false},
                             "plays":"S2:E5 · <b>The Long Night</b>"}""")));
            page.navigate("/?device=living");
            page.locator("button.tile[data-item='clip-1']").click();

            assertThat(page.locator("#sheet-route")).hasText(
                    "Play S2:E5 · <b>The Long Night</b> on Living Room · Play in the open Jellyfin app");
            assertThat(page.locator("#sheet-play")).hasText("Play on Living Room");
            assertThat(page.locator("#sheet-play")).isEnabled();
        }
    }

    /** The choice holds for the other way to play that a failure offers, too. */
    @BrowserTest
    void aHalfWatchedItemStartsOverAndARetryKeepsThatChoice(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.route("**/route-preview?*", route -> resumingPreview(route));
            List<String> attempts = attempts(page);
            page.navigate("/?device=living");
            page.locator("button.tile[data-item='clip-1']").click();
            assertThat(page.locator("#sheet-play")).isEnabled();

            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Start over")).click();
            assertThat(page.locator("#toast .toast-text")).containsText("Next: Cast with the Jellyfin receiver");
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Try Cast with the Jellyfin receiver")).click();

            await().until(() -> attempts.size() == 2);
            org.assertj.core.api.Assertions.assertThat(attempts).containsExactly(
                    "source=e2e&item=clip-1&from=start",
                    "source=e2e&item=clip-1&skip=jellyfin-app&from=start");
        }
    }

    /** Play comes first and goes on where the household stopped, as ever. */
    @BrowserTest
    void playStaysTheFirstButtonAndSaysNothingAboutTheStart(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.route("**/route-preview?*", route -> resumingPreview(route));
            List<String> attempts = attempts(page);
            page.navigate("/?device=living");
            page.locator("button.tile[data-item='clip-1']").click();

            Locator buttons = page.locator("#play-sheet .sheet-actions button:visible");
            assertThat(buttons).hasText(new String[] {"Play on Living Room", "Start over"});
            page.locator("#sheet-play").click();

            await().until(() -> attempts.size() == 1);
            org.assertj.core.api.Assertions.assertThat(attempts).containsExactly("source=e2e&item=clip-1");
        }
    }

    @BrowserTest
    void keysPressedWhileAPlayStartsNeverReachTheTv(String browser) {
        assertKeysStayInTheSheetAfter("#sheet-play", browser);
    }

    @BrowserTest
    void keysPressedWhileAPlayStartsOverNeverReachTheTv(String browser) {
        assertKeysStayInTheSheetAfter("#sheet-start-over", browser);
    }

    /**
     * A TV that has to start an app first takes its time, and the pressed button takes no second press meanwhile. What
     * an impatient household presses then is not for the TV behind the sheet, and must not close the sheet either.
     */
    private void assertKeysStayInTheSheetAfter(String button, String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            noteSentKeys(page);
            page.route("**/route-preview?*", route -> resumingPreview(route));
            List<Route> attempts = new CopyOnWriteArrayList<>();
            page.route("**/play-attempt", attempts::add);
            page.navigate("/?device=living");
            Locator tile = page.locator("button.tile[data-item='clip-1']");
            tile.focus();
            page.keyboard().press("Enter");
            assertThat(page.locator(button)).isEnabled();
            page.locator(button).focus();

            page.keyboard().press("Enter");
            page.waitForCondition(() -> !attempts.isEmpty());
            pressTvKeys(page);

            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
            org.assertj.core.api.Assertions.assertThat(attempts).hasSize(1);
            assertThat(page.locator("#play-sheet")).hasAttribute("open", "");
            assertThat(page.locator("#sheet-route")).isFocused();
            attempts.getFirst().abort();
            assertThat(page.locator("#play-sheet")).isHidden();
            assertThat(tile).isFocused();
        }
    }

    /** A click leaves no keyboard focus on the line above the button. The sheet still keeps the keys, wherever they land. */
    @BrowserTest
    void keysPressedAfterAClickInTheOpenSheetNeverReachTheTv(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            noteSentKeys(page);
            List<Route> attempts = new CopyOnWriteArrayList<>();
            page.route("**/play-attempt", attempts::add);
            page.navigate("/?device=living");
            page.locator("button.tile[data-item='clip-1']").click();

            page.locator("#sheet-play").click();
            page.waitForCondition(() -> !attempts.isEmpty());
            assertThat(page.locator("#sheet-route")).not().isFocused();
            pressTvKeys(page);
            page.locator("#sheet-title").click();
            pressTvKeys(page);

            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
            org.assertj.core.api.Assertions.assertThat(attempts).hasSize(1);
            assertThat(page.locator("#play-sheet")).hasAttribute("open", "");
        }
    }

    /** Clip 1 has progress, but the YouTube app starts it wherever it likes: there is nothing to choose. */
    @BrowserTest
    void aPlayThatDoesNotResumeOffersNoStartOver(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");
            Locator startOver = page.locator("#sheet-start-over");
            page.locator("button.tile[data-item='clip-1']").click();
            assertThat(page.locator("#sheet-play")).isEnabled();
            assertThat(startOver).isHidden();

            page.route("**/devices/bedroom/route-preview?*", route -> resumingPreview(route));
            page.getByRole(AriaRole.RADIO, new Page.GetByRoleOptions().setName("Bedroom")).check();
            assertThat(startOver).isVisible();
            assertThat(startOver).isEnabled();
            page.getByRole(AriaRole.RADIO, new Page.GetByRoleOptions().setName("Speaker")).check();
            assertThat(page.locator("#sheet-route")).containsText("Cannot play on Speaker");
            assertThat(startOver).isHidden();
        }
    }

    /** An answer to a preview whose play would go on where the household stopped. */
    static void resumingPreview(Route route) {
        route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody("""
                {"deviceId":"living","deviceName":"Living Room","playable":true,"alternatives":[],"resumes":true,
                 "route":{"key":"jellyfin-app","description":"Play in Jellyfin","optimistic":false}}"""));
    }

    /** What each play asks for; every one fails, and the Jellyfin receiver would be next. */
    private static List<String> attempts(Page page) {
        List<String> attempts = new CopyOnWriteArrayList<>();
        page.route("**/play-attempt", route -> {
            attempts.add(route.request().postData());
            route.fulfill(new Route.FulfillOptions().setStatus(502).setContentType("application/json").setBody("""
                    {"played":false,"deviceId":"living","deviceName":"Living Room","message":"it did not wake up",
                     "route":{"key":"jellyfin-app","description":"Play in Jellyfin","optimistic":false},
                     "next":{"key":"cast-message:F007D354","description":"Cast with the Jellyfin receiver",
                             "optimistic":false}}"""));
        });
        return attempts;
    }

    @BrowserTest
    void hintsThatTheAppMayNotBeInstalledWhenNothingChanges(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.clock().install();
            page.navigate("/?device=living");
            page.locator("button.tile[data-item='clip-1']").click();
            page.locator("#sheet-play").click();
            assertThat(page.locator("#toast")).containsText("on Living Room");

            page.clock().runFor(5_100);

            assertThat(page.locator("#toast .toast-text"))
                    .hasText("If nothing started on Living Room, the app for this link may not be installed.");
        }
    }

    @BrowserTest
    void aFailureNamesTheFailedRouteAndOffersTheNextOne(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=bedroom");
            page.locator("button.tile[data-item='clip-1']").click();
            assertThat(page.locator("#sheet-route")).hasText("Play on Bedroom · Open in the YouTube app");

            page.locator("#sheet-play").click();

            assertThat(page.locator("#toast .toast-text")).hasText(Pattern.compile(
                    "^Open in the YouTube app failed: Bedroom refused to OpenAppLink\\. Next: Cast with the Default Media Receiver$"));
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Try Cast with the Default Media Receiver")).click();

            await().until(() -> fakeDevices.recorded("bedroom").stream().anyMatch(Action.CastLoad.class::isInstance));
            assertThat(page.locator("#toast")).containsText("Cast with the Default Media Receiver on Bedroom");
        }
    }

    @BrowserTest
    void anUnroutableDeviceExplainsWhyAndCannotPlay(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=speaker");
            page.locator("button.tile[data-item='clip-2']").click();

            assertThat(page.locator("#sheet-route")).containsText("Cannot play on Speaker");
            assertThat(page.locator("#sheet-play")).isDisabled();
        }
    }
}
