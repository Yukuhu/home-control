package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.options.ReducedMotion;
import dev.andre.homecontrol.content.RailSnapshot;
import dev.andre.homecontrol.content.SourcePreferencesService;
import dev.andre.homecontrol.core.content.SourcePreferences;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

/**
 * A rail refreshes in the background while someone scrolls through it. Every refresh used to replace the rail twice,
 * once for its "refreshing" marker and once for its result, so the rail jumped back to its first tile, keyboard focus
 * fell to the page and the artwork loaded again, even when nothing had changed.
 */
class RailRefreshE2eTest extends E2eApplicationTest {

    private static final String SHELF = ".rail[data-rail='e2e/shelf']";
    private static final String FOCUSED_ITEM = "shelf-10";
    private static final Pattern REFRESHING = Pattern.compile("\\brefreshing\\b");
    private static final LocatorAssertions.IsInViewportOptions WHOLE =
            new LocatorAssertions.IsInViewportOptions().setRatio(0.99);

    @Autowired
    private SourcePreferencesService sourcePreferences;

    @AfterEach
    void letTheShelfLoadAgain() {
        fakeContent.releaseShelf();
    }

    private RailSnapshot shelf() {
        return rails.snapshot("e2e", "shelf").orElseThrow(() -> new IllegalStateException("No e2e/shelf rail entry"));
    }

    /** Refreshes the shelf and waits for the result, past its "refreshing" marker; answers the result's version. */
    private long refreshShelf() {
        long before = shelf().version();
        rails.refresh("e2e", "shelf");
        return resultAfter(before);
    }

    private long resultAfter(long before) {
        return await().until(this::shelf, shelf -> shelf.version() > before && !shelf.refreshing()).version();
    }

    private static Locator film(Page page, String item) {
        return page.locator(SHELF + " .tile[data-item='" + item + "']");
    }

    private static void openDashboard(Page page) {
        page.navigate("/?device=living");
        assertThat(page.locator("#connection-status")).hasText("Live updates");
    }

    /** Instant, not the rails' smooth scrolling, so the position has landed before the test reads it. */
    private static void scrollTo(Locator tile) {
        tile.evaluate("el => el.scrollIntoView({ block: 'nearest', inline: 'start', behavior: 'instant' })");
    }

    /** Opens the dashboard on a live stream, with the shelf scrolled to its tenth film and that film focused. */
    private static void openScrolledAndFocused(Page page) {
        openDashboard(page);
        Locator tile = film(page, FOCUSED_ITEM);
        scrollTo(tile);
        tile.evaluate("el => el.focus({ preventScroll: true })");
        assertThat(tile).isFocused();
    }

    private static double scrollLeft(Page page) {
        return ((Number) page.locator(SHELF + " .tiles").evaluate("el => el.scrollLeft")).doubleValue();
    }

    private static double scrollTop(Page page) {
        return ((Number) page.evaluate("() => window.scrollY")).doubleValue();
    }

    private static List<String> railFetches(Page page) {
        List<String> fetches = new CopyOnWriteArrayList<>();
        page.onRequest(request -> {
            if (request.url().contains("/rails/e2e/shelf")) {
                fetches.add(request.url());
            }
        });
        return fetches;
    }

    @BrowserTest
    void aRefreshThatChangesNothingLeavesTheRailWhereItWas(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            List<String> fetches = railFetches(page);
            openScrolledAndFocused(page);
            double scrolled = scrollLeft(page);
            org.assertj.core.api.Assertions.assertThat(scrolled).as("the shelf scrolled to its tenth film").isPositive();
            page.locator(SHELF).evaluate("el => el.dataset.probe = 'the element from before the refresh'");

            long version = refreshShelf();

            assertThat(page.locator(SHELF)).hasAttribute("data-version", String.valueOf(version));
            assertThat(page.locator(SHELF)).not().hasClass(REFRESHING);
            assertThat(page.locator(SHELF)).hasAttribute("data-probe", "the element from before the refresh");
            org.assertj.core.api.Assertions.assertThat(fetches).as("nothing to fetch").isEmpty();
            org.assertj.core.api.Assertions.assertThat(scrollLeft(page)).isCloseTo(scrolled, within(1.0));
            assertThat(film(page, FOCUSED_ITEM)).isFocused();
        }
    }

    @BrowserTest
    void aRefreshThatChangesTheItemsKeepsTheScrollPositionAndTheFocusedFilm(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            List<String> fetches = railFetches(page);
            openScrolledAndFocused(page);
            double scrolled = scrollLeft(page);
            org.assertj.core.api.Assertions.assertThat(scrolled).as("the shelf scrolled to its tenth film").isPositive();

            // A new film at the front moves every other one along by a tile.
            fakeContent.stockShelf(0, 16);
            long version = refreshShelf();

            assertThat(page.locator(SHELF)).hasAttribute("data-version", String.valueOf(version));
            assertThat(page.locator(SHELF + " .tile")).hasCount(17);
            org.assertj.core.api.Assertions.assertThat(fetches).as("one fetch, for the new items").hasSize(1);
            org.assertj.core.api.Assertions.assertThat(scrollLeft(page)).isCloseTo(scrolled, within(1.0));
            assertThat(film(page, FOCUSED_ITEM)).isFocused();
        }
    }

    /** A new film at the front pushes the one with the focus over the edge. */
    @BrowserTest
    void aFocusedFilmThatNewOnesPushOverTheEdgeIsBroughtBackIntoView(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openScrolledAndFocused(page);
            page.keyboard().press("Tab");
            assertThat(film(page, "shelf-11")).isFocused();
            assertThat(film(page, "shelf-11")).isInViewport(WHOLE);

            fakeContent.stockShelf(0, 16);
            refreshShelf();

            assertThat(page.locator(SHELF + " .tile")).hasCount(17);
            assertThat(film(page, "shelf-11")).isFocused();
            assertThat(film(page, "shelf-11")).isInViewport(WHOLE);
        }
    }

    /** The shelf stops only at the start of a film. Here that leaves the last one in it cut off at the other end. */
    @BrowserTest
    void aFocusedFilmIsBroughtIntoViewAlsoWhereTheRailEndsInTheMiddleOfOne(String browser) {
        fakeContent.stockShelf(1, 24);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.setViewportSize(900, 700);
            openScrolledAndFocused(page);
            film(page, "shelf-14").focus();
            assertThat(film(page, "shelf-14")).isInViewport(WHOLE);
            assertThat(film(page, "shelf-15")).isInViewport();
            assertThat(film(page, "shelf-15")).not().isInViewport(WHOLE);

            fakeContent.stockShelf(0, 24);
            refreshShelf();

            assertThat(page.locator(SHELF + " .tile")).hasCount(25);
            assertThat(film(page, "shelf-14")).isFocused();
            assertThat(film(page, "shelf-14")).isInViewport(WHOLE);
        }
    }

    /** The rails scroll smoothly to a film that Tab leads to. This is how it is before the shelf has moved. */
    @BrowserTest
    void aFocusedFilmThatTheRailStillScrollsToIsBroughtIntoView(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openDashboard(page);
            scrollTo(film(page, "shelf-1"));
            film(page, FOCUSED_ITEM).evaluate("el => el.focus({ preventScroll: true })");
            assertThat(film(page, FOCUSED_ITEM)).not().isInViewport();

            fakeContent.stockShelf(1, 17);
            refreshShelf();

            assertThat(page.locator(SHELF + " .tile")).hasCount(17);
            assertThat(film(page, FOCUSED_ITEM)).isFocused();
            assertThat(film(page, FOCUSED_ITEM)).isInViewport(WHOLE);
        }
    }

    /** The focus that the mouse gives does not show, so whoever holds it would only see the rail jump. */
    @BrowserTest
    void aFilmFocusedWithTheMouseThatNewOnesPushOverTheEdgeIsNotScrolledTo(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            // Without it the rails scroll smoothly, and an unwanted scroll would only have begun when the test looks.
            page.emulateMedia(new Page.EmulateMediaOptions().setReducedMotion(ReducedMotion.REDUCE));
            openDashboard(page);
            scrollTo(film(page, FOCUSED_ITEM));
            // Pressed on the film and let go elsewhere: a click would open the play sheet.
            film(page, "shelf-11").hover();
            page.mouse().down();
            page.locator(SHELF + " h2").hover();
            page.mouse().up();
            assertThat(film(page, "shelf-11")).isFocused();
            double scrolled = scrollLeft(page);

            fakeContent.stockShelf(0, 16);
            refreshShelf();

            assertThat(page.locator(SHELF + " .tile")).hasCount(17);
            assertThat(film(page, "shelf-11")).isFocused();
            org.assertj.core.api.Assertions.assertThat(scrollLeft(page)).isCloseTo(scrolled, within(1.0));
        }
    }

    /** Someone looks at the start of the rail while the tenth film, far off to the right, still has the focus. */
    @BrowserTest
    void aFocusedFilmOutOfSightGetsTheFocusBackWithoutBeingScrolledTo(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            // Without it the rails scroll smoothly, and an unwanted scroll would only have begun when the test looks.
            page.emulateMedia(new Page.EmulateMediaOptions().setReducedMotion(ReducedMotion.REDUCE));
            openScrolledAndFocused(page);
            page.locator(SHELF + " .tiles").evaluate("el => el.scrollTo({ left: 0, behavior: 'instant' })");

            fakeContent.stockShelf(1, 15);
            refreshShelf();

            assertThat(page.locator(SHELF + " .tile")).hasCount(15);
            assertThat(film(page, FOCUSED_ITEM)).isFocused();
            assertThat(film(page, FOCUSED_ITEM)).not().isInViewport();
        }
    }

    /** Someone at the keyboard has read on in the rails above, until only the top of their film still shows. */
    @BrowserTest
    void aFocusedFilmThatSomeoneHasReadOnFromLeavesThePageWhereItIs(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openScrolledAndFocused(page);
            film(page, FOCUSED_ITEM).evaluate(
                    "el => window.scrollBy({ top: el.getBoundingClientRect().top + 30 - window.innerHeight })");
            assertThat(film(page, FOCUSED_ITEM)).isInViewport();
            assertThat(film(page, FOCUSED_ITEM)).not().isInViewport(WHOLE);
            double readTo = scrollTop(page);

            fakeContent.stockShelf(1, 17);
            refreshShelf();

            assertThat(page.locator(SHELF + " .tile")).hasCount(17);
            assertThat(film(page, FOCUSED_ITEM)).isFocused();
            org.assertj.core.api.Assertions.assertThat(scrollTop(page)).isCloseTo(readTo, within(1.0));
        }
    }

    @BrowserTest
    void theFilmInThePlaceOfAFocusedOneThatIsGoneGetsTheFocus(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openScrolledAndFocused(page);

            fakeContent.stockShelf(IntStream.rangeClosed(1, 16).filter(number -> number != 10));
            refreshShelf();

            assertThat(film(page, FOCUSED_ITEM)).hasCount(0);
            assertThat(film(page, "shelf-11")).isFocused();

            // Fewer films than places before it: the last one.
            fakeContent.stockShelf(1, 5);
            refreshShelf();

            assertThat(film(page, "shelf-11")).hasCount(0);
            assertThat(film(page, "shelf-5")).isFocused();
        }
    }

    /** Someone who moves on while the new items are on their way is not taken back to where they were. */
    @BrowserTest
    void aRailReplacedAfterSomeoneMovedOnLeavesThemWhereTheyAre(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openScrolledAndFocused(page);
            double before = scrollLeft(page);
            AtomicReference<Route> fetch = holdFetch(page, "/rails/e2e/shelf");
            fakeContent.stockShelf(0, 16);
            refreshShelf();
            page.waitForCondition(() -> fetch.get() != null);

            scrollTo(film(page, "shelf-3"));
            double moved = scrollLeft(page);
            org.assertj.core.api.Assertions.assertThat(moved).isPositive().isLessThan(before);
            page.locator("#search-q").focus();
            fetch.get().resume();

            assertThat(page.locator(SHELF + " .tile")).hasCount(17);
            org.assertj.core.api.Assertions.assertThat(scrollLeft(page)).isCloseTo(moved, within(1.0));
            assertThat(page.locator("#search-q")).isFocused();
        }
    }

    /** The page's next request to {@code path}, once it makes it; the test answers it. Later ones reach the server. */
    private static AtomicReference<Route> holdFetch(Page page, String path) {
        AtomicReference<Route> held = new AtomicReference<>();
        page.route("**" + path, route -> {
            if (!held.compareAndSet(null, route)) {
                route.resume();
            }
        });
        return held;
    }

    /** Lets the page note which results for the shelf it heard of, and which elements htmx has finished swapping in. */
    private static void watchTheShelf(Page page) {
        page.evaluate("""
                async () => {
                    window.shelfVersions = [];
                    window.settled = [];
                    const { on } = await import("/js/events.js");
                    on("rail", (event) => {
                        if (event.railId === "shelf") window.shelfVersions.push(String(event.version));
                    });
                    document.addEventListener("htmx:afterSettle", (event) => window.settled.push(event.target.id));
                }
                """);
    }

    /** Lets the shelf's running load end, and waits until the page has heard its result; answers the result's version. */
    private String letThePageHearTheResult(Page page) {
        long running = shelf().version();
        fakeContent.letShelfLoad();
        String version = String.valueOf(resultAfter(running));
        page.waitForFunction("version => window.shelfVersions.includes(version)", version);
        return version;
    }

    /** Waits until htmx is done with the element {@code id}, and then for the shelf to show the result. */
    private static void assertTheShelfShowsTheResult(Page page, String id, String version) {
        page.waitForFunction("id => window.settled.includes(id)", id);
        assertThat(page.locator(SHELF)).hasAttribute("data-version", version);
        assertThat(page.locator(SHELF)).not().hasClass(REFRESHING);
    }

    /**
     * htmx gives a new element its class twice, the second time 20 ms after the swap unless told otherwise. A result
     * applied in between lost to it: the rail said it was refreshing until its next refresh, minutes later.
     */
    @BrowserTest
    void aResultThatArrivesWhileItsRailIsFetchedEndsTheRefreshing(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openDashboard(page);
            watchTheShelf(page);
            AtomicReference<Route> fetch = holdFetch(page, "/rails/e2e/shelf");
            fakeContent.holdShelf();
            fakeContent.stockShelf(0, 16);
            rails.refresh("e2e", "shelf");
            rails.refresh("e2e", "shelf"); // While the first load runs, so a second one follows it.
            fakeContent.letShelfLoad();
            page.waitForCondition(() -> fetch.get() != null);

            // The answer to the page is from the time when the second load runs, and arrives after that load's result.
            await().until(() -> shelf().refreshing());
            APIResponse whileRefreshing = fetch.get().fetch();
            String version = letThePageHearTheResult(page);
            fetch.get().fulfill(new Route.FulfillOptions().setResponse(whileRefreshing));

            assertTheShelfShowsTheResult(page, "rail-e2e-shelf", version);
            assertThat(page.locator(SHELF + " .tile")).hasCount(17);
        }
    }

    /** The same for the whole list of rails, which the page fetches when a rail comes or goes. */
    @BrowserTest
    void aResultThatArrivesWhileTheListOfRailsIsFetchedEndsTheRefreshing(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openDashboard(page);
            watchTheShelf(page);
            AtomicReference<Route> fetch = holdFetch(page, "/rails");
            fakeContent.holdShelf();
            rails.refresh("e2e", "shelf");
            assertThat(page.locator(SHELF)).hasClass(REFRESHING);
            rails.railChanged("e2e", "picks");
            page.waitForCondition(() -> fetch.get() != null);

            APIResponse whileRefreshing = fetch.get().fetch();
            String version = letThePageHearTheResult(page);
            fetch.get().fulfill(new Route.FulfillOptions().setResponse(whileRefreshing));

            assertTheShelfShowsTheResult(page, "rails", version);
        }
    }

    /** Runs {@code change}, and waits until the page has replaced its whole list of rails because of it. */
    private static void replaceTheList(Page page, Runnable change) {
        Locator list = page.locator("#rails");
        list.evaluate("el => { el.dataset.probe = 'the list from before'; }");
        change.run();
        assertThat(list).not().hasAttribute("data-probe", "the list from before");
    }

    private void hideRail(String rail) {
        sourcePreferences.update(preferences -> preferences.withRailVisible("e2e/" + rail, false));
    }

    private static Locator railsIn(Page page, String... rails) {
        return page.locator(Stream.of(rails).map(rail -> ".rail[data-rail='e2e/" + rail + "']")
                .collect(Collectors.joining(", ")));
    }

    /** Someone hides two rails one after the other, and the page asks for the list before the second is hidden. */
    @BrowserTest
    void aSecondChangeToTheListOfRailsIsShownWhenItComesWhileTheFirstIsFetched(String browser) {
        SourcePreferences original = sourcePreferences.current();
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openDashboard(page);
            page.evaluate("""
                    async () => {
                        window.lists = [];
                        const { on } = await import("/js/events.js");
                        on("rails", ({ rails }) => window.lists.push(rails));
                    }
                    """);
            AtomicReference<Route> fetch = holdFetch(page, "/rails");
            hideRail("flaky-4");
            page.waitForCondition(() -> fetch.get() != null);
            APIResponse afterTheFirst = fetch.get().fetch();
            hideRail("flaky-5");
            page.waitForFunction("() => window.lists.some((rails) => !rails.includes('e2e/flaky-5'))");

            fetch.get().fulfill(new Route.FulfillOptions().setResponse(afterTheFirst));

            assertThat(railsIn(page, "flaky-4", "flaky-5")).hasCount(0);
            assertThat(railsIn(page, "flaky-3", "flaky-6")).hasCount(2);
        } finally {
            sourcePreferences.update(ignored -> original);
        }
    }

    /** An answer that does not come, or does not show the change, is not asked for over and over. */
    @BrowserTest
    void theListOfRailsIsFetchedOnceForAChange(String browser) {
        SourcePreferences original = sourcePreferences.current();
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openDashboard(page);
            APIResponse before = page.request().get(baseUrl() + "/rails");
            AtomicInteger fetches = new AtomicInteger();
            AtomicBoolean down = new AtomicBoolean(true);
            page.route("**/rails", route -> {
                fetches.incrementAndGet();
                if (down.get()) {
                    route.abort();
                } else {
                    route.fulfill(new Route.FulfillOptions().setResponse(before));
                }
            });

            hideRail("flaky-4");
            page.waitForCondition(() -> fetches.get() == 1);
            page.waitForTimeout(500);
            org.assertj.core.api.Assertions.assertThat(fetches).as("after a fetch that failed").hasValue(1);

            down.set(false);
            hideRail("flaky-5");
            page.waitForCondition(() -> fetches.get() == 2);
            page.waitForTimeout(500);
            org.assertj.core.api.Assertions.assertThat(fetches).as("after an old list").hasValue(2);
        } finally {
            sourcePreferences.update(ignored -> original);
        }
    }

    /** One rail that changes, such as an edited workflow's, replaces them all. */
    @BrowserTest
    void aChangeToTheListOfRailsLeavesEveryoneWhereTheyWere(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            noteSentKeys(page);
            openScrolledAndFocused(page);
            double scrolled = scrollLeft(page);
            org.assertj.core.api.Assertions.assertThat(scrolled).as("the shelf scrolled to its tenth film").isPositive();
            Locator picked = page.locator(".rail[data-rail='e2e/picks'] .tile[data-item='clip-2']");
            picked.evaluate("el => el.focus({ preventScroll: true })");

            replaceTheList(page, () -> rails.railChanged("e2e", "flaky"));

            assertThat(picked).isFocused();
            org.assertj.core.api.Assertions.assertThat(scrollLeft(page)).isCloseTo(scrolled, within(1.0));
            page.keyboard().press("ArrowDown");
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
        }
    }

    /** The rail that caused the change has no items at first. It holds the focus until it has them again. */
    @BrowserTest
    void aRailThatLoadsAnewTakesWhoeverWasInItBack(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            noteSentKeys(page);
            openScrolledAndFocused(page);
            double scrolled = scrollLeft(page);
            fakeContent.holdShelf();

            replaceTheList(page, () -> rails.railChanged("e2e", "shelf"));

            assertThat(page.locator(SHELF)).hasAttribute("data-status", "LOADING");
            assertThat(page.locator(SHELF)).isFocused();
            pressTvKeys(page);
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
            fakeContent.releaseShelf();

            assertThat(film(page, FOCUSED_ITEM)).isFocused();
            org.assertj.core.api.Assertions.assertThat(scrollLeft(page)).isCloseTo(scrolled, within(1.0));
        }
    }

    @BrowserTest
    void aRailThatLoadsAnewAndFailsTakesThemBackAfterARetry(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openScrolledAndFocused(page);
            double scrolled = scrollLeft(page);
            fakeContent.failShelf("The shelf fell down");

            replaceTheList(page, () -> rails.railChanged("e2e", "shelf"));

            assertThat(page.locator(SHELF)).hasAttribute("data-status", "FAILED");
            assertThat(page.locator(SHELF + " .retry")).isFocused();
            fakeContent.healShelf();
            page.keyboard().press("Enter");

            assertThat(film(page, FOCUSED_ITEM)).isFocused();
            org.assertj.core.api.Assertions.assertThat(scrollLeft(page)).isCloseTo(scrolled, within(1.0));
        } finally {
            fakeContent.healShelf();
        }
    }

    @BrowserTest
    void aRailThatLoadsAnewLeavesSomeoneWhoMovedOnAlone(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openScrolledAndFocused(page);
            double scrolled = scrollLeft(page);
            fakeContent.holdShelf();
            replaceTheList(page, () -> rails.railChanged("e2e", "shelf"));
            assertThat(page.locator(SHELF)).hasAttribute("data-status", "LOADING");

            page.locator("#search-q").focus();
            fakeContent.releaseShelf();

            assertThat(film(page, FOCUSED_ITEM)).isVisible();
            org.assertj.core.api.Assertions.assertThat(scrollLeft(page)).isCloseTo(scrolled, within(1.0));
            assertThat(page.locator("#search-q")).isFocused();
        }
    }

    /** The page hears nothing of a focus it gives while another window is in front, and may have to hand it on again. */
    @BrowserTest
    void aFocusedFilmThatChangesTwiceWhileAnotherWindowIsInFrontLeavesTheFocusWithTheRails(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openScrolledAndFocused(page);
            bringAnotherWindowToTheFront(page);

            fakeContent.stockShelf(1, 15);
            refreshShelf();
            assertThat(page.locator(SHELF + " .tile")).hasCount(15);
            assertThat(film(page, FOCUSED_ITEM)).isFocused();
            fakeContent.stockShelf(IntStream.empty());
            refreshShelf();

            assertThat(page.locator(SHELF)).isHidden();
            assertThat(page.locator("#rails")).isFocused();
        }
    }

    @BrowserTest
    void aRailThatGoesLeavesTheFocusWithTheRails(String browser) {
        SourcePreferences original = sourcePreferences.current();
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            noteSentKeys(page);
            openDashboard(page);
            page.locator(".rail[data-rail='e2e/picks'] .tile[data-item='clip-2']").focus();

            sourcePreferences.update(preferences -> preferences.withSourceEnabled("e2e", false));

            assertThat(page.locator("#rails .tile")).hasCount(0);
            assertThat(page.locator("#rails")).isFocused();
            pressTvKeys(page);
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
        } finally {
            sourcePreferences.update(ignored -> original);
        }
    }

    @BrowserTest
    void closingThePlaySheetOfAFilmThatIsGoneLeavesTheFocusWithTheRails(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            noteSentKeys(page);
            openScrolledAndFocused(page);
            page.keyboard().press("Enter");
            assertThat(page.locator("#sheet-title")).hasText("Shelf film 10");
            fakeContent.stockShelf(1, 9);
            refreshShelf();
            assertThat(film(page, FOCUSED_ITEM)).hasCount(0);

            page.keyboard().press("Escape");

            assertThat(page.locator("#play-sheet")).isHidden();
            assertThat(page.locator("#rails")).isFocused();
            pressTvKeys(page);
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
        }
    }

    /** Whoever opened and closed the sheet with the mouse has no use for the keyboard focus, and drives the TV with it. */
    @BrowserTest
    void closingThePlaySheetOfAFilmThatIsGoneWithTheMouseLeavesTheKeysToTheTv(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            noteSentKeys(page);
            openDashboard(page);
            film(page, "shelf-2").click();
            assertThat(page.locator("#sheet-title")).hasText("Shelf film 2");
            fakeContent.stockShelf(5, 9);
            refreshShelf();
            assertThat(film(page, "shelf-2")).hasCount(0);

            page.locator("#play-sheet .sheet-close").click();

            assertThat(page.locator("#play-sheet")).isHidden();
            page.waitForFunction("() => document.activeElement === document.body");
            page.keyboard().press("ArrowDown");
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).containsExactly("DPAD_DOWN");
        }
    }

    /** Search results cover the rails; once they are gone, everyone finds each rail where they left it. */
    @BrowserTest
    void railsThatChangeBehindSearchResultsStayWhereTheyWereScrolled(String browser) {
        fakeContent.stockShelf(1, 16);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openScrolledAndFocused(page);
            double scrolled = scrollLeft(page);
            Locator found = page.locator("#search-results .tile[data-item='clip-1']");

            page.locator("#search-q").fill("bunny");
            assertThat(found).isVisible();
            assertThat(page.locator("#rails")).isHidden();
            fakeContent.stockShelf(1, 17);
            refreshShelf();
            assertThat(page.locator(SHELF + " .tile")).hasCount(17);
            page.locator("#search-q").fill("");
            assertThat(page.locator(SHELF)).isVisible();
            org.assertj.core.api.Assertions.assertThat(scrollLeft(page)).as("after the rail alone was replaced")
                    .isCloseTo(scrolled, within(1.0));

            page.locator("#search-q").fill("bunny");
            assertThat(found).isVisible();
            replaceTheList(page, () -> rails.railChanged("e2e", "flaky"));
            page.locator("#search-q").fill("");
            assertThat(page.locator(SHELF)).isVisible();
            org.assertj.core.api.Assertions.assertThat(scrollLeft(page)).as("after the whole list was replaced")
                    .isCloseTo(scrolled, within(1.0));
        }
    }

    @BrowserTest
    void closingThePlaySheetFocusesItsFilmInARailThatChangedMeanwhile(String browser) {
        fakeContent.stockShelf(8, 23);
        refreshShelf();

        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openScrolledAndFocused(page);
            page.keyboard().press("Enter");
            assertThat(page.locator("#play-sheet")).isVisible();
            assertThat(page.locator("#sheet-title")).hasText("Shelf film 10");
            double scrolled = scrollLeft(page);

            // Enough new films at the front to move this one out of sight.
            fakeContent.stockShelf(1, 23);
            long version = refreshShelf();
            assertThat(page.locator(SHELF)).hasAttribute("data-version", String.valueOf(version));
            assertThat(page.locator(SHELF + " .tile")).hasCount(23);
            // The rails scroll smoothly; at once, the test sees where a scroll would end.
            page.locator(SHELF + " .tiles").evaluate("el => { el.style.scrollBehavior = 'auto'; }");

            page.keyboard().press("Escape");

            assertThat(page.locator("#play-sheet")).isHidden();
            assertThat(film(page, FOCUSED_ITEM)).isFocused();
            org.assertj.core.api.Assertions.assertThat(scrollLeft(page)).as("the rail stays where it was")
                    .isCloseTo(scrolled, within(1.0));
        }
    }
}
