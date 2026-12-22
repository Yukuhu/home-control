package dev.andre.homecontrol.sources.tmdb;

import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.security.LoginRequiredException;
import dev.andre.homecontrol.security.PasswordRejectedException;
import dev.andre.homecontrol.testsupport.LoggedLines;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class TmdbSetupControllerTest extends WebSliceTest {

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

    @BeforeEach
    void defaults() {
        given(devices.devices()).willReturn(List.of());
        given(enrollment.pairable()).willReturn(List.of());
        given(enrollment.addable()).willReturn(List.of());
        given(login.loginRequired()).willReturn(false);
        given(tmdbSetup.settings()).willReturn(java.util.Optional.empty());
    }

    @Test
    void connectRedirectsWithAMessage() throws Exception {
        mockMvc.perform(post("/setup/sources/tmdb")
                        .param("credential", "x")
                        .param("loginPassword", "p")
                        .param("loginPasswordConfirmation", "p"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#tmdb"))
                .andExpect(flash().attribute("tmdbMessage", "TMDB connected"));

        assertThat(lines.all()).containsExactly("Source connected: TMDB, from 127.0.0.1");
        ArgumentCaptor<TmdbSetupService.ConnectRequest> captor = ArgumentCaptor.forClass(TmdbSetupService.ConnectRequest.class);
        verify(tmdbSetup).connect(captor.capture(), any());
        assertThat(captor.getValue().credential()).isEqualTo("x");
        assertThat(captor.getValue().loginPassword()).isEqualTo("p");
        assertThat(captor.getValue().loginPasswordConfirmation()).isEqualTo("p");
    }

    @Test
    void failuresBecomeFlashErrors() throws Exception {
        willThrow(new TmdbException(ContentSourceException.Kind.UNAUTHORIZED, "TMDB rejected the API key or read access token"))
                .given(tmdbSetup).connect(any(), any());

        mockMvc.perform(post("/setup/sources/tmdb").param("credential", "x"))
                .andExpect(flash().attribute("tmdbError", "TMDB rejected the API key or read access token"));

        willThrow(new PasswordRejectedException("The two passwords do not match"))
                .given(tmdbSetup).connect(any(), any());

        mockMvc.perform(post("/setup/sources/tmdb").param("credential", "x"))
                .andExpect(flash().attribute("tmdbError", "The two passwords do not match"));

        willThrow(new LoginRequiredException()).given(tmdbSetup).connect(any(), any());

        mockMvc.perform(post("/setup/sources/tmdb").param("credential", "x"))
                .andExpect(flash().attribute("tmdbError", "Log in again to change TMDB"));
    }

    @Test
    void testAndDisconnect() throws Exception {
        given(tmdbSetup.check()).willReturn("TMDB accepted the read access token");

        mockMvc.perform(post("/setup/sources/tmdb/test"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/setup#tmdb"))
                .andExpect(flash().attribute("tmdbMessage", "TMDB accepted the read access token"));

        given(tmdbSetup.disconnect()).willReturn(true, false);
        for (int click = 0; click < 2; click++) {
            mockMvc.perform(post("/setup/sources/tmdb/disconnect"))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrl("/setup#tmdb"))
                    .andExpect(flash().attribute("tmdbMessage", "TMDB disconnected"));
        }
        assertThat(lines.all()).containsExactly("Source disconnected: TMDB, from 127.0.0.1");
    }

    @Test
    void theSetupPageShowsTheSection() throws Exception {
        String page = mockMvc.perform(get("/setup"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(section(page, "tmdb")).contains("name=\"credential\"", "type=\"password\"", "loginPassword",
                "This product uses the TMDB API but is not endorsed or certified by TMDB.");

        given(tmdbSetup.settings()).willReturn(java.util.Optional.of(new TmdbSettings(TmdbCredential.Kind.BEARER,
                java.time.Instant.parse("2026-09-16T10:00:00Z"))));
        given(login.loginRequired()).willReturn(true);

        String body = mockMvc.perform(get("/setup")).andReturn().getResponse().getContentAsString();
        assertThat(section(body, "tmdb")).contains("Connected (read access token)").contains("Disconnect");
        assertThat(body).doesNotContain("loginPassword")
                .doesNotContain(FakeTmdbServer.READ_TOKEN).doesNotContain(FakeTmdbServer.API_KEY);
    }

    @Test
    void aFailedTestIsFlashed() throws Exception {
        given(tmdbSetup.check()).willThrow(new TmdbException(
                ContentSourceException.Kind.UNAUTHORIZED,
                "TMDB rejected the API key or read access token"));

        mockMvc.perform(post("/setup/sources/tmdb/test"))
                .andExpect(redirectedUrl("/setup#tmdb"))
                .andExpect(flash().attribute("tmdbError", "TMDB rejected the API key or read access token"));
    }
}
