package dev.andre.homecontrol.adapters.support;

import dev.andre.homecontrol.core.Device;
import dev.andre.homecontrol.core.DeviceSecrets;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * A device's pairing key, kept as a device secret named by a reference in the adapter's settings. The reference is not
 * secret: it lives in devices.json, so a merge or split carries it along with the entry. Before 2B a TV's key itself
 * sat in the settings; {@link #migrate} moves it. webOS, Tizen and the Mac share this, one {@link Family} each.
 */
public final class PairingKeys {

    public static final String KEY_REF = "keyRef";

    /**
     * The adapters whose pairing keys are device secrets named by {@link #KEY_REF}, with the names installs already
     * hold in secrets.json and devices.json: they never change. A new adapter with such a key adds itself here.
     */
    public enum Family {
        WEBOS("webos", "client-key", "clientKey"),
        TIZEN("tizen", "token", "token"),
        /** Paired only since its keys are device secrets, so no version kept one in devices.json. */
        MAC("mac", "client-key", null);

        private final String adapterId;
        private final String suffix;
        private final String legacyField;

        Family(String adapterId, String suffix, String legacyField) {
            this.adapterId = adapterId;
            this.suffix = suffix;
            this.legacyField = legacyField;
        }

        /** The adapter's id, under which a device entry holds its settings. */
        public String adapterId() {
            return adapterId;
        }

        /** The field of the adapter's settings in which versions before 2B kept the key itself, if any did. */
        public Optional<String> legacyField() {
            return Optional.ofNullable(legacyField);
        }

        /** The device secret's name for {@code keyRef}: {@code device.<adapter id>.<keyRef>.<suffix>}. */
        public String secretName(String keyRef) {
            return head() + keyRef + tail();
        }

        /** The reference in a name {@link #secretName} gave, or empty for a name of any other form. */
        public Optional<String> referenceIn(String secretName) {
            String head = head();
            String tail = tail();
            if (!secretName.startsWith(head) || !secretName.endsWith(tail)
                    || secretName.length() <= head.length() + tail.length()) {
                return Optional.empty();
            }
            String keyRef = secretName.substring(head.length(), secretName.length() - tail.length());
            return keyRef.contains(".") ? Optional.empty() : Optional.of(keyRef);
        }

        private String head() {
            return DeviceSecrets.PREFIX + adapterId + ".";
        }

        private String tail() {
            return "." + suffix;
        }
    }

    private final Family family;
    private final DeviceSecrets secrets;

    public PairingKeys(Family family, DeviceSecrets secrets) {
        this.family = family;
        this.secrets = secrets;
    }

    /** The reference in the device's entry for this family's adapter, or null. */
    public String referenceOf(Device device) {
        return referenceIn(device.adapterSettings(family.adapterId()));
    }

    private static String referenceIn(Map<String, String> settings) {
        String keyRef = settings.get(KEY_REF);
        return keyRef == null || keyRef.isBlank() ? null : keyRef;
    }

    /** The key the device's entry names, or null when none is stored. */
    public String keyOf(Device device) {
        String keyRef = referenceOf(device);
        return keyRef == null ? null : secrets.deviceSecret(family.secretName(keyRef)).orElse(null);
    }

    public void store(String keyRef, String key) {
        secrets.putDeviceSecret(family.secretName(keyRef), key);
    }

    /**
     * A key just paired: stored under the reference in {@code current}, the settings the entry it is paired into
     * already has for the adapter, so a re-pair leaves no secret behind, or under a new one. Returns the reference
     * for the entry's settings. Called in what a pairing hands {@code DeviceEnrollment.attach}, under the registry
     * lock, so the key is saved with the entry that names it.
     */
    public String storePaired(Map<String, String> current, String key) {
        String keyRef = referenceIn(current);
        if (keyRef == null) {
            keyRef = DeviceSecrets.newReference();
        }
        store(keyRef, key);
        return keyRef;
    }

    /**
     * Moves a key still stored under the family's {@link Family#legacyField legacy field} in the entry into a device
     * secret under a new reference, or under the entry's own reference if a hand edit left one next to the legacy key.
     * Idempotent: an entry without the legacy key comes back unchanged. The secret is stored before the caller saves
     * the entry, so a crash in between leaves that secret unused; the next start moves the key again under a new
     * reference, and the pairing survives.
     */
    public Device migrate(Device device) {
        return family.legacyField().map(field -> migrate(device, field)).orElse(device);
    }

    private Device migrate(Device device, String legacyField) {
        Map<String, String> settings = device.adapterSettings(family.adapterId());
        String legacy = settings.get(legacyField);
        if (legacy == null) {
            return device;
        }
        Map<String, String> next = new LinkedHashMap<>(settings);
        next.remove(legacyField);
        if (!legacy.isBlank()) {
            String keyRef = referenceOf(device);
            if (keyRef == null) {
                keyRef = DeviceSecrets.newReference();
                next.put(KEY_REF, keyRef);
            }
            store(keyRef, legacy);
        }
        return device.withAdapter(family.adapterId(), next);
    }

    /**
     * Removes the key stored under {@code keyRef} when none of the {@code registered} devices names it: a pairing that
     * stored its key under a new reference and then failed to enroll the device leaves nothing behind.
     */
    public void discardUnused(String keyRef, List<Device> registered) {
        if (registered.stream().noneMatch(device -> keyRef.equals(referenceOf(device)))) {
            secrets.removeDeviceSecrets(List.of(family.secretName(keyRef)));
        }
    }

    /**
     * The name of the key a device that is being forgotten leaves unused: the one its entry names, unless another of
     * the {@code registered} devices still names it. Older versions could store a re-pair's key under another entry's
     * reference at the same address, so entries they wrote can share one.
     */
    public Optional<String> unusedOnceForgotten(Device device, List<Device> registered) {
        String keyRef = referenceOf(device);
        if (keyRef == null) {
            return Optional.empty();
        }
        boolean stillUsed = registered.stream()
                .anyMatch(other -> !other.id().equals(device.id()) && keyRef.equals(referenceOf(other)));
        return stillUsed ? Optional.empty() : Optional.of(family.secretName(keyRef));
    }

    /**
     * The names of this family's keys that none of the {@code registered} devices names, sorted: left by a pairing,
     * merge or migration that stopped half-way, or by a device that an older version forgot while its module was off.
     * Other names, such as a module's keystore password, are never listed.
     */
    public List<String> unnamed(List<Device> registered) {
        Set<String> named = registered.stream()
                .map(this::referenceOf)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        return secrets.deviceSecretNames().stream()
                .filter(name -> family.referenceIn(name).filter(keyRef -> !named.contains(keyRef)).isPresent())
                .sorted()
                .toList();
    }
}
