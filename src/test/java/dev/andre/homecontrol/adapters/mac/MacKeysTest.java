package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.core.KeyPress;
import dev.andre.homecontrol.core.RemoteKey;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MacKeysTest {

    @Test
    void everyRemoteKeyIsForwardedByItsName() {
        for (RemoteKey key : RemoteKey.values()) {
            assertThat(MacKeys.wireName(key)).as("wire name of %s", key).isEqualTo(key.name());
        }
    }

    @Test
    void pressesUseTheWireNames() {
        assertThat(MacKeys.wirePress(KeyPress.SHORT)).isEqualTo("short");
        assertThat(MacKeys.wirePress(KeyPress.START_LONG)).isEqualTo("startLong");
        assertThat(MacKeys.wirePress(KeyPress.END_LONG)).isEqualTo("endLong");
    }
}
