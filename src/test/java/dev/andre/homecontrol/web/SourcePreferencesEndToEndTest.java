package dev.andre.homecontrol.web;

import dev.andre.homecontrol.storage.DataDirectory;
import dev.andre.homecontrol.storage.JsonFileSourceSettings;
import dev.andre.homecontrol.testsupport.FullAppTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Dashboard preferences that another release of Home Control or an editor saved, through the whole application. */
class SourcePreferencesEndToEndTest extends FullAppTest {

    @Autowired
    MockMvc mockMvc;

    @Autowired
    JsonFileSourceSettings settings;

    @Test
    void aStreamingServiceThisVersionDoesNotOfferLeavesTheDashboardAndSetupOpenAndTheNextSaveDropsIt()
            throws Exception {
        settings.reset();
        Path file = dataDir().resolve(DataDirectory.SOURCES);
        Files.writeString(file, """
                {"version":2,"sources":{},"preferences":{"railOrder":[],"hiddenRails":[],"disabledSources":[],
                "refreshMinutes":{},"locale":"en-GB","region":"GB","providers":["netflix","hulu"]}}""");

        // The dashboard's rows; the dashboard itself sends a household without devices to the setup page.
        mockMvc.perform(get("/rails")).andExpect(status().isOk());
        mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("value=\"en-GB\"")))
                .andExpect(content().string(containsString("value=\"netflix\" checked")));

        mockMvc.perform(post("/setup/sources/preferences/tmdb/enabled").param("enabled", "false"))
                .andExpect(flash().attributeExists("sourcesMessage"));

        assertThat(Files.readString(file)).contains("netflix", "en-GB").doesNotContain("hulu");
    }

    @Test
    void aPreferenceOfTheWrongShapeLeavesTheDashboardAndSetupOpenAndTheNextSaveRewritesIt() throws Exception {
        settings.reset();
        Path file = dataDir().resolve(DataDirectory.SOURCES);
        Files.writeString(file, """
                {"version":2,"sources":{},"preferences":{"railOrder":"jellyfin/latest","locale":"en-GB","region":"GB",
                "providers":["netflix"]}}""");

        mockMvc.perform(get("/rails")).andExpect(status().isOk());
        mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("value=\"netflix\" checked")));

        mockMvc.perform(post("/setup/sources/preferences/tmdb/enabled").param("enabled", "false"))
                .andExpect(flash().attributeExists("sourcesMessage"));

        assertThat(Files.readString(file)).contains("netflix", "en-GB").doesNotContain("jellyfin/latest");
    }
}
