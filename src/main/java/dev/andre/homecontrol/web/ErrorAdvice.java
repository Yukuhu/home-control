package dev.andre.homecontrol.web;

import dev.andre.homecontrol.core.ActionFailedException;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceNotFoundException;
import dev.andre.homecontrol.core.DeviceOfflineException;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.FailureText;
import dev.andre.homecontrol.core.UnsupportedActionException;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.core.playback.UnroutableException;
import dev.andre.homecontrol.security.LoginRequiredException;
import dev.andre.homecontrol.storage.StorageException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;

/**
 * The one mapping from core exceptions, and from a controller's own refusal ({@link ResponseStatusException}), to a
 * status and a reason, for every controller. A script gets the reason as plain text, which the dashboard shows as it
 * is; a browser that follows a link or sends a form gets it on the page {@code error.html}, with a way back. A
 * controller's own handler still wins, e.g. for an {@code IllegalArgumentException} that means bad input there.
 * Whatever is not mapped here is answered by Spring Boot, without a reason: with the same page for a browser, and with
 * JSON, which the dashboard does not show, for anything else.
 *
 * <p>A device, source or file that failed also leaves one line in the log: the request's mapping, the device it was
 * for, the exception's kind, its cause's kind and its user-facing message, which is clean where it was made (see
 * {@link FailureText}). The browser's own mistakes, an unknown device or a missing login, and a controller's refusal
 * leave none.
 */
@RestControllerAdvice
public class ErrorAdvice {

    /** The request attribute from which {@code error.html} takes the reason of a failed page request. */
    static final String REASON = "errorReason";
    /**
     * Says that this server answered, and not a proxy that cannot reach it: {@code sw.js} shows the offline page for a
     * 502, 503 or 504 without it.
     */
    static final String OWN_ANSWER = "X-Home-Control-Error";

    private static final Logger log = LoggerFactory.getLogger(ErrorAdvice.class);

    private final DeviceQueries devices;

    public ErrorAdvice(DeviceQueries devices) {
        this.devices = devices;
    }

    /** For scripts, whatever they accept: only a page request prefers {@link #page}. */
    @ExceptionHandler({DeviceNotFoundException.class, DeviceOfflineException.class, UnsupportedActionException.class,
            UnroutableException.class, ActionFailedException.class, ContentSourceException.class,
            StorageException.class, ResponseStatusException.class})
    public ResponseEntity<String> text(RuntimeException e, HttpServletRequest request) {
        logFailure(e, request);
        return ResponseEntity.status(statusOf(e)).contentType(MediaType.TEXT_PLAIN).body(reasonOf(e));
    }

    /**
     * A login that became required after the gate let the request through (another browser set the first password
     * meanwhile). Like the gate, it sends an htmx request to the login page instead of leaving a 401 in place.
     */
    @ExceptionHandler(LoginRequiredException.class)
    public ResponseEntity<String> loginRequired(LoginRequiredException e, HttpServletRequest request) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(statusOf(e));
        if ("true".equals(request.getHeader("HX-Request"))) {
            response.header("HX-Redirect", "/login");
        }
        return response.contentType(MediaType.TEXT_PLAIN).body(reasonOf(e));
    }

    /** Names every exception the handlers above name, so that no form or link ends on a bare line of text. */
    @ExceptionHandler(exception = {DeviceNotFoundException.class, DeviceOfflineException.class,
            UnsupportedActionException.class, UnroutableException.class, ActionFailedException.class,
            ContentSourceException.class, StorageException.class, ResponseStatusException.class,
            LoginRequiredException.class}, produces = MediaType.TEXT_HTML_VALUE)
    public void page(RuntimeException e, HttpServletRequest request, HttpServletResponse response) throws IOException {
        logFailure(e, request);
        request.setAttribute(REASON, reasonOf(e));
        response.setHeader(OWN_ANSWER, "true");
        response.sendError(statusOf(e).value());
    }

    /**
     * For example {@code POST /devices/{id}/key/{key} for androidtv-192-168-1-20 failed: DeviceOfflineException
     * (SocketException): Living Room TV could not be reached to press home}. The request is named by its mapping, not
     * its path, and the device by the registry's id. Only the message can repeat something the browser sent, such as
     * an input's id or a link without its query: {@link FailureText} keeps that to one line of limited length.
     */
    private void logFailure(RuntimeException e, HttpServletRequest request) {
        if (e instanceof DeviceNotFoundException || e instanceof LoginRequiredException
                || e instanceof ResponseStatusException) {
            return;
        }
        Level level = e instanceof StorageException ? Level.WARN : Level.INFO;
        if (log.isEnabledForLevel(level)) {
            String device = device(request).map(found -> " for " + found.id()).orElse("");
            log.atLevel(level).log("{}{} failed: {}", mapping(request), device, FailureText.of(e));
        }
    }

    /** The registered device the request's {@code {id}} names, if it names one. */
    private Optional<Device> device(HttpServletRequest request) {
        if (request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) instanceof Map<?, ?> variables
                && variables.get("id") instanceof String id) {
            return devices.device(id);
        }
        return Optional.empty();
    }

    /** The handler's mapping, such as {@code POST /devices/{id}/key/{key}}, or its method when it has none. */
    private static String mapping(HttpServletRequest request) {
        if (!(request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE) instanceof HandlerMethod handler)) {
            return "A request";
        }
        RequestMapping mapping = AnnotatedElementUtils.findMergedAnnotation(handler.getMethod(), RequestMapping.class);
        if (mapping == null || mapping.path().length == 0) {
            return handler.getBeanType().getSimpleName() + "." + handler.getMethod().getName();
        }
        return (mapping.method().length == 0 ? "" : mapping.method()[0] + " ") + mapping.path()[0];
    }

    private static HttpStatusCode statusOf(RuntimeException e) {
        return switch (e) {
            case ResponseStatusException refusal -> refusal.getStatusCode();
            case LoginRequiredException _ -> HttpStatus.UNAUTHORIZED;
            case DeviceNotFoundException _ -> HttpStatus.NOT_FOUND;
            case DeviceOfflineException _ -> HttpStatus.CONFLICT;
            case UnsupportedActionException _, UnroutableException _ -> HttpStatus.UNPROCESSABLE_CONTENT;
            // A file under /data could not be read or written: the reason names it and what to check, e.g. the mount.
            case StorageException _ -> HttpStatus.SERVICE_UNAVAILABLE;
            // ActionFailedException and ContentSourceException: the device or the service failed, not this server.
            default -> HttpStatus.BAD_GATEWAY;
        };
    }

    /** These exceptions' messages are written for the household; only a refusal's adds its status to the reason. */
    private static String reasonOf(RuntimeException e) {
        return e instanceof ResponseStatusException refusal ? refusal.getReason() : e.getMessage();
    }
}
