package dev.andre.homecontrol.web;

import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceNotFoundException;
import dev.andre.homecontrol.core.DiscoveredDevice;
import dev.andre.homecontrol.core.PromptPairingResult;
import dev.andre.homecontrol.testsupport.LoggedLines;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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

class PromptPairingSetupTest extends WebSliceTest {

    @Autowired
    MockMvc mockMvc;

    private static Device tv(String id) {
        return new Device(id, "LG", DeviceKind.WEBOS, "192.168.1.60", Map.of("webos", Map.of()), Instant.now());
    }

    @BeforeEach
    void noDevicesUnlessATestSaysOtherwise() {
        given(devices.devices()).willReturn(List.of());
        given(enrollment.pairable()).willReturn(List.of());
        given(enrollment.addable()).willReturn(List.of());
    }

    @Test
    void aDiscoveredTvGetsAPromptPairingForm() throws Exception {
        given(enrollment.pairable()).willReturn(List.of(new DiscoveredDevice("webos", "[LG] webOS TV", "192.168.1.60", 3000)));

        String html = mockMvc.perform(get("/setup")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // The form for adding a device by address has this action and this hint too, so only the TV's own item tells.
        assertThat(discoveredItem(html, "192.168.1.60")).contains("action=\"/setup/prompt-pair\"")
                .containsPattern(Pattern.compile("name=\"adapter\"\\s+value=\"webos\""))
                .contains("<p class=\"hint\">Allow Home Control on the TV within 60 seconds.</p>");
    }

    /** The list item of the device discovered at {@code host}: its form, its button and its hint. */
    private static String discoveredItem(String html, String host) {
        int field = html.indexOf("name=\"host\" value=\"" + host + "\"");
        assertThat(field).as("a discovered device at " + host).isNotNegative();
        return html.substring(html.lastIndexOf("<li>", field), html.indexOf("</li>", field));
    }

    @Test
    void anAndroidTvDiscoveryKeepsTheCodePairingForm() throws Exception {
        given(enrollment.pairable()).willReturn(List.of(new DiscoveredDevice("androidtv", "Shield", "192.168.1.50", 6466)));

        String html = mockMvc.perform(get("/setup")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).containsPattern(Pattern.compile(
                "action=\"/setup/pair\"[^>]*>\\s*<input type=\"hidden\" name=\"adapter\" value=\"androidtv\""));
    }

    @Test
    void manualEntryOffersEveryPromptPairingAdapter() throws Exception {
        String html = mockMvc.perform(get("/setup")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(html).containsPattern(Pattern.compile("<select name=\"adapter\"[^>]*>\\s*<option value=\"webos\">LG webOS TV</option>"
                + "\\s*<option value=\"mac\">Mac Media Center</option>\\s*</select>"));
    }

    @Test
    void manualEntrySaysDeviceAndGivesEachTypesInstructions() throws Exception {
        String html = mockMvc.perform(get("/setup")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // A Mac pairs here too, so the form does not call itself a smart TV's.
        assertThat(html).contains("<summary>Add another device by address</summary>")
                .contains("aria-label=\"Device type\"")
                .doesNotContain("smart TV", "TV type");
        // Macs are never discovered, so this is the only place their instructions and time limit can show: every
        // type's, each under its name.
        int start = html.indexOf("<summary>Add another device by address</summary>");
        String manual = html.substring(start, html.indexOf("</details>", start));
        assertThat(manual).contains(
                "<p class=\"hint\">LG webOS TV: Allow Home Control on the TV within 60 seconds.</p>",
                "<p class=\"hint\">Mac Media Center: Press OK on the Mac remote within 30 seconds.</p>");
    }

    @Test
    void pairingRedirectsToTheNewDevice() throws Exception {
        promptPairing.willAnswer(new PromptPairingResult.Paired(tv("tv")));

        try (LoggedLines lines = LoggedLines.ofTheSecurityLog()) {
            mockMvc.perform(post("/setup/prompt-pair").param("adapter", "webos").param("host", "192.168.1.60")
                            .param("name", "LG"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/?device=tv"));

            assertThat(lines.all()).containsExactly(
                    "Device paired: \"" + tv("tv").name() + "\" (tv), from 127.0.0.1");
        }

        assertThat(promptPairing.host()).isEqualTo("192.168.1.60");
        assertThat(promptPairing.name()).isEqualTo("LG");
    }

    @Test
    void aDeclinedPairingShowsTheReason() throws Exception {
        promptPairing.willAnswer(new PromptPairingResult.Declined("The TV declined the pairing request"));

        mockMvc.perform(post("/setup/prompt-pair").param("adapter", "webos").param("host", "192.168.1.60"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/setup#devices"))
                .andExpect(flash().attribute("devicesError", "The TV declined the pairing request"));
    }

    @Test
    void aFailedPairingShowsTheReason() throws Exception {
        promptPairing.willAnswer(new PromptPairingResult.Failed("Could not reach an LG webOS TV at 10.0.0.9: refused"));

        mockMvc.perform(post("/setup/prompt-pair").param("adapter", "webos").param("host", "10.0.0.9"))
                .andExpect(redirectedUrl("/setup#devices"))
                .andExpect(flash().attribute("devicesError", "Could not reach an LG webOS TV at 10.0.0.9: refused"));
    }

    @Test
    void anUnknownAdapterIsExplained() throws Exception {
        mockMvc.perform(post("/setup/prompt-pair").param("adapter", "nope").param("host", "10.0.0.9"))
                .andExpect(redirectedUrl("/setup#devices"))
                .andExpect(flash().attribute("devicesError", "Unknown device type nope"));
    }

    @Test
    void theMacFieldAppearsOnlyForDevicesThatWakeOnLan() throws Exception {
        given(devices.devices()).willReturn(List.of(tv("tv"), tv("box")));
        given(deviceSettings.wakesOnLan("tv")).willReturn(true);
        given(deviceSettings.wakeOnLanMac("tv")).willReturn(Optional.of("A8:23:FE:01:02:03"));
        given(deviceSettings.wakesOnLan("box")).willReturn(false);

        mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/setup/devices/tv/mac")))
                .andExpect(content().string(containsString("A8:23:FE:01:02:03")))
                .andExpect(content().string(not(containsString("/setup/devices/box/mac"))));
    }

    @Test
    void savesAHandEnteredMac() throws Exception {
        given(devices.device("tv")).willReturn(Optional.of(tv("tv")));

        mockMvc.perform(post("/setup/devices/tv/mac").param("mac", "a8-23-fe-01-02-03"))
                .andExpect(status().isFound())
                .andExpect(redirectedUrl("/setup#paired-devices"))
                .andExpect(flash().attribute("pairedDevicesMessage", "Saved the MAC address of LG"));

        verify(deviceSettings).setWakeOnLanMac("tv", "a8-23-fe-01-02-03");
    }

    @Test
    void anEmptiedMacIsLearnedAgain() throws Exception {
        given(devices.device("tv")).willReturn(Optional.of(tv("tv")));

        mockMvc.perform(post("/setup/devices/tv/mac").param("mac", " "))
                .andExpect(redirectedUrl("/setup#paired-devices"))
                .andExpect(flash().attribute("pairedDevicesMessage",
                        "The MAC address of LG is learned again while it is on"));

        verify(deviceSettings).setWakeOnLanMac("tv", " ");
    }

    @Test
    void anInvalidMacShowsTheReason() throws Exception {
        given(devices.device("tv")).willReturn(Optional.of(tv("tv")));
        willThrow(new IllegalArgumentException("Not a MAC address: nope")).given(deviceSettings).setWakeOnLanMac("tv", "nope");

        mockMvc.perform(post("/setup/devices/tv/mac").param("mac", "nope"))
                .andExpect(redirectedUrl("/setup#paired-devices"))
                .andExpect(flash().attribute("pairedDevicesError", "Not a MAC address: nope"));
    }

    @Test
    void theMacOfAnUnknownDeviceIsNotFound() throws Exception {
        willThrow(new DeviceNotFoundException("No device with id ghost"))
                .given(deviceSettings).setWakeOnLanMac("ghost", "a8-23-fe-01-02-03");

        mockMvc.perform(post("/setup/devices/ghost/mac").param("mac", "a8-23-fe-01-02-03"))
                .andExpect(status().isNotFound())
                .andExpect(content().string("No device with id ghost"));
    }

    @Test
    void theClientKeyNeverReachesThePage() throws Exception {
        given(devices.devices()).willReturn(List.of(new Device("tv", "LG", DeviceKind.WEBOS, "192.168.1.60",
                Map.of("webos", Map.of("clientKey", "5f1c0d7e2b9a4c3d")), Instant.now())));
        given(deviceSettings.wakesOnLan("tv")).willReturn(true);

        mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("5f1c0d7e2b9a4c3d"))));
    }
}
