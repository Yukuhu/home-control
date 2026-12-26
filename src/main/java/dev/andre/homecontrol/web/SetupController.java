package dev.andre.homecontrol.web;

import dev.andre.homecontrol.config.SetupSection;
import dev.andre.homecontrol.core.AdapterNames;
import dev.andre.homecontrol.core.Capability;
import dev.andre.homecontrol.core.CodePairing;
import dev.andre.homecontrol.core.CodePairingOutcome;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceEnrollment;
import dev.andre.homecontrol.core.DeviceQueries;
import dev.andre.homecontrol.core.DeviceSettings;
import dev.andre.homecontrol.core.DeviceState;
import dev.andre.homecontrol.core.DiscoveredDevice;
import dev.andre.homecontrol.core.Hosts;
import dev.andre.homecontrol.core.PromptPairing;
import dev.andre.homecontrol.core.PromptPairingResult;
import dev.andre.homecontrol.playback.DeepLinkTestProperties;
import dev.andre.homecontrol.security.LoginContext;
import dev.andre.homecontrol.security.LoginService;
import dev.andre.homecontrol.security.SecurityAudit;
import dev.andre.homecontrol.storage.StorageException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Controller
public class SetupController {

    private static final Logger log = LoggerFactory.getLogger(SetupController.class);
    /** Where the page connects a device, with the messages about that above its forms. */
    private static final String DEVICES_SECTION = "redirect:/setup#devices";
    private static final String MESSAGE = "devicesMessage";
    private static final String ERROR = "devicesError";
    /** The registered devices, with their own messages. The page has them only while there is a device. */
    private static final String PAIRED_DEVICES_SECTION = "redirect:/setup#paired-devices";
    private static final String PAIRED_MESSAGE = "pairedDevicesMessage";
    private static final String PAIRED_ERROR = "pairedDevicesError";
    private static final String NOT_BEGUN = "Could not begin Android TV pairing with {}";
    /** Refused before anything connects: adapters build the address of a device from its host. */
    private static final String NOT_A_HOST =
            "Enter the device's address as a host name or an IP address, such as 192.168.1.50";

    private final ObjectProvider<CodePairing> codePairings;
    private final DeviceQueries devices;
    private final DeviceEnrollment enrollment;
    private final DeviceSettings deviceSettings;
    private final List<PromptPairing> promptPairings;

    private final Duration deepLinkTestTimeout;
    private final ObjectProvider<SetupSection> sections;
    private final ObjectProvider<LoginService> login;

    /**
     * {@code codePairings}: Android TV's, absent when that module is switched off.
     * {@code promptPairings}: one per enabled module that pairs by a prompt on the device; empty when none is.
     * {@code deepLinkTest}: its timeout is shown next to the "Test deep link" button.
     * {@code sections}: one per enabled module that has something to set up.
     */
    // The page's device half (pairing, enrollment, settings, the deep-link test), its sections and its account.
    @SuppressWarnings("java:S107")
    public SetupController(ObjectProvider<CodePairing> codePairings, DeviceQueries devices,
                           DeviceEnrollment enrollment, DeviceSettings deviceSettings,
                           List<PromptPairing> promptPairings, DeepLinkTestProperties deepLinkTest,
                           ObjectProvider<SetupSection> sections, ObjectProvider<LoginService> login) {
        this.codePairings = codePairings;
        this.devices = devices;
        this.enrollment = enrollment;
        this.deviceSettings = deviceSettings;
        this.promptPairings = List.copyOf(promptPairings);
        this.deepLinkTestTimeout = deepLinkTest.timeout();
        this.sections = sections;
        this.login = login;
    }

    @GetMapping("/setup")
    public String setup(Model model) {
        populateSetupModel(model);
        return "setup";
    }

    /**
     * The page asks for the code while the pairing is in progress, so this only has to go back to it. {@code name} was
     * typed; {@code announcedName} comes with a discovered device, and nobody chose it.
     */
    @PostMapping("/setup/pair")
    public String pair(@RequestParam String host, @RequestParam(required = false) String name,
                       @RequestParam(required = false) String announcedName, RedirectAttributes redirect) {
        CodePairing pairing = requireCodePairing();
        String address = host.trim();
        if (!Hosts.isValid(address)) {
            return notConnected(redirect, NOT_A_HOST);
        }
        try {
            pairing.begin(address, name, announcedName);
            return DEVICES_SECTION;
        } catch (StorageException e) {
            log.warn(NOT_BEGUN, address, e);
            return notConnected(redirect, e.getMessage());
        } catch (IOException e) {
            log.warn(NOT_BEGUN, address, e);
            return notConnected(redirect, "Could not connect to " + address + ": " + e.getMessage());
        }
    }

    @PostMapping("/setup/code")
    public String code(@RequestParam String code, LoginContext context, RedirectAttributes redirect) {
        CodePairing pairing = requireCodePairing();
        CodePairingOutcome result;
        try {
            result = pairing.submit(code);
        } catch (StorageException e) {
            log.warn("Could not save the Android TV pairing", e);
            return notConnected(redirect, e.getMessage());
        }
        return switch (result) {
            case CodePairingOutcome.Paired(var device, var first) -> {
                if (first) {
                    SecurityAudit.devicePaired(device, context.clientAddress());
                }
                yield dashboardOf(device);
            }
            case CodePairingOutcome.WrongCode() -> notConnected(redirect,
                    "That code was not accepted. The device will show a new one — start again.");
            case CodePairingOutcome.Failed(var reason) -> notConnected(redirect, reason);
        };
    }

    /**
     * Pairing by accepting a prompt on the device. Blocks this request until the device answers or the
     * module's pairing timeout elapses; the page says so next to the form.
     */
    @PostMapping("/setup/prompt-pair")
    public String promptPair(@RequestParam String adapter, @RequestParam String host,
                             @RequestParam(required = false) String name, LoginContext context,
                             RedirectAttributes redirect) {
        String address = host.trim();
        if (!Hosts.isValid(address)) {
            return notConnected(redirect, NOT_A_HOST);
        }
        Optional<PromptPairing> chosen = promptPairings.stream()
                .filter(candidate -> candidate.adapterId().equals(adapter)).findFirst();
        if (chosen.isEmpty()) {
            return notConnected(redirect, "Unknown device type " + adapter);
        }
        return switch (chosen.get().pair(address, name)) {
            case PromptPairingResult.Paired(var device) -> {
                SecurityAudit.devicePaired(device, context.clientAddress());
                yield dashboardOf(device);
            }
            case PromptPairingResult.Declined(var reason) -> notConnected(redirect, reason);
            case PromptPairingResult.Failed(var reason) -> notConnected(redirect, reason);
        };
    }

    /** Names the device: the dashboard would otherwise open on the one this browser chose before. */
    private static String dashboardOf(Device paired) {
        return "redirect:" + UriComponentsBuilder.fromPath("/").queryParam("device", paired.id())
                .encode().build().toUriString();
    }

    /**
     * Why a device was not connected, shown above the forms that connect one. Always after a redirect: reloading a page
     * that answered the form itself would send it again, and the TV would ask once more.
     */
    private static String notConnected(RedirectAttributes redirect, String reason) {
        redirect.addFlashAttribute(ERROR, reason);
        return DEVICES_SECTION;
    }

    @PostMapping("/setup/add")
    public String add(@RequestParam String adapter, @RequestParam String host, @RequestParam int port,
                      RedirectAttributes redirect) {
        try {
            Device device = enrollment.addDiscovered(adapter, host, port);
            // A receiver found at a registered device becomes one more connection of that device.
            boolean merged = device.adapters().size() > 1;
            redirect.addFlashAttribute(MESSAGE, (merged ? "Added to " : "Added ") + device.name());
            return DEVICES_SECTION;
        } catch (IllegalArgumentException e) {
            return notConnected(redirect, e.getMessage());
        }
    }

    @PostMapping("/setup/forget")
    public String forget(@RequestParam String id, LoginContext context, RedirectAttributes redirect) {
        Optional<Device> device = devices.device(id);
        enrollment.forget(id);
        device.ifPresent(known -> SecurityAudit.deviceForgotten(known, context.clientAddress()));
        // Without a device the page has no list of them to go back to.
        boolean listed = !devices.devices().isEmpty();
        redirect.addFlashAttribute(listed ? PAIRED_MESSAGE : MESSAGE,
                device.map(known -> "Forgot " + known.name()).orElse("That device was already forgotten"));
        return listed ? PAIRED_DEVICES_SECTION : DEVICES_SECTION;
    }

    @PostMapping("/setup/merge")
    public String merge(@RequestParam String target, @RequestParam String source, RedirectAttributes redirect) {
        return change(redirect, () -> "Merged into " + enrollment.merge(target, source).name());
    }

    @PostMapping("/setup/split")
    public String split(@RequestParam String id, @RequestParam String adapter, RedirectAttributes redirect) {
        return change(redirect, () -> enrollment.split(id, adapter).name() + " is now a device of its own");
    }

    /** A hand-entered Wake-on-LAN MAC address; blank clears it so the TV's own report is learned again. */
    @PostMapping("/setup/devices/{id}/mac")
    public String wakeOnLanMac(@PathVariable String id, @RequestParam(required = false) String mac,
                               RedirectAttributes redirect) {
        return change(redirect, () -> {
            // An unknown device is a DeviceNotFoundException from the settings, a 404 through ErrorAdvice.
            deviceSettings.setWakeOnLanMac(id, mac);
            String name = devices.device(id).map(Device::name).orElse(id);
            return mac == null || mac.isBlank() ? "The MAC address of " + name + " is learned again while it is on"
                    : "Saved the MAC address of " + name;
        });
    }

    /** Changes a registered device and goes back to their list, with what was done or with why it was refused. */
    private static String change(RedirectAttributes redirect, Supplier<String> change) {
        try {
            redirect.addFlashAttribute(PAIRED_MESSAGE, change.get());
        } catch (IllegalArgumentException e) {
            redirect.addFlashAttribute(PAIRED_ERROR, e.getMessage());
        }
        return PAIRED_DEVICES_SECTION;
    }

    private Optional<CodePairing> codePairing() {
        return Optional.ofNullable(codePairings.getIfAvailable());
    }

    private CodePairing requireCodePairing() {
        return codePairing().orElseThrow(() ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Android TV is switched off"));
    }

    private void populateSetupModel(Model model) {
        model.addAttribute("codePairing", codePairing().isPresent());
        model.addAttribute("awaitingCode", codePairing().map(CodePairing::inProgress).orElse(false));
        model.addAttribute("discovered", enrollment.pairable());
        List<DiscoveredDevice> addable = enrollment.addable();
        model.addAttribute("addable", addable);
        List<Device> paired = devices.devices();
        model.addAttribute("paired", paired);
        Map<String, DeviceState> known = devices.states();
        // From the list the page shows: a device paired between the two reads has no state yet.
        model.addAttribute("states", paired.stream().collect(Collectors.toMap(Device::id,
                device -> DeviceStateView.of(known.getOrDefault(device.id(), DeviceState.initial())))));
        model.addAttribute("adapterLabels", Stream.concat(
                        paired.stream().flatMap(device -> device.adapters().keySet().stream()),
                        addable.stream().map(DiscoveredDevice::adapterId)).distinct()
                .collect(Collectors.toMap(Function.identity(), AdapterNames::of)));
        model.addAttribute("promptPairings", promptPairings);
        model.addAttribute("promptAdapterIds", promptPairings.stream()
                .map(PromptPairing::adapterId).collect(Collectors.toSet()));
        model.addAttribute("promptInstructions", promptPairings.stream()
                .collect(Collectors.toMap(PromptPairing::adapterId, PromptPairing::instructions, (first, second) -> first)));
        Map<String, String> wakeMacs = new LinkedHashMap<>();
        paired.stream().filter(device -> deviceSettings.wakesOnLan(device.id()))
                .forEach(device -> wakeMacs.put(device.id(), deviceSettings.wakeOnLanMac(device.id()).orElse("")));
        model.addAttribute("wakeMacs", wakeMacs);
        model.addAttribute("deepLinkTestable", paired.stream()
                .map(Device::id)
                .filter(id -> devices.capabilities(id).contains(Capability.APP_LINK))
                .collect(Collectors.toSet()));
        model.addAttribute("deepLinkTestSeconds", Math.max(1, (deepLinkTestTimeout.toMillis() + 999) / 1000));
        populateSections(model);
        LoginService loginService = login.getIfAvailable();
        model.addAttribute("loginRequired", loginService != null && loginService.loginRequired());
        model.addAttribute("connectedAccounts", loginService == null ? List.of() : loginService.connectedAccounts());
    }

    /** Each module's section under its id, and the sections by group in their order; one with nothing to show is left out. */
    private void populateSections(Model model) {
        URI baseUrl = ServletUriComponentsBuilder.fromCurrentContextPath().build().toUri();
        Map<SetupSection.Group, List<SetupSection>> shown = new EnumMap<>(SetupSection.Group.class);
        sections.orderedStream().sorted(Comparator.comparingInt(SetupSection::order)).forEach(section -> {
            Object view = viewOf(section, baseUrl);
            if (view != null) {
                model.addAttribute(section.id(), view);
                shown.computeIfAbsent(section.group(), group -> new ArrayList<>()).add(section);
            }
        });
        model.addAttribute("deviceSections", shown.getOrDefault(SetupSection.Group.DEVICES, List.of()));
        model.addAttribute("sourceSections", shown.getOrDefault(SetupSection.Group.CONTENT_SOURCES, List.of()));
    }

    /** A section that fails is left out, so that one module cannot take the whole setup page down with it. */
    private static Object viewOf(SetupSection section, URI baseUrl) {
        try {
            return section.view(baseUrl);
        } catch (RuntimeException e) {
            log.warn("Leaving the {} section out of the setup page", section.id(), e);
            return null;
        }
    }
}
