package dev.andre.homecontrol.web;

import dev.andre.homecontrol.content.RailCache;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceNotFoundException;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.content.ContentSources;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** The device strip, rails and the selected device's drawer: remote keys and/or Cast controls (spec §6.1). */
@Controller
public class DashboardController {

    private final DeviceQueries devices;
    private final RailCache rails;
    private final ContentSources contentSources;
    private final EventStreamProperties events;
    private final ChosenDevice chosenDevice;

    public DashboardController(DeviceQueries devices, RailCache rails, ContentSources contentSources,
                               EventStreamProperties events,
                               @Value("${server.servlet.session.cookie.secure:false}") boolean secureCookie) {
        this.devices = devices;
        this.rails = rails;
        this.contentSources = contentSources;
        this.events = events;
        this.chosenDevice = new ChosenDevice(secureCookie);
    }

    @GetMapping("/")
    public String dashboard(@RequestParam(name = "device", required = false) String deviceId,
                            @RequestParam(name = "remote", required = false) String remote,
                            HttpServletRequest request, HttpServletResponse response, Model model) {
        List<Device> all = devices.devices();
        if (all.isEmpty()) {
            return "redirect:/setup";
        }
        boolean remoteOpen = "open".equals(remote);
        Optional<Device> named = Optional.ofNullable(deviceId).flatMap(devices::device);
        if (remoteOpen && deviceId != null && named.isEmpty()) {
            // Another device's remote would open, and a bookmark's Power would switch the wrong device.
            throw new DeviceNotFoundException(
                    "No device with id " + deviceId + "; it may have been forgotten or merged into another one");
        }
        // The address of a chip or a bookmark names the device the household chose; nobody chose the default.
        Optional<Device> chosen = named.or(() -> chosenDevice.among(all, request));
        chosen.ifPresent(device -> chosenDevice.remember(device, request, response));
        Device selected = chosen.or(devices::defaultDevice).orElse(all.getFirst());
        // Built from the same list the strip iterates, so every chip has a state even if a
        // device is paired or forgotten between the two reads.
        Map<String, DeviceStateView> states = new LinkedHashMap<>();
        all.forEach(device -> states.put(device.id(), DeviceStateView.of(devices.state(device.id()))));
        model.addAttribute("devices", all);
        model.addAttribute("states", states);
        model.addAttribute("selected", selected);
        model.addAttribute("selectedState", DeviceStateView.of(devices.state(selected.id())));
        Set<Capability> capabilities = devices.capabilities(selected.id());
        boolean castControls = capabilities.contains(Capability.CAST_RECEIVER);
        boolean rendererControls =
                capabilities.contains(Capability.MEDIA_RENDERER) || capabilities.contains(Capability.LOCAL_AUDIO_SINK);
        model.addAttribute("remoteKeys", capabilities.contains(Capability.REMOTE_KEYS));
        model.addAttribute("castControls", castControls);
        model.addAttribute("rendererControls", rendererControls);
        // The Cast and playback sections carry their own slider; a device with absolute volume and neither section (an
        // LG TV on its own) gets the slider by itself.
        model.addAttribute("volumeSlider",
                capabilities.contains(Capability.VOLUME) && !castControls && !rendererControls);
        model.addAttribute("localAudio", capabilities.contains(Capability.LOCAL_AUDIO_SINK));
        model.addAttribute("speakerTopology", devices.speakerTopology(selected.id()).orElse(null));
        model.addAttribute("inputs", devices.inputs(selected.id()));
        model.addAttribute("canOpenLinks",
                capabilities.contains(Capability.APP_LINK) || capabilities.contains(Capability.CAST_RECEIVER)
                        || capabilities.contains(Capability.MEDIA_RENDERER) || capabilities.contains(Capability.LOCAL_AUDIO_SINK));
        model.addAttribute("rails", rails.snapshots().stream().map(s -> RailView.of(s, contentSources)).toList());
        model.addAttribute("hasSources", !contentSources.all().isEmpty());
        model.addAttribute("remoteOpen", remoteOpen);
        model.addAttribute("heartbeatMs", events.heartbeatInterval().toMillis());
        return "dashboard";
    }

    @GetMapping("/remote/{id}")
    public String remote(@PathVariable String id) {
        // Built rather than interpolated so a device id containing "&" or "=" cannot smuggle
        // an extra query parameter into the redirect.
        String target = UriComponentsBuilder.fromPath("/").queryParam("device", id)
                .queryParam("remote", "open").encode().build().toUriString();
        return "redirect:" + target;
    }
}
