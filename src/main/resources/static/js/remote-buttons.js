// The remote's buttons. A tap is a click and sends its key when the finger lifts, so whoever drags the remote by one of
// its buttons sends nothing. The keys that move something repeat while their button is held; the first press goes out
// when the tap has become a hold, and the click that ends the hold sends nothing more.
import { pressFromKeyboard, pressKey, repeatKey, repeats, REPEAT_MS } from "./key-presses.js";

const HOLD_MS = 400;

export function initRemoteButtons() {
    const remote = document.querySelector("[data-remote]");
    if (!remote) return;
    const deviceId = remote.dataset.device;
    const spent = new WeakSet();   // buttons whose hold has sent its keys: the click it ends with is not a tap
    let hold = null;               // { button, pointerId, touch, timer }

    const buttonOf = (event) => event.target.closest("button[data-key]");

    function repeat() {
        hold.timer = setTimeout(repeat, REPEAT_MS);
        repeatKey(deviceId, hold.button.dataset.key);
    }

    function stop() {
        clearTimeout(hold?.timer);
        hold = null;
    }

    function stopOf(event) {
        if (event.pointerId === hold?.pointerId) stop();
    }

    remote.addEventListener("pointerdown", (event) => {
        const button = buttonOf(event);
        if (!button || event.button !== 0) return;
        stop();
        spent.delete(button);
        if (!repeats(button.dataset.key)) return;
        // A finger keeps what it landed on, wherever it goes; let go of that, and leaving the button is noticed.
        if (event.target.hasPointerCapture(event.pointerId)) event.target.releasePointerCapture(event.pointerId);
        hold = { button, pointerId: event.pointerId, touch: event.pointerType === "touch" };
        hold.timer = setTimeout(() => {
            spent.add(button);
            hold.timer = setTimeout(repeat, REPEAT_MS);
            pressKey(deviceId, button.dataset.key);
        }, HOLD_MS);
    });

    remote.addEventListener("click", (event) => {
        const button = buttonOf(event);
        if (!button) return;
        // The keyboard and assistive technology click without a pointer (detail 0), so never at the end of a hold.
        if (event.detail > 0 && spent.delete(button)) return;
        pressKey(deviceId, button.dataset.key);
    });

    // A browser clicks a focused button once for the Enter that goes down, and again for each repeat of it.
    remote.addEventListener("keydown", (event) => {
        const button = buttonOf(event);
        if (!button || !event.repeat || event.key !== "Enter") return;
        event.preventDefault();
        pressFromKeyboard(deviceId, button.dataset.key, event);
    });

    // A long touch opens a menu on some screens, which would take the finger away. The mouse's menu does get its way:
    // while it is open, nobody hears of the release.
    remote.addEventListener("contextmenu", (event) => {
        if (hold?.touch) event.preventDefault();
        else stop();
    });

    // On the document, because the release can come after the button is gone or left.
    document.addEventListener("pointerup", stopOf);
    document.addEventListener("pointercancel", stopOf);
    remote.addEventListener("pointerout", (event) => {
        if (!hold?.button.contains(event.relatedTarget)) stopOf(event);
    });
    document.getElementById("remote-drawer").addEventListener("close", stop);
    document.addEventListener("visibilitychange", () => { if (document.hidden) stop(); });
    window.addEventListener("pagehide", stop);
    window.addEventListener("blur", stop);
}
