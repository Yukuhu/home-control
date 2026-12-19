package dev.andre.homecontrol.adapters.webos;

import dev.andre.homecontrol.adapters.support.PairingKeys;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceSecrets;
import dev.andre.homecontrol.core.WakeOnLanSettings;

import java.util.Map;

/**
 * The webOS adapter's settings under {@code adapters.webos} in devices.json. The client key is a device secret
 * named by {@code keyRef}, never in devices.json; before 2B it was stored there as {@code clientKey}, and
 * {@code PromptPairingKeys} moves it at startup, whatever modules are on. The key never goes into a log, an error
 * message or a page.
 */
public record WebOsSettings(String keyRef, String clientKey, String macAddress, boolean macAddressManual) {

    public static final String ADAPTER_ID = "webos";
    static final String KEY_REF = PairingKeys.KEY_REF;

    public static WebOsSettings of(Device device, DeviceSecrets secrets) {
        Map<String, String> settings = device.adapterSettings(ADAPTER_ID);
        PairingKeys keys = keys(secrets);
        return new WebOsSettings(keys.referenceOf(device), keys.keyOf(device),
                blankToNull(settings.get(WakeOnLanSettings.MAC_ADDRESS)),
                "true".equals(settings.get(WakeOnLanSettings.MAC_ADDRESS_MANUAL)));
    }

    static PairingKeys keys(DeviceSecrets secrets) {
        return new PairingKeys(PairingKeys.Family.WEBOS, secrets);
    }

    static String secretName(String keyRef) {
        return PairingKeys.Family.WEBOS.secretName(keyRef);
    }

    @Override
    public String toString() {
        return "WebOsSettings[keyRef=" + keyRef + ", clientKey=" + (clientKey == null ? "none" : "stored")
                + ", macAddress=" + macAddress + ", macAddressManual=" + macAddressManual + "]";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
