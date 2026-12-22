package dev.andre.homecontrol.core;

/** Published on every state transition of any device; the web layer sends it on to every open page. */
public record DeviceStateChangedEvent(String deviceId, DeviceState state) {
}
