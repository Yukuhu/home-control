package dev.andre.homecontrol.discovery;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceEvent;
import javax.jmdns.ServiceInfo;
import javax.jmdns.ServiceListener;
import javax.jmdns.impl.constants.DNSConstants;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The application's one jmDNS instance (spec §7: discovery is one service). Adapters register
 * the service types they care about; nobody else opens a multicast socket.
 *
 * <p>jmDNS listens on one address, which {@link #chooseBinding} picks and the start log names. With a loopback
 * address its queries never leave this host, so a host name that resolves to 127.0.1.1 (Debian, Ubuntu and
 * Raspberry Pi OS) must not decide it.
 *
 * <p>After a power cut this host is often up before its network. While there is nothing to listen on, or only a
 * network kept for containers or an address a card gave itself, the browser looks again until it listens on the
 * household's.
 *
 * <p>Multicast does not cross a Docker bridge network, so the UI always offers manual entry too.
 */
public class MdnsBrowser implements AutoCloseable {

    public interface Listener {
        void resolved(MdnsService service);

        void removed(String serviceType, String name);
    }

    public record MdnsService(String type, String name, List<InetAddress> addresses, int port, Map<String, String> txt) {

        public MdnsService {
            addresses = List.copyOf(addresses);
            txt = Map.copyOf(txt);
        }

        /** IPv4 first: home devices are reached over IPv4; link-local IPv6 needs a scope id. */
        public Optional<String> host() {
            return addresses.stream()
                    .min(Comparator.comparingInt(address -> address instanceof Inet4Address ? 0 : 1))
                    .map(InetAddress::getHostAddress);
        }
    }

    /** The household's choice of interface: an interface name or an address of this host. */
    private static final String INTERFACE_SETTING = "home-control.discovery.interface";
    /** jmDNS's own JVM setting for its address, older than {@link #INTERFACE_SETTING}: an address or a host name. */
    private static final String LEGACY_INTERFACE_SETTING = "net.mdns.interface";
    private static final String UNKNOWN_INTERFACE = "unknown interface";
    /** How long until the browser looks again for a network to listen on. */
    private static final Duration RETRY_INTERVAL = Duration.ofSeconds(30);

    private static final Logger log = LoggerFactory.getLogger(MdnsBrowser.class);
    /** Private networks first and link-local last: a household's TVs are on its private network. */
    private static final Comparator<InterfaceAddress> PRIVATE_FIRST =
            Comparator.comparingInt(candidate -> preference(candidate.address()));

    private final boolean enabled;
    private final Choice choice;
    private final Opener opener;
    private final Duration retryInterval;
    private final Map<String, List<Listener>> listeners = new ConcurrentHashMap<>();

    private JmDNS jmdns;
    /** Looks for a better network to listen on; null when there is no need. */
    private ScheduledExecutorService retries;

    @FunctionalInterface
    interface AddressLookup {
        InetAddress resolve() throws IOException;
    }

    /** Where to listen, as {@link #chooseBinding} decides from what this host's interfaces are at that moment. */
    @FunctionalInterface
    interface Choice {
        MdnsBinding choose() throws IOException;
    }

    @FunctionalInterface
    interface Opener {
        JmDNS open(InetAddress address) throws IOException;
    }

    /** One address of one of this host's network interfaces, with what the interface says about itself. */
    record InterfaceAddress(String name, InetAddress address, boolean up, boolean multicast, boolean loopback,
                            boolean pointToPoint) {

        private static final List<String> GUEST_NETWORK_PREFIXES = List.of(
                "docker", "veth", "virbr", "podman", "cni", "flannel", "lxcbr", "lxdbr", "incusbr");
        /** Docker names a network's bridge after the network's id; br-lan is a household's own, as OpenWrt names it. */
        private static final Pattern DOCKER_BRIDGE = Pattern.compile("br-[0-9a-f]{12}");

        /**
         * Whether the automatic choice may listen here: an address jmDNS can listen on ({@link #listenable()}) that is
         * neither loopback, link-local nor on a point-to-point link such as a VPN tunnel.
         */
        boolean usable() {
            return listenable() && !loopback && !pointToPoint
                    && !address.isLoopbackAddress() && !address.isAnyLocalAddress() && !address.isLinkLocalAddress();
        }

        /** An IPv4 address of an interface that is up and can multicast: all the household's own choice needs. */
        boolean listenable() {
            return up && multicast && address instanceof Inet4Address;
        }

        /**
         * Whether the host keeps this interface for its containers or virtual machines, such as docker0, where no TV is.
         * Recognised by the names Docker, Podman, libvirt, LXC, LXD, Incus, CNI and flannel give such interfaces.
         */
        boolean guestNetwork() {
            return isGuestNetwork(name);
        }

        private static boolean isGuestNetwork(String name) {
            return GUEST_NETWORK_PREFIXES.stream().anyMatch(name::startsWith) || DOCKER_BRIDGE.matcher(name).matches();
        }

        MdnsBinding bindingAs(MdnsBinding.Chosen chosen) {
            return new MdnsBinding(address, name, chosen);
        }
    }

    /** Where jmDNS listens, and how that was chosen. */
    record MdnsBinding(InetAddress address, String interfaceName, Chosen chosen) {

        enum Chosen {
            SETTING("set by " + INTERFACE_SETTING),
            LEGACY_SETTING("set by " + LEGACY_INTERFACE_SETTING),
            ROUTE("the interface the host routes multicast through"),
            HOST_NAME("the address of this host's name"),
            FIRST_INTERFACE("the first multicast-capable interface");

            private final String phrase;

            Chosen(String phrase) {
                this.phrase = phrase;
            }
        }

        /**
         * {@link #address} under its own name, for jmDNS. jmDNS names its host after the address whatever name the
         * address carries, but asks for that name first, and an address read from an interface carries none: every
         * start would wait on a reverse DNS lookup, seconds long when the DNS server does not answer. An IPv6 address,
         * which only {@code net.mdns.interface} can give, keeps its scope as it is.
         */
        InetAddress jmdnsAddress() throws UnknownHostException {
            return address instanceof Inet4Address
                    ? InetAddress.getByAddress(address.getHostAddress(), address.getAddress())
                    : address;
        }

        /**
         * Whether a better one may come up: this is an interface kept for containers that was only the best there was,
         * the address that {@code net.mdns.interface} gives is on no interface yet, or the interface the setting names
         * has only a link-local address, as a card gives itself while no router answers. A setting that is such an
         * address itself is not told apart: looking again then changes nothing. What the host routes multicast through
         * is its network, whatever the name, and a route that is gone for a moment must not end discovery there.
         */
        boolean makeshift() {
            return switch (chosen) {
                case SETTING -> address.isLinkLocalAddress();
                case LEGACY_SETTING -> interfaceName.equals(UNKNOWN_INTERFACE);
                case ROUTE -> false;
                case HOST_NAME, FIRST_INTERFACE -> InterfaceAddress.isGuestNetwork(interfaceName);
            };
        }

        /** The start log's line: the address, its interface, and how they were chosen. */
        String describe() {
            return "mDNS discovery on " + address.getHostAddress() + " (" + interfaceName + ", " + chosen.phrase + ")";
        }
    }

    /** A browser that leaves the interface to the host. */
    public MdnsBrowser(boolean enabled) {
        this(enabled, "");
    }

    /**
     * Created by {@code HomeControlConfiguration} from {@code home-control.discovery.*}.
     *
     * @param networkInterface an interface name or an address of this host, or blank to leave the choice to the host
     */
    public MdnsBrowser(boolean enabled, String networkInterface) {
        this(enabled, () -> chooseBinding(networkInterface, System.getProperty(LEGACY_INTERFACE_SETTING), interfaces(),
                MdnsBrowser::routedSource, InetAddress::getLocalHost), MdnsBrowser::open, RETRY_INTERVAL);
    }

    MdnsBrowser(boolean enabled, Choice choice, Opener opener, Duration retryInterval) {
        this.enabled = enabled;
        this.choice = choice;
        this.opener = opener;
        this.retryInterval = retryInterval;
    }

    /** Safe before or after {@link #start()}. */
    public synchronized void browse(String serviceType, Listener listener) {
        List<Listener> forType = listeners.computeIfAbsent(serviceType, type -> new CopyOnWriteArrayList<>());
        boolean firstForType = forType.isEmpty();
        forType.add(listener);
        if (jmdns != null && firstForType) {
            jmdns.addServiceListener(serviceType, new JmdnsListener(serviceType));
        }
    }

    /**
     * Starts listening once the application is ready, so no discovery event reaches the context before its listeners
     * exist. A standalone browser (the opt-in multicast test) calls it directly. Without a network to listen on it
     * looks again every {@link #RETRY_INTERVAL}.
     */
    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (jmdns != null || retries != null) {
            return;
        }
        if (!enabled) {
            log.info("mDNS discovery is disabled; add devices by host name or address");
            return;
        }
        try {
            MdnsBinding binding = choice.choose();
            listenOn(binding);
            if (!binding.makeshift()) {
                return;
            }
        } catch (IOException e) {
            log.warn("Could not start mDNS discovery ({}); use manual entry. Trying again every {} s", e.getMessage(),
                    retryInterval.toSeconds());
        }
        retries = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("mdns-retry").factory());
        retries.scheduleWithFixedDelay(this::lookAgain, retryInterval.toMillis(), retryInterval.toMillis(),
                TimeUnit.MILLISECONDS);
    }

    /**
     * jmDNS at {@code address}. The two sockets it opens are tried first, because it leaves them open when one of them
     * fails, and that would be more with every look: another program may hold the port, or this host may not have the
     * address that {@code net.mdns.interface} gives.
     */
    static JmDNS open(InetAddress address) throws IOException {
        new MulticastSocket(DNSConstants.MDNS_PORT).close();
        new MulticastSocket(new InetSocketAddress(address, DNSConstants.MDNS_PORT)).close();
        return JmDNS.create(address);
    }

    /** Opens jmDNS there with every registered listener; one that is open stays so when that fails. Under the lock. */
    private void listenOn(MdnsBinding binding) throws IOException {
        jmdns = opener.open(binding.jmdnsAddress());
        listeners.keySet().forEach(type -> jmdns.addServiceListener(type, new JmdnsListener(type)));
        if (log.isInfoEnabled()) {
            log.info("{}; listening for {}", binding.describe(), listeners.keySet());
        }
    }

    /**
     * What the retry thread does each time. Choosing may wait for a DNS server and closing the old jmDNS takes seconds,
     * so neither holds the lock, for which {@link #close()} would have to wait.
     */
    private void lookAgain() {
        try {
            Optional<JmDNS> left = moveTo(choice.choose());
            if (left.isPresent()) {
                left.get().close();
            }
        } catch (IOException | RuntimeException e) {
            // Whatever it was, the next try may do better.
            log.debug("No better network for mDNS discovery yet: {}", e.toString());
        }
    }

    /** Listens at {@code binding} if that is better than now; returns the jmDNS this leaves behind, still open. */
    private synchronized Optional<JmDNS> moveTo(MdnsBinding binding) throws IOException {
        // Closed while the choice was made, or nothing better than what is open already.
        if (retries == null || (jmdns != null && binding.makeshift())) {
            return Optional.empty();
        }
        JmDNS left = jmdns;
        listenOn(binding);
        if (!binding.makeshift()) {
            retries.shutdown();
            retries = null;
        }
        return Optional.ofNullable(left);
    }

    /**
     * The address jmDNS listens on. {@code home-control.discovery.interface} decides when it is set, and then
     * {@code net.mdns.interface}. Otherwise the first of these that is an address of a usable interface of this host
     * ({@link InterfaceAddress#usable()}) wins: the address the host routes the mDNS group from, the address of its
     * host name, the first multicast-capable interface. So a host name that resolves to loopback or to a stale address,
     * and a VPN tunnel that holds the default route, are passed over.
     *
     * @param setting the value of {@code home-control.discovery.interface}; blank leaves the choice to the host
     * @param legacySetting the value of {@code net.mdns.interface}, or {@code null}
     * @param routed the address the host routes the mDNS group from; failing means "no route"
     * @param localHost the address of this host's name; failing means "does not resolve"
     * @throws UnknownHostException when the setting names nothing this host can listen on,
     *                              {@code net.mdns.interface} does not resolve, or no interface is usable
     */
    static MdnsBinding chooseBinding(String setting, String legacySetting, List<InterfaceAddress> interfaces,
                                     AddressLookup routed, AddressLookup localHost) throws UnknownHostException {
        if (setting != null && !setting.isBlank()) {
            return configured(setting.strip(), interfaces);
        }
        // Blank is unset: InetAddress.getByName("") is loopback, which is what this method exists to avoid.
        if (legacySetting != null && !legacySetting.isBlank()) {
            InetAddress address = InetAddress.getByName(legacySetting.strip());
            String name = interfaces.stream().filter(candidate -> candidate.address().equals(address))
                    .map(InterfaceAddress::name).findFirst().orElse(UNKNOWN_INTERFACE);
            return new MdnsBinding(address, name, MdnsBinding.Chosen.LEGACY_SETTING);
        }
        return onAUsableInterface(routed, interfaces, MdnsBinding.Chosen.ROUTE)
                .or(() -> onAUsableInterface(localHost, interfaces, MdnsBinding.Chosen.HOST_NAME))
                .or(() -> selectFallback(interfaces).map(candidate -> candidate.bindingAs(
                        MdnsBinding.Chosen.FIRST_INTERFACE)))
                .orElseThrow(() -> new UnknownHostException("No multicast-capable IPv4 interface is available"));
    }

    /**
     * The household's choice: the interface with that name, or the interface with that address. It may be a
     * point-to-point or link-local one, but it must be up, multicast-capable and IPv4. There is no DNS lookup.
     */
    private static MdnsBinding configured(String setting, List<InterfaceAddress> interfaces)
            throws UnknownHostException {
        List<InterfaceAddress> named = interfaces.stream()
                .filter(candidate -> candidate.name().equals(setting)).toList();
        if (!named.isEmpty()) {
            return named.stream().filter(InterfaceAddress::listenable).min(PRIVATE_FIRST)
                    .map(candidate -> candidate.bindingAs(MdnsBinding.Chosen.SETTING))
                    .orElseThrow(() -> refused(setting,
                            "names an interface that is down, cannot multicast or has no IPv4 address"));
        }
        InetAddress address;
        try {
            address = InetAddress.ofLiteral(setting);
        } catch (IllegalArgumentException _) {
            throw refused(setting, "is neither an interface of this host nor an address");
        }
        List<InterfaceAddress> holding = interfaces.stream()
                .filter(candidate -> candidate.address().equals(address)).toList();
        if (holding.isEmpty()) {
            throw refused(setting, "is not an address of this host");
        }
        return holding.stream().filter(InterfaceAddress::listenable).findFirst()
                .map(candidate -> candidate.bindingAs(MdnsBinding.Chosen.SETTING))
                .orElseThrow(() -> refused(setting,
                        "is not an IPv4 address of an interface that is up and can multicast"));
    }

    private static UnknownHostException refused(String setting, String reason) {
        return new UnknownHostException(INTERFACE_SETTING + "=" + setting + " " + reason);
    }

    private static Optional<MdnsBinding> onAUsableInterface(AddressLookup lookup, List<InterfaceAddress> interfaces,
                                                            MdnsBinding.Chosen chosen) {
        InetAddress address;
        try {
            address = lookup.resolve();
        } catch (IOException _) {
            // No route, or a host name that does not resolve: the next way decides.
            return Optional.empty();
        }
        return interfaces.stream()
                .filter(candidate -> candidate.usable() && candidate.address().equals(address))
                .findFirst()
                .map(candidate -> candidate.bindingAs(chosen));
    }

    /**
     * The host's own networks before those it keeps for containers and virtual machines, then private networks first.
     * Java lists the newest interface first, and Docker makes docker0 after the network card. A br-… that Docker did not
     * name comes between: it may be the household's bridge, or that of a Docker network someone named.
     */
    private static Optional<InterfaceAddress> selectFallback(List<InterfaceAddress> addresses) {
        return addresses.stream().filter(InterfaceAddress::usable)
                .min(Comparator.comparing(InterfaceAddress::guestNetwork)
                        .thenComparing(candidate -> candidate.name().startsWith("br-")).thenComparing(PRIVATE_FIRST));
    }

    private static int preference(InetAddress address) {
        if (address.isSiteLocalAddress()) {
            return 0;
        }
        return address.isLinkLocalAddress() ? 2 : 1;
    }

    /** Every address of every interface of this host; an interface that cannot be read is left out. */
    private static List<InterfaceAddress> interfaces() throws SocketException {
        List<InterfaceAddress> addresses = new ArrayList<>();
        Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
        if (interfaces != null) {
            while (interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                try {
                    String name = network.getName();
                    boolean up = network.isUp();
                    boolean multicast = network.supportsMulticast();
                    boolean loopback = network.isLoopback();
                    boolean pointToPoint = network.isPointToPoint();
                    network.getInetAddresses().asIterator().forEachRemaining(address -> addresses.add(
                            new InterfaceAddress(name, address, up, multicast, loopback, pointToPoint)));
                } catch (SocketException _) {
                    // Another interface may still be available.
                }
            }
        }
        return addresses;
    }

    /** The address the kernel would send an mDNS query from. A UDP connect only picks the route: nothing is sent. */
    private static InetAddress routedSource() throws IOException {
        try (DatagramSocket probe = new DatagramSocket()) {
            InetAddress group = InetAddress.ofLiteral(DNSConstants.MDNS_GROUP);
            probe.connect(new InetSocketAddress(group, DNSConstants.MDNS_PORT));
            return probe.getLocalAddress();
        }
    }

    /** Pure mapping so it can be tested without multicast. */
    static Optional<MdnsService> toService(String type, String name, InetAddress[] addresses, int port,
                                           Map<String, String> txt) {
        if (addresses == null || addresses.length == 0 || port <= 0) {
            return Optional.empty();
        }
        return Optional.of(new MdnsService(type, name, List.of(addresses), port, txt));
    }

    void dispatchResolved(MdnsService service) {
        for (Listener listener : listeners.getOrDefault(service.type(), List.of())) {
            try {
                listener.resolved(service);
            } catch (RuntimeException e) {
                log.warn("An mDNS listener failed for {}", service.name(), e);
            }
        }
    }

    void dispatchRemoved(String type, String name) {
        for (Listener listener : listeners.getOrDefault(type, List.of())) {
            try {
                listener.removed(type, name);
            } catch (RuntimeException e) {
                log.warn("An mDNS listener failed for {}", name, e);
            }
        }
    }

    private final class JmdnsListener implements ServiceListener {

        private final String type;

        JmdnsListener(String type) {
            this.type = type;
        }

        @Override
        public void serviceAdded(ServiceEvent event) {
            // Resolution arrives via serviceResolved; ask for it explicitly.
            event.getDNS().requestServiceInfo(event.getType(), event.getName(), 1000);
        }

        @Override
        public void serviceRemoved(ServiceEvent event) {
            dispatchRemoved(type, event.getName());
        }

        @Override
        public void serviceResolved(ServiceEvent event) {
            ServiceInfo info = event.getInfo();
            Map<String, String> txt = new HashMap<>();
            Enumeration<String> names = info.getPropertyNames();
            while (names.hasMoreElements()) {
                String key = names.nextElement();
                String value = info.getPropertyString(key);
                if (value != null) {
                    txt.put(key, value);
                }
            }
            toService(type, info.getName(), info.getInetAddresses(), info.getPort(), txt)
                    .ifPresent(MdnsBrowser.this::dispatchResolved);
        }
    }

    @Override
    @PreDestroy
    public synchronized void close() {
        if (retries != null) {
            retries.shutdownNow();
            retries = null;
        }
        if (jmdns != null) {
            try {
                jmdns.close();
            } catch (IOException _) {
                // Shutting down anyway.
            }
            jmdns = null;
        }
    }
}
