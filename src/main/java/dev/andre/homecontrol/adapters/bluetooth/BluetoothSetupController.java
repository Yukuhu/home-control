package dev.andre.homecontrol.adapters.bluetooth;

import dev.andre.homecontrol.config.ConditionalOnModule;
import dev.andre.homecontrol.config.Module;
import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.security.LoginContext;
import dev.andre.homecontrol.security.SecurityAudit;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;

/** The "Bluetooth speakers" section of the setup page: host checks, scan, pair, connect, forget. */
@Controller
@ConditionalOnModule(Module.BLUETOOTH)
public class BluetoothSetupController {

    private static final String REDIRECT = "redirect:/setup#bluetooth";
    private static final String ERROR = "bluetoothError";
    private static final String MESSAGE = "bluetoothMessage";

    private final BluetoothPairingService pairing;
    private final BluetoothHostChecks checks;

    public BluetoothSetupController(BluetoothPairingService pairing, BluetoothHostChecks checks) {
        this.pairing = pairing;
        this.checks = checks;
    }

    @PostMapping("/setup/bluetooth/check")
    public String check(RedirectAttributes flash) {
        checks.invalidate();
        flash.addFlashAttribute(MESSAGE, "Checked the host again");
        return REDIRECT;
    }

    @PostMapping("/setup/bluetooth/scan")
    public String scan(RedirectAttributes flash) {
        BluetoothScan scan = pairing.scan();
        checks.invalidate();
        if (scan.error() != null) {
            flash.addFlashAttribute(ERROR, scan.error());
        } else if (scan.speakers().isEmpty()) {
            flash.addFlashAttribute(MESSAGE,
                    "No speakers found. Put the speaker into pairing mode and scan again.");
        } else {
            int count = scan.speakers().size();
            flash.addFlashAttribute(MESSAGE, "Found " + count + " device" + (count == 1 ? "" : "s"));
        }
        return REDIRECT;
    }

    @PostMapping("/setup/bluetooth/pair")
    public String pair(@RequestParam String address, LoginContext context, RedirectAttributes flash) {
        try {
            BluetoothPairing result = pairing.pair(address);
            SecurityAudit.devicePaired(result.device(), context.clientAddress());
            if (result.warning() != null) {
                flash.addFlashAttribute(ERROR, result.warning());
                return REDIRECT;
            }
            return "redirect:/?device=" + UriUtils.encodeQueryParam(result.device().id(), StandardCharsets.UTF_8);
        } catch (BluetoothSetupException e) {
            flash.addFlashAttribute(ERROR, e.getMessage());
            return REDIRECT;
        }
    }

    @PostMapping("/setup/bluetooth/connect")
    public String connect(@RequestParam String id, RedirectAttributes flash) {
        try {
            Device device = pairing.connect(id);
            flash.addFlashAttribute(MESSAGE, "Connected " + device.name());
        } catch (BluetoothSetupException e) {
            flash.addFlashAttribute(ERROR, e.getMessage());
        }
        return REDIRECT;
    }

    @PostMapping("/setup/bluetooth/disconnect")
    public String disconnect(@RequestParam String id, RedirectAttributes flash) {
        try {
            Device device = pairing.disconnect(id);
            flash.addFlashAttribute(MESSAGE, "Disconnected " + device.name());
        } catch (BluetoothSetupException e) {
            flash.addFlashAttribute(ERROR, e.getMessage());
        }
        return REDIRECT;
    }

    @PostMapping("/setup/bluetooth/audio-device")
    public String audioDevice(@RequestParam String id, @RequestParam(required = false) String audioDevice,
                              RedirectAttributes flash) {
        try {
            Device device = pairing.setAudioDevice(id, audioDevice);
            flash.addFlashAttribute(MESSAGE, audioDevice == null || audioDevice.isBlank()
                    ? device.name() + " finds its audio output automatically"
                    : device.name() + " plays on " + audioDevice);
        } catch (BluetoothSetupException e) {
            flash.addFlashAttribute(ERROR, e.getMessage());
        }
        return REDIRECT;
    }
}
