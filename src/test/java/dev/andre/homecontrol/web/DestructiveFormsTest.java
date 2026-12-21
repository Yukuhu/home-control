package dev.andre.homecontrol.web;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A form with a red button deletes something that cannot be brought back with one click, so it asks first: its
 * {@code data-confirm} holds the question, and the page has the dialog and the script that ask it.
 */
class DestructiveFormsTest {

    private static final Path TEMPLATES = Path.of("src/main/resources/templates");

    /** A Bluetooth speaker stays paired when it disconnects, and the button next to it connects it again. */
    private static final String UNDONE_WITH_ONE_CLICK = "/setup/bluetooth/disconnect";

    private static List<String> destructiveForms() throws IOException {
        List<String> forms = new ArrayList<>();
        try (Stream<Path> templates = Files.walk(TEMPLATES)) {
            for (Path template : templates.filter(path -> path.toString().endsWith(".html")).sorted().toList()) {
                String text = Files.readString(template);
                for (int start = text.indexOf("<form"); start >= 0; start = text.indexOf("<form", start + 1)) {
                    String form = text.substring(start, text.indexOf("</form>", start));
                    if (form.contains("method=\"post\"") && form.contains("class=\"danger\"")
                            && !form.contains(UNDONE_WITH_ONE_CLICK)) {
                        forms.add(form);
                    }
                }
            }
        }
        return forms;
    }

    @Test
    void everyDestructiveFormAsksFirst() throws IOException {
        assertThat(destructiveForms()).hasSizeGreaterThanOrEqualTo(10)
                .allSatisfy(form -> assertThat(form).contains("data-confirm="));
    }

    @Test
    void thePagesWithSuchFormsHaveTheDialogAndItsScript() throws IOException {
        for (String page : List.of("setup.html", "appearance.html")) {
            assertThat(Files.readString(TEMPLATES.resolve(page))).as(page)
                    .contains("<script type=\"module\" th:src=\"@{/js/confirm.js}\"></script>")
                    .contains("~{fragments/layout :: confirmDialog}");
        }
    }
}
