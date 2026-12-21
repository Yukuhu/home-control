package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import dev.andre.homecontrol.content.RailSnapshot;
import org.junit.jupiter.api.AfterEach;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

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

    /** Opens the dashboard on a live stream, with the shelf scrolled to its tenth film and that film focused. */
    private static void openScrolledAndFocused(Page page) {
        openDashboard(page);
        Locator tile = film(page, FOCUSED_ITEM);
        // Instant, not the rails' smooth scrolling, so the position has landed before the test reads it.
        tile.evaluate("el => el.scrollIntoView({ block: 'nearest', inline: 'start', behavior: 'instant' })");
        tile.evaluate("el => el.focus({ preventScroll: true })");
        assertThat(tile).isFocused();
    }

    private static double scrollLeft(Page page) {
        return ((Number) page.locator(SHELF + " .tiles").evaluate("el => el.scrollLeft")).doubleValue();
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

            film(page, "shelf-3")
                    .evaluate("el => el.scrollIntoView({ block: 'nearest', inline: 'start', behavior: 'instant' })");
            double moved = scrollLeft(page);
            org.assertj.core.api.Assertions.assertThat(moved).isPositive().isLessThan(before);
            page.locator("#search-q").focus();
            fetch.get().resume();

            assertThat(page.locator(SHELF + " .tile")).hasCount(17);
            org.assertj.core.api.Assertions.assertThat(scrollLeft(page)).isCloseTo(moved, within(1.0));
            assertThat(page.locator("#search-q")).isFocused();
        }
    }

    /** The page's next request to {@code path}, once it makes it; the test answers it. */
    private static AtomicReference<Route> holdFetch(Page page, String path) {
        AtomicReference<Route> held = new AtomicReference<>();
        page.route("**" + path, held::set);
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
