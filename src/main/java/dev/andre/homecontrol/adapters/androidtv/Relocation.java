package dev.andre.homecontrol.adapters.androidtv;

import dev.andre.homecontrol.adapters.androidtv.protocol.ClientCertificate;
import dev.andre.homecontrol.adapters.androidtv.protocol.TlsSockets;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceMovedEvent;
import dev.andre.homecontrol.core.DiscoveredDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Follows a paired Android TV to a new address. A device is tried at an address with a TLS connection pinned to the
 * certificate its pairing stored, made with its own key. A handshake that succeeds proves the device answers there,
 * and a {@link DeviceMovedEvent} moves it; one that fails or meets another certificate proves nothing and changes
 * nothing. The app keeps nothing stable from an announcement to tell the devices apart by (its name is the TV's own,
 * which can be changed or repeated, and its TXT record, which may name the TV's Bluetooth address, is not read), so
 * every candidate is tried.
 *
 * <p>A paired device is looked for at an address when an Android TV announces itself there ({@link #announced}), and
 * when its own session loses it or cannot reach it, at every address the discovery lists ({@link #lost}): a TV whose
 * address changed announces itself at once, often before its old connection is seen dead. Since such a session fails
 * again and again, the second looks for a device at an address at most once every {@link #LOOK_AGAIN_AFTER}.
 *
 * <p>A device is at an address when its registered host is that address, or a name that resolves to it; it has not
 * moved, and an announcement there brings its session back at once. Nothing is tried at an address where a device is
 * connected, nor for a device with the certificate of a device registered at that address (two entries of one device,
 * which pairing a moved TV again made in an older version).
 *
 * <p>Each check runs on a virtual thread of its own, so neither the mDNS thread nor a session's loop waits on DNS or
 * the network, and the registry is not locked while it talks to them. A device being tried at an address is not tried
 * there again until that try ends.
 */
final class Relocation {

    private static final Duration LOOK_AGAIN_AFTER = Duration.ofMinutes(5);

    private static final Logger log = LoggerFactory.getLogger(Relocation.class);
    private static final String THREAD_NAME = "androidtv-relocation";

    private final CertificateStore certificates;
    private final int handshakeTimeoutMillis;
    private final ApplicationEventPublisher events;
    private final Supplier<List<AndroidTvSession>> sessions;
    /** The tries running. */
    private final Set<Attempt> trying = ConcurrentHashMap.newKeySet();
    /** When {@link #lost} last tried a device at an address, in {@link System#nanoTime()}. */
    private final Map<Attempt, Long> lookedFor = new ConcurrentHashMap<>();

    /** A device tried at an address, written in lower case. */
    private record Attempt(String address, String deviceId) {

        Attempt(DiscoveredDevice found, Device device) {
            this(found.host().toLowerCase(Locale.ROOT), device.id());
        }
    }

    /** {@code sessions} lists the adapter's open sessions. */
    Relocation(CertificateStore certificates, int handshakeTimeoutMillis, ApplicationEventPublisher events,
               Supplier<List<AndroidTvSession>> sessions) {
        this.certificates = certificates;
        this.handshakeTimeoutMillis = handshakeTimeoutMillis;
        this.events = events;
        this.sessions = sessions;
    }

    /**
     * An Android TV announced itself at {@code found}, and no session registered at that very address is connected.
     * In the background, brings back the sessions registered there by a name that resolves to it, and unless one of
     * them is connected, tries the paired devices that may have moved there.
     */
    void announced(DiscoveredDevice found) {
        inBackground(found.host(), () -> {
            Addresses addresses = new Addresses();
            List<AndroidTvSession> open = sessions.get();
            List<AndroidTvSession> here = here(found, open, addresses);
            here.stream()
                    .filter(session -> !session.host().equalsIgnoreCase(found.host()))
                    .forEach(AndroidTvSession::reconnectNow);
            if (here.stream().noneMatch(AndroidTvSession::connected)) {
                tryEach(found, candidates(open, here));
            }
        });
    }

    /**
     * The session of {@code deviceId} lost its device or could not reach it: tries the device at each address in
     * {@code listed}, what the discovery lists, unless it was tried there in the last {@link #LOOK_AGAIN_AFTER}, until
     * it answers at one.
     */
    void lost(String deviceId, List<DiscoveredDevice> listed) {
        if (listed.isEmpty()) {
            return;
        }
        inBackground("an address the discovery lists", () -> {
            Addresses addresses = new Addresses();
            List<AndroidTvSession> open = sessions.get();
            for (DiscoveredDevice found : listed) {
                List<AndroidTvSession> here = here(found, open, addresses);
                List<Device> lostHere = here.stream().anyMatch(AndroidTvSession::connected) ? List.of()
                        : candidates(open, here).stream()
                                .filter(device -> device.id().equals(deviceId) && due(new Attempt(found, device)))
                                .toList();
                if (tryEach(found, lostHere)) {
                    return;
                }
            }
        });
    }

    private static void inBackground(String where, Runnable check) {
        Thread.ofVirtual().name(THREAD_NAME).start(() -> {
            try {
                check.run();
            } catch (RuntimeException e) {
                log.warn("Could not check whether a paired Android TV moved to {}", where, e);
            }
        });
    }

    /** The sessions registered at {@code found}'s address, or at a name that resolves to it. */
    private static List<AndroidTvSession> here(DiscoveredDevice found, List<AndroidTvSession> open,
                                               Addresses addresses) {
        List<InetAddress> announced = addresses.of(found.host());
        return open.stream()
                .filter(session -> session.host().equalsIgnoreCase(found.host())
                        || !Collections.disjoint(addresses.of(session.host()), announced))
                .toList();
    }

    /** The paired devices neither connected nor {@code here}, but for one with the certificate of one here. */
    private static List<Device> candidates(List<AndroidTvSession> open, List<AndroidTvSession> here) {
        Set<String> registeredHere = here.stream()
                .map(session -> fingerprint(session.device()))
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        return open.stream()
                .filter(session -> !session.connected() && !here.contains(session))
                .map(AndroidTvSession::device)
                .filter(device -> fingerprint(device) != null && !registeredHere.contains(fingerprint(device)))
                .toList();
    }

    /** True, and recorded, when {@code attempt} was not made in the last {@link #LOOK_AGAIN_AFTER}. */
    private boolean due(Attempt attempt) {
        long now = System.nanoTime();
        lookedFor.values().removeIf(at -> now - at >= LOOK_AGAIN_AFTER.toNanos());
        return lookedFor.putIfAbsent(attempt, now) == null;
    }

    /**
     * Tries each of {@code candidates} at {@code found} until one answers, and reports that one moved there. True when
     * one did.
     */
    private boolean tryEach(DiscoveredDevice found, List<Device> candidates) {
        for (Device device : candidates) {
            Attempt attempt = new Attempt(found, device);
            if (!trying.add(attempt)) {
                continue;
            }
            try {
                if (answers(device, found)) {
                    events.publishEvent(new DeviceMovedEvent(device.id(), AndroidTvSettings.ADAPTER_ID,
                            device.host(), found.host(),
                            Map.of(AndroidTvSettings.PORT_KEY, String.valueOf(found.port())),
                            Map.of(AndroidTvSettings.FINGERPRINT, fingerprint(device))));
                    return true;
                }
            } finally {
                trying.remove(attempt);
            }
        }
        return false;
    }

    /** True when the TLS handshake at {@code found}, pinned to the device's certificate, succeeds with its key. */
    private boolean answers(Device device, DiscoveredDevice found) {
        Optional<ClientCertificate> credential = certificates.load(AndroidTvSettings.certificateAlias(device));
        if (credential.isEmpty()) {
            return false;
        }
        try (SSLSocket _ = TlsSockets.connect(found.host(), found.port(), credential.get(), handshakeTimeoutMillis,
                fingerprint(device))) {
            return true;
        } catch (IOException e) {
            log.debug("{} does not answer at {}:{} ({})", device.id(), found.host(), found.port(), e.getMessage());
            return false;
        }
    }

    private static String fingerprint(Device device) {
        return device.adapterSettings(AndroidTvSettings.ADAPTER_ID).get(AndroidTvSettings.FINGERPRINT);
    }

    /**
     * The addresses of hosts, each looked up once per check. A literal address is only parsed; a name that does not
     * resolve has none.
     */
    private static final class Addresses {

        private final Map<String, List<InetAddress>> resolved = new HashMap<>();

        List<InetAddress> of(String host) {
            return resolved.computeIfAbsent(host.toLowerCase(Locale.ROOT), Addresses::lookUp);
        }

        private static List<InetAddress> lookUp(String host) {
            try {
                return List.of(InetAddress.getAllByName(host));
            } catch (UnknownHostException _) {
                return List.of();
            }
        }
    }
}
