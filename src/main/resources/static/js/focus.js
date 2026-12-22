// A key that nothing on the dashboard takes goes to the TV (app.js). So the focus of someone at the keyboard must not
// fall to the page when what had it goes away, as a button does that is disabled, or replaced by what it asked for: their
// next key is meant for the page. What came instead takes the focus, also when that is no more than a message, and
// scrolls into view. This is only for a focus that matched :focus-visible as it went: whoever clicked or tapped sees none,
// and drives the TV with the next key.

/** Gives {@code element} the focus, which it cannot take by itself, until the focus moves on. */
export function holdFocus(element) {
    element.tabIndex = -1;
    element.focus();
    element.addEventListener("blur", function letGo() {
        if (document.activeElement === element) return; // only the window has lost the focus, for now
        // Or a later click on it would take the focus, and the keyboard shortcuts with it.
        element.removeAttribute("tabindex");
        element.removeEventListener("blur", letGo);
    });
}
