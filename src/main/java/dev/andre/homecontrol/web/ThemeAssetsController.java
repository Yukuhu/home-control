package dev.andre.homecontrol.web;

import dev.andre.homecontrol.config.Json;
import dev.andre.homecontrol.themes.ThemeAsset;
import dev.andre.homecontrol.themes.ThemeCatalog;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ResponseBody;

import java.time.Duration;
import java.util.Map;

/** Public metadata and exact, validated presentation assets; uploads are served only as downloads. */
@Controller
public class ThemeAssetsController {

    private static final Logger log = LoggerFactory.getLogger(ThemeAssetsController.class);
    private final ThemeCatalog themes;

    public ThemeAssetsController(ThemeCatalog themes) {
        this.themes = themes;
    }

    @GetMapping(path = "/themes/catalog.json", produces = "application/json")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> catalog() {
        return ResponseEntity.ok().cacheControl(CacheControl.noCache()).body(descriptors());
    }

    @GetMapping(path = "/themes/catalog.js", produces = "text/javascript")
    @ResponseBody
    public ResponseEntity<String> bootstrap() {
        return ResponseEntity.ok().cacheControl(CacheControl.noCache())
                .body("globalThis.homeControlThemes=" + Json.MAPPER.writeValueAsString(descriptors()) + ";\n");
    }

    @GetMapping("/themes/packages/**")
    @ResponseBody
    public ResponseEntity<Resource> asset(HttpServletRequest request) {
        String rawPath = request.getRequestURI().substring(request.getContextPath().length());
        return themes.asset(rawPath)
                .map(asset -> ResponseEntity.ok().contentType(MediaType.parseMediaType(asset.contentType()))
                        .cacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable())
                        .<Resource>body(new ThemeAssetResource(asset)))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    /**
     * A stored asset whose file cannot be read as it was checked, as when an update removed the revision a page still
     * names, is not found: the browser falls back as for any missing font or image. Spring has already put the asset's
     * headers on the response, and the dispatcher takes off only its type before this runs. This answer replaces the
     * year of caching with no-store and the length with 0, and removes the Content-Range a Range request was given,
     * which would describe bytes the answer does not hold. Accept-Ranges stays, as on any other answer for this path.
     */
    @ExceptionHandler(ThemeAsset.Unreadable.class)
    public ResponseEntity<Void> unreadable(ThemeAsset.Unreadable failure, HttpServletResponse response) {
        if (log.isWarnEnabled()) {
            log.warn("Theme asset not sent: {}: {}", failure.getMessage(), String.valueOf(failure.getCause()));
        }
        response.setHeader(HttpHeaders.CONTENT_RANGE, null); // a null value removes the header
        return ResponseEntity.status(HttpStatus.NOT_FOUND).cacheControl(CacheControl.noStore()).contentLength(0).build();
    }

    @GetMapping("/offline.html")
    public String offline() {
        return "offline";
    }

    private Map<String, Object> descriptors() {
        return Map.of("defaultId", "default", "themes", themes.themes());
    }
}
