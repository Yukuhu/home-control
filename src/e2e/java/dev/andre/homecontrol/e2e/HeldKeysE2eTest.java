package dev.andre.homecontrol.e2e;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.microsoft.playwright.CDPSession;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.BoundingBox;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.KeyPress;
import dev.andre.homecontrol.core.RemoteKey;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What a key does while it is held down: on the keyboard, where the operating system repeats it, and on the remote's
 * buttons, with a mouse or a finger. The page's clock stands still and moves only as far as a test says, so each
 * press is due at a known moment; {@code window.sent} lists the keys as the page sends them, before any answer.
 */
class HeldKeysE2eTest extends E2eApplicationTest {

    /** How long a button is held before it repeats, and how long it waits between two repeats. */
    private static final int HOLD_MS = 400;
    private static final int REPEAT_MS = 150;

    private static Page openRemote(BrowserSession session) {
        Page page = session.page();
        page.addInitScript("""
                window.sent = [];
                window.answered = 0;
                const send = window.fetch;
                window.deliver = send.bind(window);
                window.fetch = async (url, options) => {
                    const key = /\\/key\\/(\\w+)/.exec(String(url))?.[1];
                    if (!key) return send(url, options);
                    window.sent.push(key);
                    try { return await window.deliver(url, options); }
                    finally { window.answered++; }
                };
                window.addEventListener("pointerdown", (event) => { window.pointer = event.pointerId; }, true);
                """);
        page.clock().install();
        page.navigate("/?device=living&remote=open");
        assertThat(page.locator("#connection-status")).hasText("Live updates");
        page.clock().pauseAt(((Number) page.evaluate("() => Date.now()")).longValue() + 2000);
        return page;
    }

    private static Locator remoteButton(Page page, String name) {
        return page.locator("[data-remote]").getByRole(AriaRole.BUTTON,
                new Locator.GetByRoleOptions().setName(name).setExact(true));
    }

    private static double[] centerOf(Locator element) {
        element.scrollIntoViewIfNeeded();
        BoundingBox box = element.boundingBox();
        return new double[] {box.x + box.width / 2, box.y + box.height / 2};
    }

    private static void pressMouseOn(Page page, Locator button) {
        double[] center = centerOf(button);
        page.mouse().move(center[0], center[1]);
        page.mouse().down();
    }

    @SuppressWarnings("unchecked")
    private static List<String> sent(Page page) {
        return (List<String>) page.evaluate("() => window.sent");
    }

    private static void assertSent(Page page, String key, int times) {
        org.assertj.core.api.Assertions.assertThat(sent(page)).isEqualTo(Collections.nCopies(times, key));
    }

    /** Until every press so far has its answer: the next repeat may go out only then. */
    private static void waitForAnswers(Page page) {
        page.waitForCondition(() -> Boolean.TRUE.equals(page.evaluate("() => window.answered === window.sent.length")));
    }

    /** One more beat of a held button. */
    private static void beat(Page page) {
        waitForAnswers(page);
        page.clock().runFor(REPEAT_MS);
    }

    /** As the operating system does it for a key that stays down: the same keydown, again and again. */
    private static void autoRepeat(Page page, String key, int times) {
        for (int i = 0; i < times; i++) {
            page.keyboard().down(key);
        }
    }

    private void awaitRecorded(RemoteKey key, int times) {
        await().until(() -> fakeDevices.recorded("living").size() == times);
        org.assertj.core.api.Assertions.assertThat(fakeDevices.recorded("living"))
                .containsOnly(new Action.PressKey(key, KeyPress.SHORT));
    }

    @BrowserTest
    void anArrowKeyHeldOnTheKeyboardMovesAtTheRemotesPace(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = openRemote(session);
            page.locator("main h1").evaluate("el => { document.activeElement.blur(); el.scrollIntoView(); }");

            autoRepeat(page, "ArrowDown", 20);
            assertSent(page, "DPAD_DOWN", 1);

            waitForAnswers(page);
            page.clock().runFor(REPEAT_MS);
            autoRepeat(page, "ArrowDown", 20);
            assertSent(page, "DPAD_DOWN", 2);

            page.keyboard().up("ArrowDown");
            page.keyboard().press("ArrowDown");
            page.keyboard().press("ArrowDown");
            assertSent(page, "DPAD_DOWN", 4);
            awaitRecorded(RemoteKey.DPAD_DOWN, 4);
        }
    }

    @BrowserTest
    void aKeyThatDoesOneThingDoesItOnceHoweverLongItIsHeld(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = openRemote(session);
            page.evaluate("() => document.activeElement.blur()");

            for (String key : new String[] {"m", "Backspace", "Space"}) {
                autoRepeat(page, key, 5);
                waitForAnswers(page);
                page.clock().runFor(REPEAT_MS);
                autoRepeat(page, key, 5);
                page.keyboard().up(key);
            }

            org.assertj.core.api.Assertions.assertThat(sent(page)).containsExactly("VOLUME_MUTE", "BACK", "PLAY_PAUSE");
        }
    }

    @BrowserTest
    void theTouchpadsKeysFollowTheSameRule(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = openRemote(session);
            page.getByRole(AriaRole.TAB, new Page.GetByRoleOptions().setName("Touchpad")).click();
            page.locator("#touchpad").focus();

            autoRepeat(page, "ArrowRight", 20);
            assertSent(page, "DPAD_RIGHT", 1);
            waitForAnswers(page);
            page.clock().runFor(REPEAT_MS);
            autoRepeat(page, "ArrowRight", 20);
            page.keyboard().up("ArrowRight");
            assertSent(page, "DPAD_RIGHT", 2);

            waitForAnswers(page);
            page.clock().runFor(REPEAT_MS);
            autoRepeat(page, "Enter", 5);
            waitForAnswers(page);
            page.clock().runFor(REPEAT_MS);
            autoRepeat(page, "Enter", 5);
            page.keyboard().up("Enter");
            org.assertj.core.api.Assertions.assertThat(sent(page))
                    .containsExactly("DPAD_RIGHT", "DPAD_RIGHT", "DPAD_CENTER");
        }
    }

    @BrowserTest
    void theArrowsAndBackspaceWorkOnAFocusedRemoteButtonWhileEnterAndSpacePressIt(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = openRemote(session);
            remoteButton(page, "Vol +").focus();

            for (String key : new String[] {"ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", "Backspace"}) {
                page.keyboard().press(key);
            }
            page.keyboard().press("Enter");
            page.keyboard().press("Space");

            org.assertj.core.api.Assertions.assertThat(sent(page)).containsExactly(
                    "DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT", "BACK", "VOLUME_UP", "VOLUME_UP");
            assertThat(remoteButton(page, "Vol +")).isFocused();

            // Elsewhere a button keeps every key to itself.
            page.locator(".drawer-close").focus();
            page.keyboard().press("ArrowUp");
            org.assertj.core.api.Assertions.assertThat(sent(page)).hasSize(7);
        }
    }

    /** A browser presses a focused button again for each repeat of a held Enter. */
    @BrowserTest
    void enterHeldOnAFocusedRemoteButtonRepeatsItNoFasterThanAFinger(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = openRemote(session);
            remoteButton(page, "Vol +").focus();

            autoRepeat(page, "Enter", 20);
            assertSent(page, "VOLUME_UP", 1);
            waitForAnswers(page);
            page.clock().runFor(REPEAT_MS);
            autoRepeat(page, "Enter", 20);
            page.keyboard().up("Enter");
            assertSent(page, "VOLUME_UP", 2);

            remoteButton(page, "Home").focus();
            autoRepeat(page, "Enter", 5);
            waitForAnswers(page);
            page.clock().runFor(REPEAT_MS);
            autoRepeat(page, "Enter", 5);
            page.keyboard().up("Enter");
            org.assertj.core.api.Assertions.assertThat(sent(page)).containsExactly("VOLUME_UP", "VOLUME_UP", "HOME");
        }
    }

    /** The first press moves the focus into the sheet, and each repeat would press what has it then: ✕, the item, ✕. */
    @BrowserTest
    void enterHeldOnAnItemOpensItsPlaySheetOnce(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");
            page.locator("button.tile[data-item='clip-1']").focus();

            autoRepeat(page, "Enter", 6);
            page.keyboard().up("Enter");

            assertThat(page.locator("#play-sheet")).isVisible();
            assertThat(page.locator("#sheet-play")).isEnabled();
        }
    }

    @BrowserTest
    void aButtonHeldWithTheMouseRepeatsUntilItIsReleased(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = openRemote(session);

            pressMouseOn(page, remoteButton(page, "Vol +"));
            page.clock().runFor(HOLD_MS - 1);
            assertSent(page, "VOLUME_UP", 0);
            page.clock().runFor(1);
            assertSent(page, "VOLUME_UP", 1);
            beat(page);
            beat(page);
            beat(page);
            assertSent(page, "VOLUME_UP", 4);

            page.mouse().up();
            waitForAnswers(page);
            page.clock().runFor(2000);
            assertSent(page, "VOLUME_UP", 4);
            awaitRecorded(RemoteKey.VOLUME_UP, 4);
        }
    }

    @BrowserTest
    void everyTapGoesOutAtOnceAndOnce(String browser) {
        fakeDevices.delayNextPress(KeyPress.SHORT, Duration.ofMillis(500));
        try (BrowserSession session = open(browser)) {
            Page page = openRemote(session);
            Locator down = remoteButton(page, "Down");

            down.click();
            down.tap();
            down.click();
            assertSent(page, "DPAD_DOWN", 3);

            // A slow tap is held just long enough to count as one press, not as two.
            pressMouseOn(page, down);
            page.clock().runFor(HOLD_MS + REPEAT_MS - 1);
            page.mouse().up();
            assertSent(page, "DPAD_DOWN", 4);

            // The press after a hold is a press of its own again, also when it comes from the keyboard.
            down.click();
            down.focus();
            page.keyboard().press("Enter");
            assertSent(page, "DPAD_DOWN", 6);

            waitForAnswers(page);
            page.clock().runFor(2000);
            assertSent(page, "DPAD_DOWN", 6);
            awaitRecorded(RemoteKey.DPAD_DOWN, 6);
        }
    }

    @BrowserTest
    void aButtonThatDoesOneThingDoesItOnceHoweverLongItIsHeld(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = openRemote(session);

            pressMouseOn(page, remoteButton(page, "Home"));
            page.clock().runFor(2000);
            assertSent(page, "HOME", 0);
            page.mouse().up();

            assertSent(page, "HOME", 1);
        }
    }

    @BrowserTest
    void aRepeatIsDroppedWhileThePressBeforeItIsOnItsWay(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = openRemote(session);
            // The next press alone waits for its answer until the test lets it come.
            page.evaluate("""
                    () => {
                        const deliver = window.deliver;
                        const answer = new Promise((resolve) => { window.letTheAnswerCome = resolve; });
                        window.deliver = async (url, options) => {
                            window.deliver = deliver;
                            await answer;
                            return deliver(url, options);
                        };
                    }""");

            pressMouseOn(page, remoteButton(page, "Down"));
            page.clock().runFor(HOLD_MS + 4 * REPEAT_MS);
            assertSent(page, "DPAD_DOWN", 1);

            // The answer releases none of the four that were dropped; the next beat sends the next press.
            page.evaluate("() => window.letTheAnswerCome()");
            waitForAnswers(page);
            assertSent(page, "DPAD_DOWN", 1);
            beat(page);
            assertSent(page, "DPAD_DOWN", 2);
            page.mouse().up();
        }
    }

    @BrowserTest
    void aHeldButtonStopsWhenItIsLeftCancelledOrOutOfSight(String browser) {
        List<String> endings = List.of(
                "b => b.dispatchEvent(new PointerEvent('pointercancel', { bubbles: true, pointerId: window.pointer }))",
                "() => { Object.defineProperty(document, 'hidden', { value: true, configurable: true });"
                        + " document.dispatchEvent(new Event('visibilitychange')); delete document.hidden; }",
                "() => window.dispatchEvent(new PageTransitionEvent('pagehide'))",
                "() => window.dispatchEvent(new Event('blur'))",
                // The mouse's menu hides the release from the page.
                "b => b.dispatchEvent(new MouseEvent('contextmenu', { bubbles: true, cancelable: true }))",
                // A dialog says that it closed a moment after it did.
                "b => new Promise(closed => { const remote = b.closest('dialog');"
                        + " remote.addEventListener('close', () => closed(), { once: true }); remote.close(); })");
        for (String ending : endings) {
            try (BrowserSession session = open(browser)) {
                Page page = openRemote(session);
                Locator left = remoteButton(page, "Left");
                pressMouseOn(page, left);
                page.clock().runFor(HOLD_MS);
                beat(page);
                assertSent(page, "DPAD_LEFT", 2);

                left.evaluate(ending);

                waitForAnswers(page);
                page.clock().runFor(1000);
                org.assertj.core.api.Assertions.assertThat(sent(page)).as(ending).hasSize(2);
                page.mouse().up();
                org.assertj.core.api.Assertions.assertThat(sent(page)).as("The release after %s", ending).hasSize(2);
            }
        }
    }

    @BrowserTest
    void leavingAHeldButtonStopsItAndComingBackDoesNotStartItAgain(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = openRemote(session);
            Locator down = remoteButton(page, "Down");
            pressMouseOn(page, down);
            page.clock().runFor(HOLD_MS);
            assertSent(page, "DPAD_DOWN", 1);
            waitForAnswers(page);

            page.mouse().move(2, 2);
            page.clock().runFor(1000);
            double[] center = centerOf(down);
            page.mouse().move(center[0], center[1]);
            page.clock().runFor(1000);
            assertSent(page, "DPAD_DOWN", 1);
            page.mouse().up();
            assertSent(page, "DPAD_DOWN", 1);
        }
    }

    /** A hold let go beside its button ends without a click, so the next click on the button is a tap. */
    @BrowserTest
    void theTapAfterAHoldThatSlidOffItsButtonCounts(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = openRemote(session);
            Locator down = remoteButton(page, "Down");
            pressMouseOn(page, down);
            page.clock().runFor(HOLD_MS);
            assertSent(page, "DPAD_DOWN", 1);
            page.mouse().move(2, 2);
            page.mouse().up();
            assertSent(page, "DPAD_DOWN", 1);

            down.click();
            assertSent(page, "DPAD_DOWN", 2);
        }
    }

    @BrowserTest
    void aTapThatFailsLateDoesNotStopTheHoldAfterIt(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = openRemote(session);
            // The next press alone is held up, and fails when the test says so.
            page.evaluate("""
                    () => {
                        const deliver = window.deliver;
                        window.deliver = () => new Promise((answer) => {
                            window.deliver = deliver;
                            window.failTheTap = () => answer(new Response("Living Room could not be reached",
                                { status: 409, headers: { "Content-Type": "text/plain" } }));
                        });
                    }""");
            Locator down = remoteButton(page, "Down");
            down.click();

            pressMouseOn(page, down);
            page.clock().runFor(HOLD_MS);
            assertSent(page, "DPAD_DOWN", 2);
            page.waitForCondition(() -> Boolean.TRUE.equals(page.evaluate("() => window.answered === 1")));
            page.evaluate("() => window.failTheTap()");
            assertThat(page.locator("#toast .toast-text")).hasText("Living Room could not be reached");

            beat(page);
            beat(page);
            page.mouse().up();
            assertSent(page, "DPAD_DOWN", 4);
        }
    }

    @BrowserTest
    void aHeldKeyTheDeviceRefusesSaysSoOnceAndStops(String browser) {
        adopt("living", "Living Room", "REMOTE_KEYS", "PressKey");
        try (BrowserSession session = open(browser)) {
            Page page = openRemote(session);

            pressMouseOn(page, remoteButton(page, "Right"));
            page.clock().runFor(HOLD_MS);
            assertThat(page.locator("#toast .toast-text")).hasText("Living Room refused to PressKey");
            beat(page);
            beat(page);
            page.mouse().up();
            assertSent(page, "DPAD_RIGHT", 1);

            remoteButton(page, "Right").click();
            assertSent(page, "DPAD_RIGHT", 2);
        }
    }

    @BrowserTest
    void aFingerHoldsAButtonLikeTheMouse(String browser) {
        try (BrowserSession session = Browsers.open(browser, baseUrl(), traceName, true)) {
            Page page = openRemote(session);
            Locator down = remoteButton(page, "Down");
            Map<String, Object> finger = Map.of("pointerType", "touch", "pointerId", 7, "isPrimary", true,
                    "bubbles", true, "button", 0);

            down.dispatchEvent("pointerdown", finger);
            page.clock().runFor(HOLD_MS);
            beat(page);
            assertSent(page, "DPAD_DOWN", 2);
            // A long press opens a menu on some touch screens, and the menu would take the finger away.
            org.assertj.core.api.Assertions.assertThat(down.evaluate("b => b.dispatchEvent("
                    + "new MouseEvent('contextmenu', { bubbles: true, cancelable: true }))")).isEqualTo(false);

            down.dispatchEvent("pointerup", finger);
            down.dispatchEvent("click", Map.of("bubbles", true, "detail", 1));
            waitForAnswers(page);
            page.clock().runFor(1000);
            assertSent(page, "DPAD_DOWN", 2);

            down.tap();
            assertSent(page, "DPAD_DOWN", 3);
        }
    }

    /** Only Chromium takes real touches from a test: a finger keeps the button it landed on, even off the button. */
    @Test
    void aRealFingerThatSlidesOffAButtonOrScrollsTheRemoteStopsIt() {
        assumeTrue(Browsers.names().anyMatch("chromium"::equals), "Chromium is not selected for this run");
        try (BrowserSession session = Browsers.open("chromium", baseUrl(), traceName, true)) {
            Page page = openRemote(session);
            double[] down = centerOf(remoteButton(page, "Down"));
            CDPSession cdp = session.context().newCDPSession(page);
            try {
                touch(cdp, "touchStart", down[0], down[1]);
                page.clock().runFor(HOLD_MS);
                beat(page);
                assertSent(page, "DPAD_DOWN", 2);
                touch(cdp, "touchMove", down[0] + 150, down[1]);
                waitForAnswers(page);
                page.clock().runFor(1000);
                assertSent(page, "DPAD_DOWN", 2);
                touch(cdp, "touchEnd", 0, 0);

                // Dragging the remote by one of its buttons sends nothing at all.
                touch(cdp, "touchStart", down[0], down[1]);
                touch(cdp, "touchMove", down[0], down[1] - 80);
                page.clock().runFor(1000);
                touch(cdp, "touchEnd", 0, 0);
                assertSent(page, "DPAD_DOWN", 2);
            } finally {
                cdp.detach();
            }
        }
    }

    private static void touch(CDPSession cdp, String type, double x, double y) {
        JsonArray points = new JsonArray();
        if (!type.equals("touchEnd")) {
            JsonObject point = new JsonObject();
            point.addProperty("x", x);
            point.addProperty("y", y);
            points.add(point);
        }
        JsonObject parameters = new JsonObject();
        parameters.addProperty("type", type);
        parameters.add("touchPoints", points);
        cdp.send("Input.dispatchTouchEvent", parameters);
    }
}
