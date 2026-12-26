package dev.andre.homecontrol.discovery;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import javax.jmdns.JmDNS;
import javax.jmdns.ServiceEvent;
import javax.jmdns.ServiceInfo;
import javax.jmdns.ServiceListener;
import java.net.BindException;
import java.net.InetAddress;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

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
     * gateway, or a VPN holding the route) and the host name on 127.0.1.1, the bridge came first and won. br-media is
     * a Docker network's bridge that someone named.
     */
    @ParameterizedTest
    @ValueSource(strings = {"docker0", "br-3f9c2a7e1b04", "br-media", "veth4e1d2c3", "virbr0", "podman0",
            "cni-podman0", "cni0", "flannel.1", "lxcbr0", "lxdbr0", "incusbr0"})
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

    /** A host whose interfaces come up while the browser runs, with a mock for every jmDNS opened on one of them. */
    private static final class LateHost {

        final List<MdnsBrowser.InterfaceAddress> interfaces = new CopyOnWriteArrayList<>();
        final AtomicInteger looks = new AtomicInteger();
        /** The addresses listened on, in order, and the jmDNS of each. */
        final List<String> addresses = new CopyOnWriteArrayList<>();
        final List<JmDNS> opened = new CopyOnWriteArrayList<>();
        /** What a look at the interfaces waits for, as a DNS server that does not answer makes it wait. */
        final Semaphore answers = new Semaphore(Integer.MAX_VALUE);

        MdnsBrowser browser(String setting) {
            return new MdnsBrowser(true, () -> {
                looks.incrementAndGet();
                answers.acquireUninterruptibly();
                return MdnsBrowser.chooseBinding(setting, null, List.copyOf(interfaces), NO_ROUTE, UNRESOLVED);
            }, address -> {
                JmDNS jmdns = mock(JmDNS.class);
                opened.add(jmdns);
                addresses.add(address.getHostAddress());
                return jmdns;
            }, Duration.ofMillis(20));
        }

        void looksAgain(int times) {
            int before = looks.get();
            await().until(() -> looks.get() >= before + times);
        }

        void looksNoMore() {
            int before = looks.get();
            await().during(Duration.ofMillis(200)).atMost(Duration.ofSeconds(2)).until(() -> looks.get() == before);
        }
    }

    private static final String CAST = "_googlecast._tcp.local.";

    /** What jmDNS tells the listener it was given when it resolved a receiver. */
    private static void resolveOn(JmDNS jmdns, String name) {
        ArgumentCaptor<ServiceListener> listening = ArgumentCaptor.forClass(ServiceListener.class);
        verify(jmdns, timeout(5_000)).addServiceListener(eq(CAST), listening.capture());
        ServiceInfo info = mock(ServiceInfo.class);
        given(info.getName()).willReturn(name);
        given(info.getPort()).willReturn(8009);
        given(info.getInetAddresses()).willReturn(new InetAddress[]{InetAddress.ofLiteral("192.168.1.60")});
        given(info.getPropertyNames()).willReturn(Collections.emptyEnumeration());
        ServiceEvent event = mock(ServiceEvent.class);
        given(event.getInfo()).willReturn(info);
        listening.getValue().serviceResolved(event);
    }

    /** After a power cut this host is up before the router gives it an address. */
    @ParameterizedTest
    @ValueSource(strings = {"", "eth0"})
    void aNetworkThatComesUpAfterTheStartIsListenedOn(String setting, CapturedOutput output) {
        LateHost host = new LateHost();
        List<String> seen = new CopyOnWriteArrayList<>();
        try (MdnsBrowser browser = host.browser(setting)) {
            browser.browse(CAST, listener(seen));
            browser.start();
            host.looksAgain(3);
            assertThat(host.addresses).isEmpty();

            host.interfaces.add(lan("eth0", "192.168.1.20"));

            await().until(() -> host.opened.size() == 1);
            resolveOn(host.opened.getFirst(), "Kitchen");
            assertThat(seen).containsExactly("resolved Kitchen");
            assertThat(host.addresses).containsExactly("192.168.1.20");
            host.looksNoMore();
        }
        assertThat(output.getOut()).containsOnlyOnce("Could not start mDNS discovery")
                .containsOnlyOnce("mDNS discovery on 192.168.1.20 (eth0, ");
    }

    /**
     * The start found nothing better: only Docker's bridge was up, or the card the setting names had given itself an
     * address, as many do while no router answers.
     */
    @ParameterizedTest
    @CsvSource({"'', docker0, 172.17.0.1", "eth0, eth0, 169.254.9.9"})
    void theHouseholdsNetworkIsListenedOnInPlaceOfAMakeshiftOnceItIsUp(String setting, String name, String address)
            throws Exception {
        LateHost host = new LateHost();
        host.interfaces.add(lan(name, address));
        List<String> seen = new CopyOnWriteArrayList<>();
        try (MdnsBrowser browser = host.browser(setting)) {
            browser.browse(CAST, listener(seen));
            browser.start();
            host.looksAgain(3);
            assertThat(host.addresses).as("it is not opened again and again").containsExactly(address);

            host.interfaces.add(lan("eth0", "192.168.1.20"));

            await().until(() -> host.opened.size() == 2);
            verify(host.opened.getFirst(), timeout(5_000)).close();
            resolveOn(host.opened.getLast(), "Kitchen");
            assertThat(seen).containsExactly("resolved Kitchen");
            assertThat(host.addresses).containsExactly(address, "192.168.1.20");
            host.looksNoMore();
            verify(host.opened.getLast(), never()).close();
        }
        verify(host.opened.getLast()).close();
    }

    /** Whatever comes up later. br-lan is what OpenWrt calls the bridge of the household's network. */
    @ParameterizedTest
    @ValueSource(strings = {"eth0", "br-lan"})
    void aStartOnTheHouseholdsNetworkLooksForNoOther(String name) {
        LateHost host = new LateHost();
        host.interfaces.add(lan("docker0", "172.17.0.1"));
        host.interfaces.add(lan(name, "192.168.1.20"));
        try (MdnsBrowser browser = host.browser("")) {
            browser.start();
            host.interfaces.add(lan("zt0", "10.147.17.5"));

            host.looksNoMore();
            assertThat(host.looks).hasValue(1);
            assertThat(host.addresses).containsExactly("192.168.1.20");
        }
    }

    /** Also when it closes while a look at the interfaces is under way, for which it does not wait. */
    @Test
    void closingEndsTheLookingForANetwork() {
        LateHost host = new LateHost();
        try (MdnsBrowser browser = host.browser("")) {
            browser.start();
            host.answers.drainPermits();
            host.looksAgain(1);
        }

        host.interfaces.add(lan("eth0", "192.168.1.20"));
        host.answers.release(Integer.MAX_VALUE);

        host.looksNoMore();
        assertThat(host.addresses).isEmpty();
    }

    /**
     * jmDNS opens one socket on every address and then one on this address, and leaves both open when the second fails.
     * net.mdns.interface may give such an address, and then every look would leave two more.
     */
    @Test
    void jmdnsIsNotOpenedOnAnAddressThisHostDoesNotHave() {
        InetAddress elsewhere = InetAddress.ofLiteral("192.0.2.1");
        try (MockedStatic<JmDNS> jmdns = mockStatic(JmDNS.class)) {
            assertThatThrownBy(() -> MdnsBrowser.open(elsewhere)).isInstanceOf(BindException.class);

            jmdns.verifyNoInteractions();
        }
    }

    @Test
    void onlyWhatABetterChoiceMayReplaceIsMakeshift() {
        assertThat(binding("172.17.0.1", "docker0", MdnsBrowser.MdnsBinding.Chosen.HOST_NAME).makeshift()).isTrue();
        assertThat(binding("172.18.0.1", "br-3f9c2a7e1b04", MdnsBrowser.MdnsBinding.Chosen.FIRST_INTERFACE).makeshift())
                .isTrue();
        assertThat(binding("192.168.1.20", "br-lan", MdnsBrowser.MdnsBinding.Chosen.FIRST_INTERFACE).makeshift())
                .as("Docker gives no bridge of its own such a name").isFalse();
        assertThat(binding("192.168.1.20", "eth0", MdnsBrowser.MdnsBinding.Chosen.ROUTE).makeshift()).isFalse();
        assertThat(binding("192.168.1.20", "virbr1", MdnsBrowser.MdnsBinding.Chosen.ROUTE).makeshift())
                .as("the host's traffic leaves by it, whatever its name").isFalse();
        assertThat(binding("172.17.0.1", "docker0", MdnsBrowser.MdnsBinding.Chosen.SETTING).makeshift()).isFalse();
        assertThat(binding("169.254.9.9", "eth0", MdnsBrowser.MdnsBinding.Chosen.SETTING).makeshift())
                .as("the router has not given the interface an address yet").isTrue();
        assertThat(binding("172.17.0.1", "docker0", MdnsBrowser.MdnsBinding.Chosen.LEGACY_SETTING).makeshift())
                .isFalse();
        assertThat(binding("10.0.0.7", "unknown interface", MdnsBrowser.MdnsBinding.Chosen.LEGACY_SETTING).makeshift())
                .as("the address is on no interface yet").isTrue();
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
