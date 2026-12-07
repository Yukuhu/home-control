# Home Control Mac Adapter Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Home Control can pair with a Mac Media Center by address, pin its certificate, send it remote keys and links, and show its current app, power and now-playing, through a new `mac` module that is off by default.

**Architecture:** A webOS-shaped adapter. HC dials the MMC's `wss://<host>:47800/hc`, speaks protocol v1 (JSON text frames) through a new `adapters.mac.protocol` package in the `protocols` module, and pins the MMC's certificate fingerprint recorded at pairing through a new `adapters.net.PinnedTls`. The app-side `adapters.mac` package maps core types to the protocol's plain strings, runs one `MacSession` per device on a `SessionLoop`, and pairs through `PromptPairing`, so the existing Setup form lists it with no web changes.

**Tech Stack:** Java 25, Spring Boot 4.1.1, Jackson 3 (`tools.jackson.*`), JDK `java.net.http` WebSocket via `adapters.net.TextWebSocket`, JUnit 5, AssertJ, Awaitility, Mockito (app tests only).

**Spec:** `/home/andre/Mac-Media-Center/docs/superpowers/specs/2026-12-06-mac-media-center-design.md` (§9.3, §13, §14.1, §15, §21) and the wire format `/home/andre/Mac-Media-Center/docs/protocol/v1/README.md` with its fixtures in `/home/andre/Mac-Media-Center/docs/protocol/v1/fixtures/`.

**Repository and branch:** `/home/andre/shield`, in a new worktree `/home/andre/shield/.worktrees/mac-adapter` on branch `feat/mac-adapter`. All paths below are relative to that worktree. **Do not push, merge or open a pull request**: every `feat:` merged to `main` publishes a release to every HC user; the owner decides when.

**Out of scope (later plans):** the feed and request ports, `MacFeedPublisher` and `MacRequests` (design §14.2–14.4), the `WEB_PAGES` capability and new app homes (§14.8), the volume and power link (§14.6), the Jellyfin pieces (§14.5, §14.9), text input (§14.7) and packaging HC for macOS (§14.10). Design §14.1 lists some of these under the adapter; this plan builds only the control part.

**Prerequisite, the owner's choice: which base to branch from.** Local `main` is `0ddaa8cd` (2026-10-04). The last fetch (2026-10-26) left `origin/main` 64 commits ahead, mostly tests, dependency bumps and CI, with a few fixes; the real remote may be further ahead still. Every line reference in this plan, the code map and the design's HC facts come from `0ddaa8cd`.
- **Recommended:** with the owner's OK, `git fetch` and branch from the up-to-date `origin/main` (`git worktree add .worktrees/mac-adapter -b feat/mac-adapter origin/main` in Step 1). Then do one pass re-checking the line references cited in this plan and the three hand-kept test lists (`FeaturesMatchCapabilitiesTest`, `ModulesOffSmokeTest`, `SharedContextRulesTest.OWN_CONTEXT`) before Task 1's tests.
- **Or** stay on local `main` knowingly and rebase onto the current remote before the branch is merged.

**Code map:** `/home/andre/Mac-Media-Center/docs/research/2026-12-06/hc-map/*.md` lists the exact signatures of every existing class named here (webOS adapter, core contracts, `adapters.net`, test fixtures, Setup).

## Global Constraints

- Follow `/home/andre/shield/AGENTS.md`: Conventional Commits (`feat:`, `fix:`, `test:`, `docs:`, `refactor:`, `build:`); stage only the files you changed (`git add <paths>`, never `git add -A`); a change is done when the build is green.
- Build and test with the local JDK 25: `./gradlew --no-daemon -q <task>` (verified working on this machine; `scripts/gradle.sh <task>` is the container equivalent). Ignore `[warning][os,container]` lines in the output.
- A class in `protocols` or `core` is tested with its module's task (`:protocols:test`, `:core:test`); a bare `test --tests` that matches nothing in the app fails.
- Module: `Module.MAC("mac", false, null)`; property `home-control.mac.enabled`, default `false` in `Module`, `MacProperties` and `application.yaml`.
- Port 47800, path `/hc`, TLS only, no `ws://` fallback.
- Fingerprint: SHA-256 of the certificate's DER encoding, 64 uppercase hex characters, compared with `String.equals`.
- Adapter id `"mac"`; `DeviceKind.MAC`; capabilities exactly `EnumSet.of(Capability.REMOTE_KEYS, Capability.APP_LINK)` (a constant set: `FeaturesMatchCapabilitiesTest` calls `capabilities(null)`); `ForegroundAppReporting.LIVE`.
- Client key: a device secret named `device.mac.<keyRef>.client-key`, through `PairingKeys`. Certificate fingerprint: the plain adapter setting `certificateFingerprint` (as `AndroidTvSettings` stores its pin). The adapter settings hold only `keyRef` and `certificateFingerprint`.
- `adapters.mac.protocol` uses only plain values (strings, numbers, its own records); it may not reference `dev.andre.homecontrol.core` (`ArchitectureTest.protocolPackagesStandAlone`). Mapping between core types and wire strings lives in `adapters.mac`.
- Protocol package tests live in `protocols/src/test/java/dev/andre/homecontrol/adapters/mac/protocol/`; the shared fake lives in `protocols/src/testFixtures/java/dev/andre/homecontrol/adapters/mac/protocol/`.
- Fixtures: byte-identical copies of `/home/andre/Mac-Media-Center/docs/protocol/v1/fixtures/*.json` in `protocols/src/testFixtures/resources/fixtures/mac/v1/`, read with `Fixtures.read("mac/v1/<name>")`. The fake answers from these files; tests compare against them.
- Defaults (`MacProperties`): connect timeout 3 s, request timeout 5 s, pairing timeout 60 s, reconnect initial delay 1 s, reconnect max delay 5 s, liveness interval 15 s.
- Tests wait with Awaitility, never `Thread.sleep`; sessions take a `MacTimings` record with 50–500 ms intervals in tests; no fixed ports (port 0, `@TempDir`); every test finishes within the 60 s default timeout.
- Never log or put in an exception message: a client key, or a link (a link's query can carry credentials).
- Setup's manual form says "Add another smart TV by address" and "TV type". That copy is known to read oddly for a Mac and is out of scope here.

## Review Focus

- **The Mac's identity was regenerated** (MMC data deleted, Mac reinstalled): HC must show UNPAIRED with "pair it again" and stop reconnecting, not retry forever; re-pairing the same address must replace the stored fingerprint. Tests: `MacSessionTest.aNewIdentityOnTheMacIsUnpairedAndStopsReconnecting`, `MacPairingTest.repairingTheSameMacReusesItsReferenceAndReplacesThePin` (and `MacEndToEndTest` step 9 for re-pairing the same identity).
- **A hung Mac** that accepts TLS but never answers `hello`, or stops answering `ping`: HC must not hang a command or mark it paired; it reconnects. Tests: `MacSessionTest.aMacThatNeverAnswersHelloIsRetried`, `MacSessionTest.aMacThatStopsAnsweringPingsIsReconnected`.
- **A newer Mac** sends unknown message types, fields or values: HC keeps the connection and reads what it knows. Tests: `MacMessagesTest.unknownTypesAndGarbageAreIgnored`, `MacMessagesTest.aStateFromANewerMacIsReadTolerantly`, `MacSessionTest.anUnknownMessageFromANewerMacIsIgnored`.
- **A second pairing while a prompt is open** gets a clear reason, not a hang. Tests: `MacConnectionTest.aSecondPairingWhileAPromptIsOpenIsBusy`, `MacPairingTest.aBusyMacExplainsWhatToDo`.
- **A link carrying credentials** (`?ApiKey=…`) is never repeated in an error or a log, whether the Mac is disconnected or the send fails. Test: `MacSessionTest.aFailedLinkNeverRepeatsTheLink`.

---

### Task 1: Branch, module switch, device kind and properties

**Files:**
- Create worktree: `/home/andre/shield/.worktrees/mac-adapter` (branch `feat/mac-adapter`)
- Create: `docs/superpowers/plans/2026-12-06-hc-mac-adapter.md` (a copy of this plan)
- Create: `protocols/src/testFixtures/resources/fixtures/mac/v1/*.json` (copies of the 17 fixtures)
- Modify: `core/src/main/java/dev/andre/homecontrol/core/DeviceKind.java:5`
- Modify: `src/main/java/dev/andre/homecontrol/config/Module.java:17` (add after `BLUETOOTH`)
- Create: `src/main/java/dev/andre/homecontrol/adapters/mac/MacProperties.java`
- Create: `protocols/src/main/java/dev/andre/homecontrol/adapters/mac/protocol/MacOptions.java`
- Modify: `src/main/resources/application.yaml` (new `mac:` block after the `tizen:` block)
- Modify: `src/test/java/dev/andre/homecontrol/ApplicationYamlTest.java`
- Test: `src/test/java/dev/andre/homecontrol/adapters/mac/MacPropertiesTest.java`
- Modify: `docs/user/configuration.md` (rows after the Tizen rows, l.20–22)

**Interfaces:**
- Produces: `DeviceKind.MAC`; `Module.MAC` (segment `"mac"`, off by default); `public record MacOptions(int port, Duration connectTimeout, Duration requestTimeout)` in `dev.andre.homecontrol.adapters.mac.protocol`; `@ConfigurationProperties("home-control.mac") @Validated public record MacProperties(boolean enabled, int port, Duration connectTimeout, Duration requestTimeout, Duration pairingTimeout, Duration reconnectInitialDelay, Duration reconnectMaxDelay, Duration livenessInterval)` with `public MacOptions options()`.

- [ ] **Step 1: Create the worktree and copy the plan and fixtures**

```bash
cd /home/andre/shield && git worktree add .worktrees/mac-adapter -b feat/mac-adapter <base>   # origin/main or main, per the prerequisite
cd .worktrees/mac-adapter
mkdir -p docs/superpowers/plans protocols/src/testFixtures/resources/fixtures/mac/v1
cp /home/andre/Mac-Media-Center/docs/superpowers/plans/2026-12-06-hc-mac-adapter.md docs/superpowers/plans/
cp /home/andre/Mac-Media-Center/docs/protocol/v1/fixtures/*.json protocols/src/testFixtures/resources/fixtures/mac/v1/
diff -r /home/andre/Mac-Media-Center/docs/protocol/v1/fixtures protocols/src/testFixtures/resources/fixtures/mac/v1
```
Expected: `diff` prints nothing.

- [ ] **Step 2: Write the failing tests**

In `ApplicationYamlTest`, following `bluetoothStaysOffInTheProductionFile` (l.33–41):

```java
@Test
void macStaysOffInTheProductionFile() throws IOException {
    PropertySource<?> production = productionFile();   // extract the existing loading lines into this helper
    assertThat(production.getProperty("home-control.mac.enabled")).isEqualTo(false);
    assertThat(production.getProperty("home-control.mac.port")).isEqualTo(47800);
}
```

`MacPropertiesTest`:

```java
@Test void defaultsMatchTheProtocol()            // new MacProperties(false, 47800, 3s, 5s, 60s, 1s, 5s, 15s).options()
                                                  //   equals new MacOptions(47800, 3s, 5s)
@Test void aMaxDelayBelowTheInitialDelayIsRefused() // reconnectMaxDelay 1s, initial 2s -> IllegalArgumentException
```

- [ ] **Step 3: Run them to verify they fail**

Run: `./gradlew --no-daemon -q test --tests 'dev.andre.homecontrol.ApplicationYamlTest' --tests 'dev.andre.homecontrol.adapters.mac.MacPropertiesTest'`
Expected: compilation fails (`MacProperties` does not exist).

- [ ] **Step 4: Implement**

- `DeviceKind`: add `MAC` after `BLUETOOTH`.
- `Module`: `MAC("mac", false, null),` after `BLUETOOTH`.
- `MacOptions`: the record above, no logic.
- `MacProperties`: shaped like `WebOsProperties` (`WebOsProperties.java:22–63`): `@DefaultValue("false") boolean enabled`, `@DefaultValue("47800") @Min(1) @Max(65535) int port`, and the six durations with `@DefaultValue` 3s, 5s, 60s, 1s, 5s, 15s, `@DurationUnit(ChronoUnit.SECONDS)`, `@DurationMin(nanos = 1)`; a `@ConstructorBinding` compact constructor that throws `IllegalArgumentException` when `reconnectMaxDelay` is shorter than `reconnectInitialDelay`.
- `application.yaml`:

```yaml
  mac:
    # Mac Media Center (preview). Off until the first public MMC release.
    enabled: false
    # The MMC's fixed control port (wss, path /hc); the user cannot change it on the Mac.
    port: 47800
    connect-timeout: 3s
    request-timeout: 5s
    # How long the setup page waits for someone to press OK on the Mac.
    pairing-timeout: 60s
    reconnect-initial-delay: 1s
    # Short, because the Mac cannot call Home Control back after it restarts.
    reconnect-max-delay: 5s
    # The MMC is asked for a pong this often; silence means it is gone.
    liveness-interval: 15s
```

- `configuration.md`: rows `home-control.mac.enabled` | `false` | `Mac Media Center module, preview (HOME_CONTROL_MAC_ENABLED)`; `home-control.mac.pairing-timeout` | `60s` | …; `home-control.mac.liveness-interval` | `15s` | …; `home-control.mac.reconnect-max-delay` | `5s` | ….

- [ ] **Step 5: Run the tests to verify they pass**

Run: the command from Step 3, then `./gradlew --no-daemon -q :core:test`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add core/src/main/java/dev/andre/homecontrol/core/DeviceKind.java src/main/java/dev/andre/homecontrol/config/Module.java \
  src/main/java/dev/andre/homecontrol/adapters/mac/MacProperties.java \
  protocols/src/main/java/dev/andre/homecontrol/adapters/mac/protocol/MacOptions.java \
  src/main/resources/application.yaml src/test/java/dev/andre/homecontrol/ApplicationYamlTest.java \
  src/test/java/dev/andre/homecontrol/adapters/mac/MacPropertiesTest.java docs/user/configuration.md \
  docs/superpowers/plans/2026-12-06-hc-mac-adapter.md protocols/src/testFixtures/resources/fixtures/mac/v1
git commit -m "feat: add the Mac Media Center module switch, off by default"
```

---

### Task 2: Certificate pinning for WebSocket clients

**Files:**
- Create: `protocols/src/main/java/dev/andre/homecontrol/adapters/net/PinnedTls.java`
- Modify: `protocols/src/main/java/dev/andre/homecontrol/adapters/androidtv/protocol/ClientCertificate.java:54-62` (delegate)
- Modify: `protocols/src/testFixtures/java/dev/andre/homecontrol/testsupport/TestTls.java` (add a certificate accessor)
- Modify: `protocols/src/testFixtures/java/dev/andre/homecontrol/adapters/net/FakeWebSocketServer.java` (add a CN overload)
- Test: `protocols/src/test/java/dev/andre/homecontrol/adapters/net/PinnedTlsTest.java`

**Interfaces:**
- Consumes: `TextWebSocket.connect(HttpClient, URI, Duration, Listener)`; `FakeWebSocketServer`; `TestTls.serverContext(String)`.
- Produces (all in `dev.andre.homecontrol.adapters.net.PinnedTls`, a final utility class):
  - `public static String fingerprintOf(X509Certificate certificate)` — SHA-256 of `getEncoded()`, `HexFormat.of().withUpperCase()`.
  - `public static HttpClient pinnedClient(String expectedFingerprint, Duration connectTimeout)` — throws `IllegalArgumentException` unless the pin is 64 characters of `[0-9A-F]`.
  - `public static CapturingClient capturingClient(Duration connectTimeout)` with `public static final class CapturingClient { public HttpClient httpClient(); public Optional<String> lastFingerprint(); }` — trusts any certificate and records the leaf's fingerprint.
  - `public static boolean isCertificateMismatch(Throwable failure)` — true when the cause chain contains the pin failure.
- Produces (test fixtures): `public static X509Certificate TestTls.certificate(String commonName)` (the certificate `serverContext(commonName)` presents); `public static FakeWebSocketServer FakeWebSocketServer.tls(Handler handler, String commonName)`.

- [ ] **Step 1: Write the failing tests** (`PinnedTlsTest`)

```java
@Test void theFingerprintIsSha256OfTheDerInUppercaseHex()
    // expected = HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-256").digest(cert.getEncoded()))
    // assertThat(PinnedTls.fingerprintOf(cert)).isEqualTo(expected).hasSize(64).matches("[0-9A-F]{64}")
@Test void aPinnedClientConnectsToThePinnedCertificateWhateverItsHostName()
    // server = FakeWebSocketServer.tls(echo, "mac-a.invalid"); pin = fingerprintOf(TestTls.certificate("mac-a.invalid"))
    // TextWebSocket.connect(pinnedClient(pin, 2s), URI.create(server.url("/")), 2s, listener) succeeds against 127.0.0.1
@Test void aPinnedClientRefusesAnotherCertificateAndSaysWhy()
    // server presents "mac-b.invalid", pin is "mac-a.invalid"'s fingerprint
    // assertThatThrownBy(connect).isInstanceOf(IOException.class).satisfies(e -> assertThat(PinnedTls.isCertificateMismatch(e)).isTrue())
@Test void anUnreachableHostIsNoCertificateMismatch()
    // connect to FakeWebSocketServer.closedPort() -> IOException, isCertificateMismatch(e) false
@Test void aCapturingClientRecordsTheFingerprintItSaw()
    // capturing.lastFingerprint() empty before; after connect equals fingerprintOf(TestTls.certificate("mac-b.invalid"))
@Test void aPinThatIsNotA64CharacterUppercaseHexIsRefused()
    // pinnedClient("abc", 2s) and pinnedClient(lowercase 64 hex, 2s) -> IllegalArgumentException
```

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew --no-daemon -q :protocols:test --tests 'dev.andre.homecontrol.adapters.net.PinnedTlsTest'`
Expected: compilation fails.

- [ ] **Step 3: Implement**

- `TestTls.certificate(String)`: return the leaf certificate of the cached key material for that CN (the `KEYS` map at `TestTls.java:32` holds one per CN; keep the certificate next to the key managers).
- `FakeWebSocketServer.tls(Handler, String commonName)`: as `tls(Handler)` (l.124) with `TestTls.serverContext(commonName)`; make `tls(Handler)` call it with `"fake-tv.invalid"`.
- `PinnedTls`: the trust manager must extend `X509ExtendedTrustManager` and implement all six `check*Trusted` overloads (that is what makes JSSE skip host-name checks, as `InsecureTls.AcceptAny` at `InsecureTls.java:44–80` does). The pinned variant compares `fingerprintOf(chain[0])` with the pin and throws a private `CertificateException` subclass on mismatch, which `isCertificateMismatch` finds by walking `getCause()` (the JDK wraps it inside `SSLHandshakeException` inside the `IOException` from `TextWebSocket.connect`). Build clients like `InsecureTls.httpClient` (`InsecureTls.java:25–30`). The capturing variant records the fingerprint in an `AtomicReference` and accepts.
- `ClientCertificate.fingerprintOf` returns `PinnedTls.fingerprintOf(certificate)` (keep its signature and javadoc; `androidtv.protocol` may depend on `adapters.net`).

- [ ] **Step 4: Run the tests to verify they pass**

Run: `./gradlew --no-daemon -q :protocols:test --tests 'dev.andre.homecontrol.adapters.net.*' --tests 'dev.andre.homecontrol.adapters.androidtv.protocol.*'`
Expected: PASS (Android TV's pin tests unchanged and green).

- [ ] **Step 5: Commit**

```bash
git add protocols/src/main/java/dev/andre/homecontrol/adapters/net/PinnedTls.java \
  protocols/src/main/java/dev/andre/homecontrol/adapters/androidtv/protocol/ClientCertificate.java \
  protocols/src/testFixtures/java/dev/andre/homecontrol/testsupport/TestTls.java \
  protocols/src/testFixtures/java/dev/andre/homecontrol/adapters/net/FakeWebSocketServer.java \
  protocols/src/test/java/dev/andre/homecontrol/adapters/net/PinnedTlsTest.java
git commit -m "feat: pin a WebSocket peer's certificate by its SHA-256 fingerprint"
```

---

### Task 3: Protocol v1 messages and the decision record

**Files:**
- Create (all in `protocols/src/main/java/dev/andre/homecontrol/adapters/mac/protocol/`): `Hello.java`, `Welcome.java`, `Paired.java`, `MacState.java`, `MacNowPlaying.java`, `MacInbound.java`, `MacMessages.java`, `MacProtocolException.java`, `MacPairingException.java`
- Test: `protocols/src/test/java/dev/andre/homecontrol/adapters/mac/protocol/MacMessagesTest.java`
- Create: `docs/adr/0009-mac-media-center-protocol.md`; Modify: `docs/adr/README.md` (index row)

**Interfaces:**
- Consumes: fixtures `mac/v1/*.json` (Task 1).
- Produces (package `dev.andre.homecontrol.adapters.mac.protocol`):
  - `public record Hello(String hcVersion, List<String> features, String deviceName, String clientKey)` with `public static final String FEATURE_CONTROL = "control.v1"` — protocol number is always 1; `clientKey` null when pairing; `toString()` prints the key as `stored`/`none`.
  - `public record Welcome(int protocol, String mmcVersion, String name, List<String> features)`
  - `public record Paired(String clientKey, String name)` — `toString()` hides the key.
  - `public record MacNowPlaying(String title, String state, Double positionSeconds, Double durationSeconds)` — `state` is the wire string, as received.
  - `public record MacState(String currentApp, boolean powerOn, MacNowPlaying nowPlaying)` — `nowPlaying` may be null.
  - `sealed interface MacInbound` (package-private) with records `PairPrompt(String name)`, `PairedMessage(Paired paired)`, `Rejected(String reasonCode, String reason)`, `WelcomeMessage(Welcome welcome)`, `StateMessage(MacState state)`, `Pong(long id)`, `Ignored(String why)`.
  - `final class MacMessages` (package-private): `static String hello(Hello)`, `static String key(String key, String press)`, `static String openLink(String uri)`, `static String ping(long id)`, `static MacInbound parse(String text)`; its own `JsonMapper` (adapters may build one).
  - `public class MacProtocolException extends DeviceRefusedException` (constructor `(String message)`).
  - `public class MacPairingException extends MacProtocolException` with `public enum Reason { DECLINED, TIMED_OUT, BUSY, UNPAIRED, CERTIFICATE_CHANGED }`, constructor `(Reason, String)`, `public Reason reason()`.

- [ ] **Step 1: Write the failing tests** (`MacMessagesTest`; compare JSON as trees with `MacMessages`' mapper, never as strings)

```java
@Test void helloForAPairedMacMatchesTheFixture()   // hello(new Hello("0.42.0", List.of("control.v1"), "Living Room Mac", KEY)) == tree("hello-paired.json")
@Test void helloForPairingHasNoClientKey()         // clientKey null == tree("hello-pairing.json"), and no "clientKey" field at all
@Test void keyOpenLinkAndPingMatchTheirFixtures()  // key("DPAD_UP","short"), openLink(".../watch?v=aqz-KE-bpKQ"), ping(7)
@Test void readsEveryMessageTheMacSends()
    // parse(pair-prompt) -> PairPrompt("Mac Media Center"); parse(paired) -> PairedMessage(Paired(KEY, "Mac Media Center"))
    // parse(rejected-*) -> Rejected("declined"|"unpaired"|"busy"|"timedOut", <reason text>)
    // parse(welcome) -> WelcomeMessage(Welcome(1, "0.1.0", "Mac Media Center", List.of("control.v1")))
    // parse(state-full) -> StateMessage(MacState("youtube", true, MacNowPlaying("Big Buck Bunny", "playing", 12.5, 596.0)))
    // parse(state-minimal) -> StateMessage(MacState(null, false, null)); parse(pong) -> Pong(7)
@Test void aStateFromANewerMacIsReadTolerantly()
    // parse(state-newer-mac) -> StateMessage(MacState("netflix", true, MacNowPlaying("Some Title", "scrubbing", 1.0, 2.0)))
    // parse({"type":"state","currentApp":"youtube","power":"on","nowPlaying":{"state":"playing","position":12,"duration":596}})
    //   -> StateMessage(MacState("youtube", true, MacNowPlaying(null, "playing", 12.0, 596.0)))
@Test void unknownTypesAndGarbageAreIgnored()
    // parse(unknown-type.json), parse("not json"), parse("[1,2]"), parse("{\"no\":\"type\"}") -> each is Ignored
@Test void neitherRecordPrintsTheClientKey()       // Hello and Paired toString() do not contain KEY
```

`KEY` is `FakeMacServer.CLIENT_KEY` once Task 4 exists; until then, the fixture's literal key.

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew --no-daemon -q :protocols:test --tests 'dev.andre.homecontrol.adapters.mac.protocol.MacMessagesTest'`
Expected: compilation fails.

- [ ] **Step 3: Implement the records, exceptions and `MacMessages`**

`parse` never throws: any `JacksonException`, a non-object, a missing or non-string `type`, or an unknown `type` gives `Ignored`. Missing optional fields read as null; `power` reads `"on"` as true and anything else as false; `position` and `duration` are read when the node `isNumber()`, with `asDouble()`, whole or not (the Swift encoder writes `596`, not `596.0`), and any other node reads as null.

- [ ] **Step 4: Write ADR 0009** in the form of `docs/adr/0008-…md` (title line `# 0009: Mac Media Center control protocol`, `Date: 2026-12-06`, `Status: Accepted`, then `## Context`, `## Decision`, `## Consequences`). Decision points, one paragraph each: the MMC is the server and HC dials it (every HC adapter dials its device); wss only on fixed port 47800, path `/hc`; trust on first use: the certificate fingerprint is recorded while pairing and pinned afterwards, stored as a plain adapter setting, and a mismatch means UNPAIRED; the client key is a device secret; JSON text frames with `type`, feature negotiation, tolerant reading; `ping`/`pong` liveness because the JDK client cannot detect a silently dropped peer; the module is off by default until the first public MMC release, when protocol v1 is frozen and N/N-1 compatibility starts; the wire format's source of truth is the MMC repository's `docs/protocol/v1`. Add the index row to `docs/adr/README.md`.

- [ ] **Step 5: Run the tests to verify they pass**

Run: the command from Step 2.
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add protocols/src/main/java/dev/andre/homecontrol/adapters/mac/protocol \
  protocols/src/test/java/dev/andre/homecontrol/adapters/mac/protocol/MacMessagesTest.java \
  docs/adr/0009-mac-media-center-protocol.md docs/adr/README.md
git commit -m "feat: read and write Mac Media Center protocol v1 messages"
```

---

### Task 4: The protocol connection and a fake Mac

**Files:**
- Create: `protocols/src/main/java/dev/andre/homecontrol/adapters/mac/protocol/MacConnection.java`
- Create: `protocols/src/testFixtures/java/dev/andre/homecontrol/adapters/mac/protocol/FakeMacServer.java`
- Test: `protocols/src/test/java/dev/andre/homecontrol/adapters/mac/protocol/MacConnectionTest.java`

**Interfaces:**
- Consumes: Task 2 (`PinnedTls`), Task 3 (messages, records, exceptions), `TextWebSocket`, `DeviceUris.of(...)`, `DeviceTimeoutException`.
- Produces:
  - `public final class MacConnection implements AutoCloseable` with `public static final String PATH = "/hc"`;
    - `public interface Listener { void onState(MacState state); void onClosed(String reason); }` — called on the HTTP client's threads; never send from inside it.
    - `public static MacConnection open(HttpClient http, String host, MacOptions options, Listener listener) throws IOException` — `wss://host:port/hc` via `DeviceUris.of("wss", host, options.port(), PATH)`; a failure where `PinnedTls.isCertificateMismatch` holds becomes `MacPairingException(CERTIFICATE_CHANGED, …)`.
    - `public Welcome hello(Hello hello) throws IOException` — requires a client key; returns the `Welcome`; `rejected unpaired` → `MacPairingException(UNPAIRED)`; any other `rejected` → `MacProtocolException`; a welcome whose features lack `Hello.FEATURE_CONTROL` → `MacProtocolException`; no answer within `requestTimeout` → `DeviceTimeoutException`.
    - `public Paired pair(Hello hello, Duration promptTimeout) throws IOException` — requires no client key; waits `requestTimeout` for `pairPrompt`, then `promptTimeout` for `paired`; `rejected declined` → `DECLINED`, `timedOut` or no answer → `TIMED_OUT`, `busy` → `BUSY`, any other `rejected` → `MacProtocolException(reason)`.
    - `public void key(String key, String press) throws IOException`, `public void openLink(String uri) throws IOException`
    - `public void ping() throws IOException` — `DeviceTimeoutException` when no `pong` with the same id within `requestTimeout`.
    - `public void close()`
  - `public final class FakeMacServer implements AutoCloseable` (test fixtures):
    - `public enum Prompt { ACCEPT, DECLINE, TIME_OUT, IGNORE }` (`TIME_OUT` answers `rejected-timed-out.json`); `public static final String CLIENT_KEY` (the key in `paired.json`); `public static final String NAME = "Mac Media Center"`
    - `public FakeMacServer() throws IOException` (TLS identity CN `mac-media-center.invalid`), `public FakeMacServer(String commonName) throws IOException`
    - `public int port()`, `public String fingerprint()`, `public int connections()`, `public int hellos()`
    - `public void setPrompt(Prompt answer)` (default `ACCEPT`), `public void holdPromptOpen(boolean hold)` (keeps the current prompt open so a second pairing gets `busy`), `public void forgetPairings()`, `public void ignoreHellos(boolean ignore)`, `public void ignorePings(boolean ignore)`
    - `public void pushState(String fixtureName)`, `public void pushRaw(String text)`, `public void welcomeWith(String rawWelcome)` (answers the next known-key `hello` with this text instead of `welcome.json`)
    - `public JsonNode nextCommand() throws InterruptedException` (the next `key` or `openLink`, null after 5 s)
    - `public void dropConnections()`, `public void refuseConnections(boolean refuse)`, `public void close()`
    - A completed pairing makes `CLIENT_KEY` known again (after `forgetPairings()`).
    - After sending any `rejected-*.json` it closes that connection normally (`closeNormally()`), as the real MMC does.
    - It answers **from the fixture files** (`Fixtures.read("mac/v1/…")`): `welcome.json` plus `state-minimal.json` for a known key, `rejected-unpaired.json` for an unknown key, `pair-prompt.json` then `paired.json` / `rejected-declined.json` / nothing, `rejected-busy.json` for a second prompt, `pong.json` with its `id` replaced by the ping's. It accepts several connections at once (pairing and control overlap, protocol README "Rules").

- [ ] **Step 1: Write the failing tests** (`MacConnectionTest`; open with `PinnedTls.pinnedClient(mac.fingerprint(), 2s)` unless the test says otherwise; options `new MacOptions(mac.port(), 2s, 2s)`)

```java
@Test void aKnownKeyIsWelcomedAndTheFirstStateFollows()  // hello(...KEY...) -> Welcome(1,"0.1.0","Mac Media Center",["control.v1"]); listener gets MacState(null,false,null)
@Test void aForgottenKeyIsUnpaired()                      // mac.forgetPairings(); hello -> MacPairingException reason UNPAIRED
                                                          //   (the fake closes right after `rejected`: the reason must still arrive, not a closed-connection IOException)
@Test void pairingReturnsTheMacsKeyAndName()              // capturingClient; pair(hello without key, 2s) -> Paired(CLIENT_KEY, "Mac Media Center")
@Test void aDeclinedPromptIsDeclined()                    // setPrompt(DECLINE) -> DECLINED
@Test void anUnansweredPromptTimesOut()                   // setPrompt(IGNORE), pair(..., 1s) -> TIMED_OUT
@Test void aPromptTheMacTimesOutIsTimedOut()             // setPrompt(TIME_OUT) -> TIMED_OUT
@Test void aWelcomeWithoutControlV1IsRefused()            // welcomeWith({"type":"welcome","protocol":1,"mmc":{"version":"9","name":"M"},"features":[]}) -> MacProtocolException
@Test void aSecondPairingWhileAPromptIsOpenIsBusy()       // holdPromptOpen(true); first pair() on a virtual thread; second -> BUSY
@Test void anotherIdentityIsACertificateChange()          // second FakeMacServer("other.invalid"); open with the first's pin -> CERTIFICATE_CHANGED
@Test void keysAndLinksArriveAsSent()                     // key("DPAD_UP","startLong"), openLink(".../watch?v=x&ApiKey=s") -> nextCommand() fields equal
@Test void aPingIsAnsweredAndASilentMacTimesOut()         // ping() passes; ignorePings(true); ping() -> DeviceTimeoutException
@Test void aSilentHelloTimesOut()                         // ignoreHellos(true); hello -> DeviceTimeoutException
@Test void statesArriveInOrderAndUnknownMessagesAreSkipped() // pushState full, pushRaw(unknown-type), pushState minimal -> listener: full, minimal
@Test void theMacDroppingTheConnectionIsReportedOnce()    // dropConnections(); onClosed called exactly once (BlockingQueue, then poll 500 ms is null)
```

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew --no-daemon -q :protocols:test --tests 'dev.andre.homecontrol.adapters.mac.protocol.MacConnectionTest'`
Expected: compilation fails.

- [ ] **Step 3: Implement `FakeMacServer`** on `FakeWebSocketServer.tls(handler, commonName)`; `fingerprint()` is `PinnedTls.fingerprintOf(TestTls.certificate(commonName))`; record received `key`/`openLink` messages in a `BlockingQueue<JsonNode>`; answer `hello` and `ping` as described above.

- [ ] **Step 4: Implement `MacConnection`.** Route inbound frames by type: `pairPrompt`, `paired`, `rejected`, `welcome` and `pong` go to a single answer queue that `hello`, `pair` and `ping` read with their timeouts (one request at a time per connection: `hello`/`pair` happen once, `ping` is called only by the session loop); `state` goes to `listener.onState`; `Ignored` is dropped. `onClosed` puts a closed marker **behind** the answers already queued, so a `rejected` that arrived just before the close is still returned to its waiter; a waiter that reads the marker gets `IOException("The Mac closed the connection: " + reason)`. Then it calls the listener once. Shape it on `SsapConnection` (`SsapConnection.java:68–96`, `217–280`, including `failEverythingWaiting`), without its `ws://` fallback and pointer socket.

- [ ] **Step 5: Run the tests to verify they pass**

Run: the command from Step 2, then `./gradlew --no-daemon -q :protocols:test`
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add protocols/src/main/java/dev/andre/homecontrol/adapters/mac/protocol/MacConnection.java \
  protocols/src/testFixtures/java/dev/andre/homecontrol/adapters/mac/protocol/FakeMacServer.java \
  protocols/src/test/java/dev/andre/homecontrol/adapters/mac/protocol/MacConnectionTest.java
git commit -m "feat: connect to a Mac Media Center over pinned wss"
```

---

### Task 5: The Mac session

**Files:**
- Create (in `src/main/java/dev/andre/homecontrol/adapters/mac/`): `MacSettings.java`, `MacTimings.java`, `MacKeys.java`, `MacSession.java`
- Test (in `src/test/java/dev/andre/homecontrol/adapters/mac/`): `MacKeysTest.java`, `MacSettingsTest.java`, `MacSessionTest.java`

**Interfaces:**
- Consumes: Tasks 1–4; `SessionLoop`, `Reconnector`, `Backoff`, `StatePublisher`, `ConnectionSlot`, `DeviceCalls`, `PairingKeys` (all in `adapters.support`); `DeviceState`, `NowPlaying`, `PlaybackState`, `DeviceStatus`, `Action`, `RemoteKey`, `KeyPress` (core).
- Produces:
  - `public record MacSettings(String keyRef, String clientKey, String certificateFingerprint)` with `public static final String ADAPTER_ID = "mac"`, `static final String KEY_REF = PairingKeys.KEY_REF`, `static final String FINGERPRINT = "certificateFingerprint"`, `public static MacSettings of(Device device, DeviceSecrets secrets)`, `static PairingKeys keys(DeviceSecrets secrets)`, `static String secretName(String keyRef)` → `"device.mac." + keyRef + ".client-key"`; `toString()` prints the key as `stored`/`none`.
  - `record MacTimings(Duration reconnectInitialDelay, Duration reconnectMaxDelay, Duration livenessInterval)` with `static MacTimings from(MacProperties properties)`.
  - `final class MacKeys` with `static String wireName(RemoteKey key)` (the enum name) and `static String wirePress(KeyPress press)` (`SHORT`→`"short"`, `START_LONG`→`"startLong"`, `END_LONG`→`"endLong"`).
  - `static PlaybackState playbackState(String wire)` in `MacSession` (package-private): `playing`/`paused`/`buffering` map to their constants, anything else to `IDLE`.
  - `public class MacSession implements DeviceHandle`, constructor `MacSession(Device device, MacProperties properties, MacTimings timings, String hcVersion, DeviceRegistry registry, DeviceSecrets secrets, Consumer<DeviceState> onChange, Runnable onClose)` (package-private); `void start()`, `String host()`, `public DeviceState state()`, `public void execute(Action action)`, `public void close()`.

- [ ] **Step 1: Write the failing tests**

`MacKeysTest`:

```java
@Test void everyRemoteKeyIsForwardedByItsName()   // for each RemoteKey.values(): wireName(key).equals(key.name())
@Test void pressesUseTheWireNames()                // "short", "startLong", "endLong"
```

`MacSettingsTest`:

```java
@Test void readsTheKeyFromItsSecretAndThePinFromTheSettings()
@Test void neverPrintsTheClientKey()
```

`MacSessionTest` (shape: `WebOsSessionTest.java:53–152`; `TIMINGS = new MacTimings(50ms, 100ms, 30s)`, `LIVENESS = new MacTimings(50ms, 100ms, 200ms)`; device `new Device("mac", "Living Room Mac", DeviceKind.MAC, "127.0.0.1", Map.of("mac", stored(...)), Instant.now())`; properties `new MacProperties(true, mac.port(), 2s, 1s, 2s, 1s, 2s, 30s)`; `RecordingStateListener`, `InMemoryDeviceSecrets`, `JsonFileDeviceRegistry` in `@TempDir`):

```java
@Test void connectsWithTheStoredKeyAndPin()                       // CONNECTED; mac.hellos() == 1; the fake's first state is state-minimal (power off),
                                                                   //   so no recorded CONNECTED state ever has powerOn true
@Test void mirrorsCurrentAppPowerAndNowPlaying()                  // pushState("state-full.json") -> currentApp "youtube", powerOn true,
                                                                   //   nowPlaying NowPlaying("Big Buck Bunny", PLAYING, 12.5, 596.0)
@Test void anUnknownMessageFromANewerMacIsIgnored()               // pushRaw(unknown-type), pushState("state-newer-mac.json") -> still CONNECTED,
                                                                   //   currentApp "netflix", nowPlaying state IDLE
@Test void aKeyPressIsSentWithItsWireNameAndPress()               // PressKey(DPAD_UP) -> key DPAD_UP short; PressKey(HOME, START_LONG) -> startLong
@Test void anAppLinkIsSentAsItIs()                                 // OpenAppLink(youtube uri) -> openLink with the same uri
@Test void otherActionsAreUnsupported()                            // SetVolume(10) -> UnsupportedActionException
@Test void keysWhileDisconnectedFailNowAndAreNotReplayed()         // refuseConnections; key -> DeviceOfflineException; after reconnect nextCommand() is null
@Test void aFailedLinkNeverRepeatsTheLink()                        // @ExtendWith(OutputCaptureExtension.class); connected, then mac.dropConnections() and at once
                                                                   //   OpenAppLink("https://x.invalid/?ApiKey=s3cret"); again while disconnected: neither thrown message
                                                                   //   nor the captured output contains "s3cret" or "x.invalid"
@Test void aForgottenPairingIsUnpairedAndStopsReconnecting()      // forgetPairings(); dropConnections() -> UNPAIRED; hellos() stays 2 during 1 s
@Test void aNewIdentityOnTheMacIsUnpairedAndStopsReconnecting()   // pin = new FakeMacServer("other.invalid").fingerprint() (a different CN: TestTls keeps one key per CN)
                                                                   //   -> UNPAIRED; connections stays 0 during 1 s
@Test void aMalformedPinIsUnpaired()                                 // certificateFingerprint "abc" -> UNPAIRED, connections() == 0
@Test void withoutAKeyOrPinItNeverConnects()                        // UNPAIRED; connections() == 0
@Test void reconnectsAfterTheMacDropsTheConnection()               // pushState(state-full), dropConnections() -> DISCONNECTED with currentApp null and nowPlaying null
                                                                   //   -> CONNECTED again
@Test void aMacThatNeverAnswersHelloIsRetried()                    // ignoreHellos(true) -> never UNPAIRED; connections() grows past 1
@Test void aMacThatStopsAnsweringPingsIsReconnected()              // LIVENESS; ignorePings(true) -> connections() grows past 1
@Test void closeStopsEverything()                                   // close(); no further connections during 500 ms
```

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew --no-daemon -q test --tests 'dev.andre.homecontrol.adapters.mac.*'`
Expected: compilation fails.

- [ ] **Step 3: Implement `MacSettings`, `MacTimings`, `MacKeys`** (shaped like `WebOsSettings`, `WebOsTimings`, `WebOsKeys`).

- [ ] **Step 4: Implement `MacSession`**, following `WebOsSession` (`WebOsSession.java:86–348`) for the loop, publisher, reconnector, connection slot, `requireConnected()` and `close()`:
  - `connect()` (on the loop): no key, no pin, or a pin that is not 64 uppercase hex characters → log a warning ("pair it again on the setup page"), `DeviceState.unpaired()`, `STOP`. Otherwise `CONNECTING`; open with a pinned client built **once per session** (on the first connect that has a pin, kept in a field and rebuilt only if the stored pin differs; never per attempt: each `HttpClient` owns a selector thread); `hello(new Hello(hcVersion, List.of(Hello.FEATURE_CONTROL), device.name(), key))`; on success `publisher.update(s -> s.withStatus(CONNECTED))` **only**: power, current app and now playing come only from `state` messages, and the first one may already have been applied before `hello()` returns (do not copy `WebOsSession`'s `.withPower(true)`). `MacPairingException` with `UNPAIRED` or `CERTIFICATE_CHANGED` → log a warning naming the reason and "pair it again on the setup page", `unpaired()`, `STOP`. Any other `IOException` → `DISCONNECTED` with power false, current app null and now playing null, `RETRY`. `lost(...)` clears the same three, and ignores a connection that never became current.
  - Listener `onState` → `publisher.update(s -> s.withCurrentApp(…).withPower(…).withNowPlaying(…))` (null `nowPlaying` → null); `onClosed` → `loop.execute(() -> lost(connection, reason))`.
  - Liveness: `loop.every(this::checkLiveness, timings.livenessInterval())`; any `IOException` from `ping()` → `lost`.
  - `execute`: `PressKey` → `DeviceCalls.run(name, "press " + key.label(), () -> c.key(wireName, wirePress))`; `OpenAppLink` → `DeviceCalls.run(name, "open a link", () -> c.openLink(uri.toString()))` (the `what` text never contains the link); every other action → `UnsupportedActionException(device.name() + " cannot " + action.purpose())`.

- [ ] **Step 5: Run the tests to verify they pass**

Run: the command from Step 2.
Expected: PASS.

- [ ] **Step 6: Commit**

```bash
git add src/main/java/dev/andre/homecontrol/adapters/mac/MacSettings.java src/main/java/dev/andre/homecontrol/adapters/mac/MacTimings.java \
  src/main/java/dev/andre/homecontrol/adapters/mac/MacKeys.java src/main/java/dev/andre/homecontrol/adapters/mac/MacSession.java \
  src/test/java/dev/andre/homecontrol/adapters/mac/MacKeysTest.java src/test/java/dev/andre/homecontrol/adapters/mac/MacSettingsTest.java \
  src/test/java/dev/andre/homecontrol/adapters/mac/MacSessionTest.java
git commit -m "feat: keep a Mac Media Center session connected and mirror its state"
```

---

### Task 6: The adapter, pairing and module wiring

**Files:**
- Create (in `src/main/java/dev/andre/homecontrol/adapters/mac/`): `MacAdapter.java`, `MacPairing.java`, `MacConfiguration.java`
- Test (in `src/test/java/dev/andre/homecontrol/adapters/mac/`): `MacAdapterTest.java`, `MacPairingTest.java`, `MacModuleSwitchTest.java`
- Modify: `src/test/java/dev/andre/homecontrol/adapters/FeaturesMatchCapabilitiesTest.java:47-56` (add `arguments(MacAdapter.class, MacSession.class)`)
- Modify: `src/test/java/dev/andre/homecontrol/testsupport/ModulesOffSmokeTest.java:29-35` (add `MacAdapter.class`)

**Interfaces:**
- Consumes: Task 5; `SessionRegistry`; `DeviceQueries.devices()`, `DeviceEnrollment.attach(String host, String name, DeviceKind kind, String adapterId, Map<String,String> settings)`; `PromptPairing`, `PromptPairingResult`; `DurationText.of(Duration)` (as `WebOsPairing.instructions()` uses it).
- Produces:
  - `public class MacAdapter implements DeviceAdapter` (no `AdapterDiscovery`: no Bonjour in this version), constructor `MacAdapter(MacProperties properties, DeviceRegistry registry, DeviceSecrets secrets)`; `id()` → `"mac"`, `kind()` → `MAC`, `capabilities(Device)` → the constant set, `foregroundAppReporting` → `LIVE`, `connect(Device, Consumer<DeviceState>)` and the `LearnedSettings` overload, `forget(Device)` → `MacSettings.keys(secrets).forget(device, registry.findAll())`. `static final String HC_VERSION` = the package's implementation version, or `"dev"` when absent.
  - `public class MacPairing implements PromptPairing`, constructor `MacPairing(MacProperties properties, DeviceQueries devices, DeviceEnrollment enrollment, DeviceSecrets secrets)`; `adapterId()` `"mac"`, `displayName()` `"Mac Media Center"`, `instructions()` `"The Mac asks whether to allow Home Control. Press OK on its remote within " + DurationText.of(properties.pairingTimeout()) + "."`
  - `@Configuration(proxyBeanMethods = false) @ConditionalOnModule(Module.MAC) @EnableConfigurationProperties(MacProperties.class) public class MacConfiguration` with `@Bean MacAdapter macAdapter(...)` and `@Bean MacPairing macPairing(...)`.

- [ ] **Step 1: Write the failing tests**

`MacAdapterTest`:

```java
@Test void declaresKeysAndAppLinksAndReportsTheAppLive()  // id "mac", kind MAC, capabilities == EnumSet.of(REMOTE_KEYS, APP_LINK), LIVE
@Test void connectReturnsAStartedSession()                 // against FakeMacServer: state reaches CONNECTED
@Test void forgettingRemovesTheClientKey()                 // secret device.mac.<keyRef>.client-key gone
```

`MacPairingTest` (Mockito `DeviceQueries`/`DeviceEnrollment`, as `WebOsPairingTest.java:47–66`):

```java
@Test void anAcceptedPromptStoresTheKeyAndPinThroughEnrollment()
    // Paired; attach(eq("127.0.0.1"), eq("Living Room Mac"), eq(DeviceKind.MAC), eq("mac"), settings)
    // settings == {keyRef: <ref>, certificateFingerprint: mac.fingerprint()}; secret holds CLIENT_KEY
@Test void withoutANameItUsesTheMacsName()                  // name null -> "Mac Media Center"
@Test void repairingTheSameMacReusesItsReferenceAndReplacesThePin()  // devices() returns the first device; second pair against FakeMacServer("other.invalid")
@Test void aDeclinedPromptIsDeclined()                     // Declined("The Mac declined the pairing request")
@Test void anUnansweredPromptFailsAfterTheTimeout()        // Failed containing "within 1 second"
@Test void aBusyMacExplainsWhatToDo()                       // Failed containing "already showing a pairing request"
@Test void anUnreachableHostFails()                         // Failed starting "Could not reach a Mac Media Center at 127.0.0.1"
@Test void aStorageFailureIsAFailureNotAnException()        // enrollment.attach throws StorageException -> Failed, nothing thrown
@Test void describesItselfForTheSetupPage()                 // adapterId, displayName, instructions
```

`MacModuleSwitchTest` (as `BluetoothModuleSwitchTest.java:26–81`, but with four mocked core beans: `ApplicationContextRunner().withBean(DeviceRegistry.class, () -> mock(DeviceRegistry.class))`, the same for `DeviceSecrets`, `DeviceQueries` and `DeviceEnrollment`, then `.withUserConfiguration(MacConfiguration.class)`):

```java
@Test void isOffByDefault()      // no MacAdapter, no MacPairing, no MacProperties bean
@Test void canBeSwitchedOn()     // withPropertyValues("home-control.mac.enabled=true") -> one MacAdapter, one MacPairing
```

- [ ] **Step 2: Run them to verify they fail**

Run: `./gradlew --no-daemon -q test --tests 'dev.andre.homecontrol.adapters.mac.*'`
Expected: compilation fails.

- [ ] **Step 3: Implement `MacAdapter`** like `WebOsAdapter` (`WebOsAdapter.java:49–110`) without SSDP, Wake-on-LAN and migration.

- [ ] **Step 4: Implement `MacPairing.pair(host, name)`**, which never throws: `capturingClient(connectTimeout)` → `MacConnection.open` → `pair(new Hello(HC_VERSION, List.of(Hello.FEATURE_CONTROL), name or "", null), pairingTimeout)` → fingerprint from `lastFingerprint()` (absent → `Failed`) → `keys.storePaired(devices.devices(), host, paired.clientKey())` → `enrollment.attach(host, chosenName, MAC, "mac", Map.of(KEY_REF, keyRef, FINGERPRINT, fingerprint))` → `Paired(device)`. The chosen name is the trimmed `name` when not blank, else `paired.name()`, else `"Mac Media Center"`. Results: `DECLINED` → `Declined("The Mac declined the pairing request")`; `TIMED_OUT` → `Failed("Nobody pressed OK on the Mac within " + DurationText.of(timeout) + "; try again")`; `BUSY` → `Failed("The Mac is already showing a pairing request; answer it on the TV and try again")`; `UNPAIRED` and `CERTIFICATE_CHANGED` (not expected while pairing; the switch must cover every reason) and any other `MacProtocolException` → `Failed("The Mac refused the pairing: " + e.getMessage() + "; try again")`; other `IOException` → `Failed("Could not reach a Mac Media Center at " + host + ": " + e.getMessage())`; `RuntimeException` → `Failed("Could not save the pairing: " + e.getMessage())`. Close the connection in `finally`.

- [ ] **Step 5: Implement `MacConfiguration`**, then update `FeaturesMatchCapabilitiesTest` and `ModulesOffSmokeTest`.

- [ ] **Step 6: Run the tests to verify they pass**

Run: `./gradlew --no-daemon -q test --tests 'dev.andre.homecontrol.adapters.*' --tests 'dev.andre.homecontrol.testsupport.ModulesOffSmokeTest' --tests 'dev.andre.homecontrol.HomeControlApplicationTest' --tests 'dev.andre.homecontrol.ArchitectureTest'`
Expected: PASS. `HomeControlApplicationTest.bothTvModulesAreOnByDefault` still sees 2 `PromptPairing` beans (the module is off).

- [ ] **Step 7: Commit**

```bash
git add src/main/java/dev/andre/homecontrol/adapters/mac/MacAdapter.java src/main/java/dev/andre/homecontrol/adapters/mac/MacPairing.java \
  src/main/java/dev/andre/homecontrol/adapters/mac/MacConfiguration.java \
  src/test/java/dev/andre/homecontrol/adapters/mac/MacAdapterTest.java src/test/java/dev/andre/homecontrol/adapters/mac/MacPairingTest.java \
  src/test/java/dev/andre/homecontrol/adapters/mac/MacModuleSwitchTest.java \
  src/test/java/dev/andre/homecontrol/adapters/FeaturesMatchCapabilitiesTest.java \
  src/test/java/dev/andre/homecontrol/testsupport/ModulesOffSmokeTest.java
git commit -m "feat: pair a Mac Media Center from Setup and control it"
```

---

### Task 7: The end-to-end journey and the user docs

The module is off by default, so neither the full-app context nor `HomeControlApplicationTest`'s cross-module bean check sees it. This journey is the only test of its wiring; it is required.

**Files:**
- Test: `src/test/java/dev/andre/homecontrol/web/MacEndToEndTest.java`
- Modify: `src/test/java/dev/andre/homecontrol/testsupport/SharedContextRulesTest.java:75-80` (add `"MacEndToEndTest"` with a comment `// Mac module on`)
- Modify: `docs/user/devices.md` (new section after "Smart TVs", before "Wi-Fi speakers"), `docs/dev/architecture.md:16` (add `mac` to the adapters list), `AGENTS.md:27` ("Bluetooth and Mac Media Center are off by default, the rest are on.")

**Interfaces:**
- Consumes: everything above; the HTTP endpoints `POST /setup/prompt-pair` (`adapter`, `host`, `name`), `POST /devices/{id}/key/{key}`, `POST /devices/{id}/play` (`uri`), `POST /setup/forget` (`id`), `GET /setup`; `DeviceQueries.state(String id)`; copies of `WebOsEndToEndTest`'s private helpers (l.132–150: `get`, `post`, `encode`, `awaitStatus`), with `awaitStatus(String id, DeviceStatus status)` taking the id read from step 2's `Location` header.

- [ ] **Step 1: Write the test** — `@SpringBootTest(webEnvironment = RANDOM_PORT)`, a static `FakeMacServer` and `static final Path DATA = Files.createTempDirectory("mac-e2e")` created in the static initializer (as `WebOsEndToEndTest.java:74`), the server closed in `@AfterAll`, `@DynamicPropertySource` setting `home-control.data-dir=DATA`, `home-control.mac.enabled=true`, `home-control.mac.port=<fake port>`, `reconnect-max-delay=1s`, `liveness-interval=1s`, `request-timeout=2s`, `pairing-timeout=5s`. One journey `pairsControlsAndRepairsAMac()`:
  1. `GET /setup` lists `<option value="mac">Mac Media Center</option>`.
  2. `POST /setup/prompt-pair` with `adapter=mac&host=127.0.0.1&name=Living%20Room%20Mac` → 302, `Location` ends with `/?device=<id>`.
  3. The registry entry has kind `MAC`, settings `keyRef` and `certificateFingerprint == MAC.fingerprint()`; the secret `device.mac.<keyRef>.client-key` equals `FakeMacServer.CLIENT_KEY`.
  4. `awaitStatus(CONNECTED)`.
  5. `POST /devices/<id>/key/DPAD_UP` → 204; `MAC.nextCommand()` is `{"type":"key","key":"DPAD_UP","press":"short"}`.
  6. `POST /devices/<id>/play` with `uri=https://www.youtube.com/watch?v=aqz-KE-bpKQ` → 200, body `"Open in the YouTube app"`; the next command is that `openLink`.
  7. `MAC.pushState("state-full.json")` → `devices.state(id).currentApp()` becomes `"youtube"`.
  8. `MAC.forgetPairings(); MAC.dropConnections()` → `awaitStatus(UNPAIRED)`; `POST /devices/<id>/key/HOME` → 409.
  9. Re-pair (`POST /setup/prompt-pair` again) → the same `<id>`; `awaitStatus(CONNECTED)`.
  10. `POST /setup/forget` with `id=<id>` → the device and its secret are gone.

- [ ] **Step 2: Run it**

Run: `./gradlew --no-daemon -q test --tests 'dev.andre.homecontrol.web.MacEndToEndTest' --tests 'dev.andre.homecontrol.testsupport.SharedContextRulesTest'`
Expected: PASS. If step 8's reconnect needs a nudge, the session's own 1 s backoff triggers it; do not add sleeps.

- [ ] **Step 3: Write the docs.** `devices.md` section `## Mac Media Center (preview)`: the module is **off by default** (`HOME_CONTROL_MAC_ENABLED=true` turns it on); pairing: Setup → **Add another smart TV by address** → TV type **Mac Media Center** → the Mac's address → press OK on the Mac's remote; reserve the Mac's address in the router (a paired device is not followed to a new address); the Mac listens on port 47800; what works (remote keys, links, current app and now playing) and what does not yet (volume, rows on the TV); a new Mac identity means pairing again.

- [ ] **Step 4: Run the whole build**

Run: `./gradlew --no-daemon build`
Expected: `BUILD SUCCESSFUL`.

- [ ] **Step 5: Commit**

```bash
git add src/test/java/dev/andre/homecontrol/web/MacEndToEndTest.java \
  src/test/java/dev/andre/homecontrol/testsupport/SharedContextRulesTest.java docs/user/devices.md docs/dev/architecture.md AGENTS.md
git commit -m "test: pair, control and re-pair a Mac Media Center end to end"
```
