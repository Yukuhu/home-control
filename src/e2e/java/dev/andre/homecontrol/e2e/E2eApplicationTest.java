package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.assertions.PlaywrightAssertions;
import com.microsoft.playwright.options.AriaRole;
import dev.andre.homecontrol.content.RailCache;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceQueries;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The real application on a random port with fake devices and a fake content source.
 *
 * <p>{@code @DirtiesContext} at the class level: every subclass here has an identical
 * {@code @SpringBootTest}/{@code @Import} configuration and inherits the very same
 * {@link #isolatedDataDirectory} method, so without this Spring's context cache treats them as
 * interchangeable and reuses ONE application context (and so one data directory, one
 * {@link FakeContentSource}, one {@link FakeDeviceAdapter}) across every subclass — silently
 * defeating the per-class isolation {@link #isolatedDataDirectory} is here to provide, and
 * letting e.g. a healed rail in one test class leak into another's assertions. Evicting the
 * context after each class forces a fresh one (and a fresh temp directory) per subclass.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(E2eFakesConfiguration.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
public abstract class E2eApplicationTest {

    @DynamicPropertySource
    static void isolatedDataDirectory(DynamicPropertyRegistry registry) throws IOException {
        String dir = Files.createTempDirectory("home-control-e2e").toString();
        registry.add("home-control.data-dir", () -> dir);
    }

    @LocalServerPort
    protected int port;

    @Autowired
    protected DeviceQueries devices;

    @Autowired
    protected DeviceEnrollment enrollment;

    @Autowired
    protected FakeDeviceAdapter fakeDevices;

    @Autowired
    protected FakeContentSource fakeContent;

    @Autowired
    protected RailCache rails;

    protected String traceName;

    @BeforeEach
    void devicesAndContent(TestInfo info) {
        traceName = info.getTestClass().map(Class::getSimpleName).orElse("e2e") + "-"
                + info.getTestMethod().map(m -> m.getName()).orElse("test");
        adopt("living", "Living Room", "APP_LINK,REMOTE_KEYS", "");
        adopt("bedroom", "Bedroom", "APP_LINK,CAST_RECEIVER,REMOTE_KEYS", "OpenAppLink");
        adopt("speaker", "Speaker", "", "");
        fakeContent.breakFlaky();
        fakeDevices.clear();
    }

    @AfterEach
    void cleanUp() {
        for (String id : new String[] {"living", "bedroom", "speaker"}) {
            enrollment.forget(id);
        }
        fakeDevices.clear();
    }

    protected void adopt(String id, String name, String caps, String fail) {
        enrollment.adopt(new Device(id, name, DeviceKind.ANDROID_TV, "127.0.0.1",
                Map.of("e2e-fake", Map.of("caps", caps, "fail", fail)), Instant.now()));
    }

    protected String baseUrl() {
        return "http://localhost:" + port;
    }

    /** Answers the question a destructive setup form asks first. */
    protected static void confirm(Page page, String question, String action) {
        Locator dialog = page.getByRole(AriaRole.DIALOG);
        PlaywrightAssertions.assertThat(dialog).containsText(question);
        dialog.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName(action).setExact(true)).click();
    }

    /** Opens a page whose clock only the test moves from here on. */
    protected static void navigateWithAStoppedClock(Page page, String path) {
        page.clock().install();
        page.navigate(path);
        page.clock().pauseAt(((Number) page.evaluate("Date.now()")).longValue() + 10_000);
    }

    /** From here on the page's documents note each remote key as they send it, before any answer; see {@link #sentKeys}. */
    protected static void noteSentKeys(Page page) {
        page.addInitScript("""
                window.sentKeys = [];
                const send = window.fetch;
                window.fetch = (url, options) => {
                    const key = /\\/key\\/(\\w+)/.exec(String(url))?.[1];
                    if (key) window.sentKeys.push(key);
                    return send(url, options);
                };
                """);
    }

    /** The remote keys the page has sent since it opened, after {@link #noteSentKeys}. */
    @SuppressWarnings("unchecked")
    protected static List<String> sentKeys(Page page) {
        return (List<String>) page.evaluate("() => window.sentKeys");
    }

    /** Keys that mean something to the TV, pressed where the focus is. */
    protected static void pressTvKeys(Page page) {
        for (String key : List.of("ArrowDown", "Enter", "Space", "Backspace", "m")) {
            page.keyboard().press(key);
        }
    }

    /**
     * From here on the page hears what a browser says of a page whose window is not in front: it has no focus, and none
     * shows. Playwright makes every page look as if it were in front.
     */
    protected static void bringAnotherWindowToTheFront(Page page) {
        page.evaluate("""
                () => {
                    document.hasFocus = () => false;
                    const matches = Element.prototype.matches;
                    Element.prototype.matches = function (selector) {
                        return selector !== ":focus-visible" && matches.call(this, selector);
                    };
                }""");
    }

    protected BrowserSession open(String browser) {
        return Browsers.open(browser, baseUrl(), traceName);
    }
}
