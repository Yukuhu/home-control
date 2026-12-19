package dev.andre.homecontrol.adapters.support;

import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceSecrets;
import dev.andre.homecontrol.core.StoredPairingKeys;

import java.util.Arrays;
import java.util.List;

/**
 * The pairing keys of the prompt-paired adapters, webOS, Tizen and the Mac, which device entries name by
 * {@link PairingKeys#KEY_REF}, one {@link PairingKeys.Family} each. The device package calls it whatever module is on:
 * a webOS or Tizen key still in devices.json moves into a device secret at startup, and a forgotten device's keys leave
 * secrets.json with it. It holds no protocol code and makes no bean of a module; ADR 0002 names it as the exception
 * that runs for a switched-off module's data.
 */
public final class PromptPairingKeys implements StoredPairingKeys {

    private final DeviceSecrets secrets;
    private final List<PairingKeys> families;

    public PromptPairingKeys(DeviceSecrets secrets) {
        this.secrets = secrets;
        this.families = Arrays.stream(PairingKeys.Family.values())
                .map(family -> new PairingKeys(family, secrets))
                .toList();
    }

    @Override
    public Device migrate(Device device) {
        Device migrated = device;
        for (PairingKeys keys : families) {
            migrated = keys.migrate(migrated);
        }
        return migrated;
    }

    /** In one write, so a device with keys of two families, such as a Mac merged into its TV, loses both or neither. */
    @Override
    public void forget(Device device, List<Device> registered) {
        List<String> unused = families.stream()
                .flatMap(keys -> keys.unusedOnceForgotten(device, registered).stream())
                .toList();
        if (!unused.isEmpty()) {
            secrets.removeDeviceSecrets(unused);
        }
    }
}
