package dev.andre.homecontrol.core;

import java.time.Instant;
import java.util.Objects;

/**
 * Last known state of one device. {@code nowPlaying} is null when nothing plays or the adapter cannot tell.
 * {@code statusHint} is what the household can do about the {@code status} right now, such as where a question waits
 * for its answer: words the pages show after the status, or null. It goes with that status.
 */
public record DeviceState(DeviceStatus status, boolean powerOn, String currentApp,
                          int volumeLevel, int volumeMax, boolean muted, Instant updatedAt, NowPlaying nowPlaying,
                          String statusHint) {

    /** For every state whose status needs no hint. */
    @SuppressWarnings("java:S107") // the record's own components, without the one that is rarely there
    public DeviceState(DeviceStatus status, boolean powerOn, String currentApp,
                       int volumeLevel, int volumeMax, boolean muted, Instant updatedAt, NowPlaying nowPlaying) {
        this(status, powerOn, currentApp, volumeLevel, volumeMax, muted, updatedAt, nowPlaying, null);
    }

    /** For adapters that cannot report media, and every call site that predates it. */
    public DeviceState(DeviceStatus status, boolean powerOn, String currentApp,
                       int volumeLevel, int volumeMax, boolean muted, Instant updatedAt) {
        this(status, powerOn, currentApp, volumeLevel, volumeMax, muted, updatedAt, null, null);
    }

    public static DeviceState initial() {
        return new DeviceState(DeviceStatus.DISCONNECTED, false, null, 0, 0, false, Instant.now());
    }

    public static DeviceState unpaired() {
        return unpaired(null);
    }

    /** Unpaired, and {@code hint} says what the household can do about it now. */
    public static DeviceState unpaired(String hint) {
        return new DeviceState(DeviceStatus.UNPAIRED, false, null, 0, 0, false, Instant.now(), null, hint);
    }

    /** Equal in everything the UI shows; {@code updatedAt} is ignored so polling adapters publish only real changes. */
    public boolean sameIgnoringTime(DeviceState other) {
        return other != null && status == other.status && powerOn == other.powerOn
                && Objects.equals(currentApp, other.currentApp)
                && volumeLevel == other.volumeLevel && volumeMax == other.volumeMax && muted == other.muted
                && Objects.equals(nowPlaying, other.nowPlaying) && Objects.equals(statusHint, other.statusHint);
    }

    public boolean connected() {
        return status == DeviceStatus.CONNECTED;
    }

    /** The new status starts without a hint: the old one said nothing about it. */
    public DeviceState withStatus(DeviceStatus newStatus) {
        return new DeviceState(newStatus, powerOn, currentApp, volumeLevel, volumeMax, muted, Instant.now(), nowPlaying);
    }

    public DeviceState withPower(boolean on) {
        return new DeviceState(status, on, currentApp, volumeLevel, volumeMax, muted, Instant.now(), nowPlaying,
                statusHint);
    }

    public DeviceState withCurrentApp(String appPackage) {
        return new DeviceState(status, powerOn, appPackage, volumeLevel, volumeMax, muted, Instant.now(), nowPlaying,
                statusHint);
    }

    public DeviceState withVolume(int level, int max, boolean isMuted) {
        return new DeviceState(status, powerOn, currentApp, level, max, isMuted, Instant.now(), nowPlaying,
                statusHint);
    }

    public DeviceState withNowPlaying(NowPlaying playing) {
        return new DeviceState(status, powerOn, currentApp, volumeLevel, volumeMax, muted, Instant.now(), playing,
                statusHint);
    }
}
