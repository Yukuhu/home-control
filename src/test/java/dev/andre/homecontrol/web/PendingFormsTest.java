package dev.andre.homecontrol.web;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A form whose answer waits for a device or a service is sent once ({@code data-submit-once}) and says meanwhile what
 * it waits for ({@code data-pending}); the page has the script that does both and the live region it writes to.
 */
class PendingFormsTest {

    private static final String SENT_ONCE = " data-submit-once";
    private static final String SAYS_WHAT_IT_WAITS_FOR = "data-pending=\"";

    @ParameterizedTest
    @ValueSource(strings = {
            "/setup/pair", "/setup/code", "/setup/prompt-pair", "/setup/forget",
            "/setup/bluetooth/check", "/setup/bluetooth/scan", "/setup/bluetooth/pair", "/setup/bluetooth/connect",
            "/setup/bluetooth/disconnect", "/setup/bluetooth/audio-device",
            "/setup/sources/jellyfin", "/setup/sources/jellyfin/test", "/setup/sources/jellyfin/disconnect",
            "/setup/sources/tmdb", "/setup/sources/tmdb/test",
            "/setup/sources/youtube/connect", "/setup/sources/youtube/authorize", "/setup/sources/youtube/test",
            "/setup/sources/youtube/disconnect", "/setup/sources/youtube/playlists/load",
            "/setup/sources/sports/calendars", "/setup/sources/sports/competitions",
            "/setup/sources/sports/thesportsdb/key", "/setup/sources/sports/thesportsdb/search",
            "/setup/workflows/{id}/test"})
    void aFormThatWaitsIsSentOnceAndSaysWhatItWaitsFor(String action) throws IOException {
        List<String> forms = TemplateForms.sent().stream()
                .filter(form -> form.contains("@{" + action + "}") || form.contains("@{" + action + "(")).toList();

        assertThat(forms).isNotEmpty()
                .allSatisfy(form -> assertThat(openingTag(form)).contains(SENT_ONCE, SAYS_WHAT_IT_WAITS_FOR));
    }

    @Test
    void theTwoGoTogether() throws IOException {
        assertThat(TemplateForms.sent()).allSatisfy(form -> assertThat(openingTag(form).contains(SENT_ONCE))
                .as(form).isEqualTo(openingTag(form).contains(SAYS_WHAT_IT_WAITS_FOR)));
    }

    @Test
    void thePagesWithSuchFormsHaveTheScriptAndTheLiveRegion() throws IOException {
        for (String page : List.of("setup.html", "workflow-editor.html")) {
            assertThat(Files.readString(TemplateForms.TEMPLATES.resolve(page))).as(page)
                    .contains("<script type=\"module\" th:src=\"@{/js/pending.js}\"></script>")
                    .contains("~{fragments/layout :: pendingStatus}");
        }
    }

    /** No attribute before the last one of a form's tag holds a {@code >}, so the tag ends at the first one. */
    private static String openingTag(String form) {
        return form.substring(0, form.indexOf('>'));
    }
}
