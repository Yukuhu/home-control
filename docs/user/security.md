# Security

What Home Control protects, and how.

Without a login password, anyone who can reach the port can control the TV. This is deliberate
for a LAN-only tool. Set a password in **Setup → Account**, or when you connect a content source
(see [Content sources and login](sources.md#content-sources-and-login)); from then on it guards
every page. Only the login page, the icons and stylesheets it needs, and `/health` stay open;
`/health` answers just "ok", for the container's health check. The password stays until you remove it there, which is possible once no connected source needs
it. Either way, do not expose this app to the internet without putting an authenticating reverse
proxy in front of it.

A browser stays logged in for 30 days from its login, also across restarts and upgrades of the
app. Logging out ends that browser's login, and a new password ends every browser's. The browser
keeps a random token in the `HOME_CONTROL_LOGIN` cookie, which also lets it back in after hours
without a request, when Home Control has dropped its session; `/data/logins.json` keeps only a hash
of each token, which logs nobody in, so the file needs no backup. Deleting it while the app is
stopped logs every browser out at the next start; a new password does so at once.

Theme names, author metadata and validated presentation assets are public so the login page can use the chosen
theme. Importing, removing and exporting themes follows the normal login rules. Theme packages contain styling
and local images/fonts; they cannot add scripts, replace pages or access device credentials.

## Secrets

Secrets live in `/data/secrets.json`, encrypted at rest: the login password hash, the content
sources' tokens and keys, and the devices' own credentials (the pairing keys of LG and Samsung
TVs and of Macs, and the Android TV keystore's password). A device's pairing key leaves the file
when the device is forgotten on **Setup**, also while its module is switched off, and at the next
start once no registered device names it; a start with no device registered removes none. The key
is either:

- a random `/data/secret.key` created next to it the first time a secret is stored (the
  default), or
- the `HOME_CONTROL_SECRET` environment variable, if set.

**Honest limit:** with the default key file, copying the whole `/data` directory (a backup, a
migration) copies the key along with the encrypted secrets — anyone with that copy can decrypt
them. Set `HOME_CONTROL_SECRET` if that risk matters to you; a copy of `/data` alone is then
useless without it. Once you start the app with `HOME_CONTROL_SECRET` set, changing or losing
that value stops the app from starting until the original value is restored — there is no
partial recovery.

**Choose a value nobody can guess.** Someone with a copy of `secrets.json` can try values for as long as they like,
so let the machine make it up, and keep a copy where you keep your other passwords:

```bash
openssl rand -base64 32
```

Each guess costs 64 MiB of memory and three passes over it. A `secrets.json` from a version that asked for less is
re-encrypted once, at the first start of this one with the [384 MB of memory](configuration.md#java-options) that
needs. That cannot save a short value: the log warns at each start about one with fewer than 16 characters. It warns
about an empty one too, because the app then uses `secret.key`. A value in use cannot be exchanged for another. To move
to a better one, stop the app, delete `secrets.json` from `/data`, and `keystore.p12` too unless you set its password
yourself (`HOME_CONTROL_ANDROIDTV_KEYSTORE_PASSWORD`), and start it with the new value. Then set the login password,
pair the TVs again, reconnect your content sources and create your workflows again.

**Keep the value out of `compose.yaml`.** That file usually sits next to `./data`, so a copy of the folder would hold
both the secrets and what opens them, and `docker inspect` shows every variable. Give the value to the container as a
Compose secret instead: a file elsewhere on the host, which only the app's user, 1000 unless you set `user:`, may
read:

```bash
openssl rand -base64 32 | sudo install -m 400 -o 1000 -g 1000 /dev/stdin /etc/home-control-secret
sudo test -s /etc/home-control-secret && echo "The secret is in place"
```

If the second line prints nothing, the file is empty, most likely because `openssl` is not installed there: install
it and run both lines again.

In `compose.yaml`, name the secret `HOME_CONTROL_SECRET` and tell the app to read the directory it appears in:

```yaml
services:
  shield-remote:
    # everything that is there already, and:
    environment:
      SPRING_CONFIG_IMPORT: configtree:/run/secrets/
    secrets: [HOME_CONTROL_SECRET]
secrets:
  HOME_CONTROL_SECRET:
    file: /etc/home-control-secret
```

If you set `HOME_CONTROL_SECRET` under `environment:` before, put that same value in the file, and take the variable
out. A start without the secret's directory, or with a file the app may not read, fails and says so. With an empty
file a new install starts, but with `secret.key`, and warns in the log.

A stream URL that Home Control hands a device can carry your Jellyfin key. When a speaker, a Cast receiver, an LG
TV or the Bluetooth player quotes a URL in an error, Home Control removes the URL's query, whatever its scheme, and
any user name and password, and hides any `api_key`, `ApiKey` or `token` value left in the text, percent-encoded or
not, before the error reaches its log or your browser. Its own messages name a link it could not open without the
query, user name and password too, and the log names a failed play by its route, such as `render`, never by its stream
URL; see [Logs and log levels](configuration.md#logs-and-log-levels).

**Forgotten login password:** start the app with `HOME_CONTROL_RESET_LOGIN=true`. The first
start with it removes the login password, the content sources' credentials and your workflows, which
can hold passwords and tokens too, and logs that it did; the TV pairings stay. The reset runs only
once, so a setting left in place does no harm, but remove it again: only a start without it allows
another reset later. Then set a new password in **Setup → Account**, reconnect your content sources
and create your workflows again. Do not delete `secrets.json` for this: it also holds the TV pairings.

Wrong passwords are limited per address: after five within 15 minutes, that address must wait,
even with the right password. After 50 from all addresses together everyone must wait, and the login
page says that it is the whole network's attempts that keep you out, not your own. Browsers that are
logged in stay logged in. The [security log](#the-security-log) names the addresses.

## Behind a reverse proxy

Home Control speaks plain HTTP; HTTPS is a reverse proxy's job. These settings are in
[Configuration](configuration.md).

Behind an HTTPS proxy, set `HOME_CONTROL_SECURE_COOKIE=true` so the app's cookies are
marked `Secure`. If the proxy rewrites the `Host` header, also set
`HOME_CONTROL_TRUSTED_ORIGINS` to the origin your browser actually
sees, or requests will be refused as cross-site.

[Wrong passwords](#secrets) are limited per address, and behind a proxy every browser comes from the proxy's
address, so set `HOME_CONTROL_TRUSTED_PROXIES` to the proxy's IP address (several separated by
commas). Its `X-Forwarded-For` then names each browser, and its `X-Forwarded-Proto`,
`X-Forwarded-Host` and `X-Forwarded-Port` the address the browser used; without it, one
browser's wrong guesses lock every browser out. Only the
listed addresses are believed: a browser that reaches the app directly cannot claim to be
another. Configure the proxy to replace `X-Forwarded-For` rather than pass on what the browser
sent, and do not enable `SERVER_FORWARD_HEADERS_STRATEGY` or its Spring Boot 4.2 name,
`SERVER_REQUEST_HEADER_FORWARDED_STRATEGY`, which believe these headers from anyone; the app
refuses to combine either with trusted proxies. The bundled configuration keeps the legacy
strategy set to `none` for existing installations. Spring Boot rejects configurations that
set both strategy names, even when both values are `none`.

The dashboard's live updates are one long answer to `/events` that never ends, so the proxy must pass on each piece as
it comes and must not close an answer that is quiet for a while. nginx (and so Nginx Proxy Manager), Caddy and Traefik
do both as they come: the answer tells nginx not to buffer it, and the other two recognise its type. If you changed the
proxy's settings, or use another one:

- A dashboard that changes late, or only when you reload it: switch buffering off for `/events`. In nginx that is
  `proxy_buffering off` in a `location /events`, and needed only where `proxy_ignore_headers X-Accel-Buffering` keeps
  nginx from doing what the answer tells it.
- A connection that breaks again and again: let an answer be quiet for longer than Home Control's heartbeat, which comes
  every 25 seconds (`home-control.events.heartbeat-interval`). In nginx that is `proxy_read_timeout`, 60 seconds unless
  you set it. The page reconnects by itself, but shows nothing new until it has.

## The security log

Home Control writes one line to its log for each of these events, with the address the request came from:

| Event | Example |
| --- | --- |
| A login that succeeded | `Login succeeded, from 192.168.1.20` |
| A wrong password, at the login or when changing or removing the password | `Login failed: wrong password, from 192.168.1.66` |
| An address that must wait after too many wrong passwords | `Login locked for one address for 15 min: too many wrong passwords, from 192.168.1.66` |
| Everyone who must wait, after too many from all addresses together | `Login locked for every address for 15 min: too many wrong passwords in total, the last from 192.168.1.66` |
| The first password that was set; a password changed or removed | `First login password set, from 192.168.1.20` |
| A [forgotten password](#secrets) that was reset | `Login reset applied at startup, by home-control.security.reset-login` |
| A theme installed or removed | `Theme installed: "Neon" (shared-neon), from 192.168.1.20` |
| A device paired or forgotten | `Device forgotten: "Bedroom TV" (tizen-192-168-1-30), from 192.168.1.20` |
| A content source connected or disconnected: Jellyfin, TMDB, YouTube, a personal TheSportsDB key, a sports calendar, a workflow | `Source connected: Jellyfin, from 192.168.1.20` |

To see only these lines, search the log for the name of their logger, on the machine that runs the container:

```bash
docker compose logs shield-remote | grep homecontrol.security.audit
```

A browser that is still logged in, or let back in by its cookie, leaves no line.

The lines never hold a password, a code, a key or a link. Someone who guesses for hours cannot fill the log: once an
address or the network must wait, nothing more is checked and no line is written, so there are at most 50 wrong
passwords in 15 minutes, and a wait that keeps being renewed is logged once in 15 minutes. The log is all there is:
Home Control keeps no list of its own, so the lines go when Docker removes old log files, or the container.

Behind a reverse proxy the address is the browser's only once `HOME_CONTROL_TRUSTED_PROXIES` names the proxy (see
[Behind a reverse proxy](#behind-a-reverse-proxy)); until then it is the proxy's.
`LOGGING_LEVEL_DEV_ANDRE_HOMECONTROL_SECURITY_AUDIT=OFF` switches the lines off, and `WARN` keeps only wrong passwords,
lockouts, a removed password and a reset.

## A paired Mac and Jellyfin

The `mac` module is off by default. Once you switch it on and pair a Mac Media Center, and Home Control is signed in to
Jellyfin, the Mac gets some reach into Jellyfin:

- It is told the address of your Jellyfin server for devices, the server's id and Home Control's Jellyfin user id.
- It can have a Quick Connect code approved. Home Control approves it with its own Jellyfin sign-in, which signs the
  Mac's Jellyfin app in as Home Control's Jellyfin user, with that user's rights, without anyone typing a password.
- It says which Jellyfin app is its own, and Home Control believes it. If it names another device's app, that device
  loses its link until you link it again under **Jellyfin apps**; Home Control logs the move.

Home Control dials the Mac and talks only to the certificate it remembered at pairing. So all of this goes to
whatever answers at the Mac's address with the private key of that certificate: the Mac app, other software on that
Mac that can read the key, or someone who copied the key and can answer at that address. The client key that Home
Control keeps for the Mac gives much less. Its holder can speak to the Mac as Home Control: press keys (and so drive a
Jellyfin session the Mac already has), open links, name a Jellyfin server, which the Mac keeps, and show rows of its
own on the TV. It reads what the Mac tells Home Control: its name and version, whether it is on, the app in front and
what is playing, and the Jellyfin device and user it signed in as. It gets and answers the Mac's Quick Connect codes,
and the TV's requests to play or preview its tiles and to refresh its rows. When it connects, it takes Home Control's
place on the Mac, which keeps one control connection: Home Control shows the Mac as **Offline** until it dials
again and takes the place back. It gets nothing from Home Control: no approval, and none of your rows.

So the Jellyfin user that Home Control signs in as decides what a TV may do in Jellyfin. Use a user that is not an
administrator once a Mac is paired. This holds for an API key too: the Mac gets the rights of the user Home Control
names, not of the key.

Every approval that Jellyfin reports to Home Control is written to its log as an INFO line with the Mac's name and the
request's id, never the code, also when the Mac's connection closed before Home Control could answer. Jellyfin may
also approve a code whose answer never reaches Home Control in time. When Home Control's own wait runs out, an INFO
line says Jellyfin may still have approved the request, or that Home Control never asked it, but not every such case
leaves one. Jellyfin's own **Dashboard** (**Devices** and **Activity**) is the full record of what signed in.

Forgetting the Mac in Home Control stops new approvals and, while the Jellyfin module is on, removes its link to its
Jellyfin app; pairing it again does not stop approvals, as the Mac keeps its certificate. Neither removes the Jellyfin
sign-in the Mac already has: remove it in Jellyfin, under **Dashboard → Devices**.

## Allowed hosts and origins

The app only answers to host names that cannot be pointed at it by someone else's DNS
(DNS rebinding): IP addresses, `localhost`, single-label names such as `nas`, and names
ending in `.local`, `.lan`, `.home.arpa` or `.internal`. Any other name gets
`421 Misdirected Request`. If you reach it under a real domain, for example through a
reverse proxy, add that name to `HOME_CONTROL_ALLOWED_HOSTS` (or its origin to
`HOME_CONTROL_TRUSTED_ORIGINS`). An allowed host may also be given with its port or as an
address, such as `https://home.example.org:8443/`: only the name in it counts. An origin is the
address without a path. If Home Control cannot use an entry, a warning in the start log names it; one
with an `@` can hold a password, so the log shows it only as `…@…`. Changes (POST and other non-read
requests) from another site's page are refused with `403`, whether or not a login exists.

Another site's page cannot load anything from Home Control either: no script, stylesheet, image
or frame, so a site you visit cannot tell Home Control from any other server on your network or see
which themes it has. Over HTTPS Home Control refuses what such a page asks for with `403`. To a
plain HTTP address a browser does not say which site asked, so Home Control answers, and the browser
keeps the answer from the page because of its `Cross-Origin-Resource-Policy` header. A link or
bookmark that opens Home Control keeps working, and so does Google's sign-in; programs that are not
browsers are not affected. A dashboard on another address cannot show Home Control's own icon; give
it a copy.

Every page also sends a Content-Security-Policy that lets the browser run scripts only from
Home Control itself, and keeps the pages out of other sites' frames, and a Permissions-Policy
that switches off the camera, the microphone, the location and other browser features Home Control
does not use. If a reverse proxy adds security headers of its own, have it pass these through
rather than replace them.

## What the container may do

`compose.yaml` and the CasaOS manifest start the container with less than Docker gives one by default. If someone got
code of theirs to run in the app, through a flaw in it or in a library, that code could not capture the traffic of your
other devices, send traffic under their addresses, or change the app's own files:

| Setting | What it does |
| --- | --- |
| `cap_drop: [ALL]` | Takes away every right that root has beyond other users, such as capturing and forging network traffic or using other users' files. |
| `security_opt: ["no-new-privileges:true"]` | Nothing in the container can gain rights that it did not start with. |
| `read_only: true` | Nothing in the container can be changed except `/data` and `/tmp`. |
| `tmpfs: [/tmp]` | Gives Java a scratch directory in memory, which is empty after every start. |

The app needs nothing else: each release starts its image this way and stores a login password in it first. With
`docker run`, the same settings are
`--cap-drop ALL --security-opt no-new-privileges:true --read-only --tmpfs /tmp`.

**Honest limit:** such code could still do everything the app can. It could read and change all of `/data`, and
decrypt the pairing keys and tokens in it. It could also talk to everything on your LAN, control your devices, and
announce itself there as a TV. And because the container uses the host's network, it could talk to services that answer
only this machine, on `127.0.0.1`.

If your host needs one of these settings undone, do so in a file named `compose.override.yaml` beside `compose.yaml`.
Compose reads it on its own, and an update leaves it alone:

```yaml
services:
  shield-remote:
    cap_add: [DAC_OVERRIDE]
```

- **Root over a directory of another user** (`user: "0:0"`, and the app says it may not read and write `/data`):
  better hand the directory over with `sudo chown -R 0:0 data`; otherwise `cap_add: [DAC_OVERRIDE]`.
- **A port below 1024** in `SERVER_PORT`: `cap_add: [NET_BIND_SERVICE]` together with `user: "0:0"`.
- **A Java option that writes a file**, such as a heap dump: have it write to `/data`.
- **Docker does not start the container** and names one of these settings: `read_only: false` or
  `security_opt: ["no-new-privileges:false"]` switches that one off. To get all of Docker's default rights back, delete
  the `cap_drop` line in `compose.yaml`.

On CasaOS, change the manifest before you import it. An app that is installed already keeps the settings it was
installed with.

The two variants for [Bluetooth speakers](bluetooth-speakers.md) keep Docker's defaults. They run as root and need at
least `DAC_OVERRIDE` to reach the audio socket of the host's user, and what else BlueZ and the audio server need has yet
to be tried on a machine with a Bluetooth adapter. More than that, root on the host's D-Bus can take over the host; see
[What this variant may do to the host](bluetooth-speakers.md#what-this-variant-may-do-to-the-host).

## What content sources may connect to

Jellyfin, TMDB, YouTube, TheSportsDB, sports calendars and workflows fetch from the network
on the server. They never connect to this machine's wildcard address, its link-local network
(where cloud metadata services live) or a multicast address, and every connection goes to the
address that was checked, so a DNS answer cannot change between the check and the connection.
Your LAN is allowed, so a calendar or workflow on your NAS works.

This machine itself (loopback) is allowed for Jellyfin, which often runs next to Home Control.
For the others it is off unless you turn it on, for example to reach a local mirror:

| Source | Setting |
| --- | --- |
| TMDB | `HOME_CONTROL_TMDB_ALLOW_LOOPBACK` |
| TheSportsDB | `HOME_CONTROL_SPORTS_THESPORTSDB_ALLOW_LOOPBACK` |
| YouTube and Google sign-in | `HOME_CONTROL_YOUTUBE_ALLOW_LOOPBACK` |
| Sports calendars | `HOME_CONTROL_SPORTS_CALENDAR_ALLOW_LOOPBACK` |
| Workflows | `HOME_CONTROL_WORKFLOWS_ALLOW_LOOPBACK` |

Redirects are not followed, except by calendars, which check every hop again, and by
workflows, which follow one only within the same server. A calendar on the internet may not redirect
into your network: its server could otherwise make Home Control open any address there, such as your
router's. If a calendar really moved to your LAN, add its LAN link instead.
