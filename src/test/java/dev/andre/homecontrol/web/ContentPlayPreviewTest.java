package dev.andre.homecontrol.web;

import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.UnsupportedActionException;
import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.Route;
import dev.andre.homecontrol.playback.PlayAttempt;
import dev.andre.homecontrol.playback.PlaybackPreview;
import dev.andre.homecontrol.sources.jellyfin.JellyfinRoute;
import dev.andre.homecontrol.sources.workflows.WorkflowCastRef;
import dev.andre.homecontrol.sources.workflows.WorkflowCastRoute;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ContentPlayPreviewTest extends WebSliceTest {

    private static final String ITEM_ID = "3f2a9c1e7b6d4e5f8a9b0c1d2e3f4a5b";

    @Autowired
    MockMvc mockMvc;

    private final ContentSource jellyfin = mock(ContentSource.class);
    private final Device living = new Device("living", "Living Room", DeviceKind.ANDROID_TV, "10.0.0.5",
            Map.of("androidtv", Map.of()), Instant.now());
    private final ContentItem theItem = new ContentItem(ITEM_ID, "jellyfin", ContentKind.EPISODE,
            "Northern Lights", null, null, List.of());

    private void known() {
        given(devices.device("living")).willReturn(Optional.of(living));
        given(sources.find("jellyfin")).willReturn(Optional.of(jellyfin));
        given(jellyfin.item(ITEM_ID)).willReturn(Optional.of(theItem));
    }

    @Test
    void previewIsJsonWithTheRouteAndItsAlternatives() throws Exception {
        known();
        Route.OpenAppLink appLink = new Route.OpenAppLink(java.net.URI.create("https://www.youtube.com/watch?v=abc"), "youtube");
        Route.Cast cast = new Route.Cast("CC1AD845", Map.of());
        given(playback.preview(theItem, "living", false)).willReturn(new PlaybackPreview(living, List.of(appLink, cast), null));

        mockMvc.perform(get("/devices/living/route-preview").param("source", "jellyfin").param("item", ITEM_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deviceName").value("Living Room"))
                .andExpect(jsonPath("$.playable").value(true))
                .andExpect(jsonPath("$.route.key").value("app-link"))
                .andExpect(jsonPath("$.route.description").value("Open in the YouTube app"))
                .andExpect(jsonPath("$.route.optimistic").value(true))
                .andExpect(jsonPath("$.alternatives[0].key").value("cast:CC1AD845"))
                .andExpect(jsonPath("$.plays").doesNotExist())
                .andExpect(jsonPath("$.reason").doesNotExist());
        verify(playback, never()).attempt(any(), any(), any(), anyBoolean());
    }

    @Test
    void thePreviewNamesTheEpisodeATvSeriesPlays() throws Exception {
        known();
        Route.OpenAppLink appLink = new Route.OpenAppLink(java.net.URI.create("https://www.youtube.com/watch?v=abc"), "youtube");
        given(playback.preview(theItem, "living", false))
                .willReturn(new PlaybackPreview(living, List.of(appLink), null, "S2:E5 · The Long Night"));

        mockMvc.perform(get("/devices/living/route-preview").param("source", "jellyfin").param("item", ITEM_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.plays").value("S2:E5 · The Long Night"))
                .andExpect(jsonPath("$.route.description").value("Open in the YouTube app"));
    }

    /** The sheet offers to start over exactly when Play would go on from somewhere. */
    @Test
    void thePreviewSaysWhetherThePlayResumes() throws Exception {
        known();
        given(playback.preview(theItem, "living", false)).willReturn(
                new PlaybackPreview(living, List.of(new JellyfinRoute.App(ITEM_ID, 600)), null));
        given(playback.preview(theItem, "living", true)).willReturn(
                new PlaybackPreview(living, List.of(new JellyfinRoute.App(ITEM_ID, 0)), null));

        mockMvc.perform(get("/devices/living/route-preview").param("source", "jellyfin").param("item", ITEM_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resumes").value(true))
                .andExpect(jsonPath("$.route.key").value("jellyfin-app"));
        mockMvc.perform(get("/devices/living/route-preview").param("source", "jellyfin").param("item", ITEM_ID)
                        .param("from", "start"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resumes").value(false))
                .andExpect(jsonPath("$.route.key").value("jellyfin-app"));
    }

    @Test
    void anAttemptFromTheStartKeepsThatChoiceWhenARouteIsSkipped() throws Exception {
        known();
        given(playback.attempt(theItem, "living", Set.of("jellyfin-app"), true)).willReturn(
                new PlayAttempt.Played(living, new Route.CastMessage(
                        new Action.CastMessage("F007D354", "urn:x-cast:com.connectsdk", Map.of()),
                        "the Jellyfin receiver"), List.of()));

        mockMvc.perform(post("/devices/living/play-attempt").param("source", "jellyfin").param("item", ITEM_ID)
                        .param("skip", "jellyfin-app").param("from", "start"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Cast with the Jellyfin receiver"));
    }

    /** A play whose start is not understood fails, instead of starting somewhere the household did not ask for. */
    @Test
    void anythingElseThanTheStartIsRefused() throws Exception {
        known();

        mockMvc.perform(get("/devices/living/route-preview").param("source", "jellyfin").param("item", ITEM_ID)
                        .param("from", "middle"))
                .andExpect(status().isBadRequest())
                .andExpect(content().string("A play can only be told to go from the start"));
        mockMvc.perform(post("/devices/living/play-attempt").param("source", "jellyfin").param("item", ITEM_ID)
                        .param("from", "middle"))
                .andExpect(status().isBadRequest());
        verify(playback, never()).attempt(any(), any(), any(), anyBoolean());
    }

    @Test
    void workflowPreviewExposesOnlySafeRouteMetadata() throws Exception {
        var workflow = mock(ContentSource.class);
        var item = new ContentItem("w-0123456789ab", "workflows", ContentKind.VIDEO,
                "News", null, null, List.of(new WorkflowCastRef("w-0123456789ab", 1, "single")));
        given(devices.device("living")).willReturn(Optional.of(living));
        given(sources.find("workflows")).willReturn(Optional.of(workflow));
        given(workflow.item(item.id())).willReturn(Optional.of(item));
        given(playback.preview(item, "living", false)).willReturn(new PlaybackPreview(living,
                List.of(new WorkflowCastRoute("w-0123456789ab", 1, "single")), null));
        mockMvc.perform(get("/devices/living/route-preview").param("source", "workflows").param("item", item.id()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.route.key").value("workflow-cast"))
                .andExpect(jsonPath("$.route.description").value("Cast with the Default Media Receiver"))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("http"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("token"))))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("w-0123456789ab"))));
        verify(playback, never()).attempt(any(), any(), any(), anyBoolean());
    }

    @Test
    void anUnroutablePreviewIsStill200() throws Exception {
        known();
        given(playback.preview(theItem, "living", false)).willReturn(new PlaybackPreview(living, List.of(), "x"));

        mockMvc.perform(get("/devices/living/route-preview").param("source", "jellyfin").param("item", ITEM_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.playable").value(false))
                .andExpect(jsonPath("$.route").doesNotExist())
                .andExpect(jsonPath("$.reason").value("x"));
    }

    @Test
    void previewUnknownsAre404() throws Exception {
        given(devices.device("ghost")).willReturn(Optional.empty());

        mockMvc.perform(get("/devices/ghost/route-preview").param("source", "nope").param("item", "x"))
                .andExpect(status().isNotFound())
                .andExpect(content().string("No device with id ghost"));

        given(devices.device("living")).willReturn(Optional.of(living));
        given(sources.find("nope")).willReturn(Optional.empty());

        mockMvc.perform(get("/devices/living/route-preview").param("source", "nope").param("item", "x"))
                .andExpect(status().isNotFound())
                .andExpect(content().string("No content source nope"));

        given(sources.find("jellyfin")).willReturn(Optional.of(jellyfin));
        given(jellyfin.item("missing")).willReturn(Optional.empty());

        mockMvc.perform(get("/devices/living/route-preview").param("source", "jellyfin").param("item", "missing"))
                .andExpect(status().isNotFound())
                .andExpect(content().string("No such item"));
    }

    @Test
    void aSuccessfulAttemptIs200() throws Exception {
        known();
        Route.OpenAppLink appLink = new Route.OpenAppLink(java.net.URI.create("https://www.youtube.com/watch?v=abc"), "youtube");
        given(playback.attempt(theItem, "living", Set.of(), false)).willReturn(new PlayAttempt.Played(living, appLink, List.of()));

        mockMvc.perform(post("/devices/living/play-attempt").param("source", "jellyfin").param("item", ITEM_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.played").value(true))
                .andExpect(jsonPath("$.next").doesNotExist())
                .andExpect(jsonPath("$.message").value("Open in the YouTube app"));
    }

    @Test
    void aFailedAttemptNamesTheFailedRouteAndTheNextOne() throws Exception {
        known();
        Route.OpenAppLink appLink = new Route.OpenAppLink(java.net.URI.create("https://www.youtube.com/watch?v=abc"), "youtube");
        Route.Cast cast = new Route.Cast("CC1AD845", Map.of());
        given(playback.attempt(theItem, "living", Set.of(), false)).willReturn(
                new PlayAttempt.Failed(living, appLink, List.of(cast), new ActionFailedException("Living Room refused")));

        mockMvc.perform(post("/devices/living/play-attempt").param("source", "jellyfin").param("item", ITEM_ID))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.route.key").value("app-link"))
                .andExpect(jsonPath("$.next.description").value("Cast with the Default Media Receiver"))
                .andExpect(jsonPath("$.message").value("Living Room refused"));
    }

    @Test
    void failureStatusFollowsTheCause() throws Exception {
        known();
        Route.OpenAppLink appLink = new Route.OpenAppLink(java.net.URI.create("https://www.youtube.com/watch?v=abc"), "youtube");
        given(playback.attempt(theItem, "living", Set.of(), false))
                .willReturn(new PlayAttempt.Failed(living, appLink, List.of(), new DeviceOfflineException("offline")));

        mockMvc.perform(post("/devices/living/play-attempt").param("source", "jellyfin").param("item", ITEM_ID))
                .andExpect(status().isConflict());

        given(playback.attempt(theItem, "living", Set.of(), false))
                .willReturn(new PlayAttempt.Failed(living, appLink, List.of(), new UnsupportedActionException("unsupported")));

        mockMvc.perform(post("/devices/living/play-attempt").param("source", "jellyfin").param("item", ITEM_ID))
                .andExpect(status().isUnprocessableContent());
    }

    @Test
    void skipIsPassedThroughAndValidated() throws Exception {
        known();
        Route.OpenAppLink appLink = new Route.OpenAppLink(java.net.URI.create("https://www.youtube.com/watch?v=abc"), "youtube");
        given(playback.attempt(theItem, "living", Set.of("app-link", "cast:CC1AD845"), false))
                .willReturn(new PlayAttempt.Played(living, appLink, List.of()));

        mockMvc.perform(post("/devices/living/play-attempt").param("source", "jellyfin").param("item", ITEM_ID)
                        .param("skip", "app-link", "cast:CC1AD845"))
                .andExpect(status().isOk());
        verify(playback).attempt(theItem, "living", Set.of("app-link", "cast:CC1AD845"), false);

        String[] nine = {"a", "b", "c", "d", "e", "f", "g", "h", "i"};
        mockMvc.perform(post("/devices/living/play-attempt").param("source", "jellyfin").param("item", ITEM_ID)
                        .param("skip", nine))
                .andExpect(status().isBadRequest());

        String tooLong = "x".repeat(65);
        mockMvc.perform(post("/devices/living/play-attempt").param("source", "jellyfin").param("item", ITEM_ID)
                        .param("skip", tooLong))
                .andExpect(status().isBadRequest());
    }

    @Test
    void unroutableAttemptIs422WithAMessage() throws Exception {
        known();
        given(playback.attempt(theItem, "living", Set.of("app-link"), false))
                .willReturn(new PlayAttempt.Unroutable(living, "no other way to play this"));

        mockMvc.perform(post("/devices/living/play-attempt").param("source", "jellyfin").param("item", ITEM_ID)
                        .param("skip", "app-link"))
                .andExpect(status().isUnprocessableContent())
                .andExpect(jsonPath("$.message").value("Living Room: no other way to play this"));
    }

    @Test
    void noSecretReachesTheBrowser() throws Exception {
        known();
        Route.CastMessage message = new Route.CastMessage(
                new Action.CastMessage("F007D354", "urn:x-cast:com.connectsdk", Map.of("accessToken", "tok-123")),
                "the Jellyfin receiver");
        given(playback.preview(theItem, "living", false)).willReturn(new PlaybackPreview(living, List.of(message), null));

        String body = mockMvc.perform(get("/devices/living/route-preview").param("source", "jellyfin").param("item", ITEM_ID))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        org.assertj.core.api.Assertions.assertThat(body).doesNotContain("tok-123").doesNotContain("urn:x-cast");
    }

    @Test
    void thePlainTextEndpointsAreUnchanged() throws Exception {
        known();
        given(playback.plan(theItem, "living")).willReturn(new Route.OpenAppLink(
                java.net.URI.create("https://www.youtube.com/watch?v=abc"), "youtube"));

        mockMvc.perform(get("/devices/living/route").param("source", "jellyfin").param("item", ITEM_ID))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/plain"))
                .andExpect(content().string("Open in the YouTube app"));
    }
}
