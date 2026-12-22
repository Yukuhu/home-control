package dev.andre.homecontrol.sources.jellyfin;

import dev.andre.homecontrol.config.ConditionalOnModule;
import dev.andre.homecontrol.config.Module;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.security.LoginContext;
import dev.andre.homecontrol.security.LoginRequiredException;
import dev.andre.homecontrol.security.PasswordRejectedException;
import dev.andre.homecontrol.security.SecurityAudit;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Connects, tests and disconnects Jellyfin from the setup page, always with a redirect back to it; and lists the open
 * Jellyfin apps, which the page loads after it has rendered.
 */
@Controller
@ConditionalOnModule(Module.JELLYFIN)
public class JellyfinSetupController {

    private static final String MESSAGE = "jellyfinMessage";
    private static final String ERROR = "jellyfinError";
    private static final String SOURCE = "Jellyfin";
    private static final String REDIRECT = "redirect:/setup#jellyfin";

    private final JellyfinSetupService setup;
    private final DeviceQueries devices;
    private final JellyfinSetupSection section;

    public JellyfinSetupController(JellyfinSetupService setup, DeviceQueries devices, JellyfinSetupSection section) {
        this.devices = devices;
        this.setup = setup;
        this.section = section;
    }

    @GetMapping("/setup/sources/jellyfin/sessions")
    public String sessions(Model model) {
        model.addAttribute("jellyfinSessions", section.sessions());
        return "fragments/jellyfin-setup :: sessions";
    }

    @PostMapping("/setup/sources/jellyfin")
    public String connect(@RequestParam(required = false) String serverUrl,
                          @RequestParam(required = false) String deviceServerUrl,
                          @RequestParam(required = false, defaultValue = "password") String mode,
                          @RequestParam(required = false) String userName,
                          @RequestParam(required = false) String password,
                          @RequestParam(required = false) String apiKey,
                          @RequestParam(required = false) String loginPassword,
                          @RequestParam(required = false) String loginPasswordConfirmation,
                          LoginContext context, RedirectAttributes redirect) {
        JellyfinSettings.AuthMode authMode = "api-key".equals(mode)
                ? JellyfinSettings.AuthMode.API_KEY : JellyfinSettings.AuthMode.PASSWORD;
        JellyfinSetupService.ConnectRequest connectRequest = new JellyfinSetupService.ConnectRequest(
                serverUrl, deviceServerUrl, authMode, userName, password, apiKey, loginPassword, loginPasswordConfirmation);
        try {
            JellyfinSettings connected = setup.connect(connectRequest, context);
            SecurityAudit.sourceConnected(SOURCE, context.clientAddress());
            redirect.addFlashAttribute(MESSAGE, "Connected to " + connected.serverName() + " as " + connected.userName());
        } catch (JellyfinException | PasswordRejectedException | LoginRequiredException | IllegalStateException e) {
            redirect.addFlashAttribute(ERROR, e.getMessage());
            Map<String, String> form = new LinkedHashMap<>();
            form.put("serverUrl", serverUrl == null ? "" : serverUrl);
            form.put("deviceServerUrl", deviceServerUrl == null ? "" : deviceServerUrl);
            form.put("mode", mode == null ? "" : mode);
            form.put("userName", userName == null ? "" : userName);
            redirect.addFlashAttribute("jellyfinForm", form);
        }
        return REDIRECT;
    }

    @PostMapping("/setup/sources/jellyfin/test")
    public String test(RedirectAttributes redirect) {
        try {
            redirect.addFlashAttribute(MESSAGE, setup.check());
        } catch (JellyfinException e) {
            redirect.addFlashAttribute(ERROR, e.getMessage());
        }
        return REDIRECT;
    }

    @PostMapping("/setup/sources/jellyfin/disconnect")
    public String disconnect(LoginContext context, RedirectAttributes redirect) {
        if (setup.disconnect()) {
            SecurityAudit.sourceDisconnected(SOURCE, context.clientAddress());
        }
        redirect.addFlashAttribute(MESSAGE, "Jellyfin disconnected");
        return REDIRECT;
    }

    @PostMapping("/setup/sources/jellyfin/players")
    public String player(@RequestParam String device, @RequestParam String player, RedirectAttributes redirect) {
        try {
            if (!devices.capabilities(device).contains(Capability.ANDROID_APPS)) {
                throw new IllegalArgumentException("Choose a paired Shield or Android TV device");
            }
            JellyfinSettings.Player selected = switch (player) {
                case "jellyfin" -> JellyfinSettings.Player.JELLYFIN;
                case "vlc" -> JellyfinSettings.Player.VLC;
                default -> throw new IllegalArgumentException("Choose Jellyfin app or VLC");
            };
            setup.choosePlayer(device, selected);
            redirect.addFlashAttribute(MESSAGE, "Player preference saved");
        } catch (IllegalArgumentException e) {
            redirect.addFlashAttribute(ERROR, e.getMessage());
        }
        return REDIRECT;
    }

    @PostMapping("/setup/sources/jellyfin/links")
    public String link(@RequestParam String session, @RequestParam(required = false) String device,
                       RedirectAttributes redirect) {
        try {
            setup.link(session, device);
            redirect.addFlashAttribute(MESSAGE, "Link saved");
        } catch (JellyfinException e) {
            redirect.addFlashAttribute(ERROR, e.getMessage());
        }
        return REDIRECT;
    }
}
