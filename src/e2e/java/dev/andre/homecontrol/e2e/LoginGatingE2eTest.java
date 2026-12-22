package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.APIRequestContext;
import com.microsoft.playwright.APIResponse;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.assertions.PageAssertions;
import com.microsoft.playwright.options.AriaRole;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.security.LoginService;
import dev.andre.homecontrol.security.RequestLoginContext;
import dev.andre.homecontrol.testsupport.FakeLoginContext;
import dev.andre.homecontrol.themes.ThemeCatalog;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

/** The login gate as the browser sees it (D6): redirect, wrong password, and every open PWA asset. */
class LoginGatingE2eTest extends E2eApplicationTest {

    private static final String PASSWORD = "correct horse";
    private static final String TOKEN = "not-a-real-token";

    @Autowired
    private LoginService login;

    @Autowired
    private ThemeCatalog themes;

    @BeforeEach
    void storeASecretAndRequireLogin() {
        login.storeSecrets(Map.of("e2e.token", TOKEN), PASSWORD, PASSWORD, new RequestLoginContext(new MockHttpServletRequest(), login));
    }

    @AfterEach
    void removeTheSecretAndTheLogin() {
        login.removeSecrets(List.of("e2e.token"));
        // The login outlives the last secret; the next test sets it again.
        login.removePassword(PASSWORD, FakeLoginContext.loggedInBrowser());
    }

    @BrowserTest
    void theDashboardRedirectsToLoginAndOpensAfterThePassword(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");
            assertThat(page).hasURL(Pattern.compile(".*/login.*"));
            page.screenshot(new Page.ScreenshotOptions().setPath(java.nio.file.Path.of(
                    System.getProperty("e2e.artifacts", "build/e2e-artifacts"), "ui-login-" + browser + ".png")));


            page.locator("input[name=password]").fill("wrong");
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Log in")).click();
            assertThat(page.locator(".error")).isVisible();
            assertThat(page).hasURL(Pattern.compile(".*/login.*"));

            page.locator("input[name=password]").fill(PASSWORD);
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Log in")).click();
            assertThat(page).hasURL(Pattern.compile(".*device=living.*"));
            assertThat(page.locator(".rail[data-rail='e2e/picks']")).isVisible();

            // /events is authorised: a pushed state reaches the logged-in tab.
            fakeDevices.push("living", DeviceState.initial());
            assertThat(page.locator("#status-living")).hasText("Offline");
            fakeDevices.push("living", new DeviceState(DeviceStatus.CONNECTED, true, "com.example.launcher",
                    0, 0, false, Instant.now()));
            assertThat(page.locator("#status-living")).hasText("Connected");

            // /devices/{id}/route-preview is authorised: the sheet resolves a real route, not an error.
            page.locator("button.tile[data-item='clip-1']").click();
            assertThat(page.locator("#sheet-route")).containsText("Open in the YouTube app");
        }
    }

    /** The choice is about the device in this room, not about who is logged in, and it lets nobody in. */
    @BrowserTest
    void aLogoutLeavesTheDeviceLastChosen(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            logIn(page);
            page.locator("a.chip[data-device='bedroom']").click();
            assertThat(page).hasURL(Pattern.compile(".*device=bedroom.*"));

            page.navigate("/setup#account");
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Log out")).click();
            assertThat(page).hasURL(Pattern.compile(".*/login.*"));
            page.navigate("/");
            assertThat(page).hasURL(Pattern.compile(".*/login.*"));

            page.locator("input[name=password]").fill(PASSWORD);
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Log in")).click();
            assertThat(page.locator("a.chip.selected")).hasAttribute("data-device", "bedroom");
        }
    }

    @BrowserTest
    void theLoginPageKeepsTheChosenThemeWithoutASession(String browser) {
        try (BrowserSession session = open(browser)) {
            session.context().addInitScript("localStorage.setItem('homecontrol.theme.v1', 'cyberpunk')");
            Page page = session.page();
            page.navigate("/?device=living");
            assertThat(page).hasURL(Pattern.compile(".*/login.*"));
            assertThat(page.locator("html")).hasAttribute("data-theme", "cyberpunk");
            assertThat(page.locator("body")).hasCSS("background-color", "rgb(7, 8, 13)");
            org.assertj.core.api.Assertions.assertThat(page.evaluate("""
                    async () => {
                        const family = getComputedStyle(document.body).fontFamily.split(',')[0].trim().replaceAll('"', '');
                        const weights = ['500', '700'];
                        await Promise.all(weights.map(weight => document.fonts.load(`${weight} 16px "${family}"`)));
                        return family.startsWith('theme-cyberpunk-') && weights.every(weight =>
                            Array.from(document.fonts).some(face => face.family.replaceAll('"', '') === family
                                && face.weight === weight && face.status === 'loaded'));
                    }
                    """)).as("The theme's fonts load before logging in").isEqualTo(true);
            page.screenshot(new Page.ScreenshotOptions().setPath(java.nio.file.Path.of(
                    System.getProperty("e2e.artifacts", "build/e2e-artifacts"), "ui-cyberpunk-login-" + browser + ".png")));
        }
    }

    @BrowserTest
    void recoveryLoginNeverLoadsTheSavedImportedStylesheetAndResetPersistsDefault(String browser) throws IOException {
        themes.install(ThemePackageFixtures.derivative(themes.export("cyberpunk"), "recovery-test", "Recovery test", "#123456"), null);
        try (BrowserSession session = open(browser)) {
            session.context().addInitScript("""
                    if (!localStorage.getItem('homecontrol.theme.v1')) {
                        localStorage.setItem('homecontrol.theme.v1', 'recovery-test');
                    }
                    """);
            Page page = session.page();
            List<String> importedRequests = new ArrayList<>();
            page.onRequest(request -> {
                if (request.url().contains("/themes/packages/recovery-test/")) importedRequests.add(request.url());
            });
            page.navigate("/setup/appearance/recovery");
            assertThat(page).hasURL(Pattern.compile(".*/login.*"));
            assertThat(page.locator("html")).hasAttribute("data-theme", "default");
            assertThat(page.locator("meta[name=theme-recovery]")).hasAttribute("content", "true");
            org.assertj.core.api.Assertions.assertThat(page.evaluate("() => window.homeControlTheme.select('recovery-test')"))
                    .isEqualTo(false);
            page.locator("input[name=password]").fill("wrong");
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Log in")).click();
            assertThat(page.locator(".error")).isVisible();
            assertThat(page.locator("html")).hasAttribute("data-theme", "default");
            page.locator("input[name=password]").fill(PASSWORD);
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Log in")).click();
            assertThat(page).hasURL(Pattern.compile(".*/setup/appearance/recovery$"));
            assertThat(page.locator("html")).hasAttribute("data-theme", "default");
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Reset to Default")).click();
            org.assertj.core.api.Assertions.assertThat(page.evaluate("() => localStorage.getItem('homecontrol.theme.v1')"))
                    .isEqualTo("default");
            page.navigate("/setup");
            assertThat(page.locator("html")).hasAttribute("data-theme", "default");
            org.assertj.core.api.Assertions.assertThat(importedRequests).isEmpty();
        } finally {
            themes.remove("recovery-test");
        }
    }

    @BrowserTest
    void pwaFilesStayReachableWithoutASession(String browser) {
        try (BrowserSession session = open(browser)) {
            APIRequestContext api = session.context().request();

            APIResponse manifest = api.get(baseUrl() + "/manifest.webmanifest");
            org.assertj.core.api.Assertions.assertThat(manifest.status()).isEqualTo(200);
            org.assertj.core.api.Assertions.assertThat(manifest.text()).contains("\"name\":\"Home Control\"");

            APIResponse icon = api.get(baseUrl() + "/icons/icon-192.png");
            org.assertj.core.api.Assertions.assertThat(icon.status()).isEqualTo(200);
            org.assertj.core.api.Assertions.assertThat(icon.headers().get("content-type")).contains("image/png");

            org.assertj.core.api.Assertions.assertThat(api.get(baseUrl() + "/events").status()).isEqualTo(401);
            org.assertj.core.api.Assertions.assertThat(api.get(baseUrl() + "/rails").status()).isEqualTo(401);
            org.assertj.core.api.Assertions.assertThat(
                    api.get(baseUrl() + "/devices/living/route-preview?source=e2e&item=clip-1").status()).isEqualTo(401);
        }
    }

    private static void logIn(Page page) {
        page.navigate("/?device=living");
        page.locator("input[name=password]").fill(PASSWORD);
        page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Log in")).click();
        assertThat(page).hasURL(Pattern.compile(".*device=living.*"));
    }

    /**
     * A reverse proxy answers 502 while the server restarts. The browser gives that stream up for good, so the page
     * opens a new one, and live updates come back without a reload.
     */
    @BrowserTest
    void aStreamAnsweredWithAnErrorStatusIsOpenedAgain(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            AtomicInteger refused = new AtomicInteger();
            page.route("**/events", route -> {
                if (refused.getAndIncrement() == 0) {
                    route.fulfill(new Route.FulfillOptions().setStatus(502).setBody("Bad Gateway"));
                } else {
                    route.resume();
                }
            });
            logIn(page);

            assertThat(page.locator("#connection-status")).hasText("Live updates");
            org.assertj.core.api.Assertions.assertThat(refused.get()).as("the stream that got a 502, and the new one")
                    .isGreaterThanOrEqualTo(2);
            // The fake devices start connected: only a change shows that the new stream delivers.
            fakeDevices.push("living", DeviceState.initial());
            assertThat(page.locator("#status-living")).hasText("Offline");
        }
    }

    /** A new password ends this browser's login: its stream is closed, and the page goes to the login page. */
    @BrowserTest
    void aPageWhoseLoginEndedGoesToTheLoginPage(String browser) {
        String next = "another household password";
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            logIn(page);
            assertThat(page.locator("#connection-status")).hasText("Live updates");

            login.changePassword(PASSWORD, next, next, new RequestLoginContext(new MockHttpServletRequest(), login));

            assertThat(page).hasURL(Pattern.compile(".*/login\\?next=%2F%3Fdevice%3Dliving$"),
                    new PageAssertions.HasURLOptions().setTimeout(20_000));
        } finally {
            login.changePassword(next, PASSWORD, PASSWORD, new RequestLoginContext(new MockHttpServletRequest(), login));
        }
    }

    @BrowserTest
    void theTokenNeverReachesThePage(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");
            page.locator("input[name=password]").fill(PASSWORD);
            page.getByRole(AriaRole.BUTTON, new Page.GetByRoleOptions().setName("Log in")).click();
            assertThat(page).hasURL(Pattern.compile(".*device=living.*"));

            org.assertj.core.api.Assertions.assertThat(page.content()).doesNotContain(TOKEN);

            APIResponse rails = page.request().get(baseUrl() + "/rails");
            org.assertj.core.api.Assertions.assertThat(rails.text()).doesNotContain(TOKEN);
        }
    }
}
