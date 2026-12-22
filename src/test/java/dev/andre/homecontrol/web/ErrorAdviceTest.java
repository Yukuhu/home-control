package dev.andre.homecontrol.web;

import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceNotFoundException;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.UnsupportedActionException;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.playback.UnroutableException;
import dev.andre.homecontrol.security.LoginRequiredException;
import dev.andre.homecontrol.storage.StorageException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.net.ConnectException;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Every core exception, and a controller's own refusal, becomes one status and a plain-text body a toast can show. A
 * device or source that failed also leaves one line in the log, for the bug report.
 */
@ExtendWith(OutputCaptureExtension.class)
class ErrorAdviceTest {

    private static final Device TV = new Device("androidtv-192-168-1-20", "Living Room TV", DeviceKind.ANDROID_TV,
            "192.168.1.20", Map.of(), Instant.EPOCH);

    private static final Map<String, Supplier<RuntimeException>> THROWN = Map.of(
            "not-found", () -> new DeviceNotFoundException("No device with id ghost"),
            "offline", () -> new DeviceOfflineException("Shield is offline"),
            "unsupported", () -> new UnsupportedActionException("Shield cannot switch inputs"),
            "unroutable", () -> new UnroutableException("Shield: this device cannot open app links"),
            "failed", () -> new ActionFailedException("Shield refused the key"),
            "source", () -> new ContentSourceException(ContentSourceException.Kind.UNREACHABLE, "Jellyfin did not answer"),
            "login", LoginRequiredException::new,
            "storage", () -> new StorageException("Cannot write /data/sources.json; check that /data is writable", null),
            "refused", () -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No such rail"));

    @RestController
    static class Throwing {
        @GetMapping("/throw/{kind}")
        String fail(@PathVariable String kind) {
            throw THROWN.get(kind).get();
        }

        @PostMapping("/devices/{id}/key/{key}")
        String key(@PathVariable String id, @PathVariable String key) {
            throw new DeviceOfflineException("Living Room TV could not be reached to press home",
                    new ConnectException("Connection refused"));
        }
    }

    private final DeviceQueries devices = mock(DeviceQueries.class);

    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new Throwing())
            .setControllerAdvice(new ErrorAdvice(devices)).build();

    static Stream<Arguments> mappings() {
        return Stream.of(
                Arguments.of("not-found", 404, "No device with id ghost"),
                Arguments.of("offline", 409, "Shield is offline"),
                Arguments.of("unsupported", 422, "Shield cannot switch inputs"),
                Arguments.of("unroutable", 422, "Shield: this device cannot open app links"),
                Arguments.of("failed", 502, "Shield refused the key"),
                Arguments.of("source", 502, "Jellyfin did not answer"),
                Arguments.of("login", 401, "Log in first"),
                Arguments.of("storage", 503, "Cannot write /data/sources.json; check that /data is writable"),
                Arguments.of("refused", 404, "No such rail"));
    }

    @ParameterizedTest
    @MethodSource("mappings")
    void eachCoreExceptionHasItsStatusAndAPlainTextBody(String kind, int status, String body) throws Exception {
        mockMvc.perform(get("/throw/" + kind).header("HX-Request", "true"))
                .andExpect(status().is(status))
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_PLAIN))
                .andExpect(content().string(body));
    }

    /** Of the scripts, some ask for JSON; the reason is what they show. */
    @Test
    void aRefusalIsPlainTextAlsoForAScriptThatAsksForJson() throws Exception {
        mockMvc.perform(get("/throw/refused").accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith(MediaType.TEXT_PLAIN))
                .andExpect(content().string("No such rail"));
    }

    /** A link or a form a browser follows: the error page takes over, with the same status and reason. */
    @ParameterizedTest
    @MethodSource("mappings")
    void aPageRequestGoesToTheErrorPageWithItsReason(String kind, int status, String reason) throws Exception {
        mockMvc.perform(get("/throw/" + kind).header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8"))
                .andExpect(status().is(status))
                .andExpect(request().attribute(ErrorAdvice.REASON, reason))
                .andExpect(header().exists(ErrorAdvice.OWN_ANSWER))
                .andExpect(content().string(""));
    }

    /** As the login gate does: htmx follows the header to the login page instead of showing the 401 in place. */
    @Test
    void aLoginRequiredInsideAnHtmxRequestSendsItToTheLoginPage() throws Exception {
        mockMvc.perform(get("/throw/login").header("HX-Request", "true"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("HX-Redirect", "/login"));
        mockMvc.perform(get("/throw/login"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist("HX-Redirect"));
    }

    @Test
    void aFailedCommandLogsOneLineNamingTheRequestTheDeviceAndTheCause(CapturedOutput output) throws Exception {
        given(devices.device(TV.id())).willReturn(Optional.of(TV));

        mockMvc.perform(post("/devices/" + TV.id() + "/key/home")).andExpect(status().isConflict());

        assertThat(output.getOut().lines().filter(line -> line.contains("ErrorAdvice")))
                .singleElement().asString()
                .contains(" INFO ")
                .contains("POST /devices/{id}/key/{key} for androidtv-192-168-1-20 failed: "
                        + "DeviceOfflineException (ConnectException): "
                        + "Living Room TV could not be reached to press home");
    }

    /** The id in the path is the browser's: only an id the registry knows is written to the log. */
    @Test
    void anIdTheRegistryDoesNotKnowIsNotLogged(CapturedOutput output) throws Exception {
        given(devices.device("ghost")).willReturn(Optional.empty());

        mockMvc.perform(post("/devices/ghost/key/home")).andExpect(status().isConflict());

        assertThat(output.getOut()).contains("POST /devices/{id}/key/{key} failed: DeviceOfflineException")
                .doesNotContain("ghost");
    }

    @ParameterizedTest
    @MethodSource("logged")
    void eachFailureOfADeviceSourceOrFileIsLogged(String kind, String level, String failure, CapturedOutput output)
            throws Exception {
        mockMvc.perform(get("/throw/" + kind));

        assertThat(output.getOut().lines().filter(line -> line.contains("ErrorAdvice")))
                .singleElement().asString()
                .contains(" " + level + " ")
                .contains("GET /throw/{kind} failed: " + failure);
    }

    /** A form or a link that fails on the error page is as worth a line as a button's script. */
    @ParameterizedTest
    @MethodSource("logged")
    void aPageRequestThatFailedIsLoggedToo(String kind, String level, String failure, CapturedOutput output)
            throws Exception {
        mockMvc.perform(get("/throw/" + kind).accept(MediaType.TEXT_HTML));

        assertThat(output.getOut().lines().filter(line -> line.contains("ErrorAdvice")))
                .singleElement().asString()
                .contains(" " + level + " ")
                .contains("GET /throw/{kind} failed: " + failure);
    }

    static Stream<Arguments> logged() {
        return Stream.of(
                Arguments.of("offline", "INFO", "DeviceOfflineException: Shield is offline"),
                Arguments.of("unsupported", "INFO", "UnsupportedActionException: Shield cannot switch inputs"),
                Arguments.of("unroutable", "INFO", "UnroutableException: Shield: this device cannot open app links"),
                Arguments.of("failed", "INFO", "ActionFailedException: Shield refused the key"),
                Arguments.of("source", "INFO", "ContentSourceException: Jellyfin did not answer"),
                Arguments.of("storage", "WARN",
                        "StorageException: Cannot write /data/sources.json; check that /data is writable"));
    }

    /** An unknown device, a missing login or a refusal is the browser's mistake, not a failure worth a line. */
    @ParameterizedTest
    @MethodSource("notLogged")
    void theBrowsersOwnMistakesAreNotLogged(String kind, CapturedOutput output) throws Exception {
        mockMvc.perform(get("/throw/" + kind));
        mockMvc.perform(get("/throw/" + kind).accept(MediaType.TEXT_HTML));

        assertThat(output.getOut()).doesNotContain("ErrorAdvice");
    }

    static Stream<String> notLogged() {
        return Stream.of("not-found", "login", "refused");
    }
}
