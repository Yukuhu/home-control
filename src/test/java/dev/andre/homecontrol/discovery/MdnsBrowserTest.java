package dev.andre.homecontrol.discovery;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.net.InetAddress;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@ExtendWith(OutputCaptureExtension.class)
class MdnsBrowserTest {

    private static final MdnsBrowser.AddressLookup NO_ROUTE = () -> {
        throw new SocketException("Network is unreachable");
    };
    private static final MdnsBrowser.AddressLookup UNRESOLVED = () -> {
        throw new UnknownHostException("container hostname");
    };
    private static final MdnsBrowser.AddressLookup UNUSED = () -> {
        throw new AssertionError("this lookup must not run");
    };

    /** eth1, the second network, has a link-local and an IPv6 address besides its private one. */
    private static final List<MdnsBrowser.InterfaceAddress> ON_TWO_NETWORKS = List.of(
            lan("eth0", "192.168.1.20"), lan("eth1", "fe80::1"), lan("eth1", "169.254.30.5"), lan("eth1", "10.0.30.5"));

    @ParameterizedTest
    @ValueSource(strings = {"127.0.1.1", "127.0.0.1", "::1"})
    void aHostnameThatResolvesToLoopbackFallsBackToAnInterface(String resolved) throws Exception {
        assertThat(automatic(NO_ROUTE, at(resolved), loopback(), lan("eth0", "192.168.1.42")))
                .isEqualTo(binding("192.168.1.42", "eth0", MdnsBrowser.MdnsBinding.Chosen.FIRST_INTERFACE));
    }

    @Test
    void theInterfaceTheHostRoutesMulticastThroughWins() throws Exception {
        assertThat(automatic(at("192.168.1.20"), UNUSED,
                loopback(), lan("docker0", "172.17.0.1"), lan("eth0", "192.168.1.20")))
                .isEqualTo(binding("192.168.1.20", "eth0", MdnsBrowser.MdnsBinding.Chosen.ROUTE));
    }

    @Test
    void aRouteThroughAVpnTunnelIsPassedOver() throws Exception {
        assertThat(automatic(at("10.8.0.2"), UNRESOLVED,
                loopback(), tunnel("tun0", "10.8.0.2"), lan("eth0", "192.168.1.20")))
                .isEqualTo(binding("192.168.1.20", "eth0", MdnsBrowser.MdnsBinding.Chosen.FIRST_INTERFACE));
    }

    @Test
    void aLinkLocalRouteSourceIsPassedOver() throws Exception {
        assertThat(automatic(at("169.254.10.2"), UNRESOLVED, lan("eth0", "169.254.10.2"), lan("wlan0", "192.168.1.20")))
                .isEqualTo(binding("192.168.1.20", "wlan0", MdnsBrowser.MdnsBinding.Chosen.FIRST_INTERFACE));
    }

    /**
     * Java lists the newest interface first, and Docker makes docker0 after the network card: with nothing routed (no
     * gateway, or a VPN holding the route) and the host name on 127.0.1.1, the bridge came first and won.
     */
    @ParameterizedTest
    @ValueSource(strings = {"docker0", "br-3f9c2a7e1b04", "veth4e1d2c3", "virbr0", "podman0", "cni-podman0", "cni0",
            "flannel.1", "lxcbr0", "lxdbr0", "incusbr0"})
    void aContainerOrVirtualMachineBridgeComesAfterTheHostsOwnNetwork(String bridge) throws Exception {
        assertThat(automatic(NO_ROUTE, at("127.0.1.1"),
                lan(bridge, "172.17.0.1"), lan("eth0", "192.168.1.42"), loopback()))
                .isEqualTo(binding("192.168.1.42", "eth0", MdnsBrowser.MdnsBinding.Chosen.FIRST_INTERFACE));
    }

    /** No TV is on docker0, whatever network the host's own card is on. */
    @Test
    void aBridgeOnAPrivateNetworkStillComesAfterTheHostsOwnNetwork() throws Exception {
        assertThat(automatic(NO_ROUTE, UNRESOLVED, lan("docker0", "172.17.0.1"), lan("eth0", "100.64.1.5")))
                .isEqualTo(binding("100.64.1.5", "eth0", MdnsBrowser.MdnsBinding.Chosen.FIRST_INTERFACE));
    }

    @Test
    void aBridgeIsUsedWhenNothingElseIs() throws Exception {
        assertThat(automatic(NO_ROUTE, UNRESOLVED, lan("docker0", "172.17.0.1"), loopback()))
                .isEqualTo(binding("172.17.0.1", "docker0", MdnsBrowser.MdnsBinding.Chosen.FIRST_INTERFACE));
    }

    @Test
    void aHostNameOnALanInterfaceIsUsedWhenNothingIsRouted() throws Exception {
        assertThat(automatic(NO_ROUTE, at("192.168.1.30"), lan("eth0", "192.168.1.20"), lan("eth1", "192.168.1.30")))
                .isEqualTo(binding("192.168.1.30", "eth1", MdnsBrowser.MdnsBinding.Chosen.HOST_NAME));
    }

    @Test
    void aHostNameThatIsNoAddressOfThisHostDoesNotWin() throws Exception {
        assertThat(automatic(NO_ROUTE, at("10.0.0.8"), lan("eth0", "192.168.1.20")))
                .isEqualTo(binding("192.168.1.20", "eth0", MdnsBrowser.MdnsBinding.Chosen.FIRST_INTERFACE));
    }

    @Test
    void netMdnsInterfaceStillWinsOverTheAutomaticChoice() throws Exception {
        assertThat(MdnsBrowser.chooseBinding("", "10.0.0.7", List.of(lan("eth0", "10.0.0.7")), UNUSED, UNUSED))
                .isEqualTo(binding("10.0.0.7", "eth0", MdnsBrowser.MdnsBinding.Chosen.LEGACY_SETTING));
    }

    @Test
    void netMdnsInterfaceIsUsedAsGivenEvenOnNoInterfaceOfThisHost() throws Exception {
        assertThat(MdnsBrowser.chooseBinding("", "10.0.0.7", List.of(lan("eth0", "192.168.1.20")), UNUSED, UNUSED))
                .isEqualTo(binding("10.0.0.7", "unknown interface", MdnsBrowser.MdnsBinding.Chosen.LEGACY_SETTING));
    }

    /** An empty net.mdns.interface would otherwise be looked up as a host name, which gives loopback. */
    @Test
    void aBlankNetMdnsInterfaceLeavesTheChoiceToTheHost() throws Exception {
        assertThat(MdnsBrowser.chooseBinding("", " ", List.of(lan("eth0", "192.168.1.20")), at("192.168.1.20"), UNUSED))
                .isEqualTo(binding("192.168.1.20", "eth0", MdnsBrowser.MdnsBinding.Chosen.ROUTE));
    }

    /**
     * jmDNS asks the address it is given for its name before it names its host after the address, and an address read
     * from an interface has none: without one, every start would wait on a reverse DNS lookup.
     */
    @Test
    void jmdnsIsGivenTheAddressUnderItsOwnName() throws Exception {
        assertThat(automatic(at("192.168.1.20"), UNUSED, lan("eth0", "192.168.1.20")).jmdnsAddress())
                .hasToString("192.168.1.20/192.168.1.20");
    }

    @Test
    void anIpv6NetMdnsInterfaceIsGivenToJmdnsAsItIs() throws Exception {
        MdnsBrowser.MdnsBinding binding = binding("fe80::1%1", "unknown interface",
                MdnsBrowser.MdnsBinding.Chosen.LEGACY_SETTING);

        assertThat(binding.jmdnsAddress()).isSameAs(binding.address());
    }

    @Test
    void theSettingNamesAnInterface() throws Exception {
        assertThat(configured("eth1", ON_TWO_NETWORKS))
                .isEqualTo(binding("10.0.30.5", "eth1", MdnsBrowser.MdnsBinding.Chosen.SETTING));
    }

    /** Listed first, and the other address is on no private network: the link-local one still comes last. */
    @Test
    void aLinkLocalAddressOfTheNamedInterfaceComesLast() throws Exception {
        assertThat(configured("eth1", List.of(lan("eth1", "169.254.30.5"), lan("eth1", "100.64.1.5"))))
                .isEqualTo(binding("100.64.1.5", "eth1", MdnsBrowser.MdnsBinding.Chosen.SETTING));
    }

    @Test
    void theSettingGivesAnAddressOfThisHost() throws Exception {
        assertThat(configured("10.0.30.5", ON_TWO_NETWORKS))
                .isEqualTo(binding("10.0.30.5", "eth1", MdnsBrowser.MdnsBinding.Chosen.SETTING));
    }

    @Test
    void theSettingWinsOverNetMdnsInterface() throws Exception {
        assertThat(MdnsBrowser.chooseBinding("eth1", "192.168.1.20", ON_TWO_NETWORKS, UNUSED, UNUSED))
                .isEqualTo(binding("10.0.30.5", "eth1", MdnsBrowser.MdnsBinding.Chosen.SETTING));
    }

    /** Only the household's own choice may listen on a tunnel. */
    @Test
    void theSettingMayNameAPointToPointInterface() throws Exception {
        assertThat(configured("wg0", List.of(lan("eth0", "192.168.1.20"), tunnel("wg0", "10.8.0.5"))))
                .isEqualTo(binding("10.8.0.5", "wg0", MdnsBrowser.MdnsBinding.Chosen.SETTING));
    }

    @Test
    void aBlankSettingLeavesTheChoiceToTheHost() throws Exception {
        assertThat(MdnsBrowser.chooseBinding("  ", null, List.of(lan("eth0", "192.168.1.20")),
                at("192.168.1.20"), UNUSED))
                .isEqualTo(binding("192.168.1.20", "eth0", MdnsBrowser.MdnsBinding.Chosen.ROUTE));
    }

    @Test
    void aSettingThatNamesNoInterfaceOrAddressIsRefused() {
        assertThatThrownBy(() -> configured("eth9", ON_TWO_NETWORKS))
                .isInstanceOf(UnknownHostException.class)
                .hasMessage("home-control.discovery.interface=eth9 is neither an interface of this host nor an"
                        + " address");
    }

    @Test
    void aSettingWithAnotherHostsAddressIsRefused() {
        assertThatThrownBy(() -> configured("192.168.1.99", ON_TWO_NETWORKS))
                .isInstanceOf(UnknownHostException.class)
                .hasMessage("home-control.discovery.interface=192.168.1.99 is not an address of this host");
    }

    @Test
    void aSettingNamingAnInterfaceThatIsDownIsRefused() {
        List<MdnsBrowser.InterfaceAddress> interfaces = List.of(lan("eth0", "192.168.1.20"), down("eth1", "10.0.30.5"));

        assertThatThrownBy(() -> configured("eth1", interfaces))
                .isInstanceOf(UnknownHostException.class)
                .hasMessage("home-control.discovery.interface=eth1 names an interface that is down, cannot multicast or"
                        + " has no IPv4 address");
    }

    @Test
    void aSettingWithAnAddressOfAnInterfaceThatIsDownIsRefused() {
        List<MdnsBrowser.InterfaceAddress> interfaces = List.of(lan("eth0", "192.168.1.20"), down("eth1", "10.0.30.5"));

        assertThatThrownBy(() -> configured("10.0.30.5", interfaces))
                .isInstanceOf(UnknownHostException.class)
                .hasMessage("home-control.discovery.interface=10.0.30.5 is not an IPv4 address of an interface that is"
                        + " up and can multicast");
    }

    /** Reads this machine's interfaces, but fails before it opens any socket. */
    @Test
    void startSaysWhyDiscoveryIsOffWhenTheSettingNamesNothing(CapturedOutput output) {
        try (MdnsBrowser browser = new MdnsBrowser(true, "no-such-nic0")) {
            browser.start();
        }

        assertThat(output).contains("Could not start mDNS discovery (home-control.discovery.interface=no-such-nic0 is"
                + " neither an interface of this host nor an address); use manual entry");
    }

    @Test
    void theChoiceIsDescribedForTheLog() {
        assertThat(binding("192.168.1.20", "eth0", MdnsBrowser.MdnsBinding.Chosen.ROUTE).describe())
                .isEqualTo("mDNS discovery on 192.168.1.20 (eth0, the interface the host routes multicast through)");
    }

    @Test
    void unresolvedContainerHostnameFallsBackToMulticastCapableIpv4() throws Exception {
        assertThat(automatic(NO_ROUTE, UNRESOLVED,
                loopback(),
                down("eth1", "192.168.1.8"),
                withoutMulticast("eth2", "192.168.1.9"),
                lan("eth3", "169.254.1.2"),
                lan("eth3", "fe80::3"),
                lan("eth4", "203.0.113.4"),
                lan("eth5", "192.168.1.42")))
                .isEqualTo(binding("192.168.1.42", "eth5", MdnsBrowser.MdnsBinding.Chosen.FIRST_INTERFACE));
    }

    @Test
    void noEligibleInterfacePreservesDiscoveryStartupFailure() {
        MdnsBrowser.InterfaceAddress[] nothingUsable = {loopback(), down("eth0", "10.0.0.2"),
                withoutMulticast("eth1", "10.0.0.3"), lan("eth2", "169.254.0.4"), lan("eth2", "2001:db8::4"),
                tunnel("wg0", "10.8.0.5")};

        assertThatThrownBy(() -> automatic(NO_ROUTE, UNRESOLVED, nothingUsable))
                .isInstanceOf(UnknownHostException.class)
                .hasMessage("No multicast-capable IPv4 interface is available");
    }

    private static MdnsBrowser.MdnsBinding configured(String setting, List<MdnsBrowser.InterfaceAddress> interfaces)
            throws Exception {
        return MdnsBrowser.chooseBinding(setting, null, interfaces, UNUSED, UNUSED);
    }

    private static MdnsBrowser.MdnsBinding automatic(MdnsBrowser.AddressLookup routed,
                                                     MdnsBrowser.AddressLookup localHost,
                                                     MdnsBrowser.InterfaceAddress... interfaces) throws Exception {
        return MdnsBrowser.chooseBinding("", null, List.of(interfaces), routed, localHost);
    }

    private static MdnsBrowser.AddressLookup at(String address) {
        return () -> InetAddress.ofLiteral(address);
    }

    private static MdnsBrowser.MdnsBinding binding(String address, String interfaceName,
                                                   MdnsBrowser.MdnsBinding.Chosen chosen) {
        return new MdnsBrowser.MdnsBinding(InetAddress.ofLiteral(address), interfaceName, chosen);
    }

    private static MdnsBrowser.InterfaceAddress lan(String name, String address) {
        return new MdnsBrowser.InterfaceAddress(name, InetAddress.ofLiteral(address), true, true, false, false);
    }

    private static MdnsBrowser.InterfaceAddress down(String name, String address) {
        return new MdnsBrowser.InterfaceAddress(name, InetAddress.ofLiteral(address), false, true, false, false);
    }

    private static MdnsBrowser.InterfaceAddress withoutMulticast(String name, String address) {
        return new MdnsBrowser.InterfaceAddress(name, InetAddress.ofLiteral(address), true, false, false, false);
    }

    /** Claims multicast, so only its being loopback keeps it out. */
    private static MdnsBrowser.InterfaceAddress loopback() {
        return new MdnsBrowser.InterfaceAddress("lo", InetAddress.ofLiteral("127.0.0.1"), true, true, true, false);
    }

    /** A point-to-point link such as a VPN tunnel. */
    private static MdnsBrowser.InterfaceAddress tunnel(String name, String address) {
        return new MdnsBrowser.InterfaceAddress(name, InetAddress.ofLiteral(address), true, true, false, true);
    }

    @Test
    void mapsAResolutionAndPrefersAnIpv4Address() throws Exception {
        InetAddress v6 = InetAddress.getByName("fe80::1");
        InetAddress v4 = InetAddress.getByName("192.168.1.60");

        MdnsBrowser.MdnsService service = MdnsBrowser.toService("_googlecast._tcp.local.", "Chromecast-abc",
                new InetAddress[]{v6, v4}, 8009, Map.of("fn", "Kitchen")).orElseThrow();

        assertThat(service.host()).contains("192.168.1.60");
        assertThat(service.txt()).containsEntry("fn", "Kitchen");
    }

    @Test
    void ignoresAResolutionWithoutAddressOrPort() throws Exception {
        assertThat(MdnsBrowser.toService("t", "n", new InetAddress[0], 8009, Map.of())).isEmpty();
        assertThat(MdnsBrowser.toService("t", "n", new InetAddress[]{InetAddress.getByName("10.0.0.1")}, 0, Map.of()))
                .isEmpty();
    }

    @Test
    void dispatchesOnlyToListenersOfTheResolvedType() throws Exception {
        MdnsBrowser browser = new MdnsBrowser(false);
        List<String> cast = new CopyOnWriteArrayList<>();
        List<String> androidTv = new CopyOnWriteArrayList<>();
        browser.browse("_googlecast._tcp.local.", listener(cast));
        browser.browse("_androidtvremote2._tcp.local.", listener(androidTv));

        browser.dispatchResolved(new MdnsBrowser.MdnsService("_googlecast._tcp.local.", "Chromecast-abc",
                List.of(InetAddress.getByName("10.0.0.9")), 8009, Map.of()));
        browser.dispatchRemoved("_googlecast._tcp.local.", "Chromecast-abc");

        assertThat(cast).containsExactly("resolved Chromecast-abc", "removed Chromecast-abc");
        assertThat(androidTv).isEmpty();
    }

    @Test
    void aFailingListenerDoesNotStopTheOthers() throws Exception {
        MdnsBrowser browser = new MdnsBrowser(false);
        List<String> seen = new CopyOnWriteArrayList<>();
        browser.browse("t", new MdnsBrowser.Listener() {
            @Override
            public void resolved(MdnsBrowser.MdnsService service) {
                throw new IllegalStateException("boom");
            }

            @Override
            public void removed(String serviceType, String name) {
                // this listener only exists to throw from resolved()
            }
        });
        browser.browse("t", listener(seen));

        browser.dispatchResolved(new MdnsBrowser.MdnsService("t", "x", List.of(InetAddress.getByName("10.0.0.9")), 1, Map.of()));

        assertThat(seen).containsExactly("resolved x");
    }

    @Test
    void aListenerFailingOnARemovalDoesNotStopTheOthers() {
        MdnsBrowser browser = new MdnsBrowser(false);
        List<String> seen = new CopyOnWriteArrayList<>();
        browser.browse("t", new MdnsBrowser.Listener() {
            @Override
            public void resolved(MdnsBrowser.MdnsService service) {
                // this listener only exists to throw from removed()
            }

            @Override
            public void removed(String serviceType, String name) {
                throw new IllegalStateException("boom");
            }
        });
        browser.browse("t", listener(seen));

        browser.dispatchRemoved("t", "x");

        assertThat(seen).containsExactly("removed x");
    }

    private static MdnsBrowser.Listener listener(List<String> seen) {
        return new MdnsBrowser.Listener() {
            @Override
            public void resolved(MdnsBrowser.MdnsService service) {
                seen.add("resolved " + service.name());
            }

            @Override
            public void removed(String serviceType, String name) {
                seen.add("removed " + name);
            }
        };
    }
}
