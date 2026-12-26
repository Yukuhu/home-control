package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.options.AriaRole;
import dev.andre.homecontrol.sources.jellyfin.FakeJellyfinServer;
import org.springframework.test.annotation.DirtiesContext;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

/**
 * What the setup page changes on the dashboard, through its own forms: pinned links, the order and visibility of
 * rails, a source shown or hidden, and a password from first set to removed. Each test changes stored settings,
 * so each gets a fresh application and data directory.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class SetupFlowsE2eTest extends E2eApplicationTest {

    private static final String PASSWORD = "household-password-1";

    private static Locator button(Locator scope, String name) {
        return scope.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName(name).setExact(true));
    }

    @SuppressWarnings("unchecked")
    private static List<String> railsOnTheDashboard(Page page) {
        page.navigate("/?device=living");
        assertThat(page.locator(".rail[data-rail]").first()).isAttached();
        return (List<String>) page.evaluate(
                "Array.from(document.querySelectorAll('.rail[data-rail]')).map(rail => rail.dataset.rail)");
    }

    @BrowserTest
    void pinnedLinksAreAddedRenamedReorderedAndRemoved(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/setup#pinned");
            Locator pinned = page.locator("#pinned");

            pinned.getByLabel("Link", new Locator.GetByLabelOptions().setExact(true))
                    .fill("https://www.netflix.com/title/80057281");
            pinned.getByLabel("Title (optional)").fill("Stranger Things");
            button(pinned, "Pin link").click();
            assertThat(pinned).containsText("Pinned Stranger Things");
            pinned.getByLabel("Link", new Locator.GetByLabelOptions().setExact(true))
                    .fill("https://www.youtube.com/watch?v=aqz-KE-bpKQ");
            pinned.getByLabel("Title (optional)").fill("Bunny");
            button(pinned, "Pin link").click();
            assertThat(pinned).containsText("Pinned Bunny");

            button(pinned, "Move up: Bunny").click();
            assertThat(pinned).containsText("Order saved");
            Locator first = pinned.locator(".pinned-list > li").first();
            assertThat(first).containsText("Bunny");
            Locator strangerThings = pinned.locator(".pinned-list > li").filter(
                    new Locator.FilterOptions().setHasText("Stranger Things"));
            strangerThings.getByLabel("Link title").fill("Stranger Things S1");
            button(strangerThings, "Rename: Stranger Things").click();
            assertThat(pinned).containsText("Renamed to Stranger Things S1");

            page.navigate("/?device=living");
            Locator tiles = page.locator(".rail[data-rail='pinned/pinned'] .tile");
            assertThat(tiles).hasCount(2);
            assertThat(tiles.nth(0)).hasAttribute("data-title", "Bunny");
            assertThat(tiles.nth(1)).hasAttribute("data-title", "Stranger Things S1");

            page.navigate("/setup#pinned");
            button(pinned.locator(".pinned-list > li").first(), "Remove: Bunny").click();
            confirm(page, "Remove Bunny from your pinned links?", "Remove");
            assertThat(pinned).containsText("Removed Bunny");
            button(pinned.locator(".pinned-list > li").first(), "Remove: Stranger Things S1").click();
            confirm(page, "Remove Stranger Things S1 from your pinned links?", "Remove");
            assertThat(pinned).containsText("No pinned links yet.");
        }
    }

    @BrowserTest
    void aHiddenOrMovedRailChangesTheDashboard(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            List<String> before = railsOnTheDashboard(page);
            org.assertj.core.api.Assertions.assertThat(before).startsWith("e2e/picks", "e2e/flaky");

            page.navigate("/setup#sources");
            Locator picks = page.locator("ol.rail-preferences > li").filter(
                    new Locator.FilterOptions().setHasText("Picks · E2E"));
            assertThat(button(picks, "Move up: Picks · E2E")).isDisabled();
            button(picks, "Move down: Picks · E2E").click();
            assertThat(page.locator("#sources")).containsText("Rail order saved");
            org.assertj.core.api.Assertions.assertThat(railsOnTheDashboard(page)).startsWith("e2e/flaky", "e2e/picks");

            page.navigate("/setup#sources");
            button(picks, "Hide: Picks · E2E").click();
            assertThat(page.locator("#sources")).containsText("Picks is hidden");
            org.assertj.core.api.Assertions.assertThat(railsOnTheDashboard(page)).doesNotContain("e2e/picks");

            page.navigate("/setup#sources");
            button(picks, "Show: Picks · E2E").click();
            assertThat(page.locator("#sources")).containsText("Picks is shown");
            org.assertj.core.api.Assertions.assertThat(railsOnTheDashboard(page)).contains("e2e/picks");
        }
    }

    @BrowserTest
    void aSourceHiddenFromTheDashboardTakesItsRailsAndSearchAlong(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/setup#sources");
            Locator source = page.locator("ul.source-preferences > li").filter(
                    new Locator.FilterOptions().setHasText("E2E"));

            button(source, "Hide from dashboard: E2E").click();

            assertThat(page.locator("#sources")).containsText("E2E is hidden from the dashboard and search");
            page.navigate("/?device=living");
            assertThat(page.locator(".rail[data-rail^='e2e/']")).hasCount(0);
            page.locator("#search-q").fill("bunny");
            assertThat(page.locator("#search-results")).not().isEmpty();
            assertThat(page.locator("#search-results .tile")).hasCount(0);

            page.navigate("/setup#sources");
            button(source, "Show on dashboard: E2E").click();
            assertThat(page.locator("#sources")).containsText("E2E is shown on the dashboard");
            page.navigate("/?device=living");
            assertThat(page.locator(".rail[data-rail='e2e/picks']")).isVisible();
        }
    }

    private static Locator paired(Page page, String name) {
        return page.locator("#paired-devices li").filter(new Locator.FilterOptions().setHasText(name + " at 127.0.0.1"));
    }

    private static Locator speaker(Page page) {
        return paired(page, "Speaker");
    }

    private static Locator forget(Page page, String name) {
        return button(paired(page, name), "Forget: " + name + " at 127.0.0.1");
    }

    @BrowserTest
    void forgettingADeviceAsksFirstAndNamesIt(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            List<String> sent = new CopyOnWriteArrayList<>();
            page.onRequest(request -> {
                if (request.url().endsWith("/setup/forget")) {
                    sent.add(request.url());
                }
            });
            page.navigate("/setup#paired-devices");
            Locator forget = forget(page, "Speaker");
            Locator dialog = page.getByRole(AriaRole.DIALOG);

            forget.click();
            assertThat(dialog).hasAccessibleName(Pattern.compile("^Forget Speaker\\? .+"));
            assertThat(button(dialog, "Cancel")).isFocused();
            button(dialog, "Cancel").click();
            assertThat(dialog).isHidden();
            assertThat(forget).isFocused();

            page.keyboard().press("Enter");
            assertThat(dialog).isVisible();
            page.keyboard().press("Escape");
            assertThat(dialog).isHidden();
            assertThat(forget).isFocused();

            // Pressing Enter twice changes nothing: the dialog opens on its harmless button.
            page.keyboard().press("Enter");
            assertThat(dialog).isVisible();
            page.keyboard().press("Enter");
            assertThat(dialog).isHidden();

            page.reload();
            assertThat(speaker(page)).isVisible();
            org.assertj.core.api.Assertions.assertThat(sent).isEmpty();
        }
    }

    /** The dialog remembers its last answer, and Escape gives none, so it must not count as the "yes" from before. */
    @BrowserTest
    void escapeAfterAnEarlierYesForgetsNothing(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            List<String> sent = new CopyOnWriteArrayList<>();
            page.route("**/setup/forget", route -> {
                sent.add(route.request().postData());
                route.fulfill(new Route.FulfillOptions().setStatus(204)); // the browser stays on the page
            });
            page.navigate("/setup#paired-devices");
            forget(page, "Speaker").click();
            confirm(page, "Forget Speaker?", "Forget");
            page.waitForCondition(() -> sent.contains("id=speaker"));

            forget(page, "Living Room").click();
            assertThat(page.getByRole(AriaRole.DIALOG)).containsText("Forget Living Room?");
            page.keyboard().press("Escape");
            assertThat(page.getByRole(AriaRole.DIALOG)).isHidden();
            forget(page, "Bedroom").click();
            confirm(page, "Forget Bedroom?", "Forget");
            page.waitForCondition(() -> sent.contains("id=bedroom"));

            org.assertj.core.api.Assertions.assertThat(sent).containsExactly("id=speaker", "id=bedroom");
        }
    }

    @BrowserTest
    void aLongNameStaysInsideTheQuestionOnAPhone(String browser) {
        String name = "http://media.server.home.example.org:8096/Items/0123456789abcdef0123456789abcdef";
        adopt("long", name, "", "");
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/setup#paired-devices");

            forget(page, name).click();

            Locator dialog = page.getByRole(AriaRole.DIALOG);
            assertThat(dialog).containsText("Forget " + name);
            org.assertj.core.api.Assertions.assertThat(dialog.evaluate("el => el.scrollWidth <= el.clientWidth"))
                    .as("nothing is cut off at the dialog's edge").isEqualTo(true);
        }
    }

    @BrowserTest
    void aDeviceIsForgottenAlsoWithoutTheScriptThatAsks(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.route("**/js/confirm.js", Route::abort);
            page.navigate("/setup#paired-devices");

            forget(page, "Speaker").click();

            assertThat(page.locator("#paired-devices")).not().containsText("Speaker at 127.0.0.1");
        }
    }

    @BrowserTest
    void aForgottenDeviceLeavesTheDashboard(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/setup#paired-devices");

            forget(page, "Speaker").click();
            confirm(page, "Forget Speaker?", "Forget");

            assertThat(page.locator("#paired-devices").getByText("Forgot Speaker")).isInViewport();
            assertThat(page).hasURL(Pattern.compile(".*/setup#paired-devices$"));
            assertThat(page.locator("#paired-devices")).not().containsText("Speaker at 127.0.0.1");
            page.navigate("/?device=living");
            assertThat(page.locator("a.chip[data-device='speaker']")).hasCount(0);
            assertThat(page.locator("a.chip[data-device='living']")).isVisible();
        }
    }

    private static Locator connectJellyfin(Page page, FakeJellyfinServer server) {
        page.navigate("/setup#jellyfin");
        Locator jellyfin = page.locator("#jellyfin");
        jellyfin.getByLabel("Server address").fill(server.url().toString());
        jellyfin.getByLabel("Jellyfin user name").fill("andre");
        jellyfin.getByLabel("Jellyfin password").fill("user password");
        jellyfin.getByLabel("Home Control password (at least 10 characters)").fill(PASSWORD);
        jellyfin.getByLabel("Confirm Home Control password").fill(PASSWORD);
        button(jellyfin, "Connect: Jellyfin").click();
        assertThat(jellyfin.getByText("Connected to nas as andre")).isInViewport();
        return jellyfin;
    }

    /** Disconnecting waits for a server that may be asleep, and asks first: only the answer starts the wait. */
    @BrowserTest
    void aDisconnectSaysThatItWaitsOnlyOnceItIsConfirmed(String browser) throws IOException {
        try (FakeJellyfinServer server = new FakeJellyfinServer().withConnectableServer();
             BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator jellyfin = connectJellyfin(page, server);
            page.route("**/setup/sources/jellyfin/disconnect",
                    route -> route.fulfill(new Route.FulfillOptions().setStatus(204))); // the browser stays on the page

            button(jellyfin, "Disconnect: Jellyfin").click();
            button(page.getByRole(AriaRole.DIALOG), "Cancel").click();
            assertThat(button(jellyfin, "Disconnect: Jellyfin")).isEnabled();
            assertThat(page.locator("#pending-status")).isEmpty();

            button(jellyfin, "Disconnect: Jellyfin").click();
            confirm(page, "Disconnect Jellyfin?", "Disconnect");
            assertThat(button(jellyfin, "Disconnecting…")).isDisabled();
            assertThat(page.locator("#pending-status")).hasText("Disconnecting…");
        }
    }

    @BrowserTest
    void aJellyfinPlayerIsSavedWithoutLeavingTheJellyfinSection(String browser) throws IOException {
        adopt("shield", "Shield", "APP_LINK,ANDROID_APPS", "");
        try (FakeJellyfinServer server = new FakeJellyfinServer().withConnectableServer();
             BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator jellyfin = connectJellyfin(page, server);

            Locator player = jellyfin.getByRole(AriaRole.COMBOBOX, new Locator.GetByRoleOptions().setName("Shield"));
            player.selectOption("vlc");
            button(jellyfin, "Save player: Shield").click();

            assertThat(jellyfin.getByText("Player preference saved")).isInViewport();
            assertThat(page).hasURL(Pattern.compile(".*/setup#jellyfin$"));
            assertThat(player).hasValue("vlc");
        }
    }

    @BrowserTest
    void aPasswordSetInSetupGuardsTheAppUntilItIsRemoved(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/setup#account");
            Locator account = page.locator("#account");

            account.getByLabel("New password", new Locator.GetByLabelOptions().setExact(true)).fill(PASSWORD);
            account.getByLabel("Confirm new password", new Locator.GetByLabelOptions().setExact(true)).fill(PASSWORD);
            button(account, "Set password").click();
            assertThat(account.getByText("Password set. Every browser now needs it to open Home Control."))
                    .isInViewport();
            assertThat(page).hasURL(Pattern.compile(".*/setup#account$"));

            button(account, "Log out").click();
            assertThat(page).hasURL(Pattern.compile(".*/login.*"));
            page.navigate("/?device=living");
            assertThat(page).hasURL(Pattern.compile(".*/login.*"));

            page.locator("input[name=password]").fill(PASSWORD);
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Log in")).click();
            assertThat(page.locator(".rail[data-rail='e2e/picks']")).isVisible();

            page.navigate("/setup#account");
            account.locator("form[action='/setup/password/remove']").getByLabel("Current password").fill(PASSWORD);
            button(account, "Remove password").click();
            assertThat(account).containsText("Password removed. Anyone on your network can open Home Control.");

            try (BrowserSession stranger = Browsers.open(browser, baseUrl(), traceName + "-stranger")) {
                stranger.page().navigate("/?device=living");
                assertThat(stranger.page().locator(".rail[data-rail='e2e/picks']")).isVisible();
            }
        }
    }
}
