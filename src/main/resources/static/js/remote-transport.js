import { failureText } from "./failure-text.js";

// Every command names its device. A non-2xx reply carries a plain-text reason from the
// server; callers surface it, never retry, never queue (commands are ephemeral).
async function post(url, body, { keepalive = false } = {}) {
    const response = await fetch(url, { method: "POST", body, keepalive })
        .catch(() => { throw new Error("Cannot reach the server"); }); // the browser's own words for it differ
    if (!response.ok) {
        throw new Error(failureText(response.headers.get("Content-Type"), await response.text()));
    }
    return response;
}

export function sendKey(deviceId, key, { repeat = 1, press = "short", keepalive = false } = {}) {
    const query = new URLSearchParams();
    if (repeat !== 1) query.set("repeat", String(repeat));
    if (press !== "short") query.set("press", press);
    const suffix = query.size ? `?${query}` : "";
    return post(`/devices/${encodeURIComponent(deviceId)}/key/${key}${suffix}`, undefined, { keepalive });
}
