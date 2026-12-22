package dev.andre.homecontrol.testsupport;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** The app's tests check what happens, not how fast, so that a busy machine fails none of them. */
class NoElapsedTimeLimitsTest {

    /** The one test that is about a time: a stop with a stream open must end well before Docker kills the container. */
    private static final String ABOUT_A_TIME = "EventStreamShutdownEndToEndTest.java";

    @Test
    void onlyATestAboutATimeLimitsOne() throws IOException {
        assertThat(ElapsedTimeLimits.in(Path.of("src/test/java"))).singleElement().asString().contains(ABOUT_A_TIME);
    }
}
