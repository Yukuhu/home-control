package dev.andre.homecontrol.web;

import dev.andre.homecontrol.sources.jellyfin.JellyfinSettings;
import dev.andre.homecontrol.testsupport.WebSliceTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.util.HtmlUtils;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The user guides send people to a place on the setup page as <b>Setup → Dashboard → Language and services</b>, in
 * bold. Every step of such a path is a word the page shows: a link in its navigation, a heading or a fold's summary.
 */
class SetupLabelsInGuidesTest extends WebSliceTest {

    private static final Path GUIDES = Path.of("docs/user");
    private static final Pattern ANY_PATH = Pattern.compile("Setup\\s*+→");
    private static final Pattern BOLD_PATH = Pattern.compile("\\*\\*Setup\\s*+→([^*]++)\\*\\*");
    private static final Pattern NAVIGATION =
            Pattern.compile("<nav class=\"setup-nav\"[^>]*+>(.*?)</nav>", Pattern.DOTALL);
    private static final Pattern NAVIGATION_LINK = Pattern.compile("<a\\s[^>]*+>(.*?)</a>", Pattern.DOTALL);
    private static final Pattern HEADING =
            Pattern.compile("<(?:h[1-4]|summary)\\b[^>]*+>(.*?)</(?:h[1-4]|summary)>", Pattern.DOTALL);
    private static final Pattern DECORATION = Pattern.compile("<span aria-hidden=\"true\">[^<]*+</span>");

    @Autowired
    MockMvc mockMvc;

    /** With a Jellyfin server connected, the page shows what the guides describe once one is. */
    @BeforeEach
    void jellyfinIsConnected() {
        given(jellyfinSetup.settings()).willReturn(Optional.of(new JellyfinSettings(URI.create("http://nas:8096"),
                URI.create("http://nas:8096"), "server-1", "nas", "10.11.2", "user-1", "user",
                JellyfinSettings.AuthMode.PASSWORD, "dev-1", "F007D354", Map.of())));
    }

    @Test
    void everySetupPathInTheGuidesIsOnThePage() throws Exception {
        Set<String> labels = new HashSet<>(labels("/setup"));
        labels.addAll(labels("/setup/appearance"));

        assertThat(labels).contains("Devices", "Movies & series", "YouTube on Cast devices (experimental)");
        List<String> unknown = new ArrayList<>();
        for (Path guide : guides()) {
            String text = Files.readString(guide);
            for (MatchResult path : BOLD_PATH.matcher(text).results().toList()) {
                Stream.of(path.group(1).split("→")).map(SetupLabelsInGuidesTest::oneLine)
                        .filter(step -> !labels.contains(step))
                        .forEach(step -> unknown.add(guide + ":" + line(text, path.start()) + ": " + step));
            }
        }

        assertThat(unknown).as("steps of a Setup path that the setup page does not show").isEmpty();
    }

    /** In plain text a path would slip past the check above. */
    @Test
    void everySetupPathInTheGuidesIsBold() throws IOException {
        List<String> plain = new ArrayList<>();
        for (Path guide : guides()) {
            String text = Files.readString(guide);
            Set<Integer> bold = new HashSet<>(BOLD_PATH.matcher(text).results()
                    .map(path -> path.start() + "**".length()).toList());
            ANY_PATH.matcher(text).results().filter(path -> !bold.contains(path.start()))
                    .forEach(path -> plain.add(guide + ":" + line(text, path.start())));
        }

        assertThat(plain).as("Setup paths that are not bold").isEmpty();
    }

    private Set<String> labels(String url) throws Exception {
        String page = mockMvc.perform(get(url)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        Set<String> labels = new HashSet<>();
        NAVIGATION.matcher(page).results().map(match -> match.group(1))
                .flatMap(navigation -> NAVIGATION_LINK.matcher(navigation).results())
                .forEach(link -> labels.add(text(link.group(1))));
        HEADING.matcher(page).results().forEach(heading -> labels.add(text(heading.group(1))));
        return labels;
    }

    private static List<Path> guides() throws IOException {
        try (Stream<Path> files = Files.list(GUIDES)) {
            return files.filter(file -> file.toString().endsWith(".md")).sorted().toList();
        }
    }

    private static String text(String html) {
        return oneLine(HtmlUtils.htmlUnescape(DECORATION.matcher(html).replaceAll("").replaceAll("<[^>]*+>", "")));
    }

    private static String oneLine(String text) {
        return text.strip().replaceAll("\\s++", " ");
    }

    private static long line(String text, int position) {
        return text.substring(0, position).chars().filter(c -> c == '\n').count() + 1;
    }
}
