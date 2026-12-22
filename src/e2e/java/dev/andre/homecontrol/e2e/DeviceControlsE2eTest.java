package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.options.AriaRole;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.KeyPress;
import dev.andre.homecontrol.core.RemoteKey;
import org.junit.jupiter.api.AfterEach;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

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
