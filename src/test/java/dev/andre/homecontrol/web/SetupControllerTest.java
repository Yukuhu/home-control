package dev.andre.homecontrol.web;

import ch.qos.logback.classic.Level;
import dev.andre.homecontrol.adapters.androidtv.AndroidTvSettings;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.CodePairingOutcome;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceNotFoundException;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DiscoveredDevice;
import dev.andre.homecontrol.storage.StorageException;
import dev.andre.homecontrol.testsupport.LoggedLines;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SetupControllerTest extends WebSliceTest {

    private static final String DEVICES = "/setup#devices";
    private static final String PAIRED_DEVICES = "/setup#paired-devices";

    @Autowired
    MockMvc mockMvc;

    private static Device deviceNamed(String name, String... adapters) {
        Map<String, Map<String, String>> settings = new LinkedHashMap<>();
        for (String adapter : adapters) {
            settings.put(adapter, Map.of());
        }
        return new Device("some-id", name, DeviceKind.CAST, "10.0.0.9", settings, Instant.EPOCH);
    }

    @BeforeEach
    void noDevicesUnlessATestSaysOtherwise() {
        given(devices.devices()).willReturn(List.of());
        given(enrollment.pairable()).willReturn(List.of());
        given(enrollment.addable()).willReturn(List.of());
    }

    @Test
    void showsAnActionableStorageErrorBeforePairing() throws Exception {
        willThrow(new StorageException(
                "Data directory is not writable: /data; check that /data is bind-mounted and writable",
                new AccessDeniedException("/data")))
                .given(pairing).begin("192.168.1.50", null, null);

        try (LoggedLines lines = new LoggedLines(SetupController.class)) {
            mockMvc.perform(post("/setup/pair").param("host", "192.168.1.50"))
                    .andExpect(redirectedUrl(DEVICES))
                    .andExpect(flash().attribute("devicesError",
                            "Data directory is not writable: /data; check that /data is bind-mounted and writable"));

            assertThat(lines.at(Level.WARN)).containsExactly("Could not begin Android TV pairing with 192.168.1.50");
        }
    }

    @Test
    void theHintForAMissingDeviceLinksTheTroubleshootingGuide() throws Exception {
        String page = mockMvc.perform(get("/setup")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String hint = page.substring(page.indexOf("<summary>Having trouble finding a device?</summary>"));

        assertThat(hint.substring(0, hint.indexOf("</details>"))).contains("network_mode: host",
                "href=\"https://github.com/Yukuhu/home-control/blob/main/docs/user/troubleshooting.md"
                        + "#my-device-does-not-show-up\"");
    }

    @Test
    void beginningAndroidTvPairingAsksForTheCodeShownOnTheTv() throws Exception {
        mockMvc.perform(post("/setup/pair").param("host", "192.168.1.50").param("name", "Living Room Shield"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl(DEVICES))
                .andExpect(flash().attributeCount(0));
        verify(pairing).begin("192.168.1.50", "Living Room Shield", null);

        // The page asks for the code because the pairing is in progress, so also after a reload.
        given(pairing.inProgress()).willReturn(true);
        mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("action=\"/setup/code\"")));
    }

    /** The TV's own name must not pass for one somebody typed: a registered TV paired again would be renamed. */
    @Test
    void pairingADiscoveredAndroidTvSendsItsNameAsTheOneItAnnounces() throws Exception {
        given(enrollment.pairable()).willReturn(List.of(new DiscoveredDevice("androidtv", "SHIELD", "192.168.1.50", 6466)));
        String page = mockMvc.perform(get("/setup")).andReturn().getResponse().getContentAsString();
        assertThat(page.replaceAll("\\s++", " "))
                .contains("<input type=\"hidden\" name=\"announcedName\" value=\"SHIELD\">");

        mockMvc.perform(post("/setup/pair").param("host", "192.168.1.50").param("announcedName", "SHIELD"))
                .andExpect(redirectedUrl(DEVICES));

        verify(pairing).begin("192.168.1.50", null, "SHIELD");
    }

    @Test
    void anUnreachableAndroidTvIsReportedInsteadOfAskingForACode() throws Exception {
        willThrow(new IOException("Connection refused")).given(pairing).begin("192.168.1.50", null, null);

        mockMvc.perform(post("/setup/pair").param("host", "192.168.1.50"))
                .andExpect(redirectedUrl(DEVICES))
                .andExpect(flash().attribute("devicesError", "Could not connect to 192.168.1.50: Connection refused"));

        mockMvc.perform(get("/setup"))
                .andExpect(content().string(not(containsString("action=\"/setup/code\""))));
    }

    @Test
    void anAddressThatIsNotAHostIsRefusedBeforeAnythingConnects() throws Exception {
        for (String path : List.of("/setup/pair", "/setup/prompt-pair")) {
            mockMvc.perform(post(path).param("adapter", "tizen").param("host", "127.0.0.1/admin?a="))
                    .andExpect(redirectedUrl(DEVICES))
                    .andExpect(flash().attribute("devicesError",
                            "Enter the device's address as a host name or an IP address, such as 192.168.1.50"));
        }

        org.mockito.Mockito.verifyNoInteractions(pairing);
    }

    @Test
    void spacesAroundAnAddressAreIgnored() throws Exception {
        mockMvc.perform(post("/setup/pair").param("host", " 192.168.1.50 "))
                .andExpect(flash().attributeCount(0));

        verify(pairing).begin("192.168.1.50", null, null);
    }

    @Test
    void theRightPairingCodeFinishesOnTheDashboardOfThatDevice() throws Exception {
        Device shield = new Device("shield & co", "Shield", DeviceKind.ANDROID_TV, "192.168.1.50",
                Map.of("androidtv", Map.of()), Instant.EPOCH);
        given(pairing.submit("A1B2C3")).willReturn(new CodePairingOutcome.Paired(shield, true),
                new CodePairingOutcome.Paired(shield, false));

        try (LoggedLines lines = LoggedLines.ofTheSecurityLog()) {
            for (int click = 0; click < 2; click++) {
                mockMvc.perform(post("/setup/code").param("code", "A1B2C3"))
                        .andExpect(status().is3xxRedirection())
                        .andExpect(redirectedUrl("/?device=shield%20%26%20co"));
            }

            assertThat(lines.all()).as("a double click pairs once").containsExactly(
                    "Device paired: \"Shield\" (shield & co), from 127.0.0.1");
        }
    }

    @Test
    void aWrongPairingCodeAsksToStartAgain() throws Exception {
        given(pairing.submit("ZZZZZZ")).willReturn(new CodePairingOutcome.WrongCode());

        mockMvc.perform(post("/setup/code").param("code", "ZZZZZZ"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl(DEVICES))
                .andExpect(flash().attribute("devicesError",
                        "That code was not accepted. The device will show a new one — start again."));
    }

    @Test
    void aFailedPairingShowsItsReason() throws Exception {
        given(pairing.submit("A1B2C3")).willReturn(new CodePairingOutcome.Failed("The TV closed the connection"));

        mockMvc.perform(post("/setup/code").param("code", "A1B2C3"))
                .andExpect(redirectedUrl(DEVICES))
                .andExpect(flash().attribute("devicesError", "The TV closed the connection"));
    }

    @Test
    void aPairingThatCannotBeSavedShowsTheStorageError() throws Exception {
        given(pairing.submit("A1B2C3")).willThrow(new StorageException(
                "Could not write /data/devices.json; check that /data is bind-mounted and writable",
                new AccessDeniedException("/data/devices.json")));

        try (LoggedLines lines = new LoggedLines(SetupController.class)) {
            mockMvc.perform(post("/setup/code").param("code", "A1B2C3"))
                    .andExpect(redirectedUrl(DEVICES))
                    .andExpect(flash().attribute("devicesError",
                            "Could not write /data/devices.json; check that /data is bind-mounted and writable"));

            assertThat(lines.at(Level.WARN)).containsExactly("Could not save the Android TV pairing");
        }
    }

    @Test
    void rendersTheSetupPageWithEveryPairedDeviceDiscoveredDevicesAndManualEntry() throws Exception {
        given(enrollment.pairable()).willReturn(List.of(
                new DiscoveredDevice("androidtv", "Living Room Shield", "192.168.1.50", 6466)));
        given(devices.devices()).willReturn(List.of(
                AndroidTvSettings.device("bedroom", "Bedroom Shield", "192.168.1.51", 6466, null, Instant.now()),
                AndroidTvSettings.device("living-room", "Kitchen TV", "192.168.1.52", 6466, null, Instant.now())));
        given(pairing.inProgress()).willReturn(false);

        String html = mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Living Room Shield")))
                .andExpect(content().string(containsString("Bedroom Shield")))
                .andExpect(content().string(containsString("Kitchen TV")))
                .andExpect(content().string(containsString("removes the stored pairing credential")))
                .andExpect(content().string(containsString("pair again")))
                .andExpect(content().string(containsString("While Android TV is switched off")))
                .andExpect(content().string(containsString("name=\"host\"")))
                .andExpect(content().string(containsString("data-confirm=\"Forget Kitchen TV? ")))
                .andReturn().getResponse().getContentAsString();

        Matcher forgetIds = Pattern.compile("name=\"id\"").matcher(html);
        assertThat(forgetIds.results().count()).isEqualTo(2);
    }

    @Test
    void offersDiscoveredCastReceiversWithAnAddButton() throws Exception {
        given(enrollment.addable()).willReturn(List.of(
                new DiscoveredDevice("cast", "Kitchen speaker", "10.0.0.9", 8009, Map.of())));

        mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Kitchen speaker")))
                .andExpect(content().string(containsString("action=\"/setup/add\"")))
                .andExpect(content().string(containsString("value=\"8009\"")));
    }

    @Test
    void offersTheDeepLinkTestOnlyForDevicesThatOpenAppLinks() throws Exception {
        given(devices.devices()).willReturn(List.of(
                new Device("lg", "LG TV", DeviceKind.WEBOS, "10.0.0.60", Map.of("webos", Map.of()), Instant.now()),
                new Device("speaker", "Speaker", DeviceKind.CAST, "10.0.0.9", Map.of("cast", Map.of()), Instant.now())));
        given(devices.capabilities("lg")).willReturn(EnumSet.of(Capability.APP_LINK));
        given(devices.capabilities("speaker")).willReturn(EnumSet.of(Capability.VOLUME));

        mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/setup/devices/lg/deep-link-test")))
                .andExpect(content().string(containsString("hx-target=\"next .deep-link-output\"")))
                .andExpect(content().string(containsString("htmx.min.js")))
                .andExpect(content().string(containsString("<div class=\"deep-link-output\"")))
                .andExpect(content().string(containsString("class=\"deep-link-test\"")))
                .andExpect(content().string(containsString("/js/setup.js")))
                .andExpect(content().string(containsString("Takes up to 10 seconds")))
                .andExpect(content().string(not(containsString("/setup/devices/speaker/deep-link-test"))));
    }

    @Test
    void addsADiscoveredReceiverAndStaysWithTheDevicesLeftToAdd() throws Exception {
        given(enrollment.addDiscovered("cast", "10.0.0.9", 8009)).willReturn(deviceNamed("Kitchen speaker", "cast"));

        mockMvc.perform(post("/setup/add").param("adapter", "cast").param("host", "10.0.0.9").param("port", "8009"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl(DEVICES))
                .andExpect(flash().attribute("devicesMessage", "Added Kitchen speaker"));
    }

    @Test
    void aReceiverThatBelongsToAPairedTvIsReportedAsPartOfIt() throws Exception {
        given(enrollment.addDiscovered("cast", "10.0.0.5", 8009))
                .willReturn(deviceNamed("Living Room TV", "androidtv", "cast"));

        mockMvc.perform(post("/setup/add").param("adapter", "cast").param("host", "10.0.0.5").param("port", "8009"))
                .andExpect(flash().attribute("devicesMessage", "Added to Living Room TV"));
    }

    @Test
    void aReceiverThatCannotBeAddedSaysWhy() throws Exception {
        given(enrollment.addDiscovered("cast", "10.0.0.9", 8009))
                .willThrow(new IllegalArgumentException("Kitchen speaker is already added"));

        mockMvc.perform(post("/setup/add").param("adapter", "cast").param("host", "10.0.0.9").param("port", "8009"))
                .andExpect(redirectedUrl(DEVICES))
                .andExpect(flash().attribute("devicesError", "Kitchen speaker is already added"));
    }

    @Test
    void mergesAndSplitsDevices() throws Exception {
        given(enrollment.merge("10-0-0-5", "cast-10-0-0-5")).willReturn(deviceNamed("Living Room TV", "androidtv", "cast"));
        given(enrollment.split("10-0-0-5", "cast")).willReturn(deviceNamed("Living Room TV (Google Cast)", "cast"));

        mockMvc.perform(post("/setup/merge").param("target", "10-0-0-5").param("source", "cast-10-0-0-5"))
                .andExpect(redirectedUrl(PAIRED_DEVICES))
                .andExpect(flash().attribute("pairedDevicesMessage", "Merged into Living Room TV"));
        mockMvc.perform(post("/setup/split").param("id", "10-0-0-5").param("adapter", "cast"))
                .andExpect(redirectedUrl(PAIRED_DEVICES))
                .andExpect(flash().attribute("pairedDevicesMessage",
                        "Living Room TV (Google Cast) is now a device of its own"));
    }

    @Test
    void aConnectionThatCanBeSplitOffIsNamedNotItsAdapterId() throws Exception {
        given(devices.devices()).willReturn(List.of(deviceNamed("Living Room TV", "androidtv", "cast", "upnp")));

        String page = section(mockMvc.perform(get("/setup")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "paired-devices");

        assertThat(page).contains("Split Google Cast into its own device", "Split DLNA/UPnP into its own device",
                "name=\"adapter\" value=\"cast\"").doesNotContain("Split Android TV");
    }

    /**
     * Where the dashboard's link leads. Forgetting the device would lose its name and what was merged into it, but
     * pairing whatever has its old address by now would put another TV in its place.
     */
    @Test
    void anAndroidTvThatNeedsPairingAgainIsPairedAtItsAddressOnlyWhileItIsStillThere() throws Exception {
        Device kitchen = deviceNamed("Kitchen", "cast");
        String page = pairedDevices(needingPairing(DeviceKind.ANDROID_TV, "androidtv", "10.0.0.5"), kitchen);

        assertThat(page).containsOnlyOnce("Needs pairing again");
        assertThat(page.indexOf("Needs pairing again")).isLessThan(page.indexOf("Kitchen at"));
        assertThat(wordsOf(page)).contains("Needs pairing again. If it is still at 10.0.0.5, pair it there"
                + " without forgetting it first, and it stays the same device here."
                + " If its address has changed, switch it on: Home Control finds it again by itself,"
                + " or you pair it at its new address. If it was reset as well, forget it here first.");
        assertThat(page).contains("<a href=\"#devices\">pair it there</a>").doesNotContain("href=\"#bluetooth\"");
    }

    /** Home Control does not follow these to a new address, and pairing one there makes a device of its own. */
    @ParameterizedTest
    @CsvSource({"WEBOS, webos", "TIZEN, tizen", "MAC, mac"})
    void aDevicePairedByAPromptIsForgottenOnlyWhenItsAddressChanged(DeviceKind kind, String adapterId)
            throws Exception {
        String page = pairedDevices(needingPairing(kind, adapterId, "10.0.0.5"));

        assertThat(wordsOf(page)).contains("Needs pairing again. If it is still at 10.0.0.5, pair it there"
                + " without forgetting it first, and it stays the same device here."
                + " If its address has changed, forget it here and pair it at its new address.");
        assertThat(page).contains("<a href=\"#devices\">pair it there</a>").doesNotContain("href=\"#bluetooth\"");
    }

    /** Pairing it here as well would put the same question on the TV a second time. */
    @Test
    void aTvThatAsksOnItsOwnScreenIsNotToBePairedHere() throws Exception {
        String page = pairedDevices(DeviceState.unpaired("accept the request on the TV's screen"),
                needingPairing(DeviceKind.WEBOS, "webos", "10.0.0.5"));

        assertThat(wordsOf(page)).contains("Needs pairing again: accept the request on the TV&#39;s screen. ")
                .doesNotContain("pair it", "If its address has changed");
        assertThat(page).doesNotContain("href=\"#devices\"");
    }

    @Test
    void aBluetoothSpeakerThatNeedsPairingAgainIsPairedFromItsOwnSection() throws Exception {
        String page = pairedDevices(needingPairing(DeviceKind.BLUETOOTH, "bluetooth", "AA:BB:CC:DD:EE:FF"));

        assertThat(wordsOf(page)).contains(
                "Needs pairing again. Forget it here, then pair it under Bluetooth speakers.");
        assertThat(page).contains("href=\"#bluetooth\"").doesNotContain("href=\"#devices\"");
    }

    private static Device needingPairing(DeviceKind kind, String adapterId, String host) {
        return new Device("refusing", "Living Room", kind, host, Map.of(adapterId, Map.of()), Instant.EPOCH);
    }

    /** The page's list of devices, where {@code refusing} no longer accepts its pairing. */
    private String pairedDevices(Device refusing, Device... others) throws Exception {
        return pairedDevices(DeviceState.unpaired(), refusing, others);
    }

    private String pairedDevices(DeviceState refused, Device refusing, Device... others) throws Exception {
        given(devices.devices()).willReturn(Stream.concat(Stream.of(refusing), Stream.of(others)).toList());
        given(devices.states()).willReturn(Map.of(refusing.id(), refused));
        return section(mockMvc.perform(get("/setup")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "paired-devices");
    }

    /** What the markup says, without its tags and line breaks. */
    private static String wordsOf(String html) {
        return html.replaceAll("<[^>]*+>", "").replaceAll("\\s++", " ");
    }

    @Test
    void anUnknownDeviceInAMergeOrSplitIsNotFound() throws Exception {
        given(enrollment.merge("ghost", "b")).willThrow(new DeviceNotFoundException("No device with id ghost"));
        given(enrollment.split("ghost", "cast")).willThrow(new DeviceNotFoundException("No device with id ghost"));

        mockMvc.perform(post("/setup/merge").param("target", "ghost").param("source", "b"))
                .andExpect(status().isNotFound())
                .andExpect(content().string("No device with id ghost"));
        mockMvc.perform(post("/setup/split").param("id", "ghost").param("adapter", "cast"))
                .andExpect(status().isNotFound())
                .andExpect(content().string("No device with id ghost"));
    }

    @Test
    void forgettingADeviceNamesItAboveTheDevicesThatAreLeft() throws Exception {
        given(devices.device("kitchen")).willReturn(Optional.of(deviceNamed("Kitchen", "cast")));
        given(devices.devices()).willReturn(List.of(deviceNamed("Living Room TV", "androidtv")));

        try (LoggedLines lines = LoggedLines.ofTheSecurityLog()) {
            mockMvc.perform(post("/setup/forget").param("id", "kitchen"))
                    .andExpect(status().isFound())
                    .andExpect(redirectedUrl(PAIRED_DEVICES))
                    .andExpect(flash().attribute("pairedDevicesMessage", "Forgot Kitchen"));

            assertThat(lines.all()).singleElement().asString()
                    .startsWith("Device forgotten: \"Kitchen\" (").endsWith("), from 127.0.0.1");
        }

        verify(enrollment).forget("kitchen");
    }

    /** Without a device the page has no list of them, so neither the anchor nor a message there would be seen. */
    @Test
    void forgettingTheLastDeviceGoesBackToTheStartOfTheDevices() throws Exception {
        given(devices.device("kitchen")).willReturn(Optional.of(deviceNamed("Kitchen", "cast")));

        mockMvc.perform(post("/setup/forget").param("id", "kitchen"))
                .andExpect(redirectedUrl(DEVICES))
                .andExpect(flash().attribute("devicesMessage", "Forgot Kitchen"));
    }

    @Test
    void forgettingADeviceThatIsAlreadyGoneSaysSo() throws Exception {
        try (LoggedLines lines = LoggedLines.ofTheSecurityLog()) {
            mockMvc.perform(post("/setup/forget").param("id", "ghost"))
                    .andExpect(redirectedUrl(DEVICES))
                    .andExpect(flash().attribute("devicesMessage", "That device was already forgotten"));

            assertThat(lines.all()).isEmpty();
        }

        verify(enrollment).forget("ghost");
    }

    @Test
    void showsWhyAMergeWasRefused() throws Exception {
        given(enrollment.merge("a", "b")).willThrow(new IllegalArgumentException("Merge the other way round: nope"));

        mockMvc.perform(post("/setup/merge").param("target", "a").param("source", "b"))
                .andExpect(redirectedUrl(PAIRED_DEVICES))
                .andExpect(flash().attribute("pairedDevicesError", "Merge the other way round: nope"));
    }

    @Test
    void anOutcomeShowsInTheSectionThePageReturnsTo() throws Exception {
        given(devices.devices()).willReturn(List.of(deviceNamed("Kitchen", "cast")));

        String page = mockMvc.perform(get("/setup")
                        .flashAttr("devicesError", "The TV declined").flashAttr("devicesMessage", "Added Kitchen")
                        .flashAttr("pairedDevicesError", "Nothing to split")
                        .flashAttr("pairedDevicesMessage", "Forgot Bedroom"))
                .andReturn().getResponse().getContentAsString();

        assertThat(page.substring(page.indexOf("id=\"devices\""), page.indexOf("<h2>Find a device</h2>")))
                .contains("<p class=\"error\" role=\"alert\">The TV declined</p>", "<p class=\"hint\">Added Kitchen</p>")
                .doesNotContain("Nothing to split", "Forgot Bedroom");
        assertThat(section(page, "paired-devices"))
                .contains("<p class=\"error\" role=\"alert\">Nothing to split</p>", "<p class=\"hint\">Forgot Bedroom</p>")
                .doesNotContain("The TV declined", "Added Kitchen");
    }

    @Test
    void offersSplitOnlyForDevicesWithSeveralConnectionsAndMergeOnlyWithTwoDevices() throws Exception {
        Map<String, Map<String, String>> adapters = new LinkedHashMap<>();
        adapters.put("androidtv", Map.of());
        adapters.put("cast", Map.of());
        Device shield = new Device("10-0-0-5", "Living Room TV", DeviceKind.ANDROID_TV, "10.0.0.5",
                adapters, Instant.EPOCH);
        Device kitchen = new Device("cast-10-0-0-9", "Kitchen", DeviceKind.CAST, "10.0.0.9",
                Map.of("cast", Map.of()), Instant.EPOCH);
        given(devices.devices()).willReturn(List.of(kitchen, shield));

        mockMvc.perform(get("/setup"))
                .andExpect(content().string(containsString("action=\"/setup/split\"")))
                .andExpect(content().string(containsString("name=\"adapter\" value=\"cast\"")))
                .andExpect(content().string(not(containsString("name=\"adapter\" value=\"androidtv\""))))
                .andExpect(content().string(containsString("action=\"/setup/merge\"")));
    }

    /** With the first device already in both, Merge asked for a device to be merged into itself. */
    @Test
    void bothMergeSelectsStartEmptyAndAskForADevice() throws Exception {
        given(devices.devices()).willReturn(List.of(
                new Device("cast-10-0-0-9", "Kitchen", DeviceKind.CAST, "10.0.0.9", Map.of("cast", Map.of()), Instant.EPOCH),
                new Device("cast-10-0-0-8", "Office", DeviceKind.CAST, "10.0.0.8", Map.of("cast", Map.of()), Instant.EPOCH)));

        String page = mockMvc.perform(get("/setup")).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();

        String merge = page.substring(page.indexOf("action=\"/setup/merge\""));
        assertThat(merge.substring(0, merge.indexOf("</form>")).replaceAll("\\s+", " "))
                .contains("<select name=\"source\" required> <option value=\"\">Choose a device</option> <option",
                        "<select name=\"target\" required> <option value=\"\">Choose a device</option> <option");
    }
}
