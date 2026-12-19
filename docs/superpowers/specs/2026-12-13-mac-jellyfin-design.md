# The Mac's Jellyfin: `jellyfin.v1` in Home Control

**Status:** design, approved by the owner on 2026-12-13; built on the local branch `feat/mac-jellyfin` from
[its plan](../plans/2026-12-13-mac-jellyfin.md), tested against fakes on both sides and, on 2026-12-14, in a run
against `mmc-sim` and a real Jellyfin 12.4 server ([what it showed](#the-run-2026-12-14)); merged on 2026-12-14 as
pull request 294 and released in v0.24.0 on 2026-12-17.
Home Control's side of the Mac Media Center design §12.1, §14.5 and §14.9 (in the
[Mac Media Center repository](https://github.com/Yukuhu/Mac-Media-Center), `docs/superpowers/specs/
2026-12-06-mac-media-center-design.md`), whose Mac side is built: `2026-12-10-jellyfin-design.md`,
`2026-12-10-jellyfin-sign-in-design.md` and `2026-12-10-jellyfin-playback-design.md` there. It is part 2 of
[the Mac's rows and requests](2026-12-10-mac-feed-and-requests-design.md). **[owner]** marks what the owner decided;
everything marked **[designer's call]** may still be changed.

## Why

A paired Mac runs jellyfin-web on the TV, signs it in with Quick Connect and takes `PlayNow` from Home Control. It
does none of that today with a real Home Control, because Home Control never tells it where Jellyfin is:

- Home Control's hello does not list `jellyfin.v1`, so the Mac's Jellyfin tile says Jellyfin is not set up;
- nobody approves the Mac's Quick Connect code, so signing in would mean typing on the TV;
- Home Control can only guess which Jellyfin app is the Mac's, from its address or its name
  (`JellyfinSessions.match`). The address fails when Jellyfin runs on the Mac itself or behind Docker, and the name
  fails because jellyfin-web calls the device "Safari". Without a session, Jellyfin tiles in the Mac's rows preview
  as "can't play here".

With this change, a Mac paired with a Home Control that is signed in to Jellyfin opens Jellyfin, signs in without
anyone typing, and plays a Jellyfin tile when OK is pressed.

## What the Mac expects (protocol v1, as the Mac Media Center repository's `docs/protocol/v1` defines it)

The four messages are used only when both the hello and the welcome list `jellyfin.v1`. The Mac's welcome always
lists it.

- Home Control → Mac: `jellyfin {serverUrl, serverId, userId}` after the welcome, and again whenever the server or
  the user changes. The Mac keeps the last server across restarts; no message makes it forget one. It ignores a
  message that breaks a field rule.
- Mac → Home Control: `jellyfinQuickConnect {id, code}`. Home Control answers once with
  `jellyfinQuickConnectResult {id, ok}`, or `{id, ok: false, reasonCode, reason}` with `notSignedIn`, `unreachable`,
  `expired`, `approvalUnsupported` or `failed`. The Mac gives up after 15 seconds.
- Mac → Home Control: `jellyfinClient {deviceId, userId}` after a Jellyfin sign-in on the Mac, and whenever it hears
  a `jellyfin` that names the server and user it is signed in as (`HomeHost.heard` there). The README says "after
  every welcome"; the Mac's code waits for the `jellyfin`, which Home Control sends after every welcome. So a Mac
  that is told no server never says who it is.
- From `requests.v1`, and it matters here: the Mac keeps a `previewResult`'s `no` for a tile until the next
  `feed.snapshot`, asks about a tile once per snapshot, and OK on a tile it holds a `no` for only says that it can't
  play (`HomeFeed.swift` and `HomeHost.play` there).
- The field rules, and the rule that neither side logs a code, are in that README. The five fixtures are already in
  `protocols/src/testFixtures/resources/fixtures/mac/v1/`, byte for byte.

## Goals

1. A Mac that lists `jellyfin.v1` learns Home Control's Jellyfin server and user, and learns of a change while it is
   connected.
2. Home Control approves the Mac's Quick Connect code with its own Jellyfin sign-in, for its own Jellyfin user, in
   both of its sign-in modes (password and API key).
3. The Mac's Jellyfin app is linked to the Mac as its session, without anyone opening Setup → Jellyfin apps.
4. A Jellyfin tile then plays on the Mac through the route `jellyfin-session`, with no change to the playback code.

## Non-goals

- Opening Jellyfin on a Mac that has no open session (the launch recipe of design §12.2 and §14.5). That is the
  next change **[owner, 2026-12-13]**; see Out of scope. (Built since, and Y11 removed:
  see [the launch recipe's design](2026-12-14-mac-jellyfin-launch-design.md).)
- Any change to the protocol, its fixtures or the Mac Media Center repository.
- Any change for other devices. A household without a Mac sees no difference.

## Anti-goals (it fails even if it technically works when…)

- a Quick Connect code reaches a log, an exception message or a `toString`;
- a Jellyfin tile still says "can't play on this TV" after the Mac's Jellyfin session has opened;
- a link moves from one device to another without a log line that names both;
- a Mac is told a server address it cannot open, and keeps it;
- the adapter depends on `sources.jellyfin`, or a package rule gets an exception;
- an approval makes the Mac wait past its 15 seconds without an answer.

## Constraints

- `ArchitectureTest`: adapters depend on no source (`adaptersDoNotDependOnSourcesOrWeb`), sources on no adapter, and
  a session's work runs on its loop or on threads of its own, never on the connection's listener
  (`sessionsRunOnTheirSessionLoop`). `core` depends on the JDK alone.
- The Jellyfin module can be switched off. Then there is no port, the hello does not list `jellyfin.v1`, and nothing
  else changes.
- Commands are ephemeral: nothing is queued for a later connection.
- The `mac` module stays off by default.
- A merged `feat:` releases Home Control. Nothing is pushed without the owner's word.

## Approaches

**How much in one change.**

| | What | Trade-off |
|---|---|---|
| A | The handshake, the approval, the link and the launch recipe in one change | Phase 2 complete in one release. A bigger review, and it changes `JellyfinRouteExecutor` and `JellyfinPlayableResolver`, which every Shield household runs. The recipe also has a question of its own: Home Control waits up to 30 s for Jellyfin to start, and the Mac gives up on a `play` after 15 s |
| **B** | **The handshake, the approval and the link now; the launch recipe next** | **Touches only the `mac` module (off by default) and adds to the Jellyfin module. Until the recipe exists, OK on a Jellyfin tile does nothing but say so while the Mac's Jellyfin session is not open: before its sign-in, and in the first seconds after the Mac starts** |

The owner picked B (2026-12-13).

The owner was told then that a Mac without an open session would be rare. The check of this document found more:
the Mac keeps a preview's `no` until the next snapshot, so a tile looked at in those first seconds, often the hero,
would stay unplayable until Home Control connected again. "Previews on a Mac that speaks `jellyfin.v1`" below is
the answer for this change **[owner, 2026-12-13, on the designer's proposal]**. The alternatives were to leave that
gap until the launch recipe, or to build the recipe in this change after all.

**How the adapter reaches Jellyfin [designer's call].**

| | What | Trade-off |
|---|---|---|
| **1** | **One port in `core`, named for Jellyfin, which `sources.jellyfin` implements; the adapter gets it through `ObjectProvider`, as it gets `HomeFeed`** | **The smallest thing that keeps the package rules. The adapter hears what became of a link, so it can log it** |
| 2 | A generic `ClientAppAccess` port and a `ClientAppAnnounced` core event, as design §14.5 sketched | Names for a family that has one member. An event is a second path beside the port, and the adapter never learns that a link was refused |
| 3 | The adapter calls `sources.jellyfin` | Forbidden by `adaptersDoNotDependOnSourcesOrWeb`, and it would tie the `mac` module to the Jellyfin module |

Picked: 1.

## What already works, and stays as it is

Found in Home Control's code, and the reason goal 4 needs no playback change:

- `JellyfinSettings.sessionLinks` already maps a Home Control device to a Jellyfin app (its `DeviceId`), set by a
  person under Setup → Jellyfin apps (`JellyfinSetupService.link`).
- `JellyfinSessions.sessionFor(device)` treats that link as authoritative.
- `JellyfinPlayableResolver` asks it for every device that does not run Android apps. The Mac declares `REMOTE_KEYS`
  and `APP_LINK`, so with a link and an open session its Jellyfin tiles resolve to `JellyfinPlayable.Session`, route
  `jellyfin-session`, and `JellyfinRouteExecutor` sends `PlayNow` to that session.

A test pins this for a device with the Mac's capabilities (see Tests). If it does not hold, the builder stops and says
so: the change would no longer be the size the owner agreed to.

## The core port [designer's call]

`core.content.JellyfinAccess` (the name is the builder's): what a paired device's own Jellyfin app may get from Home
Control. `sources.jellyfin` implements it; it is a bean only while the Jellyfin module is on.

- **`String sourceId()`**: the id of the source whose items a device's own Jellyfin app plays (`jellyfin`). No I/O.
  The adapter tells a Jellyfin tile from others by it, without naming a source of its own **[designer's call,
  2026-12-14]**.
- **`Optional<Endpoint> endpoint()`**, with `Endpoint(serverUrl, serverId, userId)`. No I/O.
  - `serverUrl` is the settings' `deviceServerUrl`, the address devices use.
  - Empty while Home Control is not signed in to Jellyfin.
  - Empty when a field would break the protocol's rule (the Mac would ignore the message), or when the address looks
    local (`JellyfinSettings.deviceAddressLooksLocal()`: loopback or a bare name such as a Docker service). The Mac
    would keep an address it cannot open, and nothing makes it forget one. The setup page already warns about such
    an address; the module logs why it tells devices nothing, at WARN, once per address.
- **`Approval approveQuickConnect(code, within)`**: `Approved`, or `Refused(why, reason)` with `NOT_SIGNED_IN`,
  `UNREACHABLE`, `EXPIRED`, `APPROVAL_UNSUPPORTED` or `FAILED` and an English reason for logs. Blocks for at most
  `within`. The caller has checked that the code is not blank.
- **`Link linkClient(deviceId, jellyfinDeviceId, userId)`**: `LINKED`, `UNCHANGED`, `ANOTHER_USER` or
  `NOT_SIGNED_IN`. The caller has checked that the ids are not blank.
- **`Subscription subscribe(Runnable)`**: hears that the endpoint may have changed (a connect or a disconnect), until
  closed. Called on the thread that made the change, as `HomeFeed.subscribe` is.

## The Jellyfin module

- **Approving** is `POST /QuickConnect/Authorize?code=<code>&userId=<Home Control's user>` with Home Control's stored
  token, through `JellyfinClient`, bounded by `within`. `userId` is always sent: an API key approves only when the
  request names the user, and a user's own token approves either way (checked on Jellyfin 12.4, design §12.1).

  | Jellyfin's answer | Result |
  |---|---|
  | 200 with `true` | approved |
  | no settings, or no stored token | `notSignedIn` |
  | no answer in time, or the server cannot be reached | `unreachable` |
  | 404 (it does not know the code) | `expired` |
  | 401 or 403 (it refuses Home Control's credential) | `approvalUnsupported` |
  | anything else: 400, 500 (a code approved before), 200 with `false`, an unreadable answer | `failed` |

- **The code is a secret, and it travels in the request's query.** `OutboundRequest.toString`, `OutboundFailure` and
  `JellyfinException` name a host, never a request's address; the builder checks that this holds on every path the
  approval can take, and a test fails if a code shows in a log line or a message.
- **Linking** [designer's call]:
  - `NOT_SIGNED_IN` without settings.
  - `ANOTHER_USER` when `userId` is not Home Control's Jellyfin user (compared without dashes or case): Home Control
    cannot control another user's session, so a link would promise what it cannot do.
  - `UNCHANGED` when the device already has this link. Nothing is written: the Mac says who it is after every
    `jellyfin` it hears.
  - `LINKED` otherwise. The app becomes this device's, as it does when a person links it under Setup → Jellyfin apps
    (`JellyfinSetupService.link`: one app, one device): the device's older link is replaced (an app installed afresh
    has a new id), and a link another device held to this app is removed. The module logs a move at INFO, naming
    both devices.
  - Why a link held elsewhere is not refused: links carry no mark of who set them, and nothing removed a link when a
    device was forgotten (until 2026-12-18; see Out of scope). A link also stays with the old device when a Mac is
    paired again under another address (a device's id is `mac-<host>`) until that device is forgotten. A refusal
    would leave such a Mac unlinked for good, with only a manual repair. Refusing would also protect little: most
    devices have no link at all and are matched by address.
  - So Home Control takes the Mac's word for which Jellyfin app is its own. See Security for what that is worth.
  - The read, the check of the user, the check of the present link and the write happen under one lock, which
    `JellyfinSetupService.link`, a connect's save, a disconnect's removal and a player choice share (and, since
    2026-12-18, a forgotten device's removal). So the user is
    judged by the settings the link goes into: a connect as another user cannot come between the check and the
    write. No call to Jellyfin is made under the lock. A connect reads the links and players again under it, so a
    link made while it asked Jellyfin is kept **[designer's call, 2026-12-14]**.
- **Changes:** `JellyfinSetupService.onChanged` already runs after a connect and a disconnect. Subscriptions can
  now be closed.

## The protocol library

- `Hello.FEATURE_JELLYFIN = "jellyfin.v1"`.
- Written: `jellyfin` and `jellyfinQuickConnectResult`, equal to the fixtures byte for byte.
- Read: `jellyfinQuickConnect` (an integer `id`, a `code` of 1 to 16 digits) and `jellyfinClient` (`deviceId` and
  `userId` of 1 to 64 of `0-9 a-f A-F -`). A frame that breaks a rule is ignored, as an unknown one is. The value
  that carries a code never prints it.
- `MacConnection.Listener` gains two callbacks with empty defaults, called like `onRequest`: never answer from
  inside them.
- `FakeMacServer` records `jellyfin` and the results, and sends the Mac's two messages.

## The adapter [designer's call]

- **Hello** lists `control.v1`, then `jellyfin.v1` when the application has a `JellyfinAccess`, then `feed.v1` and
  `requests.v1` as today (the welcome's order). It lists `jellyfin.v1` whether or not Home Control is signed in to
  Jellyfin yet: a sign-in later reaches the Mac as a change.
- **`MacJellyfin`** (one per connection, beside `MacFeed` and `MacRequests`), when both sides list `jellyfin.v1`:
  - sends `jellyfin` right after the welcome when there is an endpoint;
  - sends it again whenever the port says something changed and there is an endpoint, the same one included: a
    disconnect drops Home Control's links with its settings, and only a `jellyfin` makes the Mac say who it is
    again. The Mac takes a server it already has as no change. It sends nothing when there is no endpoint;
  - sends on a thread of its own, so the web request that changed the Jellyfin settings never waits for the Mac;
  - **approves** on a worker: one code at a time and ten a minute; one over the limit is answered `failed` with
    "Too many requests from this Mac", never queued. The port gets 10 seconds, under the Mac's 15; with no result
    in time the answer is `unreachable`. A grant gives the Mac a Jellyfin sign-in as Home Control's user, so it
    leaves a trail whatever became of the request **[designer's call, 2026-12-14]**:
    1. A verdict `Approved` from the port is always logged at INFO, with the request's id and the device's name, never
       the code. When the connection had closed, the line says so and no answer is sent.
    2. A close does not interrupt an approval under way. The port's call ends within its 10 seconds, its verdict is
       logged as in 1, and no answer is sent. The worker that waits for it stops waiting at once; the call frees its
       slot of the Mac's limit when it ends.
    3. When the wait passes without a verdict (the port overran its time), an INFO line says the request got no
       answer in time and that Jellyfin may still have approved it; the answer is `unreachable`, and the call is
       interrupted. A call whose thread had not started it by then is never made: the wait frees its slot before it
       answers, and its INFO line says that the call never started.
    4. Refusals, limit refusals, drops of links and of refused or failed approvals stay at DEBUG.
  - **links** on a worker, one `jellyfinClient` at a time and ten a minute; more are dropped. `LINKED` is logged at
    INFO; `ANOTHER_USER` at WARN, once per connection, with what to do; nothing else above DEBUG;
  - takes both limits from the session, which keeps them for as long as it runs: a new connection brings no new
    allowance, and a slot that a call of an earlier connection holds stays taken until that call ends;
  - is closed with its connection. A link on a connection that closed is dropped with it.
- Logs name a request's id and the device, never a code.
- **Previews on a Mac that speaks `jellyfin.v1`** (`MacRequests`) [owner, 2026-12-13]: a preview's
  `no` for a Jellyfin item (one of the source `JellyfinAccess.sourceId()` names) that planning alone calls `maybe` is
  answered `maybe`, without a route or a label.
  - Home Control's `no` means "not right now": no Jellyfin app is open on the Mac. On the wire a `no` lasts until the
    next snapshot, and the Mac's session opens by itself a moment after it starts, or after its sign-in.
  - With `maybe` the tile stays playable. OK asks Home Control to play; if Jellyfin is still not open, the `play`
    fails with `notPlayableHere` and the TV says so.
  - What it costs: before the Mac's sign-in, the hero no longer shows Home Control's reason under a Jellyfin tile.
  - A `yes`, a `no` for another source's tile, and every preview on a Mac without `jellyfin.v1`, stay as they are.
    The launch recipe makes the rule unnecessary, and removes it. (It is built and Y11 is removed:
    see [the launch recipe's design](2026-12-14-mac-jellyfin-launch-design.md).)

## Security (ADR 0011, new) [designer's call]

"A paired Mac signs in to Jellyfin as Home Control's user", status Proposed, as ADR 0010 is:

- A paired Mac learns Home Control's device-facing Jellyfin address, its server id and its user id.
- It may have Quick Connect codes approved, which signs the Mac's Jellyfin app in as Home Control's Jellyfin user,
  without the browser login. Home Control dials the Mac, pinned to the Mac's certificate, and presents the client key
  in its hello. So anyone who answers at the Mac's address with the Mac's certificate key can get a Jellyfin session
  with that user's rights: the Mac app, software on that Mac that can read the key, or someone who copied it. With an
  API key, that is the rights of the user Home Control names, not of the key. A holder of the client key can speak
  to the Mac as Home Control: press keys, open links, name a Jellyfin server, which the Mac keeps, and show rows of
  its own on the TV; read the Mac's name, version and `state` (power, the app in front and what is playing) and the
  Jellyfin device and user it signed in as; get and answer the codes the Mac sends, and the TV's `play`, `preview` and
  `refresh` for its own rows; and take Home Control's place on the Mac's one control connection until Home Control,
  which shows the Mac as disconnected meanwhile, dials again and takes it back. It gets nothing from Home Control.
  ADR 0011 has the table **[designer's call, 2026-12-14]**.
- So the user Home Control signs in as decides what the TV may do in Jellyfin. `docs/user/security.md` says to use
  a Jellyfin user that is not an administrator once a Mac is paired.
- Home Control takes the Mac's word for which Jellyfin app is its own. Whoever answers with the Mac's certificate key
  could name another device's app, and its own `play` would then start on that device. It gains nothing by that: it
  can have a code approved at any time, and a Jellyfin session as Home Control's user controls that user's other
  sessions through Jellyfin itself. The other device loses its link until a person links it again; one INFO line is
  the only trace. ADR 0011 says so, beside ADR 0010's "only on itself".
- Forgetting the Mac ends new approvals: Home Control no longer dials it. Pairing it again does not, as the Mac keeps
  its certificate. Since 2026-12-18 forgetting the Mac also removes its link, while the Jellyfin module is on. The
  Jellyfin sign-in the Mac already has lasts until it is removed in Jellyfin (Dashboard → Devices); Home Control does
  not remove it.

## Tests

- **Protocol:** each new message written and read against its fixture (`MacMessagesTest`); a code, an id or a user id
  that breaks its rule is ignored; the code is absent from `toString`; the two messages reach the listener and never
  the answer queue (`MacConnectionTest`).
- **Jellyfin module**, against `FakeJellyfinServer`, taught the answers above:
  - the approval's request: the path, `code`, `userId` and the token, in both sign-in modes;
  - every row of the table; the time limit;
  - no code in any log line or message, on success and on each failure;
  - the endpoint: present, absent when not signed in, absent for a local-looking address, for a port outside 1 to
    65535 and for a missing id;
  - the link's four results; that `UNCHANGED` writes nothing; that a link another device held moves, with its log
    line; that a link under a device that no longer exists does not stand in the way;
  - that a connect keeps a link made while it asked Jellyfin, and that a disconnect and a player choice wait for a
    link under way;
  - a change reaches a subscriber, and a closed subscription hears nothing.
- **Adapter**, with the fake Mac (`MacSessionJellyfinTest`):
  - the hello's features with and without the port, in the welcome's order;
  - `jellyfin` after the welcome, equal to the fixture; again on every change, for the same endpoint too; none
    without an endpoint; one after a disconnect and a new connect; nothing at all when the welcome lacks
    `jellyfin.v1`;
  - a code approved and one refused, equal to the two result fixtures; each limit, and no new allowance for a new
    connection; the answer and the INFO line when the port is slow; a port that throws with the code in its message;
  - a close during an approval: no answer, no interrupt, an INFO line for a grant and nothing above DEBUG for a
    refusal, and the slot taken until the call ends;
  - `jellyfinClient` reaching the port with this Mac's device id; a new connection; closing;
  - a preview's `no` answered `maybe` for a Jellyfin tile planning calls `maybe`, and left as it is for another
    source's tile and without `jellyfin.v1`; a `yes` unchanged.
- **Playback, unchanged code:** a device with the Mac's capabilities, a link and an open session previews and plays a
  Jellyfin item as `jellyfin-session`, and `PlayNow` goes to that session.
- **End to end** (`MacEndToEndTest`, the application with both fakes): the Mac is told the server, has a code
  approved, announces its app when it hears `jellyfin`, and a `play` of a Jellyfin tile reaches the fake Jellyfin as
  `PlayNow` for that session. The fake session's address and name differ from the Mac's, so only the link can have
  matched it.
- **Architecture:** no rule changes.

## Proof against the real pair

Fakes on both sides can agree with each other and still be wrong. Before the change is called working, one run of
this branch against the real other side:

1. the Mac Media Center repository's Jellyfin 12.4 test server (`scripts/ci/jellyfin-test-server.sh` there);
2. Home Control from this branch, with `home-control.mac.enabled=true`, signed in to that server;
3. `mmc-sim` paired with it, its home screen open in a browser, so that jellyfin-web runs.

That server listens on loopback only, and Home Control does not tell a Mac a loopback address (Y4). For the run,
Home Control's address for devices is a name with a dot that resolves to loopback (such as `jellyfin.localhost`),
which the check lets through because it reads the text alone. The script in the other repository stays as it is.

Expected: the simulator logs the server it was told; the sign-in card shows a code and signs in with nobody typing;
Setup → Jellyfin apps shows the Mac's app linked; OK on a Jellyfin tile starts playback in jellyfin-web, also on a
tile the focus rested on before the sign-in.

A real Mac is not needed for it, and not available.

### The run (2026-12-14)

Made twice, once for each way Home Control signs in to Jellyfin (a password, an API key), with the jar built from
this branch's code, `mmc-sim` built from the Mac Media Center repository's `main` (`ea0ebd5`), and Jellyfin 12.4 as
that repository's script sets it up. Both runs passed. The run was made again after each round of the review's
fixes, the last time with the main code as it is in the commit that adds this sentence, and passed each time.
What was seen, each time:

- Home Control, connected to Jellyfin in Setup with `http://jellyfin.localhost:8096` as the address for devices, told
  the simulator that server.
- The TV showed Home Control's row "Latest in library" with the server's one clip. With the focus on that tile and no
  sign-in yet, the simulator's preview was answered `maybe` (Y11).
- OK on the Apps row's Jellyfin tile started the simulator's sign-in. Home Control approved its code at Jellyfin and
  logged the approval at INFO, and the simulator signed in as Home Control's user. The code that showed on the TV was
  in neither Home Control's log nor the simulator's output.
- The simulator named its Jellyfin app. `sources.json` held the link, and Setup's list of Jellyfin apps showed that
  app linked to the Mac.
- OK on the tile the focus had rested on before the sign-in played the clip: the simulator's `playResult` was ok,
  jellyfin-web played, and Jellyfin reported the clip playing on the session Home Control had played to.

What stood in for what: `mmc-sim` signs in as the Mac app does, but runs no jellyfin-web. The player was jellyfin-web
in a Chromium page, signed in under the simulator's Jellyfin device id by the Mac app's own scripts, with its own
Quick Connect code approved by a helper, as the Mac Media Center repository's playback test does. So the run shows
Home Control's four steps against a real Jellyfin and the Mac side's real protocol and sign-in code. It shows nothing
of a real Mac: WebKit, the Mac app's surfaces and a TV are checked by hand there, and have not been.

Two things the run showed that this change leaves as they are: Home Control names a backdrop picture for every film,
so the TV's request for one answers 404 when the film has none; and the rows of the newly connected Jellyfin reached
the simulator only after a dashboard request (see Out of scope). Both were changed on 2026-12-18: a film's
backdrop is named only when Jellyfin lists one for it, with its tag (`ContentItem.backdrop`), and a newly connected
Jellyfin's rows are sent at once.

The run's script borrows the Mac Media Center repository's browser test helpers and is in neither repository.

## Out of scope

- **The launch recipe** (the next change): for a Mac without an open session, open `mmc:jellyfin`, wait for
  `currentApp = jellyfin` and the session, then `PlayNow`; with it the question of a capability such as
  `JELLYFIN_WEB`, and of Home Control's 30 s startup budget against the Mac's 15 s. (Built since:
  see [the launch recipe's design](2026-12-14-mac-jellyfin-launch-design.md).)
- Removing the Mac's Jellyfin sign-in when the Mac is forgotten. (Its link is removed since 2026-12-18: forgetting
  any device publishes `DeviceForgottenEvent`, and the Jellyfin module then removes the device's link and its player
  choice, `JellyfinSetupService.forgetDevice`.)
- Rows of a Jellyfin that is newly connected in Setup reach an already connected Mac only when the rail cache next
  reconciles (its timer, or a dashboard request). That is how `feed.v1` already behaves, and this change leaves it.
  (Changed on 2026-12-18: after a connect or a disconnect, Jellyfin's change hook has the rail cache drop its cached
  rails and list and load the rails offered now at once, `RailCache.accountChanged`, and the Mac is sent them.
  YouTube's connect hook, and a YouTube disconnect, do the same since that day. The Watch Later and playlist rails that
  signing in to the same channel again brings back are saved after the connect's hook; since 2026-12-19 a second hook
  has the rail cache list and load them at once as well, `RailCache.offeringChanged`.)
- The `WEB_PAGES` capability and the Mac-only service links (design §14.8); volume through another device (§14.6).
- The Mac Media Center repository's own documents: they said Home Control's side is missing, and its protocol
  README said `jellyfinClient` comes "after every welcome" where the Mac's code waits for a `jellyfin`. They were
  brought up to date there on 2026-12-14 (its pull request 46).

## Documents that change with it

This document; ADR 0011 and the ADR index; `docs/dev/architecture.md` (the new port); `docs/user/security.md` (what
a paired Mac can do in Jellyfin); `docs/user/devices.md` (Jellyfin on the Mac, and what the Mac's keys reach); ADR
0010 (what the Mac's keys reach); a line in [the feed design](2026-12-10-mac-feed-and-requests-design.md) pointing
here.

## Left to the builder

The port's and the classes' names; how the two listener callbacks and the read messages are shaped; whether
`MacJellyfin` shares a sender with `MacFeed`; the wording of logs and reasons; how `FakeJellyfinServer` and
`FakeMacServer` grow; where the lock sits.

## Decisions made here

| # | Decision | Whose |
|---|---|---|
| Y1 | Two changes: the handshake, the approval and the link now, the launch recipe next | owner, 2026-12-13 |
| Y2 | The adapter reaches Jellyfin through one core port that the Jellyfin module implements | designer's call |
| Y3 | The hello lists `jellyfin.v1` whenever the Jellyfin module is on, signed in or not | designer's call |
| Y4 | A local-looking or rule-breaking server address is not sent at all | designer's call |
| Y5 | `userId` is always sent with an approval; the answers map to the reason codes as in the table | designer's call |
| Y6 | A Mac's word links its app to it, as a person's link does, moving it from another device with a log line; another user's app is not linked | designer's call |
| Y7 | One approval at a time and ten a minute, per Mac across its connections; the port gets 10 s; the same limits for `jellyfinClient` | designer's call |
| Y8 | ADR 0011 records what a paired Mac may do in Jellyfin; the user guide advises a non-administrator user | designer's call |
| Y9 | The change is called working only after one run against `mmc-sim` and a real Jellyfin server | designer's call |
| Y10 | `jellyfin` is sent again on every change the port reports, the same endpoint included | designer's call |
| Y11 | On a Mac that speaks `jellyfin.v1`, a preview's `no` for a Jellyfin tile planning calls `maybe` is answered `maybe` (removed by [the launch recipe's design](2026-12-14-mac-jellyfin-launch-design.md)) | owner, 2026-12-13 |
