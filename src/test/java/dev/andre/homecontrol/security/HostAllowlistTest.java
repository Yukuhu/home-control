package dev.andre.homecontrol.security;

import ch.qos.logback.classic.Level;
import dev.andre.homecontrol.testsupport.LoggedLines;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class HostAllowlistTest {

    private final HostAllowlist hosts = new HostAllowlist(List.of("https://home.example.org", "http://proxy.example.net:8443"),
            List.of("remote.example.com", "*.tv.example.com", " ", ""));

    @ParameterizedTest
    @ValueSource(strings = {"192.168.1.10", "192.168.1.10:8080", "10.0.0.1:1", "127.0.0.1:65535",
            "[::1]", "[::1]:8080", "[fe80::1ff:fe23:4567:890a]:8080", "[2001:db8::1]",
            "localhost", "localhost:8080", "LocalHost:8080", "nas", "nas:8080", "home-control",
            "tv.local", "Living-Room.local:8080", "home-control.lan", "box.home.arpa:80", "svc.internal",
            "home.example.org", "home.example.org:443", "proxy.example.net", "proxy.example.net:8443",
            "remote.example.com", "remote.example.com:8080", "a.tv.example.com", "b.a.tv.example.com:8080"})
    void allowsLanNamesIpLiteralsAndConfiguredHosts(String host) {
        assertThat(hosts.allows(host)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"evil.example", "evil.example:8080", "192.168.1.10.nip.io", "attacker.com",
            "tv.local.evil.example", "evil.example.local.", "localhost.", "evil.example.",
            "tv.example.com", "other.remote.example.com", "xtv.example.com", "home.example.org.evil.example",
            "", " ", "[::1", "::1", "[::1]x", "[not-an-ip]:80", "[::1]:", "1.2.3.4:", "1.2.3.4:99999", "1.2.3.4:0",
            "host:abc", "user@localhost", "localhost/x", "a..local", ".local", "local.", "-bad.local", "bad-.lan",
            "300.1.1.1", "1.2.3.4.5", "tv.local:80:80", "tv\0.local", "t v.local"})
    void refusesEverythingElse(String host) {
        assertThat(hosts.allows(host)).isFalse();
    }

    @Test
    void aMissingHostIsRefused() {
        assertThat(hosts.allows(null)).isFalse();
    }

    @Test
    void worksWithoutAnyConfiguration() {
        HostAllowlist defaults = new HostAllowlist(null, null);

        assertThat(defaults.allows("192.168.1.10:8080")).isTrue();
        assertThat(defaults.allows("tv.local")).isTrue();
        assertThat(defaults.allows("home.example.org")).isFalse();
    }

    @Test
    void aMalformedConfiguredOriginIsIgnoredRatherThanAllowingEverything() {
        HostAllowlist odd = new HostAllowlist(List.of("not a uri", "null", "*"), List.of("*", "*.", "*.com."));

        assertThat(odd.allows("evil.example")).isFalse();
        assertThat(odd.allows("tv.local")).isTrue();
    }

    /** The setting beside it takes origins, and an address bar gives a whole address. */
    @ParameterizedTest
    @ValueSource(strings = {"https://home.example.org", "https://home.example.org:8443/", "HTTP://Home.Example.org/setup?tab=1",
            "home.example.org:8443", " home.example.org:443 "})
    void anEntryThatNamesTheHostInAnAddressOrWithAPortAllowsThatHostOnly(String entry) {
        try (LoggedLines lines = new LoggedLines(HostAllowlist.class)) {
            HostAllowlist named = new HostAllowlist(List.of(), List.of(entry));

            assertThat(named.allows("home.example.org")).isTrue();
            assertThat(named.allows("home.example.org:9000")).as("a port never mattered").isTrue();
            assertThat(named.allows("a.home.example.org")).isFalse();
            assertThat(named.allows("example.org")).isFalse();
            assertThat(lines.all()).isEmpty();
        }
    }

    @Test
    void aPortAfterAWildcardIsLeftOutToo() {
        HostAllowlist named = new HostAllowlist(List.of(), List.of("*.home.example.org:8443"));

        assertThat(named.allows("a.home.example.org:8443")).isTrue();
        assertThat(named.allows("home.example.org")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"*", "*.", "*.com", "*.com.", "https://*.example.org", "https://", "https:/home.example.org",
            "home.example.org:https", "home.example.org:99999", "home.example.org/", "home.example.org other.example.org"})
    void anEntryThatNamesNoHostAllowsNothingAndIsNamedInTheLog(String entry) {
        try (LoggedLines lines = new LoggedLines(HostAllowlist.class)) {
            HostAllowlist odd = new HostAllowlist(List.of(), List.of("", entry));

            assertThat(List.of("home.example.org", "a.example.org", "other.example.org", "evil.com", "evil.example"))
                    .noneMatch(odd::allows);
            assertThat(lines.at(Level.WARN)).singleElement().asString()
                    .startsWith("home-control.security.allowed-hosts (HOME_CONTROL_ALLOWED_HOSTS): \"" + entry + "\"")
                    .contains("such as home.example.org");
        }
    }

    /** To the eye the host stands before the @, to a browser after it, and what does stand there can be a password. */
    @ParameterizedTest
    @ValueSource(strings = {"https://home.example.org:swordfish@evil.example/", "https://me:sword?fish#@evil.example",
            "https://home.example.org/?email=me@evil.example&token=swordfish"})
    void anAddressWithAnAtSignAllowsNothingAndIsNotLogged(String entry) {
        try (LoggedLines lines = new LoggedLines(HostAllowlist.class)) {
            HostAllowlist odd = new HostAllowlist(List.of(), List.of(entry));

            assertThat(odd.allows("home.example.org")).isFalse();
            assertThat(odd.allows("evil.example")).isFalse();
            assertThat(lines.at(Level.WARN)).singleElement().asString().contains(": \"…@…\" is not used")
                    .doesNotContain("sword", "fish");
        }
    }

    @Test
    void whatIsAnsweredWithoutAnEntryNeedsNoWarning() {
        try (LoggedLines lines = new LoggedLines(HostAllowlist.class)) {
            HostAllowlist needless = new HostAllowlist(List.of(), List.of("192.168.1.10:8080",
                    "http://192.168.1.10:8080/", "[::1]:8080", "http://[::1]:8080", "tv.local", "*.local"));

            assertThat(List.of("192.168.1.10:8080", "[::1]:8080", "tv.local")).allMatch(needless::allows);
            assertThat(lines.all()).isEmpty();
        }
    }

    @Test
    void aBracketedHostMustBeAnIpv6LiteralWithAValidPortIfAny() {
        assertThat(hosts.allows("[::1]:1")).isTrue();
        assertThat(hosts.allows("[::1]:65535")).isTrue();
        assertThat(hosts.allows("[::1]:0")).isFalse();
        assertThat(hosts.allows("[::1]:65536")).isFalse();
        assertThat(hosts.allows("[::1]]")).isFalse();
        assertThat(hosts.allows("[localhost]")).isFalse();
        assertThat(hosts.allows("[192.168.1.10]:80")).isFalse();
        assertThat(hosts.allows("[]")).isFalse();
    }
}
