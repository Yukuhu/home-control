# Opening Jellyfin on the Mac: the launch recipe

**Status:** design, approved by the owner on 2026-12-14; built on the local branch `feat/mac-jellyfin-launch` from
[its plan](../plans/2026-12-14-mac-jellyfin-launch.md) on 2026-12-14, tested against fakes on both sides and, the
same day, in a run against `mmc-sim` and a real Jellyfin 12.4 server ([what it showed](#the-run-2026-12-14)). Merged
on 2026-12-17 as pull request 295 and released in v0.24.0 the same day.

The second half of [the Mac's Jellyfin](2026-12-13-mac-jellyfin-design.md), whose "Out of scope" names it, and Home
Control's side of the Mac Media Center design §12.2 ("If no session is open") and §14.5 (in the
[Mac Media Center repository](https://github.com/Yukuhu/Mac-Media-Center),
`docs/superpowers/specs/2026-12-06-mac-media-center-design.md`). **[owner]** marks what the owner decided; everything
marked **[designer's call]** may still be changed.

## Why

Since the first half, a paired Mac signs in to Jellyfin through Home Control and plays a Jellyfin tile when OK is
pressed, through its linked Jellyfin session. That works only while the session is open. It is not open:

- before the Mac's first Jellyfin sign-in;
- in the first moments after the Mac, or Home Control, starts;
- after jellyfin-web on the Mac lost its connection to the server, or someone signed out in it.

Then OK on a Jellyfin tile only says that it can't play, and nothing opens Jellyfin. Two more costs come with that:

- every preview for a Mac asks Jellyfin which apps are open, so the hero's hint waits on Jellyfin;
- the Mac keeps a preview's `no` until the next snapshot of rows, so the first half answers `maybe` instead (decision
  Y11 there), a stopgap that this change was meant to remove.

With this change Home Control opens Jellyfin on the Mac, waits for it, and then plays.

## What the Mac does (built, and read in its code at `main`, `ea0ebd5`)

The Mac side fixes the protocol; this change is Home Control's alone. The design rests on these facts:

1. **The link.** `openLink` with `mmc:jellyfin` brings the Jellyfin surface to the front and reports
   `state.currentApp = jellyfin` at once, when the Mac knows a server (the last `jellyfin` message it heard, kept
   across restarts) and has a Jellyfin tile. Otherwise nothing happens and nothing is reported.
2. **The sign-in.** If the Mac is not signed in as Home Control's user, the same link starts its sign-in: the Quick
   Connect code shows on the TV, Home Control approves it (the first half), the Mac asks Jellyfin every 2 s whether
   it was approved, signs in, sends `jellyfinClient`, and jellyfin-web loads signed in. In the run of 2026-12-14,
   2.0 s passed between Home Control's approval and the link.
3. **The display.** The link does not wake a sleeping display. The key `WAKEUP` does, and `state.power` then says
   `on`. Playback that starts in a Jellyfin surface already in front does not wake the display either (the Mac has
   changed this since; see "Out of scope").
4. **A `play` waits 15 s** for its `playResult`. The Jellyfin surface coming to the front does not end the wait.
   After 15 s the TV says "Home Control didn't answer", a later answer is ignored, and OK on a tile can be pressed
   again.
5. **After an `ok`** with the route `jellyfin-session`, the Mac waits another 15 s for playback to start, but only
   while its home screen is in front. With Jellyfin in front already, it starts no such wait.
6. **A failed `playResult`** shows a toast over whatever is in front. For the code `failed` the toast shows Home
   Control's `reason` (at most 200 characters); for `notPlayableHere`, `notFound` and `unreachable` it shows fixed
   text.
7. **Route names.** The Mac's page knows `jellyfin-session`, `app-link` and `start-page`. For `jellyfin-session` the
   hero reads "Play in Jellyfin" or "Resume in Jellyfin". For a name it does not know it shows Home Control's English
   label instead.
8. **Kept alive.** Signed in and told the server, the Mac loads Jellyfin hidden by itself, so its session normally
   opens within moments of the `jellyfin` message. The recipe is for the times it has not.
9. **Shown as it was.** When the Jellyfin page last loaded the same server, the link brings it to the front as it
   is. The Mac loads it afresh for another server, and when its web content process ended; nothing else reloads it
   (the Mac has changed this since too; see "Out of scope").

## Goals

1. OK on a Jellyfin tile plays on a Mac whose Jellyfin session is not open: Home Control opens Jellyfin there, waits
   for it, and sends `PlayNow` with the resume position.
2. On first use, a Mac that is not signed in shows its Quick Connect screen and signs in. If its session opens in
   time, the item plays; if not, the TV says why and Jellyfin stays open.
3. A preview for a Mac answers without asking Jellyfin.
4. A play started from Home Control's dashboard, for a Mac, gets the same recipe.
5. The stopgap Y11 is gone.
6. Nothing changes for Android TV, or for any device that does not declare the new capability.

## Non-goals

- Any change to the protocol, its fixtures or the Mac Media Center repository.
- A wait longer than the Mac's 15 s, or work that goes on after Home Control answered.
- Opening Jellyfin on webOS, Tizen or any other device.
- Telling a first sign-in from a slow start. Home Control sees only that no session is open yet.
- The Mac Media Center repository's own documents (see Out of scope).

## Anti-goals (it fails even if it technically works when…)

- an Android TV is sent `mmc:jellyfin`, a Mac is sent Android's `market://` link, or an existing test of Android TV's
  path has to change;
- `PlayNow` is sent after Home Control answered a failure, or twice for one press of OK;
- Home Control answers a Mac's `play` through the new route after the Mac's 15 s;
- a preview for a Mac asks Jellyfin;
- the TV shows a reason written for a Shield ("check that the app is installed, …");
- the Jellyfin module depends on an adapter, the adapter on `sources.jellyfin`, or a package rule gets an exception.

## Constraints

- `AGENTS.md`: commands are ephemeral ("a request that cannot be carried out now fails now, with a reason; nothing is
  queued"); the package rules are strict; the `mac` module stays off by default; a merged `feat:` releases.
- `sources.jellyfin` reaches a device only through `DeviceQueries` (its state and capabilities) and `DeviceCommands`
  (a key, a link), as Android TV's recipe does.
- The Mac's times are the protocol's, and Home Control does not change them.

## Approaches

**What Home Control answers, and when.** Home Control allows Android TV 30 s to start Jellyfin
(`home-control.jellyfin.startup-timeout`); the Mac gives up on a `play` after 15 s.

| | What | Trade-off |
|---|---|---|
| **A** | **Everything inside the Mac's 15 s: open Jellyfin, wait at most 12 s for its session, send `PlayNow`, answer once. When the 12 s run out, the answer is a failure with a reason. The same 12 s for a play from the dashboard** | **True to "fails now, with a reason". If a first sign-in or a cold start takes longer (a NAS that was asleep), the first press fails with a reason, and OK has to be pressed again** |
| B | Answer `ok` once Jellyfin is in front, keep waiting up to 30 s, then play | A slow sign-in still ends in playback. It breaks "nothing is queued"; the TV hears nothing if the session never comes; playback can start half a minute later, when the person has moved on |
| C | 30 s as on Android TV | The Mac says "Home Control didn't answer" at 15 s and may play anyway; a second OK could then start it twice |

The owner picked A (2026-12-14). Why 15 s is the only limit that counts here: once the link put Jellyfin in front,
the Mac's second wait does not apply (fact 5).

**Where the recipe lives.**

| | What | Trade-off |
|---|---|---|
| **1** | **In the Jellyfin module, chosen by a new capability `JELLYFIN_WEB` that only the Mac adapter declares. The resolver takes a path that asks Jellyfin nothing; the executor runs the Mac's recipe beside Android TV's** | **What the Mac design sketched (§14.5). A preview answers at once, a play from the dashboard gets the recipe, and Y11 can go. It changes `JellyfinPlayableResolver` and `JellyfinRouteExecutor`, which every Shield household runs, so the proof for Android TV matters** |
| 2 | In the Mac adapter: `MacRequests` sends the link itself and tries the play again until it works or the time is up | The executor and the resolver stay untouched. Only OK on the TV gets the recipe; a play from the dashboard still fails; previews still ask Jellyfin; Y11 stays for good |
| 3 | As 1, with the link and the app's name behind a new core port that the adapter implements | Keeps the Mac's link out of the Jellyfin module. A port for a family of one; Android TV's link and package are already written in that module |

The owner picked 1 (2026-12-14).

## What a person sees

OK on a Jellyfin tile, the Mac's home screen in front:

```
Session open (the usual case)        No session, signed in              No session, not signed in
-----------------------------        ---------------------              -------------------------
spinner on the tile                  spinner on the tile                spinner on the tile
Home Control: PlayNow, answers ok    Home Control: mmc:jellyfin         Home Control: mmc:jellyfin
spinner stays until Jellyfin plays   Jellyfin comes to the front        Jellyfin comes to the front,
Jellyfin comes to the front,         its session opens                  the Quick Connect code shows,
playing                              Home Control: PlayNow, answers ok  Home Control approves it,
                                     the item plays                     the Mac signs in, its session opens
                                                                        in time: PlayNow, the item plays
                                                                        not in time: a toast says why;
                                                                        Jellyfin stays open; Home, then OK
                                                                        again plays
```

The first column is the first half's behaviour and does not change.

## The capability [designer's call]

`Capability.JELLYFIN_WEB` in `core`: the device runs Jellyfin's web client as an app of its own. The link
`mmc:jellyfin` opens it, `currentApp` reports it as `jellyfin`, and it signs in as Home Control's Jellyfin user.

- Only `MacAdapter` declares it, always, beside `REMOTE_KEYS` and `APP_LINK`, as `AndroidTvAdapter` declares
  `ANDROID_APPS`. It is not tied to what the current connection agreed: a Mac's welcome always lists `jellyfin.v1`,
  and a Mac that cannot open the link ends in the recipe's failure, with its reason.
- With the `mac` module off, no adapter declares it and nothing changes.
- On a device that also has all of Android TV's three (`ANDROID_APPS`, `APP_LINK`, `REMOTE_KEYS`), Android TV's path
  wins, in the resolver and so everywhere after it.

## The resolver

`JellyfinPlayableResolver`, after its two checks that stay as they are ("Jellyfin is not connected", "this item is from
a different Jellyfin server"):

- Android TV's three capabilities: as today.
- **New.** Otherwise, `JELLYFIN_WEB` with `APP_LINK` and `REMOTE_KEYS`, while Home Control has a Jellyfin address it
  tells devices: the item resolves to a new reference, `JellyfinPlayable.Web(itemId, startPositionTicks)`, with the
  live capability `JELLYFIN_CLIENT`. No request goes to Jellyfin. Receiver references follow as they do after Android
  TV's (they matter only for a device merged with a Cast device or a renderer).
- Otherwise: the lookup of the open session, as today.

"Has an address it tells devices" is the rule that already decides whether a Mac is sent `jellyfin`
(`JellyfinDeviceAccess.endpoint()`: signed in, the address for devices not local-looking, no field breaking the
protocol's rule). Without one the Mac was told no server by this Home Control and the link would open nothing, so the
resolver stays with today's lookup: an open session still plays, and a preview without one says `no`
**[designer's call]**. Setup already warns about such an address. With Y11 gone, that `no` now reaches the Mac as it
is, and the Mac keeps it until its rows are sent again (the first half answered `maybe`). That is right: Home Control
cannot open Jellyfin on that Mac.

## The route [designer's call]

`JellyfinSessionStrategy` turns `JellyfinPlayable.Web` into `JellyfinRoute.Web(itemId, startPositionTicks)`:

- its key is **`jellyfin-session`**, the key of `JellyfinRoute.Session`;
- its description is "Play in Jellyfin (opens it on the TV if needed)" (the wording is the builder's).

Why the same key: without asking Jellyfin, a preview cannot know whether the session is open, so a Mac gets one route
for both cases, and its name is what the Mac hears in `previewResult` and `playResult`. The Mac knows only
`jellyfin-session` for Jellyfin (fact 7), and its wait for playback to start hangs on that name (fact 5). Any other
key would put Home Control's English label on the TV and switch that wait off. Both routes belong to
`JellyfinRouteExecutor`, which tells them apart by their type. A device never gets both: the resolver gives either the
open session or `Web`.

`DevicePlayback.playableHere`, the planning-only verdict in the rows, stays `maybe` for a Jellyfin tile, as for every
source's own reference. The Mac therefore still sends a `preview` when the hero rests on one; it is now answered `yes`
with `jellyfin-session`, at once.

## The executor

`JellyfinRouteExecutor`, for `JellyfinRoute.Web`:

1. **The time.** At most 12 s to have a session, or `home-control.jellyfin.startup-timeout` if that is shorter. The
   12 s are a constant, not a setting: the limit is the Mac's, and a longer value would break it
   **[designer's call]**. At the start of every play for a Mac, one INFO line names the device and this time (see
   "As built").
2. **Is the session open?** One question to Jellyfin (`JellyfinSessions.sessionFor`, the lookup the resolver made
   until now). After it, the executor checks for an interrupt and for the time being up (see "As built"). If the
   session is open and the time is not up: `PlayNow` at once. No key, no link, no look at the device's state. This
   is the first half's path, and the Mac brings Jellyfin to the front itself when playback starts.
   If Jellyfin refuses the question or cannot be reached, the play ends there with that reason and the Mac is sent
   nothing: without Jellyfin, Home Control can neither find a session nor play to one, and the page on the Mac could
   not load either **[designer's call]**. A question Jellyfin leaves unanswered is cut off by the time of step 1, as
   every such question in the loop already is.
3. **If not, the recipe.** Android TV's loop, with the Mac's link and app:
   - a Mac that must be paired again fails at once;
   - while the Mac is not connected, wait; once it connects again after a lost connection, what was sent before
     counts as unconfirmed, so the link goes once more (see "As built");
   - while its display is off, send `WAKEUP`, again every 2 s (fact 3);
   - a `WAKEUP` or link still being sent when the time runs out is given up (see "As built");
   - send `mmc:jellyfin`: once in any case (and once more after each lost connection), also when Jellyfin is
     already in front, because the link is what starts the Mac's sign-in (fact 2); then again every 2 s while
     `currentApp` is not `jellyfin` **[designer's call]**;
   - with `currentApp = jellyfin`, ask Jellyfin for the session every 250 ms. A question Jellyfin refuses ends the
     play, as it does on Android TV: the loop's handling is shared, not changed.
4. **`PlayNow`, once,** with the resume position, to the session found. A session found after the time is up is not
   played to, as today.
5. **`PlayNow` is bounded too [designer's call].** It gets what is left of 2 s more than the time of step 1 (so at
   least 2 s, and 14 s after the start at the latest), where other devices' `PlayNow` may take Jellyfin's request
   timeout of 15 s. So the whole of steps 2 to 4 ends inside the Mac's 15 s. If Jellyfin does not answer `PlayNow` in
   that time, the answer is a failure, though Jellyfin may still start the item.

The 15 s hold for this route, on a device that is a Mac alone. Where the resolver falls back to today's lookup (no
address for devices), the Mac is played to as in the first half, with that path's limits: its questions to Jellyfin
and its `PlayNow` may each take Jellyfin's request timeout. That path is the one webOS, Tizen and browser sessions
run, and it is not touched **[designer's call]**.

The retry interval (2 s) and the step between looks (250 ms) are Android TV's.

**How the loop is shared.** `prepare` today holds Android TV's link, package, time and wordings as constants. It takes
them as one value instead; Android TV's value holds exactly today's constants, the Mac's holds its own. Android TV's
two routes (`App`, and `Session` on a device that runs Android apps) pass Android TV's value; nothing else in their
path changes. As built, the value is the package-private enum `JellyfinStartup` (`ANDROID_TV`, `MAC`).

**When the time runs out.** The wordings are the builder's, under two rules: written for a Mac, and short enough for
the TV's 200 characters. `<name>` is Home Control's name for the Mac.

| What was missing | Exception, and the Mac's code | Reason, for example |
|---|---|---|
| The Mac never connected | `DeviceOfflineException`, `unreachable` | "<name> did not connect; check that it is switched on and paired" |
| The Mac connected, then lost its connection | `DeviceOfflineException`, `unreachable` | "<name> lost its connection to Home Control" |
| The Mac must be paired again | `DeviceOfflineException`, `unreachable` | as today: "<name> must be paired again before Jellyfin can start" |
| The display did not wake | `ActionFailedException`, `failed` | "<name> did not wake up in time" |
| Jellyfin did not come to the front | `ActionFailedException`, `failed` | "Jellyfin did not open on <name>" |
| Jellyfin is in front, without a session | `ActionFailedException`, `failed` | "Jellyfin on <name> was not ready in time. If it is still signing in or loading, try again in a moment." |
| Jellyfin refused a question about the session, or could not be reached | `ActionFailedException`, `failed` | as today: "Jellyfin could not start playback on <name> (…)", at once |
| Jellyfin left the first question unanswered | `ActionFailedException`, `failed` | "Jellyfin did not answer in time" |
| `PlayNow` refused, or not answered in time | `ActionFailedException`, `failed` | as today: "Jellyfin could not start playback on <name> (…)" |

The TV shows the reason only for `failed` (fact 6); `unreachable` reaches a dashboard, since a Mac that is not
connected sends no `play`.

The Mac's rows are checked in this order: never connected; lost its connection; display off; the stage. Android TV's
order of checks is unchanged.

**Logs.** As Android TV's recipe: INFO at the start, on each change of the Mac's state and for each key and link sent,
WARN with the stage when the loop itself finds the time up. A question to Jellyfin that the time cuts off logs no
WARN, the first one included (see "As built"). The link is a constant and carries no secret.

## The Mac adapter

- `MacAdapter` declares `JELLYFIN_WEB`.
- `MacRequests` loses Y11: a preview's answer goes to the Mac as it is. Its constructor parameter and its Javadoc
  paragraph go, and so does `JellyfinAccess.sourceId()`, which only Y11 used (the port, `JellyfinDeviceAccess`, the
  fake, their tests).
- Its limits stay: two plays at a time, ten a minute.

## Security

Nothing new is given to a Mac. A paired Mac could already ask Home Control to play on itself (ADR 0010); a `play` now
also makes Home Control send that same Mac `WAKEUP` and `mmc:jellyfin`, and, while Jellyfin is in front there without
a session, ask Jellyfin for its sessions about four times a second for up to 12 s. The limits on a Mac's plays that
already exist (two at a time, ten a minute) bound that. A preview for a Mac, on the other hand, now costs Jellyfin
nothing while Home Control has an address it tells devices; without one, it asks Jellyfin as before. No new ADR: a
capability and a recipe are not hard to reverse. ADR 0011's line that calls this a later change is brought up to date.

## Android TV and other devices do not change: the proof

- **By construction.** Every new branch is reached only through `JELLYFIN_WEB` (the resolver) or a `Web` reference or
  route (the strategy, the executor). Android TV's three capabilities are tested first. The shared loop reads its
  link, package, time and wordings from a value that, for Android TV, equals today's constants.
- **The existing tests stay as they are.** `JellyfinRouteExecutorTest` (25 tests: wake, launch, the retries, each
  time-out and its wording), `JellyfinPlayableResolverTest` (18, every kind of device),
  `JellyfinSessionStrategyTest` and `JellyfinVlcExecutorTest` get additions only. The report to the owner shows
  `git diff --numstat` for these four files against `origin/main` at `4daa9662`, the commit this branch starts from:
  no line removed. One of the resolver's tests already pins a device with keys and links but without the new
  capability (`aMacPlaysThroughItsLinkedSessionWhateverItsAddressOrName`): it keeps asking Jellyfin, as webOS and
  Tizen devices do.
- **Tests that take every capability** (`JellyfinPlayableTest`, `JellyfinSessionStrategyTest`, through
  `EnumSet.allOf`) now include the new one and must pass unchanged.
- **New tests on the boundary:** a device with Android TV's three capabilities and `JELLYFIN_WEB` resolves as an
  Android TV; Android TV's routes send only the `market://` link; a `Web` route never sends it.
- **The whole build** (about 4,700 tests) is green, and was green on the untouched branch before the first change.

## Tests

- **Core and adapter:** the Mac declares the three capabilities (`MacAdapterTest`); a preview's `no`, `maybe` and
  `yes` reach the Mac as they are, on a Mac with and without `jellyfin.v1` (`MacSessionJellyfinTest`, replacing Y11's
  test).
- **Resolver** (against `FakeJellyfinServer`):
  - a Mac resolves to `Web` with the resume position and `JELLYFIN_CLIENT`, and the fake saw no request at all;
  - the same whether or not a session is open;
  - without an address for devices (a local-looking one), today's lookup: a linked open session, and the note without
    one;
  - not connected, and another server's item, as today;
  - Android TV's capabilities win.
- **Strategy:** `Web` gives `JellyfinRoute.Web`; its key is `jellyfin-session`; a planner with the Mac's capabilities
  routes it first.
- **Executor** (mocks, as its tests are today):
  - an open session: `PlayNow`, no command, no state read;
  - no session: the link, then `PlayNow` to the session that appears, never to an older one;
  - a sleeping display: `WAKEUP` before the link;
  - Jellyfin already in front without a session: the link still goes once;
  - the link sent again after the retry interval while Jellyfin is not in front;
  - a Mac that connects during the wait;
  - each row of the table above, with its exception; a first question Jellyfin refuses sends the Mac nothing;
  - nothing is played after the time is up, or after an interrupt;
  - the time is the smaller of 12 s and the startup timeout; `PlayNow` gets the bounded time;
  - the Mac never gets the `market://` link.
- **Playback** (`PlaybackServiceDevicePlayback` with the real resolver and strategy): a Mac's preview is `yes` with
  `jellyfin-session` and makes no request to Jellyfin.
- **End to end** (`MacEndToEndTest`, the application with the fake Mac and the fake Jellyfin): a paired, linked Mac
  whose Jellyfin lists no session. A `preview` is answered `yes`, `jellyfin-session`. A `play` makes the fake Mac
  receive `openLink` with `mmc:jellyfin`; the test then has the Mac report `currentApp = jellyfin` and Jellyfin list
  the session; `PlayNow` with the item and its resume position reaches the fake Jellyfin for that session, and the
  `playResult` is `ok` with `jellyfin-session`. The state message is sent raw: the protocol's fixtures are copies of
  the Mac repository's and get no new file.
- **Architecture:** no rule changes.

## Proof against the real pair

As in the first half: one run of this branch's jar against `mmc-sim` (the Mac Media Center repository's `main`) and
a real Jellyfin 12.4 server, with the same stand-in: `mmc-sim` signs in as the Mac app does but runs no jellyfin-web,
so a Chromium page signed in under the simulator's Jellyfin device id is the player. For this run the page is opened
when the simulator reports Jellyfin in front, as the Mac would load it. This change's builder makes the run, with the
first half's script and Jellyfin test server, which exist and are kept outside both repositories; the script gains
the steps below.

Expected:

1. Before any sign-in, the preview for a Jellyfin tile is `yes` with `jellyfin-session` (it was `maybe`).
2. **First use.** OK on a Jellyfin tile, with the Mac not signed in: the simulator gets `mmc:jellyfin`, reports
   Jellyfin in front and starts its sign-in; Home Control approves the code; the simulator signs in and is linked.
   Home Control answers inside 15 s: `ok` if the player's session opened in time, else `failed` with the Mac's
   reason. The run reports which, and how long it took; either is a pass.
3. **Signed in, no session.** Back on the home screen with the player page closed, OK on the tile: the simulator gets
   `mmc:jellyfin` and reports Jellyfin in front, the page opens, Home Control sends `PlayNow`, the `playResult` is
   `ok`, and jellyfin-web plays the clip from the session Home Control played to.
4. **Session open.** OK once more from the home screen: no `mmc:jellyfin` this time, and the clip plays.

What it shows nothing of, as before: a real Mac's WebKit, its surfaces and a TV.

### The run (2026-12-14)

Made twice, once for each way Home Control signs in to Jellyfin (a password, an API key), with the jar built from
this branch's main code as it is in the commit that adds this section, `mmc-sim` built from the Mac Media Center
repository at `ea0ebd5`, and Jellyfin 12.4 as that repository's script sets it up. That repository's `main` has since
gained navigation for web pages and its documents; nothing the simulator runs for Jellyfin or for a `play` changed.
Both runs passed. The same run had passed before the review's last fixes, which changed documents and tests only.
What was seen, each time:

1. **The preview.** With the focus on a Jellyfin tile and no sign-in yet, the simulator's preview was answered `yes`
   with `jellyfin-session`. The first half's run saw `maybe` here.
2. **First use.** OK on that tile, the simulator not signed in: `mmc:jellyfin` reached it 0.1 s after the press. It
   reported Jellyfin in front and started its sign-in; Home Control approved the code; 2.9 s after the press the
   simulator was signed in, and it was linked. The player page was opened then, and Home Control answered `ok`
   3.3 to 3.5 s after the press. The clip played.
3. **Signed in, no session.** With the player page left, so that Jellyfin listed no controllable session, and the home
   screen in front again, OK on the tile: `mmc:jellyfin` after 0.1 s, the page opened, `ok` 0.6 s after the press.
   jellyfin-web played the clip, and Jellyfin reported it playing on the session Home Control had played to.
4. **Session open.** OK once more from the home screen: `ok` after 0.1 s, no `mmc:jellyfin`, and the clip played.

Home Control's log held, for each play, the Mac's line with its 12 s, and for the two plays that opened Jellyfin the
link sent once, Jellyfin in front and the session found. The Mac adapter logged nothing at WARN or ERROR.

What stood in for what, as in the first half: `mmc-sim` signs in as the Mac app does but runs no jellyfin-web. The
player was jellyfin-web in a Chromium page, signed in under the simulator's Jellyfin device id, which the run opened
when the simulator reported its sign-in (first use) or Jellyfin in front. So the times are this machine's and the
stand-in's. A real Mac loads jellyfin-web in WebKit and will be slower; whether a first sign-in there fits into the
12 s is not shown. The wait running out was not seen either, because the session always opened in time: the
executor's tests cover it.

The run's script borrows the Mac Media Center repository's browser test helpers and is in neither repository.

## Out of scope, and left as it is

- **The Mac Media Center repository's documents.** From 2026-12-14 its `main` said that Home Control signs the Mac in
  and plays to it, and that the launch recipe was "still to come". They were brought up to date there on 2026-12-17
  (its pull request 52), with the three points below that this change leaves.
- **A Jellyfin page that is loaded but dead** (found while planning, 2026-12-14). A page that failed to load, for
  example because the server was down when the Mac loaded it, or whose jellyfin-web lost its connection and does not
  find it again by itself, is brought to the front as it is (fact 9). No session opens, Home Control answers that
  Jellyfin was not ready in time, and going back to the home screen and pressing OK on the tile again does not help
  until the page is loaded afresh. So of the three cases under "Why", the third is covered only where jellyfin-web
  reconnects by itself. Loading the page afresh when `mmc:jellyfin` arrives and it has no session is the Mac's to
  add; it is noted for that repository. Built there since, in its
  `docs/superpowers/specs/2026-12-14-jellyfin-wake-and-reload-design.md`: a Mac Media Center with that change asks the
  server whether its page has a session, and loads the page afresh when it has none. Nothing changes here: the link
  asks for it.
- **A display that sleeps while Jellyfin is in front.** With the session open, Home Control sends `PlayNow` and no
  key, and the Mac does not wake its display for playback in a surface already in front (fact 3). That is the Mac's
  to change; it is noted for that repository. A play from the dashboard in that state is answered as played while the
  screen stays dark. Built there since, in the same design: a Mac Media Center with that change turns its screen on
  when playback starts in Jellyfin, and pauses what plays when its screen turns off. So Home Control sends no
  `WAKEUP` for an open session, which was the open choice here. With an older Mac Media Center the screen still stays
  dark.
- **Before its first sign-in a Mac has no link** (changed on 2026-12-17, after this design was built). The first
  half's lookup falls back to matching by address and then by name (`JellyfinSessions.match`), so another Jellyfin
  client on that Mac that Home Control's user can control (a browser tab or Jellyfin Media Player, signed in as that
  user) counted as its open session: `PlayNow` went there, and `mmc:jellyfin` was not sent. On this route only the
  session the Mac linked counts now (`JellyfinSessions.linkedSessionFor`, chosen by
  `JellyfinStartup.countsOnlyItsLinkedSession()`), for the first question and in the loop alike: without a link the
  Mac has no open session, so the link goes and starts its sign-in. Jellyfin is still asked, so one that refuses
  fails the play as before. The lookup where the resolver has no address for devices, and Android TV's, are
  unchanged.
- **Two plays at once for one Mac** (two taps on a dashboard) run two recipes, as two plays for an Android TV do
  today. The Mac itself sends one `play` at a time.
- Removing a Mac's Jellyfin sign-in when it is forgotten (out of scope in the first half too). Its link is removed
  since 2026-12-18 (see the first half's Out of scope).

## Documents that change with it

This document; [the first half's design](2026-12-13-mac-jellyfin-design.md) (a line on Y11 and on "Out of scope"
pointing here); ADR 0011 (its "later change" line); `docs/user/devices.md` ("Jellyfin on the Mac": Home Control now
opens Jellyfin, and what happens when it is not ready in time); `docs/user/sources.md` (the Mac beside the Shield in
"how a Jellyfin item plays", with its 12 s); `docs/dev/architecture.md` if it lists the capabilities or the port's
methods.

## Left to the builder

Names of the reference, the route and the recipe value; how `prepare` takes its recipe; how the resolver learns that
there is an address for devices (through `JellyfinDeviceAccess` or a rule the two share); the wordings; how
`JellyfinSessions.playNow` takes its time limit; how the tests grow.

## As built

The build differs from the wording above in seven places.

1. **A second check before playing to an open session.** After the first question to Jellyfin, the executor checks
   again for an interrupt and for the time being up, so an open session is never played to late or for a request that
   was abandoned. A first question that uses up the whole time ends with "Jellyfin did not answer in time".
2. **The link goes once more after a lost connection.** The loop already treats what it sent before a lost
   connection as unconfirmed. So after the Mac connects again, `mmc:jellyfin` is sent once more, even if Jellyfin is
   already in front (decision L7).
3. **A lost connection is named as such.** A Mac that connected and then lost its connection reports its display as
   off. So for a Mac the executor looks at the connection before the display, and answers `DeviceOfflineException`
   (the Mac's code `unreachable`) with "<name> lost its connection to Home Control". Android TV's order of checks is
   unchanged.
4. **The Mac's own log line.** At the start of every play for a Mac, one INFO line names the device and its time:
   "Playing in Jellyfin on <device id> (opening it if needed; at most <n>s for its session)". Android TV's line
   "Preparing Jellyfin on … (startup timeout …s)" is unchanged.
5. **How the loop is shared.** The values are the package-private enum `JellyfinStartup` (`ANDROID_TV`, `MAC`). The
   rule for "has an address it tells devices" is `JellyfinDeviceAccess.tellsDevices(JellyfinSettings)`. The
   resolver uses it; it asks the settings alone, with no I/O and no log line, where `endpoint()` also warns.
6. **No WARN for a question the time cuts off.** A first question to Jellyfin that runs out of time is not logged at
   WARN: the play's failure, "Jellyfin did not answer in time", carries the reason to whoever asked. A lookup that
   runs out inside Android TV's loop is not logged at WARN today either, and the Mac's lookups in the loop are the
   same. So the WARN that "Logs" names comes from the loop's own time-out alone, when the loop itself finds the time
   up.
7. **A `WAKEUP` or link still being sent at the time is given up (decision L15).** Sending to the Mac can be held
   up: a connection that stalls gives a send the Mac's connect timeout (3 s by default) before it counts as lost, and
   a send waits its turn behind the rows and answers on their way to the Mac. A link sent at 11 s could then hold
   the play until after the Mac's 15 s. So for a Mac each `WAKEUP` and link is sent on a thread of its own, and the
   loop waits for it only until the time runs out. Then it gives the send up, interrupts its thread, logs one INFO
   line, and fails at the stage it was at, as when the loop finds the time up ("Jellyfin did not open on <name>", or
   "<name> did not wake up in time"). A send given up before its turn sends nothing: `TextWebSocket` sends no frame
   for an interrupted thread and fails as it already did for one interrupted while sending. A frame already handed
   to the connection may still reach the Mac. The JDK takes one send at a time, so the next sender, such as the
   play's answer or a row, first waits for that frame until its own timeout; a second send at once would fail and
   lose a healthy connection. On a connection that has stalled, that next send is what finds the frame stuck and the
   connection lost, at the latest the Mac's next liveness ping, where the given-up sender used to find it itself.
   Android TV's commands are still sent on the caller's thread and waited for, as before.
   `JellyfinStartup.cutsCommandsOffAtTheTime()` tells the two apart.

## Decisions made here

| # | Decision | Whose |
|---|---|---|
| L1 | Everything inside the Mac's 15 s: at most 12 s for a session, one answer, a failure with a reason when the time runs out; the same for a play from the dashboard | owner, 2026-12-14 |
| L2 | The recipe lives in the Jellyfin module, chosen by a capability `JELLYFIN_WEB` that only the Mac adapter declares | owner, 2026-12-14 |
| L3 | The capability is declared always; Android TV's capabilities win on a device that has both | designer's call |
| L4 | The no-ask path is offered only while Home Control has a Jellyfin address it tells devices; otherwise today's lookup | designer's call |
| L5 | The new route's key is `jellyfin-session` | designer's call |
| L6 | An open session is played to at once, without a key or a link; the recipe runs only without one | designer's call |
| L7 | The recipe is Android TV's loop with the Mac's values: `WAKEUP` while the display is off, `mmc:jellyfin` once in any case (and once more after each lost connection) and again while Jellyfin is not in front | designer's call |
| L8 | The 12 s are a constant, capped by `startup-timeout`; `PlayNow` for this route is bounded so that the whole ends 14 s after the start | designer's call |
| L9 | Reasons are written for a Mac and fit the TV's 200 characters; the codes follow from today's exceptions | designer's call |
| L10 | Y11 goes, and `JellyfinAccess.sourceId()` with it | designer's call |
| L11 | The existing tests of the executor, the resolver, the strategy and the VLC executor get additions only | designer's call |
| L12 | The change is called working only after one run against `mmc-sim` and a real Jellyfin server | designer's call |
| L13 | A question about the session that Jellyfin refuses, or cannot be reached for, ends the play at once; the Mac is sent nothing | designer's call |
| L14 | The 15 s hold for the new route on a device that is a Mac alone; the fallback to today's lookup keeps that path's limits | designer's call |
| L15 | A Mac's `WAKEUP` or link still being sent when the time runs out is given up, and one not yet handed to the connection is never sent; Android TV's commands are waited for as before | designer's call, after review |
