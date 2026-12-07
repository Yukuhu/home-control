package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.support.PairingKeys;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceSecrets;

/**
 * The Mac adapter's settings under {@code adapters.mac} in devices.json: {@code keyRef} and the
 * {@code certificateFingerprint} pinned at pairing. The client key is a device secret named by {@code keyRef}, never in
 * devices.json, and never goes into a log, an error message or a page.
 */
public record MacSettings(String keyRef, String clientKey, String certificateFingerprint) {

    public static final String ADAPTER_ID = "mac";
    static final String KEY_REF = PairingKeys.KEY_REF;
    static final String FINGERPRINT = "certificateFingerprint";

    public static MacSettings of(Device device, DeviceSecrets secrets) {
        PairingKeys keys = keys(secrets);
        return new MacSettings(keys.referenceOf(device), keys.keyOf(device),
                device.adapterSettings(ADAPTER_ID).get(FINGERPRINT));
    }

    static PairingKeys keys(DeviceSecrets secrets) {
        return new PairingKeys(ADAPTER_ID, MacSettings::secretName, secrets);
    }

    static String secretName(String keyRef) {
        return DeviceSecrets.PREFIX + ADAPTER_ID + "." + keyRef + ".client-key";
    }

    @Override
    public String toString() {
        return "MacSettings[keyRef=" + keyRef + ", clientKey=" + (clientKey == null ? "none" : "stored")
                + ", certificateFingerprint=" + certificateFingerprint + "]";
    }
}
