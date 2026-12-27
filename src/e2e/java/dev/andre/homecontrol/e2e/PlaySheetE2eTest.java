package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.BoundingBox;
import dev.andre.homecontrol.core.Action;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.awaitility.Awaitility.await;

class PlaySheetE2eTest extends E2eApplicationTest {

    private static final String TRY_CASTING = "Try Cast with the Jellyfin receiver";
    private static final String LATE_FAILURE = "Big Buck Bunny: Play in Jellyfin failed: it did not wake up. "
            + "Next: Cast with the Jellyfin receiver";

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
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(TRY_CASTING)).click();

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
            fail(route);
        });
        return attempts;
    }

    private static void fail(Route attempt) {
        attempt.fulfill(new Route.FulfillOptions().setStatus(502).setContentType("application/json").setBody("""
                {"played":false,"deviceId":"living","deviceName":"Living Room","message":"it did not wake up",
                 "route":{"key":"jellyfin-app","description":"Play in Jellyfin","optimistic":false},
                 "next":{"key":"cast-message:F007D354","description":"Cast with the Jellyfin receiver",
                         "optimistic":false}}"""));
    }

    private static void succeed(Route attempt) {
        attempt.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody("""
                {"played":true,"deviceId":"living","deviceName":"Living Room","message":"Play in Jellyfin",
                 "route":{"key":"jellyfin-app","description":"Play in Jellyfin","optimistic":false}}"""));
    }

    /** From here on the server answers no play until the test does, with what this returns. */
    private static List<Route> holdAttempts(Page page) {
        List<Route> attempts = new CopyOnWriteArrayList<>();
        page.route("**/play-attempt", attempts::add);
        return attempts;
    }

    private static void openSheet(Page page, String item) {
        page.locator("button.tile[data-item='" + item + "']").click();
        assertThat(page.locator("#sheet-play")).isEnabled();
    }

    private static Route playAndCloseTheSheet(Page page, List<Route> attempts) {
        int before = attempts.size();
        page.locator("#sheet-play").click();
        page.waitForCondition(() -> attempts.size() > before);
        page.locator("#play-sheet .sheet-close").click();
        assertThat(page.locator("#play-sheet")).isHidden();
        return attempts.getLast();
    }

    /** Sintel's sheet is open and ready, and it shows {@code message} where it covers nothing of the sheet. */
    private static void assertSintelsSheetShows(Page page, String message) {
        assertThat(page.locator("#play-sheet .toast-text")).hasText(message);
        assertThat(page.locator("#sheet-title")).hasText("Sintel");
        // A trial clicks nothing, but fails when the element cannot be seen there or something else would take the click.
        Locator.ClickOptions trial = new Locator.ClickOptions().setTrial(true);
        for (String part : List.of(".toast-text", ".toast-close", ".sheet-close", "#sheet-title", "#sheet-play")) {
            page.locator("#play-sheet " + part).click(trial);
        }
    }

    /** A cast can take 20 seconds: time enough to close the sheet and to open the next title's. */
    @BrowserTest
    void aLateAnswerLeavesTheNextTitlesSheetOpenAndIsShownInIt(String browser) {
        assertLateAnswersAreShownInTheNextTitlesSheet(browser, "default");
    }

    /** Cyberpunk cuts the sheet to a shape, and with it all that the sheet shows outside its own box. */
    @BrowserTest
    void aLateAnswerIsShownInASheetThatItsThemeCutsToAShape(String browser) {
        assertLateAnswersAreShownInTheNextTitlesSheet(browser, "cyberpunk");
    }

    private void assertLateAnswersAreShownInTheNextTitlesSheet(String browser, String theme) {
        Map<String, Consumer<Route>> answers = Map.of(
                "Big Buck Bunny: Play in Jellyfin on Living Room", PlaySheetE2eTest::succeed,
                LATE_FAILURE, PlaySheetE2eTest::fail,
                "Big Buck Bunny: Cannot reach the server", Route::abort,
                "Big Buck Bunny: Cannot play this", route -> route.fulfill(new Route.FulfillOptions()
                        .setContentType("application/json").setBody("null")));
        try (BrowserSession session = open(browser)) {
            session.context().addInitScript("localStorage.setItem('homecontrol.theme.v1', '" + theme + "')");
            Page page = session.page();
            List<Route> attempts = holdAttempts(page);
            answers.forEach((message, answer) -> {
                page.navigate("/?device=living");
                openSheet(page, "clip-1");
                Route late = playAndCloseTheSheet(page, attempts);
                openSheet(page, "clip-2");

                answer.accept(late);

                assertSintelsSheetShows(page, message);
                page.locator("#play-sheet .sheet-close").click();
                assertThat(page.locator("body > #toast .toast-text")).hasText(message);
            });
        }
    }

    /** A sheet that asks for a link fills a phone's screen, so the message pushes the sheet's close button down. */
    @BrowserTest
    void reachingForTheCloseButtonAsALateFailureArrivesPlaysNothing(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            List<Route> attempts = holdAttempts(page);
            for (int height : new int[] {664, 844}) {
                page.setViewportSize(390, height);
                Route late = openTheSheetThatAsksForALinkDuringAPlay(page, attempts);
                int played = attempts.size();
                BoundingBox close = page.locator("#play-sheet .sheet-close").boundingBox();

                fail(late);

                Locator offer = page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(TRY_CASTING));
                assertThat(offer).isVisible();
                // How far down depends on the screen and the fonts, but it stays in its column, and the offer out of it.
                BoundingBox offered = offer.boundingBox();
                org.assertj.core.api.Assertions.assertThat(offered.x + offered.width).isLessThanOrEqualTo(close.x);
                page.mouse().click(close.x + close.width / 2, close.y + close.height / 2);
                assertThat(page.locator("#toast .toast-text")).not().containsText("Starting playback…");
                org.assertj.core.api.Assertions.assertThat(attempts).hasSize(played);
            }
        }
    }

    @BrowserTest
    void aMessageIsInSightAlsoWhenTheSheetIsScrolledDown(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.setViewportSize(844, 390);
            Route late = openTheSheetThatAsksForALinkDuringAPlay(page, holdAttempts(page));
            page.locator("#sheet-pin-submit").scrollIntoViewIfNeeded();
            assertThat(page.locator("#sheet-title")).not().isInViewport();

            fail(late);

            assertThat(page.locator("#play-sheet .toast-text")).isInViewport(
                    new LocatorAssertions.IsInViewportOptions().setRatio(1));
        }
    }

    /** Clip 1 still has no answer, and Netflix only opens its app for the next title. */
    private static Route openTheSheetThatAsksForALinkDuringAPlay(Page page, List<Route> attempts) {
        page.navigate("/?device=living");
        openSheet(page, "clip-1");
        Route held = playAndCloseTheSheet(page, attempts);
        page.locator("#search-q").fill("Launcher");
        openSheet(page, "launcher-1");
        assertThat(page.locator("#sheet-pin")).isVisible();
        return held;
    }

    /** The offer is about the first title, wherever it is taken, and the sheet goes on being about its own. */
    @BrowserTest
    void anotherWayToPlayTheFirstTitleLeavesTheNextTitlesSheetAlone(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            List<Route> attempts = holdAttempts(page);
            page.navigate("/?device=living");
            openSheet(page, "clip-1");
            Route first = playAndCloseTheSheet(page, attempts);
            openSheet(page, "clip-2");
            fail(first);

            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(TRY_CASTING)).click();
            page.waitForCondition(() -> attempts.size() == 2);
            assertSintelsSheetShows(page, "Big Buck Bunny: Starting playback…");
            assertThat(page.locator("#sheet-play")).hasText("Play on Living Room");
            succeed(attempts.getLast());
            assertSintelsSheetShows(page, "Big Buck Bunny: Play in Jellyfin on Living Room");

            page.locator("#sheet-play").click();
            page.waitForCondition(() -> attempts.size() == 3);
            succeed(attempts.getLast());
            assertThat(page.locator("#play-sheet")).isHidden();
            assertThat(page.locator("body > #toast .toast-text")).hasText("Play in Jellyfin on Living Room");
            org.assertj.core.api.Assertions.assertThat(attempts).extracting(route -> route.request().postData())
                    .containsExactly("source=e2e&item=clip-1", "source=e2e&item=clip-1&skip=jellyfin-app",
                            "source=e2e&item=clip-2");
        }
    }

    /** No sheet is open to say it, and a cast takes its time. */
    @BrowserTest
    void anotherWayToPlaySaysThatItIsStartingUntilItHasItsAnswer(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.clock().install();
            List<Route> attempts = holdAttempts(page);
            page.navigate("/?device=living");
            openSheet(page, "clip-1");
            page.locator("#sheet-play").click();
            page.waitForCondition(() -> attempts.size() == 1);
            fail(attempts.getLast());

            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(TRY_CASTING)).click();
            page.waitForCondition(() -> attempts.size() == 2);

            Locator message = page.locator("#toast .toast-text");
            assertThat(message).hasText("Starting playback…");
            assertThat(page.locator("#toast .toast-action")).isHidden();
            assertThat(page.locator("#toast-status")).hasText("Starting playback…");
            assertThat(page.locator("#toast-alert")).hasText("");
            page.clock().fastForward(20_000);
            assertThat(message).isVisible();
            succeed(attempts.getLast());
            assertThat(message).hasText("Play in Jellyfin on Living Room");
            page.clock().fastForward(5_000);
            assertThat(message).isHidden();
        }
    }

    /** The first title may have opened nothing. Said now, that would take the place of the play that is starting. */
    @BrowserTest
    void theHintAboutAnEarlierPlayDoesNotHideThatAnotherIsStarting(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.clock().install();
            page.navigate("/?device=living");
            openSheet(page, "clip-1");
            page.locator("#sheet-play").click();
            Locator message = page.locator("#toast .toast-text");
            assertThat(message).hasText("Open in the YouTube app on Living Room");
            List<Route> attempts = holdAttempts(page);
            openSheet(page, "clip-2");
            page.locator("#sheet-play").click();
            page.waitForCondition(() -> attempts.size() == 1);
            fail(attempts.getLast());
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(TRY_CASTING)).click();
            page.waitForCondition(() -> attempts.size() == 2);

            page.clock().runFor(5_100);

            assertThat(message).hasText("Starting playback…");
            assertThat(message).isVisible();
        }
    }

    @BrowserTest
    void aLateAnswerToAnOfferTakenOnThePageLeavesTheNextTitlesSheetOpen(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            List<Route> attempts = holdAttempts(page);
            page.navigate("/?device=living");
            openSheet(page, "clip-1");
            page.locator("#sheet-play").click();
            page.waitForCondition(() -> attempts.size() == 1);
            fail(attempts.getLast());
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(TRY_CASTING)).click();
            page.waitForCondition(() -> attempts.size() == 2);
            openSheet(page, "clip-2");

            fail(attempts.getLast());

            assertSintelsSheetShows(page, LATE_FAILURE);
        }
    }

    /** Without the title this would read as if the one that plays now had failed, and its button starts the other one. */
    @BrowserTest
    void aLateAnswerOnThePageNamesItsTitleOnceAnotherWasStarted(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            List<Route> attempts = holdAttempts(page);
            page.navigate("/?device=living");
            openSheet(page, "clip-1");
            Route late = playAndCloseTheSheet(page, attempts);
            openSheet(page, "clip-2");
            page.locator("#sheet-play").click();
            page.waitForCondition(() -> attempts.size() == 2);
            succeed(attempts.getLast());
            Locator message = page.locator("body > #toast .toast-text");
            assertThat(message).hasText("Play in Jellyfin on Living Room");

            fail(late);

            assertThat(message).hasText(LATE_FAILURE);
        }
    }

    /** The docked remote becomes a dialog above the sheet when the window gets too narrow to have it beside the page. */
    @BrowserTest
    void aLateAnswerIsShownInTheRemoteThatCoversTheNextTitlesSheet(String browser) {
        try (BrowserSession session = Browsers.openDesktop(browser, baseUrl(), traceName)) {
            Page page = session.page();
            page.setViewportSize(1440, 900);
            List<Route> attempts = holdAttempts(page);
            page.navigate("/?device=living&remote=open");
            openSheet(page, "clip-1");
            Route late = playAndCloseTheSheet(page, attempts);
            openSheet(page, "clip-2");
            narrowUntilTheRemoteCoversTheSheet(page);

            fail(late);

            assertThat(page.locator("#remote-drawer .toast-text")).hasText(LATE_FAILURE);
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName(TRY_CASTING))
                    .click(new Locator.ClickOptions().setTrial(true));
        }
    }

    /** Behind the sheet, which still covers the page, nobody could read the message or press its button. */
    @BrowserTest
    void aMessageInTheRemoteMovesIntoTheSheetThatIsLeftWhenTheRemoteGoes(String browser) {
        try (BrowserSession session = Browsers.openDesktop(browser, baseUrl(), traceName)) {
            Page page = session.page();
            page.setViewportSize(1440, 900);
            List<Route> attempts = holdAttempts(page);
            page.navigate("/?device=living&remote=open");
            openSheet(page, "clip-1");
            Route late = playAndCloseTheSheet(page, attempts);
            openSheet(page, "clip-2");
            narrowUntilTheRemoteCoversTheSheet(page);
            fail(late);
            assertThat(page.locator("#remote-drawer .toast-text")).hasText(LATE_FAILURE);

            page.setViewportSize(1440, 900);

            assertSintelsSheetShows(page, LATE_FAILURE);

            narrowUntilTheRemoteCoversTheSheet(page);
            assertThat(page.locator("#remote-drawer .toast-text")).hasText(LATE_FAILURE);
            page.locator("#remote-drawer .drawer-close").click();

            assertSintelsSheetShows(page, LATE_FAILURE);

            page.locator("#play-sheet .sheet-close").click();

            assertThat(page.locator("body > #toast .toast-text")).hasText(LATE_FAILURE);
        }
    }

    private static void narrowUntilTheRemoteCoversTheSheet(Page page) {
        page.setViewportSize(800, 900);
        page.waitForFunction("() => document.getElementById('remote-drawer').matches(':modal')");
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
