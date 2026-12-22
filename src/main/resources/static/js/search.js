// The search box's results: a section per source, each loading on its own (fragments/search.html).
import { handFocus, holdFocus, keyboardIn } from "./focus.js";

const LOADING = '.search-hits[aria-busy="true"]';

// A source searched on demand ("Search YouTube"), whose search may run for half a minute.
const ON_DEMAND = ".search-on-demand .search-more";

// The next query's sections replace the last query's. One still loading gives its request up: nobody will see its
// answer, and it would hold one of the few connections a browser opens to a server. While a source sleeps, a few
// refinements of the query would take them all, and the next query would wait for it. A search on demand is given up
// the same way, or "Searching…" would go on for a query that is gone; the server still finishes it and keeps its
// answer, which is paid for. The event does nothing on an element that has no request running.
function abandonLoading(results) {
    for (const element of results.querySelectorAll(`${LOADING}, ${ON_DEMAND}`)) {
        window.htmx.trigger(element, "htmx:abort");
    }
}

// The server says itself why a source failed; this is for a section whose own request failed, which would go on
// loading forever. The toast says what went wrong with the request.
function showFailed(section) {
    const message = document.createElement("p");
    message.className = "rail-error";
    message.setAttribute("role", "alert");
    message.textContent = `${section.querySelector("h2").textContent} could not search`;
    section.replaceChildren(message);
    section.removeAttribute("aria-busy");
}

// What a screen reader hears: how much was found where. It finds the results themselves below; read out, they would
// go on from the first to the last with every source that answers. A source that failed says so in its section.
function summary(results) {
    const parts = [];
    for (const section of results.querySelectorAll(".search-hits")) {
        const found = section.querySelectorAll(".tile[data-item]").length;
        const nothing = section.querySelector(".rail-empty");
        if (found) parts.push(`${found} ${found === 1 ? "result" : "results"} from ${section.querySelector("h2").textContent}`);
        else if (nothing) parts.push(nothing.textContent);
    }
    if (results.querySelector(LOADING)) parts.push("Searching…");
    if (parts.length) return parts.join(". ");
    // "Type at least 2 characters", or "Nothing found", which app.css shows once every source has answered.
    const hint = [...results.querySelectorAll(":scope > .hint")].find((text) => text.getClientRects().length);
    return hint?.textContent ?? "";
}

// The results of a search on demand replace the button that started it. Whoever is still on it with the keyboard goes on
// from the first result, or from the message that says why there is none.
function focusFound(found) {
    const first = found.querySelector(".tile[data-item]");
    if (first) handFocus(first);
    else holdFocus(found.querySelector(".rail-empty") ?? found);
}

export function initSearch() {
    const results = document.getElementById("search-results");
    if (!results) return;
    const status = document.getElementById("search-status");
    new MutationObserver(() => { status.textContent = summary(results); })
        .observe(results, { childList: true, subtree: true });
    let handOver = false; // whether the next swap takes away what someone at the keyboard is on
    results.addEventListener("htmx:beforeSwap", ({ target, detail }) => {
        handOver = detail.shouldSwap && target !== document.activeElement && keyboardIn(target);
        if (target === results && detail.shouldSwap) abandonLoading(results);
    });
    results.addEventListener("htmx:afterSwap", ({ target }) => {
        if (handOver) focusFound(target);
        handOver = false;
    });
    for (const failure of ["htmx:responseError", "htmx:sendError"]) {
        results.addEventListener(failure, ({ target }) => {
            if (target.matches(LOADING)) showFailed(target);
        });
    }
    // The search box searches as you type; Enter must not submit the form and reload the page.
    document.querySelector("form.search")?.addEventListener("submit", (event) => event.preventDefault());
}
