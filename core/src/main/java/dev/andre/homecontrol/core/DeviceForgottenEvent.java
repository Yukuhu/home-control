package dev.andre.homecontrol.core;

/**
 * A device was forgotten: its adapters forgot their pairings, the registry no longer has it and its connections are
 * closed. Whatever else kept something for this device can let it go. A module that is switched off hears nothing, so
 * what it kept stays, and a device paired again under the same id finds it. A merge, which also removes a device's id,
 * is no forget and publishes none.
 */
public record DeviceForgottenEvent(String deviceId) {
}
