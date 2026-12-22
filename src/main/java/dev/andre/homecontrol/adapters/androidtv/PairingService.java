package dev.andre.homecontrol.adapters.androidtv;

import dev.andre.homecontrol.adapters.androidtv.protocol.ClientCertificate;
import dev.andre.homecontrol.adapters.androidtv.protocol.PairingResult;
import dev.andre.homecontrol.adapters.androidtv.protocol.PairingSession;
import dev.andre.homecontrol.core.CodePairing;
import dev.andre.homecontrol.core.CodePairingOutcome;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.storage.DataDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Holds the one in-flight pairing attempt.
 *
 * <p>A failed attempt always ends the session: the device shows a brand new code next
 * time, so there is nothing to retry into (spec §5.2).
 *
 * <p>An attempt checks one code. A code sent twice, as a double click does, gets the first
 * submit's answer, whether the second arrives while the first is checked or after it.
 *
 * <p>A new credential stays in memory until the device accepts the code: only a pairing that succeeds saves a key
 * in the keystore, so a mistyped address or an abandoned attempt leaves none behind.
 *
 * <p>A pairing proves which device it reached: the device's server certificate. One that a registered Android TV
 * already has is that device, at a new address or at its own, so the pairing lands on its entry (see {@code land}).
 */
public class PairingService implements CodePairing {

    /** The pairing port. The command channel is {@link AndroidTvSettings#DEFAULT_PORT}. */
    public static final int PAIRING_PORT = 6467;
    /** The common name of the client certificate a pairing creates. */
    private static final String CLIENT_NAME = "shield-remote";

    private static final Logger log = LoggerFactory.getLogger(PairingService.class);

    private final CertificateStore certificates;
    private final DeviceEnrollment enrollment;
    private final DeviceQueries devices;
    private final DataDirectory dataDirectory;
    private final Function<String, Optional<InetAddress>> resolver;

    /**
     * One in-flight attempt's state, captured atomically. {@code submit()} reads this
     * reference exactly once into a local, so a concurrent {@code begin()} — which replaces
     * it with a brand new {@code Attempt} rather than mutating fields in place — can never
     * leave {@code submit()} working off a mix of the old attempt's session and the new
     * attempt's credential/host/name. Whoever takes an attempt out of here closes its session,
     * so every session is closed exactly once, and an attempt that ends only ever clears itself.
     */
    private final AtomicReference<Attempt> attempt = new AtomicReference<>();
    /**
     * The attempt {@code begin()} installed last, kept once it has ended so the same code sent again gets its answer.
     * Only {@code begin()} and {@code cancel()} change it: an older attempt that ends late answers on itself alone.
     */
    private final AtomicReference<Attempt> latest = new AtomicReference<>();

    public PairingService(CertificateStore certificates, DeviceEnrollment enrollment, DeviceQueries devices,
                          DataDirectory dataDirectory) {
        this(certificates, enrollment, devices, dataDirectory, PairingService::lookUp);
    }

    /** {@code resolver} looks a host up; a parameter only so tests can give names addresses of their own. */
    PairingService(CertificateStore certificates, DeviceEnrollment enrollment, DeviceQueries devices,
                   DataDirectory dataDirectory, Function<String, Optional<InetAddress>> resolver) {
        this.certificates = certificates;
        this.enrollment = enrollment;
        this.devices = devices;
        this.dataDirectory = dataDirectory;
        this.resolver = resolver;
    }

    /** A literal address is only parsed; a name is looked up, which happens only while pairing. */
    private static Optional<InetAddress> lookUp(String host) {
        try {
            return Optional.of(InetAddress.getByName(host));
        } catch (UnknownHostException _) {
            return Optional.empty();
        }
    }

    @Override
    public void begin(String host, String name, String announcedName) throws IOException {
        begin(host, PAIRING_PORT, name, announcedName);
    }

    /** For a device that was not discovered; see {@link #begin(String, int, String, String)}. */
    public void begin(String host, int port, String name) throws IOException {
        begin(host, port, name, null);
    }

    /** Port is a parameter only so tests can point at an in-process fake device. */
    void begin(String host, int port, String name, String announcedName) throws IOException {
        cancel();
        dataDirectory.verifyWritable();
        ClientCertificate credential = storedFor(host).orElseGet(() -> ClientCertificate.generate(CLIENT_NAME));

        PairingSession starting = new PairingSession(host, port, credential);
        try {
            starting.start();
        } catch (IOException | RuntimeException e) {
            // Nothing has taken ownership of the session yet, so nothing else will ever
            // close it — and this is the most-exercised error path in the app.
            starting.close();
            throw e;
        }
        install(new Attempt(starting, credential, host, given(name).orElse(null), given(announcedName).orElse(host)));
    }

    private static Optional<String> given(String name) {
        return Optional.ofNullable(name).filter(some -> !some.isBlank());
    }

    /**
     * The key a pairing at {@code host} reuses: that of the Android TV registered at this host, compared as text
     * (ignoring case) and never resolved, or else the one under the id this host gives (left by a lost
     * {@code devices.json}), unless a device that moved away keeps that id, as that key is the other device's. A device
     * registered by another host for the same address is paired with a new key, which {@code land} stores under its
     * alias all the same.
     */
    private Optional<ClientCertificate> storedFor(String host) {
        List<Device> registered = devices.devices();
        Optional<String> alias = registered.stream()
                .filter(device -> androidTvAt(device, host))
                .map(AndroidTvSettings::certificateAlias)
                .findFirst()
                .or(() -> Optional.of(addressId(host))
                        .filter(id -> registered.stream().noneMatch(device -> device.id().equals(id))));
        return alias.flatMap(certificates::load);
    }

    /** A concurrent begin() may have installed its attempt meanwhile: the newest one wins, here and in latest. */
    private synchronized void install(Attempt next) {
        close(attempt.getAndSet(next));
        latest.set(next);
    }

    @Override
    public boolean inProgress() {
        return attempt.get() != null;
    }

    /**
     * Reports in {@link CodePairingOutcome}, not the protocol-level {@link PairingResult}: the
     * web layer must not import {@code adapters.androidtv.protocol} (global constraint), so
     * this is where the internal handshake result is translated into the public outcome.
     */
    @Override
    public CodePairingOutcome submit(String code) {
        Attempt current = attempt.get();
        if (current == null) {
            Attempt last = latest.get();
            if (last != null && last.outcome().isDone() && code.equals(last.code().get())) {
                return answerOf(last);
            }
            return new CodePairingOutcome.Failed("No pairing is in progress; start again from the device list");
        }
        if (!current.code().compareAndSet(null, code)) {
            return answerOf(current);
        }

        try {
            CodePairingOutcome outcome = check(current, code);
            current.outcome().complete(outcome);
            return outcome;
        } catch (RuntimeException e) {
            current.outcome().completeExceptionally(e);
            throw e;
        } finally {
            // Whatever ended the check, a second submit waiting for its answer must not wait for good.
            current.outcome().completeExceptionally(
                    new IllegalStateException("The pairing check ended without an answer"));
            // The device shows a brand new code next time whatever happened here, so the
            // attempt is over either way. In a finally because an exception out of adopt()
            // would otherwise strand inProgress() at true forever, leaving the setup page
            // showing a code form for a session that is already dead. Only this attempt ends: a
            // begin() that replaced it meanwhile has already closed it and must keep its own.
            if (attempt.compareAndSet(current, null)) {
                close(current);
            }
        }
    }

    /** Waits for the submit that checks {@code current}'s code, if it still runs, and answers as it does. */
    private static CodePairingOutcome answerOf(Attempt current) {
        try {
            CodePairingOutcome outcome = current.outcome().join();
            return outcome instanceof CodePairingOutcome.Paired paired ? paired.repeated() : outcome;
        } catch (CompletionException e) {
            throw e.getCause() instanceof RuntimeException failure ? failure : e;
        }
    }

    private CodePairingOutcome check(Attempt current, String code) {
        PairingResult result = current.session().submitCode(code);
        return switch (result) {
            case PairingResult.Paired(var serverCertificate) -> {
                String fingerprint = ClientCertificate.fingerprintOf(serverCertificate);
                Address here = addressOf(current.host());
                Device paired = enrollment.adoptPaired(registered -> land(registered, current, fingerprint, here));
                log.info("Paired with {} at {}", paired.name(), paired.host());
                yield new CodePairingOutcome.Paired(paired, true);
            }
            case PairingResult.WrongCode _ -> new CodePairingOutcome.WrongCode();
            case PairingResult.Failed(var reason) -> new CodePairingOutcome.Failed(reason);
        };
    }

    public synchronized void cancel() {
        latest.set(null);
        close(attempt.getAndSet(null));
    }

    private static void close(Attempt ended) {
        if (ended != null) {
            ended.session().close();
        }
    }

    /**
     * The address a pairing reached its device at, with the hosts of the registered Android TVs that resolve to it.
     * Looked up before the registry lock, so landing never waits on DNS; a device registered meanwhile is compared by
     * its host alone.
     */
    private Address addressOf(String host) {
        Optional<InetAddress> address = resolver.apply(host);
        if (address.isEmpty()) {
            return new Address(host, Set.of());
        }
        Set<String> sameAddress = devices.devices().stream()
                .filter(device -> device.hasAdapter(AndroidTvSettings.ADAPTER_ID)
                        && !device.host().equalsIgnoreCase(host))
                .map(device -> device.host().toLowerCase(Locale.ROOT))
                .distinct()
                .filter(registered -> resolver.apply(registered).equals(address))
                .collect(Collectors.toSet());
        return new Address(host, sameAddress);
    }

    /**
     * Under the registry lock: the device a pairing that reached the server certificate {@code fingerprint} at
     * {@code here} lands on, with the pairing's key stored under that device's id, which is the key's alias. A device
     * is here when its host is the pairing's, or resolved to the same address. One that is here has not moved: it
     * keeps its host when that is a name, and otherwise takes the pairing's, so a name typed for a device registered
     * by its address replaces the address.
     * <ol>
     *   <li>The Android TV registered with that certificate, wherever it was: this is the same device. It keeps its
     *       id, its name, its port and its other adapters. When it is not here it moved, which is logged, and takes
     *       the pairing's host. One registered here goes first.</li>
     *   <li>Otherwise the Android TV registered here, paired again in place: a device that was reset presents a new
     *       certificate. It takes the name typed now, and without one keeps its own.</li>
     *   <li>Otherwise a new device, under the id this address gives, unless a device that moved away keeps that id:
     *       then under one of its own, so the newcomer never lands on the device that left.</li>
     * </ol>
     */
    private Device land(List<Device> registered, Attempt attempt, String fingerprint, Address here) {
        String host = attempt.host();
        List<Device> androidTvs = registered.stream()
                .filter(device -> device.hasAdapter(AndroidTvSettings.ADAPTER_ID))
                .toList();
        Optional<Device> same = androidTvs.stream()
                .filter(device -> fingerprint.equals(
                        device.adapterSettings(AndroidTvSettings.ADAPTER_ID).get(AndroidTvSettings.FINGERPRINT)))
                .min(Comparator.comparing(device -> !here.holds(device)));
        Device landed;
        if (same.isPresent()) {
            Device known = same.get();
            if (!here.holds(known)) {
                log.info("{} was paired again at {}, its new address; it was at {}", known.name(), host, known.host());
            }
            landed = AndroidTvSettings.device(known.id(), known.name(), here.hostFor(known),
                    AndroidTvSettings.of(known).port(), fingerprint, Instant.now());
        } else {
            Optional<Device> inPlace = androidTvs.stream().filter(here::holds).findFirst();
            String id = inPlace.map(Device::id).orElseGet(() -> unusedId(registered, addressId(host)));
            String name = Optional.ofNullable(attempt.typedName()).or(() -> inPlace.map(Device::name))
                    .orElse(attempt.newName());
            landed = AndroidTvSettings.device(id, name, inPlace.map(here::hostFor).orElse(host),
                    AndroidTvSettings.DEFAULT_PORT, fingerprint, Instant.now());
        }
        certificates.save(AndroidTvSettings.certificateAlias(landed), attempt.credential());
        return landed;
    }

    private static boolean androidTvAt(Device device, String host) {
        return device.hasAdapter(AndroidTvSettings.ADAPTER_ID) && device.host().equalsIgnoreCase(host);
    }

    /**
     * The id a device paired at this address gets, from the address alone and NOT the display name (spec §6). A
     * device keeps its id when it moves, so the id names the address it was first paired at.
     */
    private static String addressId(String host) {
        return host.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-)|(-$)", "");
    }

    /** {@code base}, or the first of {@code base-2}, {@code base-3}, … that no registered device has. */
    private static String unusedId(List<Device> registered, String base) {
        Set<String> taken = registered.stream().map(Device::id).collect(Collectors.toSet());
        String id = base;
        for (int n = 2; taken.contains(id); n++) {
            id = base + "-" + n;
        }
        return id;
    }

    /**
     * Where a pairing reached its device: {@code host}, or a registered host in {@code sameAddress}, in lower case,
     * which resolved to the same address.
     */
    private record Address(String host, Set<String> sameAddress) {

        /** True for an Android TV registered here. */
        boolean holds(Device device) {
            return device.hasAdapter(AndroidTvSettings.ADAPTER_ID) && (device.host().equalsIgnoreCase(host)
                    || sameAddress.contains(device.host().toLowerCase(Locale.ROOT)));
        }

        /**
         * The host the device a pairing lands on gets: its own when it is here and that is a name, as the name still
         * points here, or else the pairing's: a device that moved, or a name typed for one registered by its address.
         */
        String hostFor(Device device) {
            return holds(device) && !isAddress(device.host()) ? device.host() : host;
        }

        /** True for an IP address, which is only parsed: nothing is looked up under the registry lock. */
        private static boolean isAddress(String host) {
            try {
                InetAddress.ofLiteral(host);
                return true;
            } catch (IllegalArgumentException _) {
                return false;
            }
        }
    }

    /**
     * {@code typedName} is null when nobody typed one, and {@code newName} is what a new device is called then.
     * {@code code} is set by the submit that checks it; {@code outcome} is its answer, for the same code again.
     */
    private record Attempt(PairingSession session, ClientCertificate credential, String host, String typedName,
                           String newName, AtomicReference<String> code,
                           CompletableFuture<CodePairingOutcome> outcome) {

        Attempt(PairingSession session, ClientCertificate credential, String host, String typedName, String newName) {
            this(session, credential, host, typedName, newName, new AtomicReference<>(), new CompletableFuture<>());
        }
    }
}
