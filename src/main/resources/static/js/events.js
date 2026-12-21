// One EventSource per page; modules register named handlers. EventSource reconnects by itself only after a network
// error. An answer with an error status ends it for good: a 502 from a reverse proxy while the server restarts, or a
// 401 once this browser's login is gone. Then this module asks /session whether the login is gone, and either sends
// the browser to the login page or opens a new stream, waiting longer after each failure.
//
// A connection can also die without a word: a phone sleeps or changes network, and its browser goes on showing the
// stream as open. The server sends a heartbeat on every stream, so one that stays silent for two and a half of them is
// replaced. A page nobody sees needs no stream: it closes its own once it has been hidden for a while or was left, and
// opens a new one when it is shown again. Every stream starts with a snapshot of everything, so the page misses nothing.
let source;
const handlers = new Map();
const FIRST_RETRY_MS = 1000;
const LAST_RETRY_MS = 30000;
const SESSION_TIMEOUT_MS = 10000;
const HIDDEN_MS = 30000;
const HEARTBEAT_MS = Number(document.body.dataset.heartbeatMs) || 25000;
// At most what a timer can wait, 24 days: a longer one would go off at once.
const SILENCE_MS = Math.min(HEARTBEAT_MS * 2.5, 2 ** 31 - 1);
let retryMs = FIRST_RETRY_MS;
let retryTimer;
let silenceTimer;
let hiddenTimer;
let lastHeard = 0;
let hiddenSince = Infinity; // when the page was hidden; Infinity while it is shown
let paused = false;         // closed because nobody sees the page

function announce(connected) {
    document.dispatchEvent(new CustomEvent("homecontrol:stream", { detail: { connected } }));
}

function heard() {
    lastHeard = Date.now();
    watchForSilence();
}

function watchForSilence() {
    clearTimeout(silenceTimer);
    // Counted by the clock: timers stand still while a phone sleeps. Never more than the whole span, in case the clock
    // was set back.
    const left = Math.min(lastHeard + SILENCE_MS - Date.now(), SILENCE_MS);
    if (left > 0) silenceTimer = setTimeout(watchForSilence, left);
    else reopen();
}

function deliver(name) {
    return (event) => {
        heard();
        const data = JSON.parse(event.data);
        for (const h of handlers.get(name)) h(data);
    };
}

function open() {
    close();
    paused = false;
    source = new EventSource("/events");
    // Connecting counts too: a connection nobody answers would otherwise keep the page waiting for ever.
    heard();
    source.addEventListener("open", () => {
        retryMs = FIRST_RETRY_MS;
        heard();
        announce(true);
    });
    source.addEventListener("heartbeat", heard);
    source.addEventListener("error", (event) => {
        announce(false);
        if (event.target.readyState === EventSource.CLOSED) {
            clearTimeout(silenceTimer);
            retryTimer = setTimeout(recover, nextRetry());
        } else {
            heard(); // the browser is connecting again by itself
        }
    });
    for (const name of handlers.keys()) source.addEventListener(name, deliver(name));
}

// Ends the stream, and whatever would open the next one. A closed EventSource sends no more events.
function close() {
    source?.close();
    clearTimeout(silenceTimer);
    clearTimeout(retryTimer);
}

function reopen() {
    announce(false);
    open();
}

function pause() {
    clearTimeout(hiddenTimer);
    paused = true;
    close();
}

function hide() {
    clearTimeout(hiddenTimer);
    hiddenSince = Date.now();
    hiddenTimer = setTimeout(() => {
        pause();
        announce(false);
    }, HIDDEN_MS);
}

function show() {
    clearTimeout(hiddenTimer);
    const away = Date.now() - hiddenSince;
    hiddenSince = Infinity;
    // A page away for long gets a new stream even if the old one was never closed, because the timers slept as well.
    if (away >= HIDDEN_MS || source.readyState === EventSource.CLOSED) reopen();
    else watchForSilence();
}

function nextRetry() {
    const wait = retryMs;
    retryMs = Math.min(retryMs * 2, LAST_RETRY_MS);
    return wait;
}

async function recover() {
    let loggedOut = false;
    try {
        // A connection left half-open by a network switch must not keep the page waiting for ever.
        const answer = await fetch("/session", { cache: "no-store", signal: AbortSignal.timeout(SESSION_TIMEOUT_MS) });
        loggedOut = answer.status === 401;
    } catch {
        // The server is still unreachable, or did not answer in time; the new stream finds out and tries again.
    }
    // Meanwhile the page was left or hidden, or shown again and has its new stream already.
    if (paused || source.readyState !== EventSource.CLOSED) return;
    if (loggedOut) location.assign(`/login?next=${encodeURIComponent(location.pathname + location.search)}`);
    else open();
}

// Opens the page's stream, and from then on follows whether anybody sees the page.
function start() {
    open();
    if (document.hidden) hide();
    document.addEventListener("visibilitychange", () => {
        if (document.hidden) hide();
        else show();
    });
    // Not announced: the page is gone, and the touchpad would end a held key with a request that leaving cancels.
    window.addEventListener("pagehide", pause);
    window.addEventListener("pageshow", () => { if (!document.hidden) show(); });
    window.addEventListener("online", () => { if (!document.hidden) reopen(); });
}

export function on(name, handler) {
    if (!handlers.has(name)) {
        handlers.set(name, []);
        source?.addEventListener(name, deliver(name));
    }
    handlers.get(name).push(handler);
    if (!source) start();
}
