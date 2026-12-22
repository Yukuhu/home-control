package dev.andre.homecontrol.e2e;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.AriaRole;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.List;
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

    @BrowserTest
    void thePairButtonSaysWhatItWaitsForWhileTheTvAsks(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator pair = pairButton(page);

            // Read in the click's own task: Playwright waits out the held answer before it looks at the old page.
            Object whileWaiting = pair.evaluate("""
                    button => {
                        button.click();
                        button.click();
                        return [button.textContent, button.getAttribute("aria-busy"), button.disabled,
                                getComputedStyle(button).opacity, document.getElementById("pending-status").textContent];
                    }""");

            String waiting = "Waiting for the device…";
            assertThat(whileWaiting).isEqualTo(List.of(waiting, "true", true, "1", waiting));
            page.waitForCondition(() -> tv.prompts() > 0);
            tv.decline("The TV declined the pairing request");
            assertThat(page.getByText("The TV declined the pairing request")).isInViewport();
            assertThat(tv.prompts()).as("prompts the TV has shown").isEqualTo(1);
            assertThat(page.locator("#pending-status")).isEmpty();
        }
    }

    private static Locator sectionLink(Page page, String section) {
        return page.locator(".setup-nav a[href='#" + section + "']");
    }

    /** WebKit forgets a form it has sent when a link changes the address, even only its anchor. */
    @BrowserTest
    void aSectionLinkFollowedWhileTheTvAsksDoesNotLoseTheAnswer(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator pair = pairButton(page);
            sectionLink(page, "account").focus();
            pair.evaluate("button => button.click()");
            page.waitForCondition(() -> tv.prompts() > 0);

            page.keyboard().press("Enter");
            tv.decline("The TV declined the pairing request");

            assertThat(page.getByText("The TV declined the pairing request")).isInViewport();
            assertThat(page).hasURL(Pattern.compile(".*/setup#devices$"));
        }
    }

    @BrowserTest
    void aSectionLinkStillScrollsThereWhileAFormWaits(String browser) {
        try (BrowserSession session = open(browser)) {
            Page page = session.page();
            Locator pair = pairButton(page);
            // The page stays: the form's own submit listener runs, the navigation is held back.
            page.evaluate("document.addEventListener('submit', event => event.preventDefault())");
            sectionLink(page, "install").click();
            assertThat(page).hasURL(Pattern.compile(".*/setup#install$"));

            pair.click();
            assertThat(page.locator("#account h2")).not().isInViewport();
            sectionLink(page, "account").click();

            assertThat(page.locator("#account h2")).isInViewport();
            assertThat(page).hasURL(Pattern.compile(".*/setup#install$"));
        }
    }
}
