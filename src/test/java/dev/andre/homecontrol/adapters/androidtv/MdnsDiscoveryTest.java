package dev.andre.homecontrol.adapters.androidtv;

import dev.andre.homecontrol.core.DiscoveredDevice;
import dev.andre.homecontrol.discovery.MdnsBrowser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceInfo;
import javax.jmdns.impl.constants.DNSConstants;

import java.io.IOException;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class MdnsDiscoveryTest {

    @Test
    void mapsAResolvedServiceToADevice() {
        assertThat(MdnsDiscovery.toDevice(service("Living Room Shield", List.of(InetAddress.ofLiteral("192.168.1.50")),
                6466))).contains(new DiscoveredDevice("androidtv", "Living Room Shield", "192.168.1.50", 6466));
    }

    /** jmDNS lists IPv4 first, but MdnsService promises no order, and a link-local IPv6 address cannot be reached. */
    @Test
    void prefersAnIpv4AddressWhenTheIpv6OneComesFirst() {
        try (MdnsDiscovery discovery = new MdnsDiscovery(false)) {
            discovery.resolved(service("Living Room Shield",
                    List.of(InetAddress.ofLiteral("fe80::1"), InetAddress.ofLiteral("192.168.1.50")), 6466));

            assertThat(discovery.devices())
                    .containsExactly(new DiscoveredDevice("androidtv", "Living Room Shield", "192.168.1.50", 6466));
        }
    }

    @Test
    void ignoresAServiceWithNoAddress() {
        assertThat(MdnsDiscovery.toDevice(service("Ghost", List.of(), 6466))).isEmpty();
    }

    @Test
    void ignoresAServiceWithNoPort() {
        assertThat(MdnsDiscovery.toDevice(service("Portless", List.of(InetAddress.ofLiteral("192.168.1.50")), 0)))
                .isEmpty();
    }

    private static MdnsBrowser.MdnsService service(String name, List<InetAddress> addresses, int port) {
        return new MdnsBrowser.MdnsService(MdnsDiscovery.SERVICE_TYPE, name, addresses, port, Map.of());
    }

    @Test
    void aStandaloneDiscoveryWithMulticastOffStartsAndClosesQuietly() {
        try (MdnsDiscovery discovery = new MdnsDiscovery(false)) {
            discovery.start();

            assertThat(discovery.devices()).isEmpty();
        }
    }

    @Test
    void usesTheAndroidTvRemoteServiceType() {
        assertThat(MdnsDiscovery.SERVICE_TYPE).isEqualTo("_androidtvremote2._tcp.local.");
    }

    /**
     * Real multicast round trip. Disabled by default: Docker bridge networks and most CI
     * runners drop mDNS. Run with: ./gradlew test -Dmdns.tests=true
     *
     * <p>The advertiser listens where the browser chooses to on a host with a route to the LAN, not on the host
     * name's address, which can be loopback.
     */
    @Test
    @EnabledIfSystemProperty(named = "mdns.tests", matches = "true")
    void findsAServiceAdvertisedOnTheLocalNetwork() throws Exception {
        try (JmDNS advertiser = JmDNS.create(routedAddress());
             MdnsDiscovery discovery = new MdnsDiscovery(true)) {

            advertiser.registerService(ServiceInfo.create(
                    MdnsDiscovery.SERVICE_TYPE, "Fake Shield", 6466, "test"));
            discovery.start();

            await().until(() -> discovery.devices().stream()
                    .anyMatch(device -> device.name().contains("Fake Shield")));
        }
    }

    /** The address this host sends mDNS from. A UDP connect only picks the route: nothing is sent. */
    private static InetAddress routedAddress() throws IOException {
        try (DatagramSocket probe = new DatagramSocket()) {
            InetAddress group = InetAddress.ofLiteral(DNSConstants.MDNS_GROUP);
            probe.connect(new InetSocketAddress(group, DNSConstants.MDNS_PORT));
            return probe.getLocalAddress();
        }
    }
}
