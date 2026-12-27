package dev.andre.homecontrol.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The host names this app answers to. A DNS-rebinding page reaches the app under the attacker's
 * own name, so Origin and Host agree and only the name gives it away: IP literals, localhost,
 * single-label names and LAN suffixes are allowed, plus the hosts of trusted origins and
 * {@code home-control.security.allowed-hosts} (exact names or {@code *.suffix}). An entry that names no host allows
 * nothing and is named in the log.
 */
public final class HostAllowlist {

    private static final Logger log = LoggerFactory.getLogger(HostAllowlist.class);

    private static final List<String> LAN_SUFFIXES = List.of(".local", ".lan", ".home.arpa", ".internal");
    private static final Pattern LABEL = Pattern.compile("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?");
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final Pattern PORT = Pattern.compile("\\d{1,5}");
    private static final Pattern IPV6_CHARS = Pattern.compile("[0-9a-fA-F:.]+");

    private final Set<String> exactHosts = new HashSet<>();
    private final Set<String> suffixes = new HashSet<>();

    public HostAllowlist(List<String> trustedOrigins, List<String> allowedHosts) {
        if (trustedOrigins != null) {
            trustedOrigins.stream().filter(origin -> origin != null && !origin.isBlank())
                    .map(HostAllowlist::hostOfOrigin)
                    .filter(host -> host != null && isName(host))
                    .forEach(exactHosts::add);
        }
        if (allowedHosts != null) {
            allowedHosts.stream().filter(entry -> entry != null && !entry.isBlank()).map(String::strip)
                    .forEach(this::addAllowed);
        }
    }

    private void addAllowed(String entry) {
        String host = hostNamedBy(entry.toLowerCase(Locale.ROOT));
        if (host.startsWith("*.") && isName(host.substring(2)) && host.substring(2).contains(".")) {
            suffixes.add(host.substring(1));
        } else if (isName(host)) {
            exactHosts.add(host);
        } else if (!allows(host.startsWith("*.") ? "any" + host.substring(1) : host)) {
            // What is answered without an entry, such as an IPv6 address or *.local, needs no warning.
            String shown = loggable(entry);
            log.warn("home-control.security.allowed-hosts (HOME_CONTROL_ALLOWED_HOSTS): \"{}\" is not used. Give a host"
                    + " name, such as home.example.org, or *.example.org for every name below it", shown);
        }
    }

    /**
     * What an entry calls its host: the host in an address as the browser shows it, and the name in a name with a port.
     * Any other entry is given back as it is. So is an address with an @, which is then no name: to the eye its host
     * stands before the @, to a browser after it, and only what somebody plainly named may be allowed.
     */
    private static String hostNamedBy(String entry) {
        if (entry.startsWith("http://") || entry.startsWith("https://")) {
            String host = entry.contains("@") ? null : hostOfOrigin(entry);
            return host == null ? entry : host;
        }
        int colon = entry.indexOf(':');
        return colon > 0 && validPort(entry.substring(colon + 1)) ? entry.substring(0, colon) : entry;
    }

    /**
     * A setting's entry without what a copied address can carry: a token in the query or the fragment, or a password.
     * Of an entry with an @ nothing else is told: a password can hold a ? or a #, and a query an @, so neither shows
     * where the other ends.
     */
    static String loggable(String entry) {
        return entry.contains("@") ? "…@…" : entry.replaceFirst("(?s)([?#]).+", "$1…");
    }

    /** Whether a {@code Host} header value (name or IP literal, optional port) names this app. */
    public boolean allows(String hostHeader) {
        if (hostHeader == null) {
            return false;
        }
        if (hostHeader.startsWith("[")) {
            return isBracketedIpv6(hostHeader);
        }
        String host = hostHeader;
        int colon = hostHeader.indexOf(':');
        if (colon >= 0) {
            if (!validPort(hostHeader.substring(colon + 1))) {
                return false;
            }
            host = hostHeader.substring(0, colon);
        }
        return allowsName(host.toLowerCase(Locale.ROOT));
    }

    /** {@code [literal]} or {@code [literal]:port}: a valid IPv6 literal, and a valid port if there is one. */
    private static boolean isBracketedIpv6(String hostHeader) {
        int close = hostHeader.indexOf(']');
        if (close < 0) {
            return false;
        }
        String rest = hostHeader.substring(close + 1);
        boolean portOk = rest.isEmpty() || (rest.startsWith(":") && validPort(rest.substring(1)));
        return portOk && isIpv6(hostHeader.substring(1, close));
    }

    /** A lower-case host without its port: a valid IPv4 literal, or an allowed DNS name. */
    private boolean allowsName(String host) {
        if (IPV4.matcher(host).matches()) {
            return isIpv4(host);
        }
        if (!isName(host)) {
            return false;
        }
        return host.equals("localhost") || !host.contains(".") || exactHosts.contains(host)
                || LAN_SUFFIXES.stream().anyMatch(host::endsWith) || suffixes.stream().anyMatch(host::endsWith);
    }

    private static boolean validPort(String port) {
        return PORT.matcher(port).matches() && Integer.parseInt(port) >= 1 && Integer.parseInt(port) <= 65535;
    }

    /** Dot-separated DNS labels, no empty label and no trailing dot. */
    private static boolean isName(String host) {
        if (host.isEmpty() || host.length() > 253) {
            return false;
        }
        for (String label : host.split("\\.", -1)) {
            if (!LABEL.matcher(label).matches()) {
                return false;
            }
        }
        return true;
    }

    private static boolean isIpv4(String host) {
        try {
            Inet4Address.ofLiteral(host); // never resolves
            return true;
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    private static boolean isIpv6(String literal) {
        if (!IPV6_CHARS.matcher(literal).matches() || !literal.contains(":")) {
            return false;
        }
        try {
            Inet6Address.ofLiteral(literal); // never resolves
            return true;
        } catch (IllegalArgumentException _) {
            return false;
        }
    }

    private static String hostOfOrigin(String origin) {
        try {
            String host = new URI(origin.strip()).getHost();
            return host == null ? null : host.toLowerCase(Locale.ROOT);
        } catch (URISyntaxException _) {
            return null;
        }
    }
}
