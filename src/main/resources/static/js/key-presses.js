// The keys of the remote, from its buttons, the keyboard and the touchpad's keyboard path. A press goes out at once,
// whatever is still on its way, and each failure is toasted. A key that stays down is another matter: its repeats come
// faster than a device takes them, so each one goes out now or not at all. None waits for its turn, because the device
// would then go on moving after the key was let go.
import { sendKey } from "./remote-transport.js";
import { toast } from "./toast.js";

/** How long a held key waits from one repeat to the next. */
export const REPEAT_MS = 150;

const REPEATING = new Set(["DPAD_UP", "DPAD_DOWN", "DPAD_LEFT", "DPAD_RIGHT", "VOLUME_UP", "VOLUME_DOWN",
    "REWIND", "FAST_FORWARD"]);

// For each key: when it was last pressed, whether that press failed, and how many of its presses have no answer yet.
const pressed = new Map();

/** Whether a key goes on while it is held. The others do one thing, such as Home or Mute, and do it once. */
export function repeats(key) {
    return REPEATING.has(key);
}

export function pressKey(deviceId, key) {
    const presses = pressed.get(key) ?? { count: 0, unanswered: 0 };
    pressed.set(key, presses);
    const number = ++presses.count;
    presses.unanswered++;
    presses.refused = false;
    presses.sentAt = performance.now();
    sendKey(deviceId, key)
        .catch((error) => {
            // An earlier press that fails late says nothing about the one a hold has made since.
            if (number === presses.count) presses.refused = true;
            toast(error.message);
        })
        .finally(() => { presses.unanswered--; });
}

/** Dropped while a press of the same key is on its way, and once the last one failed: its reason needs saying once. */
export function repeatKey(deviceId, key) {
    const presses = pressed.get(key);
    if (!presses?.unanswered && !presses?.refused) pressKey(deviceId, key);
}

/** The operating system repeats a held key about 30 times a second, each time with a keydown of its own. */
export function pressFromKeyboard(deviceId, key, { repeat }) {
    if (!repeat) pressKey(deviceId, key);
    else if (repeats(key) && performance.now() - (pressed.get(key)?.sentAt ?? -Infinity) >= REPEAT_MS) {
        repeatKey(deviceId, key);
    }
}
