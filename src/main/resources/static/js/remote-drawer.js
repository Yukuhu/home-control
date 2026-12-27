// The remote drawer: a modal dialog above the page on a phone or a touch screen, a dock beside the page on a desktop
// with a fine pointer. It follows the visible viewport, which zoom and the on-screen keyboard can make smaller than
// the layout viewport.
import { showToastsIn } from "./toast.js";

const DESKTOP_REMOTE = "(min-width: 64rem) and (hover: hover) and (pointer: fine)";

/**
 * Where toasts go once the remote does not cover the page: into the play sheet if that still does, as when the docked
 * remote became a dialog above it for a while (play-sheet.js).
 */
function besideTheRemote() {
    return document.querySelector("#play-sheet[open] > #sheet-message") ?? document.body;
}

export function initRemoteDrawer() {
    const drawer = document.getElementById("remote-drawer");
    if (!drawer) return;
    const desktopRemote = window.matchMedia(DESKTOP_REMOTE);

    function shouldDockRemote() {
        return desktopRemote.matches && (window.visualViewport?.scale ?? 1) <= 1;
    }

    function syncRemoteViewport() {
        // Zoom and the on-screen keyboard can make the visible area smaller than the layout viewport.
        const viewport = window.visualViewport;
        drawer.style.setProperty("--remote-vw", `${viewport?.width ?? document.documentElement.clientWidth}px`);
        drawer.style.setProperty("--remote-vh", `${viewport?.height ?? document.documentElement.clientHeight}px`);
        drawer.style.setProperty("--remote-vx", `${viewport?.offsetLeft ?? 0}px`);
        drawer.style.setProperty("--remote-vy", `${viewport?.offsetTop ?? 0}px`);
    }

    function showDrawer(takeFocus = true) {
        syncRemoteViewport();
        // A native modal keeps the phone remote above the page and background controls inert.
        const docked = shouldDockRemote();
        if (!docked) drawer.showModal();
        else if (takeFocus) drawer.show();
        else drawer.open = true; // show() moves the focus into the remote
        showToastsIn(docked ? besideTheRemote() : drawer);
    }

    /** The next device's page opens with the remote as this one shows it. */
    function takeRemoteAlong(open) {
        for (const chip of document.querySelectorAll("a.chip")) {
            const page = new URL(chip.href);
            if (open) page.searchParams.set("remote", "open");
            else page.searchParams.delete("remote");
            chip.href = page.href;
        }
    }

    function setDrawer(open, takeFocus = true) {
        drawer.hidden = !open;
        takeRemoteAlong(open);
        if (open && !drawer.open) {
            showDrawer(takeFocus);
            drawer.scrollTop = 0;
        } else if (!open) {
            drawer.close();
            showToastsIn(besideTheRemote());
        }
        document.querySelectorAll('[aria-controls="remote-drawer"].drawer-toggle')
            .forEach((b) => b.setAttribute("aria-expanded", String(open)));
        if (!takeFocus) return;
        document.querySelector(open ? ".drawer-close" : ".drawer-toggle")?.focus({ preventScroll: true });
    }
    drawer.addEventListener("close", () => {
        // close events are queued; a breakpoint change may already have reopened the dialog. A remote that is hidden
        // was closed by setDrawer, and any other by the browser, such as with Android's Back.
        if (!drawer.open && !drawer.hidden) setDrawer(false);
    });

    function updateRemoteLayout() {
        if (!drawer.open) return;
        syncRemoteViewport();
        const modal = !shouldDockRemote();
        if (drawer.matches(":modal") === modal) return;
        const focused = document.activeElement;
        const scrollTop = drawer.scrollTop;
        drawer.close();
        showDrawer();
        drawer.scrollTop = scrollTop;
        if (drawer.contains(focused)) focused.focus({ preventScroll: true });
    }

    let remoteLayoutFrame;
    function scheduleRemoteLayout() {
        if (remoteLayoutFrame) return;
        remoteLayoutFrame = window.requestAnimationFrame(() => {
            remoteLayoutFrame = undefined;
            updateRemoteLayout();
        });
    }
    desktopRemote.addEventListener("change", scheduleRemoteLayout);
    window.addEventListener("resize", scheduleRemoteLayout);
    window.visualViewport?.addEventListener("resize", scheduleRemoteLayout);
    window.visualViewport?.addEventListener("scroll", scheduleRemoteLayout);
    // A page that opens with the remote beside it leaves the focus alone, so the keyboard drives the device at once.
    if (!drawer.hidden) setDrawer(true, !shouldDockRemote());
    document.addEventListener("click", (event) => {
        if (!event.target.closest(".drawer-toggle, .drawer-close")) return;
        // With the remote beside the page, whoever clicks drives the TV with the next key (focus.js). So nothing keeps
        // the focus: neither the button, nor what the browser gives it back to as the remote closes. The keyboard and
        // assistive technology click without a pointer (detail 0), and the focus goes along with them.
        const leavesFocus = event.detail > 0 && shouldDockRemote();
        setDrawer(drawer.hidden, !leavesFocus);
        if (leavesFocus) document.activeElement.blur();
    });

    // Escape closes the drawer, docked or modal, unless another dialog is open: that one takes Escape first.
    document.addEventListener("keydown", (event) => {
        if (event.key !== "Escape" || event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey) return;
        if (document.querySelector("dialog[open]:not(#remote-drawer)")) return;
        if (!drawer.hidden) {
            event.preventDefault();
            setDrawer(false);
        }
    });
}
