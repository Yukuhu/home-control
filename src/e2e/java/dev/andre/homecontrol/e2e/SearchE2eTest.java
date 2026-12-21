package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import java.util.List;
import java.util.regex.Pattern;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

/**
 * The search box with a fast source ({@link FakeContentSource}) and a slow one ({@link FakeSleepingSource}): each
 * source's results show as soon as that source answers. The search deadline is long here, so that only the test
 * decides when the slow source answers.
 */
@Import(FakeSleepingSource.class)
@TestPropertySource(properties = "home-control.content.search.timeout=30s")
class SearchE2eTest extends E2eApplicationTest {

    private static final String RESULTS = "#search-results";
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
            Locator archived = section(page, "archive");
            assertThat(archived).hasAttribute("aria-busy", "true");
            assertThat(archived.locator(".tile[data-item]")).hasCount(0);
            assertThat(page.locator(RESULTS + " .search-nothing")).isHidden();
            List<String> order = sectionOrder(page);

            archive.wake();

            assertThat(archived.locator(".tile[data-item='archive-1']")).isVisible();
            assertThat(archived).not().hasAttribute("aria-busy", "true");
            assertThat(page.locator(RESULTS)).hasAttribute("aria-live", "polite");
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

            Locator button = page.locator(RESULTS + " .search-on-demand .search-more");
            assertThat(button).hasText("Search Archive");
            button.click();
            assertThat(searching).hasClass(RUNNING);
            button.click();
            page.locator("#search-q").fill("");

            assertThat(page.locator("#rails")).isVisible();
            assertThat(searching).not().hasClass(RUNNING);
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
