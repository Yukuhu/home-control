# 0011: A paired Mac signs in to Jellyfin as Home Control's user

**Date:** 2026-12-13
**Status:** Proposed

## Context

A paired Mac Media Center (MMC) runs jellyfin-web on the TV, signs it in with Quick Connect and takes `PlayNow` from
Home Control (protocol v1's `jellyfin.v1`, ADR 0009). The Mac has no Jellyfin login of its own to type: it shows a
Quick Connect code, and someone with a signed-in Jellyfin user must approve it. Home Control is that signed-in user. It
also knows which Jellyfin app on the network is the Mac's only by guessing from an address or a name.

The adapters speak device protocols and nothing else. Jellyfin's sign-in lives in `sources.jellyfin`, which the
adapters do not depend on.

## Decision

A paired Mac learns Home Control's device-facing Jellyfin address, its server id and its Jellyfin user id. It may
have Quick Connect codes approved, which signs the Mac's Jellyfin app in as Home Control's Jellyfin user, without the
browser login. It may also say which Jellyfin app is its own, and Home Control links that app to the Mac as its
session.

The adapter reaches Jellyfin only through one port in `core`: `core.content.JellyfinAccess`. `sources.jellyfin`
implements it (`JellyfinDeviceAccess`), as a bean only while the Jellyfin module is on, and the adapter gets it
through `ObjectProvider`, as it gets `HomeFeed` and `DevicePlayback` (ADR 0010). `ArchitectureTest` forbids adapters
to depend on `sources`. The hello lists `jellyfin.v1` when the port exists, signed in or not.

Approvals are rate-limited per Mac: one code at a time and ten a minute, and the same for the Mac's reports of its
app. The Mac's session keeps the limits for as long as it runs, so a new connection brings no new allowance. Requests
over the limit are refused or dropped, never queued.

Home Control dials the Mac. It talks only to a peer that presents the certificate it pinned at pairing, and presents
the client key in its hello; the Mac checks that key. So what Home Control gives a Mac goes to whoever answers at the
Mac's address with the Mac's certificate key: the Mac app, other software on that Mac that can read the key, or
someone who copied the key and can answer at that address. The client key gives far less:

| Who | What they can do |
|---|---|
| Whoever answers at the Mac's address with its certificate key | Everything this ADR and ADR 0010 give a Mac: learn the Jellyfin server and user, have codes approved and so get a Jellyfin session as Home Control's user, name the Jellyfin app Home Control links to the Mac, read the rows and ask to play on the Mac. It also receives the client key in Home Control's hello |
| Whoever holds the client key | Speak to the Mac as Home Control: press keys (and so drive a Jellyfin session the Mac already has), open links, name a Jellyfin server, which the Mac keeps, and show rows of its own on the TV (`feed.snapshot`, `feed.rail`); read the Mac's name and version and its `state` (power, the app in front, what is playing), and the Jellyfin device and user it signed in as (`jellyfinClient`); get and answer the codes the Mac sends, and the TV's `play`, `preview` and `refresh` for its own rows; take Home Control's place on the Mac's one control connection, while Home Control shows the Mac as disconnected, until Home Control dials again and takes it back. Nothing from Home Control: no approval, no rows |

Home Control takes the Mac's word for which Jellyfin app is its own. Whoever answers with the Mac's certificate key
could name another device's app, and its own `play` would then start on that device. It gains nothing by that: it can
have a code approved at any time, and a Jellyfin session as Home Control's user controls that user's other sessions
through Jellyfin itself. The other device loses its link until a person links it again under Setup → Jellyfin apps,
and one INFO line naming both devices is the only trace. This stands beside ADR 0010's "only on itself". Home Control
links an app only when it is signed in as Home Control's own Jellyfin user.

Forgetting the Mac in Home Control ends new approvals: Home Control no longer dials it. Pairing the Mac again does not,
as the Mac keeps its certificate. A new Mac identity does: Home Control stops at the new certificate, and pairing
again pins it in place of the old one. Forgetting the Mac removes its link, as forgetting any device does while the
Jellyfin module is on; a link kept by a Mac forgotten while the module is off, or with v0.24.1 or earlier, passes to a
Mac paired again at its address. The Jellyfin sign-in the Mac already has lasts until it is removed in Jellyfin
(Dashboard → Devices); Home Control does not remove it.

## Consequences

- Anyone who answers at a Mac's address with its certificate key can get a Jellyfin session with the rights of Home
  Control's Jellyfin user. With an API key, that is the rights of the user Home Control names, not of the key.
- So the user Home Control signs in as decides what the TV may do in Jellyfin. `docs/user/security.md` says to use a
  Jellyfin user that is not an administrator once a Mac is paired.
- Every approval Jellyfin reports to Home Control is logged at INFO with the Mac's name and the request's id, never
  the code: also when the connection closed before Home Control could answer, or the answer was already
  `unreachable`. When Home Control's own wait for a verdict runs out, an INFO line says Jellyfin may still have
  approved the request, or that Home Control never asked it. A timeout that the Jellyfin client reports itself is a
  refusal and stays at DEBUG, though Jellyfin may have approved that code too. So Jellyfin's Dashboard (Devices and
  Activity) is the full record. A Quick Connect code reaches no log line, exception message or `toString`; it travels
  in the approval request's query, and the outbound client names only a host.
- A server address Home Control cannot be sure the Mac can open (loopback, or a bare name such as a Docker service)
  is not sent, because the Mac keeps the last address it was given and nothing makes it forget one.
- The `mac` module stays off by default until the first public MMC release.
- When someone asks to play a Jellyfin item on a Mac that has no open session, Home Control opens Jellyfin there with
  the link `mmc:jellyfin`, waits at most 12 s for the session and then plays. The link goes only to a Mac, only for a
  play someone asked for on it, and to that Mac alone
  ([design](../superpowers/specs/2026-12-14-mac-jellyfin-launch-design.md)). Forgetting a Mac removes its link
  while the Jellyfin module is on; removing the Mac's Jellyfin sign-in then is not built.
- A new feature for the Mac that needs Jellyfin goes through this port or a new one, never through `sources.jellyfin`.
