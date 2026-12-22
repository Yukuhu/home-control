package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.testsupport.LoggedLines;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.FlashMap;

import java.net.URI;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class JellyfinSetupControllerTest extends WebSliceTest {

    @Autowired
    MockMvc mockMvc;

    private LoggedLines lines;

    @BeforeEach
    void listen() {
        lines = LoggedLines.ofTheSecurityLog();
    }

    @AfterEach
    void stopListening() {
        lines.close();
    }

    @Test
    void savesPlayerOnlyForAKnownAndroidTvAndRejectsUnknownPlayers() throws Exception {
        given(devices.capabilities("shield")).willReturn(java.util.Set.of(Capability.REMOTE_KEYS,
                Capability.ANDROID_APPS));
        mockMvc.perform(post("/setup/sources/jellyfin/players").param("device", "shield").param("player", "vlc"))
                .andExpect(redirectedUrl("/setup#jellyfin")).andExpect(flash().attribute("jellyfinMessage", "Player preference saved"));
        verify(jellyfinSetup).choosePlayer("shield", JellyfinSettings.Player.VLC);
        org.mockito.Mockito.clearInvocations(jellyfinSetup);
        mockMvc.perform(post("/setup/sources/jellyfin/players").param("device", "shield").param("player", "unknown"))
                .andExpect(flash().attributeExists("jellyfinError"));
        mockMvc.perform(post("/setup/sources/jellyfin/players").param("device", "missing").param("player", "vlc"))
                .andExpect(flash().attributeExists("jellyfinError"));
        verify(jellyfinSetup, never()).choosePlayer(any(), any());
    }

    @Test
    void aSuccessfulConnectRedirectsWithAMessage() throws Exception {
        JellyfinSettings connected = new JellyfinSettings(URI.create("http://nas:8096"), URI.create("http://nas:8096"),
                "server-1", "nas", "10.11.2", "user-1", "andre", JellyfinSettings.AuthMode.PASSWORD,
                "dev-1", "F007D354", Map.of());
        given(jellyfinSetup.connect(any(), any())).willReturn(connected);

        mockMvc.perform(post("/setup/sources/jellyfin")
                        .param("serverUrl", "http://nas:8096")
                        .param("mode", "password")
                        .param("userName", "andre")
                        .param("password", "user pw")
                        .param("loginPassword", "household pw 1")
                        .param("loginPasswordConfirmation", "household pw 1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#jellyfin"))
                .andExpect(flash().attribute("jellyfinMessage", "Connected to nas as andre"));

        org.mockito.ArgumentCaptor<JellyfinSetupService.ConnectRequest> captor =
                org.mockito.ArgumentCaptor.forClass(JellyfinSetupService.ConnectRequest.class);
        verify(jellyfinSetup).connect(captor.capture(), any());
        assertThat(captor.getValue().mode()).isEqualTo(JellyfinSettings.AuthMode.PASSWORD);

        mockMvc.perform(post("/setup/sources/jellyfin")
                        .param("serverUrl", "http://nas:8096")
                        .param("mode", "api-key")
                        .param("userName", "andre")
                        .param("apiKey", "key-1")
                        .param("loginPassword", "household pw 1")
                        .param("loginPasswordConfirmation", "household pw 1"));
        assertThat(lines.all()).containsExactly("Source connected: Jellyfin, from 127.0.0.1",
                "Source connected: Jellyfin, from 127.0.0.1");
        verify(jellyfinSetup, times(2)).connect(captor.capture(), any());
        assertThat(captor.getValue().mode()).isEqualTo(JellyfinSettings.AuthMode.API_KEY);
    }

    @Test
    void aFailureKeepsTheNonSecretFieldsButNeverThePasswordOrKey() throws Exception {
        willThrow(new JellyfinException(ContentSourceException.Kind.UNAUTHORIZED, "Jellyfin rejected the user name or password"))
                .given(jellyfinSetup).connect(any(), any());

        FlashMap flashMap = mockMvc.perform(post("/setup/sources/jellyfin")
                        .param("serverUrl", "http://nas:8096")
                        .param("deviceServerUrl", "http://nas.lan:8096")
                        .param("mode", "password")
                        .param("userName", "andre")
                        .param("password", "pw-secret")
                        .param("apiKey", "key-secret")
                        .param("loginPassword", "household pw 1")
                        .param("loginPasswordConfirmation", "household pw 1"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#jellyfin"))
                .andExpect(flash().attribute("jellyfinError", "Jellyfin rejected the user name or password"))
                .andExpect(flash().attributeExists("jellyfinForm"))
                .andReturn().getFlashMap();

        @SuppressWarnings("unchecked")
        Map<String, String> form = (Map<String, String>) flashMap.get("jellyfinForm");
        assertThat(form).containsEntry("serverUrl", "http://nas:8096")
                .containsEntry("deviceServerUrl", "http://nas.lan:8096")
                .containsEntry("mode", "password")
                .containsEntry("userName", "andre");
        assertThat(form.values()).doesNotContain("pw-secret", "key-secret");
    }

    @Test
    void testAndDisconnectReportTheirOutcome() throws Exception {
        given(jellyfinSetup.check()).willReturn("Connected to nas as andre");

        mockMvc.perform(post("/setup/sources/jellyfin/test"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#jellyfin"))
                .andExpect(flash().attribute("jellyfinMessage", "Connected to nas as andre"));

        willThrow(new JellyfinException(ContentSourceException.Kind.UNREACHABLE, "Could not reach Jellyfin"))
                .given(jellyfinSetup).check();

        mockMvc.perform(post("/setup/sources/jellyfin/test"))
                .andExpect(flash().attribute("jellyfinError", "Could not reach Jellyfin"));

        given(jellyfinSetup.disconnect()).willReturn(true, false);
        for (int click = 0; click < 2; click++) {
            mockMvc.perform(post("/setup/sources/jellyfin/disconnect"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/setup#jellyfin"))
                    .andExpect(flash().attribute("jellyfinMessage", "Jellyfin disconnected"));
        }

        assertThat(lines.all()).containsExactly("Source disconnected: Jellyfin, from 127.0.0.1");
    }

    @Test
    void linksASessionToADevice() throws Exception {
        mockMvc.perform(post("/setup/sources/jellyfin/links")
                        .param("session", "jf-1")
                        .param("device", "shield"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#jellyfin"));

        verify(jellyfinSetup).link("jf-1", "shield");
    }

    @Test
    void onlyADeviceThatRunsAndroidAppsIsOfferedAPlayer() throws Exception {
        var shield = new dev.andre.homecontrol.core.Device("shield", "Shield", dev.andre.homecontrol.core.DeviceKind.ANDROID_TV,
                "10.0.0.5", Map.of("androidtv", Map.of()), java.time.Instant.EPOCH);
        var living = new dev.andre.homecontrol.core.Device("living", "Living Room", dev.andre.homecontrol.core.DeviceKind.WEBOS,
                "10.0.0.6", Map.of("androidtv", Map.of(), "webos", Map.of()), java.time.Instant.EPOCH);
        given(devices.devices()).willReturn(java.util.List.of(shield, living));
        given(devices.capabilities("shield")).willReturn(java.util.Set.of(Capability.REMOTE_KEYS, Capability.ANDROID_APPS));
        // Android TV's module is off for the living room: only webOS declares anything there.
        given(devices.capabilities("living")).willReturn(java.util.Set.of(Capability.REMOTE_KEYS, Capability.APP_LINK));
        given(jellyfinSetup.settings()).willReturn(java.util.Optional.of(new JellyfinSettings(URI.create("http://nas:8096"),
                URI.create("http://nas:8096"), "server", "nas", "10.11.2", "user", "andre",
                JellyfinSettings.AuthMode.PASSWORD, "hc", "F007D354", Map.of())));

        String page = mockMvc.perform(get("/setup")).andReturn().getResponse().getContentAsString();
        String playback = page.substring(page.indexOf("<h3>Device playback</h3>"));
        playback = playback.substring(0, playback.indexOf("</section>") > 0 ? playback.indexOf("</section>") : playback.length());

        assertThat(playback).contains("value=\"shield\"").doesNotContain("value=\"living\"");
    }

    @Test
    void aFailedConnectWithoutFieldsKeepsEmptyOnesAndTheDefaultMode() throws Exception {
        willThrow(new JellyfinException(ContentSourceException.Kind.INVALID_INPUT,
                "Enter the Jellyfin address as http://host:8096 (or https://…)"))
                .given(jellyfinSetup).connect(any(), any());

        FlashMap flashMap = mockMvc.perform(post("/setup/sources/jellyfin"))
                .andExpect(redirectedUrl("/setup#jellyfin"))
                .andReturn().getFlashMap();

        assertThat((Map<String, Object>) flashMap).containsEntry("jellyfinForm", Map.of("serverUrl", "", "deviceServerUrl", "", "mode", "password",
                "userName", ""));
    }

    @Test
    void theJellyfinAppCanBeChosenAgainOnceJellyfinIsConnected() throws Exception {
        given(devices.capabilities("shield")).willReturn(Set.of(Capability.ANDROID_APPS));
        willThrow(new IllegalArgumentException("Connect Jellyfin before choosing a player"))
                .given(jellyfinSetup).choosePlayer("shield", JellyfinSettings.Player.JELLYFIN);
        mockMvc.perform(post("/setup/sources/jellyfin/players").param("device", "shield").param("player", "jellyfin"))
                .andExpect(flash().attribute("jellyfinError", "Connect Jellyfin before choosing a player"));

        org.mockito.Mockito.reset(jellyfinSetup);
        mockMvc.perform(post("/setup/sources/jellyfin/players").param("device", "shield").param("player", "jellyfin"))
                .andExpect(flash().attribute("jellyfinMessage", "Player preference saved"));

        verify(jellyfinSetup).choosePlayer("shield", JellyfinSettings.Player.JELLYFIN);
    }

    @Test
    void aLinkThatCannotBeSavedSaysWhy() throws Exception {
        willThrow(new JellyfinException(ContentSourceException.Kind.INVALID_INPUT, "Jellyfin is not connected"))
                .given(jellyfinSetup).link("jf-1", "shield");

        mockMvc.perform(post("/setup/sources/jellyfin/links").param("session", "jf-1").param("device", "shield"))
                .andExpect(redirectedUrl("/setup#jellyfin"))
                .andExpect(flash().attribute("jellyfinError", "Jellyfin is not connected"));
    }

    /** The token is part of every stream address a device gets, so the choice says what an API key gives away. */
    @Test
    void theSignInChoiceSaysWhatAnApiKeyHandsToDevices() throws Exception {
        assertThat(jellyfinSection()).containsSubsequence("name=\"mode\"", "aria-describedby=\"jellyfin-mode-hint\"",
                        "id=\"jellyfin-mode-hint\"", "Cast devices", "TVs, speakers and VLC", "stream",
                        "administrator rights", "user login", "Jellyfin user name")
                .doesNotContain("Connected with an API key");
    }

    @Test
    void aConnectionWithAnApiKeySaysWhoGetsItAndRecommendsAUserLogin() throws Exception {
        connectedWith(JellyfinSettings.AuthMode.API_KEY);

        assertThat(jellyfinSection()).containsSubsequence("Connected with an API key", "Cast devices",
                "TVs, speakers and VLC", "stream", "administrator rights", "user login", "revoke", "dashboard",
                "Test connection");
    }

    @Test
    void aConnectionWithAUserLoginCarriesNoApiKeyWarning() throws Exception {
        connectedWith(JellyfinSettings.AuthMode.PASSWORD);

        assertThat(jellyfinSection()).contains("Connected to nas").doesNotContain("Connected with an API key");
    }

    private void connectedWith(JellyfinSettings.AuthMode mode) {
        given(jellyfinSetup.settings()).willReturn(java.util.Optional.of(new JellyfinSettings(
                URI.create("http://nas:8096"), URI.create("http://nas:8096"), "server", "nas", "10.11.2", "user", "andre",
                mode, "hc", "F007D354", Map.of())));
    }

    private String jellyfinSection() throws Exception {
        return section(mockMvc.perform(get("/setup")).andReturn().getResponse().getContentAsString(), "jellyfin");
    }
}
