import { on } from "./events.js";
import { toast } from "./toast.js";

// Rails re-render on the server; SSE only says which rail changed.
function railElement(sourceId, railId) {
    const key = CSS.escape(`${sourceId}/${railId}`);
    return document.querySelector(`.rail[data-rail="${key}"]`);
}

// The newest `rail` event per rail, and whether a fetch for it is in flight. Two events arriving close together (a
// refresh's own "still refreshing" marker and its eventual result) must not turn into two overlapping ajax calls
// racing to swap the same element: only one runs at a time, and it re-checks the freshly-swapped element against the
// newest event once it resolves, updating it again if that element is still behind.
const newest = new Map();
const inFlight = new Set();

// Rails whose Retry someone pressed, until the result is there. The rail does not say that it failed again: it stays as
// it is when the reason is the same, and with items it never names the reason. So a toast tells whoever pressed it.
const retried = new Set();

// No settle step: htmx would give each new element its class once more 20 ms after the swap, and undo an update that
// came in between.
const SWAP = "outerHTML settle:0ms";

// What a swap would take away from someone in the middle of a rail: how far it is scrolled, and which item has the
// keyboard focus (by its key, and its place in case the item is gone).
function remember(el) {
    const focused = el.contains(document.activeElement) ? document.activeElement.closest(".tile[data-item]") : null;
    const tiles = [...el.querySelectorAll(".tile[data-item]")];
    return {
        scrollLeft: el.querySelector(".tiles")?.scrollLeft ?? 0,
        item: focused?.dataset.item,
        position: focused ? tiles.indexOf(focused) : -1,
    };
}

function restore(el, kept) {
    const tiles = el.querySelector(".tiles");
    // Instant: the rails scroll smoothly, which would slide the restored rail over from its first tile.
    if (tiles && kept.scrollLeft > 0) tiles.scrollTo({ left: kept.scrollLeft, behavior: "instant" });
    if (kept.item === undefined) return;
    const all = [...el.querySelectorAll(".tile[data-item]")];
    const tile = all.find((t) => t.dataset.item === kept.item) ?? all[Math.min(kept.position, all.length - 1)];
    tile?.focus({ preventScroll: true });
}

// The rails that have failed, from when the page opened. One that loads anew, as after a change to its account, stays
// among them until it says how it is.
let failed = new Set();

// Looked at after each swap, of one rail or of the whole list; answers the rails that have failed since the last look.
function newlyFailed() {
    const before = failed;
    failed = new Set();
    const news = [];
    for (const rail of document.querySelectorAll("#rails > .rail")) {
        const { rail: key, status } = rail.dataset;
        if (status === "FAILED" || (status === "LOADING" && before.has(key))) failed.add(key);
        if (status === "FAILED" && !before.has(key)) news.push(rail);
    }
    return news;
}

// A rail that fails while the page is open interrupts a screen reader once. One that had failed before has said so, and
// a Retry gets a toast. An alert is read out when it comes into the page, so the words come into it again as one.
function announceFailures() {
    for (const rail of newlyFailed()) {
        const error = rail.querySelector(".rail-error");
        if (error) {
            error.setAttribute("role", "alert");
            rail.append(error);
        }
    }
}

function update(sourceId, railId) {
    const key = `${sourceId}/${railId}`;
    if (inFlight.has(key)) return;
    const el = railElement(sourceId, railId);
    const event = newest.get(key);
    if (!el || !event || Number(el.dataset.version) >= event.version) return;
    // The rail shows this content already: only its refreshing state changed. Updating it where it is keeps its
    // scroll position, the focus inside it and its artwork, as a fetch and swap would not.
    if (Number(el.dataset.contentVersion) === event.contentVersion) {
        el.dataset.version = String(event.version);
        el.classList.toggle("refreshing", event.refreshing);
        return;
    }
    refetch(el, key, sourceId, railId);
}

function refetch(el, key, sourceId, railId) {
    const path = `/rails/${encodeURIComponent(sourceId)}/${encodeURIComponent(railId)}`;
    inFlight.add(key);
    // Remembered at the swap itself, not when the fetch starts: someone may scroll on or move the focus while it runs.
    let kept;
    const beforeSwap = () => { kept = remember(el); };
    el.addEventListener("htmx:beforeSwap", beforeSwap);
    // `source: el` gives htmx its own in-flight tracking per rail element instead of falling back
    // to document.body: without it, two rails refreshing close together made the second call see
    // an "already in flight" request on body and resolve immediately without swapping anything, so
    // `.finally()` below recursed into another refetch on the same microtask turn, forever, and
    // froze the tab. `!el.isConnected` (true once outerHTML actually swapped this element out) is a
    // second guard against recursing when nothing changed, and `setTimeout` defers any recursion to
    // a fresh task instead of the current microtask queue.
    // A fetch that fails leaves the rail as it was: the next rail event, or the stream's reconnect, which sends
    // every rail again, fetches it then. Catching keeps the failure from surfacing as an unhandled rejection.
    // htmx swaps before the promise resolves, so the new element is in the page by then.
    window.htmx.ajax("GET", path, { source: el, target: el, swap: SWAP })
        .then(() => {
            const swapped = railElement(sourceId, railId);
            if (!kept || el.isConnected || !swapped) return;
            restore(swapped, kept);
            announceFailures();
        })
        .catch(() => {})
        .finally(() => {
            el.removeEventListener("htmx:beforeSwap", beforeSwap);
            inFlight.delete(key);
            if (!el.isConnected) setTimeout(() => update(sourceId, railId), 0);
        });
}

function retriedRail(event) {
    return event.target.closest(".rail .retry")?.closest(".rail").dataset.rail;
}

function answerRetry({ sourceId, railId, status, error }) {
    const el = railElement(sourceId, railId);
    if (el && status === "FAILED") toast(`Couldn't load ${el.querySelector("h2").textContent}: ${error}`);
}

export function watchRails() {
    newlyFailed(); // those that had failed when the page opened interrupt nobody
    document.body.addEventListener("htmx:beforeRequest", (event) => {
        const key = retriedRail(event);
        if (key) retried.add(key);
    });
    // A Retry the server did not take, which app.js reports, gets no result.
    document.body.addEventListener("htmx:afterRequest", (event) => {
        if (!event.detail.successful) retried.delete(retriedRail(event));
    });
    on("rail", (event) => {
        const key = `${event.sourceId}/${event.railId}`;
        if (event.version > (newest.get(key)?.version ?? 0)) {
            newest.set(key, event);
            if (!event.refreshing && retried.delete(key)) answerRetry(event);
        }
        update(event.sourceId, event.railId);
    });
    on("rails", ({ rails }) => {
        const shown = [...document.querySelectorAll("#rails > .rail")].map((el) => el.dataset.rail);
        if (shown.join("|") === rails.join("|")) return;
        // A rail's event that arrived meanwhile may be newer than the list, or its rail was not in the page yet.
        window.htmx.ajax("GET", "/rails", { source: "#rails", target: "#rails", swap: SWAP })
            .then(() => {
                announceFailures();
                newest.forEach((event) => update(event.sourceId, event.railId));
            })
            .catch(() => {});
    });
}
