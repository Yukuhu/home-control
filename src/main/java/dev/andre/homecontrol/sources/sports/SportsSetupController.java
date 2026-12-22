package dev.andre.homecontrol.sources.sports;

import dev.andre.homecontrol.config.ConditionalOnModule;
import dev.andre.homecontrol.config.Module;
import dev.andre.homecontrol.core.content.ContentSourceException;
import dev.andre.homecontrol.security.LoginContext;
import dev.andre.homecontrol.security.LoginRequiredException;
import dev.andre.homecontrol.security.PasswordRejectedException;
import dev.andre.homecontrol.security.SecurityAudit;
import dev.andre.homecontrol.sources.sports.calendar.SportsCalendars;
import dev.andre.homecontrol.sources.sports.settings.SportsSettings;
import dev.andre.homecontrol.sources.sports.settings.SportsSettingsService;
import dev.andre.homecontrol.sources.sports.settings.SportsTimeZones;
import dev.andre.homecontrol.storage.StorageException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Controller;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.LinkedHashMap;
import java.util.Map;

/** Adds/removes calendars and sets the household time zone from the setup page; always redirects back to it. */
@Controller
@ConditionalOnModule(Module.SPORTS)
public class SportsSetupController {

    private static final String MESSAGE = "sportsMessage";
    private static final String SAVE_ERROR = "Could not save sports settings";
    /** Not its label, which can come from the calendar or its link. */
    private static final String SOURCE = "sports calendar";
    private static final String REDIRECT = "redirect:/setup#sports";
    private static final String ERROR = "sportsError";
    /** The mapping form is far below the section's messages and has its own. */
    private static final String PROVIDERS_REDIRECT = "redirect:/setup#sports-providers";
    private static final String PROVIDERS_MESSAGE = "sportsProvidersMessage";
    private static final String PROVIDERS_ERROR = "sportsProvidersError";

    private static final Logger log = LoggerFactory.getLogger(SportsSetupController.class);

    private final SportsCalendars calendars;
    private final SportsSettingsService settings;
    private final SportsTimeZones zones;

    public SportsSetupController(SportsCalendars calendars, SportsSettingsService settings, SportsTimeZones zones) {
        this.calendars = calendars;
        this.settings = settings;
        this.zones = zones;
    }

    @PostMapping("/setup/sources/sports/calendars")
    public String add(@RequestParam(required = false) String url, @RequestParam(required = false) String label,
                      @RequestParam(required = false) String loginPassword,
                      @RequestParam(required = false) String loginPasswordConfirmation,
                      LoginContext context, RedirectAttributes redirect) {
        try {
            SportsSettings.CalendarEntry entry = calendars.add(
                    new SportsCalendars.AddCalendar(url, label, loginPassword, loginPasswordConfirmation), context);
            SecurityAudit.sourceConnected(SOURCE, context.clientAddress());
            redirect.addFlashAttribute(MESSAGE, "Added " + entry.label());
        } catch (LoginRequiredException _) {
            failedAdd(redirect, label, "Log in again to change sources");
        } catch (IllegalArgumentException | ContentSourceException | PasswordRejectedException | IllegalStateException e) {
            failedAdd(redirect, label, e.getMessage());
        } catch (StorageException e) {
            log.warn(SAVE_ERROR, e);
            failedAdd(redirect, label, e.withAdvice(SAVE_ERROR));
        }
        return REDIRECT;
    }

    private void failedAdd(RedirectAttributes redirect, String label, String message) {
        redirect.addFlashAttribute(ERROR, message);
        redirect.addFlashAttribute("sportsForm", Map.of("label", label == null ? "" : label));
    }

    @PostMapping("/setup/sources/sports/calendars/{id}/remove")
    public String remove(@PathVariable String id, LoginContext context, RedirectAttributes redirect) {
        try {
            SportsSettings.CalendarEntry entry = calendars.remove(id);
            SecurityAudit.sourceDisconnected(SOURCE, context.clientAddress());
            redirect.addFlashAttribute(MESSAGE, "Removed " + entry.label());
        } catch (IllegalArgumentException e) {
            redirect.addFlashAttribute(ERROR, e.getMessage());
        } catch (StorageException e) {
            log.warn(SAVE_ERROR, e);
            redirect.addFlashAttribute(ERROR, e.withAdvice(SAVE_ERROR));
        }
        return REDIRECT;
    }

    @PostMapping("/setup/sources/sports/time-zone")
    public String timeZone(@RequestParam(required = false) String timeZone, RedirectAttributes redirect) {
        String stripped = timeZone == null ? "" : timeZone.strip();
        if (!stripped.isEmpty() && SportsTimeZones.parse(stripped).isEmpty()) {
            redirect.addFlashAttribute(ERROR, "Use a time zone such as Europe/Berlin");
        } else {
            saveTimeZone(stripped.isEmpty() ? null : stripped, redirect);
        }
        return REDIRECT;
    }

    private void saveTimeZone(String stored, RedirectAttributes redirect) {
        try {
            settings.update(s -> s.withTimeZone(stored));
            String message = stored != null
                    ? "Times are shown in " + stored
                    : "Times are shown in " + zones.effective() + " (default)";
            redirect.addFlashAttribute(MESSAGE, message);
        } catch (StorageException e) {
            log.warn(SAVE_ERROR, e);
            redirect.addFlashAttribute(ERROR, e.withAdvice(SAVE_ERROR));
        }
    }

    @PostMapping("/setup/sources/sports/providers")
    public String providers(@RequestParam MultiValueMap<String, String> parameters, RedirectAttributes flash) {
        Map<String, String> mapping = new LinkedHashMap<>();
        parameters.forEach((name, values) -> {
            if (name.startsWith("provider:") && !values.isEmpty()) {
                mapping.put(name.substring("provider:".length()), values.getFirst());
            }
        });
        try {
            settings.update(current -> SportsProviders.apply(current, mapping));
            flash.addFlashAttribute(PROVIDERS_MESSAGE,
                    "Saved. These are your own settings; Home Control does not check broadcast rights.");
        } catch (IllegalArgumentException e) {
            flash.addFlashAttribute(PROVIDERS_ERROR, e.getMessage());
        } catch (StorageException e) {
            log.warn(SAVE_ERROR, e);
            flash.addFlashAttribute(PROVIDERS_ERROR, e.withAdvice(SAVE_ERROR));
        }
        return PROVIDERS_REDIRECT;
    }
}
