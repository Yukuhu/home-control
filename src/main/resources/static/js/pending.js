// A form with data-submit-once waits for a device or a service, a pairing for up to a minute. It is sent once: a second
// click would start the pairing again, or send the code again, while the TV still answers the first. Until the answer
// replaces the page, the pressed button shows what the form waits for, its data-pending, and the live region says it.
const liveRegion = document.getElementById("pending-status");
let putBack = [];

function showPending(form, pressed) {
    // A button that was already disabled, such as a sign-in this address cannot use, is not enabled again.
    const buttons = [...form.querySelectorAll("button[type='submit']")].filter((button) => !button.disabled);
    const label = pressed.textContent;
    // An aria-label counts for more than the words on the button: left there, it would name what is no longer shown.
    const name = pressed.getAttribute("aria-label");
    buttons.forEach((button) => { button.disabled = true; });
    pressed.textContent = form.dataset.pending;
    pressed.removeAttribute("aria-label");
    pressed.setAttribute("aria-busy", "true");
    liveRegion.textContent = form.dataset.pending;
    putBack.push(() => {
        buttons.forEach((button) => { button.disabled = false; });
        pressed.textContent = label;
        if (name) {
            pressed.setAttribute("aria-label", name);
        }
        pressed.removeAttribute("aria-busy");
    });
}

for (const form of document.querySelectorAll("form[data-submit-once]")) {
    // A form sent by a script or a browser extension names no button.
    form.addEventListener("submit", ({ submitter }) =>
        showPending(form, submitter ?? form.querySelector("button[type='submit']")));
}

// WebKit forgets the form it has sent when a link changes the address, even only its anchor, and the page would wait for
// good. So while a form waits, a link to a section only scrolls there.
document.addEventListener("click", (event) => {
    const link = event.target.closest("a[href^='#']");
    if (link && putBack.length > 0) {
        event.preventDefault();
        document.getElementById(link.hash.slice(1))?.scrollIntoView();
    }
});

// A page the browser brings back from its cache, after Back, can be sent again.
window.addEventListener("pageshow", (event) => {
    if (event.persisted) {
        putBack.forEach((restore) => restore());
        putBack = [];
        liveRegion.textContent = "";
    }
});
