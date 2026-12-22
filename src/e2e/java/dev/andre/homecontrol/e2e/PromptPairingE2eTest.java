package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.regex.Pattern;

import static com.microsoft.playwright.assertions.PlaywrightAssertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;

/** Pairing by a prompt on the TV, which holds the request until someone there answers. */
class PromptPairingE2eTest extends E2eApplicationTest {

    @Autowired
    private FakePromptPairing tv;

    @BeforeEach
    void noPromptYet() {
        tv.reset();
    }

    /** The form for a device by address, filled in for the fake TV. */
    private static Locator pairButton(Page page) {
        page.navigate("/setup");
        page.getByText("Add another device by address").click();
        Locator form = page.locator("form[action='/setup/prompt-pair']");
        form.getByLabel("Device type").selectOption("e2e-prompt");
        form.getByLabel("IP address").fill("192.0.2.20");
        return form.getByRole(AriaRole.BUTTON, new Locator.GetByRoleOptions().setName("Pair device"));
    }

    @BrowserTest
    void aDeclinedPairingSaysWhyAndAReloadDoesNotAskAgain(String browser) {
        tv.decline("The TV declined the pairing request");
        try (BrowserSession session = open(browser)) {
            Page page = session.page();

            pairButton(page).click();

            Locator reason = page.getByText("The TV declined the pairing request");
            assertThat(reason).isInViewport();
            assertThat(page).hasURL(Pattern.compile(".*/setup#devices$"));

            page.reload();

            assertThat(reason).hasCount(0);
            assertThat(page.getByText("Find a device")).isVisible();
            assertThat(tv.prompts()).as("prompts the TV has shown").isEqualTo(1);
        }
    }
}
