package dev.andre.homecontrol.web;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A form with a red button deletes something that cannot be brought back with one click, so it asks first: its
 * {@code data-confirm} holds the question, and the page has the dialog and the script that ask it.
 */
class DestructiveFormsTest {

    /** A Bluetooth speaker stays paired when it disconnects, and the button next to it connects it again. */
    private static final String UNDONE_WITH_ONE_CLICK = "/setup/bluetooth/disconnect";

    @Test
    void everyDestructiveFormAsksFirst() throws IOException {
        List<String> destructive = TemplateForms.sent().stream()
                .filter(form -> form.contains("class=\"danger\"") && !form.contains(UNDONE_WITH_ONE_CLICK)).toList();

        assertThat(destructive).hasSizeGreaterThanOrEqualTo(10)
                .allSatisfy(form -> assertThat(form).contains("data-confirm="));
    }

    @Test
    void thePagesWithSuchFormsHaveTheDialogAndItsScript() throws IOException {
        for (String page : List.of("setup.html", "appearance.html")) {
            assertThat(Files.readString(TemplateForms.TEMPLATES.resolve(page))).as(page)
                    .contains("<script type=\"module\" th:src=\"@{/js/confirm.js}\"></script>")
                    .contains("~{fragments/layout :: confirmDialog}");
        }
    }
}
