package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.options.AriaRole;
import com.microsoft.playwright.options.BoundingBox;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.KeyPress;
import dev.andre.homecontrol.core.RemoteKey;
import org.junit.jupiter.api.AfterEach;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Pattern;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The remote's controls beyond the keys: playback, volume, inputs, speaker groups, and the reasons for a refusal. */
class DeviceControlsE2eTest extends E2eApplicationTest {

    @AfterEach
    void forgetTheExtraDevices() {
        enrollment.forget("den");
    }

    private void adoptDen(String caps, String fail, Map<String, String> extra) {
        Map<String, String> settings = new java.util.LinkedHashMap<>(Map.of("caps", caps, "fail", fail));
        settings.putAll(extra);
        enrollment.adopt(new Device("den", "Den Speaker", DeviceKind.ANDROID_TV, "127.0.0.1",
                Map.of("e2e-fake", settings), Instant.now()));
    }

    private static Locator openRemote(Page page) {
        page.navigate("/?device=den");
        page.locator(".drawer-toggle").click();
        Locator remote = page.locator("#remote-drawer");
        assertThat(remote).isVisible();
        return remote;
    }

    private static Locator button(Locator scope, String name) {
        return scope.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName(name).setExact(true));
    }

    private static void slideTo(Locator slider, int level) {
        // A range input has no text to fill: set it and send the change its user would.
        slider.evaluate("(input, level) => { input.value = String(level);"
                + " input.dispatchEvent(new Event('change', { bubbles: true })); }", level);
    }

    @BrowserTest
    void playbackButtonsAndTheVolumeSliderReachARenderer(String browser) {
        adoptDen("MEDIA_RENDERER,VOLUME", "", Map.of());
        try (BrowserSession session = open(browser)) {
            Locator playback = openRemote(session.page()).locator("section.renderer");

            button(playback, "Pause").click();
            await().until(() -> fakeDevices.recorded("den").contains(new Action.Pause()));
            button(playback, "Play").click();
            await().until(() -> fakeDevices.recorded("den").contains(new Action.Resume()));
            button(playback, "Mute").click();
            await().until(() -> fakeDevices.recorded("den").contains(new Action.Mute(true)));
            button(playback, "Unmute").click();
            await().until(() -> fakeDevices.recorded("den").contains(new Action.Mute(false)));
            slideTo(playback.locator("#volume-den"), 35);
            await().until(() -> fakeDevices.recorded("den").contains(new Action.SetVolume(35)));
            button(playback, "Stop").click();
            await().until(() -> fakeDevices.recorded("den").contains(new Action.Stop()));

            org.assertj.core.api.Assertions.assertThat(fakeDevices.recorded("den")).containsExactly(
                    new Action.Pause(), new Action.Resume(), new Action.Mute(true), new Action.Mute(false),
                    new Action.SetVolume(35), new Action.Stop());
        }
    }

    @BrowserTest
    void aCastReceiverOffersPauseAndPlayVolumeMuteAndStopCasting(String browser) {
        adoptDen("CAST_RECEIVER,VOLUME", "", Map.of());
        try (BrowserSession session = open(browser)) {
            Locator remote = openRemote(session.page());
            Locator cast = remote.locator("section.cast");
            assertThat(remote.locator("section.renderer")).hasCount(0);

            button(cast, "Pause").click();
            await().until(() -> fakeDevices.recorded("den").contains(new Action.Pause()));
            button(cast, "Play").click();
            await().until(() -> fakeDevices.recorded("den").contains(new Action.Resume()));
            slideTo(cast.locator("#volume-den"), 60);
            await().until(() -> fakeDevices.recorded("den").contains(new Action.SetVolume(60)));
            button(cast, "Mute").click();
            await().until(() -> fakeDevices.recorded("den").contains(new Action.Mute(true)));
            button(cast, "Stop casting").click();
            await().until(() -> fakeDevices.recorded("den").contains(new Action.Stop()));
        }
    }

    /** Opens the remote of a device on a page whose clock stands still, and focuses its volume slider. */
    private Locator focusVolumeSliderAt(int percent, Page page) {
        adoptDen("CAST_RECEIVER,VOLUME", "", Map.of());
        navigateWithAStoppedClock(page, "/?device=den&remote=open");
        assertThat(page.locator("#connection-status")).hasText("Live updates");
        Locator slider = page.locator("#volume-den");
        reportVolume(page, percent);
        assertThat(slider).hasValue(String.valueOf(percent));
        slider.focus();
        return slider;
    }

    /** The device says how loud it is. Once this returns, the page knows, and the slider has taken it or put it off. */
    private void reportVolume(Page page, int percent) {
        fakeDevices.push("den", new DeviceState(DeviceStatus.CONNECTED, true, "com.example.launcher",
                percent, 100, false, Instant.now()));
        assertThat(page.locator("#vol-den")).hasText("vol " + percent + "%");
    }

    private void waitUntilTheDeviceGot(int level, Page page) {
        page.waitForCondition(() -> fakeDevices.recorded("den").contains(new Action.SetVolume(level)));
    }

    private void stepUpTo(int level, Locator slider) {
        slider.press("ArrowRight");
        waitUntilTheDeviceGot(level, slider.page());
        assertThat(slider).not().hasClass(Pattern.compile("htmx-request"));
    }

    /** A device reports each level a moment after it got it, when a held arrow has made the next step already. */
    @BrowserTest
    void everyStepOfAHeldArrowOnTheVolumeSliderCounts(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator slider = focusVolumeSliderAt(40, page);

            int before = 40;
            for (int step = 0; step < 20; step++) {
                page.keyboard().down("ArrowRight");
                int sent = Integer.parseInt(slider.inputValue());
                waitUntilTheDeviceGot(sent, page);
                reportVolume(page, before);
                before = sent;
            }
            page.keyboard().up("ArrowRight");

            assertThat(slider).hasValue("60");
            reportVolume(page, 60);
            page.clock().runFor(3_000);
            assertThat(slider).hasValue("60");
        }
    }

    /** The page sends one level at a time, and the last one only once the device has answered the first. */
    @BrowserTest
    void theLastStepReachesADeviceThatTakesItsTime(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator slider = focusVolumeSliderAt(40, page);
            List<Route> held = new CopyOnWriteArrayList<>();
            page.route("**/devices/den/volume", route -> {
                if (held.isEmpty()) {
                    held.add(route);
                } else {
                    route.resume();
                }
            });
            for (int step = 0; step < 5; step++) {
                page.keyboard().press("ArrowRight");
            }
            page.waitForCondition(() -> !held.isEmpty());

            reportVolume(page, 41);
            page.clock().runFor(5_000);
            assertThat(slider).hasValue("45");
            held.getFirst().resume();

            waitUntilTheDeviceGot(45, page);
            assertThat(slider).hasValue("45");
        }
    }

    /** The second counts from the answer too: a device that took longer for it may still report the level before. */
    @BrowserTest
    void theVolumeSliderKeepsTheLevelForASecondAfterALateAnswer(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator slider = focusVolumeSliderAt(40, page);
            List<Route> held = new CopyOnWriteArrayList<>();
            page.route("**/devices/den/volume", held::add);
            slider.press("ArrowRight");
            page.waitForCondition(() -> !held.isEmpty());
            page.clock().runFor(5_000);
            held.getFirst().resume();
            assertThat(slider).not().hasClass(Pattern.compile("htmx-request"));

            reportVolume(page, 40);

            page.clock().runFor(900);
            assertThat(slider).hasValue("41");
            page.clock().runFor(100);
            assertThat(slider).hasValue("40");
        }
    }

    /** Two people can change the volume of one device. The slider is only its user's while they move it. */
    @BrowserTest
    void theVolumeSliderFollowsAChangeMadeElsewhereOnceNobodyMovesIt(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator slider = focusVolumeSliderAt(40, page);
            stepUpTo(41, slider);

            // The device says nothing more after this one, so the slider has to keep it for later.
            reportVolume(page, 20);
            assertThat(slider).hasValue("41");
            page.clock().runFor(1_000);
            assertThat(slider).hasValue("20");

            reportVolume(page, 35);
            assertThat(slider).hasValue("35");
            assertThat(slider).isFocused();
        }
    }

    /** Not every device says at once that it has done so, and until then the slider shows what was asked for. */
    @BrowserTest
    void aStepOnTheVolumeSliderReplacesWhatTheDeviceSaidBefore(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator slider = focusVolumeSliderAt(40, page);
            stepUpTo(41, slider);
            reportVolume(page, 20);

            stepUpTo(42, slider);
            page.clock().runFor(3_000);

            assertThat(slider).hasValue("42");
        }
    }

    /** A thumb that is let go where it was sends nothing, so nothing follows that would put it right. */
    @BrowserTest
    void theVolumeSliderShowsAChangeMadeElsewhereWhileItWasHeldOnceItIsLetGo(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator slider = focusVolumeSliderAt(50, page);
            slider.scrollIntoViewIfNeeded();
            BoundingBox box = slider.boundingBox();
            page.mouse().move(box.x + box.width / 2, box.y + box.height / 2);
            page.mouse().down();

            reportVolume(page, 20);
            page.clock().runFor(3_000);
            assertThat(slider).hasValue("50");
            page.mouse().up();
            page.clock().runFor(1_000);

            assertThat(slider).hasValue("20");
            org.assertj.core.api.Assertions.assertThat(fakeDevices.recorded("den")).isEmpty();
        }
    }

    @BrowserTest
    void anInputButtonSwitchesTheSource(String browser) {
        adoptDen("REMOTE_KEYS,INPUTS", "", Map.of());
        try (BrowserSession session = open(browser)) {
            Locator inputs = openRemote(session.page()).getByRole(AriaRole.REGION,
                    new Locator.GetByRoleOptions().setName("Inputs"));
            assertThat(inputs.getByRole(AriaRole.BUTTON)).hasText(new String[] {"HDMI 1", "Game console"});

            button(inputs, "Game console").click();

            await().until(() -> fakeDevices.recorded("den").contains(new Action.SelectInput("HDMI_2")));
        }
    }

    @BrowserTest
    void aSpeakerOnItsOwnJoinsAnotherGroup(String browser) {
        adoptDen("GROUPING,MEDIA_RENDERER", "", Map.of());
        try (BrowserSession session = open(browser)) {
            Locator group = openRemote(session.page()).getByRole(AriaRole.REGION,
                    new Locator.GetByRoleOptions().setName("Speaker group"));
            assertThat(group).containsText("Playing on its own.");
            assertThat(button(group, "Leave group")).hasCount(0);

            button(group, "Join Kitchen").click();

            await().until(() -> fakeDevices.recorded("den").contains(new Action.JoinGroup("kitchen-speaker")));
        }
    }

    @BrowserTest
    void aGroupedSpeakerNamesItsGroupAndLeavesIt(String browser) {
        adoptDen("GROUPING,MEDIA_RENDERER", "", Map.of("group", "joined"));
        try (BrowserSession session = open(browser)) {
            Locator group = openRemote(session.page()).getByRole(AriaRole.REGION,
                    new Locator.GetByRoleOptions().setName("Speaker group"));
            assertThat(group).containsText("Playing together: Kitchen + Den Speaker");

            button(group, "Leave group").click();

            await().until(() -> fakeDevices.recorded("den").contains(new Action.LeaveGroup()));
        }
    }

    @BrowserTest
    void aCommandTheDeviceRefusesShowsItsReason(String browser) {
        adoptDen("MEDIA_RENDERER,VOLUME", "Pause", Map.of());
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator playback = openRemote(page).locator("section.renderer");

            button(playback, "Pause").click();

            assertThat(page.locator("#toast .toast-text")).hasText("Den Speaker refused to Pause");
        }
    }

    @BrowserTest
    void quickPressesOfARemoteButtonAllReachTheDevice(String browser) {
        adoptDen("REMOTE_KEYS", "", Map.of());
        // The first press takes a while to reach the device; the next ones come before it has.
        fakeDevices.delayNextPress(KeyPress.SHORT, Duration.ofMillis(500));
        try (BrowserSession session = open(browser)) {
            Locator down = button(openRemote(session.page()), "Down");

            for (int press = 0; press < 5; press++) {
                down.click();
            }

            Action pressDown = new Action.PressKey(RemoteKey.DPAD_DOWN, KeyPress.SHORT);
            await().until(() -> fakeDevices.recorded("den").stream().filter(pressDown::equals).count() == 5);
        }
    }

    @BrowserTest
    void aRemoteButtonTheDeviceRefusesShowsItsReason(String browser) {
        adoptDen("REMOTE_KEYS", "PressKey", Map.of());
        try (BrowserSession session = open(browser)) {
            Page page = session.page();

            button(openRemote(page), "Home").click();

            assertThat(page.locator("#toast .toast-text")).hasText("Den Speaker refused to PressKey");
        }
    }

    @BrowserTest
    void aKeyboardShortcutTheDeviceRefusesShowsItsReason(String browser) {
        adoptDen("REMOTE_KEYS", "PressKey", Map.of());
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=den");
            page.locator("main h1").click();

            page.keyboard().press("h");

            assertThat(page.locator("#toast .toast-text")).hasText("Den Speaker refused to PressKey");
            org.assertj.core.api.Assertions.assertThat(fakeDevices.recorded("den")).hasSize(1);
        }
    }

    /** A crash is answered in JSON, which nobody at home can read: once to a key's own request, once to htmx's. */
    @BrowserTest
    void anAnswerThatIsNoReasonBecomesASentence(String browser) {
        adoptDen("REMOTE_KEYS,MEDIA_RENDERER", "", Map.of());
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator remote = openRemote(page);
            for (String path : new String[] {"**/devices/den/key/HOME", "**/devices/den/pause"}) {
                page.route(path, route -> route.fulfill(new Route.FulfillOptions().setStatus(500)
                        .setContentType("application/json")
                        .setBody("{\"status\":500,\"error\":\"Internal Server Error\"}")));
            }
            Locator message = page.locator("#toast .toast-text");

            button(remote, "Home").click();
            assertThat(message).hasText("Home Control could not do that. Try again in a moment.");
            button(page.locator("#toast"), "Close this message").click();

            button(remote, "Pause").click();
            assertThat(message).isVisible();
            assertThat(message).hasText("Home Control could not do that. Try again in a moment.");
        }
    }

    @BrowserTest
    void aKeyThatDoesNotReachTheServerSaysSo(String browser) {
        adoptDen("REMOTE_KEYS", "", Map.of());
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator remote = openRemote(page);
            page.route("**/devices/den/key/HOME", Route::abort);

            button(remote, "Home").click();

            assertThat(page.locator("#toast .toast-text")).hasText("Cannot reach the server");
        }
    }

    @BrowserTest
    void aLinkOpenedFromTheRemoteShowsTheDevicesAnswer(String browser) {
        adoptDen("APP_LINK,REMOTE_KEYS", "", Map.of());
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator remote = openRemote(page);

            remote.getByLabel("Link to play on this device").fill("https://www.youtube.com/watch?v=aqz-KE-bpKQ");
            button(remote.locator("section.open-link"), "Play").click();

            assertThat(remote.locator("#open-result")).hasText("Open in the YouTube app");
            await().until(() -> fakeDevices.recorded("den").stream().anyMatch(Action.OpenAppLink.class::isInstance));
        }
    }
}
