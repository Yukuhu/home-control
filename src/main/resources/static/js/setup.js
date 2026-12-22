// The setup page's own script: the app install card, the deep-link test's failures under its button, and times in this
// browser's time zone.
import { xhrFailureText } from "./failure-text.js";
import { initPwa } from "./pwa.js";

initPwa();

function showUnderTheButton(event, text) {
    const button = event.detail.elt;
    if (button?.classList.contains("deep-link-test")) {
        button.nextElementSibling.textContent = text;
    }
}

document.body.addEventListener("htmx:responseError", (event) =>
    showUnderTheButton(event, xhrFailureText(event.detail.xhr, "The test could not run")));
document.body.addEventListener("htmx:sendError", (event) => showUnderTheButton(event, "Cannot reach the server"));

/** Only the browser knows the time zone it is in, so the server sends the instant beside an hour of its own. */
function showTimesInThisTimeZone() {
    for (const time of document.querySelectorAll("time[datetime]")) {
        time.textContent = new Date(time.dateTime).toLocaleTimeString([], { hour: "2-digit", minute: "2-digit" });
    }
}

showTimesInThisTimeZone();
// While the YouTube sign-in waits, its part of the page is replaced every few seconds.
document.body.addEventListener("htmx:afterSwap", showTimesInThisTimeZone);
