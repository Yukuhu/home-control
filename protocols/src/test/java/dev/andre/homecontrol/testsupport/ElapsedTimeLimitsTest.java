package dev.andre.homecontrol.testsupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class ElapsedTimeLimitsTest {

    /** A hang ends through {@code @Timeout}; what else a test says about time is that it was long enough. */
    @Test
    void noTestOfTheProtocolsFailsForBeingSlow() throws IOException {
        assertThat(ElapsedTimeLimits.in(Path.of("src/test/java")))
                // The examples below.
                .filteredOn(place -> !place.contains("ElapsedTimeLimitsTest.java")).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(2))",
            "assertThat(Duration.ofNanos(System.nanoTime() - started)).as(\"no wait\")\n.isLessThanOrEqualTo(LIMIT)",
            "assertThat(System.currentTimeMillis() - started).isBetween(100L, 900L)",
            "assertThat(Duration.between(started, Instant.now())).isLessThan(LIMIT)",
            "assertThat(deadline - System.nanoTime()).isGreaterThan(TimeUnit.SECONDS.toNanos(10))",
            "assertThat(Duration.between(Instant.now(), deadline)).isPositive()",
            "Duration closing = Duration.ofNanos(System.nanoTime() - started);\nassertThat(closing).isLessThan(LIMIT)",
            "long left = deadline - System.nanoTime();\nassertThat(left).isPositive()",
            "assertTimeout(Duration.ofSeconds(1), () -> client.fetch())",
            "await().atMost(Duration.ofMillis(600)).until(() -> attempts.size() == 5)"})
    void aLimitOnAnElapsedTimeIsFound(String code) {
        assertThat(ElapsedTimeLimits.linesOf("\n" + code + ";\nassertThat(answer).isEmpty();\n"))
                .containsExactly(2 + (int) code.lines().count() - 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(WAIT)",
            "Duration took = Duration.ofNanos(System.nanoTime() - started);\nassertThat(took).isGreaterThan(WAIT)",
            "Duration took = Duration.ofNanos(System.nanoTime() - started);\nassertThat(left).isBetween(ALL.minus(took), ALL)",
            "assertTimeoutPreemptively(Duration.ofSeconds(5), () -> client.fetch())",
            "await().during(Duration.ofMillis(400)).atMost(Duration.ofSeconds(5)).until(() -> attempts.size() == 1)",
            "assertThat(within).isLessThanOrEqualTo(Duration.ofSeconds(2))",
            "boolean over = System.nanoTime() >= deadline"})
    void anythingElseAboutTimeIsLeftAlone(String code) {
        assertThat(ElapsedTimeLimits.linesOf(code + ";")).isEmpty();
    }
}
