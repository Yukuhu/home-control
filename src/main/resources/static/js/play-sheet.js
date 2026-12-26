import { stateOf } from "./state-view.js";
import { announceToastsIn, showToastsIn, toast } from "./toast.js";
import { bindChoiceKeys } from "./choice-keys.js";
import { failureText } from "./failure-text.js";
import { giveFocusBack, holdFocus } from "./focus.js";

export const APP_LINK_HINT_MS = 5000;

const UNREACHABLE = "Cannot reach the server";
const STARTING = "Starting playback…";

const sheet = () => document.getElementById("play-sheet");
let current = null;   // { source, item, title }
let openings = 0;     // how often the sheet was opened, which tells the sheet a play was started in from a later one
let target = null;    // device id
let previewSeq = 0;
let pinOffer = null;
let sheetKind = null; // the open item's ContentKind, e.g. "LIVE_EVENT"
let latest = null;    // the play that was started last
let opener = null;    // the tile that opened the sheet, and how: { tile, atKeyboard }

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

// Whether the sheet the play was started in is still open. Opened anew since, for whatever title, it is another one.
function inItsSheet(play) {
    return sheet().open && play.opening === openings;
}

// The sheet is a modal <dialog>: while it is open, everything outside it, a toast's buttons included, sits behind the
// dialog's top layer and is inert (unclickable) in every browser. So a message about a play whose sheet is gone goes
// into the sheet that is open now, unless the remote covers that one, as when the window got too narrow to have it
// beside the page: the remote has the toast then (remote-drawer.js). With another title's sheet open, or another play
// started since, the message says which title it is about.
function tell(play, message, options) {
    const sheetIsOpen = sheet().open;
    if (sheetIsOpen && !document.querySelector("#remote-drawer:modal")) {
        showToastsIn(document.getElementById("sheet-message"));
    }
    toast(sheetIsOpen || play !== latest ? `${play.title}: ${message}` : message, options);
}

// How a play went. A cast can take long enough to answer for someone to have the next title's sheet open by then, so
// only the sheet the play was started in closes.
function report(play, message, options) {
    if (inItsSheet(play)) {
        sheet().close();
        allowPlay(true);
    }
    tell(play, message, options);
}

function watchAppLink(play, deviceName) {
    const { deviceId } = play;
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
        // Whoever has started another play has moved on, and the hint would replace what is said about that one.
        if (!changed && play === latest) {
            tell(play, `If nothing started on ${deviceName}, the app for this link may not be installed.`,
                { urgent: false });
        }
    }, APP_LINK_HINT_MS);
}

// A play is { source, item, title, deviceId, fromStart, opening }: fromStart plays the item from its beginning, also
// when a retry takes another route, and opening says which sheet it was started in.
async function attempt(play, skip) {
    if (inItsSheet(play)) {
        allowPlay(false);
        document.getElementById("sheet-play").textContent = STARTING;
    } else {
        // Until the answer replaces it, which for a cast can take 20 seconds.
        tell(play, STARTING, { urgent: false, duration: null });
    }
    let response;
    let data;
    try {
        response = await fetch(`/devices/${encodeURIComponent(play.deviceId)}/play-attempt`, {
            method: "POST",
            headers: { Accept: "application/json" },
            body: form({ source: play.source, item: play.item, skip, from: play.fromStart ? "start" : [] }),
        });
        data = await readJsonOrText(response);
    } catch {
        report(play, UNREACHABLE);
        return;
    }
    if (response.ok && data.played) {
        report(play, `${data.message} on ${data.deviceName}`, { ok: true });
        if (data.route.optimistic) watchAppLink(play, data.deviceName);
        return;
    }
    if (!data.route) {
        report(play, data.message || "Cannot play this");
        return;
    }
    const failed = `${data.route.description} failed: ${data.message}`;
    if (data.next) {
        report(play, `${failed}. Next: ${data.next.description}`, {
            action: `Try ${data.next.description}`,
            onAction: () => start(play, [...skip, data.route.key]),
        });
    } else {
        report(play, `${failed}. There is no other way to play this on ${data.deviceName}.`);
    }
}

function start(play, skip) {
    latest = play;
    attempt(play, skip).catch(() => report(play, "Cannot play this"));
}

function startFromSheet(fromStart) {
    start({ ...current, deviceId: target, fromStart, opening: openings }, []);
}

// Closing the sheet gives focus back to the tile that opened it. A rail that changed while the sheet was open has
// replaced that tile, so the browser had nothing to give focus to, and focus.js finds what took its place. Focus may
// still sit in the closed sheet then, until the browser moves it to the page at its next rendering.
function focusOpener() {
    if (!opener || opener.tile.isConnected) return;
    const active = document.activeElement;
    if (active && active !== document.body && !sheet().contains(active)) return;
    giveFocusBack(opener.tile, opener.atKeyboard);
}

export function openPlaySheet(tile) {
    const d = tile.dataset;
    current = { source: d.source, item: d.item, title: d.title };
    openings++;
    opener = { tile, atKeyboard: tile.matches(":focus-visible") };
    sheetKind = d.kind || null;
    document.getElementById("sheet-title").textContent = d.title || "";
    document.getElementById("sheet-subtitle").textContent = d.subtitle || "";
    const art = document.getElementById("sheet-art");
    art.hidden = !d.artwork;
    if (d.artwork) art.src = d.artwork; else art.removeAttribute("src");
    offerStartOver(false);   // the last item's
    document.getElementById("sheet-pin")?.reset();   // empties it of a link typed for that one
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
    document.getElementById("sheet-play").addEventListener("click", () => startFromSheet(false));
    document.getElementById("sheet-start-over").addEventListener("click", () => startFromSheet(true));
    document.getElementById("sheet-pin")?.addEventListener("submit", submitPin);
    sheet().addEventListener("close", () => {
        previewSeq++;
        focusOpener();
    });
}
