package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.mac.protocol.Hello;
import dev.andre.homecontrol.adapters.mac.protocol.MacConnection;
import dev.andre.homecontrol.adapters.mac.protocol.MacPairingException;
import dev.andre.homecontrol.adapters.mac.protocol.MacProtocolException;
import dev.andre.homecontrol.adapters.mac.protocol.MacState;
import dev.andre.homecontrol.adapters.mac.protocol.Paired;
import dev.andre.homecontrol.adapters.net.PinnedTls;
import dev.andre.homecontrol.adapters.support.DurationText;
import dev.andre.homecontrol.adapters.support.PairingKeys;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.DeviceSecrets;
import dev.andre.homecontrol.core.PromptPairing;
import dev.andre.homecontrol.core.PromptPairingResult;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * "Allow Home Control?" on the Mac: asks over a short connection of its own, trusting whatever certificate the Mac
 * presents (trust on first use), and registers the Mac with the client key it hands out, stored as a device secret,
 * and that certificate's fingerprint as the pin every later connection requires. Never throws: every outcome is a
 * {@link PromptPairingResult}, and none repeats the client key.
 */
public class MacPairing implements PromptPairing {

    private static final String DEFAULT_DEVICE_NAME = "Mac Media Center";

    /** The Mac sends state only on a welcomed connection, and this one is closed as soon as pairing ends. */
    private static final MacConnection.Listener NOTHING_TO_FOLLOW = new MacConnection.Listener() {
        @Override
        public void onState(MacState state) {
            // Not sent while pairing.
        }

        @Override
        public void onClosed(String reason) {
            // A close while waiting fails the pairing request itself.
        }
    };

    private final MacProperties properties;
    private final DeviceQueries devices;
    private final DeviceEnrollment enrollment;
    private final PairingKeys keys;

    public MacPairing(MacProperties properties, DeviceQueries devices, DeviceEnrollment enrollment,
                      DeviceSecrets secrets) {
        this.properties = properties;
        this.devices = devices;
        this.enrollment = enrollment;
        this.keys = MacSettings.keys(secrets);
    }

    @Override
    public String adapterId() {
        return MacSettings.ADAPTER_ID;
    }

    @Override
    public String displayName() {
        return DEFAULT_DEVICE_NAME;
    }

    @Override
    public String instructions() {
        return "The Mac asks whether to allow Home Control. Press OK on its remote within "
                + DurationText.of(properties.pairingTimeout()) + ".";
    }

    /**
     * Blocks until the user answers on the Mac or the pairing timeout elapses. A client per call: it remembers the
     * certificate of the one Mac it reached, and its thread ends once it is shut down.
     */
    @Override
    public PromptPairingResult pair(String host, String name) {
        String typed = name == null || name.isBlank() ? "" : name.trim();
        PinnedTls.CapturingClient tls = null;
        MacConnection connection = null;
        try {
            tls = PinnedTls.capturingClient(properties.connectTimeout());
            connection = MacConnection.open(tls.httpClient(), host, properties.options(), NOTHING_TO_FOLLOW);
            Paired paired = connection.pair(new Hello(MacAdapter.HC_VERSION, List.of(Hello.FEATURE_CONTROL), typed,
                    null), properties.pairingTimeout());
            Optional<String> fingerprint = tls.lastFingerprint();
            if (fingerprint.isEmpty()) {
                return new PromptPairingResult.Failed(
                        "The Mac at " + host + " presented no certificate to pin; try again");
            }
            String keyRef = keys.storePaired(devices.devices(), host, paired.clientKey());
            Device device = enrollment.attach(host, deviceName(typed, paired), DeviceKind.MAC,
                    MacSettings.ADAPTER_ID, Map.of(MacSettings.KEY_REF, keyRef, MacSettings.FINGERPRINT,
                            fingerprint.get()));
            return new PromptPairingResult.Paired(device);
        } catch (MacPairingException e) {
            return switch (e.reason()) {
                case DECLINED -> new PromptPairingResult.Declined("The Mac declined the pairing request");
                case TIMED_OUT -> new PromptPairingResult.Failed("Nobody pressed OK on the Mac within "
                        + DurationText.of(properties.pairingTimeout()) + "; try again");
                case BUSY -> new PromptPairingResult.Failed(
                        "The Mac is already showing a pairing request; answer it on the TV and try again");
                // Not expected while pairing: this hello carries no key, and this client pins nothing.
                case UNPAIRED, CERTIFICATE_CHANGED -> refused(e);
            };
        } catch (MacProtocolException e) {
            return refused(e);
        } catch (IOException e) {
            return new PromptPairingResult.Failed(
                    "Could not reach a Mac Media Center at " + host + ": " + e.getMessage());
        } catch (RuntimeException e) {
            return new PromptPairingResult.Failed("Could not save the pairing: " + e.getMessage());
        } finally {
            if (connection != null) {
                connection.close();
            }
            if (tls != null) {
                // shutdown(), not close(): close() would wait for the pairing connection's close handshake.
                tls.httpClient().shutdown();
            }
        }
    }

    private static PromptPairingResult refused(MacProtocolException e) {
        return new PromptPairingResult.Failed("The Mac refused the pairing: " + e.getMessage() + "; try again");
    }

    /** The name typed in Setup, else the Mac's own, else a generic one. */
    private static String deviceName(String typed, Paired paired) {
        if (!typed.isEmpty()) {
            return typed;
        }
        if (paired.name() != null && !paired.name().isBlank()) {
            return paired.name().trim();
        }
        return DEFAULT_DEVICE_NAME;
    }
}
