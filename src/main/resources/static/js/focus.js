// A key that nothing on the dashboard takes goes to the TV (app.js). So the focus of someone at the keyboard must not
// fall to the page when what had it goes away, as a button does that is disabled, or replaced by what it asked for:
// their next key is meant for the page. What came instead takes the focus, also when that is no more than a message,
// and scrolls into view. This is only for a focus that matched :focus-visible as it went: whoever clicked or tapped
// sees none, and drives the TV with the next key.

// Whether the focus showed when the page was last in front. While another window or tab is, as it may be by the time a
// slow answer comes, nothing matches :focus-visible, and the page hears of no focus: then this says whether someone at
// the keyboard will come back. A key can make the focus of a clicked button show.
let showed = false;
for (const change of ["focusin", "keydown"]) {
    document.addEventListener(change, ({ target }) => {
        if (document.hasFocus()) showed = target.matches(":focus-visible");
    });
}

/** Whether someone at the keyboard has the focus on {@code element} or in it. */
export function keyboardIn(element) {
    const focused = document.activeElement;
    return element.contains(focused)
        && (focused.matches(":focus-visible") || (!document.hasFocus() && showed));
}

/**
 * Hands the focus on to {@code element}, and brings all of it into view: Firefox lets a part of it do. At once, as a
 * rail that scrolls smoothly is still far from it when the next swap notes how far it is scrolled.
 */
export function handFocus(element) {
    element.focus();
    element.scrollIntoView({ block: "nearest", inline: "nearest", behavior: "instant" });
}

/** The same for an element that cannot take the focus by itself: it can until the focus moves on, or a click on it. */
export function holdFocus(element) {
    element.tabIndex = -1;
    handFocus(element);
    // It lets go in good time, or a click on it would take the focus, and the keyboard shortcuts with it.
    element.addEventListener("pointerdown", () => element.removeAttribute("tabindex"), { once: true });
    element.addEventListener("blur", function letGo() {
        if (document.activeElement === element) return; // only the window has lost the focus, for now
        element.removeAttribute("tabindex");
        element.removeEventListener("blur", letGo);
    });
}
