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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.view;

class SetupControllerTest extends WebSliceTest {

    @Autowired
    MockMvc mockMvc;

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
                .given(pairing).begin("192.168.1.50", null);

        mockMvc.perform(post("/setup/pair").param("host", "192.168.1.50"))
                .andExpect(status().isOk())
                .andExpect(view().name("setup"))
                // The whole message: the sports section's </datalist> alone contains "/data".
                .andExpect(content().string(containsString(
                        "Data directory is not writable: /data; check that /data is bind-mounted and writable")));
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
                .andExpect(status().isOk())
                .andExpect(view().name("setup"))
                .andExpect(model().attribute("awaitingCode", true))
                .andExpect(model().attributeDoesNotExist("error"))
                .andExpect(content().string(containsString("action=\"/setup/code\"")));

        verify(pairing).begin("192.168.1.50", "Living Room Shield");
    }

    @Test
    void anUnreachableAndroidTvIsReportedInsteadOfAskingForACode() throws Exception {
        willThrow(new IOException("Connection refused")).given(pairing).begin("192.168.1.50", null);

        mockMvc.perform(post("/setup/pair").param("host", "192.168.1.50"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("awaitingCode", false))
                .andExpect(model().attribute("error", "Could not connect to 192.168.1.50: Connection refused"))
                .andExpect(content().string(not(containsString("action=\"/setup/code\""))));
    }

    @Test
    void anAddressThatIsNotAHostIsRefusedBeforeAnythingConnects() throws Exception {
        for (String path : List.of("/setup/pair", "/setup/prompt-pair")) {
            mockMvc.perform(post(path).param("adapter", "tizen").param("host", "127.0.0.1/admin?a="))
                    .andExpect(status().isOk())
                    .andExpect(view().name("setup"))
                    .andExpect(model().attribute("error",
                            "Enter the device's address as a host name or an IP address, such as 192.168.1.50"));
        }

        org.mockito.Mockito.verifyNoInteractions(pairing);
    }

    @Test
    void spacesAroundAnAddressAreIgnored() throws Exception {
        mockMvc.perform(post("/setup/pair").param("host", " 192.168.1.50 "))
                .andExpect(model().attributeDoesNotExist("error"));

        verify(pairing).begin("192.168.1.50", null);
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
                .andExpect(status().isOk())
                .andExpect(view().name("setup"))
                .andExpect(model().attribute("awaitingCode", false))
                .andExpect(model().attribute("error",
                        "That code was not accepted. The device will show a new one — start again."))
                .andExpect(content().string(containsString("That code was not accepted.")));
    }

    @Test
    void aFailedPairingShowsItsReason() throws Exception {
        given(pairing.submit("A1B2C3")).willReturn(new CodePairingOutcome.Failed("The TV closed the connection"));

        mockMvc.perform(post("/setup/code").param("code", "A1B2C3"))
                .andExpect(status().isOk())
                .andExpect(model().attribute("awaitingCode", false))
                .andExpect(content().string(containsString("The TV closed the connection")));
    }

    @Test
    void aPairingThatCannotBeSavedShowsTheStorageError() throws Exception {
        given(pairing.submit("A1B2C3")).willThrow(new StorageException(
                "Could not write /data/devices.json; check that /data is bind-mounted and writable",
                new AccessDeniedException("/data/devices.json")));

        mockMvc.perform(post("/setup/code").param("code", "A1B2C3"))
                .andExpect(status().isOk())
                .andExpect(view().name("setup"))
                .andExpect(model().attribute("awaitingCode", false))
                .andExpect(content().string(containsString("bind-mounted and writable")));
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
    void addsADiscoveredReceiver() throws Exception {
        mockMvc.perform(post("/setup/add").param("adapter", "cast").param("host", "10.0.0.9").param("port", "8009"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup"));

        verify(enrollment).addDiscovered("cast", "10.0.0.9", 8009);
    }

    @Test
    void mergesAndSplitsDevices() throws Exception {
        mockMvc.perform(post("/setup/merge").param("target", "10-0-0-5").param("source", "cast-10-0-0-5"))
                .andExpect(redirectedUrl("/setup"));
        mockMvc.perform(post("/setup/split").param("id", "10-0-0-5").param("adapter", "cast"))
                .andExpect(redirectedUrl("/setup"));

        verify(enrollment).merge("10-0-0-5", "cast-10-0-0-5");
        verify(enrollment).split("10-0-0-5", "cast");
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
    void forgettingADeviceThatIsAlreadyGoneGoesBackToSetup() throws Exception {
        mockMvc.perform(post("/setup/forget").param("id", "ghost"))
                .andExpect(redirectedUrl("/setup"));

        verify(enrollment).forget("ghost");
    }

    @Test
    void showsWhyAMergeWasRefused() throws Exception {
        given(enrollment.merge("a", "b")).willThrow(new IllegalArgumentException("Merge the other way round: nope"));

        mockMvc.perform(post("/setup/merge").param("target", "a").param("source", "b"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Merge the other way round: nope")));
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
