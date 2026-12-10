# The Mac's rows and requests: `feed.v1` and `requests.v1` in Home Control

**Status:** to be built on a branch, for the owner to review; not pushed until the owner says so (a `feat:` on `main`
releases to every Home Control user). Home Control's side of the Mac Media Center design §13 and §14.2–14.4 (in the
[Mac Media Center repository](https://github.com/Yukuhu/Mac-Media-Center), `docs/superpowers/specs/
2026-12-06-mac-media-center-design.md`), whose Mac side is built: `docs/superpowers/specs/2026-12-10-home-feed-design.md`
and `2026-12-10-home-feed-part-2-design.md` there. Everything marked **[designer's call]** may still be changed.

## Why

A paired Mac now shows Home Control's rows on the TV, with a hero and OK playing a tile, but only once Home Control
sends them. Home Control's hello lists `control.v1` alone today, so the Mac shows its Apps row and nothing else.

## What the Mac expects (protocol v1, as the Mac Media Center repository's `docs/protocol/v1` defines it)

- `feed.v1`: Home Control sends `feed.snapshot {version, rails}` after the welcome and whenever its rows change, and
  `feed.rail {version, rail}` when one row changes.
- `requests.v1`: the Mac sends `play {id, source, item, from}`, `preview {id, source, item}` and
  `refresh {id, source, rail}`; Home Control answers each once with `playResult`, `previewResult` or `refreshResult`.
- Each feature is used only when both the hello and the welcome list it.
- The records, limits, reason codes and route keys are in that README and its fixtures.

## Parts [designer's call]

1. **This part:** `feed.v1` and `requests.v1`.
2. **Next:** `jellyfin.v1`. Home Control names its Jellyfin server, approves the Mac's Quick Connect code, and links
   the Mac's Jellyfin device (`jellyfinClient`) as the Mac's session. Until then, the Mac has no jellyfin-web session,
   so Jellyfin tiles preview as "can't play here" with Home Control's reason.

## Core ports (design §14.2, ADR 0010)

The adapter reads rows and plays through two ports in `core`, injected through `ObjectProvider`, as `PinnedLinks` is.
It never depends on the app's `content` or `playback` packages; a new `ArchitectureTest` rule says so.

- **`core.content.HomeFeed`**:
  - `FeedSnapshot snapshot()` returns the rows in the user's order, each a `FeedRail(sourceId, railId, title,
    status, error, items)`, with a version that grows on every change. No I/O: rows still loading are `LOADING`.
  - `Optional<ContentItem> item(sourceId, itemId)` returns a tile of the current rows. Only tiles it pushed can be
    played or previewed (design §13).
  - `boolean refresh(sourceId, railId)` refreshes a row. False when there is no such row.
  - `subscribe(listener)` hears every change: the whole list, or one row.
- **`core.playback.DevicePlayback`**:
  - `PlayOutcome play(deviceId, item, fromStart)`: `Played(routeKey, service)` or `Failed(code, reason)`, with
    `NOT_PLAYABLE_HERE`, `NOT_FOUND`, `UNREACHABLE` or `FAILED`.
  - `PreviewOutcome preview(deviceId, item)`: the playability, route key and route description. May do I/O through
    resolvers.
  - `Playable playableHere(deviceId, item)`: pure planning on the device's capabilities. `YES` with a route,
    `START_PAGE` when the first route only opens a service's start page, `MAYBE` when only a resolver can tell (a
    Jellyfin item), `NO` when nothing routes.
- Implemented in the app:
  - `content.RailCacheHomeFeed`, from `RailCache` and its `RailUpdatedEvent` and `RailsChangedEvent`;
  - `playback.PlaybackServiceDevicePlayback`, from `PlaybackService.attempt` and `preview` and `PlaybackPlanner`.

## The adapter [designer's call]

- **Hello** lists `control.v1`, `feed.v1` and `requests.v1`. The session keeps the welcome's features.
- **`MacFeed`** (one per session), when both sides list `feed.v1`:
  - sends the snapshot right after the welcome, and after every change of the row list;
  - sends `feed.rail` when one row changes;
  - sends only while connected, and never queues.
- **Rows on the wire:**
  - `key` is `<source>.<rail>`, with characters outside `A-Z a-z 0-9 . _ -` as `-`, cut to 64. A key seen twice
    keeps its first row.
  - `title` is cut to 100, and `error` to 200.
  - `source` is the row's source.
  - At most 20 rows of 50 tiles.
- **Tiles on the wire:**
  - `source` and `item` are the item's own ids. An id the protocol refuses leaves the tile out.
  - `kind`: movie, episode, video, live (a live event), app, other (a track).
  - `title`, `subtitle`, `progress`, `startsAt` and `endsAt` as the item has them.
  - `service` is the source's display name.
  - `playableHere` and `hintKey: startPage` come from `playableHere`.
- **Artwork the Mac can load** (design §14.4: device-facing, never Home Control's proxy, which sits behind its
  login):
  - `ContentSource` gains `Optional<URI> deviceArtwork(ContentItem)`. By default it keeps an absolute `http` or
    `https` artwork and drops a relative one.
  - Jellyfin gives `<deviceServerUrl>/Items/<id>/Images/Primary` (anonymous, as the Cast and stream paths already
    use), and the backdrop beside it.
  - YouTube gives the thumbnail from its `thumbnailBaseUrl` (`https://i.ytimg.com` by default).
- **`MacRequests`** (one per session, off the session's loop, as `ArchitectureTest.sessionsRunOnTheirSessionLoop`
  requires), when both sides list `requests.v1`. It answers each request once:
  - `play`: the item from `HomeFeed`, else `notFound`. Then `DevicePlayback.play` for this Mac, with
    `fromStart` for `from: start`. Its outcome becomes `playResult`: `ok` with the route key and service, or the code
    and Home Control's English reason.
  - `preview`: `DevicePlayback.preview` becomes `previewResult`: `playable`, `route` (the route key) and `label`
    (the route's description, cut to 100).
  - `refresh`: `HomeFeed.refresh` gives `ok`, or `notFound` for a row Home Control does not have. The changed row then
    comes as `feed.rail`.
  - **Limits** (design §13): two plays at a time and ten a minute, one preview and one refresh at a time. A request
    over a limit is answered `failed` with "Too many requests from this Mac". Nothing waits.
- Commands stay ephemeral. A request on a connection that closed is dropped with it, and the Mac times out.
- Logs name a request's id and source, never an item, a title or a link.

## Tests

- **Protocol:**
  - every new fixture read and written byte for byte (`MacMessagesTest`);
  - requests reach the connection's listener and never the answer queue (`MacConnectionTest`);
  - the fake Mac (`FakeMacServer`) records `feed.*` and result messages and sends requests.
- **Fixtures:** the copy matches the Mac Media Center repository's `docs/protocol/v1/fixtures` byte for byte, now 33
  files. `welcome.json` lists four features, and `unknown-type.json` is `x.notYetDefined`.
- **Core:** the wire mapping (keys, kinds, limits, refused ids) and `playableHere`'s verdicts.
- **App:**
  - `RailCacheHomeFeed` (order, version, lookup, refresh, change events);
  - `PlaybackServiceDevicePlayback` (each outcome and code, from the start);
  - the Jellyfin and YouTube device artwork.
- **Adapter, with the fake Mac:**
  - the snapshot after the welcome, then a row and then a list change;
  - nothing without `feed.v1`;
  - play, preview and refresh answered, a play's failure codes, the limits, and nothing without `requests.v1`.
- **Architecture:** adapters depend on neither `content` nor `playback`.

## Out of scope

- `jellyfin.v1` (part 2 above).
- The `WEB_PAGES` capability and the Mac-only service links (design §14.8).
- Volume through another device (§14.6).

## Decisions made here [designer's call]

| # | Decision |
|---|---|
| M1 | Two parts: the feed and requests now, Jellyfin's messages next |
| M2 | The adapter reaches rows and playback only through the `HomeFeed` and `DevicePlayback` ports (ADR 0010) |
| M3 | A row's key is `<source>.<rail>`, made safe; a tile keeps its source's ids |
| M4 | Artwork the Mac gets is the source's device-facing URL, or none |
| M5 | Requests are answered off the session's loop, within the design's limits, and never queued |
