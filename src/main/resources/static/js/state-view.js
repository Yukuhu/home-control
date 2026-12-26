import { on } from "./events.js";
import { handFocus, holdFocus, keyboardIn } from "./focus.js";

const lastStates = new Map();

export function stateOf(deviceId) {
    return lastStates.get(deviceId);
}

// Whoever is on "Pair again" with the keyboard when the device no longer needs it goes on from what says how it is now:
// in the strip the device's own link, in the remote the line before it (focus.js).
function focusStatusBeside(link) {
    const chip = link.closest(".chip-group")?.querySelector(".chip");
    if (chip) handFocus(chip);
    else holdFocus(document.querySelector("#remote-drawer .remote-connection"));
}

// A held arrow moves the volume slider and sends every step, and the device reports each level a moment later. Shown
// at once, such a report would move the thumb back, and the next step would start from there. So reports wait while
// someone here moves the slider, and until a second after the last step and its answer. The last one is shown then, as
// it may be a change made elsewhere, unless a level sent from here has replaced it.
const SETTLE_MS = 1000;
let movedAt = -Infinity;
let waitingReport;

function onVolumeSlider(event, react) {
    document.addEventListener(event, ({ target }) => {
        if (target.matches("input[id^='volume-']")) react();
    });
}

for (const event of ["input", "htmx:afterRequest"]) onVolumeSlider(event, () => { movedAt = performance.now(); });
onVolumeSlider("change", () => clearTimeout(waitingReport));

function showVolume(slider, percent) {
    clearTimeout(waitingReport);
    const left = movedAt + SETTLE_MS - performance.now();
    // While htmx sends one level, it keeps a next one waiting, and reads that from the slider only when it goes out.
    if (left > 0 || slider.matches(":active, .htmx-request")) {
        waitingReport = setTimeout(() => showVolume(slider, percent), left > 0 ? left : SETTLE_MS);
    } else {
        slider.value = percent;
    }
}

// Paints one device's live state into whichever elements the page has for it. The device
// strip has a badge and app label per device; the drawer additionally has a volume label
// and, for a device with absolute volume, a volume slider for the selected device. Missing
// elements are skipped so the same module serves both. The words come with the state, from the
// server that also rendered the page's first ones.
export function applyState(deviceId, state) {
    const status = document.getElementById(`status-${deviceId}`);
    if (status) {
        status.textContent = state.statusLabel;
        status.classList.toggle("ok", state.status === "CONNECTED");
        status.classList.toggle("off", state.status !== "CONNECTED");
    }
    // The play sheet (Task 3) shows a device's status wherever it marks the element up
    // this way, independent of the strip's fixed status-<id> ids.
    document.querySelectorAll(`[data-status-for="${CSS.escape(deviceId)}"]`).forEach((el) => {
        el.textContent = state.statusLabel;
        el.classList.toggle("ok", state.status === "CONNECTED");
        el.classList.toggle("off", state.status !== "CONNECTED");
    });
    document.querySelectorAll(`[data-pair-again-for="${CSS.escape(deviceId)}"]`).forEach((link) => {
        const leaving = state.status !== "UNPAIRED" && keyboardIn(link);
        link.hidden = state.status !== "UNPAIRED";
        if (leaving) focusStatusBeside(link);
    });
    const app = document.getElementById(`app-${deviceId}`);
    if (app) app.textContent = describePlaying(state);
    const volume = document.getElementById(`vol-${deviceId}`);
    if (volume) volume.textContent = state.volumeLabel;
    const slider = document.getElementById(`volume-${deviceId}`);
    // The slider is always 0-100 (what SetVolume takes), like the percentage, whatever range the
    // device counts its volume in.
    if (slider) showVolume(slider, state.volumePercent);
}

// Media reported or inferred by an adapter wins over the foreground app name.
export function describePlaying(state) {
    const playing = state.nowPlaying;
    if (!playing) return state.appLabel || "Nothing playing";
    const paused = playing.state === "PAUSED" ? " (paused)" : "";
    // An adapter that only knows what it launched (Android TV) has no position to show.
    if (playing.positionSeconds == null) {
        return `${playing.title}${paused}`
            + (playing.durationSeconds ? ` · ${formatTime(playing.durationSeconds)}` : "");
    }
    const position = formatTime(playing.positionSeconds)
        + (playing.durationSeconds ? ` / ${formatTime(playing.durationSeconds)}` : "");
    return `${playing.title}${paused} · ${position}`;
}

function formatTime(seconds) {
    const whole = Math.max(0, Math.floor(seconds || 0));
    return `${Math.floor(whole / 60)}:${String(whole % 60).padStart(2, "0")}`;
}

export function subscribe(onState) {
    on("state", ({ deviceId, state }) => {
        lastStates.set(deviceId, state);
        onState(deviceId, state);
        document.dispatchEvent(new CustomEvent("homecontrol:state", { detail: { deviceId, state } }));
    });
}
