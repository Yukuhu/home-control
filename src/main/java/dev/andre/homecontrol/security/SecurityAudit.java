package dev.andre.homecontrol.security;

import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.FailureText;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.regex.Pattern;

/**
 * One log line per security event, through a logger of its own, so the household can find out afterwards who logged
 * in, who was locked out and who changed what. Every line names the address the request came from, as the login limit
 * counts it ({@link LoginContext#clientAddress()}), and never a password, a code, a key or a URL. Names and addresses
 * a client can choose are quoted or stripped, so that none starts a line, or ends its quotes and writes the rest of
 * one. Wrong passwords cannot flood the log: only a checked guess is logged, and {@link LoginRateLimiter} lets no more
 * than its total be checked in a window.
 */
public final class SecurityAudit {

    /** The logger's name, which the guides give: a level set for it switches the lines on and off. */
    private static final String LOGGER = "dev.andre.homecontrol.security.audit";

    private static final Logger log = LoggerFactory.getLogger(LOGGER);
    /** Longer than any address, IPv6 with a zone included. */
    private static final int MAX_ADDRESS_LENGTH = 64;
    /** A trusted proxy may pass on whatever a browser called itself in {@code X-Forwarded-For}. */
    private static final Pattern NOT_IN_AN_ADDRESS = Pattern.compile("[^0-9A-Za-z.:%_-]");

    private SecurityAudit() {
    }

    static void loginSucceeded(String clientAddress) {
        String from = address(clientAddress);
        log.info("Login succeeded, from {}", from);
    }

    static void loginFailed(String clientAddress) {
        String from = address(clientAddress);
        log.warn("Login failed: wrong password, from {}", from);
    }

    /** Someone who is logged in guessed at the current password, which a change or removal asks for. */
    static void passwordChangeFailed(String clientAddress) {
        String from = address(clientAddress);
        log.warn("Login password not changed: wrong current password, from {}", from);
    }

    /** {@code clientAddress} made the guess that set the lockout off. */
    public static void lockedOut(LoginRateLimiter.Lockout lockout, String clientAddress) {
        String from = address(clientAddress);
        if (lockout.everyone()) {
            log.warn("Login locked for every address for {} min: too many wrong passwords in total, the last from {}",
                    lockout.minutes(), from);
        } else {
            log.warn("Login locked for one address for {} min: too many wrong passwords, from {}",
                    lockout.minutes(), from);
        }
    }

    static void passwordSet(String clientAddress) {
        String from = address(clientAddress);
        log.info("First login password set, from {}", from);
    }

    static void passwordChanged(String clientAddress) {
        String from = address(clientAddress);
        log.info("Login password changed, from {}", from);
    }

    static void passwordRemoved(String clientAddress) {
        String from = address(clientAddress);
        log.warn("Login password removed, from {}", from);
    }

    /** The one event that comes from a setting rather than from a request. */
    static void loginReset() {
        log.warn("Login reset applied at startup, by home-control.security.reset-login");
    }

    public static void themeInstalled(String name, String id, String clientAddress) {
        String theme = quoted(name);
        String from = address(clientAddress);
        log.info("Theme installed: {} ({}), from {}", theme, id, from);
    }

    public static void themeRemoved(String id, String clientAddress) {
        String theme = FailureText.oneLine(id);
        String from = address(clientAddress);
        log.info("Theme removed: {}, from {}", theme, from);
    }

    public static void devicePaired(Device device, String clientAddress) {
        String name = quoted(device.name());
        String from = address(clientAddress);
        log.info("Device paired: {} ({}), from {}", name, device.id(), from);
    }

    public static void deviceForgotten(Device device, String clientAddress) {
        String name = quoted(device.name());
        String from = address(clientAddress);
        log.info("Device forgotten: {} ({}), from {}", name, device.id(), from);
    }

    /** {@code source} names the kind of account in words of the caller's own, never a server, a label or a link. */
    public static void sourceConnected(String source, String clientAddress) {
        String from = address(clientAddress);
        log.info("Source connected: {}, from {}", source, from);
    }

    /** See {@link #sourceConnected}. */
    public static void sourceDisconnected(String source, String clientAddress) {
        String from = address(clientAddress);
        log.info("Source disconnected: {}, from {}", source, from);
    }

    /** On one line, and in quotes that the name itself cannot end. */
    private static String quoted(String name) {
        return '"' + FailureText.oneLine(name).replace('"', '\'') + '"';
    }

    private static String address(String clientAddress) {
        if (clientAddress == null || clientAddress.isBlank()) {
            return "an unknown address";
        }
        String known = clientAddress.length() <= MAX_ADDRESS_LENGTH ? clientAddress
                : clientAddress.substring(0, MAX_ADDRESS_LENGTH);
        return NOT_IN_AN_ADDRESS.matcher(known).replaceAll("?");
    }
}
