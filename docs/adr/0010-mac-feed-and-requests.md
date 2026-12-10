# 0010: A paired Mac reads the rows and plays on itself

Date: 2026-12-10

Status: Proposed

## Context

Mac Media Center (MMC) shows Home Control's rows on the TV and plays a tile when OK is pressed, as Home Control's own
dashboard does (protocol v1's `feed.v1` and `requests.v1`, ADR 0009). The dashboard sits behind Home Control's login.
The Mac has no login: it holds only the client key it was given at pairing.

The adapters speak device protocols and nothing else. Rows live in the app's `content` package and playback in its
`playback` package, which the adapters do not depend on.

## Decision

A paired Mac may read the household's rows: titles, subtitles, progress, live times and device-facing artwork, from
every source, YouTube subscriptions included. It may also ask Home Control to play, preview or refresh, but only for
tiles and rows Home Control pushed, and only on itself. It cannot play on another device, and it cannot read
anything else.

The adapter reaches rows and playback only through two ports in `core`: `core.content.HomeFeed` and
`core.playback.DevicePlayback`. The app implements them, and the adapter gets them through `ObjectProvider`.
`ArchitectureTest` forbids adapters to depend on the `content` or `playback` packages.

Requests are rate-limited per Mac: two plays at a time and ten a minute, one preview and one refresh at a time.
Requests over the limit are refused, never queued.

Forgetting the Mac in Home Control, or unpairing on the Mac, ends the access: the client key no longer connects.

## Consequences

- Anyone holding a Mac's client key can read the household's rows and start playback on that Mac. That is the reach
  of a TV's remote, plus the list of what is being watched. The `mac` module stays off by default until the first
  public MMC release.
- Artwork reaches the Mac as each source's device-facing URL. Jellyfin's anonymous image endpoint and YouTube's
  thumbnails need no credentials. A source without such a URL sends no artwork.
- A new feature for the Mac (Jellyfin's messages next) goes through these ports or new ones, never through the app's
  packages.
