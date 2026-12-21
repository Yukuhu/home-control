package dev.andre.homecontrol.security;

import jakarta.servlet.http.HttpServletRequest;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Refuses cross-origin state-changing browser requests — the algorithm of Go 1.25's
 * {@code http.CrossOriginProtection}: Fetch Metadata when the browser sends it, else Origin vs Host.
 * It also refuses what another site's page loads or frames, and lets that site only open a page here. That needs
 * Fetch Metadata, which browsers send to HTTPS and localhost addresses; a read without it passes.
 * The decision depends on the method and headers only, never on the path, so no spelling of a
 * path ({@code ;params}, percent-encoding) can step around it.
 */
public final class CrossOriginGuard {

    /** Exact, case-sensitive method names: any other but OPTIONS, even {@code get}, is treated as state-changing. */
    private static final Set<String> READS = Set.of("GET", "HEAD");
    /**
     * What a navigation in the browser's own window names as its destination. Chromium says {@code empty} once this
     * app's service worker has passed the navigation on. A script's own request says {@code empty} too, but no script
     * can send the mode {@code navigate} with it.
     */
    private static final Set<String> PAGE_DESTINATIONS = Set.of("document", "empty");

    private final Set<String> trustedOrigins;

    public CrossOriginGuard(List<String> trustedOrigins) {
        this.trustedOrigins = trustedOrigins == null ? Set.of() : trustedOrigins.stream()
                .filter(origin -> origin != null && !origin.isBlank())
                .map(origin -> origin.strip().toLowerCase(Locale.ROOT))
                .collect(Collectors.toUnmodifiableSet());
    }

    public boolean allows(HttpServletRequest request) {
        String method = request.getMethod();
        if ("OPTIONS".equals(method)) {
            return true; // reads and changes nothing, and no answer here lets another origin go further
        }
        String origin = request.getHeader("Origin");
        if (origin != null && trustedOrigins.contains(origin.strip().toLowerCase(Locale.ROOT))) {
            return true;
        }
        String site = request.getHeader("Sec-Fetch-Site");
        if (READS.contains(method)) {
            return !"cross-site".equals(site) || opensAPage(request);
        }
        if (site != null) {
            return site.equals("same-origin") || site.equals("none");
        }
        if (origin == null) {
            return true; // not a browser, or one too old to send either header
        }
        String authority = authorityOf(origin.strip());
        return authority != null && authority.equalsIgnoreCase(host(request));
    }

    /** A link, a bookmark or a redirect followed in the browser's own window, not in a frame. */
    private static boolean opensAPage(HttpServletRequest request) {
        String destination = request.getHeader("Sec-Fetch-Dest");
        return "navigate".equals(request.getHeader("Sec-Fetch-Mode"))
                && destination != null && PAGE_DESTINATIONS.contains(destination);
    }

    /** The host[:port] of an origin, or null unless it is exactly http(s)://host[:port]. */
    private static String authorityOf(String origin) {
        URI uri;
        try {
            uri = new URI(origin);
        } catch (URISyntaxException _) {
            return null;
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || uri.getRawUserInfo() != null || uri.getHost() == null
                || !(uri.getRawPath() == null || uri.getRawPath().isEmpty())
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            return null;
        }
        return uri.getRawAuthority();
    }

    private static String host(HttpServletRequest request) {
        String host = request.getHeader("Host");
        if (host != null) {
            return host.strip();
        }
        int port = request.getServerPort();
        return port == 80 || port == 443 || port <= 0 ? request.getServerName() : request.getServerName() + ":" + port;
    }
}
