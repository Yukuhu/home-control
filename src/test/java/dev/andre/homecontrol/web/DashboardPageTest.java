package dev.andre.homecontrol.web;

import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.GroupMember;
import dev.andre.homecontrol.core.SpeakerGroup;
import dev.andre.homecontrol.core.SpeakerTopology;
import dev.andre.homecontrol.core.NowPlaying;
import dev.andre.homecontrol.core.PlaybackState;
import dev.andre.homecontrol.core.TvInput;
import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.content.RailSnapshot;
import dev.andre.homecontrol.content.RailStatus;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.io.UnsupportedEncodingException;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.any;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DashboardPageTest extends WebSliceTest {

    private static final Pattern LG_SLIDER_ID = Pattern.compile("\\sid=\"volume-lg\"");

    private static final Pattern PAIR_AGAIN = Pattern.compile("<a class=\"pair-again\"[^>]*+>");

    @Autowired
    MockMvc mockMvc;

    private static Device device(String id, String name, Instant lastSeen) {
        return new Device(id, name, DeviceKind.ANDROID_TV, "10.0.0." + id.length(),
                Map.of("androidtv", Map.of()), lastSeen);
    }

    @Test
    void redirectsToSetupWhenNothingIsPaired() throws Exception {
        given(devices.devices()).willReturn(List.of());

        mockMvc.perform(get("/")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/setup"));
    }

    @Test
    void showsEveryDeviceAndTheRemoteForTheSelectedOne() throws Exception {
        Device living = device("living", "Living Room", Instant.parse("2026-09-01T00:00:00Z"));
        Device bedroom = device("bedroom", "Bedroom", Instant.parse("2026-09-02T00:00:00Z"));
        given(devices.devices()).willReturn(List.of(bedroom, living));
        given(devices.device("living")).willReturn(Optional.of(living));
        given(devices.defaultDevice()).willReturn(Optional.of(bedroom));
        given(devices.state("living")).willReturn(new DeviceState(
                DeviceStatus.CONNECTED, true, "com.netflix.ninja", 12, 100, false, Instant.now()));
        given(devices.state("bedroom")).willReturn(DeviceState.unpaired());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS, Capability.APP_LINK));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/").param("device", "living"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"status-living\"")))
                .andExpect(content().string(containsString("id=\"status-bedroom\"")))
                .andExpect(content().string(containsString(remoteKeysOf("living"))))
                .andExpect(content().string(containsString("<button type=\"button\" data-key=\"DPAD_UP\"")))
                .andExpect(content().string(not(containsString(remoteKeysOf("bedroom")))))
                .andExpect(content().string(containsString("/devices/living/play")))
                .andExpect(result -> org.assertj.core.api.Assertions.assertThat(result.getResponse().getContentAsString())
                        .containsPattern("<body[^>]* data-device=\"living\""))
                .andExpect(content().string(not(containsString("/devices/living/volume"))));
    }

    /** The first paint of what {@code state-view.js} keeps up to date, in the same words. */
    @Test
    void saysHowEachDeviceIsReachedWhatItRunsAndHowLoudItIs() throws Exception {
        Device living = device("living", "Living Room", Instant.now());
        Device bedroom = device("bedroom", "Bedroom", Instant.now());
        given(devices.devices()).willReturn(List.of(living, bedroom));
        given(devices.defaultDevice()).willReturn(Optional.of(living));
        given(devices.state("living")).willReturn(new DeviceState(
                DeviceStatus.CONNECTED, true, "org.jellyfin.androidtv", 7, 15, false, Instant.now()));
        given(devices.state("bedroom")).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS, Capability.VOLUME));
        given(rails.snapshots()).willReturn(List.of());

        String page = mockMvc.perform(get("/")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(textOf(page, "id=\"status-living\"")).isEqualTo("Connected");
        assertThat(textOf(page, "id=\"app-living\"")).isEqualTo("Jellyfin");
        assertThat(textOf(page, "id=\"status-bedroom\"")).isEqualTo("Offline");
        assertThat(textOf(page, "id=\"app-bedroom\"")).isEqualTo("Nothing playing");
        assertThat(textOf(page, "class=\"remote-connection hint\" data-status-for=\"living\"")).isEqualTo("Connected");
        assertThat(textOf(page, "id=\"vol-living\"")).isEqualTo("vol 47%");
        assertThat(page).containsPattern("id=\"volume-living\"\\s+value=\"47\"")
                .doesNotContain("org.jellyfin.androidtv", ">CONNECTED<", ">DISCONNECTED<");
    }

    @Test
    void aDeviceThatNeedsPairingAgainLinksToItsPlaceInSetup() throws Exception {
        Device living = device("living", "Living Room", Instant.now());
        Device bedroom = device("bedroom", "Bedroom", Instant.now());
        given(devices.devices()).willReturn(List.of(living, bedroom));
        given(devices.defaultDevice()).willReturn(Optional.of(living));
        given(devices.state("living")).willReturn(DeviceState.unpaired());
        given(devices.state("bedroom")).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS));
        given(rails.snapshots()).willReturn(List.of());

        String page = mockMvc.perform(get("/")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(textOf(page, "id=\"status-living\"")).isEqualTo("Needs pairing again");
        // On the chip and in the remote. The link of a device that needs no pairing waits, hidden, for the live state.
        String livingLink = pairAgain("living\"", "Living Room");
        assertThat(PAIR_AGAIN.matcher(page).results().map(link -> link.group().replaceAll("\\s+", " ")))
                .containsExactly(livingLink, pairAgain("bedroom\" hidden=\"hidden\"", "Bedroom"), livingLink);
    }

    private static String pairAgain(String device, String name) {
        return "<a class=\"pair-again\" href=\"/setup#paired-devices\" aria-label=\"Pair again: " + name
                + "\" data-pair-again-for=\"" + device + ">";
    }

    /** The text of the element whose tag holds {@code attributes}. */
    private static String textOf(String page, String attributes) {
        int tag = page.indexOf(attributes);
        assertThat(tag).as(attributes).isNotNegative();
        int text = page.indexOf('>', tag) + 1;
        return page.substring(text, page.indexOf('<', text));
    }

    /** The page takes its event stream for dead once it has been silent for longer than this interval explains. */
    @Test
    void tellsThePageHowOftenItsEventStreamSendsAHeartbeat() throws Exception {
        Device living = device("living", "Living Room", Instant.now());
        given(devices.devices()).willReturn(List.of(living));
        given(devices.defaultDevice()).willReturn(Optional.of(living));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.noneOf(Capability.class));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(" data-heartbeat-ms=\"25000\"")));
    }

    @Test
    void thePlaySheetHasAPinForm() throws Exception {
        Device living = device("living", "Living Room", Instant.now());
        given(devices.devices()).willReturn(List.of(living));
        given(devices.device("living")).willReturn(Optional.of(living));
        given(devices.defaultDevice()).willReturn(Optional.of(living));
        given(devices.state("living")).willReturn(DeviceState.unpaired());
        given(devices.capabilities(any())).willReturn(EnumSet.noneOf(Capability.class));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("<form id=\"sheet-pin\"")))
                .andExpect(content().string(containsString("hidden")))
                .andExpect(content().string(containsString("id=\"sheet-pin-url\"")))
                .andExpect(content().string(containsString("type=\"url\"")))
                .andExpect(content().string(containsString("Pin link")));
    }

    @Test
    void fallsBackToTheDefaultDeviceWhenNoneIsSelected() throws Exception {
        Device bedroom = device("bedroom", "Bedroom", Instant.now());
        given(devices.devices()).willReturn(List.of(bedroom));
        given(devices.defaultDevice()).willReturn(Optional.of(bedroom));
        given(devices.device("bedroom")).willReturn(Optional.of(bedroom));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(remoteKeysOf("bedroom"))))
                .andExpect(content().string(not(containsString("/devices/bedroom/play"))));
    }

    @Test
    void theDefaultDeviceIsPreferredOverTheFirstDeviceInTheList() throws Exception {
        Device living = device("living", "Living Room", Instant.now());
        Device bedroom = device("bedroom", "Bedroom", Instant.now());
        // Living is first in the list DeviceQueries returns, but the default is bedroom:
        // the selection must come from defaultDevice(), not from all.getFirst().
        given(devices.devices()).willReturn(List.of(living, bedroom));
        given(devices.defaultDevice()).willReturn(Optional.of(bedroom));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(result -> org.assertj.core.api.Assertions.assertThat(result.getResponse().getContentAsString())
                        .containsPattern("<body[^>]* data-device=\"bedroom\""))
                .andExpect(content().string(containsString(remoteKeysOf("bedroom"))))
                .andExpect(content().string(not(containsString(remoteKeysOf("living")))));
    }

    @Test
    void anUnknownSelectionFallsBackToTheDefaultDevice() throws Exception {
        Device bedroom = device("bedroom", "Bedroom", Instant.now());
        given(devices.devices()).willReturn(List.of(bedroom));
        given(devices.device("ghost")).willReturn(Optional.empty());
        given(devices.defaultDevice()).willReturn(Optional.of(bedroom));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/").param("device", "ghost"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString(remoteKeysOf("bedroom"))));
    }

    @Test
    void theClassicRemotePathRedirectsToTheDashboard() throws Exception {
        mockMvc.perform(get("/remote/living"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/?device=living&remote=open"));
    }

    /** A bookmark outlives its device, and its remote must not become another device's. */
    @Test
    void theRemoteOfADeviceThatIsGoneIsNotFoundInsteadOfAnotherDevicesRemote() throws Exception {
        onlyTheLivingRoomTv();

        String redirected = mockMvc.perform(get("/remote/ghost")).andReturn().getResponse().getRedirectedUrl();
        mockMvc.perform(get(redirected).accept(MediaType.TEXT_HTML))
                .andExpect(status().isNotFound())
                .andExpect(request().attribute(ErrorAdvice.REASON,
                        "No device with id ghost; it may have been forgotten or merged into another one"));
    }

    @Test
    void aCastReceiverThatIsAlsoARendererGetsEachPlaybackButtonOnce() throws Exception {
        Device tv = new Device("tv", "TV", DeviceKind.CAST, "10.0.0.31",
                Map.of("cast", Map.of("port", "8009"), "upnp", Map.of("udn", "uuid:tv")), Instant.now());
        given(devices.devices()).willReturn(List.of(tv));
        given(devices.defaultDevice()).willReturn(Optional.of(tv));
        given(devices.device("tv")).willReturn(Optional.of(tv));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any()))
                .willReturn(EnumSet.of(Capability.CAST_RECEIVER, Capability.MEDIA_RENDERER, Capability.VOLUME));
        given(rails.snapshots()).willReturn(List.of());

        String page = mockMvc.perform(get("/")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(page.split("/devices/tv/stop", -1)).hasSize(2);
        assertThat(page.split("/devices/tv/pause", -1)).hasSize(2);
        assertThat(page.split("/devices/tv/resume", -1)).hasSize(2);
    }

    @Test
    void aCastOnlyDeviceGetsCastControlsInsteadOfTheRemote() throws Exception {
        Device kitchen = new Device("cast-10-0-0-9", "Kitchen", DeviceKind.CAST, "10.0.0.9",
                Map.of("cast", Map.of("port", "8009")), Instant.now());
        given(devices.devices()).willReturn(List.of(kitchen));
        given(devices.defaultDevice()).willReturn(Optional.of(kitchen));
        given(devices.device("cast-10-0-0-9")).willReturn(Optional.of(kitchen));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.CAST_RECEIVER, Capability.VOLUME));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/devices/cast-10-0-0-9/volume")))
                .andExpect(content().string(containsString("id=\"volume-cast-10-0-0-9\"")))
                .andExpect(content().string(containsString("/devices/cast-10-0-0-9/mute")))
                .andExpect(content().string(containsString("/devices/cast-10-0-0-9/stop")))
                .andExpect(content().string(containsString("/devices/cast-10-0-0-9/pause")))
                .andExpect(content().string(containsString("/devices/cast-10-0-0-9/resume")))
                .andExpect(content().string(not(containsString(remoteKeysOf("cast-10-0-0-9")))));
    }

    @Test
    void aGroupableSpeakerShowsItsGroups() throws Exception {
        Device kitchen = new Device("sonos-10-0-0-71", "Kitchen", DeviceKind.SONOS, "10.0.0.71",
                Map.of("sonos", Map.of("uuid", "K")), Instant.now());
        given(devices.devices()).willReturn(List.of(kitchen));
        given(devices.defaultDevice()).willReturn(Optional.of(kitchen));
        given(devices.device("sonos-10-0-0-71")).willReturn(Optional.of(kitchen));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.MEDIA_RENDERER, Capability.VOLUME));
        given(devices.speakerTopology("sonos-10-0-0-71")).willReturn(Optional.of(new SpeakerTopology("K", List.of(
                new SpeakerGroup("L", List.of(new GroupMember("L", "Living Room"), new GroupMember("K", "Kitchen"))),
                new SpeakerGroup("O", List.of(new GroupMember("O", "Office")))))));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Living Room + Kitchen")))
                .andExpect(content().string(containsString("/devices/sonos-10-0-0-71/group/leave")))
                .andExpect(content().string(containsString("/devices/sonos-10-0-0-71/group/join/O")))
                .andExpect(content().string(containsString("Join Office")));

        given(devices.speakerTopology("sonos-10-0-0-71")).willReturn(Optional.empty());
        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("/group/"))));
    }

    @Test
    void aMediaRendererGetsPlaybackControls() throws Exception {
        Device speaker = new Device("upnp-10-0-0-30", "Kitchen Speaker", DeviceKind.UPNP, "10.0.0.30",
                Map.of("upnp", Map.of("udn", "uuid:x")), Instant.now());
        given(devices.devices()).willReturn(List.of(speaker));
        given(devices.defaultDevice()).willReturn(Optional.of(speaker));
        given(devices.device("upnp-10-0-0-30")).willReturn(Optional.of(speaker));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.MEDIA_RENDERER, Capability.VOLUME));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/devices/upnp-10-0-0-30/pause")))
                .andExpect(content().string(containsString("/devices/upnp-10-0-0-30/resume")))
                .andExpect(content().string(containsString("/devices/upnp-10-0-0-30/stop")))
                .andExpect(content().string(containsString("/devices/upnp-10-0-0-30/volume")))
                .andExpect(content().string(containsString("/devices/upnp-10-0-0-30/mute")))
                .andExpect(content().string(not(containsString(remoteKeysOf("upnp-10-0-0-30")))))
                .andExpect(content().string(containsString("/devices/upnp-10-0-0-30/play")))
                .andExpect(content().string(containsString("the speaker must be able to reach the URL")))
                .andExpect(content().string(not(containsString("This speaker plays through the server"))));
    }

    @Test
    void aBluetoothSpeakerGetsPlaybackControlsAndTheLinkForm() throws Exception {
        Device speaker = new Device("bluetooth-aa-bb-cc-dd-ee-ff", "JBL Flip 5", DeviceKind.BLUETOOTH, "AA:BB:CC:DD:EE:FF",
                Map.of("bluetooth", Map.of("address", "AA:BB:CC:DD:EE:FF")), Instant.now());
        given(devices.devices()).willReturn(List.of(speaker));
        given(devices.defaultDevice()).willReturn(Optional.of(speaker));
        given(devices.device("bluetooth-aa-bb-cc-dd-ee-ff")).willReturn(Optional.of(speaker));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.LOCAL_AUDIO_SINK, Capability.VOLUME));
        given(rails.snapshots()).willReturn(List.of());

        String page = mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/devices/bluetooth-aa-bb-cc-dd-ee-ff/pause")))
                .andExpect(content().string(containsString("/devices/bluetooth-aa-bb-cc-dd-ee-ff/resume")))
                .andExpect(content().string(containsString("/devices/bluetooth-aa-bb-cc-dd-ee-ff/stop")))
                .andExpect(content().string(containsString("/devices/bluetooth-aa-bb-cc-dd-ee-ff/volume")))
                .andExpect(content().string(containsString("/devices/bluetooth-aa-bb-cc-dd-ee-ff/mute")))
                .andExpect(content().string(containsString("/devices/bluetooth-aa-bb-cc-dd-ee-ff/play")))
                .andExpect(content().string(containsString("This speaker plays through the server")))
                .andExpect(content().string(not(containsString("the speaker must be able to reach the URL"))))
                .andExpect(content().string(not(containsString(remoteKeysOf("bluetooth-aa-bb-cc-dd-ee-ff")))))
                .andReturn().getResponse().getContentAsString();

        // Its slider is the playback section's: absolute volume does not add a second one with the same id.
        assertThat(page.split("id=\"volume-bluetooth-aa-bb-cc-dd-ee-ff\"", -1)).hasSize(2);
    }

    @Test
    void theVolumeSliderIsScaledToTheDevicesOwnVolumeRange() throws Exception {
        // A Shield merged with its Cast entry: Android TV's own volume steps (max 15) are the
        // composed volumeMax, but the slider is always 0-100 (what SetVolume takes).
        Device shield = new Device("shield", "Shield", DeviceKind.ANDROID_TV, "10.0.0.5",
                Map.of("androidtv", Map.of(), "cast", Map.of("port", "8009")), Instant.now());
        given(devices.devices()).willReturn(List.of(shield));
        given(devices.defaultDevice()).willReturn(Optional.of(shield));
        given(devices.device("shield")).willReturn(Optional.of(shield));
        given(devices.state(any())).willReturn(
                new DeviceState(DeviceStatus.CONNECTED, true, "app", 6, 15, false, Instant.now()));
        given(devices.capabilities(any()))
                .willReturn(EnumSet.of(Capability.REMOTE_KEYS, Capability.CAST_RECEIVER, Capability.VOLUME));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"volume-shield\"")))
                .andExpect(content().string(containsString("value=\"40\"")));
    }

    @Test
    void aLoneLgTvGetsAVolumeSliderBesideItsRemoteKeys() throws Exception {
        // webOS sets an absolute volume, but without a Cast receiver or a renderer merged in there was no slider.
        Device tv = new Device("lg", "LG", DeviceKind.WEBOS, "10.0.0.60", Map.of("webos", Map.of()), Instant.now());
        given(devices.devices()).willReturn(List.of(tv));
        given(devices.defaultDevice()).willReturn(Optional.of(tv));
        given(devices.device("lg")).willReturn(Optional.of(tv));
        given(devices.state(any())).willReturn(
                new DeviceState(DeviceStatus.CONNECTED, true, "netflix", 30, 100, false, Instant.now()));
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS, Capability.APP_LINK,
                Capability.VOLUME, Capability.INPUTS, Capability.WAKE_ON_LAN));
        given(rails.snapshots()).willReturn(List.of());

        String page = mockMvc.perform(get("/")).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(page).contains(remoteKeysOf("lg")).doesNotContain("/devices/lg/stop");
        Optional<String> slider = Pattern.compile("<input type=\"range\"[^>]*+>").matcher(page).results()
                .map(MatchResult::group).filter(input -> LG_SLIDER_ID.matcher(input).find()).findFirst();
        assertThat(slider).as("a volume slider").isPresent();
        assertThat(slider.get()).contains("name=\"level\"", "value=\"30\"", "hx-post=\"/devices/lg/volume\"",
                "hx-trigger=\"change\"");
    }

    @Test
    void aTvWithCastOrARendererMergedInStillHasOneVolumeSlider() throws Exception {
        Device tv = new Device("lg", "LG", DeviceKind.WEBOS, "10.0.0.60",
                Map.of("webos", Map.of(), "cast", Map.of("port", "8009")), Instant.now());
        given(devices.devices()).willReturn(List.of(tv));
        given(devices.defaultDevice()).willReturn(Optional.of(tv));
        given(devices.device("lg")).willReturn(Optional.of(tv));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(rails.snapshots()).willReturn(List.of());

        for (Capability merged : List.of(Capability.CAST_RECEIVER, Capability.MEDIA_RENDERER)) {
            given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS, Capability.VOLUME, merged));

            String page = mockMvc.perform(get("/")).andExpect(status().isOk()).andReturn().getResponse()
                    .getContentAsString();

            assertThat(page.split("id=\"volume-lg\"", -1)).as("with %s", merged).hasSize(2);
        }
    }

    @Test
    void aVolumeMaxOfZeroLeavesTheSliderAtZeroInsteadOfDividingByZero() throws Exception {
        Device kitchen = new Device("cast-10-0-0-9", "Kitchen", DeviceKind.CAST, "10.0.0.9",
                Map.of("cast", Map.of("port", "8009")), Instant.now());
        given(devices.devices()).willReturn(List.of(kitchen));
        given(devices.defaultDevice()).willReturn(Optional.of(kitchen));
        given(devices.device("cast-10-0-0-9")).willReturn(Optional.of(kitchen));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.CAST_RECEIVER, Capability.VOLUME));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"volume-cast-10-0-0-9\"")))
                .andExpect(content().string(containsString("value=\"0\"")));
    }

    @Test
    void aCastOnlyDeviceOffersTheLinkForm() throws Exception {
        Device kitchen = new Device("cast-10-0-0-9", "Kitchen", DeviceKind.CAST, "10.0.0.9",
                Map.of("cast", Map.of("port", "8009")), Instant.now());
        given(devices.devices()).willReturn(List.of(kitchen));
        given(devices.defaultDevice()).willReturn(Optional.of(kitchen));
        given(devices.device("cast-10-0-0-9")).willReturn(Optional.of(kitchen));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.CAST_RECEIVER, Capability.VOLUME));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(content().string(containsString("/devices/cast-10-0-0-9/play")))
                .andExpect(content().string(containsString("Direct media links")));
    }

    @Test
    void theChipShowsWhatIsPlaying() throws Exception {
        Device kitchen = new Device("cast-10-0-0-9", "Kitchen", DeviceKind.CAST, "10.0.0.9",
                Map.of("cast", Map.of()), Instant.now());
        given(devices.devices()).willReturn(List.of(kitchen));
        given(devices.defaultDevice()).willReturn(Optional.of(kitchen));
        given(devices.device("cast-10-0-0-9")).willReturn(Optional.of(kitchen));
        given(devices.state("cast-10-0-0-9")).willReturn(new DeviceState(DeviceStatus.CONNECTED, true,
                "Default Media Receiver", 30, 100, false, Instant.now(),
                new NowPlaying("Big Buck Bunny", PlaybackState.PLAYING, 12.5, 596.5)));
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.CAST_RECEIVER, Capability.VOLUME));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(content().string(containsString("Big Buck Bunny")))
                .andExpect(content().string(not(containsString(">Default Media Receiver<"))));
    }

    @Test
    void showsRailsFromTheCacheWithoutCallingSources() throws Exception {
        Device bedroom = device("bedroom", "Bedroom", Instant.now());
        given(devices.devices()).willReturn(List.of(bedroom));
        given(devices.defaultDevice()).willReturn(Optional.of(bedroom));
        given(devices.device("bedroom")).willReturn(Optional.of(bedroom));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS));
        ContentSource source = mock(ContentSource.class);
        given(source.displayName()).willReturn("Jellyfin");
        given(sources.all()).willReturn(List.of(source));
        given(sources.find("jellyfin")).willReturn(Optional.of(source));
        RailSnapshot snapshot = new RailSnapshot(new RailDescriptor("jellyfin", "resume", "Continue watching"),
                RailStatus.READY, List.of(), Instant.now(), null, false, 1);
        given(rails.snapshots()).willReturn(List.of(snapshot));

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"rails\"")))
                .andExpect(content().string(containsString("id=\"rail-jellyfin-resume\"")));

        verify(source, never()).rail(any());
    }

    @Test
    void theRemoteIsADrawerClosedByDefault() throws Exception {
        Device bedroom = device("bedroom", "Bedroom", Instant.now());
        given(devices.devices()).willReturn(List.of(bedroom));
        given(devices.defaultDevice()).willReturn(Optional.of(bedroom));
        given(devices.device("bedroom")).willReturn(Optional.of(bedroom));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"remote-drawer\"")))
                .andExpect(result -> assertThat(remoteDrawerTag(result)).contains(" hidden=\"hidden\""))
                .andExpect(content().string(containsString(remoteKeysOf("bedroom"))));

        mockMvc.perform(get("/").param("remote", "open"))
                .andExpect(status().isOk())
                .andExpect(result -> assertThat(remoteDrawerTag(result)).doesNotContain("hidden"));
    }

    private static String remoteDrawerTag(MvcResult result) throws UnsupportedEncodingException {
        String page = result.getResponse().getContentAsString();
        int tag = page.indexOf("<dialog id=\"remote-drawer\"");
        return page.substring(tag, page.indexOf('>', tag));
    }

    @Test
    void rendersThePlaySheetWithADeviceSwitcher() throws Exception {
        Device living = device("living", "Living Room", Instant.now());
        Device bedroom = device("bedroom", "Bedroom", Instant.now());
        given(devices.devices()).willReturn(List.of(living, bedroom));
        given(devices.defaultDevice()).willReturn(Optional.of(living));
        given(devices.device("living")).willReturn(Optional.of(living));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("<dialog id=\"play-sheet\"")))
                .andExpect(content().string(containsString("data-sheet-device=\"living\"")))
                .andExpect(content().string(containsString("data-sheet-device=\"bedroom\"")))
                .andExpect(content().string(containsString("data-status-for=\"living\"")))
                .andExpect(content().string(containsString("type=\"module\"")));
    }

    @Test
    void hasADebouncedSearchBox() throws Exception {
        Device bedroom = device("bedroom", "Bedroom", Instant.now());
        given(devices.devices()).willReturn(List.of(bedroom));
        given(devices.defaultDevice()).willReturn(Optional.of(bedroom));
        given(devices.device("bedroom")).willReturn(Optional.of(bedroom));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("role=\"search\"")))
                .andExpect(content().string(containsString("hx-get=\"/search/results\"")))
                .andExpect(content().string(containsString("delay:350ms")))
                .andExpect(content().string(containsString("hx-sync=\"this:replace\"")))
                .andExpect(content().string(containsString("id=\"search-results\"")));
    }

    @Test
    void hasPwaMetadataAndTheTouchpad() throws Exception {
        Device bedroom = device("bedroom", "Bedroom", Instant.now());
        given(devices.devices()).willReturn(List.of(bedroom));
        given(devices.defaultDevice()).willReturn(Optional.of(bedroom));
        given(devices.device("bedroom")).willReturn(Optional.of(bedroom));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS));
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("rel=\"manifest\"")))
                .andExpect(content().string(containsString("href=\"/manifest.webmanifest\"")))
                .andExpect(content().string(containsString("viewport-fit=cover")))
                .andExpect(content().string(containsString("name=\"theme-color\"")))
                .andExpect(content().string(containsString("rel=\"apple-touch-icon\"")))
                .andExpect(content().string(containsString("id=\"touchpad\"")))
                .andExpect(content().string(containsString("data-mode-switch")))
                .andExpect(content().string(not(containsString("maximum-scale"))));
    }

    private void onlyTheLivingRoomTv() {
        Device living = device("living", "Living Room", Instant.now());
        given(devices.devices()).willReturn(List.of(living));
        given(devices.defaultDevice()).willReturn(Optional.of(living));
        given(devices.device("living")).willReturn(Optional.of(living));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS));
        given(rails.snapshots()).willReturn(List.of());
    }

    @Test
    void showsTheInputsTheTvListed() throws Exception {
        onlyTheLivingRoomTv();
        given(devices.inputs("living")).willReturn(List.of(new TvInput("HDMI_1", "HDMI 1"), new TvInput("HDMI_2", "PlayStation")));

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("/devices/living/input/HDMI_2")))
                .andExpect(content().string(containsString("PlayStation")));
    }

    @Test
    void showsNoInputRowWithoutInputs() throws Exception {
        onlyTheLivingRoomTv();
        given(devices.inputs("living")).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(not(containsString("/input/"))));
    }

    @Test
    void pointsToSetupWhenNoSourceIsConfigured() throws Exception {
        Device bedroom = device("bedroom", "Bedroom", Instant.now());
        given(devices.devices()).willReturn(List.of(bedroom));
        given(devices.defaultDevice()).willReturn(Optional.of(bedroom));
        given(devices.device("bedroom")).willReturn(Optional.of(bedroom));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS));
        given(sources.all()).willReturn(List.of());
        given(rails.snapshots()).willReturn(List.of());

        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Connect a source")));
    }

    /** The remote's key buttons, which send their keys to this device. */
    private static String remoteKeysOf(String deviceId) {
        return "data-remote data-device=\"" + deviceId + "\"";
    }
}
