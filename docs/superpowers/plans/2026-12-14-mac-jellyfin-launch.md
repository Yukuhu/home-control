# The Mac's Jellyfin Launch Recipe Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** When a paired Mac has no open Jellyfin session, Home Control opens Jellyfin on it, waits for the session and
then plays, all inside the Mac's 15 s; a preview for a Mac no longer asks Jellyfin; the stopgap Y11 goes.

**Architecture:** A new capability `JELLYFIN_WEB`, declared by the Mac adapter alone, sends the Jellyfin resolver down
a path that asks Jellyfin nothing and yields a new reference and route (`Web`, key `jellyfin-session`).
`JellyfinRouteExecutor` plays an open session at once and otherwise runs Android TV's startup loop with the Mac's link
and app. The loop's link, app and wordings move into a value (`JellyfinStartup`), whose Android TV entry holds exactly
today's constants.

**Tech Stack:** Java 25, Spring Boot 4.1.2, JUnit 5, AssertJ, Mockito, Awaitility; `FakeJellyfinServer`,
`FakeMacServer`.

**Spec:** `docs/superpowers/specs/2026-12-14-mac-jellyfin-launch-design.md` (decisions L1 to L14). Read it first.

## Global Constraints

- Read `AGENTS.md`. Work only in this worktree, on the branch `feat/mac-jellyfin-launch`. Never push, open a pull
  request or merge.
- Run Gradle with the local JDK, pinned: `taskset -c 8-15,24-31 ./gradlew --no-daemon -q <task>`
  (`scripts/gradle.sh` needs a container runtime this machine's shell lacks). One class:
  `… test --tests 'dev.andre.homecontrol.sources.jellyfin.JellyfinRouteExecutorTest'`; the core module:
  `… :core:test`.
- Commits follow Conventional Commits (`feat:`, `test:`, `docs:`, `refactor:`), no `fix:`: the code has not shipped.
  Stage only the files you changed (`git add <paths>`, never `-A`).
- No folder of this machine in a committed file.
- **Additions only** in `JellyfinRouteExecutorTest`, `JellyfinPlayableResolverTest`, `JellyfinSessionStrategyTest` and
  `JellyfinVlcExecutorTest`: no existing line of these four changes or goes (L11). `git diff --numstat 4daa9662 --`
  for each must show `0` removed.
- Android TV's link, package, times, log lines and wordings stay byte for byte. An Android TV is never sent
  `mmc:jellyfin`; a Mac is never sent `market://launch?id=org.jellyfin.androidtv`.
- No package rule changes (`ArchitectureTest`). `sources.jellyfin` reaches a device only through `DeviceQueries` and
  `DeviceCommands`; the adapter never names `sources.jellyfin`.
- The protocol's fixtures under `protocols/src/testFixtures/resources/fixtures/mac/v1/` are copies of the Mac
  repository's: no file is added or changed there.
- Exact values from the spec: link `mmc:jellyfin`; app `jellyfin`; route key `jellyfin-session`; 12 s for a session,
  capped by `home-control.jellyfin.startup-timeout`; 2 s more for `PlayNow`; retry 2 s and step 250 ms as today.

## Review Focus

1. **A play from the start.** A Mac's `play` with `from: start` must send `PlayNow` without a start position: the
   `Web` reference carries 0 ticks (task 4) and the bounded `playNow` leaves the parameter out for 0 (task 3).
2. **A session that shows up late.** A session Jellyfin lists only after the time is up is never played to (task 3).
3. **The connection drops in the middle.** A Mac whose connection is lost as the link is sent is waited for and sent
   the link again, and nothing plays to a session found after the time (task 3).
4. **The request is abandoned.** `MacRequests` interrupts its workers when the connection closes; an interrupted
   recipe sends no `PlayNow` (task 3).
5. **A Mac merged with a Cast device.** It gets `Web` first and the receiver message as the retry, as an Android TV
   merged with one does (task 4).

---

### Task 1: The capability, the reference, the route and the strategy

**Files:**
- Modify: `core/src/main/java/dev/andre/homecontrol/core/Capability.java`
- Modify: `src/main/java/dev/andre/homecontrol/sources/jellyfin/JellyfinPlayable.java`, `JellyfinRoute.java`,
  `JellyfinSessionStrategy.java`
- Test: `src/test/java/dev/andre/homecontrol/sources/jellyfin/JellyfinSessionStrategyTest.java`,
  `JellyfinPlayableTest.java`; `src/test/java/dev/andre/homecontrol/playback/RouteKeyTest.java`

**Interfaces:**
- Produces: `Capability.JELLYFIN_WEB` (added last in the enum); `JellyfinPlayable.Web(String itemId, long
  startPositionTicks)`; `JellyfinRoute.Web(String itemId, long startPositionTicks)` with `key()` `"jellyfin-session"`.

- [ ] **Step 1: Write the failing tests**

In `JellyfinSessionStrategyTest` (new constant and tests; nothing existing changes):

```java
private static final JellyfinPlayable.Web OPEN_WEB = new JellyfinPlayable.Web("item-1", 600L);

@Test
void aWebReferenceRoutesUnderTheSessionKey() {
    Route route = planner.plan(item(LINK, OPEN_WEB), EnumSet.of(Capability.JELLYFIN_CLIENT, Capability.JELLYFIN_WEB,
            Capability.APP_LINK, Capability.REMOTE_KEYS)).first();

    assertThat(route).isEqualTo(new JellyfinRoute.Web("item-1", 600L));
    assertThat(route.key()).isEqualTo("jellyfin-session");
    assertThat(route.describe()).isEqualTo("Play in Jellyfin (opens it on the TV if needed)");
}

@Test
void aWebReferenceWithoutTheLiveCapabilityDoesNotRoute() {
    assertThat(planner.plan(item(OPEN_WEB), EnumSet.of(Capability.APP_LINK, Capability.JELLYFIN_WEB)).first())
            .isEqualTo(new Route.Unroutable("Jellyfin cannot be opened on this device"));
}

@Test
void anOpenAppComesBeforeAWebReferenceAndThatBeforeStartingTheApp() {
    EnumSet<Capability> live = EnumSet.of(Capability.JELLYFIN_CLIENT);
    assertThat(planner.plan(item(OPEN_WEB, OPEN_APP), live).first()).isInstanceOf(JellyfinRoute.Session.class);
    assertThat(planner.plan(item(START_APP, OPEN_WEB), live).first()).isEqualTo(new JellyfinRoute.Web("item-1", 600L));
}
```

In `JellyfinPlayableTest` (a new test):

```java
@Test
void aWebReferenceNamesItsKindAndWhatIsMissing() {
    assertThat(new JellyfinPlayable.Web("item-1", 0).kindLabel()).isEqualTo("Jellyfin");
    assertThat(unroutableReason(new JellyfinPlayable.Web("item-1", 0), EnumSet.allOf(Capability.class)))
            .isEqualTo("Jellyfin cannot be opened on this device");
}
```

In `RouteKeyTest.keys()`: add `keys.put(new JellyfinRoute.Web("item-1", 600L), "jellyfin-session");` after the
`Session` entry, and in `everyOtherRouteIsConfirmedByTheDevice` the size becomes `10`.

- [ ] **Step 2: Run them; expect compilation to fail** (`JELLYFIN_WEB`, `JellyfinPlayable.Web`, `JellyfinRoute.Web`
  do not exist).

- [ ] **Step 3: Implement**

- `Capability.JELLYFIN_WEB`, last, with this Javadoc: "Runs Jellyfin's web client as an app of its own (Mac Media
  Center): the link {@code mmc:jellyfin} opens it, it is reported as the current app {@code jellyfin}, and it signs in
  as Home Control's Jellyfin user."
- `JellyfinPlayable.Web`: `kindLabel()` `"Jellyfin"`, `unroutableReason()` `"Jellyfin cannot be opened on this
  device"`. Javadoc: a device that opens Jellyfin's web client itself; whether its session is open is found out only
  when Play is pressed.
- `JellyfinRoute.Web`: `key()` `"jellyfin-session"` (the Mac knows only this name for Jellyfin, spec "The route");
  `describe()` `"Play in Jellyfin (opens it on the TV if needed)"`. Update the interface's Javadoc: two routes share
  the key, and the executor tells them by type.
- `JellyfinSessionStrategy.route`: after the VLC rule, the open session first, then `Web`, then `App`.

- [ ] **Step 4: Run** `:core:test`, the three test classes above and `JellyfinVlcExecutorTest`; expect PASS.

- [ ] **Step 5: Commit**

```bash
git add core/src/main/java/dev/andre/homecontrol/core/Capability.java \
  src/main/java/dev/andre/homecontrol/sources/jellyfin/JellyfinPlayable.java \
  src/main/java/dev/andre/homecontrol/sources/jellyfin/JellyfinRoute.java \
  src/main/java/dev/andre/homecontrol/sources/jellyfin/JellyfinSessionStrategy.java \
  src/test/java/dev/andre/homecontrol/sources/jellyfin/JellyfinSessionStrategyTest.java \
  src/test/java/dev/andre/homecontrol/sources/jellyfin/JellyfinPlayableTest.java \
  src/test/java/dev/andre/homecontrol/playback/RouteKeyTest.java
git commit -m "feat: add a Jellyfin route for a device that opens the web client itself"
```

### Task 2: Pin Android TV's wordings, then give the startup loop its values

**Files:**
- Create: `src/main/java/dev/andre/homecontrol/sources/jellyfin/JellyfinStartup.java`
- Modify: `src/main/java/dev/andre/homecontrol/sources/jellyfin/JellyfinRouteExecutor.java`
- Test: `src/test/java/dev/andre/homecontrol/sources/jellyfin/JellyfinRouteExecutorTest.java` (additions)

**Interfaces:**
- Produces: the package-private `enum JellyfinStartup { ANDROID_TV }` with `URI link()`, `String app()`,
  `boolean opensAtLeastOnce()`, `String neverConnected(Device)`, `String notReady(Device)`,
  `String timedOut(Device, Stage)`, and its nested `enum Stage { REMOTE_CONNECTION, WAKE, FOREGROUND, SESSION }` with
  `String label()`; in the executor, `private String prepare(Device device, JellyfinStartup startup, long deadline)`
  (`deadline` in `System.nanoTime()` terms).

- [ ] **Step 1: Write the test that pins today's wordings** (it must pass on the code as it is)

```java
private static final String NOT_READY = "Jellyfin did not become ready on Shield; check that the app is installed, "
        + "sign in on the TV, and link it under Setup → Jellyfin apps if needed";

/** Android TV's reasons, word for word: the launch recipe of other devices must not change them. */
@Test
void androidTvsStartupFailuresSayExactlyThis() {
    DelegatedRoute route = new JellyfinRoute.App("item-1", 0);

    given(devices.state("shield")).willReturn(DeviceState.initial());
    assertThatThrownBy(() -> executor.execute(route, shield)).isInstanceOf(DeviceOfflineException.class)
            .hasMessage("Shield did not connect; check that the Shield is reachable and paired");

    given(devices.state("shield")).willReturn(DeviceState.unpaired());
    assertThatThrownBy(() -> executor.execute(route, shield)).isInstanceOf(DeviceOfflineException.class)
            .hasMessage("Shield must be paired again before Jellyfin can start");

    given(devices.state("shield")).willReturn(ready().withPower(false));
    assertThatThrownBy(() -> executor.execute(route, shield)).isInstanceOf(ActionFailedException.class)
            .hasMessage("Shield did not wake up in time");

    given(devices.state("shield")).willReturn(ready().withCurrentApp("launcher"));
    assertThatThrownBy(() -> executor.execute(route, shield)).isInstanceOf(ActionFailedException.class)
            .hasMessage(NOT_READY + " (waiting for Jellyfin foreground app)");

    // The loop or the lookup may be the one that runs out of time; the lookup names no stage.
    given(devices.state("shield")).willReturn(ready());
    given(sessions.sessionFor(shield)).willReturn(Optional.empty());
    assertThatThrownBy(() -> executor.execute(route, shield)).isInstanceOf(ActionFailedException.class)
            .satisfies(e -> assertThat(e.getMessage())
                    .isIn(NOT_READY, NOT_READY + " (waiting for controllable Jellyfin session)"));
}
```

- [ ] **Step 2: Run `JellyfinRouteExecutorTest`; expect PASS** (26 tests). If a wording differs, the test is wrong:
  correct it to what the code says today, never the code.

- [ ] **Step 3: Commit the test** as `test: pin Android TV's Jellyfin startup wordings`.

- [ ] **Step 4: Refactor**

- `JellyfinStartup.ANDROID_TV`: link `market://launch?id=org.jellyfin.androidtv`, app `org.jellyfin.androidtv`,
  `opensAtLeastOnce()` false, the wordings of step 1 (`timedOut` is `notReady` plus `" (waiting for <label>)"`).
  `Stage` labels: `remote connection`, `wake confirmation`, `Jellyfin foreground app`,
  `controllable Jellyfin session`.
- The executor's constants `PACKAGE`, `APP_LINK`, `REMOTE_CONNECTION`, its `notReady` and the stage strings go into
  the value; `StartupProgress.stage` becomes a `Stage`; log lines print `stage.label()` and the link as before.
- `prepare(device)` becomes `prepare(device, startup, deadline)`; Android TV's two callers pass
  `JellyfinStartup.ANDROID_TV` and `System.nanoTime() + startupTimeout.toNanos()`. `hasAndroidTvRemote` and
  `execute`'s two existing cases keep their logic.

- [ ] **Step 5: Run `JellyfinRouteExecutorTest` and `JellyfinVlcExecutorTest`; expect PASS** with no test changed.

- [ ] **Step 6: Commit** the two main files as
  `refactor: give Jellyfin's startup loop its link, app and wordings as a value`.

### Task 3: The executor opens Jellyfin on a Mac, then plays

**Files:**
- Modify: `src/main/java/dev/andre/homecontrol/sources/jellyfin/JellyfinSessions.java`, `JellyfinStartup.java`,
  `JellyfinRouteExecutor.java`
- Test: `src/test/java/dev/andre/homecontrol/sources/jellyfin/JellyfinSessionsTest.java`,
  `JellyfinRouteExecutorTest.java` (additions)

**Interfaces:**
- Consumes: `JellyfinRoute.Web` (task 1); `prepare(device, startup, deadline)`, `JellyfinStartup` (task 2);
  `JellyfinClient.post(connection, path, query, body, Duration within)` (exists).
- Produces: `JellyfinSessions.playNow(String sessionId, String itemId, long startPositionTicks, Duration within)`;
  `JellyfinStartup.MAC`; `JellyfinRouteExecutor.WEB_STARTUP` (12 s) and `WEB_PLAY_MARGIN` (2 s), package-private
  constants.

- [ ] **Step 1: Write the failing tests**

`JellyfinSessionsTest`: `playNowWithinATimeSendsTheSameCommand` (the same request as the three-argument `playNow`,
start position included; with 0 ticks no `startPositionTicks` parameter; a 404 reads "The Jellyfin app on that device
has closed its session") and `playNowWithinATimeGivesUpWhenJellyfinDoesNotAnswer` (the fake holds the request; with
`Duration.ofMillis(200)` a `JellyfinException` comes within a second).

`JellyfinRouteExecutorTest`, with these additions to the fixture (the executor of the class has a 500 ms startup
timeout, so a Mac's time is 500 ms in these tests):

```java
private final Device mac = new Device("mac", "Living Room Mac", DeviceKind.MAC, "10.0.0.9",
        Map.of("mac", Map.of()), Instant.now());
private static final Action.OpenAppLink OPEN_ON_MAC = new Action.OpenAppLink(URI.create("mmc:jellyfin"));
private static final DelegatedRoute ON_MAC = new JellyfinRoute.Web("item-1", 600L);

private static DeviceState home() {
    return DeviceState.initial().withStatus(DeviceStatus.CONNECTED).withPower(true).withCurrentApp("home");
}
```

| Test | Given | Then |
|---|---|---|
| `aMacsTimesAreTwelveSecondsAndTwoMoreForPlayNow` | | `WEB_STARTUP` is 12 s, `WEB_PLAY_MARGIN` 2 s |
| `aMacWithAnOpenSessionIsPlayedToAtOnce` | `sessionFor(mac)` gives `open` | `playNow(eq("open"), eq("item-1"), eq(600L), any(Duration.class))`; `verifyNoInteractions(commands)`; `verify(devices, never()).state(anyString())` |
| `aMacWithoutASessionIsOpenedThenPlayedTo` | state `home()`; `OPEN_ON_MAC` sets `currentApp` `jellyfin`; `sessionFor` gives empty, empty, then `fresh` | in order: `commands.execute("mac", OPEN_ON_MAC)`, `playNow("fresh", …)`; no `PressKey`; `LAUNCH` never sent |
| `aSleepingMacIsWokenBeforeTheLink` | as above with power off; `WAKEUP` sets power on | in order: `WAKEUP`, `OPEN_ON_MAC`, `playNow("fresh", …)` |
| `theLinkGoesOnceEvenWhenJellyfinIsAlreadyInFront` | state with `currentApp` `jellyfin`; `sessionFor` gives empty, empty, then `fresh` | `verify(commands, times(1)).execute("mac", OPEN_ON_MAC)`; `playNow("fresh", …)` |
| `theLinkIsSentAgainWhileJellyfinIsNotInFront` | an executor with retry 50 ms; state stays `home()`; `sessionFor` empty | `atLeast(2)` sends of `OPEN_ON_MAC`; `ActionFailedException` "Jellyfin did not open on Living Room Mac"; no `playNow` |
| `aMacThatConnectsDuringTheWaitIsOpenedAndPlayedTo` | state `DeviceState.initial()` twice, then `home()`, then in front | the link, then `playNow("fresh", …)` |
| `aMacWhoseConnectionDropsAsTheLinkIsSentIsSentItAgain` | the first `OPEN_ON_MAC` throws `DeviceOfflineException`, the second sets `jellyfin`; an executor with retry 50 ms | two sends; `playNow("fresh", …)` |
| `aMacsStartupFailuresSayExactlyThis` | each state in turn | never connected: `DeviceOfflineException` "Living Room Mac did not connect; check that it is switched on and paired". Unpaired: `DeviceOfflineException` "Living Room Mac must be paired again before Jellyfin can start". Display off: "Living Room Mac did not wake up in time". Not in front: "Jellyfin did not open on Living Room Mac". In front, no session: "Jellyfin on Living Room Mac was not ready in time. If it is still signing in or loading, try again in a moment." Every reason is at most 200 characters |
| `aSessionAMacOpensAfterTheTimeIsNotPlayedTo` | in front; a lookup held past the time, then giving `late` | `ActionFailedException`; the held lookup is interrupted; no `playNow`, as `aStalledSessionLookupCannotOutliveTheStartupDeadlineOrPlayLater` shows for Android TV |
| `aFirstQuestionJellyfinRefusesSendsTheMacNothing` | `sessionFor(mac)` throws `JellyfinException(UNREACHABLE, "Jellyfin is unreachable")` | `ActionFailedException` "Jellyfin could not start playback on Living Room Mac (Jellyfin is unreachable)"; `verifyNoInteractions(commands)`; no `playNow` |
| `aFirstQuestionJellyfinLeavesUnansweredEndsAtTheTime` | the first lookup is held | within a second: `ActionFailedException` "Jellyfin did not answer in time"; `verifyNoInteractions(commands)`; no `playNow` |
| `anInterruptStopsAMacsStartupWithoutPlayback` | interrupted thread, state `home()` | message contains "interrupted"; no `playNow` |
| `playNowForAMacGetsWhatIsLeftOfItsTimeAndTwoSecondsMore` | an open session | the captured time is over 2 s and at most 2.5 s |
| `aMacsTimeIsTwelveSecondsWhenTheStartupTimeoutIsLonger` | an executor with a 30 s startup timeout; an open session | the captured time is over 13 s and at most 14 s |
| `anAndroidTvIsNeverSentTheMacsLink` | the scenario of `wakesShieldThenLaunchesJellyfinBeforePlayingTheFreshSession` | `verify(commands, never()).execute(anyString(), eq(OPEN_ON_MAC))`; the three-argument `playNow` is the one called |

- [ ] **Step 2: Run both classes; expect compilation to fail** (the `playNow` overload and the constants).

- [ ] **Step 3: Implement**

- `JellyfinSessions.playNow(…, Duration within)`: the three-argument one's request through
  `client.post(…, within)`, with the same reading of a 404; share the code.
- `JellyfinStartup.MAC`: link `mmc:jellyfin`, app `jellyfin`, `opensAtLeastOnce()` true, and the wordings of the
  table. `timedOut`: `FOREGROUND` "Jellyfin did not open on <name>"; `REMOTE_CONNECTION` "<name> lost its connection
  to Home Control"; else `notReady`.
- In the loop, `opensAtLeastOnce()` makes the link go once although the app is already in front (a flag in
  `StartupProgress`); for Android TV nothing changes.
- `execute`'s new case for `JellyfinRoute.Web`, in this order (spec "The executor", L6 to L8, L13):

```java
long deadline = System.nanoTime() + min(WEB_STARTUP, startupTimeout).toNanos();
Optional<JellyfinSession> open = findSession(device, deadline, "Jellyfin did not answer in time");
String session = open.isPresent() ? open.get().id() : prepare(device, JellyfinStartup.MAC, deadline);
long left = deadline + WEB_PLAY_MARGIN.toNanos() - System.nanoTime();
sessions.playNow(session, itemId, startPositionTicks, Duration.ofNanos(Math.max(left, 1)));
```

  The INFO line at the start names the device and the time in seconds, as Android TV's does.

- [ ] **Step 4: Run** `JellyfinSessionsTest`, `JellyfinRouteExecutorTest`, `JellyfinVlcExecutorTest`; expect PASS.
  `git diff --numstat 4daa9662 -- src/test/java/dev/andre/homecontrol/sources/jellyfin/JellyfinRouteExecutorTest.java`
  shows `0` removed.

- [ ] **Step 5: Commit** the five files as `feat: open Jellyfin's web client on a device before playing to it`.

### Task 4: The resolver's path that asks Jellyfin nothing

**Files:**
- Modify: `src/main/java/dev/andre/homecontrol/sources/jellyfin/JellyfinDeviceAccess.java`,
  `JellyfinPlayableResolver.java`
- Test: `src/test/java/dev/andre/homecontrol/sources/jellyfin/JellyfinDeviceAccessTest.java`,
  `JellyfinPlayableResolverTest.java` (additions)

**Interfaces:**
- Consumes: `Capability.JELLYFIN_WEB`, `JellyfinPlayable.Web` (task 1).
- Produces: `static boolean JellyfinDeviceAccess.tellsDevices(JellyfinSettings settings)`: whether a device may be
  told this server (its address for devices is not local-looking and no field breaks the protocol's rule). No log
  line, no I/O. `endpoint()` keeps its warnings and gives a value exactly when this is true and Home Control is signed
  in.

- [ ] **Step 1: Write the failing tests**

`JellyfinDeviceAccessTest.aServerIsToldToDevicesExactlyWhenItHasAnEndpoint`: for the class's good settings, a
local-looking address (`http://localhost:8096`, `http://jellyfin:8096`), a port of 70000 and a server id of `not hex`,
`tellsDevices(settings)` equals `access.endpoint().isPresent()`, and logs nothing.

`JellyfinPlayableResolverTest`, with a Mac beside the class's helpers:

```java
private static final Set<Capability> MAC = Set.of(Capability.REMOTE_KEYS, Capability.APP_LINK, Capability.JELLYFIN_WEB);
private static final Device THE_MAC = new Device("dev-mac", "Living Room Mac", DeviceKind.MAC, "192.168.1.50",
        Map.of(), Instant.EPOCH);
```

| Test | Given | Then |
|---|---|---|
| `aMacResolvesToTheWebReferenceWithoutAskingJellyfin` | `connected()` (the fake lists sessions) | playables are exactly `new JellyfinPlayable.Web(ITEM_ID, 6_120_000_000L)`; live capabilities exactly `JELLYFIN_CLIENT`; no notes; `fake.requests()` is empty |
| `aMacsPlayFromTheStartCarriesNoResumePoint` | `WANTED.fromStart()` | `new JellyfinPlayable.Web(ITEM_ID, 0)` |
| `aMacsPreviewIsYesThroughTheSessionKeyAtOnce` | a `PlaybackService` with the real planner (`RouteStrategies.core()` plus `JellyfinSessionStrategy`), this resolver and no executor, behind `PlaybackServiceDevicePlayback`; `devices.capabilities("dev-mac")` is `MAC` | `preview("dev-mac", item)` is `Playable.YES` with route key `jellyfin-session`; `fake.requests()` is empty |
| `aMacWithoutAnAddressForDevicesIsLookedUpAsToday` | settings whose address for devices is `http://localhost:8096`, once with a link to an app the fake lists and once without | the `Session` reference; then no playable and the note "no Jellyfin app is open on Living Room Mac"; `GET /Sessions` was asked both times |
| `aMacWithoutKeysIsLookedUpAsToday` | capabilities `APP_LINK` and `JELLYFIN_WEB` only | the note; `GET /Sessions` was asked |
| `androidTvsCapabilitiesWinOverTheMacs` | Android TV's three plus `JELLYFIN_WEB` | exactly `new JellyfinPlayable.App(ITEM_ID, 6_120_000_000L)` |
| `aMacMergedWithACastDeviceAlsoGetsTheReceiverMessage` | `MAC` plus `CAST_RECEIVER` | the `Web` reference first, then a `PlayableRef.CastMessage` |
| `aMacIsToldWhenJellyfinIsNotConnectedOrTheItemIsAnotherServers` | no settings; then an item of server `other` | the notes "Jellyfin is not connected" and "this item is from a different Jellyfin server", and no playable |

- [ ] **Step 2: Run both classes; expect FAIL** (`tellsDevices` missing; a Mac resolves by lookup).

- [ ] **Step 3: Implement** `tellsDevices` from the checks `endpoint()` already makes, and the resolver's branch after
  Android TV's test (spec "The resolver", L3, L4): with `JELLYFIN_WEB`, `APP_LINK` and `REMOTE_KEYS`, not Android TV's
  three, and `tellsDevices`, add `Web` with `JELLYFIN_CLIENT` and go on to the receiver references as Android TV's
  branch does; otherwise the lookup as today. Update the class Javadoc.

- [ ] **Step 4: Run** both classes; expect PASS, and `0` removed in `JellyfinPlayableResolverTest`'s numstat.

- [ ] **Step 5: Commit** the four files as
  `feat: resolve a Jellyfin item for a web-client device without asking Jellyfin`.

### Task 5: The Mac declares the capability; Y11 goes

**Files:**
- Modify: `src/main/java/dev/andre/homecontrol/adapters/mac/MacAdapter.java`, `MacRequests.java`, `MacSession.java`;
  `core/src/main/java/dev/andre/homecontrol/core/content/JellyfinAccess.java`;
  `src/main/java/dev/andre/homecontrol/sources/jellyfin/JellyfinDeviceAccess.java`
- Test: `src/test/java/dev/andre/homecontrol/adapters/mac/MacAdapterTest.java`, `MacSessionJellyfinTest.java`,
  `FakeJellyfinAccess.java`; `src/test/java/dev/andre/homecontrol/sources/jellyfin/JellyfinDeviceAccessTest.java`

**Interfaces:**
- Consumes: `Capability.JELLYFIN_WEB`.
- Produces: `MacRequests(String deviceId, String deviceName, HomeFeed feed, DevicePlayback playback,
  MacConnection connection, Clock clock)`; `JellyfinAccess` without `sourceId()`.

- [ ] **Step 1: Change the tests**

- `MacAdapterTest`: the Mac's capabilities are `EnumSet.of(Capability.REMOTE_KEYS, Capability.APP_LINK,
  Capability.JELLYFIN_WEB)`.
- `MacSessionJellyfinTest`: `aNoForATileOnlyAResolverCanJudgeIsAnsweredMaybe` becomes
  `aNoReachesTheMacAsItIsWithItsReason`, expecting
  `{"type":"previewResult","id":5,"playable":"no","label":"no Jellyfin app is open on Living Room Mac"}`;
  `aNoForATilePlanningAlreadyRefusedStaysNo` goes (it now says the same);
  `aNoForATileOfAnotherSourceStaysNoWithItsReason` and `aYesStaysAsItIs` stay.
- `JellyfinDeviceAccessTest.namesTheSourceOfJellyfinsItems` and `FakeJellyfinAccess.sourceId()` go.

- [ ] **Step 2: Run** `MacAdapterTest` and `MacSessionJellyfinTest`; expect FAIL (the capability; `maybe` where `no`
  is expected).

- [ ] **Step 3: Implement** (spec "The Mac adapter", L10): the capability in `MacAdapter.capabilities`; in
  `MacRequests` the Y11 branch, the field, the constructor parameter and the Javadoc paragraph go; `MacSession` passes
  no source id; `sourceId()` leaves the port and `JellyfinDeviceAccess`. Bring the Javadoc of `MacAdapter` and of
  `Capability.JELLYFIN_CLIENT`'s neighbours up to date where they say what a Mac declares.

- [ ] **Step 4: Run** every test under `adapters/mac`, `sources/jellyfin`, `web/MacEndToEndTest` and
  `ArchitectureTest`; expect PASS. The existing end-to-end journey still plays through `jellyfin-session`.

- [ ] **Step 5: Commit** as `feat: open Jellyfin on a paired Mac before playing to it`.

### Task 6: End to end, a Mac without a session

**Files:**
- Test: `src/test/java/dev/andre/homecontrol/web/MacEndToEndTest.java`

**Interfaces:**
- Consumes: everything above, through the application; `FakeMacServer.nextCommand()`, `pushRaw`, `nextFeedOrAnswer`;
  `FakeJellyfinServer.respondJson`, `requests`, `last`.

The application runs with the production `startup-timeout` (30 s), so the Mac's time here is 12 s; the test answers
the link at once.

- [ ] **Step 1: Write the test** `aMacWithoutAnOpenSessionIsOpenedAndThenPlayedTo`, as its neighbour
  `aMacSignsInToJellyfinAndPlaysATile` sets up and cleans up (share its first steps through helpers if that keeps both
  readable):

1. Pair; connect Jellyfin with an address for devices that is not loopback; announce the Mac's app with
   `jellyfinClient` and wait for the link. `GET /Sessions` answers `[]` throughout this part.
2. The Mac reports `{"type":"state","currentApp":"home","power":"on"}` (sent raw), and the tile's row reaches it.
3. `preview` of the episode: `playable` `yes`, `route` `jellyfin-session`; the fake Jellyfin has had no `GET /Sessions`
   because of it (compare the count before and after).
4. `play` of the episode: the Mac's next command is `{"type":"openLink","uri":"mmc:jellyfin"}`. No `playResult` has
   come yet.
5. The test makes `GET /Sessions` list the app's session, under an address and a name that are not the Mac's, and has
   the Mac report `{"type":"state","currentApp":"jellyfin","power":"on"}`.
6. `playResult`: `ok` true, `route` `jellyfin-session`. The fake Jellyfin's `POST /Sessions/<session>/Playing` has
   `playCommand=PlayNow`, `itemIds=<episode>` and `startPositionTicks` equal to the episode's resume position in
   `resume.json`; exactly one such request was made.

- [ ] **Step 2: Run `MacEndToEndTest`; expect PASS** (the code exists). To see the test can fail, run it once with
  step 5's state message left out: it must fail on step 6 with a `playResult` that is not `ok`. Put the message back.

- [ ] **Step 3: Commit** as `test: open Jellyfin on a Mac without a session and play to it, end to end`.

### Task 7: Documents

**Files:**
- Modify: `docs/superpowers/specs/2026-12-14-mac-jellyfin-launch-design.md` (status),
  `docs/superpowers/specs/2026-12-13-mac-jellyfin-design.md`, `docs/adr/0011-mac-jellyfin-sign-in.md`,
  `docs/user/devices.md`, `docs/user/sources.md`; `docs/dev/architecture.md` only if it names the port's methods or
  lists the capabilities one by one.

- [ ] **Step 1: Write** (plain language, as the neighbouring text; no folder of this machine):

- This design's status: built on the local branch from this plan, with the date.
- The first half's design: where it says the launch recipe is the next change (Non-goals, the adapter's Y11 bullet,
  Out of scope, the Y11 row), one clause each that it is built and Y11 removed, linking this design. Its record of what
  was decided then stays.
- ADR 0011, Consequences: the line "Opening Jellyfin on a Mac that has no open session is a later change" becomes what
  Home Control does now (opens it with `mmc:jellyfin`, on a play someone asked for, for that Mac only), linking the
  design; removing a sign-in or link when a Mac is forgotten is still not built.
- `docs/user/devices.md`, "Jellyfin on the Mac": replace "While Jellyfin is not open on the Mac, OK only says that it
  can't play there; Home Control does not open Jellyfin on the Mac yet." with what happens now: Home Control opens
  Jellyfin on the Mac and plays; a Mac that is not signed in shows its code and signs in; if Jellyfin is not ready
  within 12 seconds the TV says so, Jellyfin stays open, and OK again plays.
- `docs/user/sources.md`, "Playing a Jellyfin item": in item 1, a paired Mac beside the Shield (opens Jellyfin if
  needed, wakes the display, waits at most 12 s, or `startup-timeout` if shorter); in the paragraph on
  `startup-timeout`, that a Mac's limit is 12 s because the Mac waits 15 s for an answer.

- [ ] **Step 2: Check** that every relative link in the changed files resolves, and that no line is over 120
  characters outside tables.

- [ ] **Step 3: Commit** as `docs: describe how Home Control opens Jellyfin on a Mac`.

### Task 8: The proof

**Files:**
- Modify: `docs/superpowers/specs/2026-12-14-mac-jellyfin-launch-design.md` (a section "The run", with its date)

- [ ] **Step 1: The whole build.** `taskset -c 8-15,24-31 ./gradlew --no-daemon -q build`; expect exit 0.

- [ ] **Step 2: The proof for Android TV.** `git diff --numstat 4daa9662 --` for the four test classes of the Global
  Constraints: `0` in the second column of each. `git log --no-merges --format=%s 4daa9662..HEAD |
  scripts/check-commits.sh` passes.

- [ ] **Step 3: The run against the real pair** (spec "Proof against the real pair"). With the first half's run
  script and Jellyfin 12.4 test server, kept outside both repositories: build this branch's `bootJar`, point the
  script at that jar (it still names the first half's), and extend it with the spec's four expectations. The player
  page opens when the simulator prints that Jellyfin is in front. Run it in both sign-in modes (password, API key).
  - Build `mmc-sim` from the Mac repository's `main` and record its commit; check that the test server still runs.
  - Before each press that expects `mmc:jellyfin`, wait until Jellyfin lists no controllable session: otherwise Home
    Control plays to the old one and sends no link. Before the sign-in there is no link, and everything in the run is
    on one address, so the same wait guards the first-use press.
  - Empty the player page by loading `about:blank`, never by closing it: Jellyfin 12.4 can end itself on a socket
    dropped without its handshake.

- [ ] **Step 4: Record it** in the design as the first half's "The run" does: what was run, what was seen for each
  of the four expectations (for the first-use press, whether it played and after how long), what stood in for what,
  and anything the run showed that this change leaves alone.

- [ ] **Step 5: Commit** as `docs: record the launch recipe's run against the real pair`.
