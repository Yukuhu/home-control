package dev.andre.homecontrol.web;

import dev.andre.homecontrol.content.SearchOutcome;
import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.playback.ContentItem;
import dev.andre.homecontrol.core.playback.ContentKind;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;
import java.util.Optional;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SearchControllerTest extends WebSliceTest {

    @Autowired
    MockMvc mockMvc;

    private static ContentSource sourceStub(String id, String name) {
        ContentSource source = mock(ContentSource.class);
        given(source.id()).willReturn(id);
        given(source.displayName()).willReturn(name);
        return source;
    }

    private static ContentItem item(String id, String sourceId, String title) {
        return new ContentItem(id, sourceId, ContentKind.MOVIE, title, null, null, List.of());
    }

    @Test
    void blankQueryRendersNothing() throws Exception {
        // Truly empty, not just blank: #search-results must be CSS :empty for the dashboard's
        // "hide the rails while search results are showing" rule to let them back through once
        // the query is cleared (see fragments/search.html's th:if on the fragment's own root).
        mockMvc.perform(get("/search/results"))
                .andExpect(status().isOk())
                .andExpect(content().string(emptyString()));

        verify(search, never()).asYouTypeSources();
    }

    @Test
    void oneCharacterAsksForMore() throws Exception {
        mockMvc.perform(get("/search/results").param("q", "b"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Type at least 2 characters")));

        verify(search, never()).asYouTypeSources();
    }

    @Test
    void tooLongIsExplained() throws Exception {
        mockMvc.perform(get("/search/results").param("q", "a".repeat(101)))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Search for 2 to 100 characters")));

        verify(search, never()).asYouTypeSources();
    }

    @Test
    void answersAtOnceWithASectionPerSourceThatLoadsItself() throws Exception {
        ContentSource jellyfin = sourceStub("jellyfin", "Jellyfin");
        ContentSource tmdb = sourceStub("tmdb", "TMDB");
        given(search.asYouTypeSources()).willReturn(List.of(jellyfin, tmdb));

        mockMvc.perform(get("/search/results").param("q", "dune night"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-source=\"jellyfin\"")))
                .andExpect(content().string(containsString("hx-get=\"/search/results/jellyfin?q=dune%20night\"")))
                .andExpect(content().string(containsString("hx-get=\"/search/results/tmdb?q=dune%20night\"")))
                .andExpect(content().string(containsString("hx-trigger=\"load\" hx-swap=\"outerHTML\"")))
                .andExpect(content().string(containsString("aria-busy=\"true\"")))
                .andExpect(content().string(containsString("<h2>TMDB</h2>")));

        verify(search, never()).searchAsYouType(any(), any(), anyInt());
    }

    @Test
    void aSourceSectionShowsThatSourcesHits() throws Exception {
        ContentSource jellyfin = sourceStub("jellyfin", "Jellyfin");
        SearchOutcome outcome = new SearchOutcome("bunny",
                List.of(new SearchOutcome.Hits(jellyfin, List.of(item("item-1", "jellyfin", "Big Buck Bunny")))),
                List.of());
        given(search.searchAsYouType("jellyfin", "bunny", 20)).willReturn(outcome);

        mockMvc.perform(get("/search/results/jellyfin").param("q", "bunny"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("class=\"rail search-hits\"")))
                .andExpect(content().string(containsString("data-source=\"jellyfin\"")))
                .andExpect(content().string(containsString("<h2>Jellyfin</h2>")))
                .andExpect(content().string(containsString("class=\"tile\"")))
                .andExpect(content().string(containsString("data-item=\"item-1\"")))
                .andExpect(content().string(not(containsString("hidden=\"hidden\""))))
                .andExpect(content().string(not(containsString("aria-busy"))))
                .andExpect(content().string(not(containsString("playables"))));
    }

    @Test
    void aSourceThatFailsSaysSoInItsOwnSection() throws Exception {
        ContentSource tmdb = sourceStub("tmdb", "TMDB");
        SearchOutcome outcome = new SearchOutcome("bunny", List.of(),
                List.of(new SearchOutcome.Failure(tmdb, "TMDB did not answer in time")));
        given(search.searchAsYouType("tmdb", "bunny", 20)).willReturn(outcome);

        mockMvc.perform(get("/search/results/tmdb").param("q", "bunny"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-source=\"tmdb\"")))
                .andExpect(content().string(containsString("class=\"rail-error\" role=\"alert\"")))
                .andExpect(content().string(containsString("TMDB did not answer in time")))
                .andExpect(content().string(not(containsString("hidden=\"hidden\""))));
    }

    @Test
    void aSourceThatFoundNothingHidesItsSection() throws Exception {
        ContentSource jellyfin = sourceStub("jellyfin", "Jellyfin");
        given(search.searchAsYouType("jellyfin", "zzz", 20))
                .willReturn(new SearchOutcome("zzz", List.of(new SearchOutcome.Hits(jellyfin, List.of())), List.of()));

        mockMvc.perform(get("/search/results/jellyfin").param("q", "zzz"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("data-source=\"jellyfin\" hidden=\"hidden\"")))
                .andExpect(content().string(not(containsString("class=\"tile\""))));
    }

    @Test
    void aSourceSectionRefusesWhatTheSearchBoxMayNotAsk() throws Exception {
        given(search.searchAsYouType("youtube", "star", 20))
                .willThrow(new IllegalArgumentException("No searchable source youtube"));

        mockMvc.perform(get("/search/results/youtube").param("q", "star"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("class=\"rail-error\" role=\"alert\"")))
                .andExpect(content().string(containsString("No searchable source youtube")));

        // A GET must not be able to spend an on-demand source's quota: only the POST runs one.
        verify(search, never()).searchOnDemand(any(), any(), anyInt());
    }

    @Test
    void aSourceSectionWithoutAProperQuerySearchesNothing() throws Exception {
        mockMvc.perform(get("/search/results/jellyfin").param("q", "b"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("hidden=\"hidden\"")));
        mockMvc.perform(get("/search/results/jellyfin"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("hidden=\"hidden\"")));

        verify(search, never()).searchAsYouType(any(), any(), anyInt());
    }

    @Test
    void saysNothingWasFoundOnceEverySectionIsEmpty() throws Exception {
        ContentSource jellyfin = sourceStub("jellyfin", "Jellyfin");
        given(search.asYouTypeSources()).willReturn(List.of(jellyfin));

        // Shown by app.css only while no section is loading, failed or found something.
        mockMvc.perform(get("/search/results").param("q", "<b>"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("class=\"hint search-nothing\"")))
                .andExpect(content().string(containsString("Nothing found for")))
                .andExpect(content().string(containsString("&lt;b&gt;")));
    }

    @Test
    void trimsTheQuery() throws Exception {
        ContentSource jellyfin = sourceStub("jellyfin", "Jellyfin");
        given(search.asYouTypeSources()).willReturn(List.of(jellyfin));
        given(search.searchAsYouType("jellyfin", "bunny", 20)).willReturn(new SearchOutcome("bunny", List.of(), List.of()));

        mockMvc.perform(get("/search/results").param("q", "  bunny "))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("hx-get=\"/search/results/jellyfin?q=bunny\"")));
        mockMvc.perform(get("/search/results/jellyfin").param("q", "  bunny "))
                .andExpect(status().isOk());

        verify(search).searchAsYouType("jellyfin", "bunny", 20);
    }

    @Test
    void offersOnDemandSourcesAfterResults() throws Exception {
        ContentSource jellyfin = sourceStub("jellyfin", "Jellyfin");
        given(search.asYouTypeSources()).willReturn(List.of(jellyfin));
        ContentSource youtube = sourceStub("youtube", "YouTube");
        given(youtube.searchNote()).willReturn(Optional.of("19 of 20 YouTube searches left today"));
        given(search.onDemandSources()).willReturn(List.of(youtube));

        mockMvc.perform(get("/search/results").param("q", "star"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("hx-post=\"/search/results/youtube?q=star\"")))
                .andExpect(content().string(containsString("Search YouTube")))
                .andExpect(content().string(containsString("19 of 20 YouTube searches left today")));
    }

    @Test
    void onDemandSourcesAlsoWithoutOtherSources() throws Exception {
        given(search.asYouTypeSources()).willReturn(List.of());
        ContentSource youtube = sourceStub("youtube", "YouTube");
        given(search.onDemandSources()).willReturn(List.of(youtube));

        mockMvc.perform(get("/search/results").param("q", "star"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Nothing found for")))
                .andExpect(content().string(containsString("Search YouTube")))
                // YouTube may take half a minute: "Searching…" shows meanwhile.
                .andExpect(content().string(containsString("hx-indicator=\".search-pending\"")))
                .andExpect(content().string(not(containsString("hx-get"))));
    }

    @Test
    void noButtonForShortQueries() throws Exception {
        mockMvc.perform(get("/search/results").param("q", "s"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Type at least 2 characters")));

        verify(search, never()).onDemandSources();
    }

    @Test
    void sourceResultsFragment() throws Exception {
        ContentSource youtube = sourceStub("youtube", "YouTube");
        SearchOutcome outcome = new SearchOutcome("star",
                List.of(new SearchOutcome.Hits(youtube, List.of(item("item-1", "youtube", "Star video")))), List.of());
        given(search.searchOnDemand("youtube", "star", 20)).willReturn(outcome);

        mockMvc.perform(post("/search/results/youtube").param("q", "star"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("class=\"rail search-hits\"")))
                .andExpect(content().string(containsString("data-item=\"item-1\"")));

        SearchOutcome failed = new SearchOutcome("star", List.of(),
                List.of(new SearchOutcome.Failure(youtube, "YouTube search failed")));
        given(search.searchOnDemand("youtube", "star", 20)).willReturn(failed);
        mockMvc.perform(post("/search/results/youtube").param("q", "star"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("class=\"rail-error\"")))
                .andExpect(content().string(containsString("YouTube search failed")));

        given(search.searchOnDemand("nope", "star", 20)).willThrow(new IllegalArgumentException("No searchable source nope"));
        mockMvc.perform(post("/search/results/nope").param("q", "star"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("No searchable source nope")));

        mockMvc.perform(post("/search/results/youtube").param("q", "s"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Type at least 2 characters")));
        verify(search, never()).searchOnDemand("youtube", "s", 20);
    }
}
