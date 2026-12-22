package dev.andre.homecontrol.web;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/** The forms of every page as their templates write them, for rules that hold for all of them. */
final class TemplateForms {

    static final Path TEMPLATES = Path.of("src/main/resources/templates");

    private TemplateForms() {
    }

    /** Each form that sends something, from its opening tag to its end. */
    static List<String> sent() throws IOException {
        List<String> forms = new ArrayList<>();
        try (Stream<Path> templates = Files.walk(TEMPLATES)) {
            for (Path template : templates.filter(path -> path.toString().endsWith(".html")).sorted().toList()) {
                String text = Files.readString(template);
                for (int start = text.indexOf("<form"); start >= 0; start = text.indexOf("<form", start + 1)) {
                    String form = text.substring(start, text.indexOf("</form>", start));
                    if (form.contains("method=\"post\"")) {
                        forms.add(form);
                    }
                }
            }
        }
        return forms;
    }
}
