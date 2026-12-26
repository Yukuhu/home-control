import { applyState, subscribe } from "./state-view.js";
import { pressFromKeyboard } from "./key-presses.js";
import { watchRails } from "./rails.js";
import { toast } from "./toast.js";
import { xhrFailureText } from "./failure-text.js";
import { initPlaySheet } from "./play-sheet.js";
import { initTouchpad } from "./touchpad.js";
import { initPwa } from "./pwa.js";
import { initRemoteButtons } from "./remote-buttons.js";
import { initRemoteDrawer } from "./remote-drawer.js";
import { initSearch } from "./search.js";

const selectedDevice = () => document.body.dataset.device;

subscribe(applyState);
watchRails();
initPlaySheet();
initSearch();
initTouchpad();
initRemoteButtons();
initPwa();

// Keep the active device and its Remote action in view on a narrow device strip.
document.querySelector(".chip.selected")?.closest(".chip-group")
    ?.scrollIntoView({ block: "nearest", inline: "nearest", behavior: "instant" });

initRemoteDrawer();

document.addEventListener("homecontrol:stream", ({ detail }) => {
    const status = document.getElementById("connection-status");
    if (!status) return;
    status.textContent = detail.connected ? "Live updates" : "Reconnecting…";
    status.classList.toggle("connected", detail.connected);
});

// htmx drives the buttons beside the remote's keys, and the open-link form.
document.body.addEventListener("htmx:responseError", (event) => toast(xhrFailureText(event.detail.xhr)));
document.body.addEventListener("htmx:sendError", () => toast("Cannot reach the server"));

// Keyboard control for desktop use, always aimed at the selected device.
const KEYS = {
    ArrowUp: "DPAD_UP", ArrowDown: "DPAD_DOWN", ArrowLeft: "DPAD_LEFT",
    ArrowRight: "DPAD_RIGHT", Enter: "DPAD_CENTER", Backspace: "BACK",
    " ": "PLAY_PAUSE", h: "HOME", m: "VOLUME_MUTE",
};

// These mean nothing to a focused button, so one of the remote's passes them on. Enter and Space press it.
const PAST_A_REMOTE_BUTTON = new Set(["ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", "Backspace"]);

document.addEventListener("keydown", (event) => {
    if (event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey) return;
    // A held Enter presses a control once: each repeat would press whatever the first press has moved the focus to.
    if (event.repeat && event.key === "Enter" && event.target.closest("button, a, summary")) {
        event.preventDefault();
        return;
    }
    // Without a remote, as for a speaker, there is nothing to send: the keys stay the page's own, and scroll it.
    if (!document.querySelector("[data-remote]")) return;
    // The play sheet lies over the page: while it is open a key is meant for it, also when nothing in it has the focus.
    if (document.querySelector("#play-sheet[open]")) return;
    const passedOn = PAST_A_REMOTE_BUTTON.has(event.key) && event.target.closest("[data-remote] button[data-key]");
    // Native activation and text editing take precedence over remote shortcuts. A tabindex marks the touchpad, which has
    // keys of its own, and whatever took the focus over from something that went away (focus.js).
    if (!passedOn && event.target.closest("input, textarea, select, button, a, summary, [contenteditable]:not([contenteditable=false]), [tabindex]")) return;
    const key = KEYS[event.key];
    if (!key) return;
    event.preventDefault();
    pressFromKeyboard(selectedDevice(), key, event);
});
