package dev.andre.homecontrol.web;

import dev.andre.homecontrol.core.content.ContentSource;
import dev.andre.homecontrol.core.content.RailDescriptor;
import dev.andre.homecontrol.core.content.SourcePreferences;
import dev.andre.homecontrol.storage.StorageException;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.times;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SourcesSetupControllerTest extends WebSliceTest {

    static final RailDescriptor RESUME = new RailDescriptor("jellyfin", "resume", "Continue watching");
    static final RailDescriptor NEXT_UP = new RailDescriptor("jellyfin", "next-up", "Next up");
    static final RailDescriptor LATEST = new RailDescriptor("jellyfin", "latest", "Latest in library");

    @Autowired
    MockMvc mockMvc;

    @Autowired
    RequestMappingHandlerMapping handlerMapping;

    final ContentSource jellyfin = mock(ContentSource.class);

    @BeforeEach
    void defaults() {
        given(devices.devices()).willReturn(List.of());
        given(enrollment.pairable()).willReturn(List.of());
        given(enrollment.addable()).willReturn(List.of());

        given(jellyfin.id()).willReturn("jellyfin");
        given(jellyfin.displayName()).willReturn("Jellyfin");
        given(jellyfin.available()).willReturn(true);
        given(jellyfin.searchable()).willReturn(true);
        given(sources.all()).willReturn(List.of(jellyfin));
        given(sources.find("jellyfin")).willReturn(Optional.of(jellyfin));
        given(sources.find("nope")).willReturn(Optional.empty());

        given(railPreferences.allRailsInOrder(List.of(jellyfin))).willReturn(List.of(RESUME, NEXT_UP, LATEST));
        given(railPreferences.defaultRefreshInterval(jellyfin)).willReturn(Duration.ofMinutes(5));

        given(sourcePreferences.current()).willReturn(SourcePreferences.defaults("de-DE", "DE"));
        // Real validate-by-construction behaviour, so an invalid change really throws.
        given(sourcePreferences.update(any())).willAnswer(invocation -> {
            UnaryOperator<SourcePreferences> change = invocation.getArgument(0);
            return change.apply(sourcePreferences.current());
        });
    }

    @SuppressWarnings("unchecked")
    private ArgumentCaptor<UnaryOperator<SourcePreferences>> captor() {
        return ArgumentCaptor.forClass(UnaryOperator.class);
    }

    @Test
    void theSetupPageListsSourcesRailsAndLocale() throws Exception {
        mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("id=\"sources\"")))
                .andExpect(content().string(containsString("<strong>Jellyfin</strong>")))
                .andExpect(content().string(containsString("Continue watching")))
                .andExpect(content().string(containsString("Next up")))
                .andExpect(content().string(containsString("Latest in library")))
                .andExpect(content().string(containsString("Move up")))
                .andExpect(content().string(containsString(">Hide</button>")))
                .andExpect(content().string(containsString("placeholder=\"5\"")))
                .andExpect(content().string(containsString("name=\"locale\"")))
                .andExpect(content().string(containsString("value=\"de-DE\"")))
                .andExpect(content().string(containsString("value=\"netflix\"")));
    }

    /** Every row of the list has the same three buttons, and a screen reader may list buttons without their rows. */
    @Test
    void theButtonsOfARowNameTheRowTheyChange() throws Exception {
        String page = mockMvc.perform(get("/setup")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(section(page, "sources")).contains(
                "aria-label=\"Move up: Next up · Jellyfin\">Move up<",
                "aria-label=\"Move down: Next up · Jellyfin\">Move down<",
                "aria-label=\"Hide: Next up · Jellyfin\">Hide<");
    }

    @Test
    void preferencesThatCannotBeReadAreShownInTheirSectionAndTheRestOfSetupOpens() throws Exception {
        given(sourcePreferences.current()).willThrow(
                new StorageException("Could not read source settings in /data/sources.json; fix or delete it", null));

        String page = mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        String sources = section(page, "sources");
        assertThat(sources)
                .contains("Could not read source settings in /data/sources.json; fix or delete it")
                .doesNotContain("<form", "Jellyfin");
        assertThat(page).contains("id=\"devices\"");
    }

    @Test
    void togglingASourceUpdatesPreferences() throws Exception {
        ArgumentCaptor<UnaryOperator<SourcePreferences>> captor = captor();

        mockMvc.perform(post("/setup/sources/preferences/jellyfin/enabled").param("enabled", "false"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#sources"))
                .andExpect(flash().attribute("sourcesMessage", "Jellyfin is hidden from the dashboard and search"));

        verify(sourcePreferences).update(captor.capture());
        assertThat(captor.getValue().apply(SourcePreferences.defaults("de-DE", "DE")).disabledSources())
                .containsExactly("jellyfin");
    }

    @Test
    void anUnknownSourceIsRejected() throws Exception {
        mockMvc.perform(post("/setup/sources/preferences/nope/enabled").param("enabled", "true"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#sources"))
                .andExpect(flash().attribute("sourcesError", "No content source nope"));

        verify(sourcePreferences, never()).update(any());
    }

    @Test
    void setsAndClearsTheInterval() throws Exception {
        ArgumentCaptor<UnaryOperator<SourcePreferences>> captor = captor();

        mockMvc.perform(post("/setup/sources/preferences/jellyfin/interval").param("minutes", "10"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#sources"))
                .andExpect(flash().attribute("sourcesMessage", "Jellyfin refreshes every 10 minutes"));
        verify(sourcePreferences).update(captor.capture());
        assertThat(captor.getValue().apply(SourcePreferences.defaults("de-DE", "DE")).refreshMinutes())
                .containsEntry("jellyfin", 10);

        mockMvc.perform(post("/setup/sources/preferences/jellyfin/interval").param("minutes", ""))
                .andExpect(flash().attribute("sourcesMessage", "Jellyfin uses its default refresh interval"));
        verify(sourcePreferences, times(2)).update(captor.capture());
        SourcePreferences withStoredInterval = SourcePreferences.defaults("de-DE", "DE").withRefreshMinutes("jellyfin", 10);
        assertThat(captor.getValue().apply(withStoredInterval).refreshMinutes()).isEmpty();

        mockMvc.perform(post("/setup/sources/preferences/jellyfin/interval").param("minutes", "abc"))
                .andExpect(flash().attribute("sourcesError", "Refresh every 1 to 1440 minutes"));
        verify(sourcePreferences, times(2)).update(any());
    }

    @Test
    void movesARail() throws Exception {
        mockMvc.perform(post("/setup/sources/preferences/rails/move")
                        .param("rail", "jellyfin/next-up").param("direction", "up"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#sources"))
                .andExpect(flash().attribute("sourcesMessage", "Rail order saved"));
        verify(railPreferences).moveRail(List.of(jellyfin), "jellyfin/next-up", true);

        mockMvc.perform(post("/setup/sources/preferences/rails/move")
                        .param("rail", "jellyfin/latest").param("direction", "down"))
                .andExpect(flash().attribute("sourcesMessage", "Rail order saved"));
        verify(railPreferences).moveRail(List.of(jellyfin), "jellyfin/latest", false);

        mockMvc.perform(post("/setup/sources/preferences/rails/move")
                        .param("rail", "jellyfin/next-up").param("direction", "sideways"))
                .andExpect(flash().attribute("sourcesError", "Choose up or down"));
        verify(railPreferences, times(2)).moveRail(any(), any(), anyBoolean());
    }

    @Test
    void hidesAndShowsARail() throws Exception {
        ArgumentCaptor<UnaryOperator<SourcePreferences>> captor = captor();

        mockMvc.perform(post("/setup/sources/preferences/rails/visibility")
                        .param("rail", "jellyfin/resume").param("visible", "false"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#sources"))
                .andExpect(flash().attribute("sourcesMessage", "Continue watching is hidden"));
        verify(sourcePreferences).update(captor.capture());
        assertThat(captor.getValue().apply(SourcePreferences.defaults("de-DE", "DE")).hiddenRails())
                .containsExactly("jellyfin/resume");

        mockMvc.perform(post("/setup/sources/preferences/rails/visibility")
                        .param("rail", "unknown/rail").param("visible", "true"))
                .andExpect(flash().attribute("sourcesError", "No rail unknown/rail"));
    }

    @Test
    void showingASourceAgainSaysSo() throws Exception {
        mockMvc.perform(post("/setup/sources/preferences/jellyfin/enabled").param("enabled", "true"))
                .andExpect(redirectedUrl("/setup#sources"))
                .andExpect(flash().attribute("sourcesMessage", "Jellyfin is shown on the dashboard"));
    }

    @Test
    void anIntervalForAnUnknownSourceIsRejected() throws Exception {
        mockMvc.perform(post("/setup/sources/preferences/nope/interval").param("minutes", "10"))
                .andExpect(redirectedUrl("/setup#sources"))
                .andExpect(flash().attribute("sourcesError", "No content source nope"));

        verify(sourcePreferences, never()).update(any());
    }

    @Test
    void anIntervalOutOfRangeShowsTheRule() throws Exception {
        mockMvc.perform(post("/setup/sources/preferences/jellyfin/interval").param("minutes", "0"))
                .andExpect(redirectedUrl("/setup#sources"))
                .andExpect(flash().attribute("sourcesError", "Refresh every 1 to 1440 minutes"));
    }

    @Test
    void movingAnUnknownRailShowsWhy() throws Exception {
        willThrow(new IllegalArgumentException("No rail unknown/rail"))
                .given(railPreferences).moveRail(List.of(jellyfin), "unknown/rail", false);

        mockMvc.perform(post("/setup/sources/preferences/rails/move")
                        .param("rail", "unknown/rail").param("direction", "down"))
                .andExpect(flash().attribute("sourcesError", "No rail unknown/rail"))
                .andExpect(flash().attributeCount(1));
    }

    @Test
    void preferencesThatCannotBeSavedShowTheReasonInsteadOfAMessage() throws Exception {
        willThrow(new IllegalArgumentException("At most 200 rails can be ordered")).given(sourcePreferences).update(any());
        willThrow(new IllegalArgumentException("At most 200 rails can be ordered"))
                .given(railPreferences).moveRail(any(), any(), anyBoolean());

        mockMvc.perform(post("/setup/sources/preferences/rails/move")
                        .param("rail", "jellyfin/next-up").param("direction", "up"))
                .andExpect(flash().attribute("sourcesError", "At most 200 rails can be ordered"))
                .andExpect(flash().attributeCount(1));
        mockMvc.perform(post("/setup/sources/preferences/rails/visibility")
                        .param("rail", "jellyfin/resume").param("visible", "false"))
                .andExpect(flash().attribute("sourcesError", "At most 200 rails can be ordered"));
        mockMvc.perform(post("/setup/sources/preferences/jellyfin/enabled").param("enabled", "false"))
                .andExpect(flash().attribute("sourcesError", "At most 200 rails can be ordered"));
        mockMvc.perform(post("/setup/sources/preferences/jellyfin/interval").param("minutes", "10"))
                .andExpect(flash().attribute("sourcesError", "At most 200 rails can be ordered"));
    }

    @Test
    void savesLocaleRegionAndProviders() throws Exception {
        ArgumentCaptor<UnaryOperator<SourcePreferences>> captor = captor();

        mockMvc.perform(post("/setup/sources/preferences/locale")
                        .param("locale", "en-GB").param("region", "GB")
                        .param("providers", "netflix").param("providers", "dazn"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#sources"))
                .andExpect(flash().attribute("sourcesMessage", "Language and services saved"));
        verify(sourcePreferences).update(captor.capture());
        SourcePreferences result = captor.getValue().apply(SourcePreferences.defaults("de-DE", "DE"));
        assertThat(result.locale()).isEqualTo("en-GB");
        assertThat(result.region()).isEqualTo("GB");
        assertThat(result.providers()).containsExactly("netflix", "dazn");

        mockMvc.perform(post("/setup/sources/preferences/locale").param("locale", "english").param("region", "DE"))
                .andExpect(flash().attribute("sourcesError", "Use a language tag such as de-DE"));
    }

    @Test
    void savesALanguageAndACountryTypedInAnotherLetterCaseInTheCanonicalOne() throws Exception {
        ArgumentCaptor<UnaryOperator<SourcePreferences>> captor = captor();

        mockMvc.perform(post("/setup/sources/preferences/locale").param("locale", "en-us").param("region", "us"))
                .andExpect(flash().attribute("sourcesMessage", "Language and services saved"));

        verify(sourcePreferences).update(captor.capture());
        SourcePreferences result = captor.getValue().apply(SourcePreferences.defaults("de-DE", "DE"));
        assertThat(result.locale()).isEqualTo("en-US");
        assertThat(result.region()).isEqualTo("US");
    }

    @Test
    void theseFormsAreUnderTheGuardedPrefix() {
        assertThat(handlerMapping.getHandlerMethods().values())
                .anyMatch(method -> method.getBeanType().equals(SourcesSetupController.class));
        handlerMapping.getHandlerMethods().forEach((info, method) -> {
            if (method.getBeanType().equals(SourcesSetupController.class)) {
                assertThat(info.getPatternValues())
                        .isNotEmpty()
                        .allSatisfy(pattern -> assertThat(pattern).startsWith("/setup/sources/"));
            }
        });
    }
}
