package dev.andre.homecontrol.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * The first filter on every request and path, before the login gate and whether or not a login
 * exists. It refuses a Host name this app does not answer to (DNS rebinding: 421, the name is not
 * echoed), then applies {@link CrossOriginGuard}, so a page on another site cannot press keys,
 * change setup, try passwords or find out what runs here through a visitor's LAN access. It also sends the
 * security headers on every response.
 */
public class CrossOriginFilter extends OncePerRequestFilter {

    static final int MISDIRECTED_REQUEST = 421;

    /**
     * Scripts only from this server, so an injected script tag or handler does not run. Inline styles stay allowed
     * (htmx's indicator, the rails' card widths); images may come from any HTTPS host, as workflow artwork does. No
     * form-action: browsers apply it to the redirect after a form post, which would block YouTube's sign-in hop.
     */
    static final String CONTENT_SECURITY_POLICY = "default-src 'self'; script-src 'self'; "
            + "style-src 'self' 'unsafe-inline'; img-src 'self' data: https:; connect-src 'self'; manifest-src 'self'; "
            + "worker-src 'self'; object-src 'none'; base-uri 'none'; frame-ancestors 'none'";

    /**
     * The app uses none of these, so nothing that finds its way into a page may ask for them. Without bluetooth:
     * Chromium on Linux does not know that name and would log a warning for every page.
     */
    static final String PERMISSIONS_POLICY = "accelerometer=(), camera=(), display-capture=(), geolocation=(), "
            + "gyroscope=(), hid=(), magnetometer=(), microphone=(), midi=(), payment=(), serial=(), usb=()";

    private static final String SAME_ORIGIN = "same-origin";

    private final CrossOriginGuard guard;
    private final HostAllowlist hosts;

    public CrossOriginFilter(CrossOriginGuard guard, HostAllowlist hosts) {
        this.guard = guard;
        this.hosts = hosts;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        secure(response);
        if (!hosts.allows(host(request))) {
            plain(response, MISDIRECTED_REQUEST,
                    "This host name is not allowed; add it to HOME_CONTROL_ALLOWED_HOSTS to use it");
            return;
        }
        if (!guard.allows(request)) {
            plain(response, HttpServletResponse.SC_FORBIDDEN, "Cross-origin request refused");
            return;
        }
        chain.doFilter(request, response);
    }

    /** Browsers always send Host; only a request without one (HTTP/1.0, tests) falls back to the server name. */
    private static String host(HttpServletRequest request) {
        String host = request.getHeader("Host");
        return host != null ? host.strip() : request.getServerName();
    }

    /**
     * Every response, refused or not and whether or not a login exists: nothing may be framed (the setup page
     * works without a login too), run another site's script, be content-sniffed or be loaded by another site's
     * page. The resource policy sees to the last also on a plain HTTP address, where browsers send no Fetch
     * Metadata for the guard to judge. The opener policy takes effect only over HTTPS and on localhost; on a plain
     * HTTP address Chromium ignores it and says so in its console. It is sent there too, because a reverse proxy may
     * serve HTTPS without this server knowing. Set before the chain runs, so a page can still choose a stricter
     * Referrer-Policy of its own, as the YouTube sign-in callback does.
     */
    private static void secure(HttpServletResponse response) {
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Content-Security-Policy", CONTENT_SECURITY_POLICY);
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", SAME_ORIGIN); // no-referrer would make Chrome send Origin: null
        response.setHeader("Cross-Origin-Resource-Policy", SAME_ORIGIN);
        response.setHeader("Cross-Origin-Opener-Policy", SAME_ORIGIN);
        response.setHeader("Permissions-Policy", PERMISSIONS_POLICY);
    }

    private static void plain(HttpServletResponse response, int status, String body) throws IOException {
        response.setStatus(status);
        response.setContentType("text/plain;charset=UTF-8");
        response.getWriter().write(body);
    }
}
