package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.time.Instant;
import java.util.Map;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;

/** Messages reach a screen reader, and stay long enough for whoever needs them. */
class ToastE2eTest extends E2eApplicationTest {

    private static final String REFUSED = "Den Speaker refused to PressKey";

    @BeforeEach
    void adoptADeviceThatRefusesKeys() {
        enrollment.adopt(new Device("den", "Den Speaker", DeviceKind.ANDROID_TV, "127.0.0.1",
                Map.of("e2e-fake", Map.of("caps", "REMOTE_KEYS", "fail", "PressKey")), Instant.now()));
    }

    @AfterEach
    void forgetIt() {
        enrollment.forget("den");
    }

    /** A live region is announced only when it was in the accessibility tree, empty, before its text changed. */
    private static void assertRegionsWaitForAMessage(Page page) {
        for (String region : new String[] {"#toast-status", "#toast-alert"}) {
            assertThat(page.locator(region)).hasText("");
            org.assertj.core.api.Assertions.assertThat(page.locator(region).evaluate("el => el.checkVisibility()"))
                    .as("%s is rendered while it is empty", region).isEqualTo(true);
        }
        assertThat(page.locator("#toast-status")).hasRole(AriaRole.STATUS);
        assertThat(page.locator("#toast-alert")).hasRole(AriaRole.ALERT);
        assertThat(page.locator("#toast")).isHidden();
    }

    /** Opens a page whose clock only the test moves from here on. */
    private static void navigateWithAStoppedClock(Page page, String path) {
        page.clock().install();
        page.navigate(path);
        page.clock().pauseAt(((Number) page.evaluate("Date.now()")).longValue() + 10_000);
    }

    private static void failWithAnOfferToTryAnotherWay(Page page) {
        page.locator("button.tile[data-item='clip-1']").click();
        page.locator("#sheet-play").click();
        assertThat(toastButton(page, "Try Cast with the Default Media Receiver")).isVisible();
    }

    private static void pressARefusedKey(Page page) {
        page.locator("main h1").click();
        page.keyboard().press("h");
        assertThat(page.locator("#toast .toast-text")).hasText(REFUSED);
    }

    private static void showAnotherMessage(Page page) {
        page.evaluate("async () => (await import('/js/toast.js')).toast('Another message')");
    }

    private static Locator toastButton(Page page, String name) {
        return page.locator("#toast").getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName(name));
    }

    @BrowserTest
    void aFailureIsAnnouncedAtOnceAndASuccessPolitely(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.clock().install();
            page.navigate("/?device=den");
            assertRegionsWaitForAMessage(page);

            page.keyboard().press("h");
            assertThat(page.locator("#toast-alert")).hasText(REFUSED);
            assertThat(page.locator("#toast-status")).hasText("");
            page.clock().fastForward(5_000);
            assertRegionsWaitForAMessage(page);

            page.navigate("/?device=living");
            page.locator("button.tile[data-item='clip-1']").click();
            page.locator("#sheet-play").click();
            assertThat(page.locator("#toast-status")).hasText("Open in the YouTube app on Living Room");
            assertThat(page.locator("#toast-alert")).hasText("");

            // A hint that nothing may have started is no failure, so it does not interrupt either.
            page.clock().runFor(5_100);
            assertThat(page.locator("#toast-status")).containsText("may not be installed");
            assertThat(page.locator("#toast-alert")).hasText("");
        }
    }

    /** The page behind an open remote is inert, also for a screen reader, so the live regions move into the remote. */
    @BrowserTest
    void aFailureIsAnnouncedInsideTheRemoteOnAPhone(String browser) {
        try (BrowserSession session = Browsers.open(browser, baseUrl(), traceName, true)) {
            Page page = session.page();
            navigateWithAStoppedClock(page, "/?device=den&remote=open");
            Locator remote = page.locator("#remote-drawer");

            remote.locator("[data-key=HOME]").click();
            assertThat(remote.locator("#toast")).isVisible();
            page.clock().runFor(200);
            assertThat(remote.locator("#toast-alert")).hasText(REFUSED);

            // The message goes along when the remote closes, but it was already read out.
            remote.locator(".drawer-close").click();
            assertThat(page.locator("body > #toast")).isVisible();
            assertThat(page.locator("body > #toast-announcer > #toast-alert")).hasText("");
        }
    }

    /** An alert that arrives somewhere with its words already in it is read out, also when they are old. */
    @BrowserTest
    void anOfferLeftOpenIsNotReadOutAgainWithTheNextPlaySheet(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            navigateWithAStoppedClock(page, "/?device=bedroom");
            failWithAnOfferToTryAnotherWay(page);
            assertThat(page.locator("body > #toast-announcer")).isAttached();
            page.clock().runFor(200);
            assertThat(page.locator("#toast-alert")).containsText("Bedroom refused to OpenAppLink");

            page.locator("button.tile[data-item='clip-1']").click();
            assertThat(page.locator("#play-sheet #toast-alert")).hasText("");
            page.locator("#play-sheet .sheet-close").click();
            assertThat(page.locator("body > #toast-announcer > #toast-alert")).hasText("");
            assertThat(toastButton(page, "Try Cast with the Default Media Receiver")).isVisible();
        }
    }

    /** The browser says that a dialog closed when it draws its next frame, which on a slow phone can take a while. */
    @BrowserTest
    void aFailureThatClosesThePlaySheetIsAnnouncedOnceTheSheetIsGone(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            navigateWithAStoppedClock(page, "/?device=bedroom");
            page.evaluate("""
                    () => document.addEventListener("close", (event) => {
                        if (event.isTrusted) event.stopImmediatePropagation(); // the test sends its own, later
                    }, { capture: true })""");
            failWithAnOfferToTryAnotherWay(page);

            page.clock().runFor(200);
            assertThat(page.locator("#play-sheet #toast-alert")).hasText("");
            page.locator("#play-sheet").dispatchEvent("close");

            assertThat(page.locator("body > #toast-announcer > #toast-alert")).hasText("");
            page.clock().runFor(200);
            assertThat(page.locator("#toast-alert")).containsText("Bedroom refused to OpenAppLink");
        }
    }

    @BrowserTest
    void anOfferToTryAnotherWayStaysUntilItIsClosed(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.clock().install();
            page.navigate("/?device=bedroom");
            failWithAnOfferToTryAnotherWay(page);
            assertThat(page.locator("#toast-alert")).containsText("Bedroom refused to OpenAppLink");

            page.clock().fastForward(60_000);

            assertThat(toastButton(page, "Try Cast with the Default Media Receiver")).isVisible();
            // Whoever reads the page finds the message once, where the button is.
            assertThat(page.locator("#toast-alert")).hasText("");
            toastButton(page, "Close this message").click();
            assertThat(page.locator("#toast")).isHidden();
            org.assertj.core.api.Assertions.assertThat(fakeDevices.recorded("bedroom")).hasSize(1);
        }
    }

    /** The next message goes by itself, although it appears where Play was tapped: a touch screen has no pointer there. */
    @BrowserTest
    void anOfferToTryAnotherWayGivesWayToTheNextMessage(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.clock().install();
            page.navigate("/?device=bedroom");
            failWithAnOfferToTryAnotherWay(page);

            showAnotherMessage(page);

            assertThat(page.locator("#toast .toast-text")).hasText("Another message");
            assertThat(page.locator("#toast .toast-action")).isHidden();
            page.clock().fastForward(5_000);
            assertThat(page.locator("#toast")).isHidden();
        }
    }

    /** The button that had the focus is gone with the offer, and the focus would fall to the start of the page. */
    @BrowserTest
    void anOfferReplacedUnderTheFocusLeavesTheFocusOnTheMessage(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=bedroom");
            failWithAnOfferToTryAnotherWay(page);
            page.locator("#search-q").focus();
            toastButton(page, "Try Cast with the Default Media Receiver").focus();

            showAnotherMessage(page);

            assertThat(toastButton(page, "Close this message")).isFocused();
            page.keyboard().press("Enter");
            assertThat(page.locator("#toast")).isHidden();
            assertThat(page.locator("#search-q")).isFocused();
        }
    }

    @BrowserTest
    void aMessageUnderThePointerStaysUntilThePointerLeaves(String browser) {
        try (BrowserSession session = Browsers.openDesktop(browser, baseUrl(), traceName)) {
            Page page = session.page();
            navigateWithAStoppedClock(page, "/?device=den");
            pressARefusedKey(page);

            page.locator("#toast .toast-text").hover();
            page.clock().fastForward(60_000);
            assertThat(page.locator("#toast")).isVisible();

            // Leaving in the middle of a period starts a whole new one.
            page.clock().runFor(3_000);
            page.mouse().move(1, 1);
            page.clock().runFor(3_000);
            assertThat(page.locator("#toast")).isVisible();
            page.clock().runFor(2_000);
            assertThat(page.locator("#toast")).isHidden();
        }
    }

    @BrowserTest
    void aMessageWithTheFocusStaysAndClosingItGivesTheFocusBack(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.clock().install();
            page.navigate("/?device=den");
            pressARefusedKey(page);
            Locator search = page.locator("#search-q");
            Locator close = toastButton(page, "Close this message");

            search.focus();
            close.focus();
            page.clock().fastForward(60_000);
            assertThat(close).isFocused();

            page.keyboard().press("Enter");
            assertThat(page.locator("#toast")).isHidden();
            assertThat(search).isFocused();
        }
    }

    @BrowserTest
    void aMessageTheFocusLeftGoesAfterAWhile(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            navigateWithAStoppedClock(page, "/?device=den");
            pressARefusedKey(page);

            toastButton(page, "Close this message").focus();
            page.clock().fastForward(60_000);
            assertThat(page.locator("#toast")).isVisible();

            page.clock().runFor(3_000);
            page.locator("#search-q").focus();
            page.clock().runFor(3_000);
            assertThat(page.locator("#toast")).isVisible();
            page.clock().runFor(2_000);
            assertThat(page.locator("#toast")).isHidden();
            assertThat(page.locator("#search-q")).isFocused();
        }
    }
}
