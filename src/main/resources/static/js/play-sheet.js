import { stateOf } from "./state-view.js";
import { announceToastsIn, toast } from "./toast.js";
import { bindChoiceKeys } from "./choice-keys.js";
import { failureText } from "./failure-text.js";
import { holdFocus } from "./focus.js";

export const APP_LINK_HINT_MS = 5000;

const UNREACHABLE = "Cannot reach the server";

const sheet = () => document.getElementById("play-sheet");
let current = null;   // { source, item, title }
let target = null;    // device id
let previewSeq = 0;
let pinOffer = null;
let sheetKind = null; // the open item's ContentKind, e.g. "LIVE_EVENT"
let opener = null;    // the tile that opened the sheet, the rail it was in, and how: { tile, rail, atKeyboard }

function showPin(offer) {
    const form = document.getElementById("sheet-pin");
    if (!form) return;
    pinOffer = offer;
    document.getElementById("sheet-pin-error").hidden = true;
    if (!offer) { form.hidden = true; return; }
    document.getElementById("sheet-pin-text").textContent = pinHint(offer.serviceName);
    form.hidden = false;
}

function pinHint(serviceName) {
    const isLiveEvent = sheetKind === "LIVE_EVENT";
    if (serviceName) {
        const kind = isLiveEvent ? "event" : "title";
        return `This opens the ${serviceName} app, not this ${kind}. Paste the ${serviceName} link for this ${kind} to open it directly.`;
    }
    if (isLiveEvent) {
        return "Home Control cannot open this event directly. Paste a link to it (for example the event's page on your streaming service) to pin it.";
    }
    return "Home Control cannot open this title on your services. Paste a link to it (Netflix, Prime Video, YouTube, DAZN or any web link) to pin it.";
}

async function submitPin(event) {
    event.preventDefault();
    if (!pinOffer) return;
    const input = document.getElementById("sheet-pin-url");
    const errorEl = document.getElementById("sheet-pin-error");
    const button = document.getElementById("sheet-pin-submit");
    button.disabled = true;
    try {
        const response = await fetch("/setup/sources/pinned/upgrade", {
            method: "POST",
            headers: { Accept: "application/json" },
            body: form({ url: input.value, upgradeOf: pinOffer.upgradeOf }),
        });
        const data = await readJsonOrText(response);
        if (!response.ok) {
            errorEl.textContent = data.message || "Could not pin this link";
            errorEl.hidden = false;
            return;
        }
        input.value = "";
        toast(data.message, { ok: true });
        preview().catch(previewFailed);
    } catch {
        errorEl.textContent = UNREACHABLE;
        errorEl.hidden = false;
    } finally {
        button.disabled = false;
    }
}

function form(fields) {
    const body = new URLSearchParams();
    for (const [key, value] of Object.entries(fields)) {
        for (const v of [value].flat()) body.append(key, v);
    }
    return body;
}

async function readJsonOrText(response) {
    const type = response.headers.get("Content-Type") || "";
    return type.includes("application/json") ? response.json() : { message: failureText(type, await response.text(), "") };
}

function selectDevice(deviceId) {
    target = deviceId;
    const input = sheet().querySelector(`[data-sheet-device="${CSS.escape(deviceId)}"]`);
    if (input && !input.checked) input.checked = true;
    syncDeviceStyles();
    preview().catch(previewFailed);
}

function syncDeviceStyles() {
    for (const input of sheet().querySelectorAll("[data-sheet-device]")) {
        input.closest(".sheet-device").dataset.sheetChecked = String(input.checked);
    }
}

// Play, and Start over beside it, which only a play that would go on from somewhere gets (offerStartOver). The one that
// was pressed still has the focus as it is disabled; the line above that says how the item plays takes it over (focus.js).
function allowPlay(allowed) {
    const buttons = [document.getElementById("sheet-play"), document.getElementById("sheet-start-over")];
    if (!allowed && buttons.some((button) => button.matches(":focus-visible"))) {
        holdFocus(document.getElementById("sheet-route"));
    }
    for (const button of buttons) button.disabled = !allowed;
}

function offerStartOver(offered) {
    document.getElementById("sheet-start-over").hidden = !offered;
}

function previewFailed() {
    const routeEl = document.getElementById("sheet-route");
    routeEl.textContent = "Cannot plan this right now";
    routeEl.classList.add("unroutable");
    allowPlay(false);
    offerStartOver(false);
}

async function preview() {
    const seq = ++previewSeq;
    const routeEl = document.getElementById("sheet-route");
    const play = document.getElementById("sheet-play");
    routeEl.textContent = "Working out how to play this…";
    routeEl.classList.remove("unroutable");
    allowPlay(false);
    play.textContent = "Play"; // the last play may have left "Starting playback…" there
    showPin(null);
    const query = new URLSearchParams({ source: current.source, item: current.item });
    let data;
    try {
        const response = await fetch(`/devices/${encodeURIComponent(target)}/route-preview?${query}`,
            { headers: { Accept: "application/json" } })
            .catch(() => { throw new Error(UNREACHABLE); }); // the browser's own words for it differ
        data = await readJsonOrText(response);
        if (!response.ok) throw new Error(data.message || "Cannot plan this right now");
    } catch (error) {
        if (seq !== previewSeq) return;
        routeEl.textContent = error.message;
        routeEl.classList.add("unroutable");
        offerStartOver(false);
        return;
    }
    if (seq !== previewSeq) return;   // the user switched device meanwhile
    if (!data.playable) {
        routeEl.textContent = `Cannot play on ${data.deviceName}: ${data.reason}`;
        routeEl.classList.add("unroutable");
        offerStartOver(false);
        showPin(data.pin);
        return;
    }
    // A TV series plays one of its episodes: say which before anything runs.
    const what = data.plays ? `Play ${data.plays} on` : "Play on";
    routeEl.textContent = `${what} ${data.deviceName} · ${data.route.description}`;
    play.textContent = `Play on ${data.deviceName}`;
    offerStartOver(data.resumes);
    allowPlay(true);
    showPin(data.pin);
}

function watchAppLink(deviceId, deviceName) {
    const before = stateOf(deviceId);
    const snapshot = (s) => JSON.stringify([s?.currentApp ?? null, s?.nowPlaying?.title ?? null]);
    const initial = snapshot(before);
    let changed = false;
    const listener = (event) => {
        if (event.detail.deviceId === deviceId && snapshot(event.detail.state) !== initial) changed = true;
    };
    document.addEventListener("homecontrol:state", listener);
    setTimeout(() => {
        document.removeEventListener("homecontrol:state", listener);
        if (!changed) {
            toast(`If nothing started on ${deviceName}, the app for this link may not be installed.`, { urgent: false });
        }
    }, APP_LINK_HINT_MS);
}

// fromStart plays the item from its beginning, also when a retry takes another route.
async function attempt(deviceId, skip, fromStart) {
    allowPlay(false);
    document.getElementById("sheet-play").textContent = "Starting playback…";
    const request = { ...current };
    let response;
    let data;
    try {
        response = await fetch(`/devices/${encodeURIComponent(deviceId)}/play-attempt`, {
            method: "POST",
            headers: { Accept: "application/json" },
            body: form({ source: request.source, item: request.item, skip, from: fromStart ? "start" : [] }),
        });
        data = await readJsonOrText(response);
    } catch {
        // Same reasoning as the outcome branches below: the modal sheet would otherwise sit in
        // front of this toast too.
        sheet().close();
        toast(UNREACHABLE);
        allowPlay(true);
        return;
    }
    if (response.ok && data.played) {
        sheet().close();
        toast(`${data.message} on ${data.deviceName}`, { ok: true });
        if (data.route.optimistic) watchAppLink(deviceId, data.deviceName);
        return;
    }
    // The sheet is a modal <dialog>: while it stays open, everything outside it — including this
    // toast and, worse, its own "Try …" retry button — sits behind the dialog's top layer and
    // is inert (unclickable) in every browser. Close it before reporting any outcome, exactly
    // like the success path above, so the retry toast is actually usable.
    sheet().close();
    allowPlay(true);
    if (!data.route) {
        toast(data.message || "Cannot play this");
        return;
    }
    const failed = `${data.route.description} failed: ${data.message}`;
    if (data.next) {
        current = request;
        toast(`${failed}. Next: ${data.next.description}`, {
            action: `Try ${data.next.description}`,
            onAction: () => {
                current = request;
                attempt(deviceId, [...skip, data.route.key], fromStart).catch(playbackFailed);
            },
        });
    } else {
        toast(`${failed}. There is no other way to play this on ${data.deviceName}.`);
    }
}

function playbackFailed() {
    sheet().close();
    allowPlay(true);
    toast("Cannot play this");
}

// Closing the sheet gives focus back to the tile that opened it. A rail that changed while the sheet was open has
// replaced that tile, so the browser had nothing to give focus to: the same item's new tile, in the same rail, gets it.
// Focus may still sit in the closed sheet then, until the browser moves it to the page at its next rendering. Like the
// browser's own return of the focus, this scrolls nothing. When the item is gone, or is only left in a rail that search
// results cover, whoever opened the sheet with the keyboard gets those results, or else the list of rails (focus.js).
function focusOpener() {
    if (!opener || opener.tile.isConnected) return;
    const active = document.activeElement;
    if (active && active !== document.body && !sheet().contains(active)) return;
    const { source, item } = opener.tile.dataset;
    const scope = opener.rail ? document.querySelector(`.rail[data-rail="${CSS.escape(opener.rail)}"]`) : document;
    const again = scope?.querySelector(`button.tile[data-source="${CSS.escape(source)}"][data-item="${CSS.escape(item)}"]`);
    again?.focus({ preventScroll: true });
    if (opener.atKeyboard && document.activeElement !== again) {
        holdFocus(document.querySelector("#search-results:not(:empty), #rails"));
    }
}

export function openPlaySheet(tile) {
    const d = tile.dataset;
    current = { source: d.source, item: d.item, title: d.title };
    opener = { tile, rail: tile.closest(".rail")?.dataset.rail, atKeyboard: tile.matches(":focus-visible") };
    sheetKind = d.kind || null;
    document.getElementById("sheet-title").textContent = d.title || "";
    document.getElementById("sheet-subtitle").textContent = d.subtitle || "";
    const art = document.getElementById("sheet-art");
    art.hidden = !d.artwork;
    if (d.artwork) art.src = d.artwork; else art.removeAttribute("src");
    offerStartOver(false);   // the last item's
    sheet().showModal();
    announceToastsIn(sheet());
    selectDevice(target && sheet().querySelector(`[data-sheet-device="${CSS.escape(target)}"]`)
        ? target : document.body.dataset.device);
}

export function initPlaySheet() {
    if (!sheet()) return;
    // Keep wrapping arrows and Home/End consistent; WebKit's native radio navigation stops at the group edge.
    bindChoiceKeys(sheet().querySelector(".sheet-devices"), "[data-sheet-device]",
        (input) => selectDevice(input.dataset.sheetDevice));
    sheet().querySelector(".sheet-devices").addEventListener("change", (event) => {
        const device = event.target.closest("[data-sheet-device]");
        if (!device?.checked) return;
        target = device.dataset.sheetDevice;
        syncDeviceStyles();
        preview().catch(previewFailed);
    });
    document.addEventListener("click", (event) => {
        const tile = event.target.closest("button.tile");
        if (tile?.dataset.item) openPlaySheet(tile);
    });
    document.getElementById("sheet-play")
        .addEventListener("click", () => attempt(target, [], false).catch(playbackFailed));
    document.getElementById("sheet-start-over")
        .addEventListener("click", () => attempt(target, [], true).catch(playbackFailed));
    document.getElementById("sheet-pin")?.addEventListener("submit", submitPin);
    sheet().addEventListener("close", () => {
        previewSeq++;
        focusOpener();
    });
}
