package dev.andre.homecontrol.core;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

class StoredPairingKeysTest {

    @Test
    void noneMovesAndRemovesNothing() {
        Device tv = new Device("tv", "TV", DeviceKind.WEBOS, "192.168.1.30",
                Map.of("webos", Map.of("clientKey", "the-key")), Instant.parse("2026-10-04T12:00:00Z"));

        assertThat(StoredPairingKeys.NONE.migrate(tv)).isSameAs(tv);
        assertThatCode(() -> StoredPairingKeys.NONE.forget(tv, List.of(tv))).doesNotThrowAnyException();
        assertThatCode(() -> StoredPairingKeys.NONE.removeUnnamed(List.of(tv))).doesNotThrowAnyException();
    }
}
