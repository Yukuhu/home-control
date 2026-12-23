package dev.andre.homecontrol.security;

import ch.qos.logback.classic.Level;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceKind;
import dev.andre.homecontrol.testsupport.LoggedLines;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** What the security log's lines say, and that no name or address a client chooses can write one. */
class SecurityAuditTest {

    private static final String ADDRESS = "192.168.1.20";

    private final LoggedLines lines = LoggedLines.ofTheSecurityLog();

    @AfterEach
    void stopListening() {
        lines.close();
    }

    private static Device named(String name) {
        return new Device("tizen-192-168-1-30", name, DeviceKind.TIZEN, "192.168.1.30", Map.of(), Instant.EPOCH);
    }

    @Test
    void namesAreQuotedWithTheIdBesideThem() {
        SecurityAudit.devicePaired(named("Bedroom TV"), ADDRESS);
        SecurityAudit.themeInstalled("Neon", "shared-neon", ADDRESS);

        assertThat(lines.at(Level.INFO)).containsExactly(
                "Device paired: \"Bedroom TV\" (tizen-192-168-1-30), from 192.168.1.20",
                "Theme installed: \"Neon\" (shared-neon), from 192.168.1.20");
    }

    @Test
    void aNameCannotStartALineOrEndItsQuotes() {
        SecurityAudit.deviceForgotten(
                named("TV\" (tv), from 10.0.0.1\r\nLogin succeeded, from 10.0.0.1\u2028\u0085\u001b[31m"), ADDRESS);

        assertThat(lines.all()).singleElement().asString()
                .isEqualTo("Device forgotten: \"TV' (tv), from 10.0.0.1  Login succeeded, from 10.0.0.1   [31m\""
                        + " (tizen-192-168-1-30), from 192.168.1.20");
    }

    /** A trusted proxy that passes a browser's own X-Forwarded-For on hands over whatever the browser wrote. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            fe80::1%eth0                          | fe80::1%eth0
            10.0.0.1, from 10.0.0.2               | 10.0.0.1??from?10.0.0.2
            '10.0.0.1\u0085Login succeeded'       | 10.0.0.1?Login?succeeded
            ''                                    | an unknown address
            """)
    void anAddressHoldsNothingButAnAddress(String clientAddress, String logged) {
        SecurityAudit.loginFailed(clientAddress);

        assertThat(lines.at(Level.WARN)).containsExactly("Login failed: wrong password, from " + logged);
    }

    @Test
    void anAddressIsNeverLongerThanAnAddressCanBe() {
        SecurityAudit.loginFailed("a".repeat(5000));

        assertThat(lines.all()).containsExactly("Login failed: wrong password, from " + "a".repeat(64));
    }

    @Test
    void aRequestWithoutAnAddressIsStillLogged() {
        SecurityAudit.loginSucceeded(null);

        assertThat(lines.all()).containsExactly("Login succeeded, from an unknown address");
    }

    @Test
    void aLockoutSaysWhomItKeepsOutAndForHowLong() {
        SecurityAudit.lockedOut(new LoginRateLimiter.Lockout(Duration.ofSeconds(841), false), ADDRESS);
        SecurityAudit.lockedOut(new LoginRateLimiter.Lockout(Duration.ofSeconds(20), true), ADDRESS);

        assertThat(lines.at(Level.WARN)).containsExactly(
                "Login locked for one address for 15 min: too many wrong passwords, from 192.168.1.20",
                "Login locked for every address for 1 min: too many wrong passwords in total, the last from"
                        + " 192.168.1.20");
    }

    @Test
    void sourcesAreNamedByKind() {
        SecurityAudit.sourceConnected("Jellyfin", ADDRESS);
        SecurityAudit.sourceDisconnected("Jellyfin", ADDRESS);
        SecurityAudit.themeRemoved("shared-neon", ADDRESS);

        assertThat(lines.at(Level.INFO)).containsExactly("Source connected: Jellyfin, from 192.168.1.20",
                "Source disconnected: Jellyfin, from 192.168.1.20", "Theme removed: shared-neon, from 192.168.1.20");
    }

    /** The id comes with the request. The catalog removes only a theme it has, and the line does not rely on that. */
    @Test
    void aThemesIdCannotStartALineOfItsOwn() {
        SecurityAudit.themeRemoved("neon\nLogin succeeded", ADDRESS);

        assertThat(lines.all()).containsExactly("Theme removed: neon Login succeeded, from 192.168.1.20");
    }
}
