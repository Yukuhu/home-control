package dev.andre.homecontrol.sources.pinned;

import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.core.playback.ServiceLinks;
import dev.andre.homecontrol.storage.StorageException;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PinnedSetupControllerTest extends WebSliceTest {

    @Autowired
    MockMvc mockMvc;

    @BeforeEach
    void defaults() {
        given(devices.devices()).willReturn(List.of());
        given(enrollment.pairable()).willReturn(List.of());
        given(enrollment.addable()).willReturn(List.of());
        given(pins.all()).willReturn(List.of());
    }

    private Pin pin(String id, String title) {
        return new Pin(id, URI.create("https://example.org/" + id), "web", title, "example.org", null,
                ContentKind.VIDEO, null, Instant.parse("2026-09-16T10:00:00Z"));
    }

    private static Pin pin(String id, String url, String service) {
        return new Pin(id, URI.create(url), service, "A title", null, null,
                ContentKind.VIDEO, null, Instant.parse("2026-09-16T10:00:00Z"));
    }

    @Test
    void addingRedirectsWithAMessage() throws Exception {
        given(pins.add("https://example.org/x", "Example")).willReturn(pin("p-aaaaaaaaaaaa", "Example"));

        mockMvc.perform(post("/setup/sources/pinned").param("url", "https://example.org/x").param("title", "Example"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#pinned"))
                .andExpect(flash().attribute("pinnedMessage", "Pinned Example"));

        verify(pins).add("https://example.org/x", "Example");
    }

    @Test
    void errorsBecomeFlashErrors() throws Exception {
        willThrow(new IllegalArgumentException("That link is already pinned")).given(pins).add(any(), any());

        mockMvc.perform(post("/setup/sources/pinned").param("url", "https://example.org/x").param("title", "x"))
                .andExpect(flash().attribute("pinnedError", "That link is already pinned"));
    }

    @Test
    void renameMoveRemove() throws Exception {
        mockMvc.perform(post("/setup/sources/pinned/p-aaaaaaaaaaaa/title").param("title", "New title"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#pinned"))
                .andExpect(flash().attribute("pinnedMessage", "Renamed to New title"));
        verify(pins).rename("p-aaaaaaaaaaaa", "New title");

        mockMvc.perform(post("/setup/sources/pinned/p-aaaaaaaaaaaa/move").param("direction", "down"))
                .andExpect(flash().attribute("pinnedMessage", "Order saved"));
        verify(pins).move("p-aaaaaaaaaaaa", false);

        mockMvc.perform(post("/setup/sources/pinned/p-aaaaaaaaaaaa/move").param("direction", "sideways"))
                .andExpect(flash().attribute("pinnedError", "Choose up or down"));
        verify(pins, never()).move("p-aaaaaaaaaaaa", true);

        given(pins.find("p-aaaaaaaaaaaa")).willReturn(Optional.of(pin("p-aaaaaaaaaaaa", "New title")));
        mockMvc.perform(post("/setup/sources/pinned/p-aaaaaaaaaaaa/remove"))
                .andExpect(flash().attribute("pinnedMessage", "Removed New title"));
        verify(pins).remove("p-aaaaaaaaaaaa");

        given(pins.find("p-000000000000")).willReturn(Optional.empty());
        mockMvc.perform(post("/setup/sources/pinned/p-000000000000/remove"))
                .andExpect(flash().attribute("pinnedError", "No pinned link p-000000000000"));
    }

    @Test
    void storageFailuresBecomeFlashErrors() throws Exception {
        willThrow(new StorageException("disk full", null)).given(pins).add(any(), any());

        mockMvc.perform(post("/setup/sources/pinned").param("url", "https://example.org/x").param("title", "x"))
                .andExpect(flash().attribute("pinnedError", "Could not save pinned links: disk full"));
    }

    @Test
    void theSetupPageListsPins() throws Exception {
        given(pins.all()).willReturn(List.of(pin("p-aaaaaaaaaaaa", "A title"), pin("p-bbbbbbbbbbbb", "B title")));

        String page = mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(section(page, "pinned")).contains("A title", "B title", "https://example.org/p-aaaaaaaaaaaa",
                "action=\"/setup/sources/pinned/p-aaaaaaaaaaaa/move\"",
                "data-confirm=\"Remove A title from your pinned links?\"", "name=\"url\"", "type=\"url\"",
                "aria-label=\"Move up: B title\">Move up<", "aria-label=\"Move down: A title\">Move down<",
                "aria-label=\"Remove: A title\">Remove<");

        given(pins.all()).willReturn(List.of());
        mockMvc.perform(get("/setup"))
                .andExpect(content().string(containsString("No pinned links yet.")));
    }

    /** A link to a media server carries its key in the query, or a password in front of the host. */
    @Test
    void theSetupPageNamesAWebLinkWithoutItsQueryAndUserInfo() throws Exception {
        given(pins.all()).willReturn(List.of(
                pin("p-aaaaaaaaaaaa", "https://andre:hunter2@nas.example/song.mp3?api_key=s3cret", ServiceLinks.WEB),
                pin("p-bbbbbbbbbbbb", "https://www.youtube.com/watch?v=aqz-KE-bpKQ", ServiceLinks.YOUTUBE)));

        String page = mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(section(page, "pinned")).as("a service's link names its title in the query")
                .contains("<code>https://nas.example/song.mp3?…</code>",
                        "<code>https://www.youtube.com/watch?v=aqz-KE-bpKQ</code>");
        assertThat(page).doesNotContain("s3cret", "hunter2");
    }

    @Test
    void theSetupPageSaysWhenThePinsFileIsDamaged() throws Exception {
        String problem = "Could not read pinned shortcuts in /data/pinned.json; fix or delete it";
        given(pins.all()).willReturn(List.of());
        given(pins.problem()).willReturn(Optional.of(problem));

        String page = mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(section(page, "pinned")).contains(problem).doesNotContain("No pinned links yet.");
    }

    /** One module's section failing leaves only that section out of the setup page, not the page. */
    @Test
    void aSectionThatFailsLeavesTheRestOfTheSetupPage() throws Exception {
        given(pins.all()).willThrow(new IllegalStateException("a bug in the pinned links"));

        String page = mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(page).doesNotContain("id=\"pinned\"").contains("id=\"account\"");
    }

    @Test
    void renameMoveAndRemoveReportRefusalsAndStorageFailures() throws Exception {
        willThrow(new IllegalArgumentException("A title needs 1 to 80 characters")).given(pins).rename("p-aaaaaaaaaaaa", "");
        willThrow(new IllegalArgumentException("No pinned link p-000000000000")).given(pins).move("p-000000000000", true);
        willThrow(new StorageException("disk full", null)).given(pins).rename("p-aaaaaaaaaaaa", "New title");
        willThrow(new StorageException("disk full", null)).given(pins).move("p-aaaaaaaaaaaa", true);
        given(pins.find("p-aaaaaaaaaaaa")).willReturn(Optional.of(pin("p-aaaaaaaaaaaa", "A title")));
        willThrow(new StorageException("disk full", null)).given(pins).remove("p-aaaaaaaaaaaa");

        mockMvc.perform(post("/setup/sources/pinned/p-aaaaaaaaaaaa/title").param("title", ""))
                .andExpect(redirectedUrl("/setup#pinned"))
                .andExpect(flash().attribute("pinnedError", "A title needs 1 to 80 characters"));
        mockMvc.perform(post("/setup/sources/pinned/p-000000000000/move").param("direction", "up"))
                .andExpect(flash().attribute("pinnedError", "No pinned link p-000000000000"));
        mockMvc.perform(post("/setup/sources/pinned/p-aaaaaaaaaaaa/title").param("title", "New title"))
                .andExpect(flash().attribute("pinnedError", "Could not save pinned links: disk full"));
        mockMvc.perform(post("/setup/sources/pinned/p-aaaaaaaaaaaa/move").param("direction", "up"))
                .andExpect(flash().attribute("pinnedError", "Could not save pinned links: disk full"));
        mockMvc.perform(post("/setup/sources/pinned/p-aaaaaaaaaaaa/remove"))
                .andExpect(redirectedUrl("/setup#pinned"))
                .andExpect(flash().attribute("pinnedError", "Could not save pinned links: disk full"));
    }
}
