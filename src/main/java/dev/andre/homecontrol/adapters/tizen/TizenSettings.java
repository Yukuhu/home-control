package dev.andre.homecontrol.adapters.tizen;

import dev.andre.homecontrol.adapters.support.PairingKeys;
import dev.andre.homecontrol.adapters.tizen.protocol.TizenChannel;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceSecrets;
import dev.andre.homecontrol.core.WakeOnLanSettings;

import java.util.Map;

/**
 * Under {@code adapters.tizen}: {@code paired=true} once the user allowed us (older firmware issues
 * no token, so the flag, not the token, says whether connecting is allowed), the reference naming the
 * token's device secret if the TV issued one, how the TV takes its remote-control channel as it said at the pairing
 * ({@code channel=ws|wss}), and the Wake-on-LAN MAC. An entry from before the channel was stored has none and means
 * {@code wss}, and so does every entry with a token, whatever it says: a token never crosses the network in clear.
 * Before 2B the token sat here as {@code token}; {@code PromptPairingKeys} moves it at startup, whatever modules are
 * on. The token is a credential: never logged, never shown.
 */
public record TizenSettings(String keyRef, String token, boolean paired, TizenChannel channel, String macAddress,
                            boolean macAddressManual) {

    public static final String ADAPTER_ID = "tizen";
    static final String KEY_REF = PairingKeys.KEY_REF;
    static final String PAIRED_KEY = "paired";
    static final String CHANNEL_KEY = "channel";

    public static TizenSettings of(Device device, DeviceSecrets secrets) {
        Map<String, String> settings = device.adapterSettings(ADAPTER_ID);
        PairingKeys keys = keys(secrets);
        String token = keys.keyOf(device);
        boolean clear = token == null && TizenChannel.WS.scheme().equals(settings.get(CHANNEL_KEY));
        return new TizenSettings(keys.referenceOf(device), token, "true".equals(settings.get(PAIRED_KEY)),
                clear ? TizenChannel.WS : TizenChannel.WSS, blankToNull(settings.get(WakeOnLanSettings.MAC_ADDRESS)),
                "true".equals(settings.get(WakeOnLanSettings.MAC_ADDRESS_MANUAL)));
    }

    static PairingKeys keys(DeviceSecrets secrets) {
        return new PairingKeys(PairingKeys.Family.TIZEN, secrets);
    }

    static String secretName(String keyRef) {
        return PairingKeys.Family.TIZEN.secretName(keyRef);
    }

    @Override
    public String toString() {
        return "TizenSettings[keyRef=" + keyRef + ", token=" + (token == null ? "none" : "stored") + ", paired=" + paired
                + ", channel=" + channel.scheme() + ", macAddress=" + macAddress + ", macAddressManual="
                + macAddressManual + "]";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
