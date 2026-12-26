# Configuration

Every setting, as a Spring property or an environment variable.

| Property | Default | Meaning |
|---|---|---|
| `SERVER_PORT` | `8080` | Port the web UI listens on |
| `JDK_JAVA_OPTIONS` | unset | Java options, such as the heap size; see [Java options](#java-options) |
| `home-control.data-dir` | `/data` in Docker | Where the keystore, device registry, secrets and settings live |
| `home-control.discovery.enabled` | `true` | Turn mDNS off entirely |
| `home-control.discovery.interface` | blank | The network mDNS discovery listens on: an interface name such as `eth0`, or one of this host's addresses (`HOME_CONTROL_DISCOVERY_INTERFACE`). Blank: the interface the host routes multicast through. The start log names the choice; while the value names nothing this host can listen on, discovery is off, and the log says why. `net.mdns.interface`, the older JVM setting (`JAVA_TOOL_OPTIONS=-Dnet.mdns.interface=192.168.1.20`), still works while this one is blank |
| `home-control.androidtv.enabled` | `true` | Turn Android TV off entirely; the setup page drops its pairing form (`HOME_CONTROL_ANDROIDTV_ENABLED`) |
| `HOME_CONTROL_ANDROIDTV_KEYSTORE_PASSWORD` | empty | Keystore password. Empty means generated with the keystore and kept encrypted in `secrets.json`; set it only to the password an existing keystore was made with. `SHIELD_KEYSTORE_PASSWORD`, the old name, still works |
| `home-control.androidtv.stale-timeout` | `10s` | No incoming message or successfully sent command for this long triggers a reconnect; commands can postpone device pings |
| `home-control.androidtv.reconnect-max-delay` | `60s` | Upper bound on reconnect backoff |
| `HOME_CONTROL_CAST_ENABLED` | `true` | Turn the Cast module off entirely; Android TV devices keep working |
| `home-control.cast.*` | see `CastProperties` | Cast receiver heartbeat interval, stale timeout, reconnect backoff, and command/load timeouts |
| `home-control.ssdp.enabled` | `true` | SSDP discovery for smart TVs |
| `home-control.webos.enabled` | `true` | LG webOS module (`HOME_CONTROL_WEBOS_ENABLED`) |
| `home-control.webos.pairing-timeout` | `60s` | How long the TV's prompt may wait for an answer: when pairing, and when a TV forgot Home Control and asks again |
| `home-control.webos.liveness-interval` | `30s` | How often a connected LG TV is checked; no answer means it is gone |
| `home-control.tizen.enabled` | `true` | Samsung Tizen module (`HOME_CONTROL_TIZEN_ENABLED`) |
| `home-control.tizen.client-name` | `Home Control` | Name shown in the Samsung Allow prompt |
| `home-control.tizen.poll-interval` | `5s` | How often Samsung state is polled |
| `home-control.mac.enabled` | `false` | Mac Media Center module, preview; the Mac app is not released yet (`HOME_CONTROL_MAC_ENABLED`) |
| `home-control.mac.pairing-timeout` | `60s` | How long pairing waits for someone to press OK on the Mac |
| `home-control.mac.liveness-interval` | `15s` | How often a connected Mac is checked; no answer means it is gone |
| `home-control.mac.reconnect-max-delay` | `5s` | Longest wait between reconnect attempts to a Mac |
| `home-control.wake-on-lan.broadcast-address` | `255.255.255.255` | Use the subnet broadcast on multi-homed hosts |
| `HOME_CONTROL_LOCALE` | `de-DE` | Language of content titles until one is chosen under **Setup → Dashboard**: a language tag such as `de-DE` or `en-US`, in any letter case and with a hyphen (not `en_US`); any other value stops the app at startup with a message naming it |
| `HOME_CONTROL_REGION` | `DE` | Country for streaming availability until one is chosen under **Setup → Dashboard**: two letters such as `DE` or `US`; any other value stops the app at startup |
| `home-control.content.search.timeout` | `8s` | How long the dashboard's search box waits for each source; one that has not answered by then says so in its own row, and the others never wait for it. **Search YouTube** waits longer, up to 35 s |
| `home-control.events.heartbeat-interval` | `25s` | How often the dashboard's live updates send a heartbeat, so a [reverse proxy](security.md#behind-a-reverse-proxy) does not close them and an open page notices a connection that died: one that hears nothing for two and a half intervals reconnects. At least `1s`, and it cannot be switched off |
| `home-control.deep-link-test.youtube-url` | Big Buck Bunny on YouTube | Video the test button opens |
| `home-control.deep-link-test.timeout` | `10s` | How long the test button watches for the app to change (the setup page says so) |
| `HOME_CONTROL_SECRET` | unset | Passphrase that encrypts `secrets.json`; without it a random `secret.key` is created next to it on first use. Better given as a file than in `compose.yaml`; see [Secrets](security.md#secrets) |
| `HOME_CONTROL_RESET_LOGIN` | `false` | `true` removes a forgotten login password, the content sources' credentials and your workflows at the first start with it; the TV pairings stay. It runs once; unset it again so a later reset can run |
| `HOME_CONTROL_TRUSTED_ORIGINS` | empty | Comma-separated origins allowed to send changes, e.g. `https://home.example.org` behind a reverse proxy; their host names are also allowed |
| `HOME_CONTROL_ALLOWED_HOSTS` | empty | Comma-separated extra host names the app answers to: exact names, or `*.example.org` for its subdomains |
| `HOME_CONTROL_SECURE_COOKIE` | `false` | Mark the app's cookies, of the login and of the [last chosen device](devices.md#on-your-phone), `Secure` when the app is only reached over HTTPS |
| `HOME_CONTROL_TRUSTED_PROXIES` | empty | Comma-separated IP addresses of reverse proxies whose `X-Forwarded-For`, `-Proto`, `-Host` and `-Port` are believed; see [Security](security.md) |
| `HOME_CONTROL_JELLYFIN_ENABLED` | `true` | Turn the Jellyfin module off entirely |
| `HOME_CONTROL_YOUTUBE_ENABLED` | `true` | Turn the YouTube module off entirely |
| `HOME_CONTROL_WORKFLOWS_ENABLED` | `true` | Turn the workflow UI, source, Test and Cast execution off while retaining encrypted definitions |
| `HOME_CONTROL_WORKFLOWS_ALLOW_LOOPBACK` | `false` | Allow workflow source and media URLs to use this host's loopback address |
| `home-control.workflows.request-timeout` | `10s` | The limit for one workflow call |
| `home-control.workflows.max-concurrent-fetches` | `8` | How many calls the refreshes and Tests of all workflows may run at once; more than that wait their turn |
| `home-control.workflows.max-concurrent-play-fetches` | `8` | How many calls the Plays of all workflows may run at once, besides those of refreshes and Tests, so a slow refresh never holds up a Play. One Play runs up to four at a time; a Play that needs one while all are taken fails at once and says so |
| `home-control.workflows.play-timeout` | `20s` | The limit for one Play, or for the Play part of a Test |
| `home-control.workflows.refresh-timeout` | `60s` | The limit for one refresh of a workflow's tiles |
| `home-control.youtube.daily-quota-units` | `10000` | Your Cloud project's daily YouTube Data API budget |
| `home-control.youtube.searches-per-day` | `20` | On-demand searches allowed per day (100 quota units each) |
| `home-control.youtube.channels-per-refresh` | `30` | Subscribed channels read per subscriptions refresh |
| `home-control.youtube.refresh-interval` | `60m` | How often every YouTube rail (subscriptions, Watch Later, chosen playlists) refreshes in the background |
| `home-control.youtube.allow-loopback` | `false` | Allow YouTube and Google sign-in to reach this machine's own address, for a mirror served here (`HOME_CONTROL_YOUTUBE_ALLOW_LOOPBACK`) |
| `HOME_CONTROL_TMDB_ENABLED` | `true` | Turn the TMDB module off entirely |
| `HOME_CONTROL_TMDB_API_BASE_URL` | `https://api.themoviedb.org/3` | TMDB API base URL |
| `HOME_CONTROL_TMDB_ALLOW_LOOPBACK` | `false` | Allow TMDB to reach this machine's own address, for an API mirror served here |
| `HOME_CONTROL_TMDB_IMAGE_BASE_URL` | discovered from TMDB's `/configuration` | Override the poster CDN, e.g. with a mirror, for privacy |
| `HOME_CONTROL_TMDB_PROVIDER_IDS_NETFLIX` | `8,1796` | TMDB watch-provider ids counted as Netflix |
| `HOME_CONTROL_TMDB_PROVIDER_IDS_PRIMEVIDEO` | `9,119,2100` | TMDB watch-provider ids counted as Prime Video |
| `HOME_CONTROL_PINNED_ENABLED` | `true` | Turn pinned shortcuts off entirely |
| `HOME_CONTROL_PINNED_MAX_PINS` | `200` | How many links a household can pin |
| `home-control.upnp.enabled` | `true` | DLNA/UPnP media renderer module (`HOME_CONTROL_UPNP_ENABLED`) |
| `home-control.upnp.poll-interval` | `2s` | State polling while something plays |
| `home-control.upnp.idle-poll-interval` | `10s` | State polling while idle |
| `home-control.sonos.enabled` | `true` | Sonos module (`HOME_CONTROL_SONOS_ENABLED`; off: players appear as plain renderers) |
| `home-control.sonos.topology-interval` | `30s` | How often group topology is re-read |
| `HOME_CONTROL_SPORTS_ENABLED` | `true` | Turn the sports module off entirely |
| `HOME_CONTROL_SPORTS_TIME_ZONE` | empty | Time zone for kick-off times when none is chosen in setup; falls back to the container's `TZ` |
| `HOME_CONTROL_SPORTS_RAIL_SIZE` | `30` | Items kept in the "Live now / Today" rail |
| `HOME_CONTROL_SPORTS_MAX_CALENDARS` | `10` | Calendars a household can add |
| `HOME_CONTROL_SPORTS_MAX_COMPETITIONS` | `10` | TheSportsDB competitions a household can add |
| `HOME_CONTROL_SPORTS_DEFAULT_EVENT_DURATION` | `120m` | Assumed length when a calendar event has no end time or duration; a bare number is minutes |
| `HOME_CONTROL_SPORTS_CALENDAR_REFRESH` | `6h` | How often each calendar is refetched; a bare number is hours |
| `HOME_CONTROL_SPORTS_CALENDAR_ALLOW_LOOPBACK` | `false` | Allow calendar links that resolve to this machine's own address (only if a calendar is served here) |
| `HOME_CONTROL_SPORTS_THESPORTSDB_ENABLED` | `true` | Turn TheSportsDB fixtures off; calendars keep working |
| `HOME_CONTROL_SPORTS_THESPORTSDB_API_BASE_URL` | `https://www.thesportsdb.com/api/v1/json` | TheSportsDB API base URL |
| `HOME_CONTROL_SPORTS_THESPORTSDB_ALLOW_LOOPBACK` | `false` | Allow TheSportsDB to reach this machine's own address, for an API mirror served here |
| `HOME_CONTROL_SPORTS_THESPORTSDB_FIXTURES_TTL` | `24h` | How long a competition's daily fixtures are cached; a bare number is hours |
| `home-control.bluetooth.enabled` | `false` | Bluetooth speaker module |
| `home-control.bluetooth.dbus-address` | `unix:path=/run/dbus/system_bus_socket` | Host D-Bus system bus |
| `home-control.bluetooth.adapter` | *(first powered)* | Adapter MAC or id such as `hci0` |
| `home-control.bluetooth.scan-duration` | `10s` | Length of a scan |
| `home-control.bluetooth.mpv-path` | `mpv` | Player executable |
| `home-control.bluetooth.audio-device-template` | *(blank: find the speaker's sink)* | e.g. `alsa/bluealsa:DEV={mac},PROFILE=a2dp` |
| `home-control.bluetooth.default-volume` | `50` | Player volume until changed |

Sports durations must be at least a minute, or the server does not start and names the setting. The per-sport
lengths under `home-control.sports.thesportsdb.sport-durations` need a unit (`90m`): a bare number there is
milliseconds.

Durations take a unit (`10s`, `2m`, `6h`); a bare number of a key that was once `…-seconds` still means seconds.
A duration or number a setting cannot work with, such as a refresh interval of `0s`, a poll interval of zero or any
negative value, stops the app at startup with a message that names the setting.

[Security](security.md#allowed-hosts-and-origins) explains which host names the app answers to, and when
`HOME_CONTROL_ALLOWED_HOSTS` and `HOME_CONTROL_TRUSTED_ORIGINS` are needed.

Files under `/data` from an older version are upgraded in place on first start, keeping every
pairing and setting:

- `devices.json` gains a format version, and LG and Samsung TVs' pairing keys move from it into
  the encrypted `secrets.json`, also while their modules are switched off;
- `sources.json` keeps each source's settings in its own shape;
- a keystore protected by the old default password `shield`, or by `change-me` from an older
  `compose.yaml`, is re-protected under a generated one.

The upgrade is one-way: an older image cannot read the new files, and it cannot open the
re-protected `keystore.p12`. **Copy the whole data directory before you upgrade**, as
[Back up](#back-up-restore-and-move-to-another-machine) describes. To roll back, stop the app, put
that copy back in place, and start the older image. Without a copy there is
no way back that keeps the Android TV pairings: delete `keystore.p12` and `secrets.json`, pair
the TVs again and reconnect the content sources. Each original is also kept once beside it as
`<name>.v<n>.json`, for example `devices.v2.json`, for reference; that copy leaves out the LG
and Samsung pairing keys, which are kept only encrypted now.

Only one Home Control can use a data directory, because two would overwrite each other's devices,
pairings and settings. A second one stops at startup with a message that names the host and the
process that use it, for example when a new host starts while the old one still runs, or when two
Compose projects mount the same `./data`. Stop the other one, or give each a directory of its own.
While it runs, the app holds a lock on the empty file `.lock` and notes its host and process id in
`.lock-owner`. A crash leaves nothing to clean up, and neither file needs a backup. On a network
share (NFS or SMB) the lock may not reach the other host, and where the share refuses it the app
says so in its log and starts: make sure yourself that the old one is stopped.

Edit the files under `/data` only while the app is stopped: it reads each one once and would
overwrite a change made while it runs.

An entry in `pinned.json` or `sports.json` that the app cannot use, such as a pin with a mistyped
link, a calendar without a host or an entry whose id is already taken, is skipped and named in the
log; the rest still works. A time zone or a streaming service in `sports.json` that this version
does not know is left out the same way. The file stays as it is until the next change saved in the
app, which saves without the entry. Before that change the app keeps the file once beside it as
`<name>.rejected-<time>.json`, for example `pinned.rejected-1793527200.json` (the time is in
seconds since 1970), and the log says so. To get the entry back, stop the app and copy it from
there, corrected, into the file. The app never reads that copy; delete it when you are done.

A dashboard preference in `sources.json` that this version does not accept, such as a streaming
service it does not offer, a refresh interval outside 1 to 1440 minutes or a list that was edited
into a text, is left out when the file is read and named once in the log; the household's other
choices still apply. It stays in
the file until the next change saved under **Setup → Dashboard**, which saves without it and
keeps the file as it was beside it, as `sources.rejected-<time>.json`.

## Back up, restore and move to another machine

Everything Home Control keeps is in its data directory: `./data` beside `compose.yaml`, or
`/DATA/AppData/$AppID/data` on CasaOS. The files only work together, so copy and restore the directory as a whole,
and only while the app is stopped: `devices.json`, `secrets.json` and `keystore.p12` are written one after the other,
and a copy made in between can hold a TV without its pairing key.

**Back up**, in the directory that holds `compose.yaml`:

```bash
docker compose stop
install -m 600 /dev/null ~/home-control-data.tar.gz
sudo tar --numeric-owner -cpzf ~/home-control-data.tar.gz data
docker compose start
```

Unlike a plain `cp`, `tar` keeps each file's owner and permissions. `install` makes the empty archive first, as a file
of yours that nobody else can read. Keep it private: `secret.key` is in it, so whoever has the archive can decrypt
every stored password and key, unless you set `HOME_CONTROL_SECRET` (see [Secrets](security.md#secrets)). The archive
does not hold that value, and what is stored does not open without it, so keep a copy of the value elsewhere. Do not
leave the archive beside `compose.yaml`, where `docker compose up --build` copies it into the build.

**Restore**, in the same place, with the directory that is there now moved out of the way:

```bash
docker compose stop
sudo mv data ~/home-control-data.old
sudo tar --numeric-owner -xpzf ~/home-control-data.tar.gz
docker compose up -d
```

`up -d` also starts the app where it has no container yet, as on a new machine. With Bluetooth speakers it needs
[both Compose files](bluetooth-speakers.md#running-it), here and everywhere else in this guide.

The files of an older version are upgraded at that start. Files of a newer one are refused with a message that says
so: start at least the version that wrote them.

**On CasaOS** the container is called `shield-remote`: use `docker stop shield-remote` for the first line and
`docker start shield-remote` for the last, and run the lines between them in the directory above the data directory.
This prints the data directory, there and for any other container:

```bash
docker inspect -f '{{range .Mounts}}{{if eq .Destination "/data"}}{{.Source}}{{end}}{{end}}' shield-remote
```

**Move to another machine:**

1. Make the archive on the old machine, but leave out the last line, so that the old one stays stopped. Then
   `docker compose down` removes its container, as removing the app does on CasaOS. The lock on the data directory does
   not see a second copy, and two Home Controls would each keep changes the other does not know.
2. Copy the archive to your home directory on the new machine, for example with
   `scp ~/home-control-data.tar.gz you@new-machine:`.
3. Restore it there. With Compose, do that in the directory that holds the new machine's `compose.yaml`, before the
   first start; if there is no `data` directory yet, leave out the `mv`. On CasaOS install the app first: that creates
   the container and starts it, and the restore moves the directory it made out of the way.
4. Check the owner before the restore's last line starts the app. The files belong to user 1000 with Compose and to
   root on CasaOS, and neither can use the other's. From CasaOS to Compose, hand them over with
   `sudo chown -R 1000:1000 data`; from Compose to CasaOS, with `sudo chown -R 0:0 data`. A start that cannot use the
   directory says so and names the `chown`.

What the directory holds:

| File | Without it |
| --- | --- |
| `devices.json` | No device is registered |
| `keystore.p12` | Every Android TV has to be paired again |
| `secrets.json` | The LG, Samsung and Mac pairing keys, the keystore's password, the login password, the content sources' credentials and your workflows are gone. Unless you set the keystore's password yourself, the app does not start until `keystore.p12`, which needs it, is gone too |
| `secret.key` | Nothing in `secrets.json` can be read, and the app does not start; not needed while `HOME_CONTROL_SECRET` is set |
| `sources.json` | The content sources' settings and the dashboard preferences are gone |
| `pinned.json`, `sports.json` | Your pins, and your calendars and competitions, are gone |
| `themes/` | The themes you installed are gone |

You can leave out the rest:

- `logins.json`: without it every browser logs in again.
- `youtube-quota.json`: the count of today's YouTube calls starts at zero.
- `.lock` and `.lock-owner`: each start makes them anew.
- `login-reset.done`: it only notes that `HOME_CONTROL_RESET_LOGIN=true` has done its work. Leave it out only if that
  setting is unset, or the next start removes the login password, the content sources' credentials and your workflows
  again.
- `<name>.v<n>.json`, `<name>.rejected-<time>.json` and `youtube-quota.json.corrupt-<time>`: copies for you to look at,
  which the app never reads.
- Hidden files that end in `.tmp`: left behind when the power failed during a write.

What does not travel with it:

- **The environment.** Your variables are in `compose.yaml`, or in the app's settings on CasaOS. Set the same ones on
  the new machine. If you set `HOME_CONTROL_SECRET` or `HOME_CONTROL_ANDROIDTV_KEYSTORE_PASSWORD`, the app does not
  start without the same value, and the archive does not hold it. If you keep the secret in a file, as the
  [security guide](security.md#secrets) shows, `compose.yaml` holds only its path: put the same value in
  `/etc/home-control-secret` on the new machine, with the same owner and mode, and do not generate a new one.
- **Bluetooth pairings.** They stay in the old machine's Bluetooth, so a speaker does not connect on the new one:
  **Forget** it on **Setup** and pair it again.
- **Addresses.** `devices.json` names each device by its address, so nothing changes in the same network. In another
  one, or behind a new router, Android TVs and Cast receivers are found again by themselves; **Forget** an LG or
  Samsung TV, a Mac or a network speaker on **Setup** and add it again. A source connected at `localhost`, such as
  Jellyfin on the old machine, has to be connected again at that machine's address.
- **Browser logins and phone apps.** They belong to the old machine's address. If the new one has another, log in there
  and add the app to the home screen again.

## Module switches

A module's switch is `home-control.<module>.enabled`, or `HOME_CONTROL_<MODULE>_ENABLED` as an environment variable. It
takes `true`, `on`, `yes` or `1` to switch the module on and `false`, `off`, `no` or `0` to switch it off, in any case.
Anything else stops the app at startup with a message that names the setting and its value. An empty value counts as
that too: leave the setting out to keep the module's default.

Once started, the app logs one line that says which modules are on and why, such as `Modules: androidtv on (default),
…, bluetooth off (default), …, jellyfin off (home-control.jellyfin.enabled=no), …`. If a module is
not as you set it there, your setting did not reach the app: check its spelling, and run `docker compose up -d` after
changing `compose.yaml`.

## Java options

Java sizes its heap at about a quarter of the container's memory limit, or of the host's memory without one. To
change that, set `JDK_JAVA_OPTIONS` under `environment:` in `compose.yaml`, for example to
`-XX:MaxRAMPercentage=50` or `-Xmx256m`. If the app runs out of memory, it stops with exit code 3 and
`restart: unless-stopped` starts it again, instead of running on with part of it stopped. An option in
`JDK_JAVA_OPTIONS` cannot switch that off.

With `HOME_CONTROL_SECRET` set, the app needs 384 MB of memory: turning that value into the key of the stored secrets
takes 64 MB for a moment, at each start and when the first secret is stored, and Java keeps most of it afterwards. If
the container has a memory limit (`mem_limit:` in `compose.yaml`), make it `384m` or more. Java's heap is then large
enough without an option; if you set one, leave at least `-Xmx128m`. With less memory the app does not try, and says so:

- A `secrets.json` that an older version encrypted with `HOME_CONTROL_SECRET` keeps its weaker encryption, with a
  warning in the log at each start.
- A new one is refused with the reason, so nothing that needs it can be saved.
- One that already has the stronger encryption stops the start. So does one that is still encrypted with `secret.key`
  when you set `HOME_CONTROL_SECRET`, or a `keystore.p12` from a version that made no `secrets.json` yet. Nothing is
  lost: the app starts again with more memory, and in the last two cases also once you take `HOME_CONTROL_SECRET` out
  again.

## Time zone, log and stopping

Without a time zone, the container runs in UTC: the log's times, kick-off times until you choose a zone under
**Setup**, and the hour the YouTube quota is said to reset at. Set yours with `TZ` under `environment:` in
`compose.yaml`, for example `TZ: Europe/Berlin`. The CasaOS manifests take over the time zone of the host.

Docker keeps a container's log without a limit for as long as the container exists. `compose.yaml` and the CasaOS
manifests limit it to the newest 30 MB (`logging:`, three files of 10 MB each). `docker logs` and `docker compose logs`
read it as before. If you send all your containers' logs elsewhere with `log-driver` in Docker's own configuration,
delete `logging:`, which takes precedence.

When the container is stopped, the app gives requests in flight, such as a pairing that waits for the TV, 30 seconds to
finish and then closes its connections to the devices. That usually takes a few seconds in all, but Docker kills a
container that takes more than 10, so the same files allow it 45 (`stop_grace_period`). With `docker run`, the settings
are `--env TZ=Europe/Berlin --log-opt max-size=10m --log-opt max-file=3 --stop-timeout 45`.

## Logs and log levels

`docker compose logs --since 30m shield-remote` shows what the app logged in the last half hour; add `-f` to keep
following it. On CasaOS the app's page has its logs, or use `docker logs --since 30m` with the container's name.

Once started, the app logs one line about itself, for example:

```
Home Control 0.27.0 on Java 25.0.1+8-LTS: heap up to 247 MiB, CPUs: 4, time zone Europe/Berlin, data in /data (12.3 GiB
free), SSDP searching from port 41234 and listening on port 1900, modules on: androidtv, cast, webos, …
```

A bug report that quotes it answers most of the first questions: the version, how much memory and disk are left to the
app, whether `TZ` arrived, and whether discovery could open its sockets. The [modules](#module-switches) and mDNS
discovery have a line of their own with the reasons.

While everything works the log stays quiet after that: starting something in Jellyfin or VLC on an Android TV or a Mac
logs its steps, and logins, pairings and other changes that matter to security each leave a line in [the security
log](security.md#the-security-log). Beyond that, at the default level, the log says what failed:

- a command, a play or a **Test deep link** that failed, for example `POST /devices/{id}/key/{key} for
  tizen-192-168-1-30 failed: DeviceOfflineException: Bedroom TV is not connected`: the request, the device's id, what
  kind of failure it was, in brackets the failures behind it if there were any, and the reason the dashboard showed. A
  content source that fails while a device is asked to play something from it is logged the same way;
- a play from the play sheet or a Mac that failed or found no way to the device, with the device, the route it tried
  (such as `render` or `app-link`) and why;
- a device that was connected and cannot be reached any more, with the reason, for example `Cannot reach Bedroom TV
  (tizen-192-168-1-30) since it was connected: IOException: Could not open
  wss://192.168.1.30:8002/api/v2/channels/samsung.remote.control: ConnectException`. A line that says `Lost the
  connection` often comes before it. Nearly all the retries that follow show only at DEBUG, as does a device that is
  simply off since the start;
- a dashboard row that kept Home Control waiting for more than 30 seconds, for example `Rail jellyfin/latest took 47 s
  to load`: the content source and the row's id. One slow source takes at most half of the loads that run at
  once, so the others usually go on.

A dashboard row that cannot load, a search that fails and a content source that cannot be connected in **Setup** say why
on the page; the log usually has nothing about them.

To see more of one part, raise its level with an environment variable under `environment:` in `compose.yaml`, then
run `docker compose up -d` again. `LOGGING_LEVEL_DEV_ANDRE_HOMECONTROL_ADAPTERS_TIZEN=DEBUG` logs every attempt to
reach a Samsung TV and why it failed. The last word names the part: `ANDROIDTV`, `CAST`, `WEBOS`, `TIZEN`, `UPNP`,
`SONOS`, `BLUETOOTH` or `MAC` after `ADAPTERS_`; `JELLYFIN`, `YOUTUBE`, `TMDB`, `PINNED`, `SPORTS` or `WORKFLOWS`
after `SOURCES_`; and `LOGGING_LEVEL_DEV_ANDRE_HOMECONTROL_DISCOVERY=DEBUG` for mDNS and SSDP. Remove the variable
again when you are done: DEBUG is chatty.

What is safe to paste into a bug report: Home Control keeps passwords, pairing keys, API keys and tokens out of its
log, and cuts the query off the URLs it logs (`…/stream.flac?…`), because a stream URL can carry your Jellyfin key.
The log does name your devices, their addresses on your network and your servers' host names; read the part you paste
and replace what you would rather not share. Raise only Home Control's own parts (`DEV_ANDRE_HOMECONTROL_…`), never
`LOGGING_LEVEL_ORG_APACHE_HC`: at DEBUG that library logs whole requests to your content sources, keys included.
`LOGGING_LEVEL_ROOT=DEBUG` leaves it at INFO for that reason.

## Renamed settings

Older versions used different names. They keep working, and the log says which new name to use:

| Old name | New name |
| --- | --- |
| `shield.data-dir` | `home-control.data-dir` |
| `shield.discovery-enabled` | `home-control.discovery.enabled` |
| `shield.keystore-password`, `SHIELD_KEYSTORE_PASSWORD` | `home-control.androidtv.keystore-password`, `HOME_CONTROL_ANDROIDTV_KEYSTORE_PASSWORD` |
| `shield.stale-timeout-seconds`, `shield.reconnect-*-seconds` | `home-control.androidtv.stale-timeout`, `home-control.androidtv.reconnect-*` |
| any `home-control.…-seconds` key | the same key without `-seconds`, as a duration (`3s`, `2m`); a bare number still means seconds |
| `home-control.bluetooth.scan-seconds` | `home-control.bluetooth.scan-duration` |
| `home-control.bluetooth.host-check-cache-seconds` | `home-control.bluetooth.host-check-cache-ttl` |
