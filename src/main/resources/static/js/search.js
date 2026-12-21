// The search box's results: a section per source, each loading on its own (fragments/search.html).
const LOADING = '.search-hits[aria-busy="true"]';

// The next query's sections replace the last query's. One still loading gives its request up: nobody will see its
// answer, and it would hold one of the few connections a browser opens to a server. While a source sleeps, a few
// refinements of the query would take them all, and the next query would wait for it.
function abandonLoading(results) {
    for (const section of results.querySelectorAll(LOADING)) window.htmx.trigger(section, "htmx:abort");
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

export function initSearch() {
    const results = document.getElementById("search-results");
    if (!results) return;
    results.addEventListener("htmx:beforeSwap", ({ target, detail }) => {
        if (target === results && detail.shouldSwap) abandonLoading(results);
    });
    for (const failure of ["htmx:responseError", "htmx:sendError"]) {
        results.addEventListener(failure, ({ target }) => {
            if (target.matches(LOADING)) showFailed(target);
        });
    }
    // The search box searches as you type; Enter must not submit the form and reload the page.
    document.querySelector("form.search")?.addEventListener("submit", (event) => event.preventDefault());
}
