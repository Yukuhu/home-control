package dev.andre.homecontrol.adapters.tizen;

import dev.andre.homecontrol.adapters.net.InsecureTls;
import dev.andre.homecontrol.adapters.support.DurationText;
import dev.andre.homecontrol.adapters.support.PairingKeys;
import dev.andre.homecontrol.adapters.tizen.protocol.TizenChannel;
import dev.andre.homecontrol.adapters.tizen.protocol.TizenDeviceInfo;
import dev.andre.homecontrol.adapters.tizen.protocol.TizenRemoteConnection;
import dev.andre.homecontrol.adapters.tizen.protocol.TizenRest;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceSecrets;
import dev.andre.homecontrol.core.PromptPairing;
import dev.andre.homecontrol.core.PromptPairingResult;

import java.io.IOException;
import java.net.http.HttpClient;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * "Allow Home Control?" on the TV: connect without a token and keep the token the TV hands out. A TV whose device info
 * knows no tokens, a set from before 2018, is asked over ws, and its settings say so for the sessions to come.
 */
public class TizenPairing implements PromptPairing {

    private final TizenProperties properties;
    private final DeviceEnrollment enrollment;
    private final PairingKeys keys;
    private final HttpClient http;
    private final TizenRest rest;

    public TizenPairing(TizenProperties properties, DeviceEnrollment enrollment, DeviceSecrets secrets) {
        this.properties = properties;
        this.enrollment = enrollment;
        this.keys = TizenSettings.keys(secrets);
        this.http = InsecureTls.httpClient(properties.connectTimeout());
        this.rest = new TizenRest(http, properties.protocol());
    }

    @Override
    public String adapterId() {
        return TizenAdapter.ADAPTER_ID;
    }

    @Override
    public String displayName() {
        return "Samsung TV";
    }

    @Override
    public String instructions() {
        return "The TV asks whether to allow \"" + properties.clientName() + "\". Choose Allow with the TV remote within "
                + DurationText.of(properties.pairingTimeout()) + ".";
    }

    @Override
    public PromptPairingResult pair(String host, String name) {
        Optional<TizenDeviceInfo> info = rest.deviceInfo(host);
        // Only the TV's own word opens the channel in clear: one that says nothing is asked over TLS.
        TizenChannel channel = info.map(TizenDeviceInfo::channel).orElse(TizenChannel.WSS);
        try (TizenRemoteConnection connection = TizenRemoteConnection.open(http, host, properties.protocol(), channel,
                null, reason -> { })) {
            return switch (connection.awaitAuthorization(properties.pairingTimeout())) {
                case CONNECTED -> {
                    String token = connection.token().orElse(null);
                    // Asked of the TV before the token is stored, which happens with the device's save, under the
                    // registry lock.
                    String deviceName = name != null && !name.isBlank() ? name.trim()
                            : info.or(() -> rest.deviceInfo(host)).map(TizenDeviceInfo::name)
                                    .filter(n -> !n.isBlank()).orElse("Samsung TV");
                    yield new PromptPairingResult.Paired(enrollment.attach(host, deviceName, DeviceKind.TIZEN,
                            TizenAdapter.ADAPTER_ID, current -> settings(current, channel, token)));
                }
                case UNAUTHORIZED -> new PromptPairingResult.Declined("The TV declined the connection request");
                case NO_ANSWER -> new PromptPairingResult.Failed("Nobody allowed the connection on the TV within "
                        + DurationText.of(properties.pairingTimeout()) + "; try again");
            };
        } catch (IOException e) {
            return new PromptPairingResult.Failed("Could not reach a Samsung TV at " + host + ": " + e.getMessage());
        }
    }

    /**
     * Under the registry lock: paired over {@code channel}, and the token the TV handed out, if any, stored under the
     * entry's reference. A set without tokens takes the place of one that had a token at this address, so the entry
     * lets go of that; a start removes the tokens no entry names.
     */
    private Map<String, String> settings(Map<String, String> current, TizenChannel channel, String token) {
        Map<String, String> settings = new LinkedHashMap<>();
        settings.put(TizenSettings.PAIRED_KEY, "true");
        settings.put(TizenSettings.CHANNEL_KEY, channel.scheme());
        if (token != null) {
            settings.put(TizenSettings.KEY_REF, keys.storePaired(current, token));
        } else if (channel == TizenChannel.WS && current.containsKey(TizenSettings.KEY_REF)) {
            // Blank, because the enrollment adds these settings to the entry's own. The token itself stays for now:
            // an older version may have given another entry the same reference.
            settings.put(TizenSettings.KEY_REF, "");
        }
        return settings;
    }
}
