// One toast at a time. A failure's toast may carry an action ("Try Cast with …"); that one stays until someone uses it,
// closes it, or another message replaces it. So does the one about a play that is starting. Any other goes after a few
// seconds, but never while the pointer or the focus is on it, and then only after the same time again.
//
// Screen readers do not hear the toast itself: they ignore a text that changes while its element is hidden. They listen
// to the announcer, whose two live regions are always in the page: a failure interrupts, anything else waits its turn.
// The words leave the regions after a few seconds, also when the toast stays: whoever reads on finds them once.
import { giveFocusBack, keyboardIn } from "./focus.js";

const SHOWN_MS = 4000;

// A region says nothing when its text changes together with its own arrival, as when a dialog closes and the page behind
// it is read again, nor when the same text is set twice. So it is emptied first and filled a moment later.
const ANNOUNCE_MS = 100;

// After a tap, a touch screen's browser may go on treating the tapped spot as hovered. A toast that appears there, as
// after Play at the bottom of the play sheet, must still go.
const canHover = window.matchMedia("(hover: hover)");

const element = document.getElementById("toast");
const announcer = document.getElementById("toast-announcer");
const politely = document.getElementById("toast-status");
const atOnce = document.getElementById("toast-alert");
const closeButton = element.querySelector(".toast-close");
let shownMs = null;        // null: until it is closed or replaced
let timer;
let announcement;
let unannounced = null;    // what the regions have still to say: { region, message }
let focusedBefore = null;  // what had the focus when it moved into the toast

function emptyRegions() {
    politely.textContent = "";
    atOnce.textContent = "";
}

function announceSoon() {
    clearTimeout(announcement);
    if (!unannounced) return;
    announcement = setTimeout(() => {
        // A dialog that has just closed holds the regions until its close event, and nobody hears them there.
        if (announcer.closest("dialog:not([open])")) return;
        unannounced.region.textContent = unannounced.message;
        unannounced = null;
        announcement = setTimeout(emptyRegions, SHOWN_MS);
    }, ANNOUNCE_MS);
}

function announce(message, urgent) {
    emptyRegions();
    unannounced = { region: urgent ? atOnce : politely, message };
    announceSoon();
}

function silence() {
    clearTimeout(announcement);
    unannounced = null;
    emptyRegions();
}

/** An alert that arrives with words in it is read out, so those already announced do not go along. */
function moveAnnouncer(move) {
    emptyRegions();
    move();
    announceSoon();
}

function dismiss() {
    clearTimeout(timer);
    silence();
    const focused = element.contains(document.activeElement);
    const atKeyboard = keyboardIn(element);
    element.hidden = true;
    // Only someone at the keyboard needs another place when the one before is gone (focus.js).
    if (atKeyboard) giveFocusBack(focusedBefore, atKeyboard);
    else if (focused) focusedBefore?.focus({ preventScroll: true });
    focusedBefore = null;
}

function inUse() {
    return element.matches(":focus-within") || (canHover.matches && element.matches(":hover"));
}

function countDown() {
    clearTimeout(timer);
    if (shownMs === null) return;
    timer = setTimeout(() => (inUse() ? countDown() : dismiss()), shownMs);
}

closeButton.addEventListener("click", dismiss);
element.addEventListener("mouseleave", countDown);
element.addEventListener("focusout", ({ relatedTarget }) => {
    // A button here stays the active element when only the window has lost the focus, for now.
    if (!element.contains(relatedTarget) && !element.contains(document.activeElement)) focusedBefore = null;
    countDown();
});
element.addEventListener("focusin", ({ relatedTarget }) => {
    // Nothing is named when the focus comes from the top of the page, nor when the window has it back.
    if (relatedTarget && !element.contains(relatedTarget)) focusedBefore = relatedTarget;
});

/**
 * `ok` marks a success. A message that is neither a success nor a failure is not `urgent`. One without a `duration`
 * (null) stays until it is closed or replaced.
 */
export function toast(message, { action, onAction, duration = SHOWN_MS, ok = false, urgent = !ok } = {}) {
    element.querySelector(".toast-text").textContent = message;
    const button = element.querySelector(".toast-action");
    // The focus cannot stay on a button that goes with the offer this message replaces.
    if (!action && document.activeElement === button) closeButton.focus({ preventScroll: true });
    button.hidden = !action;
    button.textContent = action || "";
    button.onclick = action ? () => { dismiss(); onAction(); } : null;
    element.classList.toggle("ok", ok);
    element.hidden = false;
    announce(message, urgent);
    shownMs = action ? null : duration;
    countDown();
}

/** An open modal dialog covers the rest of the page and hides it from screen readers, so toasts move into it. */
export function showToastsIn(host) {
    if (element.parentElement !== host) moveAnnouncer(() => host.append(announcer, element));
}

/**
 * For a dialog that a toast would cover: it is only announced there, until the announcer is back with the toast. One
 * that showToastsIn has moved into the dialog all the same comes back to the page with it.
 */
export function announceToastsIn(dialog) {
    moveAnnouncer(() => dialog.append(announcer));
    dialog.addEventListener("close", () => {
        if (dialog.contains(element)) showToastsIn(document.body);
        else moveAnnouncer(() => element.before(announcer));
    }, { once: true });
}
