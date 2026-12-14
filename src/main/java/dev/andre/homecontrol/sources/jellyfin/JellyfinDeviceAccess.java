package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.content.JellyfinAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * What Home Control's Jellyfin sign-in lets a paired device's own Jellyfin app do (ADR 0011). A Quick Connect code
 * travels in the approval's query string: it is passed to no log line, no reason and no exception here, and
 * {@link JellyfinClient} names a host and never a request's address when a call fails.
 */
final class JellyfinDeviceAccess implements JellyfinAccess {

    private static final Logger log = LoggerFactory.getLogger(JellyfinDeviceAccess.class);

    /** The protocol's rule for the server and user ids a device is told. */
    private static final Pattern ID = Pattern.compile("[0-9a-fA-F-]{1,64}");
    private static final Pattern PRINTABLE_ASCII = Pattern.compile("[\\x20-\\x7E]+");
    private static final int MAX_ADDRESS_LENGTH = 2048;
    private static final int MAX_PORT = 65_535;
    /** The rule a bad address for devices breaks; the ids' rules have another remedy. */
    private static final String ADDRESS_RULE = "the address for devices";
    /** How much of an address a log line shows. */
    private static final int MAX_SHOWN = 200;

    private static final Approval.Refused NOT_SIGNED_IN = refused(Refusal.NOT_SIGNED_IN, "Home Control is not signed in to Jellyfin.");
    private static final Approval.Refused UNREACHABLE = refused(Refusal.UNREACHABLE, "Jellyfin did not answer.");
    private static final Approval.Refused EXPIRED = refused(Refusal.EXPIRED, "Jellyfin no longer knows this code.");
    private static final Approval.Refused APPROVAL_UNSUPPORTED = refused(Refusal.APPROVAL_UNSUPPORTED,
            "Jellyfin refused Home Control's credential for approving codes.");
    private static final Approval.Refused FAILED = refused(Refusal.FAILED, "Jellyfin could not approve the code.");

    private final JellyfinSetupService setup;
    private final JellyfinClient client;
    /** What was already warned about, so a device asking again and again fills no log. */
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    JellyfinDeviceAccess(JellyfinSetupService setup, JellyfinClient client) {
        this.setup = setup;
        this.client = client;
    }

    /**
     * Whether a device may be told this server: its address for devices is not local-looking and no field breaks the
     * protocol's rule. Asks the settings alone: no I/O, and no log line ({@link #endpoint()} warns).
     */
    static boolean tellsDevices(JellyfinSettings settings) {
        return !settings.deviceAddressLooksLocal() && brokenRule(settings, settings.deviceServerUrl()) == null;
    }

    @Override
    public Optional<Endpoint> endpoint() {
        Optional<JellyfinSettings> settings = setup.settings();
        if (settings.isEmpty() || setup.connection().isEmpty()) {
            return Optional.empty();
        }
        JellyfinSettings current = settings.get();
        URI address = current.deviceServerUrl();
        if (current.deviceAddressLooksLocal()) {
            warnOnce("looks local", address, "Home Control tells devices no Jellyfin address: " + shown(address)
                    + " (Setup's address for devices) is one a device cannot reach. Enter an address of the server "
                    + "that devices can open.");
            return Optional.empty();
        }
        String broken = brokenRule(current, address);
        if (broken != null) {
            warnOnce(broken, address, "Home Control tells devices no Jellyfin address: " + broken
                    + " breaks the protocol's rules (Setup's address for devices: " + shown(address) + ")."
                    + (ADDRESS_RULE.equals(broken) ? "" : " Connect Jellyfin again in Setup."));
            return Optional.empty();
        }
        return Optional.of(new Endpoint(address, current.serverId(), current.userId()));
    }

    @Override
    public Approval approveQuickConnect(String code, Duration within) {
        Optional<JellyfinConnection> connection = setup.connection();
        if (connection.isEmpty() || connection.get().userId() == null) {
            return NOT_SIGNED_IN;
        }
        if (code == null || code.isBlank()) {
            return FAILED;
        }
        try {
            // The user is always named: an API key approves only for a named user, and a user's own token approves either way.
            var answer = client.post(connection.get(), "/QuickConnect/Authorize",
                    Map.of("code", code, "userId", connection.get().userId()), null, within);
            return answer.isBoolean() && answer.asBoolean() ? new Approval.Approved() : FAILED;
        } catch (JellyfinException e) {
            return refusal(e.kind());
        }
    }

    @Override
    public Link linkClient(String deviceId, String jellyfinDeviceId, String userId) {
        Optional<JellyfinSetupService.LinkChange> change;
        try {
            // The user is checked there, under the lock, by the settings the link is written into.
            change = setup.linkOwn(jellyfinDeviceId, deviceId, userId);
        } catch (JellyfinException _) {
            return Link.NOT_SIGNED_IN;
        }
        if (change.isEmpty()) {
            return Link.ANOTHER_USER;
        }
        if (!change.get().changed()) {
            return Link.UNCHANGED;
        }
        if (change.get().movedFrom() != null) {
            log.info("The Jellyfin app {} moved from the device {} to the device {}.", jellyfinDeviceId,
                    change.get().movedFrom(), deviceId);
        }
        return Link.LINKED;
    }

    @Override
    public Subscription subscribe(Runnable listener) {
        Runnable remove = setup.onChanged(listener);
        return remove::run;
    }

    private static Approval.Refused refusal(ContentSourceException.Kind kind) {
        return switch (kind) {
            case NOT_FOUND -> EXPIRED;
            case UNAUTHORIZED -> APPROVAL_UNSUPPORTED;
            // A deadline that passed while waiting for a slot is RATE_LIMITED; one that passed later is UNREACHABLE.
            case UNREACHABLE, RATE_LIMITED -> UNREACHABLE;
            default -> FAILED;
        };
    }

    private static Approval.Refused refused(Refusal why, String reason) {
        return new Approval.Refused(why, reason);
    }

    /** The first thing a device would ignore the message for, or null. */
    private static String brokenRule(JellyfinSettings settings, URI address) {
        if (!validId(settings.serverId())) {
            return "the server id";
        }
        if (!validId(settings.userId())) {
            return "the user id";
        }
        return validAddress(address) ? null : ADDRESS_RULE;
    }

    /** Warns once per cause and address: another bad address, or another broken rule, is told again. */
    private void warnOnce(String cause, URI address, String message) {
        if (warned.add(cause + "|" + shown(address))) {
            log.warn(message);
        }
    }

    private static boolean validId(String id) {
        return id != null && ID.matcher(id).matches();
    }

    private static boolean validAddress(URI address) {
        String text = address.toString();
        return text.length() <= MAX_ADDRESS_LENGTH && PRINTABLE_ASCII.matcher(text).matches()
                && ("http".equalsIgnoreCase(address.getScheme()) || "https".equalsIgnoreCase(address.getScheme()))
                && address.getHost() != null && validPort(address.getPort()) && address.getRawUserInfo() == null
                && address.getRawQuery() == null && address.getRawFragment() == null;
    }

    /** None, or one of 1 to 65535: {@link URI} reads any number of digits that fits an int. */
    private static boolean validPort(int port) {
        return port == -1 || (port >= 1 && port <= MAX_PORT);
    }

    /** The address without anything that could be a credential, for a log line. */
    private static String shown(URI address) {
        String text = address.getScheme() + "://" + (address.getHost() == null ? "(no host)" : address.getHost())
                + (address.getPort() >= 0 ? ":" + address.getPort() : "")
                + (address.getRawPath() == null ? "" : address.getRawPath());
        return text.length() <= MAX_SHOWN ? text : text.substring(0, MAX_SHOWN) + "...";
    }
}
