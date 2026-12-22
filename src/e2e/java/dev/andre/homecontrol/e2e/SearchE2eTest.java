package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.assertions.LocatorAssertions;
import com.microsoft.playwright.options.AriaRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * The search box with a fast source ({@link FakeContentSource}) and a slow one ({@link FakeSleepingSource}): each
 * source's results show as soon as that source answers. The search deadline is long here, so that only the test
 * decides when the slow source answers.
 */
@Import(FakeSleepingSource.class)
@TestPropertySource(properties = "home-control.content.search.timeout=30s")
class SearchE2eTest extends E2eApplicationTest {

    private static final String RESULTS = "#search-results";
    private static final String ON_DEMAND = RESULTS + " .search-on-demand .search-more";
    private static final String BUNNY = ".tile[data-item='clip-1']";
    /** On "Searching…" while a request it shows for is running. */
    private static final Pattern RUNNING = Pattern.compile("\\bhtmx-request\\b");

    @Autowired
    private FakeSleepingSource archive;

    @BeforeEach
    void archiveIsAsleep() {
        archive.sleep();
    }

    @AfterEach
    void archiveAnswersWhatIsLeft() {
        archive.wake();
    }

    private static Locator section(Page page, String sourceId) {
        return page.locator(RESULTS + " .search-hits[data-source='" + sourceId + "']");
    }

    private static List<String> sectionOrder(Page page) {
        return page.locator(RESULTS + " .search-hits").all().stream()
                .map(section -> section.getAttribute("data-source"))
                .toList();
    }

    @BrowserTest
    void aFastSourceShowsBeforeASlowOne(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");

            page.locator("#search-q").fill("bunny");

            assertThat(section(page, "e2e").locator(".tile[data-item='clip-1']")).isVisible();
            Locator status = page.locator("#search-status");
            assertThat(status).hasText("1 result from E2E. Searching…");
            Locator archived = section(page, "archive");
            assertThat(archived).hasAttribute("aria-busy", "true");
            assertThat(archived.locator(".tile[data-item]")).hasCount(0);
            assertThat(page.locator(RESULTS + " .search-nothing")).isHidden();
            List<String> order = sectionOrder(page);

            archive.wake();

            assertThat(archived.locator(".tile[data-item='archive-1']")).isVisible();
            assertThat(archived).not().hasAttribute("aria-busy", "true");
            assertThat(status).hasText("1 result from Archive. 1 result from E2E");
            org.assertj.core.api.Assertions.assertThat(sectionOrder(page))
                    .as("Each source keeps its place, whenever it answers").isEqualTo(order);

            archived.locator(".tile[data-item='archive-1']").click();
            assertThat(page.locator("#sheet-title")).hasText("Bunny Archive");
        }
    }

    @BrowserTest
    void aSourceThatFailsSaysSoInItsOwnSection(String browser) {
        archive.unreachable();
        archive.wake();
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");

            page.locator("#search-q").fill("bunny");

            assertThat(section(page, "e2e").locator(".tile[data-item='clip-1']")).isVisible();
            assertThat(section(page, "archive").locator(".rail-error[role='alert']")).hasText("Archive is unreachable");
            assertThat(page.locator("#search-status")).hasText("1 result from E2E"); // the alert has said the rest
            assertThat(section(page, "e2e")).not().containsText("Archive");
            assertThat(page.locator(RESULTS + " .search-nothing")).isHidden();
        }
    }

    @BrowserTest
    void nothingFoundWaitsForEverySource(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");

            page.locator("#search-q").fill("zebra");

            assertThat(section(page, "e2e")).isHidden();
            assertThat(section(page, "archive")).hasAttribute("aria-busy", "true");
            assertThat(page.locator(RESULTS + " .search-nothing")).isHidden();

            archive.wake();

            assertThat(page.locator(RESULTS + " .search-nothing")).isVisible();
            assertThat(page.locator(RESULTS + " .search-nothing")).hasText("Nothing found for “zebra”");
            assertThat(section(page, "archive")).isHidden();
            assertThat(page.locator("#rails")).isHidden();
        }
    }

    /** A screen reader hears one short line: read out in full, every source that answers would repeat all its titles. */
    @BrowserTest
    void onlyTheOutcomeOfASearchIsReadOut(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");
            Locator status = page.getByRole(AriaRole.STATUS).and(page.locator("#search-status"));
            assertThat(status).hasText("");
            assertThat(page.locator(RESULTS)).not().hasAttribute("aria-live", Pattern.compile(".*"));

            page.locator("#search-q").fill("z");
            assertThat(status).hasText("Type at least 2 characters");
            page.locator("#search-q").fill("zebra");
            assertThat(status).hasText("Searching…");
            archive.wake();
            assertThat(status).hasText("Nothing found for “zebra”");
            page.locator("#search-q").fill("film");
            assertThat(status).hasText("1 result from E2E");
            page.locator("#search-q").fill("");
            assertThat(status).hasText("");
        }
    }

    @BrowserTest
    void aSearchOnDemandAddsItsOutcomeToTheLine(String browser) {
        archive.onDemand();
        archive.wake();
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");
            Locator status = page.locator("#search-status");
            page.locator("#search-q").fill("sintel");
            assertThat(status).hasText("1 result from E2E");

            page.locator(ON_DEMAND).click();

            assertThat(status).hasText("1 result from E2E. Nothing found on Archive");
        }
    }

    /**
     * A browser opens only about six connections to one server, and the live updates hold one. A section left behind by
     * the next query must give its connection back, or a few refinements while a source sleeps would leave none.
     */
    @BrowserTest
    void refiningTheQueryLeavesTheLastQuerysSlowSourceBehind(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");

            for (String query : List.of("bu", "bun", "bunn", "bunny", "unny", "nny", "ny", "buck")) {
                page.locator("#search-q").fill(query);

                assertThat(page.locator(RESULTS + " .search-hits[aria-busy][hx-get='/search/results/archive?q=" + query
                        + "']")).isVisible();
                assertThat(section(page, "e2e").locator(".tile[data-item='clip-1']")).isVisible();
            }

            Locator searching = page.locator(".search-pending");
            assertThat(searching).hasClass(RUNNING);
            page.locator("#search-q").fill("");

            assertThat(page.locator("#rails")).isVisible();
            assertThat(searching).not().hasClass(RUNNING);
        }
    }

    /**
     * A search on demand may run for half a minute. Once the query has moved on nobody will see its answer, so neither
     * "Searching…" nor one of the browser's few connections may wait for it, however often the button was pressed.
     */
    @BrowserTest
    void clearingTheQueryLeavesASlowSearchOnDemandBehind(String browser) {
        archive.onDemand();
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");
            page.locator("#search-q").fill("bunny");
            assertThat(section(page, "e2e").locator(".tile[data-item='clip-1']")).isVisible();
            Locator searching = page.locator(".search-pending");
            assertThat(searching).not().hasClass(RUNNING);

            Locator button = page.locator(ON_DEMAND);
            assertThat(button).hasText("Search Archive");
            button.click();
            assertThat(searching).hasClass(RUNNING);
            button.click();
            page.locator("#search-q").fill("");

            assertThat(page.locator("#rails")).isVisible();
            assertThat(searching).not().hasClass(RUNNING);
        }
    }

    /** Searches for {@code query} with Archive waiting for its button, and answers that button, which has the focus. */
    private Locator openOnTheSearchOnDemand(Page page, String query) {
        archive.onDemand();
        noteSentKeys(page);
        page.navigate("/?device=living");
        page.locator("#search-q").fill(query);
        assertThat(section(page, "e2e").locator(".tile[data-item]")).hasCount(1);
        Locator button = page.locator(ON_DEMAND);
        button.focus();
        return button;
    }

    /** The results take the button's place. Whoever pressed it on the keyboard means them with the next key, not the TV. */
    @BrowserTest
    void aSearchOnDemandHandsTheFocusToItsFirstResult(String browser) {
        archive.wake();
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.setViewportSize(390, 500);
            openOnTheSearchOnDemand(page, "bunny")
                    .evaluate("el => el.scrollIntoView({ block: 'end', behavior: 'instant' })");

            page.keyboard().press("Enter");

            Locator found = section(page, "archive").locator(".tile[data-item='archive-1']");
            assertThat(found).isFocused();
            assertThat(found).isInViewport(new LocatorAssertions.IsInViewportOptions().setRatio(0.9));
            page.keyboard().press("ArrowDown");
            page.keyboard().press("Enter");
            assertThat(page.locator("#sheet-title")).hasText("Bunny Archive");
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
        }
    }

    /** Nobody asked for the keyboard focus with a click: the page stays where it is, and the keys stay the TV's. */
    @BrowserTest
    void aSearchOnDemandPressedWithTheMouseScrollsNothingAndLeavesTheKeysToTheTv(String browser) {
        archive.wake();
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.setViewportSize(390, 500);
            Locator button = openOnTheSearchOnDemand(page, "bunny");
            button.evaluate("el => { el.blur(); el.scrollIntoView({ block: 'end', behavior: 'instant' }); }");
            double scrolled = scrollY(page);

            button.click();

            assertThat(section(page, "archive").locator(".tile[data-item='archive-1']")).isVisible();
            org.assertj.core.api.Assertions.assertThat(scrollY(page)).isCloseTo(scrolled, within(1.0));
            page.keyboard().press("ArrowDown");
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).containsExactly("DPAD_DOWN");
        }
    }

    @BrowserTest
    void aSearchOnDemandPressedWithTheMouseThatFindsNothingLeavesTheKeysToTheTv(String browser) {
        archive.wake();
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openOnTheSearchOnDemand(page, "sintel").evaluate("el => el.blur()");

            page.locator(ON_DEMAND).click();

            Locator message = section(page, "archive").locator(".rail-empty");
            assertThat(message).hasText("Nothing found on Archive");
            page.keyboard().press("ArrowDown");
            message.click();
            page.keyboard().press("m");
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).containsExactly("DPAD_DOWN", "VOLUME_MUTE");
        }
    }

    private static double scrollY(Page page) {
        return ((Number) page.evaluate("() => window.scrollY")).doubleValue();
    }

    @BrowserTest
    void aSearchOnDemandThatFindsNothingHandsTheFocusToItsMessage(String browser) {
        archive.wake();
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openOnTheSearchOnDemand(page, "sintel");

            page.keyboard().press("Enter");

            Locator message = section(page, "archive").locator(".rail-empty");
            assertThat(message).hasText("Nothing found on Archive");
            assertThat(message).isFocused();
            pressTvKeys(page);
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
        }
    }

    @BrowserTest
    void aSearchOnDemandThatFailsHandsTheFocusToTheReason(String browser) {
        archive.unreachable();
        archive.wake();
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openOnTheSearchOnDemand(page, "bunny");

            page.keyboard().press("Enter");

            Locator reason = page.locator(RESULTS + " > .rail-error");
            assertThat(reason).hasText("Archive is unreachable");
            assertThat(reason).isFocused();
            pressTvKeys(page);
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
        }
    }

    /** The search may take half a minute; whoever does something else meanwhile is not called back. */
    @BrowserTest
    void aSearchOnDemandLeavesSomeoneWhoMovedOnAlone(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            openOnTheSearchOnDemand(page, "bunny");
            page.keyboard().press("Enter");
            assertThat(page.locator(".search-pending")).hasClass(RUNNING);

            Locator other = section(page, "e2e").locator(BUNNY);
            other.focus();
            archive.wake();

            assertThat(section(page, "archive").locator(".tile[data-item='archive-1']")).isVisible();
            assertThat(other).isFocused();
        }
    }

    /** Finds "Big Buck Bunny", and searches for {@code query}, whose results the page gets once the test resumes them. */
    private Route holdTheNextSearch(Page page, String query) {
        archive.wake();
        noteSentKeys(page);
        page.navigate("/?device=living");
        page.locator("#search-q").fill("bunny");
        assertThat(section(page, "e2e").locator(BUNNY)).isVisible();
        AtomicReference<Route> next = new AtomicReference<>();
        page.route("**/search/results?q=" + query, next::set);
        page.locator("#search-q").fill(query);
        page.waitForCondition(() -> next.get() != null);
        return next.get();
    }

    /** Someone quick is among the last query's results already when the next query's replace them. */
    @BrowserTest
    void theNextQuerysResultsKeepTheFocusOfTheLastOnes(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Route next = holdTheNextSearch(page, "sintel");
            section(page, "e2e").locator(BUNNY).focus();

            next.resume();

            assertThat(section(page, "e2e").locator(".tile[data-item='clip-2']")).isVisible();
            assertThat(page.locator(RESULTS)).isFocused();
            pressTvKeys(page);
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
        }
    }

    @BrowserTest
    void closingThePlaySheetOfAResultThatIsGoneLeavesTheFocusWithTheResults(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Route next = holdTheNextSearch(page, "sintel");
            section(page, "e2e").locator(BUNNY).focus();
            page.keyboard().press("Enter");
            assertThat(page.locator("#sheet-title")).hasText("Big Buck Bunny");
            next.resume();
            assertThat(section(page, "e2e").locator(".tile[data-item='clip-2']")).isAttached();

            page.keyboard().press("Escape");

            assertThat(page.locator("#play-sheet")).isHidden();
            assertThat(page.locator(RESULTS)).isFocused();
            pressTvKeys(page);
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
        }
    }

    @BrowserTest
    void aSectionTheServerNeverAnsweredSaysSoInsteadOfLoadingForever(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");
            page.route("**/search/results/archive?*", Route::abort);
            page.route("**/search/results/e2e?*", route -> route.fulfill(new Route.FulfillOptions().setStatus(500)));

            page.locator("#search-q").fill("bunny");

            assertThat(section(page, "archive").locator(".rail-error[role='alert']")).hasText("Archive could not search");
            assertThat(section(page, "archive")).not().hasAttribute("aria-busy", "true");
            assertThat(section(page, "archive").locator(".skeleton")).hasCount(0);
            assertThat(section(page, "e2e").locator(".rail-error[role='alert']")).hasText("E2E could not search");
        }
    }
}
