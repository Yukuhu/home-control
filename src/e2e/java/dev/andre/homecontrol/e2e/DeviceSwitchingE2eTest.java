package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.KeyPress;
import dev.andre.homecontrol.core.NowPlaying;
import dev.andre.homecontrol.core.PlaybackState;
import dev.andre.homecontrol.core.RemoteKey;

import java.time.Instant;
import java.util.regex.Pattern;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.awaitility.Awaitility.await;

class DeviceSwitchingE2eTest extends E2eApplicationTest {

    @BrowserTest
    void tappingAChipTargetsThatDeviceForKeys(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");

            page.locator("a.chip[data-device='bedroom']").click();
            assertThat(page).hasURL(Pattern.compile(".*device=bedroom.*"));

            page.locator(".drawer-toggle").click();
            page.locator("#remote-drawer").getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Home")).click();

            await().until(() -> fakeDevices.recorded("bedroom").contains(new Action.PressKey(RemoteKey.HOME, KeyPress.SHORT)));
            org.assertj.core.api.Assertions.assertThat(fakeDevices.recorded("living"))
                    .noneMatch(Action.PressKey.class::isInstance);
        }
    }

    @BrowserTest
    void theDashboardOpensOnTheDeviceLastChosenInThisBrowser(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator selected = page.locator("a.chip.selected");
            page.navigate("/");
            assertThat(selected).hasAttribute("data-device", "speaker"); // the default: nobody has chosen yet

            page.locator("a.chip[data-device='bedroom']").click();
            assertThat(page).hasURL(Pattern.compile(".*device=bedroom.*"));
            page.navigate("/");
            assertThat(selected).hasAttribute("data-device", "bedroom");

            page.navigate("/remote/living");
            assertThat(page.locator("#remote-drawer")).isVisible();
            page.navigate("/");
            assertThat(selected).hasAttribute("data-device", "living");

            enrollment.forget("living");
            page.navigate("/");
            assertThat(selected).hasAttribute("data-device", "speaker");
        }
    }

    @BrowserTest
    void switchingTheDeviceKeepsAnOpenRemoteOpenAndAClosedOneClosed(String browser) {
        try (BrowserSession session = Browsers.openDesktop(browser, baseUrl(), traceName)) {
            Page page = session.page();
            page.setViewportSize(1440, 900);
            page.navigate("/?device=living");
            Locator remote = page.locator("#remote-drawer");
            page.locator(".drawer-toggle").click();
            assertThat(remote).isVisible();

            page.locator("a.chip[data-device='bedroom']").click();
            assertThat(page).hasURL(Pattern.compile(".*device=bedroom.*"));
            assertThat(remote).isVisible();
            assertThat(remote.getByRole(AriaRole.HEADING, new Locator.GetByRoleOptions().setLevel(2)).first())
                    .hasText("Bedroom");

            remote.locator(".drawer-close").click();
            assertThat(remote).isHidden();
            page.locator("a.chip[data-device='living']").click();
            assertThat(page).hasURL(Pattern.compile(".*/\\?device=living$"));
            assertThat(page.locator("a.chip.selected")).hasAttribute("data-device", "living");
            assertThat(remote).isHidden();
        }
    }

    /** The remote opens with the page here, and leaves the focus alone: its close button would keep the keys. */
    @BrowserTest
    void theKeyboardDrivesTheNextDeviceAsSoonAsItsPageOpensWithTheRemote(String browser) {
        try (BrowserSession session = Browsers.openDesktop(browser, baseUrl(), traceName)) {
            Page page = session.page();
            page.setViewportSize(1440, 900);
            page.navigate("/?device=living");
            page.locator(".drawer-toggle").click();
            page.locator("a.chip[data-device='bedroom']").click();
            assertThat(page).hasURL(Pattern.compile(".*device=bedroom.*"));
            assertThat(page.locator("#connection-status")).hasText("Live updates");
            Locator remote = page.locator("#remote-drawer");
            assertThat(remote).isVisible();

            page.keyboard().press("ArrowDown");
            page.keyboard().press("Enter");

            await().until(() -> fakeDevices.recorded("bedroom").size() == 2);
            org.assertj.core.api.Assertions.assertThat(fakeDevices.recorded("bedroom")).containsExactlyInAnyOrder(
                    new Action.PressKey(RemoteKey.DPAD_DOWN, KeyPress.SHORT),
                    new Action.PressKey(RemoteKey.DPAD_CENTER, KeyPress.SHORT));
            page.keyboard().press("Escape");
            assertThat(remote).isHidden();
        }
    }

    @BrowserTest
    void theSheetSwitcherReplansForTheChosenDevice(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");
            page.locator("button.tile[data-item='clip-1']").click();
            assertThat(page.locator("#sheet-route")).hasText("Play on Living Room · Open in the YouTube app");

            page.getByRole(AriaRole.RADIO, new Page.GetByRoleOptions().setName("Speaker")).check();
            assertThat(page.locator("[data-sheet-device='speaker']")).isChecked();
            assertThat(page.locator("#sheet-route")).containsText("Cannot play on Speaker");
            assertThat(page.locator("#sheet-play")).isDisabled();

            page.getByRole(AriaRole.RADIO, new Page.GetByRoleOptions().setName("Bedroom")).check();
            assertThat(page.locator("[data-sheet-device='bedroom']")).isChecked();
            assertThat(page.locator("#sheet-route")).hasText("Play on Bedroom · Open in the YouTube app");
            assertThat(page.locator("#sheet-play")).isEnabled();

            org.assertj.core.api.Assertions.assertThat(fakeDevices.recorded()).isEmpty();
        }
    }

    @BrowserTest
    void liveStateReachesTheStripAndTheSheet(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");

            fakeDevices.push("living", DeviceState.initial());
            assertThat(page.locator("#status-living")).hasText("Offline");

            page.locator("button.tile[data-item='clip-1']").click();
            assertThat(page.locator("#play-sheet [data-status-for='living']")).hasText("Offline");

            fakeDevices.push("living", new DeviceState(DeviceStatus.CONNECTED, true, "com.example.launcher",
                    0, 0, false, Instant.now()));
            assertThat(page.locator("#status-living")).hasText("Connected");
            assertThat(page.locator("#play-sheet [data-status-for='living']")).hasText("Connected");
        }
    }

    @BrowserTest
    void mediaWithoutAKnownPositionShowsItsLengthOnly(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");

            fakeDevices.push("living", new DeviceState(DeviceStatus.CONNECTED, true, "org.videolan.vlc",
                    0, 0, false, Instant.now(), new NowPlaying("Severance", PlaybackState.PLAYING, null, 3420.0)));
            assertThat(page.locator("#app-living")).hasText("Severance · 57:00");

            fakeDevices.push("living", new DeviceState(DeviceStatus.CONNECTED, true, "org.videolan.vlc",
                    0, 0, false, Instant.now(), new NowPlaying("Live stream", PlaybackState.PLAYING, null, null)));
            assertThat(page.locator("#app-living")).hasText("Live stream");
        }
    }

    @BrowserTest
    void aPausedTitleShowsWhereItStoppedAndAMutedDeviceSaysSo(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living&remote=open");

            fakeDevices.push("living", new DeviceState(DeviceStatus.CONNECTED, true, "org.videolan.vlc",
                    7, 20, true, Instant.now(), new NowPlaying("Severance", PlaybackState.PAUSED, 65.0, 3420.0)));
            assertThat(page.locator("#app-living")).hasText("Severance (paused) · 1:05 / 57:00");
            assertThat(page.locator("#vol-living")).hasText("muted");

            fakeDevices.push("living", new DeviceState(DeviceStatus.CONNECTED, true, "org.videolan.vlc",
                    7, 20, false, Instant.now(), new NowPlaying("Radio", PlaybackState.PLAYING, 30.0, null)));
            assertThat(page.locator("#app-living")).hasText("Radio · 0:30");
            assertThat(page.locator("#vol-living")).hasText("vol 35%");
        }
    }

    @BrowserTest
    void aDeviceThatRefusesItsPairingLinksToWhereItIsPairedAgain(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");
            Locator onTheChip = page.locator(".chip-group > .pair-again[data-pair-again-for='living']");
            assertThat(page.locator("#status-living")).hasText("Connected");
            assertThat(onTheChip).isHidden();

            fakeDevices.push("living", DeviceState.unpaired());
            assertThat(page.locator("#status-living")).hasText("Needs pairing again");
            assertThat(onTheChip).isVisible();
            assertThat(page.locator(".chip-group > .pair-again[data-pair-again-for='bedroom']")).isHidden();

            // Said in the first paint too, and taken back once the device answers.
            page.reload();
            assertThat(page.locator("#status-living")).hasText("Needs pairing again");
            assertThat(onTheChip).isVisible();
            fakeDevices.push("living", DeviceState.initial().withStatus(DeviceStatus.CONNECTING));
            assertThat(page.locator("#status-living")).hasText("Connecting…");
            assertThat(onTheChip).isHidden();

            fakeDevices.push("living", DeviceState.unpaired());
            page.locator(".drawer-toggle").click();
            Locator drawer = page.locator("#remote-drawer");
            assertThat(drawer.locator(".remote-connection")).hasText("Needs pairing again");
            drawer.getByRole(AriaRole.LINK, new Locator.GetByRoleOptions().setName("Pair again: Living Room")).click();

            assertThat(page).hasURL(Pattern.compile(".*/setup#paired-devices$"));
            Locator device = page.locator("#paired-devices li")
                    .filter(new Locator.FilterOptions().setHasText("Needs pairing again"));
            assertThat(device).containsText("Living Room at 127.0.0.1");
            assertThat(device.getByText("Needs pairing again")).isInViewport();
            device.getByRole(AriaRole.LINK, new Locator.GetByRoleOptions().setName("pair it there")).click();
            assertThat(page.getByText("Find a device")).isInViewport();
        }
    }

    /** The link goes once the device needs no pairing, also under the focus. The next key is not for the TV. */
    @BrowserTest
    void aDeviceThatIsPairedAgainTakesTheFocusOverFromItsPairingLink(String browser) {
        fakeDevices.push("bedroom", DeviceState.unpaired());
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            noteSentKeys(page);
            page.navigate("/?device=living");
            assertThat(page.locator("#connection-status")).hasText("Live updates");
            Locator pairAgain = page.locator(".chip-group > .pair-again[data-pair-again-for='bedroom']");
            pairAgain.focus();

            fakeDevices.push("bedroom", DeviceState.initial().withStatus(DeviceStatus.CONNECTING));

            assertThat(pairAgain).isHidden();
            assertThat(page.locator("a.chip[data-device='bedroom']")).isFocused();
            page.keyboard().press("ArrowDown");
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
        }
    }

    @BrowserTest
    void theRemotesStatusTakesTheFocusOverFromThePairingLink(String browser) {
        fakeDevices.push("living", DeviceState.unpaired());
        try (BrowserSession session = Browsers.open(browser, baseUrl(), traceName, true)) {
            Page page = session.page();
            noteSentKeys(page);
            page.navigate("/?device=living&remote=open");
            assertThat(page.locator("#connection-status")).hasText("Live updates");
            Locator remote = page.locator("#remote-drawer");
            remote.locator(".pair-again").focus();

            fakeDevices.push("living", DeviceState.initial().withStatus(DeviceStatus.CONNECTING));

            assertThat(remote.locator(".pair-again")).isHidden();
            assertThat(remote.locator(".remote-connection")).hasText("Connecting…");
            assertThat(remote.locator(".remote-connection")).isFocused();
            pressTvKeys(page);
            org.assertj.core.api.Assertions.assertThat(sentKeys(page)).isEmpty();
            page.keyboard().press("Tab");
            assertThat(page.locator("#mode-buttons")).isFocused();
        }
    }

    @BrowserTest
    void theAppInFrontIsNamedNotItsPackage(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=living");

            fakeDevices.push("living", inFront("org.jellyfin.androidtv"));
            assertThat(page.locator("#app-living")).hasText("Jellyfin");
            fakeDevices.push("living", inFront("com.example.unheard.of"));
            assertThat(page.locator("#app-living")).hasText("com.example.unheard.of");
            fakeDevices.push("living", inFront(null));
            assertThat(page.locator("#app-living")).hasText("Nothing playing");
        }
    }

    private static DeviceState inFront(String app) {
        return new DeviceState(DeviceStatus.CONNECTED, true, app, 0, 0, false, Instant.now());
    }

    @BrowserTest
    void theVolumeShowsADevicesOwnScaleAsAPercentage(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            page.navigate("/?device=bedroom&remote=open");
            Locator slider = page.locator("#volume-bedroom");

            fakeDevices.push("bedroom", new DeviceState(DeviceStatus.CONNECTED, true, "com.example.launcher",
                    10, 20, false, Instant.now()));
            assertThat(slider).hasValue("50");
            assertThat(page.locator("#vol-bedroom")).hasText("vol 50%");

            fakeDevices.push("bedroom", new DeviceState(DeviceStatus.CONNECTED, true, "com.example.launcher",
                    10, 0, false, Instant.now()));
            assertThat(slider).hasValue("0");
            assertThat(page.locator("#vol-bedroom")).isEmpty();
        }
    }
}
