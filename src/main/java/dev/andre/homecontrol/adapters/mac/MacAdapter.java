package dev.andre.homecontrol.adapters.mac;

import dev.andre.homecontrol.adapters.support.PairingKeys;
import dev.andre.homecontrol.adapters.support.SessionRegistry;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceAdapter;
import dev.andre.homecontrol.core.DeviceHandle;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceRegistry;
import dev.andre.homecontrol.core.DeviceSecrets;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.ForegroundAppReporting;
import dev.andre.homecontrol.core.LearnedSettings;

import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Mac Media Centers over protocol v1 (ADR 0009; Mac Media Center design §14.1, in the MMC repository). Devices are
 * added by address on the setup page through {@link MacPairing}; there is no discovery. The client key is a device
 * secret named by a reference in the device's adapter settings, next to the certificate fingerprint pinned at
 * pairing. The registry is only read here.
 */
public class MacAdapter implements DeviceAdapter {

    /** What HC says it is in {@code hello}: the version of the running build, or "dev" outside a packaged one. */
    static final String HC_VERSION = Optional.ofNullable(MacAdapter.class.getPackage().getImplementationVersion())
            .orElse("dev");

    private final MacProperties properties;
    private final DeviceRegistry registry;
    private final DeviceSecrets secrets;
    private final PairingKeys keys;
    private final SessionRegistry<MacSession> sessions = new SessionRegistry<>();
    private final MacContent content;

    public MacAdapter(MacProperties properties, DeviceRegistry registry, DeviceSecrets secrets) {
        this(properties, registry, secrets, MacContent.NONE);
    }

    /** With {@code content}, a Mac that lists {@code feed.v1} and {@code requests.v1} gets the rows and may play. */
    MacAdapter(MacProperties properties, DeviceRegistry registry, DeviceSecrets secrets, MacContent content) {
        this.properties = properties;
        this.registry = registry;
        this.secrets = secrets;
        this.keys = MacSettings.keys(secrets);
        this.content = content;
    }

    @Override
    public String id() {
        return MacSettings.ADAPTER_ID;
    }

    @Override
    public DeviceKind kind() {
        return DeviceKind.MAC;
    }

    /** The Mac pushes a {@code state} message on every change of app. */
    @Override
    public ForegroundAppReporting foregroundAppReporting(Device device) {
        return ForegroundAppReporting.LIVE;
    }

    @Override
    public Set<Capability> capabilities(Device device) {
        return EnumSet.of(Capability.REMOTE_KEYS, Capability.APP_LINK, Capability.JELLYFIN_WEB);
    }

    @Override
    public DeviceHandle connect(Device device, Consumer<DeviceState> onChange) {
        MacSession session = sessions.open(device.id(), onClose -> new MacSession(device, properties,
                MacTimings.from(properties), HC_VERSION, registry, secrets, content, onChange, onClose));
        session.start();
        return session;
    }

    /** A Mac session learns nothing to store: its key and pin come only from pairing. */
    @Override
    public DeviceHandle connect(Device device, Consumer<DeviceState> onChange, LearnedSettings learned) {
        return connect(device, onChange);
    }

    @Override
    public void forget(Device device) {
        keys.forget(device, registry.findAll());
    }
}
