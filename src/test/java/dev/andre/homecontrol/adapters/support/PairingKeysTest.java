package dev.andre.homecontrol.adapters.support;

import dev.andre.homecontrol.adapters.support.PairingKeys.Family;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/** Installed secrets.json and devices.json files hold these names: none of them may change. */
class PairingKeysTest {

    private static final String REF = "0123456789abcdef";

    @Test
    void theSecretNamesAreThoseInstallsAlreadyHold() {
        assertThat(Arrays.stream(Family.values()).map(family -> family.secretName(REF))).containsExactly(
                "device.webos.0123456789abcdef.client-key",
                "device.tizen.0123456789abcdef.token",
                "device.mac.0123456789abcdef.client-key");
    }

    @Test
    void theLegacyFieldsAreThoseOlderVersionsWrote() {
        assertThat(Family.WEBOS.legacyField()).contains("clientKey");
        assertThat(Family.TIZEN.legacyField()).contains("token");
        assertThat(Family.MAC.legacyField()).isEmpty();
    }

    @Test
    void aSecretNameGivesBackItsReference() {
        assertThat(Family.WEBOS.referenceIn("device.webos.abc.client-key")).contains("abc");
    }

    @ParameterizedTest
    @EnumSource(Family.class)
    void eachFamilyReadsTheReferenceBackFromTheNamesItGives(Family family) {
        assertThat(family.referenceIn(family.secretName(REF))).contains(REF);
    }

    @ParameterizedTest
    @ValueSource(strings = {"device.webos.abc.token", "device.tizen.abc.client-key", "device.webos..client-key",
            "device.webos.client-key", "device.webos.a.b.client-key", "device.androidtv.keystore-password",
            "webos.abc.client-key"})
    void otherNamesGiveNoReference(String name) {
        assertThat(Family.WEBOS.referenceIn(name)).isEmpty();
    }

    @Test
    void theReferenceIsTheSettingThatNamesTheSecret() {
        assertThat(PairingKeys.KEY_REF).isEqualTo("keyRef");
    }
}
