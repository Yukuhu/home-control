package dev.andre.homecontrol.web;

import dev.andre.homecontrol.core.Device;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.web.util.WebUtils;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

/**
 * The device last chosen in this browser, in a cookie of its own that holds the device's id and nothing else. It is
 * no login: it opens nothing, and a logout leaves it. A browser can send anything in it, so it only ever picks one of
 * the devices the registry has.
 */
final class ChosenDevice {

    static final String COOKIE_NAME = "HOME_CONTROL_DEVICE";

    /** As long as a login lasts. Every dashboard that opens with the choice renews it. */
    private static final Duration LIFETIME = Duration.ofDays(30);

    private final boolean secureCookie;

    /** @param secureCookie what {@code HOME_CONTROL_SECURE_COOKIE} says about the app's cookies */
    ChosenDevice(boolean secureCookie) {
        this.secureCookie = secureCookie;
    }

    /** One of these devices, or empty when this browser chose none or its device is gone. */
    Optional<Device> among(List<Device> devices, HttpServletRequest request) {
        return Optional.ofNullable(WebUtils.getCookie(request, COOKIE_NAME)).map(Cookie::getValue)
                .flatMap(value -> devices.stream().filter(device -> encoded(device).equals(value)).findFirst());
    }

    /** Secure when the setting says so, or, as for the login's cookies, over HTTPS. */
    void remember(Device device, HttpServletRequest request, HttpServletResponse response) {
        response.addHeader(HttpHeaders.SET_COOKIE, ResponseCookie.from(COOKIE_NAME, encoded(device)).path("/")
                .httpOnly(true).secure(secureCookie || request.isSecure()).sameSite("Lax").maxAge(LIFETIME).build()
                .toString());
    }

    /** An id can hold what a cookie cannot, such as a space. Only ever compared, so nothing decodes what comes back. */
    private static String encoded(Device device) {
        return URLEncoder.encode(device.id(), StandardCharsets.UTF_8);
    }
}
