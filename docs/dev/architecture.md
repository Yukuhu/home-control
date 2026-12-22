# Architecture

How the code is organised, the rules the build enforces on it, and how the architecture roadmap
([spec](../superpowers/specs/2026-09-27-architecture-roadmap-design.md)) is measured.

## Package map

All code lives under `dev.andre.homecontrol`, with `HomeControlApplication`, `HomeControlConfiguration` and the start
log's summary line (`StartReport`) at its root.

| Package | Holds |
| --- | --- |
| `config` | The configuration root (`HomeControlProperties`), the list of modules that can be switched off (`Module`, `@ConditionalOnModule`) and the start log's line about them (`ModuleReport`), `SetupSection`, which a module extends to add its section (template `fragments/<id>-setup`) to the setup page, `Json`, the one JSON mapper the application's own code uses (it refuses nesting deeper than 64 levels; device protocols in `adapters` keep their own), and `LegacyPropertyNames`, which keeps renamed configuration keys working. |
| `core` | The domain model every other package builds on: devices, actions and device states, the adapter contract (`DeviceAdapter`, `DeviceHandle`, and `AdapterDiscovery` for adapters that find devices on the network), capabilities (what an adapter declares its sessions carry out; each action names the ones that can carry it), connection features found with `DeviceHandle.feature` (`InputListing`, `GroupListing`, `ReceiverApps`), and what the rest of the application may ask of devices (`DeviceQueries`, `DeviceCommands`, `DeviceEnrollment`, `DeviceSettings`). `core.content` holds content sources, items and rails. It also holds the ports through which the `mac` adapter reaches the app without depending on it: `HomeFeed` and `DevicePlayback` ([ADR 0010](../adr/0010-mac-feed-and-requests.md)) and `JellyfinAccess` ([ADR 0011](../adr/0011-mac-jellyfin-sign-in.md)). `core.playback` holds the references every source shares, the five device routes, the open extension points `SourceRef` and `DelegatedRoute` that sources implement, and the playback planner with its preference ladder (`Rung`). It is the Gradle module `core`, which depends only on the JDK. |
| `device` | The known devices, their connections and state, merging what discovery finds, and sending commands to a device's adapters. `Devices.assemble` wires one collaborator per job: `RegisteredDevices` answers queries, `CommandRouter` sends commands, `Enrollment` adds, merges, splits and forgets devices, `AdapterSettingsStore` keeps Wake-on-LAN and learned settings, and `DeviceConnections` holds one handle per device and adapter. `DeviceMatching` holds the pure rules that decide which device a discovered one belongs to. Enrollment adopts, attaches, adds and forgets devices itself, with `Discoveries` to judge what the adapters see on the network, and hands the rest to collaborators of its own: `MergeAndSplit` merges and splits devices as the setup page asks, `NetworkChanges` follows what discovery announces and adapters prove, and `RegistryStartup` brings the registered devices up. Enrollment and those three share one `RegistryWork`, which runs each operation's decision under one registry lock and its `AfterLock` after it. Enrollment decides under that lock, but resolves host names before it, and connects, publishes events and lets an adapter finish forgetting a device after it (`DeviceAdapter.afterForget`, such as unpairing a speaker in BlueZ). A pairing that proves which device it reached picks that device from the registry under the lock, and stores its credential under the device's id there too (`DeviceEnrollment.adoptPaired`: an Android TV with the certificate of a registered one lands on that entry at its new address). A prompt pairing (webOS, Tizen, the Mac) makes its adapter's settings there as well, from those of the entry it attaches to, and stores its key under the reference they name (`DeviceEnrollment.attach`), so a forget takes the device and its new key together, or comes before both and the pairing makes a new entry. An adapter that proves a registered device answers at another address publishes a `core.DeviceMovedEvent`; Enrollment moves the device there and reconnects it, unless meanwhile it was forgotten, registered elsewhere or paired again with other settings than the proof was made with, or its host name resolves to that address (Android TV's `Relocation` makes the proof off the lock: a TLS handshake pinned to the stored certificate, at an address a device announced itself at, when one announces itself there or when the device's session loses it). At startup it lets each adapter check and bring up to date its own settings (`DeviceAdapter.validate`, `migrate`), and has `core.StoredPairingKeys` move pairing keys out of `devices.json` and then remove those no entry names, whatever module is on, as it has them removed with a forgotten device. It also lets each adapter remove the credentials that no entry holds (`retainCredentials`; Android TV removes keystore keys), unless the registry was never saved or its file is gone (`DeviceRegistry.exists`). `HomeControlConfiguration` exposes the four `core` interfaces as beans; nothing else outside `device` depends on it. `JsonFileDeviceRegistry` stores the paired devices in `devices.json`. |
| `adapters` | One package per device protocol: `androidtv`, `cast`, `webos`, `tizen`, `upnp`, `sonos`, `bluetooth`, `mac`. Each is a module that can be switched off, with its wire protocol in a `protocol` subpackage in the `protocols` module (Bluetooth's BlueZ and mpv code sits behind interfaces instead). `adapters.net` (TLS, WebSockets, Wake-on-LAN, device URLs, `DeviceText` for a device's own words; in the `protocols` module), `adapters.links` (content ids in service links) and `adapters.support` (the sessions' lifecycle toolkit: `StatePublisher`, `SessionLoop`, `Backoff`, `ConnectionSlot`, `Reconnector`, `ReconnectingPoller`; `DeviceCalls`, which turns protocol failures into core exceptions; `WakeOnLanPower` and `WakeOnLanConfiguration`, the one sender for the configured broadcast address; `LearnedMac`, `PlayPauseToggle` and `SessionRegistry`, which the TV and speaker adapters share; the renderer helpers Sonos and UPnP share; and the pairing keys of webOS, Tizen and the Mac kept as device secrets, which the always-on `PromptPairingKeys` migrates, removes with their device and removes at startup when no device names them, whatever module is on) are shared. |
| `discovery` | mDNS and SSDP discovery. SSDP's wire code (the datagram parser, the safe description fetch and the description parser), which the Sonos and UPnP protocols share, is the protocol package `discovery.ssdp.protocol`, in the `protocols` module. Both start listening once the application is ready, so every listener of a `DeviceDiscoveredEvent` exists before the first one is published. mDNS listens on one address, chosen by `MdnsBrowser.chooseBinding`: `home-control.discovery.interface` (an interface name or an address of this host) when it is set, then `net.mdns.interface`, otherwise the address the host routes the mDNS group from, the host name's address, or the first multicast-capable interface (the host's own before those it keeps for containers and virtual machines, then private networks first), each only on an interface that is up, can multicast and is not loopback, link-local or point-to-point. The start log names the address, its interface and how it was chosen. |
| `sources` | One package per content source: `jellyfin`, `youtube`, `tmdb`, `sports`, `pinned`, `workflows`. Each is a module that can be switched off. A source that plays through its own references declares them, their routes and its route strategy in its package, and runs a content service's playback API with a `RouteExecutor`; see [ADR 0004](../adr/0004-device-control-from-sources.md). `sources.http` is shared: `GuardedHttpClient`, the one way a source reaches the network (pinned to the addresses `OutboundAddressPolicy` approves, one deadline, a body cap, failures that name only the host), and `HttpUrls`, the one parser for outbound links; see [ADR 0005](../adr/0005-outbound-http-for-content-sources.md). Inside `sports`, the feeds (`calendar`, `thesportsdb`) build on `sports.feed` (the `SportsFeed` contract, `FeedResult`, `FeedFetches`) and `sports.settings`, which do not depend on each other, and only calendars use `sports.ics`, a parser in the `protocols` module that depends on the JDK alone; ArchUnit keeps these layers. |
| `content` | The rail cache, search across sources, and source preferences. The rail cache loads a few rails at once (`home-control.content.rails.max-concurrent-fetches`), of which one source takes at most half (`FetchPermits`), and starts the rails that are due in turn across the sources, so that one slow server leaves the others' rows room. Two slow ones together can still take all of it. |
| `playback` | `PlaybackService`, which plans a route for an item on a device, carries it out and reports the outcome, and the deep-link test. |
| `web` | Controllers, view models and the event stream behind the dashboard and setup pages. The setup page lists the devices and content sources sections of whichever modules are on, from their `SetupSection` beans, and every page shares its head, header and first-password fields from `templates/fragments/layout.html`. No page carries script of its own: each page's code is in its ES module under `static/js`. `ErrorAdvice` answers every controller's core exceptions and its own refusals (`ResponseStatusException`) with one status and a reason, for example 404 for an unknown device: as plain text for a script, and on `templates/error.html`, with a way back, for a browser that follows a link or sends a form. The pages' scripts show only such a text, and a sentence of their own (`failure-text.js`) for any other answer, such as Spring Boot's JSON for a crash. A browser gets the same page for whatever `ErrorAdvice` does not map, but without that exception's message, which may name a file or an address. `ErrorAdvice` marks its page with the header `X-Home-Control-Error`, so that the service worker does not take a 503 of the server's own for a proxy's and show the offline page. `DeviceStateView` puts a device's state in the words the pages show (its status, the app in front, its volume as a percentage), for the templates and for the `state` event alike, so `state-view.js` words nothing itself; `DeviceLabels` holds the names. `EventStream` sends each open tab device state, rail updates and rail lists over server-sent events, with a heartbeat comment so a reverse proxy keeps a quiet stream open, and `X-Accel-Buffering: no` and `Cache-Control: no-cache` so that it passes each event on at once. |
| `security` | Login, the host allowlist, cross-origin protection and the security headers, among them a Content-Security-Policy that allows scripts only from this server. `CrossOriginGuard` also refuses what another site's page loads, so a URL here can only be opened from there, not embedded. A controller that needs the login takes a `LoginContext` argument and passes it on; `LoginService` and services and stores decide with it, so nothing outside the web edge reads the HTTP request or session. `SecurityAudit` writes one line per security event through the logger `dev.andre.homecontrol.security.audit`: `LoginService` calls it for the login and its password, the controllers for lockouts, themes, devices and sources, each with `LoginContext.clientAddress()`. Three lines come from elsewhere: `YouTubeAuthorizationService` logs a sign-in with the address that started it, because Google's grant arrives without a request, `YouTubeSetupService` the disconnect that a changed client id brings, and `LoginReset` the reset at startup, without an address. A new event gets a method there, which quotes any name a client can choose, and a row in the [security guide](../user/security.md#the-security-log). |
| `storage` | The data directory and the lock that keeps a second process off it (`DataDirectoryLock`), the one writer for its files (`AtomicFiles`), the versioned JSON files the stores hold (`VersionedJsonFile`), the encrypted secret store and its key, and source settings. See [ADR 0002](../adr/0002-versioned-data-files-and-device-secrets.md). |
| `crypto` | Argon2id hashing for the login password and the secret key. |
| `themes` | Validated theme ZIPs, typed design tokens, scoped CSS compilation and the atomic theme catalog. Default and Cyberpunk are bundled packages with protected IDs. Public descriptors contain only presentation metadata and immutable asset URLs; the configuration root supplies their exact path allowlist to security. See [Theme authoring](themes.md) and [ADR 0007](../adr/0007-theme-packages.md). |

The pages' own code is plain ES modules under `static/js`, one per job: `app.js` starts the dashboard and hands the
remote drawer to `remote-drawer.js`, its buttons to `remote-buttons.js`, the touchpad to `touchpad.js`, and so on.
`key-presses.js` sends the keys of the buttons and of the keyboard: each press at once, and the repeats of a key that
is held only while no press of it is unanswered, so that none waits its turn. `toast.js` shows the dashboard's
messages and writes each one into a live region too, for screen readers; both move into an open modal dialog, which
makes the rest of the page inert. A key that no control on the dashboard takes goes to the TV. So a script that
disables, hides or replaces something that matches `:focus-visible`, as what someone at the keyboard is on does, must
hand the focus on with `focus.js`, also where only a message or a section can take it, and bring that into view. After
a click or a tap it does not, and the keys stay the TV's. `confirm.js` asks before a setup form that deletes something
is sent: the form names the item in `data-confirm`, and without the script it is sent at once. `pending.js` sends a form
that waits for a device or a service once (`data-submit-once`) and shows on its button what it waits for
(`data-pending`), which it also writes into a live region; until the answer arrives a link to a section only scrolls
there, as WebKit would forget the form if the address changed. The one third-party script,
`static/vendor/htmx.min.js`, is htmx 2.0.10, byte for byte as published at
`https://cdn.jsdelivr.net/npm/htmx.org@2.0.10/dist/htmx.min.js`; `VendoredHtmxTest` pins its SHA-256. To upgrade it,
replace the file with the new release's `dist/htmx.min.js` and update the version and checksum in that test and here.

The setup page answers a form with a redirect to the anchor of the form's section and a flash message that the section
shows, so the outcome is in view and a reload does not send the form again. Some forms lead elsewhere: a finished
pairing goes to the dashboard of the device it paired, a sign-in with Google goes to Google, logging out goes to the
login page, and a workflow's test, or a change to a workflow that is refused, shows the workflow editor.

## Modules

The build has three Gradle projects. Each compiles against only what its build file declares, so the compiler refuses
an import that crosses a module's boundary. That holds only for the classes inside a module, so `ArchitectureTest` and
`TestArchitectureTest` check that no class or test of a module's packages sits in the app. `ArchitectureTest` leaves
`protocols`' test fixtures out of its import.

| Module | Directory | Holds | Depends on |
| --- | --- | --- | --- |
| `core` | `core/` | the package `core` | the JDK |
| `protocols` | `protocols/` | every `protocol` package, `adapters.net`, `sources.sports.ics` and the protobuf messages; as test fixtures, the fakes and recordings the app's tests share | `core`, Jackson, BouncyCastle, protobuf and the SLF4J API |
| app | the repository root | every other package; it builds the boot jar | `core`, `protocols`, Spring Boot and the libraries in `build.gradle.kts` |

What every project shares (Java 25, Maven Central, JaCoCo, the JUnit platform, the checksum task) is in the
`allprojects {}` block of the root `build.gradle.kts`. A module compiles with `-parameters`, as Spring Boot's plugin
compiles the app, and its jar is named `home-control-<module>`. One JaCoCo report,
`build/reports/jacoco/testCodeCoverageReport/testCodeCoverageReport.xml`, covers every module's classes with every
module's tests, because the app's tests exercise much of `core` and `protocols`; SonarCloud reads it for every
module. Why the root project stays the app: [ADR 0006](../adr/0006-gradle-modules.md).

## Dependencies

The dependencies between the top-level packages that the code has and the rules allow. Every package may also depend
on `core`, which depends on nothing, and on `config`, the configuration root; those arrows are left out.

```mermaid
flowchart TD
    sources --> content
    sources --> security
    sources --> storage
    web --> playback
    web --> content
    web --> security
    web --> storage
    web --> themes
    themes --> storage
    content --> storage
    device --> storage
    adapters --> discovery
    adapters --> security
    adapters --> storage
    security --> storage
    security --> crypto
    storage --> crypto
```

No top-level package depends on `device`. Only the application's configuration in the root package does: it
assembles the device package and exposes the four `core` device interfaces as beans, through which every other
package sees devices.

## Package rules

`src/test/java/dev/andre/homecontrol/ArchitectureTest.java` checks these rules on every build, except those whose
status names a module: the compiler enforces them, and `ArchitectureTest` checks that the packages live in their module
alone.

| Rule | Status |
| --- | --- |
| `core` depends only on the JDK | the `core` module: nothing else is on its classpath |
| `protocols`' packages depend on neither Spring nor the app | the `protocols` module: nothing but `core` and its libraries is on its classpath |
| Content sources are independent of each other, apart from the shared `sources.http` | strict |
| Device adapters are independent of each other, apart from the shared `adapters.net`, `adapters.links` and `adapters.support`, and Sonos and `adapters.support` using `adapters.upnp.protocol` | strict |
| `java.net.http`, Apache HttpClient 5, jmDNS and D-Bus are used only in `adapters`, `sources` and `discovery` | strict |
| Inside `sources`, only `sources.http` uses `java.net.http` or Apache HttpClient 5 | strict |
| Outside `adapters`, only `config` makes a `JsonMapper`, with `builder()`, `shared()` or `new` | strict |
| `config` depends on no other application package | strict |
| Nothing outside `device` depends on it, except the application's configuration (`HomeControlConfiguration`): callers use the four `core` device interfaces | strict |
| Only `device` writes the device registry (`DeviceRegistry.save`, `delete`, `replace`): every write runs under its `RegistryLock`, and the adapters only read it | strict |
| `jakarta.servlet` is used only in `web`, `security`, controllers and controller advice | strict |
| Only `LoginService` starts, resumes and ends a login session (`LoginContext.startSession`, `resumeSession`, `endSession`) | strict |
| Only `LoginContextResolver` makes a `RequestLoginContext`, for a controller's `LoginContext` argument and for the login gate | strict |
| Only `LoginService`, `RequestLoginContext` and `LoginGateFilter` call `LoginService.isAuthenticated`; the rest ask their `LoginContext` | strict |
| Classes named `*Session` in `adapters`, and the classes nested in them, create no executors: their thread is a `SessionLoop` | strict |
| `..protocol..` packages depend on neither Spring nor any application package other than `adapters.net` and other protocol packages | strict |
| No cycles between the top-level packages | strict |
| `sources` depends on neither `adapters` nor `web` | strict |
| `adapters` depends on neither `sources` nor `web` | strict |
| `web` does not depend on `adapters` | strict |

A protocol class reports a failed exchange with an `IOException`: a `DeviceTimeoutException` when the device did not
answer in time, a `DeviceRefusedException` when it answered no, with the device's reason. A parser of received data
may throw `IllegalArgumentException` for input it cannot read; its caller decides what that means. Sessions turn
the `IOException`s into core exceptions through `DeviceCalls`, which keeps the `IOException` as the cause, and pairing
services into pairing results.

A command or play that failed leaves one INFO line in the log, so a bug report's log says what went wrong. `ErrorAdvice`
writes it for a request that failed on a device, a source or a file (a file at WARN): the request's mapping rather than
its path, the registered id of the device its `{id}` names, and `FailureText`, which is the exception's kind, the kinds
of its causes and its user-facing message on one line of limited length. The causes' own messages are left out: nothing
made them clean. So whoever turns one exception into another passes it on as the cause and keeps its words out of the
message where they may hold a key. `PlaybackService` writes the line for a play attempt that failed or found no route,
naming the route by its key, never by its URL or LOAD, and `DeepLinkTestService` for a test link that was not opened,
which the setup page shows as a result rather than an error. `PlaybackServiceDevicePlayback` writes it for a Mac's play
that ended before a route was tried; a fault of the server there is a WARN with its kind and the place in the code, for
its message may quote a key. A message that names a link names it through `RedactedUris`. A `ContentSourceException`
that ends a rail's load, a search or a source's setup is shown on the page and not logged.

Each session reports why it cannot reach its device through an `UnreachableLog`: the first failure after a connection at
INFO, every retry after it at DEBUG, through the session's own logger. A session calls `connected()` once nothing of the
connect can fail any more, or a device that never gets further is news at every attempt.

A device's reason reaches logs and the browser's messages, and a device may echo the stream URL it was given, with a
Jellyfin `ApiKey` in its query. So the protocols pass the free text a device sends with a refusal through
`DeviceText.quote` where they read it: the UPnP and Sonos SOAP fault's description, a Cast receiver's reason or
custom message, and a webOS TV's `error` and `errorText`, its answer to a registration included. It removes the
queries and user info of URLs of any scheme (Sonos plays some streams as `x-rincon-mp3radio://`) and `api_key`,
`apikey` or `token` values, also percent-encoded ones, puts the text on one line and cuts it to 200 characters.
Bluetooth runs what mpv prints through `DeviceText.redact`, which only removes. The Mac's refusal text has its own
one-line limit in `MacConnection`.

A setting is bound into a `@ConfigurationProperties` record when the application starts, and a value it cannot work with
is refused there, by name, instead of failing later or turning a schedule into a busy loop. `SettingBoundsTest` finds
every duration and number in those records and binds zero and a negative value to each: a new setting gets a constraint
(`@DurationMin`, `@Positive`, or a check in the record's constructor that names the setting), and a line in the test
when its zero means something.

`core`'s tests sit in the `core` module and compile against `core` alone, and the protocols' tests in the `protocols`
module; `src/test/java/dev/andre/homecontrol/TestArchitectureTest.java` keeps the app's tests out of the modules'
packages. A source's own types are tested in its module; tests that need every module, such as the route keys and the
application's preference ladder, sit in `playback`.

## Adding a device adapter or content source

Every adapter and every source is a module that can be switched off. `adapters/sonos` is a small adapter to copy from,
and `sources/tmdb` a source with a credential. Where a step is checked, the test that checks it is named.

1. **The switch.** Add the module to `config.Module` with its default, and put `@ConditionalOnModule(Module.…)` on its
   `…Configuration`. Switched off, it leaves no bean, route, setup section or file behind (`ModulesOffSmokeTest`, and
   the [module switches](testing.md#module-switches) of the tests).
2. **The settings.** A `…Properties` record binds `home-control.<module>.*`, with a bound on every number and duration
   (`SettingBoundsTest` finds them by itself). The defaults go in `application.yaml`, and each property gets a row in
   `docs/user/configuration.md`.
3. **An adapter:**
   - The wire protocol goes in the `protocols` module, in `adapters/<device>/protocol`, without Spring.
   - `core.DeviceAdapter` declares the capabilities; `core.AdapterDiscovery` finds devices on the network. The device
     gets a `DeviceKind` and a name in `core.AdapterNames`, and `FeaturesMatchCapabilitiesTest` a line.
   - The session is made of the parts in `adapters.support`, takes its waits as a `…Timings` record, and fails through
     `DeviceCalls`; see [Fakes and fixtures](testing.md#fakes-and-fixtures).
   - A pairing key is a device secret, with a `PairingKeys.Family` of its own, so that forgetting the device removes it.
4. **A source:**
   - `core.content.ContentSource` offers the rails and the search. All requests go through `sources.http`; see
     [ADR 0005](../adr/0005-outbound-http-for-content-sources.md).
   - A source that plays through references of its own brings its routes and their strategy; see
     [ADR 0004](../adr/0004-device-control-from-sources.md).
   - A credential is an account secret, which needs the household login, and gets a name in `LoginService`.
5. **The setup page.** A `SetupSection` and its template `fragments/<id>-setup.html`, added to `WebSliceTest`'s
   `@Import`.
6. **The tests.** A `Fake…` that speaks the real protocol, with answers recorded from a real device or service. A device
   that can be played on, a new way to play and a new kind of secret each join `SecretsStayOnTheServerEndToEndTest`.
7. **The libraries.** A new library needs its checksums ([Dependency verification](testing.md#dependency-verification))
   and a place in the groups of `.github/dependabot.yml` (`DependabotConfigTest`).
8. **The guides.** A section in `docs/user/devices.md` or `docs/user/sources.md`, the lists at the top of `README.md`,
   and the areas in `.github/ISSUE_TEMPLATE/1-bug.yml` and `2-feature.yml`, which name the sources.

## Progress measures

The roadmap's measures, updated by each workstream that moves them.

| Measure | Baseline (2026-09-27) | Now |
| --- | --- | --- |
| Frozen ArchUnit violations | 89 | 0 (every rule strict) |
| Largest class | 813 lines (`DeviceManager`) | 588 lines (`ThemeCatalog`); in `device/`, 245 lines (`DeviceConnections`) |
| HTTP request loops in content sources | 6 | 1 (`GuardedHttpClient`) |
| `JsonMapper` builders | 20 | 6 (`config.Json` and five adapter mappers) |
| Summed test-class time | 495 s (one JVM) | 320 s (one JVM), 569 s (four JVMs) |
| `test` task wall time | not measured | 3 min 27 s (four JVMs, 4 CPUs) |
| Spring context starts per test run | 67 (one JVM) | 32 (four JVMs: 11, 10, 7, 4) |
| CI "Build and test" job time | about 9 min | 3 min 45 s |
| Wall-clock upper-bound assertions | 9 | 1 (`NoElapsedTimeLimitsTest` finds a new one in its usual forms) |
| Copies of `MutableClock` | 5, one of them nested in `SsdpDiscoveryTest` | 1 |
| Classes the compiler keeps free of Spring and the app | 0 | 179 (`core` 86, `protocols` 93) |

Since #117 the unit tests run in up to four JVMs at once. Summed class time and context starts count all of them, and
a class takes longer while it shares the CPUs, so compare runs with the same number of JVMs.

Context starts are Spring Boot's `Started …` log lines in the test results, nested test classes included. The 43
recorded before Phase 1.3d-3 left out two nested ones. Each JVM now starts one web slice, one modules-off context and
one full-application context. The rest are the twelve tests listed in `SharedContextRulesTest.OWN_CONTEXT` and the
eight applications that tests start and close themselves: `EventStreamShutdownEndToEndTest`, `KeystoreUpgradeStartupTest`
and `LegacyConfigurationStartupTest` two each, `ModuleSwitchStartupTest` and `DataDirectoryLockTest` one each.
(`BluetoothClassLoadingTest` starts the application in a JVM of its own, which these counts leave out.) The `test`
task's wall time did not fall with the context starts.

The nine counted at the baseline are now outcome assertions. `EventStreamShutdownEndToEndTest`, added since, keeps
its bound, because the elapsed time of closing the application is the behaviour it tests.

`YouTubeEndToEndTest` took about 13 s: 4.7 s of Spring context start, 3.2 s of certificate generation and a real Cast
connect before its first request, and 4.7 s for the rest of the journey, about 2–3 s of it OAuth polling at the
production floor of one poll a second. Since Phase 1.3d-3 it shares the full-application context and takes 3.6 s in a
one-JVM run.
