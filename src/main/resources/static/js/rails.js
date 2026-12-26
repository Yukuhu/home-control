import { on } from "./events.js";
import { handFocus, holdFocus, keyboardIn } from "./focus.js";
import { toast } from "./toast.js";

// Rails re-render on the server; SSE only says which rail changed.
function railOf(key) {
    return document.querySelector(`.rail[data-rail="${CSS.escape(key)}"]`);
}

function railElement(sourceId, railId) {
    return railOf(`${sourceId}/${railId}`);
}

function itemsIn(rail) {
    return [...rail.querySelectorAll(".tile[data-item]")];
}

// The newest `rail` event per rail, and whether a fetch for it is in flight. Two events arriving close together (a
// refresh's own "still refreshing" marker and its eventual result) must not turn into two overlapping ajax calls
// racing to swap the same element: only one runs at a time, and it re-checks the freshly-swapped element against the
// newest event once it resolves, updating it again if that element is still behind.
const newest = new Map();
const inFlight = new Set();

// The same for the whole list: the keys of the newest `rails` event, and whether a fetch of the list is in flight.
let newestList = [];
let listInFlight = false;

// Rails whose Retry someone pressed, until the result is there. The rail does not say that it failed again: it stays as
// it is when the reason is the same, and with items it never names the reason. So a toast tells whoever pressed it.
const retried = new Set();

// No settle step: htmx would give each new element its class once more 20 ms after the swap, and undo an update that
// came in between.
const SWAP = "outerHTML settle:0ms";

// A rail that is dropped and listed anew, as an edited workflow's is, has no items until it has loaded. What a swap took
// away from someone in it waits here until then.
const waiting = new Map();

// What a swap would take away from someone in the middle of a rail: how far it is scrolled, and which item has the
// keyboard focus (by its key, and its place in case the item is gone).
function placeIn(rail) {
    const items = itemsIn(rail);
    const kept = waiting.get(rail.dataset.rail);
    if (kept && !items.length) return kept;
    const position = items.indexOf(document.activeElement);
    return { scrollLeft: rail.querySelector(".tiles")?.scrollLeft ?? 0, item: items[position]?.dataset.item, position };
}

// The item that has the focus, once its rail has shown any of it. When the rail no longer does, someone has scrolled it
// on; until then it may still be on the way to the item, as the rails scroll smoothly.
let seen = null;

function inSight(item) {
    const { left, right } = item.getBoundingClientRect();
    const rail = item.closest(".tiles").getBoundingClientRect();
    return right > rail.left && left < rail.right;
}

function noteSeen() {
    const item = document.activeElement;
    if (item !== seen && item?.matches("#rails .tile[data-item]") && inSight(item)) seen = item;
}

// The places in every rail that goes with an element, which is a rail or the whole list, and what has the focus in it.
function remember(el) {
    const swapped = el.matches(".rail") ? [el] : [...el.querySelectorAll(".rail")];
    const focused = el.contains(document.activeElement) ? document.activeElement : null;
    const onItem = focused?.matches(".tile[data-item]");
    return {
        places: new Map(swapped.map((rail) => [rail.dataset.rail, placeIn(rail)])),
        focusedRail: focused?.closest(".rail")?.dataset.rail,
        onItem,
        scrolledAway: onItem && focused === seen && !inSight(focused),
        atKeyboard: keyboardIn(el),
    };
}

function restore(before) {
    for (const [key, place] of before.places) {
        const rail = railOf(key);
        if (!rail) continue;
        if (rail.dataset.status !== "READY" && !itemsIn(rail).length) {
            waiting.set(key, place);
            continue;
        }
        waiting.delete(key);
        // Instant: the rails scroll smoothly, which would slide the restored rail over from its first tile.
        if (place.scrollLeft > 0) rail.querySelector(".tiles")?.scrollTo({ left: place.scrollLeft, behavior: "instant" });
    }
    focusAgain(before);
}

// Brings all of an item into view in its rail, and leaves the page where it is: someone may have read on above or below.
// The rails snap to the start of an item, so this goes on to the first start with which the item is whole. From anywhere
// short of it the rail would snap back.
function showInRail(item) {
    const tiles = item.closest(".tiles");
    const rail = tiles.getBoundingClientRect();
    const { left, right } = item.getBoundingClientRect();
    if (left >= rail.left && right <= rail.right) return;
    const starts = itemsIn(tiles).map((tile) => tile.getBoundingClientRect().left - rail.left);
    const by = left < rail.left ? left - rail.left : starts.find((start) => start >= right - rail.right);
    tiles.scrollBy({ left: by, behavior: "instant" });
}

// Whoever was on an item gets it again, or the one in its place, and the page does not scroll. Someone at the keyboard
// goes on seeing it in its rail too, unless they had scrolled the rail on from it: new ones before it may have pushed it
// over the edge, or the rail was still scrolling to it. Only they get anything else, and see where the focus goes
// (focus.js). Whoever pressed Retry gets the new Retry, or the first item once it has worked. A rail that loads has none
// of them and takes the focus itself. One with nothing to show is hidden, and one that is gone takes nothing: then the
// list does.
function focusAgain({ places, focusedRail, onItem, scrolledAway, atKeyboard }) {
    const rail = focusedRail && railOf(focusedRail);
    const items = rail ? itemsIn(rail) : [];
    const { item, position } = places.get(focusedRail) ?? {};
    const again = items.find((tile) => tile.dataset.item === item)
        ?? (item && items[Math.min(position, items.length - 1)]);
    const next = again ?? rail?.querySelector(".retry") ?? items[0];
    if (onItem && again) {
        again.focus({ preventScroll: true });
        if (atKeyboard && !scrolledAway) showInRail(again);
        seen = again;
    } else if (atKeyboard && next) handFocus(next);
    else if (atKeyboard) holdFocus(rail && !rail.hidden ? rail : document.getElementById("rails"));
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

// Replaces a rail, or the whole list, with what the server has at the path.
function replace(el, path) {
    // Remembered at the swap itself, not when the fetch starts: someone may scroll on or move the focus while it runs.
    let before;
    const beforeSwap = ({ target }) => { if (target === el && el.isConnected) before = remember(el); };
    el.addEventListener("htmx:beforeSwap", beforeSwap);
    // `source: el` gives htmx its own in-flight tracking per rail element instead of falling back
    // to document.body: without it, two rails refreshing close together made the second call see
    // an "already in flight" request on body and resolve immediately without swapping anything, so
    // refetch recursed into another refetch on the same microtask turn, forever, and froze the tab.
    // A fetch that fails leaves everything as it was: the next rail event, or the stream's reconnect, which sends
    // every rail again, fetches it then. Catching keeps the failure from surfacing as an unhandled rejection.
    // htmx swaps before the promise resolves, so the new element is in the page by then.
    return window.htmx.ajax("GET", path, { source: el, target: el, swap: SWAP })
        .then(() => {
            if (!before || el.isConnected) return;
            announceFailures(); // first: it moves a new Retry, which would lose the focus again
            restore(before);
        })
        .catch(() => {})
        .finally(() => el.removeEventListener("htmx:beforeSwap", beforeSwap));
}

function refetch(el, key, sourceId, railId) {
    inFlight.add(key);
    replace(el, `/rails/${encodeURIComponent(sourceId)}/${encodeURIComponent(railId)}`).then(() => {
        inFlight.delete(key);
        // `!el.isConnected` (true once outerHTML actually swapped this element out) is a second guard against
        // recursing when nothing changed, and `setTimeout` defers any recursion to a fresh task instead of the
        // current microtask queue.
        if (!el.isConnected) setTimeout(() => update(sourceId, railId), 0);
    });
}

function updateList() {
    if (listInFlight) return;
    const shown = [...document.querySelectorAll("#rails > .rail")].map((el) => el.dataset.rail);
    if (shown.join("|") === newestList.join("|")) return;
    listInFlight = true;
    const fetched = newestList;
    const list = document.getElementById("rails");
    replace(list, "/rails").then(() => {
        listInFlight = false;
        // A rail's event that arrived meanwhile may be newer than the list, or its rail was not in the page yet.
        if (!list.isConnected) newest.forEach((event) => update(event.sourceId, event.railId));
        // Only a newer event leads to another fetch: one that failed, or brought another list than the event named,
        // would otherwise be repeated for ever.
        if (newestList !== fetched) setTimeout(updateList, 0);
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
    document.addEventListener("focusin", noteSeen);
    document.addEventListener("scroll", noteSeen, { capture: true, passive: true });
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
        newestList = rails;
        updateList();
    });
}
