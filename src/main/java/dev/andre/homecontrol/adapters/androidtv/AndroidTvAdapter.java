package dev.andre.homecontrol.adapters.androidtv;

import dev.andre.homecontrol.adapters.androidtv.protocol.ClientCertificate;
import dev.andre.homecontrol.adapters.support.SessionRegistry;
import dev.andre.homecontrol.core.AdapterDiscovery;
import dev.andre.homecontrol.core.Action;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceAdapter;
import dev.andre.homecontrol.core.DeviceHandle;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DeviceStatus;
import dev.andre.homecontrol.core.DiscoveredDevice;
import dev.andre.homecontrol.core.ForegroundAppReporting;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;

import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/** Android TV Remote v2: the Shield and every other Android TV / Google TV box. */
public class AndroidTvAdapter implements DeviceAdapter, AdapterDiscovery {

    public static final String ADAPTER_ID = AndroidTvSettings.ADAPTER_ID;

    private static final Logger log = LoggerFactory.getLogger(AndroidTvAdapter.class);

    private final CertificateStore certificates;
    private final AndroidTvProperties properties;
    private final MdnsDiscovery discovery;
    private final Relocation relocation;
    private final SessionRegistry<AndroidTvSession> sessions = new SessionRegistry<>();

    /** {@code events} hears of a paired device found at a new address ({@link Relocation}). */
    public AndroidTvAdapter(CertificateStore certificates, AndroidTvProperties properties,
                            MdnsDiscovery discovery, ApplicationEventPublisher events) {
        this.certificates = certificates;
        this.properties = properties;
        this.discovery = discovery;
        this.relocation = new Relocation(certificates, Math.toIntExact(properties.staleTimeout().toMillis()), events,
                () -> sessions.matching(session -> true));
        discovery.onAnnounced(this::announced);
    }

    /**
     * A device that announces itself is back: its session reconnects now instead of waiting out the backoff. Unless a
     * session registered at that address is connected, {@link Relocation} does the same in the background for one
     * registered by a name that resolves there, and looks for a paired device that moved there.
     */
    private void announced(DiscoveredDevice found) {
        List<AndroidTvSession> here = sessions.matching(session -> session.host().equalsIgnoreCase(found.host()));
        here.forEach(AndroidTvSession::reconnectNow);
        if (here.stream().noneMatch(AndroidTvSession::connected)) {
            relocation.announced(found);
        }
    }

    /**
     * A session that lost its device, or could not reach it, has it looked for where Android TVs announced themselves.
     */
    private void reportingLoss(Device device, Consumer<DeviceState> onChange, DeviceState state) {
        onChange.accept(state);
        if (state.status() == DeviceStatus.DISCONNECTED || state.status() == DeviceStatus.UNPAIRED) {
            relocation.lost(device.id(), discovery.devices());
        }
    }

    /** A wrong keystore password must stop startup loudly, not look like "no devices paired". */
    @PostConstruct
    public void verifyCredentialStore() {
        certificates.verifyReadable();
    }

    @Override
    public String id() {
        return ADAPTER_ID;
    }

    @Override
    public DeviceKind kind() {
        return DeviceKind.ANDROID_TV;
    }

    /** The keystore alias is the device id; moving the entry would orphan the pairing. */
    @Override
    public boolean credentialsBoundToDeviceId() {
        return true;
    }

    /** The Remote v2 protocol pushes the current app package. */
    @Override
    public ForegroundAppReporting foregroundAppReporting(Device device) {
        return ForegroundAppReporting.LIVE;
    }

    @Override
    public Set<Capability> capabilities(Device device) {
        return EnumSet.of(Capability.REMOTE_KEYS, Capability.APP_LINK, Capability.ANDROID_APPS);
    }

    @Override
    public DeviceHandle connect(Device device, Consumer<DeviceState> onChange) {
        Optional<ClientCertificate> credential = certificates.load(AndroidTvSettings.certificateAlias(device));
        if (credential.isEmpty()) {
            // Load-only: pairing is the only flow allowed to create a credential (v0.3).
            DeviceState unpaired = DeviceState.unpaired();
            onChange.accept(unpaired);
            return new UnpairedHandle(unpaired);
        }
        AndroidTvSession session = sessions.open(device.id(), onClose -> new AndroidTvSession(device,
                credential.get(), properties, state -> reportingLoss(device, onChange, state), onClose));
        session.start();
        return session;
    }

    @Override
    public void forget(Device device) {
        certificates.delete(AndroidTvSettings.certificateAlias(device));
    }

    /**
     * A key that no Android TV entry names, left by a pairing whose device was never enrolled or by an older version
     * that saved the key before the device answered, is removed.
     */
    @Override
    public void retainCredentials(List<Device> registered) {
        Set<String> named = registered.stream()
                .filter(device -> device.adapters().containsKey(ADAPTER_ID))
                .map(AndroidTvSettings::certificateAlias)
                .collect(Collectors.toSet());
        certificates.retainOnly(named).forEach(alias ->
                log.info("Removed the Android TV pairing key {} from the keystore: no device in devices.json uses it",
                        alias));
    }

    @Override
    public void validate(Device device) {
        try {
            AndroidTvSettings.of(device);
        } catch (IllegalArgumentException _) {
            throw new IllegalArgumentException("androidtv port must be an integer between 1 and 65535");
        }
    }

    @Override
    public List<DiscoveredDevice> discovered() {
        return discovery.devices();
    }

    /** A registered device whose credential is gone: visible, controllable only after re-pairing. */
    private record UnpairedHandle(DeviceState state) implements DeviceHandle {

        @Override
        public void execute(Action action) {
            throw new DeviceOfflineException("This device must be paired again before it can be controlled");
        }

        @Override
        public void close() {
            // No connection was opened for this handle; pairing must be restored first.
        }
    }
}
