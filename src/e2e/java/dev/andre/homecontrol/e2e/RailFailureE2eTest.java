package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.BoundingBox;
import dev.andre.homecontrol.content.RailSnapshot;
import dev.andre.homecontrol.content.RailStatus;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Review finding: these tests used to all share the single "e2e/flaky" rail, so passing depended
 * on JUnit's (unspecified) method order carrying the right {@link dev.andre.homecontrol.content.RailCache}
 * state (versions, failure counts) from one test to the next rather than each test's own setup —
 * a fresh Spring context per method was tried and rejected: it reliably works in isolation but
 * this sandbox measured it flaky (10s, then even 15s and 30s Awaitility timeouts) once several
 * e2e classes' context churn piles up in one JVM. Each test below that heals a rail now drives its own
 * independent flaky rail id ({@link FakeContentSource#FLAKY_RAIL_IDS}) instead, and "flaky" itself only
 * ever fails, so no two tests' break/heal cycles or RailCache backoff state can ever interfere, with no
 * context-recreation cost at all.
 */
class RailFailureE2eTest extends E2eApplicationTest {

    private static final String SHELF = ".rail[data-rail='e2e/shelf']";
    private static final String FIRST_FILM = SHELF + " .tile[data-item='shelf-1']";
    private static final LocatorAssertions.IsInViewportOptions IN_SIGHT =
            new LocatorAssertions.IsInViewportOptions().setRatio(0.9);

    /**
     * Triggers a refresh of {@code railId} and waits for the finished snapshot it produces to reach
     * {@code status}. The version is taken before triggering: {@code refresh()} returns whatever the
     * rail holds once the fetch is handed off, and a fetch from this instant fake source can already
     * be done by then, so waiting for something newer than that return value could wait forever.
     * Comparing versions, not just the status, means a stale snapshot a previous refresh left behind
     * can never satisfy this, and skipping the "still refreshing" marker (which keeps the old status)
     * means only the fetch's own result can.
     */
    private void refreshAndAwaitFlakyStatus(String railId, RailStatus status) {
        long before = rails.snapshot("e2e", railId).map(RailSnapshot::version).orElse(-1L);
        if (rails.refresh("e2e", railId).isEmpty()) {
            throw new IllegalStateException("No e2e/" + railId + " rail entry");
        }
        await().until(() -> rails.snapshot("e2e", railId)
                .filter(s -> s.version() > before && !s.refreshing())
                .map(s -> s.status() == status)
                .orElse(false));
    }

    @BrowserTest
    void aFailedRailShowsACompactErrorWithRetryNotAGap(String browser) {
        refreshAndAwaitFlakyStatus("flaky", RailStatus.FAILED);

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/");

            Locator flaky = page.locator(".rail[data-rail='e2e/flaky']");
            assertThat(flaky).isVisible();
            assertThat(flaky).hasAttribute("data-status", "FAILED");
            assertThat(flaky).containsText("Couldn't load Flaky rail: E2E source is down");
            assertThat(page.locator(".rail-error[role='alert']")).hasCount(0); // it failed before the page opened
            assertThat(flaky.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Retry"))).isVisible();

            BoundingBox box = flaky.boundingBox();
            org.assertj.core.api.Assertions.assertThat(box).isNotNull();
            org.assertj.core.api.Assertions.assertThat(box.height).isGreaterThanOrEqualTo(80);

            assertThat(page.locator(".rail[data-rail='e2e/picks'] .tiles .tile")).hasCount(2);
        }
    }

    @BrowserTest
    void retryRecoversTheRail(String browser) {
        refreshAndAwaitFlakyStatus("flaky-2", RailStatus.FAILED);

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/");

            Locator flaky = page.locator(".rail[data-rail='e2e/flaky-2']");
            assertThat(flaky).hasAttribute("data-status", "FAILED");

            fakeContent.heal("flaky-2");
            flaky.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Retry")).click();

            // The POST returns the "refreshing" fragment; the final READY one only arrives after the
            // background fetch completes and the SSE `rail` event tells the page to re-fetch it.
            assertThat(flaky).hasAttribute("data-status", "READY", new LocatorAssertions.HasAttributeOptions().setTimeout(15_000));
            assertThat(flaky.locator(".tile")).hasCount(1);
            assertThat(flaky.locator(".tile[data-item='clip-2']")).isVisible();
        }
    }

    /**
     * The rail looks the same after a Retry that failed for the same reason again, so a message answers whoever pressed
     * it. A refresh nobody asked for fails without one.
     */
    @BrowserTest
    void aRetryThatFailsAgainSaysSo(String browser) {
        refreshAndAwaitFlakyStatus("flaky", RailStatus.FAILED);

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.clock().install();
            page.navigate("/");
            assertThat(page.locator("#connection-status")).hasText("Live updates");
            Locator retry = page.locator(".rail[data-rail='e2e/flaky'] .retry");
            Locator toast = page.locator("#toast");
            failInTheBackgroundWithoutAMessage(page);

            retry.focus();
            page.keyboard().press("Enter");

            assertThat(toast).isVisible();
            assertThat(toast.locator(".toast-text")).hasText("Couldn't load Flaky rail: E2E source is down");
            assertThat(retry).isFocused();
            page.clock().fastForward(5_000);
            failInTheBackgroundWithoutAMessage(page);
        }
    }

    /** This rail does change, but it still says only "Couldn't refresh" next to the items it kept. */
    @BrowserTest
    void aRetryThatFailsForAnotherReasonSaysWhichOne(String browser) {
        fakeContent.heal("flaky-6");
        refreshAndAwaitFlakyStatus("flaky-6", RailStatus.READY);
        fakeContent.breakFlaky("flaky-6");
        refreshAndAwaitFlakyStatus("flaky-6", RailStatus.FAILED);

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/");
            assertThat(page.locator("#connection-status")).hasText("Live updates");
            Locator rail = page.locator(".rail[data-rail='e2e/flaky-6']");
            assertThat(rail.locator(".rail-stale")).hasText("Couldn't refresh");
            fakeContent.failBecause("E2E login expired");

            rail.locator(".retry").click();

            assertThat(page.locator("#toast .toast-text")).hasText("Couldn't load Flaky rail: E2E login expired");
            assertThat(rail.locator(".tile")).hasCount(1);
        }
    }

    @BrowserTest
    void aRetryThatNeverReachedTheServerIsNotAnsweredByALaterRefresh(String browser) {
        refreshAndAwaitFlakyStatus("flaky", RailStatus.FAILED);

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.clock().install();
            page.navigate("/");
            assertThat(page.locator("#connection-status")).hasText("Live updates");
            Locator toast = page.locator("#toast");
            page.route("**/rails/e2e/flaky/refresh", Route::abort);

            page.locator(".rail[data-rail='e2e/flaky'] .retry").click();

            assertThat(toast.locator(".toast-text")).hasText("Cannot reach the server");
            page.clock().fastForward(5_000);
            failInTheBackgroundWithoutAMessage(page);
        }
    }

    /** Opens the dashboard on a shelf that failed; what the next load finds is up to the test. */
    private Page openOnTheFailedShelf(BrowserSession session) {
        Page page = session.page();
        noteSentKeys(page);
        page.navigate("/?device=living");
        assertThat(page.locator("#connection-status")).hasText("Live updates");
        return page;
    }

    /** The same with its Retry focused, for the keyboard. */
    private Page openOnTheFailedShelfsRetry(BrowserSession session) {
        Page page = openOnTheFailedShelf(session);
        page.locator(SHELF + " .retry").focus();
        return page;
    }

    private void failTheShelf() {
        fakeContent.failShelf("The shelf fell down");
        refreshAndAwaitFlakyStatus("shelf", RailStatus.FAILED);
    }

    /** With items from an earlier test it would keep them, and have its Retry in another place. */
    private void failTheEmptyShelf() {
        emptyTheShelfAgain();
        refreshAndAwaitFlakyStatus("shelf", RailStatus.READY);
        failTheShelf();
    }

    private void emptyTheShelfAgain() {
        fakeContent.healShelf();
        fakeContent.stockShelf(IntStream.empty());
    }

    /** Retry goes with the failure. Whoever pressed it on the keyboard means the page with the next key, not the TV. */
    @BrowserTest
    void aRetryThatWorksHandsTheFocusToTheFirstItem(String browser) {
        failTheEmptyShelf();
        try (BrowserSession session = open(browser)) {
            session.page().setViewportSize(390, 500);
            Page page = openOnTheFailedShelfsRetry(session);
            page.locator(SHELF + " .retry").evaluate("el => el.scrollIntoView({ block: 'end', behavior: 'instant' })");
            fakeContent.healShelf();
            fakeContent.stockShelf(1, 3);

            page.keyboard().press("Enter");

            assertThat(page.locator(FIRST_FILM)).isFocused();
            assertThat(page.locator(FIRST_FILM)).isInViewport(IN_SIGHT);
            page.keyboard().press("ArrowDown");
            page.keyboard().press("Enter");
            assertThat(page.locator("#sheet-title")).hasText("Shelf film 1");
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
        } finally {
            emptyTheShelfAgain();
        }
    }

    /** A window in the background shows no focus. Whoever comes back to it goes on where they were all the same. */
    @BrowserTest
    void aRetryThatWorksWhileAnotherWindowIsInFrontHandsTheFocusToTheFirstItemToo(String browser) {
        failTheEmptyShelf();
        try (BrowserSession session = open(browser)) {
            Page page = openOnTheFailedShelfsRetry(session);
            fakeContent.healShelf();
            fakeContent.stockShelf(1, 3);
            bringAnotherWindowToTheFront(page);

            page.keyboard().press("Enter");

            assertThat(page.locator(FIRST_FILM)).isFocused();
            page.keyboard().press("ArrowDown");
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
        } finally {
            emptyTheShelfAgain();
        }
    }

    /** The focus of a clicked button does not show until a key is pressed. In Chromium it does then, in Firefox not. */
    @Test
    void aClickedRetryPressedAgainWithTheKeyboardHandsTheFocusOnWhileAnotherWindowIsInFrontToo() {
        assumeTrue(Browsers.names().anyMatch("chromium"::equals), "Chromium is not selected for this run");
        failTheEmptyShelf();
        try (BrowserSession session = open("chromium")) {
            Page page = openOnTheFailedShelf(session);
            Locator retry = page.locator(SHELF + " .retry");
            AtomicReference<Route> request = new AtomicReference<>();
            page.route("**/rails/e2e/shelf/refresh", request::set);
            retry.click();
            page.waitForCondition(() -> request.get() != null);
            request.getAndSet(null).abort();
            assertThat(page.locator("#toast .toast-text")).hasText("Cannot reach the server");
            assertThat(retry).isFocused();
            fakeContent.healShelf();
            fakeContent.stockShelf(1, 3);

            page.keyboard().press("Enter");
            page.waitForCondition(() -> request.get() != null);
            bringAnotherWindowToTheFront(page);
            request.get().resume();

            assertThat(page.locator(FIRST_FILM)).isFocused();
        } finally {
            emptyTheShelfAgain();
        }
    }

    @BrowserTest
    void enterHeldOnRetryDoesNotGoOnToOpenTheFirstItem(String browser) {
        failTheEmptyShelf();
        try (BrowserSession session = open(browser)) {
            Page page = openOnTheFailedShelfsRetry(session);
            fakeContent.healShelf();
            fakeContent.stockShelf(1, 3);

            page.keyboard().down("Enter");
            assertThat(page.locator(SHELF + " .tile[data-item='shelf-1']")).isFocused();
            page.keyboard().down("Enter"); // a repeat, as the key is still down
            page.keyboard().up("Enter");

            assertThat(page.locator("#play-sheet")).isHidden();
        } finally {
            emptyTheShelfAgain();
        }
    }

    @BrowserTest
    void aRetryThatFailsForAnotherReasonKeepsTheFocus(String browser) {
        failTheEmptyShelf();
        try (BrowserSession session = open(browser)) {
            Page page = openOnTheFailedShelfsRetry(session);
            fakeContent.failShelf("The shelf is gone");

            page.keyboard().press("Enter");

            assertThat(page.locator(SHELF + " .rail-error")).containsText("Couldn't load Shelf: The shelf is gone");
            assertThat(page.locator(SHELF + " .retry")).isFocused();
        } finally {
            emptyTheShelfAgain();
        }
    }

    /** A rail that has nothing to show is hidden, and nothing in it can take the focus. */
    @BrowserTest
    void aRetryThatFindsNothingLeavesTheFocusWithTheRails(String browser) {
        failTheEmptyShelf();
        try (BrowserSession session = open(browser)) {
            Page page = openOnTheFailedShelfsRetry(session);
            fakeContent.healShelf();

            page.keyboard().press("Enter");

            assertThat(page.locator(SHELF)).isHidden();
            assertThat(page.locator("#rails")).isFocused();
            page.locator("#rails").dispatchEvent("blur"); // as when another window comes to the front for a while
            pressTvKeys(page);
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();

            // Someone who has moved on uses the shortcuts as ever, also after a click among the rails.
            page.locator("main h1").click();
            page.locator(".rail[data-rail='e2e/picks'] h2").click();
            page.keyboard().press("ArrowDown");
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).containsExactly("DPAD_DOWN");
        } finally {
            emptyTheShelfAgain();
        }
    }

    /** What only holds the focus does not keep it from whoever goes on with the mouse, even right there. */
    @BrowserTest
    void aClickAmongTheRailsThatHoldTheFocusGivesTheKeysBackToTheTv(String browser) {
        failTheEmptyShelf();
        try (BrowserSession session = open(browser)) {
            Page page = openOnTheFailedShelfsRetry(session);
            fakeContent.healShelf();
            page.keyboard().press("Enter");
            assertThat(page.locator("#rails")).isFocused();

            page.locator(".rail[data-rail='e2e/picks'] h2").click();
            page.keyboard().press("ArrowUp");

            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).containsExactly("DPAD_UP");
        } finally {
            emptyTheShelfAgain();
        }
    }

    /** A rail with items keeps them when it fails, and stays where it was scrolled. Its first item is out of sight then. */
    @BrowserTest
    void aRetryThatWorksOnAScrolledRailBringsItsFirstItemIntoSight(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = openOnAScrolledShelfThatFailed(session);
            page.locator(SHELF + " .retry").focus();
            // Where the item is once the script that gave it the focus is done: another change may come right after it.
            page.evaluate("""
                    () => document.addEventListener("focusin", ({ target }) => queueMicrotask(() => {
                        window.leftOfFocused = target.getBoundingClientRect().left;
                    }))""");

            page.keyboard().press("Enter");

            assertThat(page.locator(SHELF)).hasAttribute("data-status", "READY");
            assertThat(page.locator(FIRST_FILM)).isFocused();
            assertThat(page.locator(FIRST_FILM)).isInViewport(IN_SIGHT);
            org.assertj.core.api.Assertions.assertThat(((Number) page.evaluate("() => window.leftOfFocused")).doubleValue())
                    .as("its left edge right after the swap").isNotNegative();
        } finally {
            emptyTheShelfAgain();
        }
    }

    /** The shelf has films, says "Couldn't refresh", and is scrolled to its tenth; its next load works. */
    private Page openOnAScrolledShelfThatFailed(BrowserSession session) {
        fakeContent.stockShelf(1, 16);
        refreshAndAwaitFlakyStatus("shelf", RailStatus.READY);
        failTheShelf();
        Page page = openOnTheFailedShelf(session);
        assertThat(page.locator(SHELF + " .rail-stale")).hasText("Couldn't refresh");
        page.locator(SHELF + " .tile[data-item='shelf-10']")
                .evaluate("el => el.scrollIntoView({ block: 'nearest', inline: 'start', behavior: 'instant' })");
        assertThat(page.locator(FIRST_FILM)).not().isInViewport();
        fakeContent.healShelf();
        return page;
    }

    /** Nobody asked for the keyboard focus with a click: the page stays where it is, and the keys stay the TV's. */
    @BrowserTest
    void aRetryClickedOnAScrolledRailMovesNothingAndLeavesTheKeysToTheTv(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = openOnAScrolledShelfThatFailed(session);
            double scrolled = scrollLeft(page);

            page.locator(SHELF + " .retry").click();

            assertThat(page.locator(SHELF)).hasAttribute("data-status", "READY");
            assertThat(page.locator(SHELF + " .retry")).hasCount(0);
            assertTheKeysReachTheTv(page);
            org.assertj.core.api.Assertions.assertThat(scrollLeft(page)).isCloseTo(scrolled, within(1.0));
        } finally {
            emptyTheShelfAgain();
        }
    }

    private static double scrollLeft(Page page) {
        return ((Number) page.locator(SHELF + " .tiles").evaluate("el => el.scrollLeft")).doubleValue();
    }

    @BrowserTest
    void aClickedRetryThatFindsNothingLeavesTheKeysToTheTv(String browser) {
        failTheEmptyShelf();
        try (BrowserSession session = open(browser)) {
            Page page = openOnTheFailedShelf(session);
            fakeContent.healShelf();

            page.locator(SHELF + " .retry").click();

            assertThat(page.locator(SHELF)).isHidden();
            assertTheKeysReachTheTv(page);
        } finally {
            emptyTheShelfAgain();
        }
    }

    @BrowserTest
    void aClickedRetryThatFailsForAnotherReasonLeavesTheKeysToTheTv(String browser) {
        failTheEmptyShelf();
        try (BrowserSession session = open(browser)) {
            Page page = openOnTheFailedShelf(session);
            fakeContent.failShelf("The shelf is gone");

            page.locator(SHELF + " .retry").click();

            assertThat(page.locator(SHELF + " .rail-error")).containsText("Couldn't load Shelf: The shelf is gone");
            assertTheKeysReachTheTv(page);
        } finally {
            emptyTheShelfAgain();
        }
    }

    /** At once, and after a click among the rails, which must not take the keyboard focus either. */
    private static void assertTheKeysReachTheTv(Page page) {
        page.keyboard().press("ArrowDown");
        page.locator(".rail[data-rail='e2e/picks'] h2").click();
        page.keyboard().press("ArrowUp");
        org.assertj.core.api.Assertions.assertThat(sentKeys(page)).containsExactly("DPAD_DOWN", "DPAD_UP");
    }

    /** Refreshes the flaky rail as its schedule does, and waits until the page has heard that it failed again. */
    private void failInTheBackgroundWithoutAMessage(Page page) {
        refreshAndAwaitFlakyStatus("flaky", RailStatus.FAILED);
        assertThat(page.locator(".rail[data-rail='e2e/flaky']")).hasAttribute("data-version",
                String.valueOf(rails.snapshot("e2e", "flaky").map(RailSnapshot::version).orElseThrow()));
        // Asked once: a message would be there by now, and an assertion that waits would see it go away again.
        org.assertj.core.api.Assertions.assertThat(page.locator("#toast").isVisible()).isFalse();
    }

    @BrowserTest
    void aRailThatBreaksWhileTheTabIsOpenUpdatesWithoutReload(String browser) {
        fakeContent.heal("flaky-3");
        refreshAndAwaitFlakyStatus("flaky-3", RailStatus.READY);

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/");
            String url = page.url();

            Locator flaky = page.locator(".rail[data-rail='e2e/flaky-3']");
            assertThat(flaky.locator(".tile[data-item='clip-2']")).isVisible();

            fakeContent.breakFlaky("flaky-3");
            rails.refresh("e2e", "flaky-3");

            // Reaches the open tab purely through the SSE `rail` event; no navigation happens.
            assertThat(flaky.locator(".rail-stale"))
                    .hasText("Couldn't refresh", new LocatorAssertions.HasTextOptions().setTimeout(15_000));
            assertThat(flaky.locator(".tile[data-item='clip-2']")).isVisible();
            org.assertj.core.api.Assertions.assertThat(page.url()).isEqualTo(url);
        }
    }

    /**
     * An alert interrupts a screen reader. A rail that fails is worth that once; it must not interrupt again each time
     * its next refresh fails for another reason.
     */
    @BrowserTest
    void aRailInterruptsAScreenReaderOnlyWhenItNewlyFails(String browser) {
        refreshAndAwaitFlakyStatus("shelf", RailStatus.READY);
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/");
            assertThat(page.locator("#connection-status")).hasText("Live updates");
            Locator shelf = page.locator(SHELF);
            assertThat(shelf).isHidden();

            fakeContent.failShelf("The shelf fell down");
            rails.refresh("e2e", "shelf");
            assertThat(shelf.getByRole(AriaRole.ALERT)).containsText("Couldn't load Shelf: The shelf fell down");
            assertThat(page.getByRole(AriaRole.ALERT).and(page.locator(".rail-error"))).hasCount(1);

            fakeContent.failShelf("The shelf is gone");
            rails.refresh("e2e", "shelf");
            assertThat(shelf.locator(".rail-error")).containsText("Couldn't load Shelf: The shelf is gone");
            assertThat(shelf.getByRole(AriaRole.ALERT)).hasCount(0);
        } finally {
            fakeContent.healShelf();
        }
    }

    /**
     * A change to an account, or to one rail of it, replaces the whole list of rails. A rail that has failed by then
     * comes into the page with the list, and never with a fetch of its own.
     */
    @BrowserTest
    void aRailThatComesBackFailedWithTheWholeListInterruptsAScreenReaderToo(String browser) {
        refreshAndAwaitFlakyStatus("shelf", RailStatus.READY);
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/");
            assertThat(page.locator("#connection-status")).hasText("Live updates");
            AtomicReference<Route> list = new AtomicReference<>();
            page.route("**/rails", list::set);
            page.route("**/rails/e2e/shelf", Route::abort);

            fakeContent.failShelf("The shelf fell down");
            rails.railChanged("e2e", "shelf");
            page.waitForCondition(() -> list.get() != null);
            await().until(() -> shelfIs(RailStatus.FAILED));
            list.get().resume();

            assertThat(page.locator(SHELF).getByRole(AriaRole.ALERT))
                    .containsText("Couldn't load Shelf: The shelf fell down");
            assertThat(page.getByRole(AriaRole.ALERT).and(page.locator(".rail-error"))).hasCount(1);
        } finally {
            fakeContent.healShelf();
        }
    }

    /** While it loads again, a rail that had failed says nothing of how it is; failing once more is no news. */
    @BrowserTest
    void aRailThatStillFailsAfterItWasLoadedAnewDoesNotInterruptAgain(String browser) {
        fakeContent.failShelf("The shelf fell down");
        refreshAndAwaitFlakyStatus("shelf", RailStatus.FAILED);
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/");
            assertThat(page.locator("#connection-status")).hasText("Live updates");
            Locator shelf = page.locator(SHELF);

            fakeContent.holdShelf();
            rails.railChanged("e2e", "shelf");
            assertThat(shelf).hasAttribute("data-status", "LOADING");
            fakeContent.releaseShelf();
            assertThat(shelf).hasAttribute("data-status", "FAILED");

            // The page takes a refresh that changes nothing in place, and only once it is done with the last one.
            refreshAndAwaitFlakyStatus("shelf", RailStatus.FAILED);
            assertThat(shelf).hasAttribute("data-version",
                    String.valueOf(rails.snapshot("e2e", "shelf").map(RailSnapshot::version).orElseThrow()));
            assertThat(shelf.locator(".rail-error")).containsText("Couldn't load Shelf: The shelf fell down");
            assertThat(shelf.getByRole(AriaRole.ALERT)).hasCount(0);
        } finally {
            fakeContent.releaseShelf();
            fakeContent.healShelf();
        }
    }

    private boolean shelfIs(RailStatus status) {
        return rails.snapshot("e2e", "shelf").filter(shelf -> shelf.status() == status && !shelf.refreshing()).isPresent();
    }

    /**
     * Regression for rails.js's endless microtask loop: {@code htmx.ajax} without a {@code source}
     * tracks the in-flight request on {@code document.body}, so two rails refreshing back to back
     * made the second call resolve immediately, and its {@code .finally()} recursed into another
     * refetch synchronously forever, freezing the tab. Refreshing two rails at once must still leave
     * both rails updated and the page able to answer an ordinary interaction afterwards.
     */
    @BrowserTest
    void refreshingTwoRailsAtOnceKeepsThePageResponsive(String browser) {
        fakeContent.heal("flaky-4");
        fakeContent.heal("flaky-5");

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/");

            rails.refresh("e2e", "flaky-4");
            rails.refresh("e2e", "flaky-5");

            Locator flaky4 = page.locator(".rail[data-rail='e2e/flaky-4']");
            Locator flaky5 = page.locator(".rail[data-rail='e2e/flaky-5']");
            assertThat(flaky4).hasAttribute("data-status", "READY", new LocatorAssertions.HasAttributeOptions().setTimeout(15_000));
            assertThat(flaky5).hasAttribute("data-status", "READY", new LocatorAssertions.HasAttributeOptions().setTimeout(15_000));

            page.locator("#search-q").fill("bunny");
            assertThat(page.locator("#search-results .tile[data-item='clip-1']")).isVisible();
        }
    }

    @BrowserTest
    void searchResultsOpenThePlaySheet(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/");

            page.locator("#search-q").fill("bunny");
            assertThat(page.locator("#search-results .tile[data-item='clip-1']")).isVisible();
            assertThat(page.locator("#rails")).isHidden();

            page.locator("#search-results .tile[data-item='clip-1']").click();
            assertThat(page.locator("#sheet-title")).hasText("Big Buck Bunny");
            page.locator("#play-sheet .sheet-close").click();

            page.locator("#search-q").fill("");
            assertThat(page.locator("#rails")).isVisible();
        }
    }
}
