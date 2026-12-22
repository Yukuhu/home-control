package dev.andre.homecontrol.e2e;

import com.deque.html.axecore.playwright.AxeBuilder;
import com.deque.html.axecore.results.AxeResults;
import com.deque.html.axecore.results.CheckedNode;
import com.deque.html.axecore.results.Rule;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.ReducedMotion;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.security.LoginService;
import dev.andre.homecontrol.security.RequestLoginContext;
import dev.andre.homecontrol.sources.pinned.PinnedShortcuts;
import dev.andre.homecontrol.sources.sports.settings.SportsSettings;
import dev.andre.homecontrol.sources.sports.settings.SportsSettingsService;
import dev.andre.homecontrol.sources.workflows.WorkflowDefinition;
import dev.andre.homecontrol.sources.workflows.WorkflowFixtures;
import dev.andre.homecontrol.sources.workflows.WorkflowStore;
import dev.andre.homecontrol.testsupport.FakeLoginContext;
import dev.andre.homecontrol.themes.ThemeCatalog;
import dev.andre.homecontrol.themes.ThemeDescriptor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletRequest;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Scans the pages with axe-core, which finds what can be read off a page: a control without a name, a role that does
 * not fit, text too faint on its background. A serious or critical problem fails the test. Only in Chromium: axe reads
 * the markup and its computed styles, and those are the same in every browser.
 */
class AccessibilityE2eTest extends E2eApplicationTest {

    private static final String CHROMIUM = "chromium";
    private static final String PASSWORD = "correct horse";
    private static final Set<String> FAILING_IMPACTS = Set.of("serious", "critical");

    /** Runs the test once per built-in theme: each brings its own colours. */
    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    @ParameterizedTest(name = "{displayName} [{0}]")
    @ValueSource(strings = {"default", "cyberpunk"})
    @interface InEachBuiltInTheme {
    }

    @Autowired
    private ThemeCatalog themes;

    @Autowired
    private LoginService login;

    @Autowired
    private PinnedShortcuts pins;

    @Autowired
    private SportsSettingsService sports;

    @Autowired
    private WorkflowStore workflows;

    @BeforeEach
    void onlyInChromium() {
        assumeTrue(Browsers.names().anyMatch(CHROMIUM::equals), "Chromium is not selected for this run");
    }

    /** A theme added later has to be named above. */
    @Test
    void everyBuiltInThemeIsScanned() {
        ValueSource scanned = InEachBuiltInTheme.class.getAnnotation(ValueSource.class);

        org.assertj.core.api.Assertions.assertThat(themes.themes()).filteredOn(ThemeDescriptor::builtIn)
                .extracting(ThemeDescriptor::id).containsExactlyInAnyOrder(scanned.strings());
    }

    private BrowserSession openIn(String theme) {
        BrowserSession session = Browsers.open(CHROMIUM, baseUrl(), traceName + "-" + theme);
        session.context().addInitScript("localStorage.setItem('homecontrol.theme.v1', '" + theme + "')");
        // A colour halfway through its transition is nobody's choice.
        session.page().emulateMedia(new Page.EmulateMediaOptions().setReducedMotion(ReducedMotion.REDUCE));
        return session;
    }

    /** At both widths, as a phone's layout leaves out some of what a desktop shows. */
    private static void assertAccessible(Page page, String theme) {
        assertThat(page.locator("html")).hasAttribute("data-theme", theme);
        // Axe leaves the contrast of text over a gradient open, and Cyberpunk draws its faint lines with gradients
        // everywhere. Without them it judges the text on the plain colour below. That is the page's own where a
        // gradient is all of a background, as on the selected device's card in Default: that card is not judged.
        page.addStyleTag(new Page.AddStyleTagOptions().setContent(
                "*, *::before, *::after { background-image: none !important; }"));
        for (int width : new int[] {390, 1280}) {
            page.setViewportSize(width, 844);
            assertAccessible(page, theme, width);
        }
    }

    private static void assertAccessible(Page page, String theme, int width) {
        AxeResults results = new AxeBuilder(page).analyze();
        org.assertj.core.api.Assertions.assertThat(results.getErrorMessage()).as("What kept axe from scanning").isNull();
        org.assertj.core.api.Assertions.assertThat(results.getPasses()).as("The rules the page passes").isNotEmpty();
        org.assertj.core.api.Assertions.assertThat(results.getViolations())
                .filteredOn(rule -> FAILING_IMPACTS.contains(rule.getImpact()))
                .extracting(AccessibilityE2eTest::describe)
                .as("Serious and critical problems of %s in %s, %d pixels wide", page.url(), theme, width).isEmpty();
    }

    private static String describe(Rule rule) {
        String heading = "%s %s, %s%n".formatted(rule.getImpact(), rule.getId(), rule.getHelpUrl());
        return rule.getNodes().stream().map(AccessibilityE2eTest::describe)
                .collect(Collectors.joining("\n", heading, ""));
    }

    private static String describe(CheckedNode node) {
        return "  " + node.getTarget() + " "
                + node.getFailureSummary().lines().map(String::strip).collect(Collectors.joining(" "));
    }

    @InEachBuiltInTheme
    void theDashboard(String theme) {
        try (BrowserSession session = openIn(theme)) {
            Page page = session.page();
            page.navigate("/?device=bedroom");
            assertThat(page.locator(".rail[data-rail='e2e/picks'] .tile")).hasCount(2);
            assertThat(page.locator(".rail[data-rail='e2e/flaky'] .rail-error")).isVisible();
            assertThat(page.locator("#connection-status")).hasText("Live updates");

            assertAccessible(page, theme);
        }
    }

    @InEachBuiltInTheme
    void theRemoteWithItsButtonsAndItsTouchpadAndOffline(String theme) {
        try (BrowserSession session = openIn(theme)) {
            Page page = session.page();
            page.navigate("/?device=bedroom&remote=open");
            assertThat(page.locator("#connection-status")).hasText("Live updates");
            assertThat(page.locator("#remote-drawer .cast")).isVisible();
            assertAccessible(page, theme);

            page.getByRole(AriaRole.TAB, new Page.GetByRoleOptions().setName("Touchpad")).click();
            assertThat(page.locator("#touchpad")).isVisible();
            assertAccessible(page, theme);

            fakeDevices.push("bedroom", DeviceState.initial());
            assertThat(page.locator("#touchpad")).hasAttribute("aria-disabled", "true");
            page.getByRole(AriaRole.TAB, new Page.GetByRoleOptions().setName("Buttons")).click();
            assertAccessible(page, theme);
        }
    }

    @InEachBuiltInTheme
    void thePlaySheet(String theme) {
        try (BrowserSession session = openIn(theme)) {
            Page page = session.page();
            page.route("**/devices/bedroom/route-preview?*", PlaySheetE2eTest::resumingPreview);
            page.navigate("/?device=bedroom");
            page.locator("button.tile[data-item='clip-1']").click();
            assertThat(page.locator("#sheet-start-over")).isEnabled();
            assertAccessible(page, theme);

            page.getByRole(AriaRole.RADIO, new Page.GetByRoleOptions().setName("Speaker")).check();
            assertThat(page.locator("#sheet-route")).containsText("Cannot play on Speaker");
            assertAccessible(page, theme);
        }
    }

    /** With every fold open, and with pinned links, a sports calendar and a competition in their lists. */
    @InEachBuiltInTheme
    void theSetupPage(String theme) {
        List<String> pinned = List.of(pins.add("https://www.netflix.com/title/80057281", "Stranger Things").id(),
                pins.add("https://www.youtube.com/watch?v=aqz-KE-bpKQ", "Bunny").id());
        SportsSettings noSports = sports.current();
        sports.update(settings -> settings
                .withCalendars(List.of(new SportsSettings.CalendarEntry("c-1", "Bundesliga 2026/27",
                        "calendar.example.org", null, Instant.now())))
                .withCompetitions(List.of(new SportsSettings.CompetitionEntry("4331", "German Bundesliga", "Soccer",
                        "Germany", null, null, Instant.now()))));
        try (BrowserSession session = openIn(theme)) {
            Page page = session.page();
            page.navigate("/setup");
            assertThat(page.locator(".pinned-list > li")).hasCount(2);
            assertThat(page.locator(".sports-calendars > li")).hasCount(1);
            assertThat(page.locator(".sports-competitions > li")).hasCount(1);
            assertThat(page.locator("#sports-providers select")).hasCount(2);
            openEveryFold(page);

            assertAccessible(page, theme);
        } finally {
            pinned.forEach(pins::remove);
            sports.update(_ -> noSports);
        }
    }

    /** A workflow comes with a password, which changes the account's section as well. */
    @InEachBuiltInTheme
    void theSetupPageWithAWorkflowAndAPassword(String theme) {
        RequestLoginContext household = new RequestLoginContext(new MockHttpServletRequest(), login);
        WorkflowDefinition workflow = workflows.create(WorkflowFixtures.single(URI.create("http://127.0.0.1:9/feed")),
                PASSWORD, PASSWORD, household);
        try (BrowserSession session = openIn(theme)) {
            Page page = session.page();
            page.navigate("/setup");
            page.getByLabel("Password").fill(PASSWORD);
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Log in")).click();
            assertThat(page.locator("#workflows > ul > li")).hasCount(1);
            assertThat(page.locator("form[action='/setup/password/remove']")).isAttached();
            openEveryFold(page);

            assertAccessible(page, theme);
        } finally {
            workflows.remove(workflow.id(), workflow.revision(), household);
            login.removePassword(PASSWORD, FakeLoginContext.loggedInBrowser());
        }
    }

    private static void openEveryFold(Page page) {
        page.evaluate("() => document.querySelectorAll('details').forEach(fold => { fold.open = true; })");
    }

    @InEachBuiltInTheme
    void theAppearancePage(String theme) {
        try (BrowserSession session = openIn(theme)) {
            Page page = session.page();
            page.navigate("/setup/appearance");
            assertThat(page.locator(".theme-card")).hasCount(2);

            assertAccessible(page, theme);
        }
    }

    @InEachBuiltInTheme
    void theLoginPageAfterAWrongPassword(String theme) {
        login.storeSecrets(Map.of("e2e.token", "not-a-real-token"), PASSWORD, PASSWORD,
                new RequestLoginContext(new MockHttpServletRequest(), login));
        try (BrowserSession session = openIn(theme)) {
            Page page = session.page();
            page.navigate("/login");
            page.getByLabel("Password").fill("wrong");
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Log in")).click();
            assertThat(page.getByRole(AriaRole.ALERT)).hasText("Wrong password");
            openEveryFold(page);

            assertAccessible(page, theme);
        } finally {
            login.removeSecrets(List.of("e2e.token"));
            login.removePassword(PASSWORD, FakeLoginContext.loggedInBrowser());
        }
    }
}
