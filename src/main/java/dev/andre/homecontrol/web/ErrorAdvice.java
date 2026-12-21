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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.event.Level;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Map;
import java.util.Optional;

/**
 * The one mapping from core exceptions to a status and a plain-text body, for every controller. The dashboard shows the
 * body as it is. A controller's own handler still wins, e.g. for an {@code IllegalArgumentException} that means bad
 * input there.
 *
 * <p>A device, source or file that failed also leaves one line in the log: the request's mapping, the device it was
 * for, the exception's kind, its cause's kind and its user-facing message, which is clean where it was made (see
 * {@link FailureText}). The browser's own mistakes, an unknown device or a missing login, leave none.
 */
@RestControllerAdvice
public class ErrorAdvice {

    private static final Logger log = LoggerFactory.getLogger(ErrorAdvice.class);

    private final DeviceQueries devices;

    public ErrorAdvice(DeviceQueries devices) {
        this.devices = devices;
    }

    @ExceptionHandler(DeviceNotFoundException.class)
    public ResponseEntity<String> notFound(DeviceNotFoundException e) {
        return text(HttpStatus.NOT_FOUND, e);
    }

    @ExceptionHandler(DeviceOfflineException.class)
    public ResponseEntity<String> offline(DeviceOfflineException e, HttpServletRequest request) {
        logFailure(Level.INFO, e, request);
        return text(HttpStatus.CONFLICT, e);
    }

    @ExceptionHandler({UnsupportedActionException.class, UnroutableException.class})
    public ResponseEntity<String> cannot(RuntimeException e, HttpServletRequest request) {
        logFailure(Level.INFO, e, request);
        return text(HttpStatus.UNPROCESSABLE_CONTENT, e);
    }

    @ExceptionHandler({ActionFailedException.class, ContentSourceException.class})
    public ResponseEntity<String> failed(RuntimeException e, HttpServletRequest request) {
        logFailure(Level.INFO, e, request);
        return text(HttpStatus.BAD_GATEWAY, e);
    }

    /** A file under /data could not be read or written: the reason names it and what to check, e.g. the mount. */
    @ExceptionHandler(StorageException.class)
    public ResponseEntity<String> storage(StorageException e, HttpServletRequest request) {
        logFailure(Level.WARN, e, request);
        return text(HttpStatus.SERVICE_UNAVAILABLE, e);
    }

    /**
     * A login that became required after the gate let the request through (another browser set the first password
     * meanwhile). Like the gate, it sends an htmx request to the login page instead of leaving a 401 in place.
     */
    @ExceptionHandler(LoginRequiredException.class)
    public ResponseEntity<String> loginRequired(LoginRequiredException e, HttpServletRequest request) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.UNAUTHORIZED);
        if ("true".equals(request.getHeader("HX-Request"))) {
            response.header("HX-Redirect", "/login");
        }
        return response.contentType(MediaType.TEXT_PLAIN).body(e.getMessage());
    }

    /**
     * For example {@code POST /devices/{id}/key/{key} for androidtv-192-168-1-20 failed: DeviceOfflineException
     * (SocketException): Living Room TV could not be reached to press home}. The request is named by its mapping, not
     * its path, and the device by the registry's id. Only the message can repeat something the browser sent, such as
     * an input's id or a link without its query: {@link FailureText} keeps that to one line of limited length.
     */
    private void logFailure(Level level, RuntimeException e, HttpServletRequest request) {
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

    private static ResponseEntity<String> text(HttpStatus status, RuntimeException e) {
        return ResponseEntity.status(status).contentType(MediaType.TEXT_PLAIN).body(e.getMessage());
    }
}
