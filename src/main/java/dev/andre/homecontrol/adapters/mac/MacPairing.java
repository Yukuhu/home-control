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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * "Allow Home Control?" on the Mac: asks over a short connection of its own, trusting whatever certificate the Mac
 * presents (trust on first use), and registers the Mac with the client key it hands out, stored as a device secret,
 * and that certificate's fingerprint as the pin every later connection requires. Never throws: every outcome is a
 * {@link PromptPairingResult}, and none repeats the client key.
 */
public class MacPairing implements PromptPairing {

    private static final Logger log = LoggerFactory.getLogger(MacPairing.class);
    private static final String DEFAULT_DEVICE_NAME = "Mac Media Center";
    /** Ends every failure the user can simply retry. */
    private static final String TRY_AGAIN = "; try again";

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
     * certificate of the one Mac it reached, and its thread ends once it is shut down. Pairing is over once the key is
     * in hand: its connection is closed before the key is stored and the Mac enrolled, so a slow or failing save
     * never keeps it open.
     */
    @Override
    public PromptPairingResult pair(String host, String name) {
        String typed = name == null || name.isBlank() ? "" : name.trim();
        PinnedTls.CapturingClient tls = null;
        MacConnection connection = null;
        Paired paired;
        Optional<String> fingerprint;
        try {
            tls = PinnedTls.capturingClient(properties.connectTimeout());
            connection = MacConnection.open(tls.httpClient(), host, properties.options(), NOTHING_TO_FOLLOW);
            paired = connection.pair(new Hello(MacAdapter.HC_VERSION, List.of(Hello.FEATURE_CONTROL), typed,
                    null), properties.pairingTimeout());
            fingerprint = tls.lastFingerprint();
        } catch (MacPairingException e) {
            return switch (e.reason()) {
                case DECLINED -> new PromptPairingResult.Declined("The Mac declined the pairing request");
                case TIMED_OUT -> timedOut(e);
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
            log.warn("Pairing with the Mac at {} failed unexpectedly", host, e);
            return new PromptPairingResult.Failed("Could not pair with the Mac at " + host + TRY_AGAIN);
        } finally {
            if (connection != null) {
                connection.close();
            }
            if (tls != null) {
                // shutdown(), not close(): close() would wait for the pairing connection's close handshake.
                tls.httpClient().shutdown();
            }
        }
        if (fingerprint.isEmpty()) {
            return new PromptPairingResult.Failed(
                    "The Mac at " + host + " presented no certificate to pin" + TRY_AGAIN);
        }
        return save(host, deviceName(typed, paired), paired.clientKey(), fingerprint.get());
    }

    /**
     * Enrolls the Mac and stores the key with its entry, under the registry lock; a key that no entry names after a
     * failure is removed again.
     */
    private PromptPairingResult save(String host, String deviceName, String clientKey, String fingerprint) {
        AtomicReference<String> stored = new AtomicReference<>();
        try {
            Device device = enrollment.attach(host, deviceName, DeviceKind.MAC, MacSettings.ADAPTER_ID, current -> {
                String keyRef = keys.storePaired(current, clientKey);
                stored.set(keyRef);
                return Map.of(MacSettings.KEY_REF, keyRef, MacSettings.FINGERPRINT, fingerprint);
            });
            return new PromptPairingResult.Paired(device);
        } catch (RuntimeException e) {
            log.warn("Could not save the pairing with the Mac at {}", host, e);
            discardUnused(stored.get());
            return new PromptPairingResult.Failed("Could not save the pairing: " + e.getMessage());
        }
    }

    private void discardUnused(String keyRef) {
        if (keyRef == null) {
            return;
        }
        try {
            keys.discardUnused(keyRef, devices.devices());
        } catch (RuntimeException e) {
            log.warn("Could not remove the unused key of a failed pairing", e);
        }
    }

    /** Only Home Control's own wait has a timeout to quote: the Mac's prompt may close sooner. */
    private PromptPairingResult timedOut(MacPairingException e) {
        if (e.byTheMac()) {
            return new PromptPairingResult.Failed("Nobody pressed OK on the Mac in time" + TRY_AGAIN);
        }
        return new PromptPairingResult.Failed("Nobody pressed OK on the Mac within "
                + DurationText.of(properties.pairingTimeout()) + TRY_AGAIN);
    }

    private static PromptPairingResult refused(MacProtocolException e) {
        return new PromptPairingResult.Failed("The Mac refused the pairing: " + e.getMessage() + TRY_AGAIN);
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
