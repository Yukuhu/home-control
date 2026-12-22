package dev.andre.homecontrol.web;

import dev.andre.homecontrol.content.RailCache;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.CodePairingOutcome;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.content.ContentSources;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.ui.ExtendedModelMap;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.model;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Which device {@code /} opens on: the one last chosen in this browser, else the household's default. */
class ChosenDeviceTest extends WebSliceTest {

    private static final String COOKIE = "HOME_CONTROL_DEVICE";
    /** An id from an old devices.json can hold what a cookie cannot. */
    private static final String ODD_ID = "attic; speaker, é&=%";

    @Autowired
    MockMvc mockMvc;

    private final Device living = device("living");
    private final Device bedroom = device("bedroom");
    private final Device attic = device(ODD_ID);

    private static Device device(String id) {
        return new Device(id, id, DeviceKind.ANDROID_TV, "10.0.0.5", Map.of("androidtv", Map.of()), Instant.EPOCH);
    }

    @BeforeEach
    void threeDevicesOfWhichTheLivingRoomIsTheDefault() {
        List<Device> all = List.of(bedroom, living, attic);
        given(devices.devices()).willReturn(all);
        all.forEach(device -> given(devices.device(device.id())).willReturn(Optional.of(device)));
        given(devices.defaultDevice()).willReturn(Optional.of(living));
        given(devices.state(any())).willReturn(DeviceState.initial());
        given(devices.capabilities(any())).willReturn(EnumSet.of(Capability.REMOTE_KEYS));
        given(rails.snapshots()).willReturn(List.of());
    }

    private ResultActions open(MockHttpServletRequestBuilder page) throws Exception {
        return mockMvc.perform(page).andExpect(status().isOk());
    }

    @Test
    void aDeviceNamedInTheAddressIsRememberedByItsIdAlone() throws Exception {
        open(get("/").param("device", "bedroom"))
                .andExpect(model().attribute("selected", bedroom))
                .andExpect(result -> assertThat(result.getResponse().getHeaders(HttpHeaders.SET_COOKIE))
                        .singleElement().asString().startsWith("HOME_CONTROL_DEVICE=bedroom; ")
                        .contains("; Path=/", "; Max-Age=2592000", "; HttpOnly", "; SameSite=Lax")
                        .doesNotContain("Secure"));
    }

    /** Every visit counts anew, so the choice of a browser that is in use never runs out. */
    @Test
    void theDashboardOpensOnTheDeviceLastChosenAndKeepsItLonger() throws Exception {
        open(get("/").cookie(new Cookie(COOKIE, "bedroom")))
                .andExpect(model().attribute("selected", bedroom))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, startsWith(COOKIE + "=bedroom; ")));
    }

    @Test
    void theAddressWinsOverTheLastChoice() throws Exception {
        open(get("/").param("device", "living").cookie(new Cookie(COOKIE, "bedroom")))
                .andExpect(model().attribute("selected", living))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, startsWith(COOKIE + "=living; ")));
    }

    /** Nobody chose the default, so another device can become it later. */
    @Test
    void theDefaultIsNoChoice() throws Exception {
        open(get("/"))
                .andExpect(model().attribute("selected", living))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"forgotten", "", "%zz", "BEDROOM"})
    void aDeviceTheRegistryDoesNotHaveFallsBackToTheDefault(String value) throws Exception {
        open(get("/").cookie(new Cookie(COOKIE, value)))
                .andExpect(model().attribute("selected", living))
                .andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE));
    }

    @Test
    void anUnknownDeviceInTheAddressLeavesTheLastChoice() throws Exception {
        open(get("/").param("device", "ghost").cookie(new Cookie(COOKIE, "bedroom")))
                .andExpect(model().attribute("selected", bedroom))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, startsWith(COOKIE + "=bedroom; ")));
    }

    @Test
    void anIdThatIsNoCookieValueIsRememberedToo() throws Exception {
        String header = open(get("/").param("device", ODD_ID)).andReturn().getResponse()
                .getHeader(HttpHeaders.SET_COOKIE);
        String value = header.substring(header.indexOf('=') + 1, header.indexOf(';'));

        assertThat(value).matches("[A-Za-z0-9.*_%+-]+");
        open(get("/").cookie(new Cookie(COOKIE, value))).andExpect(model().attribute("selected", attic));
    }

    /** Pairing is a choice too: the TV someone has just paired opens, not the device chosen before. */
    @Test
    void aTvPairedByItsCodeWinsOverTheLastChoice() throws Exception {
        given(pairing.submit("A1B2C3")).willReturn(new CodePairingOutcome.Paired(living, true));
        Cookie lastChoice = new Cookie(COOKIE, "bedroom");

        String dashboard = mockMvc.perform(post("/setup/code").param("code", "A1B2C3").cookie(lastChoice))
                .andExpect(status().isFound()).andReturn().getResponse().getRedirectedUrl();

        open(get(URI.create(dashboard)).cookie(lastChoice))
                .andExpect(model().attribute("selected", living))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, startsWith(COOKIE + "=living; ")));
    }

    /** As for the login cookie: over HTTPS, which a trusted proxy may say. */
    @Test
    void theCookieIsSecureOverHttps() throws Exception {
        open(get("/").param("device", "bedroom").secure(true))
                .andExpect(header().string(HttpHeaders.SET_COOKIE, containsString("; Secure")));
    }

    /**
     * For a proxy that speaks HTTPS and whose word the app does not take. In a context of its own, with the real
     * application.yaml, which leads the setting to all of the app's cookies: the shared one runs without it.
     */
    @Test
    void theCookieIsSecureWhenTheSettingForTheAppsCookiesSaysSo() {
        new ApplicationContextRunner().withInitializer(new ConfigDataApplicationContextInitializer())
                .withSystemProperties("HOME_CONTROL_SECURE_COOKIE=true")
                .withBean(DeviceQueries.class, () -> devices)
                .withBean(RailCache.class, () -> rails)
                .withBean(ContentSources.class, () -> sources)
                .withBean(EventStreamProperties.class, () -> new EventStreamProperties(Duration.ofSeconds(25)))
                .withUserConfiguration(DashboardController.class)
                .run(context -> {
                    MockHttpServletResponse response = new MockHttpServletResponse();
                    context.getBean(DashboardController.class).dashboard("bedroom", null, new MockHttpServletRequest(),
                            response, new ExtendedModelMap());

                    assertThat(response.getHeader(HttpHeaders.SET_COOKIE))
                            .startsWith(COOKIE + "=bedroom; ").contains("; Secure");
                });
    }
}
