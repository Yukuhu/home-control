package dev.andre.homecontrol.web;

import dev.andre.homecontrol.adapters.androidtv.AndroidTvSettings;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.CodePairingOutcome;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceNotFoundException;
import dev.andre.homecontrol.core.DiscoveredDevice;
import dev.andre.homecontrol.storage.StorageException;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

        mockMvc.perform(post("/setup/pair").param("host", "192.168.1.50"))
                .andExpect(redirectedUrl(DEVICES))
                .andExpect(flash().attribute("devicesError",
                        "Data directory is not writable: /data; check that /data is bind-mounted and writable"));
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
    void theRightPairingCodeFinishesOnTheDashboard() throws Exception {
        given(pairing.submit("A1B2C3")).willReturn(new CodePairingOutcome.Paired());

        mockMvc.perform(post("/setup/code").param("code", "A1B2C3"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"));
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

        mockMvc.perform(post("/setup/code").param("code", "A1B2C3"))
                .andExpect(redirectedUrl(DEVICES))
                .andExpect(flash().attribute("devicesError",
                        "Could not write /data/devices.json; check that /data is bind-mounted and writable"));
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
        given(enrollment.split("10-0-0-5", "cast")).willReturn(deviceNamed("Living Room TV (cast)", "cast"));

        mockMvc.perform(post("/setup/merge").param("target", "10-0-0-5").param("source", "cast-10-0-0-5"))
                .andExpect(redirectedUrl(PAIRED_DEVICES))
                .andExpect(flash().attribute("pairedDevicesMessage", "Merged into Living Room TV"));
        mockMvc.perform(post("/setup/split").param("id", "10-0-0-5").param("adapter", "cast"))
                .andExpect(redirectedUrl(PAIRED_DEVICES))
                .andExpect(flash().attribute("pairedDevicesMessage",
                        "Living Room TV (cast) is now a device of its own"));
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

        mockMvc.perform(post("/setup/forget").param("id", "kitchen"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl(PAIRED_DEVICES))
                .andExpect(flash().attribute("pairedDevicesMessage", "Forgot Kitchen"));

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
        mockMvc.perform(post("/setup/forget").param("id", "ghost"))
                .andExpect(redirectedUrl(DEVICES))
                .andExpect(flash().attribute("devicesMessage", "That device was already forgotten"));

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
}
