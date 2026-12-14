# The Mac's Jellyfin (`jellyfin.v1`) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A paired Mac that lists `jellyfin.v1` is told Home Control's Jellyfin server, has its Quick Connect code
approved, gets its Jellyfin app linked, and plays Jellyfin tiles through `jellyfin-session`.

**Architecture:** The wire library gains the four messages. One new port in `core`, `JellyfinAccess`, is implemented
by `sources.jellyfin` and reaches the Mac adapter through `ObjectProvider`. A third per-connection helper,
`MacJellyfin`, sits beside `MacFeed` and `MacRequests`. No playback code changes.

**Tech Stack:** Java 25, Spring Boot 4.1.2, Jackson 3 (`tools.jackson.*`), JUnit 5, AssertJ, Awaitility, ArchUnit.

**Spec:** `docs/superpowers/specs/2026-12-13-mac-jellyfin-design.md` (decisions Y1–Y11). The protocol is the Mac
Media Center repository's `docs/protocol/v1/README.md`, section "Jellyfin (`jellyfin.v1`)", at
a local checkout of that repository.

## Global Constraints

- Work only in the worktree of this branch, on the branch `feat/mac-jellyfin`. Never push, never
  open a pull request, never touch the main checkout of Home Control or the Mac Media Center repository.
- Every Gradle run is pinned and uses the local JDK 25:
  `taskset -c 8-15,24-31 ./gradlew --no-daemon -q <task>`. `scripts/gradle.sh` needs a container runtime this
  machine's shell does not have.
- Commits follow Conventional Commits (`scripts/check-commits.sh`); stage by path, never `git add -A`.
- A Quick Connect code never reaches a log line, an exception message or a `toString`.
- No change to the protocol, to `protocols/src/testFixtures/resources/fixtures/mac/v1/`, or to any `ArchitectureTest`
  rule. The adapter imports nothing from `sources`.
- Values from the spec, verbatim: one approval at a time and ten a minute; one `jellyfinClient` at a time and ten a
  minute; the port gets 10 s; the Mac waits 15 s; the refusal over a limit is `failed` with
  `Too many requests from this Mac`; reason codes `notSignedIn`, `unreachable`, `expired`, `approvalUnsupported`,
  `failed`; the hello's order is `control.v1`, `jellyfin.v1`, `feed.v1`, `requests.v1`.
- Ids are 1 to 64 of `0-9 a-f A-F -`; a code is 1 to 16 digits and stays a string.
- Javadoc and comments in the repository's voice: what and why, in plain sentences.

## Review Focus

Inputs the spec implies and no listed test would otherwise meet; each has its test in the task named.

1. A code with leading zeros (`048291`) is approved as written, not as a number (Task 1 and Task 2).
2. A Jellyfin server under a base path (`http://nas.lan/jellyfin`): the Mac is told the path, and the approval goes
   to `/jellyfin/QuickConnect/Authorize` (Task 2).
3. User ids that differ only by dashes or case (`B7E3F1A9-…` against `b7e3f1a9…`) are the same user (Task 2).
4. Settings without a stored token (the token was removed): no endpoint, and an approval says `notSignedIn` (Task 2).
5. The connection closes while an approval is under way: no answer is sent, nothing is logged above DEBUG, and the
   next connection approves normally (Task 3).

---

### Task 1: The four messages on the wire

**Files:**
- Modify: `protocols/src/main/java/dev/andre/homecontrol/adapters/mac/protocol/Hello.java`,
  `MacMessages.java`, `MacInbound.java`, `MacConnection.java` (same package)
- Create: `MacQuickConnect.java`, `MacJellyfinClient.java`, `MacQuickConnectResult.java` (same package)
- Modify: `protocols/src/testFixtures/java/dev/andre/homecontrol/adapters/mac/protocol/FakeMacServer.java`
- Test: `protocols/src/test/java/dev/andre/homecontrol/adapters/mac/protocol/MacMessagesTest.java`,
  `MacConnectionTest.java`

**Interfaces:**
- Produces:
  - `Hello.FEATURE_JELLYFIN = "jellyfin.v1"`.
  - `public record MacQuickConnect(long id, String code)`; `toString` is `MacQuickConnect[id=<id>]`.
  - `public record MacJellyfinClient(String deviceId, String userId)`.
  - `public record MacQuickConnectResult(long id, boolean ok, String reasonCode, String reason)` with
    `static approved(long id)` and `static refused(long id, String reasonCode, String reason)`.
  - `MacConnection.jellyfin(String serverUrl, String serverId, String userId) throws IOException` and
    `MacConnection.quickConnectResult(MacQuickConnectResult result) throws IOException`; both only send.
  - `MacConnection.Listener`: `default void onQuickConnect(MacQuickConnect request) {}` and
    `default void onJellyfinClient(MacJellyfinClient client) {}`, called as `onRequest` is.
  - `FakeMacServer` adds `jellyfin` and `jellyfinQuickConnectResult` to what `nextFeedOrAnswer` returns; a test
    sends the Mac's two messages with the existing `pushState("jellyfin-quick-connect.json")` or `pushRaw`.

- [ ] **Step 1: Write the failing tests** in `MacMessagesTest`, in the style of its `playResult` tests:

```java
@Test
void writesTheJellyfinServerAndTheApprovalsAnswersAsTheFixturesSpellThem() {
    assertThat(tree(MacMessages.jellyfin("http://jf.local:8096", "4c2a9e1f7b3d4a6e8c0f2b4d6a8e0c2f",
            "b7e3f1a9c5d24e6f8a0b2c4d6e8f0a1b"))).isEqualTo(fixture("jellyfin.json"));
    assertThat(tree(MacMessages.quickConnectResult(MacQuickConnectResult.approved(3))))
            .isEqualTo(fixture("jellyfin-quick-connect-result-ok.json"));
    assertThat(tree(MacMessages.quickConnectResult(MacQuickConnectResult.refused(3, "approvalUnsupported",
            "Jellyfin refused Home Control's credential for approving codes."))))
            .isEqualTo(fixture("jellyfin-quick-connect-result-unsupported.json"));
}

@Test
void readsACodeToApproveAndTheMacsJellyfinApp() {
    assertThat(MacMessages.parse(raw("jellyfin-quick-connect.json")))
            .isEqualTo(new MacInbound.QuickConnectMessage(new MacQuickConnect(3, "482913")));
    assertThat(MacMessages.parse(raw("jellyfin-client.json"))).isEqualTo(new MacInbound.JellyfinClientMessage(
            new MacJellyfinClient("e1d2c3b4a5968778695a4b3c2d1e0f9a", "b7e3f1a9c5d24e6f8a0b2c4d6e8f0a1b")));
    assertThat(MacMessages.parse("""
            {"type":"jellyfinQuickConnect","id":4,"code":"048291"}"""))
            .isEqualTo(new MacInbound.QuickConnectMessage(new MacQuickConnect(4, "048291")));
}

@ParameterizedTest
@ValueSource(strings = {
        """
        {"type":"jellyfinQuickConnect","id":3,"code":""}""",
        """
        {"type":"jellyfinQuickConnect","id":3,"code":"12345678901234567"}""",
        """
        {"type":"jellyfinQuickConnect","id":3,"code":"48a913"}""",
        """
        {"type":"jellyfinQuickConnect","id":3,"code":482913}""",
        """
        {"type":"jellyfinQuickConnect","id":"3","code":"482913"}""",
        """
        {"type":"jellyfinQuickConnect","id":3.5,"code":"482913"}""",
        """
        {"type":"jellyfinClient","deviceId":"","userId":"b7e3"}""",
        """
        {"type":"jellyfinClient","deviceId":"e1d2","userId":"not-hex-g"}""",
        """
        {"type":"jellyfinClient","deviceId":"e1d2"}"""})
void aJellyfinMessageThatBreaksAFieldRuleIsIgnored(String frame) {
    assertThat(MacMessages.parse(frame)).isInstanceOf(MacInbound.Ignored.class);
}

@Test
void aCodeNeverPrints() {
    assertThat(new MacQuickConnect(3, "482913").toString()).isEqualTo("MacQuickConnect[id=3]");
    assertThat(MacMessages.parse("""
            {"type":"jellyfinQuickConnect","id":3,"code":"48a913"}""").toString()).doesNotContain("48a913");
}
```

  Also a 65-character id is ignored and a 64-character one read. Use the file's own helpers for `tree`, `fixture`
  and a fixture's raw text.
- [ ] **Step 2: Write the failing test** in `MacConnectionTest`, beside its requests test:
  `theMacsJellyfinMessagesReachTheListenerAndNeverTheAnswerQueue`: push both fixtures, then a `pong`; the listener
  heard `new MacQuickConnect(3, "482913")` and the client; a following `ping()` still succeeds; then
  `connection.quickConnectResult(MacQuickConnectResult.approved(3))` and `connection.jellyfin(...)` arrive at the fake
  (`nextFeedOrAnswer("jellyfinQuickConnectResult")`, `nextFeedOrAnswer("jellyfin")`) equal to their fixtures.
- [ ] **Step 3:** `taskset -c 8-15,24-31 ./gradlew --no-daemon -q :protocols:test --tests '*MacMessagesTest' --tests '*MacConnectionTest'`
  fails to compile (no such types).
- [ ] **Step 4: Implement.** `MacInbound` gains `QuickConnectMessage(MacQuickConnect request)` and
  `JellyfinClientMessage(MacJellyfinClient client)`; `MacMessages.read` routes the two types;
  `MacConnection.received` hands them to the listener inside the same `try`/`catch RuntimeException` as a request.
  The writers put fields in the fixtures' order and leave `reasonCode` and `reason` out when null.
- [ ] **Step 5:** the command of step 3 passes, and `:protocols:test` passes whole.
- [ ] **Step 6: Commit** `feat: speak the Mac's Jellyfin messages on the wire`.

### Task 2: The `JellyfinAccess` port, and Jellyfin's side of it

**Files:**
- Create: `core/src/main/java/dev/andre/homecontrol/core/content/JellyfinAccess.java`
- Create: `src/main/java/dev/andre/homecontrol/sources/jellyfin/JellyfinDeviceAccess.java`
- Modify: `src/main/java/dev/andre/homecontrol/sources/jellyfin/JellyfinSetupService.java`, `JellyfinClient.java`,
  `JellyfinConfiguration.java`
- Test: create `src/test/java/dev/andre/homecontrol/sources/jellyfin/JellyfinDeviceAccessTest.java`; modify
  `JellyfinSetupServiceTest.java`

**Interfaces:**
- Produces, in `core.content`:

```java
/** What a paired device's own Jellyfin app may get from Home Control (ADR 0011). */
public interface JellyfinAccess {
    /** Where devices find Home Control's Jellyfin server, and as whom; empty when there is nothing to tell. No I/O. */
    Optional<Endpoint> endpoint();
    /** Approves a Quick Connect code for Home Control's own Jellyfin user; blocks for at most {@code within}. */
    Approval approveQuickConnect(String code, Duration within);
    /** Makes the Jellyfin app {@code jellyfinDeviceId}, signed in as {@code userId}, the device's. */
    Link linkClient(String deviceId, String jellyfinDeviceId, String userId);
    /** Hears that the endpoint may have changed, on the thread that changed it, until closed. */
    Subscription subscribe(Runnable listener);

    record Endpoint(URI serverUrl, String serverId, String userId) { }
    sealed interface Approval {
        record Approved() implements Approval { }
        record Refused(Refusal why, String reason) implements Approval { }
    }
    enum Refusal { NOT_SIGNED_IN, UNREACHABLE, EXPIRED, APPROVAL_UNSUPPORTED, FAILED }
    enum Link { LINKED, UNCHANGED, ANOTHER_USER, NOT_SIGNED_IN }
    interface Subscription extends AutoCloseable { @Override void close(); }
}
```

  - Reasons, fixed English texts, never an exception's message: `NOT_SIGNED_IN` "Home Control is not signed in to
    Jellyfin."; `UNREACHABLE` "Jellyfin did not answer."; `EXPIRED` "Jellyfin no longer knows this code.";
    `APPROVAL_UNSUPPORTED` "Jellyfin refused Home Control's credential for approving codes." (the fixture's text);
    `FAILED` "Jellyfin could not approve the code."
  - A `JellyfinAccess` bean exists exactly while the Jellyfin module is on.
- Changes others rely on: `JellyfinSetupService.onChanged(Runnable)` now returns a `Runnable` that removes the
  listener; `JellyfinSetupService.link` is `synchronized`.

- [ ] **Step 1: Write the failing tests** in `JellyfinSetupServiceTest`:
  - `aRemovedChangeListenerHearsNothing`: `Runnable remove = setup.onChanged(counter::incrementAndGet)`; connect
    (1); `remove.run()`; disconnect (still 1).
  - `anAppIsLinkedToOneDeviceAndSaysWhatMoved`: after a connect, `setup.linkOwn("app-1", "mac-a")` is
    `new LinkChange(true, null)`; again is `new LinkChange(false, null)` and `sources.json` is not rewritten (its
    last-modified time and bytes are the same); `setup.linkOwn("app-1", "mac-b")` is `new LinkChange(true, "mac-a")`
    and the links are `{mac-b=app-1}`; `setup.linkOwn("app-2", "mac-b")` replaces the device's link.
- [ ] **Step 2: Write the failing tests** in `JellyfinDeviceAccessTest`, set up as `JellyfinSetupServiceTest` is (a
  real `JellyfinSetupService` over `@TempDir`, `FakeJellyfinServer.withConnectableServer()`), connecting with a
  device address through a helper `connect(String deviceServerUrl, AuthMode mode)`:
  - `tellsDevicesTheAddressForDevicesAndWhoHomeControlIs`: connected with `http://nas.lan:8096` →
    `Endpoint(URI.create("http://nas.lan:8096"), SERVER_ID, USER_ID)`.
  - `aServerUnderAPathKeepsItsPath`: `http://nas.lan/jellyfin` → that URI.
  - `tellsNothing…`, one test each: before any connect; after `disconnect()`; with settings but no stored token
    (removed as `disconnect()` removes it, with `loginService.removeSecrets`); for `http://localhost:8096`,
    `http://127.0.0.1:8096`, `http://jellyfin:8096` (a bare name); for a blank server id (settings saved directly
    with `setup.save`). `http://[fd00::10]:8096` is told.
  - `aLocalLookingAddressIsWarnedAboutOncePerAddress`: with `OutputCaptureExtension`, two calls log one WARN that
    names Setup's address for devices.
  - `approvesACodeForHomeControlsUserWithItsToken`: the fake answers `POST /QuickConnect/Authorize` 200 `true`;
    `approveQuickConnect("048291", Duration.ofSeconds(2))` is `Approved`; the recorded request has
    `query = {code=048291, userId=<USER_ID>}` and an `Authorization` header holding the token. Run it for
    `AuthMode.PASSWORD` and `AuthMode.API_KEY` (connect as `JellyfinSetupServiceTest`'s API-key tests do).
  - `aServerUnderAPathIsAskedUnderIt`: server URL `<fake>/jellyfin`; the request's path is
    `/jellyfin/QuickConnect/Authorize`.
  - `eachAnswerOfJellyfinHasItsReason` (parameterized): 404 → `EXPIRED`; 401 → `APPROVAL_UNSUPPORTED`; 403 →
    `APPROVAL_UNSUPPORTED`; 400 → `FAILED`; 500 → `FAILED`; 200 `false` → `FAILED`; 200 `"nonsense` (unreadable)
    → `FAILED`; each with the fixed reason above.
  - `withoutASignInItSaysSo`: no connect → `Refused(NOT_SIGNED_IN, …)` and the fake received no request.
  - `aServerThatDoesNotAnswerInTimeIsUnreachable`: the fake holds the request (`FakeHttpServer.hold`);
    `approveQuickConnect("482913", Duration.ofMillis(300))` returns `Refused(UNREACHABLE, …)` within 2 s. A closed
    fake (connection refused) is `UNREACHABLE` too.
  - `theCodeIsInNoLogLineAndNoReason`: with `OutputCaptureExtension` and the logger
    `dev.andre.homecontrol` at DEBUG, approve `"73190462"` once per answer above and once held; neither the output
    nor any `Refused.reason()` contains `73190462`.
  - `linksTheAppOfHomeControlsUserAndNoOthers`: `linkClient("mac-a", "app-1", USER_ID)` is `LINKED` then
    `UNCHANGED`; `linkClient("mac-a", "app-1", "00000000000000000000000000000000")` is `ANOTHER_USER` and nothing
    is written; the dashed, upper-case form of `USER_ID` is the same user; before a connect it is `NOT_SIGNED_IN`.
  - `anAppMovesFromAnotherDeviceWithALogLineNamingBoth`: `app-1` linked to `shield-1` by `setup.link`; then
    `linkClient("mac-a", "app-1", USER_ID)` is `LINKED`, the links are `{mac-a=app-1}`, and one INFO line names
    `shield-1` and `mac-a`. No device registry is involved, so a link left under a device that no longer exists
    moves the same way.
  - `aSubscriberHearsAConnectAndADisconnectUntilItCloses`.
- [ ] **Step 3:** `taskset -c 8-15,24-31 ./gradlew --no-daemon -q test --tests '*JellyfinDeviceAccessTest' --tests '*JellyfinSetupServiceTest'`
  fails to compile.
- [ ] **Step 4: Implement.**
  - `JellyfinSetupService`: `public record LinkChange(boolean changed, String movedFrom)`;
    `public synchronized LinkChange linkOwn(String jellyfinDeviceId, String deviceId)` (reads the settings, returns
    `(false, null)` when the device already has this link, else removes the app from any other device, sets it,
    saves once, and returns the device that lost it or null); `link` becomes `synchronized`; `onChanged` returns
    the remover.
  - `JellyfinClient`: `public JsonNode post(JellyfinConnection, String path, Map<String, String> query, JsonNode body, Duration within)`,
    the existing `post` with `OutboundRequest.endingBy(System.nanoTime() + within.toNanos())`.
  - `JellyfinDeviceAccess implements JellyfinAccess`, constructed from `JellyfinSetupService` and
    `JellyfinClient`. The approval is `POST /QuickConnect/Authorize` with `code` and `userId` in the query and no
    body. It maps `JellyfinException.kind()`: `NOT_FOUND` → `EXPIRED`, `UNAUTHORIZED` → `APPROVAL_UNSUPPORTED`,
    `UNREACHABLE` and whatever kind a passed deadline has → `UNREACHABLE`, the rest → `FAILED`. The endpoint's
    rules: both ids match `[0-9a-fA-F-]{1,64}`; the address is `http` or `https` with a host, without user info,
    query or fragment, printable ASCII, at most 2,048 characters, and not `deviceAddressLooksLocal()`. User ids
    are compared without dashes and case.
  - `JellyfinConfiguration`: `@Bean public JellyfinAccess jellyfinAccess(JellyfinSetupService setup, JellyfinClient client)`.
- [ ] **Step 5:** the command of step 3 passes; so do `:core:test` and `test --tests '*ArchitectureTest' --tests '*Jellyfin*'`.
- [ ] **Step 6: Commit** `feat: let a device's Jellyfin app learn the server, have a code approved and be linked`.

### Task 3: `MacJellyfin` and the session

**Files:**
- Create: `src/main/java/dev/andre/homecontrol/adapters/mac/MacJellyfin.java`
- Modify: `MacContent.java`, `MacConfiguration.java`, `MacSession.java` (same package)
- Test: create `src/test/java/dev/andre/homecontrol/adapters/mac/MacSessionJellyfinTest.java` and
  `FakeJellyfinAccess.java`; adapt the `new MacContent(...)` calls in `MacSessionFeedTest.java` and wherever else
  the compiler finds them

**Interfaces:**
- Consumes: Task 1's types and `MacConnection` methods; Task 2's `JellyfinAccess`.
- Produces:
  - `record MacContent(Supplier<HomeFeed> feed, Supplier<DevicePlayback> playback, Supplier<JellyfinAccess> jellyfin)`;
    `NONE` gives three nulls.
  - `MacJellyfin(String deviceId, String deviceName, JellyfinAccess access, MacConnection connection, Clock clock, Duration approvalTime)`;
    `void start()`, `void take(MacQuickConnect request)`, `void take(MacJellyfinClient client)`, `void close()`.
    Constants `MAX_A_MINUTE = 10` and `APPROVAL_TIME = Duration.ofSeconds(10)`.
  - `MacTimings` gains a fourth component, `Duration approvalTime`, and keeps a three-argument constructor that
    sets it to `MacJellyfin.APPROVAL_TIME`, so the existing tests compile unchanged; `MacTimings.from` uses the
    constant too. The session passes `timings.approvalTime()` on.

- [ ] **Step 1: Write `FakeJellyfinAccess`** (test code, package-private, as `FakeDevicePlayback` is): a settable
  `volatile Optional<Endpoint> endpoint`, `volatile Approval approval = new Approved()`,
  `volatile Link link = Link.LINKED`, an optional `CountDownLatch hold` that `approveQuickConnect` waits on for
  at most 5 s, lists `approved` (codes) and `linked` (`"<device> <app> <user>"`), `subscribers()` (a count), and
  `changed()` that calls every subscriber.
- [ ] **Step 2: Write the failing tests** in `MacSessionJellyfinTest`, set up as `MacSessionFeedTest` is
  (`started(...)` with a `MacContent` of the feed fakes and the access fake; the endpoint of `jellyfin.json`):
  - `helloListsJellyfinSecondWhenHomeControlHasIt`: `containsExactly("control.v1", "jellyfin.v1", "feed.v1", "requests.v1")`;
    without the access: `containsExactly("control.v1", "feed.v1", "requests.v1")`; with the access alone:
    `containsExactly("control.v1", "jellyfin.v1")`.
  - `theMacIsToldTheServerAtOnceAsTheProtocolSpellsIt`: `mac.nextFeedOrAnswer("jellyfin")` equals
    `fixture("jellyfin.json")`.
  - `itIsToldAgainOnEveryChangeTheSameServerIncluded`: `access.changed()` twice → two more `jellyfin`.
  - `withoutAServerNothingIsSaidUntilThereIsOne`: empty endpoint → no `jellyfin` within 300 ms; set it and
    `changed()` → one. Then, as a disconnect and a new connect do: empty it and `changed()` → none; the same
    endpoint again and `changed()` → one more.
  - `aMacWithoutJellyfinGetsNoneOfIt`: `mac.welcomeWith(...)` listing `control.v1` alone → no `jellyfin`, a pushed
    `jellyfin-quick-connect.json` gets no answer within 300 ms, and `access.approved` stays empty.
  - `approvesACodeAndSaysSo`: push `jellyfin-quick-connect.json` → `jellyfinQuickConnectResult` equals
    `fixture("jellyfin-quick-connect-result-ok.json")`; `access.approved` is `["482913"]`.
  - `aRefusalCarriesItsCodeAndReason`: `approval = new Refused(Refusal.APPROVAL_UNSUPPORTED, "Jellyfin refused Home Control's credential for approving codes.")`
    → equals `fixture("jellyfin-quick-connect-result-unsupported.json")`. Parameterized over the other four
    refusals for the wire code.
  - `aSecondCodeAtOnceIsRefusedAtOnce`: `hold` set; push id 3, then id 4 → id 4's answer is
    `{ok:false, reasonCode:"failed", reason:"Too many requests from this Mac"}` while id 3 waits; release → id 3
    is ok.
  - `atMostTenCodesAMinute`: with a `MutableClock`, ten approvals one after another pass, the eleventh is refused
    as above; after the clock moves 61 s the next passes.
  - `aPortThatTakesTooLongIsAnsweredUnreachable`: a `MacTimings` whose approval time is 200 ms, `hold` never
    released → `{ok:false, reasonCode:"unreachable"}` within 2 s.
  - `theMacsAppIsLinkedToThisMac`: push `jellyfin-client.json` → `access.linked` is
    `["mac e1d2c3b4a5968778695a4b3c2d1e0f9a b7e3f1a9c5d24e6f8a0b2c4d6e8f0a1b"]`.
  - `anotherUsersAppIsWarnedAboutOncePerConnection`: `link = ANOTHER_USER`, push twice → one WARN
    (`OutputCaptureExtension`).
  - `atMostTenAnnouncementsAMinute`: eleven pushed → `access.linked` has ten.
  - `noLogLineNamesACode`: output captured at DEBUG over an approval, a refusal and a limit refusal does not
    contain `482913`.
  - `aNewConnectionIsToldAgainAndTheOldOneStopsListening` and `closingTheSessionStopsListening`: as
    `MacSessionFeedTest`'s two tests of those names, with `access.subscribers()`.
  - `aConnectionThatClosesDuringAnApprovalGetsNoAnswerAndTheNextOneWorks`: `hold` set, push a code,
    `mac.dropConnections()`, release; nothing above DEBUG is logged; after the reconnect a new code is approved.
  - `aChangeReportedWhileTheMacIsGoneThrowsNothingAtWhoeverMadeIt`: `mac.refuseConnections(true)`, then
    `access.changed()` returns normally, also in the moment between the drop and the session noticing it, and after
    `session.close()`. `JellyfinSetupService` runs its listeners in a plain loop after saving: one that throws
    would fail Setup's Jellyfin connect and skip the rows' invalidation.
- [ ] **Step 3:** `taskset -c 8-15,24-31 ./gradlew --no-daemon -q test --tests '*MacSessionJellyfinTest'` fails to
  compile.
- [ ] **Step 4: Implement.**
  - `MacSession.connect` builds the features in the order above and looks the access up with the other two;
    `startExtras` makes a `MacJellyfin` when the access is there and the welcome lists `Hello.FEATURE_JELLYFIN`;
    `Extras` holds and closes it; the listener's two new callbacks hand over as `onRequest` does.
  - `MacJellyfin`: a single-thread sender for `jellyfin` (as `MacFeed`'s), subscribed in `start()`; a
    thread-per-task virtual executor for approvals and links (as `MacRequests`'), admitted under one lock with a
    `Deque<Instant>` per kind: one of each kind at a time and `MAX_A_MINUTE` a minute. A code over the limit is
    answered; an announcement over it is dropped. An approval calls the port on its worker and waits for it for the
    approval time;
    when that passes it answers `unreachable` with "Jellyfin did not answer." and interrupts the call. Reasons are
    cut to 200 with `MacFeedWire.cut`. A send that fails is logged at DEBUG.
  - `MacConfiguration.macAdapter` takes `ObjectProvider<JellyfinAccess>` too.
- [ ] **Step 5:** the command of step 3 passes; then the whole `taskset -c 8-15,24-31 ./gradlew --no-daemon -q test`
  passes. The wiring lands in this task (a new bean, a third `ObjectProvider`), so the application's context tests
  and `ArchitectureTest` run here, not first in Task 6. `sessionsRunOnTheirSessionLoop` forbids executors only in
  classes named `…Session`: `MacJellyfin` owns its own, as `MacFeed` and `MacRequests` do.
- [ ] **Step 6: Commit** `feat: tell a paired Mac the Jellyfin server, approve its code and link its app`.

### Task 4: A preview's `no` on a Mac that speaks `jellyfin.v1` (Y11)

**Files:**
- Modify: `src/main/java/dev/andre/homecontrol/adapters/mac/MacRequests.java`, `MacSession.java`
- Test: `src/test/java/dev/andre/homecontrol/adapters/mac/MacSessionJellyfinTest.java`, `MacSessionFeedTest.java`

**Interfaces:**
- Consumes: Task 3's session wiring.
- Produces: `MacRequests(String deviceId, String deviceName, HomeFeed feed, DevicePlayback playback, MacConnection connection, Clock clock, boolean sessionsOpenLater)`;
  `MacSession.startExtras` passes true exactly when it made a `MacJellyfin`.

- [ ] **Step 1: Write the failing tests.**
  - `MacSessionJellyfinTest.aNoForATileOnlyAResolverCanJudgeIsAnsweredMaybe`:
    `playback.preview = new Preview(Playable.NO, null, null, "no Jellyfin app is open on Living Room Mac")`, the
    episode's `playableHere` left at `MAYBE`; a pushed `preview` is answered exactly
    `{"type":"previewResult","id":5,"playable":"maybe"}` (no `route`, no `label`).
  - `MacSessionJellyfinTest.aNoForATilePlanningAlreadyRefusedStaysNo`: `playback.playable.put(EPISODE, Playable.NO)`
    → `playable` is `no`, with the reason as its label.
  - `MacSessionJellyfinTest.aYesStaysAsItIs`: equals `fixture("preview-result.json")`.
  - `MacSessionFeedTest.withoutJellyfinANoStaysNoWithItsReason`: the same `NO` preview, no access → `playable` is
    `no` and `label` is the reason.
- [ ] **Step 2:** run both test classes; the first and the fourth fail or do not compile.
- [ ] **Step 3: Implement** in `MacRequests.preview`: when `sessionsOpenLater`, the verdict is `NO` and
  `playback.playableHere(deviceId, item)` is `MAYBE`, answer `new MacAnswer.PreviewResult(request.id(), "maybe", null, null)`.
  Say why in the Javadoc: on the wire a `no` lasts until the next snapshot, and the Mac's Jellyfin session opens by
  itself; the launch recipe removes the rule.
- [ ] **Step 4:** `taskset -c 8-15,24-31 ./gradlew --no-daemon -q test --tests 'dev.andre.homecontrol.adapters.mac.*'` passes.
- [ ] **Step 5: Commit** `feat: keep a Jellyfin tile playable on a Mac whose Jellyfin session is not open yet`.

### Task 5: Proof with the unchanged playback code, and end to end

**Files:**
- Test: `src/test/java/dev/andre/homecontrol/sources/jellyfin/JellyfinPlayableResolverTest.java`,
  `src/test/java/dev/andre/homecontrol/web/MacEndToEndTest.java`; fixtures under
  `src/test/resources/fixtures/jellyfin/` if a session list is needed

**Interfaces:**
- Consumes: everything above. Produces: nothing.

- [ ] **Step 1: Write** `JellyfinPlayableResolverTest.aMacPlaysThroughItsLinkedSessionWhateverItsAddressOrName`: a
  device with `Set.of(Capability.REMOTE_KEYS, Capability.APP_LINK)`, host `192.168.1.50`, name "Living Room Mac";
  the link `{<device id>=e1d2c3b4a5968778695a4b3c2d1e0f9a}`; `/Sessions` lists one controllable session with that
  `DeviceId`, `RemoteEndPoint` `10.9.9.9` and `DeviceName` `Safari`. The resolution is one
  `JellyfinPlayable.Session` with that session's id and the live capability `JELLYFIN_CLIENT`. Without the link, the
  same sessions give the note "no Jellyfin app is open on Living Room Mac". If the first half fails, stop and
  report: the spec's "What already works" would be wrong.
- [ ] **Step 2: Write** `MacEndToEndTest.aMacSignsInToJellyfinAndPlaysATile`, connecting the application to a
  `FakeJellyfinServer` as `JellyfinEndToEndTest` does, with `http://jellyfin.test.example:8096` as the address for
  devices (Home Control never dials it):
  1. after pairing, the fake Mac's hello listed `jellyfin.v1` and it received `jellyfin` with that address, the
     fake's server id and user id;
  2. it pushes `{"type":"jellyfinQuickConnect","id":3,"code":"482913"}`; the fake Jellyfin records
     `POST /QuickConnect/Authorize` with `code=482913` and the user id; the Mac receives `{id:3, ok:true}`;
  3. it pushes `jellyfinClient` with the fake's user id and an app id; the saved Jellyfin settings link the Mac's
     device id to that app;
  4. `/Sessions` lists a session of that app at `10.9.9.9` named `Safari`; the Mac pushes a `preview` and then a
     `play` for a Jellyfin tile of the rows it was sent; the answers are `yes` with `jellyfin-session`, and
     `{ok:true, route:"jellyfin-session"}`; the fake Jellyfin records `POST /Sessions/<session id>/Playing` with
     `playCommand=PlayNow` and the item's id.
  Keep the existing journey; if `SharedContextRulesTest` or `docs/dev/architecture.md`'s count of context starts
  changes, update it in this commit.
- [ ] **Step 3:** `taskset -c 8-15,24-31 ./gradlew --no-daemon -q test --tests '*JellyfinPlayableResolverTest' --tests '*MacEndToEndTest'`
  passes. These tests are written against finished code, so a failure is a finding: fix its cause in the task that
  owns it, with a test there.
- [ ] **Step 4: Commit** `test: play a Jellyfin tile on a Mac from its sign-in to PlayNow`.

### Task 6: The decision record and the guides

**Files:**
- Create: `docs/adr/0011-mac-jellyfin-sign-in.md`
- Modify: `docs/adr/README.md`, `docs/dev/architecture.md`, `docs/user/security.md`,
  `docs/superpowers/specs/2026-12-10-mac-feed-and-requests-design.md`,
  `docs/superpowers/specs/2026-12-13-mac-jellyfin-design.md`

- [ ] **Step 1: Write ADR 0011**, "A paired Mac signs in to Jellyfin as Home Control's user", Status Proposed, date
  2026-12-13, with 0010's sections. It carries the spec's Security section in full, and the port and its package
  rule as 0010 does for its ports.
- [ ] **Step 2:** add its row to `docs/adr/README.md`; name `JellyfinAccess` beside `HomeFeed` and `DevicePlayback`
  wherever `docs/dev/architecture.md` lists the core ports; in `docs/user/security.md` say what a paired Mac can
  do in Jellyfin, that Home Control's Jellyfin user should not be an administrator once a Mac is paired, and that
  forgetting a Mac leaves its Jellyfin sign-in until it is removed under Jellyfin's Dashboard → Devices; in the
  feed design, point "Next" at the new design; set the new design's Status to built, tested against fakes, with the
  run against the real pair still to come (Task 7 changes that line).
- [ ] **Step 3:** `taskset -c 8-15,24-31 ./gradlew --no-daemon -q build` is green (AGENTS.md: a change is done then).
- [ ] **Step 4: Commit** `docs: record what a paired Mac may do in Jellyfin`.

### Task 7: One run against the real other side

No code. It decides between "works with a real Mac Media Center build" and "tested against fakes only" (Y9). It
stays with the session that talks to the owner: it starts servers, drives a browser and may need the owner's OK
for a download.

Before assembling anything by hand, read what the Mac Media Center repository already has:
`scripts/e2e-home-control.sh` (it pairs `mmc-sim` with a Home Control checkout) and the browser spec behind its
"Jellyfin sign-in" CI job (it drives jellyfin-web against a stand-in for Home Control). Check first that the ports
the run needs are free (8096, 47800, Home Control's own); another session may hold them: wait for it, and never
stop a process this run did not start. `jellyfin.localhost` resolves through libc on this machine, to `::1` at
least; the test server listens on 127.0.0.1 only, so check `getent ahosts jellyfin.localhost` for an IPv4 answer,
and pick another dotted name that resolves to 127.0.0.1 if there is none.

- [ ] **Step 1:** Start the Mac Media Center repository's Jellyfin 12.4 test server
  (`scripts/ci/jellyfin-test-server.sh` there; read it first). If it must download Jellyfin
  and no copy is cached, stop and ask the owner before downloading, naming the file, its source and its size.
- [ ] **Step 2:** Run Home Control from this branch with `home-control.mac.enabled=true` and a data directory under
  `~/.cache`, sign it in to that server, and give it `http://jellyfin.localhost:8096` as the address for devices.
- [ ] **Step 3:** Build `mmc-sim` in a checkout of the Mac Media Center repository, without changing it
  (`. ~/.local/share/swiftly/env.sh`, pinned with `taskset -c 8-15,24-31`), pair it with Home Control, and open
  its home screen in Chromium (`HOME_UI_BROWSERS=chromium`) so that jellyfin-web runs.
- [ ] **Step 4:** Check the spec's four expectations, including OK on a tile the focus rested on before the
  sign-in. Record in the design's "Proof against the real pair" what ran and what was seen, or that the run could
  not be made and why. Stop every process started here.
- [ ] **Step 5: Commit** `docs: say what the run against mmc-sim and a real Jellyfin showed`.
