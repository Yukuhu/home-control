package dev.andre.homecontrol.adapters.androidtv;

import dev.andre.homecontrol.core.DiscoveredDevice;
import dev.andre.homecontrol.discovery.MdnsBrowser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Finds Android TV devices advertising the remote service, through the shared
 * {@link MdnsBrowser}.
 *
 * <p>Multicast does not cross a Docker bridge network, so the UI always offers manual
 * host entry alongside whatever this finds (spec §7).
 */
public class MdnsDiscovery implements AutoCloseable {

    public static final String SERVICE_TYPE = "_androidtvremote2._tcp.local.";

    private static final Logger log = LoggerFactory.getLogger(MdnsDiscovery.class);

    private final Map<String, DiscoveredDevice> found = new ConcurrentHashMap<>();
    private final List<Consumer<DiscoveredDevice>> announcements = new CopyOnWriteArrayList<>();
    private final MdnsBrowser browser;
    /** True only when this instance built its own browser (outside Spring), so it must close it. */
    private final boolean ownsBrowser;

    /** Spring starts and closes the shared browser; this only registers the service type. */
    public MdnsDiscovery(MdnsBrowser browser) {
        this(browser, false);
    }

    /** Outside Spring: a private browser that nothing starts until {@link #start()} is called. */
    public MdnsDiscovery(boolean enabled) {
        this(new MdnsBrowser(enabled), true);
    }

    private MdnsDiscovery(MdnsBrowser browser, boolean ownsBrowser) {
        this.browser = browser;
        this.ownsBrowser = ownsBrowser;
        browser.browse(SERVICE_TYPE, new MdnsBrowser.Listener() {
            @Override
            public void resolved(MdnsBrowser.MdnsService service) {
                MdnsDiscovery.this.resolved(service);
            }

            @Override
            public void removed(String serviceType, String name) {
                found.remove(name);
            }
        });
    }

    /**
     * Starts the browser. Not a {@code @PostConstruct}: in the application the shared browser
     * starts itself; this is for a standalone instance such as the opt-in multicast test.
     */
    public void start() {
        browser.start();
    }

    public List<DiscoveredDevice> devices() {
        return List.copyOf(found.values());
    }

    /** {@code listener} hears every device that announces itself, a known one too: it may be back from an outage. */
    public void onAnnounced(Consumer<DiscoveredDevice> listener) {
        announcements.add(listener);
    }

    void resolved(MdnsBrowser.MdnsService service) {
        toDevice(service).ifPresent(device -> {
            found.put(service.name(), device);
            log.info("Discovered {} at {}:{}", device.name(), device.host(), device.port());
            announcements.forEach(listener -> listener.accept(device));
        });
    }

    /**
     * Pure mapping so it can be tested without multicast. {@link MdnsBrowser.MdnsService#host()} puts IPv4 first, the
     * address a device is added and matched with, where a link-local IPv6 one would need a scope.
     */
    static Optional<DiscoveredDevice> toDevice(MdnsBrowser.MdnsService service) {
        if (service.port() <= 0) {
            return Optional.empty();
        }
        return service.host().map(host ->
                new DiscoveredDevice(AndroidTvSettings.ADAPTER_ID, service.name(), host, service.port()));
    }

    @Override
    public void close() {
        if (ownsBrowser) {
            browser.close();
        }
    }
}
