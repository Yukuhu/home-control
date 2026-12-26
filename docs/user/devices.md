# Devices

Pairing and using the devices Home Control controls. Bluetooth speakers have their own guide: [Bluetooth speakers](bluetooth-speakers.md).

## Pairing

1. Open `/setup`.
2. Pick your Shield from the discovered list, or type its IP address.
3. The TV displays a six character code. Type it in and submit.

Pairing can be repeated for several devices — each one appears as its own chip in the
device strip on the dashboard.

**Forget** next to a device on **Setup** removes it. Home Control asks first and names the device, because you have
to connect a forgotten device again before you can control it.

Each chip says how its device is reached:

| Status | What it means |
|---|---|
| **Connected** | Home Control controls the device. |
| **Connecting…** | It is trying to reach the device. |
| **Offline** | The device does not answer: it is switched off, asleep or not on the network. A Bluetooth speaker is offline while it is not connected to the server, also when it is on: playing something on it connects it. A device whose module is switched off is offline too. |
| **Needs pairing again** | The pairing no longer works: the device refused it, or another device has its address now. An LG TV that waits for your answer on its own screen says so here. |

**Pair again** on such a chip, and in its remote, opens the device in the list on **Setup**, which says where to
pair it:

- If the device is still at the address shown there, pair it at that address, and do not forget it first: it stays the
  same device, with its name and everything merged into it.
- If its address has changed, do not pair at the old one: another device that has that address now would take its
  place. An Android TV comes back by itself once it is switched on, or when you pair it at its new address (see below).
  Forget an LG or Samsung TV or a Mac, and pair it at its new address. Do the same with an Android TV that was reset as
  well: Home Control cannot recognise that one.
- Forget a Bluetooth speaker, then pair it anew.

The app stores its Remote v2 client certificate in `data/keystore.p12` and its
paired-device registry in `data/devices.json`. **The certificate is the pairing
credential** — losing it means the Shield must be paired again. The keystore's password is
generated with it and kept encrypted in `data/secrets.json`, unless you set
`HOME_CONTROL_ANDROIDTV_KEYSTORE_PASSWORD`; then keep that value stable. A certificate is
written to the keystore only once a pairing succeeds, and each start removes those that no
Android TV in `data/devices.json` uses, so a mistyped address leaves nothing behind. While
`data/devices.json` does not exist, a start removes none. Keep the whole data directory mounted
persistently, and restore the two files together. LG and Samsung TVs' pairing keys are kept in
`data/secrets.json` too.

An Android TV that was switched off or lost the network is reconnected as soon as it announces
itself over mDNS again, instead of at the next retry, which can be up to a minute away.

An Android TV that no longer accepts Home Control's certificate (it was reset, or its pairing
was removed on the TV) shows **Needs pairing again** until you pair it again from **Setup**. A
Shield that is still starting up can turn connections away in the same way, so Home Control
decides this only after five refusals in a row that span at least a minute. A TV that turned them
away for longer comes back without pairing: Home Control tries it again, with its old
certificate, when it announces itself, after two minutes, and then ever more rarely, up to an
hour apart. A device at that address with another certificate than the paired one shows
**Needs pairing again** at once, and is not tried again.

An Android TV whose address changed (a DHCP renewal, a new router) is followed there. Android
TVs announce themselves over mDNS. When one does at an address where no Android TV is
connected, Home Control tries each paired one it cannot reach at its own address there, with the
certificate the TV presented when it was paired. A paired TV whose connection drops, or cannot
be made, is also tried at each address an Android TV announced itself at, at most once every
five minutes at each: a TV often announces its new address before its old connection is seen
dead. The one that answers with its certificate is moved to the new address and reconnected,
and keeps its chip, its name and what belongs to it, such as its Cast entry and its Jellyfin
link. A TV there with another certificate changes nothing. A TV added by a host name (such as
`shield.lan`) keeps it while the name points to the address the TV announces itself at. Until
the TV announces itself, it shows **Offline**, or **Needs pairing again** if another TV took its
old address; it then comes back without being paired again. This needs mDNS, so `network_mode: host`.

Without mDNS, pair the TV again at its new address. Home Control recognises it by the same
certificate, so the pairing lands on the device you already have instead of adding a second
one, in the same way. A TV added by a host name keeps it while the name points to the address
you pair it at; one added by its address and paired again at a host name that points there takes
the name. A device that was reset presents a new certificate: paired again at the
address it is registered at, it keeps its entry there, and its name unless you type another. Once
Home Control has a TV at its new address, another TV paired at the old one becomes a device of its
own; before that, it takes the TV's place, and its name unless you type another. A DHCP reservation
for the TV in your router keeps its address from changing at all.

The app in front is shown on the device's chip in the device strip. An Android TV reports it by its
package name, which Home Control turns into the app's name for well-known apps, such as **Netflix**,
and into **Home screen** for the TV's launcher; any other app shows its package name. Remote v2 does
not expose a reliable way to derive a launchable deep link from that package — see
[Opening links on a device](#opening-links-on-a-device) for how to start an app from the remote instead.

## On your phone

The dashboard at `/` shows rails of content from every connected source; tap a tile to see
how it will play and on which device before committing. The remote for the currently selected
device opens from its **Remote** button in the device strip. On a desktop it opens beside
the library; on a phone it opens on top of the page. Press Escape or use the close button to
return to browsing. It shows the device's status, and its volume as a percentage of the device's own
range unless the device does not report one. If you choose another device beside an open remote, that
device's remote opens.

The dashboard opens on the device you last chose in this browser: by its chip, by pairing it, or by an address that
names it, like the one below. So the phone in the bedroom keeps opening on the bedroom's TV. Each browser remembers its
own choice, in a cookie that holds the device's id only, for 30 days after you last opened the dashboard; logging out
leaves it. A browser that has chosen none yet, or whose device you have forgotten, opens on the device you paired last.

To go straight to one device's remote, bookmark its address: `/remote/` and the device's id, for example
`http://192.168.1.20:8080/remote/tizen-192-168-1-30`. It opens the dashboard with that device chosen and its remote
open. The id is what the dashboard's address shows after `device=` once you tap the device's chip. It stays the same
until you forget the device or merge it into another one. After that the address says that there is no such device; it
never opens another device's remote.

Hold an arrow, **Vol +**, **Vol −**, **Rewind** or **Fast forward** and it repeats, a little more than six times a
second, until you let go or slide off the button. While the device has not yet answered the last press, the repeats are
left out, not saved up, so it stops when you do. Every tap counts, however fast you tap.

The remote drawer has a **Touchpad** mode alongside the usual buttons: tap the pad for OK,
swipe to move (a longer swipe sends more steps, up to four at once), and hold for a long press
where the device supports one. The choice between Buttons and Touchpad is remembered per
browser.

To install Home Control on a phone or tablet's home screen, open **Setup** and use the
**Install app** link, which leads to **A home on your home screen** — the exact wording of the
browser's own prompt depends on the browser. Over plain HTTP the installed icon opens the
dashboard like a bookmark; offline support and the installed app's own icon need HTTPS,
typically through a reverse proxy. With it, the app shows its offline page while the server
cannot be reached, also while the proxy answers that the server is down.

An open dashboard follows the devices and rails live. A rail that refreshes in the background
stays where you scrolled it, also behind search results, and the item you had focused with the
keyboard stays focused, also after you close its play sheet. The same goes for all rails when their
list changes, for example because someone edited a workflow. A rail whose items did not change is not
redrawn at all. If you press **Retry** on a rail that could not load and it fails again, a message
says why. If it works and you pressed it with the keyboard, the rail's first item gets the focus and
scrolls into view, so the keyboard goes on from there.

Messages about what you pressed appear at the bottom of the page, or of the remote on a phone, and a
screen reader reads them out. A message goes by itself after four seconds, but not while the mouse
pointer or the keyboard focus is on it. One that offers another way to play something stays until you
use it, close it with **✕**, or do something that brings the next message. Once you use it, the message
says **Starting playback…** until the device has answered. If you have opened the next play sheet
before the device has answered the last play, that sheet stays open: the message appears at the top of
the sheet, and starts with the title it is about. On the page it starts with the title too if
you have started another one by then.

When the server restarts, the page reconnects by itself, waiting up to 30 seconds between tries,
and stays logged in. If its login ended meanwhile (a new password set in another browser), it goes
to the login page and back to the same page afterwards.

A page you have not looked at for 30 seconds, in a background tab or on a locked phone, closes its
connection. Once you see it again it reconnects and shows the current state; until then its header
says **Reconnecting…**. The same happens when the connection dies unnoticed, for example because a
phone changed networks: the page notices after about a minute without a word from the server.

The **Setup** page groups devices, content connections, dashboard preferences, and app
installation with section navigation. Forms stack on smaller screens and have visible labels.
After each change the page returns to the section it was made in and says there what was done,
or why it was not. A pairing that failed says so above the pairing forms; reloading the page does not
ask the device again. A button that has to wait for a device or a service, such as **Pair** or
**Test connection**, says so until the answer arrives, and is sent only once.

The **Theme** selector in the header switches every page between Default, Cyberpunk and
your installed themes. Your choice is remembered per browser, and other open tabs follow
along. Default and Cyberpunk are always available. **Setup → Appearance** lets you export,
install and remove custom themes; see [Themes](themes.md) for sharing and recovery.

Keyboard shortcuts on a desktop browser work when nothing on the page is focused: arrow keys and Enter drive the D-pad,
Backspace is Back, Space is Play/Pause, `h` is Home and `m` toggles mute, aimed at whichever device is selected. They
are for a device with a remote: on the page of one that takes no remote keys, such as a Chromecast or a speaker, the
arrows and Space scroll the page. **Retry** goes away once it has worked, and **Search YouTube** once it has an answer.
If you pressed one with the keyboard, what came in its place is focused then, even if that is only a message, so your
next key does not go to the device; after a click nothing is focused, and the shortcuts work. The same goes for the
remote beside the page: opened or closed with the mouse, it leaves nothing focused, and with the keyboard, the focus
goes into it and back to **Remote**. While the play sheet is open, no key goes to the device, not even while the sheet
waits for it to start something. The arrows and Backspace also work while one of the remote's keys, such as **OK** or
**Vol +**, is focused, for example after you clicked it; Enter and Space press that key. A held arrow repeats like a
held button of the remote, and any other held key counts once. The touchpad takes the arrows, Enter and Space (both OK)
while it is focused, by the same rule.

## Opening links on a device

Paste an `https://` link into the **Open a link on this device** box and press Play. The
device opens whichever app claims the link — for example a YouTube watch URL starts in the
YouTube app. The app cannot tell whether the target app is installed: if nothing happens on
the TV, install the app or open the link another way.

## Cast devices

Chromecasts, TVs and speakers with Google Cast — including the Shield's built-in Cast — need
no pairing.

- Open **Setup**. Receivers found on the network appear under **Ready to add**; press **Add**.
- A receiver at the same address, or with the same name, as a paired Android TV is added to
  that TV automatically, so the Shield shows up once with remote keys *and* Cast volume.
  A receiver matched only by name is left alone when another device also has that name or
  that address: it stays under **Ready to add**, and **Add** makes it a device of its own.
- If that guess is wrong, use **Split** on the device, or **Merge devices** to join two
  entries. What you split off becomes a device of its own, named for example
  *Living Room TV (Google Cast)*. An Android TV pairing always stays with its own entry: merge the Cast entry into
  the TV, not the other way round.
- A Cast device's drawer has a volume slider, **Pause**, **Play**, **Mute**, **Unmute** and
  **Stop casting**. **Pause**, **Play** and **Stop casting** act on whatever is casting, also when
  a phone started it. When there is nothing to pause, or the app says that what it plays cannot be
  paused (a live stream, usually), a message says so. A TV that is a
  [Wi-Fi speaker](#wi-fi-speakers-dlnaupnp-and-sonos) as well has one set of buttons: **Pause**
  goes to the side that plays, **Play** to the side that is paused.
- Paste a direct media link (`.mp4`, `.m4v`, `.mkv`, `.webm`, `.m3u8`, `.mpd`, `.mp3`, `.m4a`,
  `.aac`, `.flac`, `.ogg`, `.wav`) into **Open a link on this device** to play it with Google's
  Default Media Receiver. The receiver downloads the URL itself, so it must be reachable from
  the TV or speaker. On a device that can also open app links (an Android TV) the app link is
  tried first; split off its Cast entry if you want to cast such links instead.
- The device strip shows what a Cast device is playing, including casts started from a phone.
- Cast discovery needs `network_mode: host`, like Android TV discovery. Cast groups are not
  shown yet.
- A receiver whose address changed (DHCP renewal, a new access point) is picked up
  automatically the next time it announces itself over mDNS: the paired device is reconnected
  at the new address, with nothing to redo in Setup, also when another receiver has its old
  address now. **Setup** then shows the new address; a device that has other connections as well,
  or was added by host name, keeps what it has there. A receiver that comes back after an outage
  is reconnected as soon as it announces itself, instead of at the next retry.
- Switch the whole Cast module off with `HOME_CONTROL_CAST_ENABLED=false`. Timings live under
  `home-control.cast.*` in `application.yaml`.

## Smart TVs (LG webOS, Samsung Tizen)

LG and Samsung TVs are paired by accepting a request on the TV itself.

- Open **Setup**. TVs found on the network appear under **Find a device**; press **Pair**, or
  enter the TV's address under **Add another device by address**, with the TV's brand as the
  **Device type**.
- The TV shows a prompt ("allow Home Control"). Accept it with the TV remote. The setup page
  waits for your answer — up to 60 seconds for LG, 30 seconds for Samsung — and then opens the
  dashboard for the new TV. Declining shows "declined" and stores nothing.
- A TV at the same address as an already registered device (for example its Cast receiver) is
  added to that device instead of appearing twice.

What works on each brand:

| | LG webOS | Samsung Tizen |
|---|---|---|
| Remote keys (d-pad, OK, Back, Home, Menu, media keys) | yes | yes |
| Volume up / down / mute | yes | yes |
| Absolute volume slider | yes | no |
| Inputs (HDMI …) listed in the drawer | yes | no — use the TV's Source button |
| Power off | yes | yes |
| Power on | Wake-on-LAN | Wake-on-LAN |
| YouTube video link | opens that video | opens that video (DIAL) |
| Netflix title link | opens that title (firmware permitting) | opens the Netflix app only |
| Prime Video link | opens the app | opens the app, if installed |
| Other web links | open in the TV browser | refused |

**Older Samsung TVs.** A Samsung TV from 2018 or later gives Home Control a token when you choose **Allow**, and
takes the remote's keys over TLS on port 8002. TVs from 2016 and 2017 may know no tokens, and then take the keys only
unencrypted, on port 8001. Home Control asks the TV which of the two it is when you pair it, and remembers the answer.
A TV with a token is never controlled unencrypted, not even when it does not answer on port 8002. No real TV from 2016
or 2017 has been tried with this yet, only a simulated one, so it may not work with yours. If such a TV stops
connecting after an update of its own software, pair it again from **Setup**: Home Control asks it anew.

**Switching a TV on.** Power sends a Wake-on-LAN packet. The TV must allow it: on LG enable
"Turn on via Wi-Fi" or "Mobile TV On"; on Samsung enable "Power On with Mobile" (network
standby). The TV's MAC address is learned automatically while the TV is on; if it is not, type
it into the device's **Wake-on-LAN MAC** field on the setup page. On a host with several
networks set `home-control.wake-on-lan.broadcast-address` to the subnet broadcast
(e.g. `192.168.1.255`).

**Test deep link.** Each device that opens app links has a **Test deep link** button on the
setup page. It opens a YouTube test video and reports what the device told us: LG, Android TV
and Cast report the app in front as it changes; Samsung is polled and only recognises YouTube,
Netflix and Prime Video (and some models not even those). No device reports *which* video
plays, so always check the screen.

**Networking.** Discovery uses SSDP (UDP 1900 multicast) and Wake-on-LAN uses UDP broadcasts;
both need `network_mode: host`. On bridge networking pair by address; switching the TV on may
not work. An LG TV is reached over TLS on port 3001, so its pairing key crosses the network
encrypted. Only a TV that refuses connections on that port, as older firmware without it does, is
reached on the plain port 3000. When port 3001 does not answer at all, for example because a firewall
drops its packets, the TV shows **Offline**: let port 3001 through.

Switch a module off with `HOME_CONTROL_WEBOS_ENABLED=false` or `HOME_CONTROL_TIZEN_ENABLED=false`.
Its TVs stay registered, with their pairing keys encrypted in `data/secrets.json`; **Forget** on one
of them removes its key too.
An LG TV that forgot this server (a factory reset, or Home Control removed from its list of connected apps) shows
**Needs pairing again** and asks on its own screen whether to allow Home Control. Accept it there with the TV remote
and the TV is connected again: nothing to do on **Setup**. Home Control waits for the answer for 60 seconds
(`home-control.webos.pairing-timeout`). When nobody accepts, it stops trying to reach the TV, so the question does not
come back by itself; pair the TV again from **Setup**. A Samsung TV cannot tell "forgot this server" apart from "still booting":
it simply does not answer, so the device shows **Offline**, keeps its pairing and is retried
at growing intervals of up to 5 minutes — each retry may put the Allow prompt back on the TV
screen. Only choosing **Deny** on the TV makes a Samsung device show **Needs pairing again**. If the prompt keeps
reappearing, choose Allow once or pair the TV again from **Setup**.

## Mac Media Center (preview)

Mac Media Center itself has no public release yet: [its repository](https://github.com/Yukuhu/Mac-Media-Center)
builds the Mac app and a command-line simulator. This section is for testing with a development build; the module
stays off by default until the Mac app's first public release.

A Mac connected to the TV and running Mac Media Center is added by its address and paired by
pressing OK on the Mac's remote. The module is **off by default**; switch it on with
`HOME_CONTROL_MAC_ENABLED=true`.

- Open **Setup**, open **Add another device by address**, choose **Mac Media Center** as the
  **Device type** and enter the Mac's IP address.
- The Mac asks whether to allow Home Control. Press OK on the Mac's remote; the setup page waits
  up to 60 seconds and then opens the dashboard for the new device. Declining stores nothing.
- Reserve the Mac's address in your router (a DHCP reservation). A paired Mac is only ever
  reached at the address it was paired at; Home Control does not follow it to a new one. If the
  address changes anyway, forget the old device on **Setup** and pair the Mac at its new address.
- The Mac listens on port 47800 and is reached over TLS only; a firewall between Home Control
  and the Mac must allow that port. At pairing Home Control remembers the Mac's certificate and
  from then on talks only to a Mac that presents the same one. The Mac's pairing key is kept in
  `data/secrets.json`, like the TVs' keys, also while the module is switched off; **Forget** on
  **Setup** removes it.

What Home Control supports: remote keys (d-pad, OK, Back, Home, media keys), links (the Mac
decides which app opens each one), and the app in front and what is playing (title, position,
duration).

Home Control's rows on the TV: the Mac's home screen shows the dashboard's rows in the same order, and OK on a tile
plays it on that Mac, never on another device. A held OK offers the other choices the Mac has, such as playing from
the start. Artwork comes straight from each source (Jellyfin's address for devices, YouTube's image host); a tile
without such artwork shows its title only. The Mac can read every row, YouTube subscriptions included, and start
playback on itself. Home Control sends the rows to whatever answers at the Mac's address with the private key of the
certificate it remembered, so forget a Mac you no longer use on **Setup**: Home Control then stops reaching it. The
Mac's pairing key lets its holder speak to the Mac as Home Control: press keys, open links, name a Jellyfin server,
show rows of its own on the TV, read what the Mac reports (its name and version, whether it is on, the app in front,
what is playing, and the Jellyfin device and user it signed in as), and get and answer its Quick Connect codes and the
TV's requests for those rows. Connecting, it takes Home Control's place on the Mac: Home Control shows the Mac as
**Offline** until it dials again and takes the place back. It gets nothing from Home Control itself: neither its
rows nor a Jellyfin approval.

Jellyfin on the Mac: when Home Control is signed in to Jellyfin, the Mac signs in to Jellyfin without anyone typing.
Home Control tells it the server and approves its Quick Connect code with its own Jellyfin user. The address it tells
the Mac (Setup's Jellyfin **Address for TVs and speakers**, or the **Server address** when that is empty) must be one
the Mac can open: a loopback address or a bare name (such as a Docker service name) tells the Mac nothing, and Home
Control logs one WARN about it. Once the Mac is signed in, **Jellyfin apps** shows its Jellyfin app linked to the Mac,
and OK on a Jellyfin tile plays it in Jellyfin on the Mac. Only that linked app counts: another Jellyfin app on the
Mac, such as a browser tab signed in as Home Control's user, is not played to in its place. When Jellyfin is not open
on the Mac, Home Control opens it, wakes the Mac's display if needed, and then plays, unless the address is one the Mac
cannot open: then a Jellyfin tile plays only while Jellyfin is already open there, in the linked app or, while the Mac
has no link, in any Jellyfin app that Jellyfin lists at the Mac's address or under its name. A Mac that is not signed
in yet shows its code on the TV and signs in first. If Jellyfin is not ready within 12 seconds, the TV says so and
Jellyfin stays open, so OK now goes to Jellyfin: to play, go back to the home screen with Home and press OK on the tile
again. Forgetting the Mac on **Setup** removes its link, while the Jellyfin module is on; the Mac stays signed in to
Jellyfin until you remove it there, under **Dashboard → Devices**. What this lets a Mac do in Jellyfin is in
[Security](security.md#a-paired-mac-and-jellyfin).

Not yet: volume.

**A new Mac identity means pairing again.** When the Mac gets a new identity (Mac Media Center's
data was deleted, or the Mac was set up again) or forgets this server, the device shows
**Needs pairing again** and Home Control stops trying to reach it. Pair it again from **Setup** at the same
address; the device keeps its place. The Mac's pairing prompt shows the address of the server
asking to pair: if you did not reset or reinstall Mac Media Center, check that it is Home
Control's address before pressing OK.

## Wi-Fi speakers (DLNA/UPnP and Sonos)

Speakers (and TVs or AV receivers with a DLNA renderer inside) are found over SSDP — UDP 1900
multicast, so the container needs `network_mode: host`.

- Open **Setup**. Renderers and Sonos rooms appear under **Ready to add (no pairing needed)**;
  press **Add**. A renderer inside a TV that is already registered (same address)
  is merged into that TV automatically as soon as it is discovered — no Add needed. A
  renderer or Sonos room only ever joins a device at its own address, never one that merely
  has the same name, and **Merge devices** refuses to move it into a device at another
  address, because it would then be reached at that device's address.
- Sonos rooms appear once by room name; the partner of a stereo pair, subs and surrounds are
  part of their room, not devices of their own. Any one announcing player lists the whole
  household.

What works:

- Play a direct link (`.mp3`, `.flac`, `.m4a`, `.ogg` …) or a Jellyfin track — the play sheet
  names the route "Stream directly to this device (DLNA/UPnP)". Cast still wins on a device
  that is both a Cast receiver and a renderer.
- Pause, Play and Stop, the volume slider and mute in the device drawer.
- Now playing (title, position, duration), including playback started from another app.
- Sonos grouping from the drawer: **Join** another room's group or **Leave group**. Playing on
  a grouped room plays on its whole group; volume stays per room.
- Jellyfin adds **Recently played music** and **Latest music** rails.

Limits:

- The speaker fetches the stream itself, so it must reach the URL. For Jellyfin set the address
  TVs and speakers should use when connecting Jellyfin (the setup page shows "TVs and speakers
  use …").
- A speaker that lists its formats (ConnectionManager) is only sent those; anything else is
  refused with "cannot play <type>". A speaker that does not list them is sent every stream, and
  may then stay silent or report its own error.
- Now playing refreshes every 2 s while something plays and every 10 s when idle (speakers are
  polled; UPnP eventing is not used).
- Bonded Sonos speakers show as one room; group volume, queues and Sonos music services are not
  supported.
- Two renderers on one IP address are not supported.
- Device descriptions are only read from the registered speaker's own address (and must name
  its UDN), and its control addresses must be on that same host. A renderer or Sonos room whose
  IP address changed stays offline until you forget it and add it again on **Setup**, also when
  another speaker answers at its old address. Of a Sonos household, only the announcing player
  itself is merged automatically; the other rooms it lists wait for **Add**.

Switch a module off with `HOME_CONTROL_UPNP_ENABLED=false` or `HOME_CONTROL_SONOS_ENABLED=false`
(without the Sonos module, Sonos players show up as plain UPnP renderers).

## Bluetooth speakers (optional)

Home Control can play music on Bluetooth speakers paired with the machine it runs on. It plays
the stream itself with `mpv`, through the host's PipeWire or PulseAudio — the speaker never talks
to the network directly. The module is **off by default**; it needs a host with BlueZ, a
Bluetooth adapter and an audio server (a Raspberry Pi class machine works; most NAS boxes do
not).

- Start it with `docker compose -f compose.yaml -f compose.bluetooth.yaml up -d --build`, or with
  `casaos/docker-compose.bluetooth.yml` on CasaOS (instead of the default manifest, not alongside it).
  The image tag `latest-bluetooth` alone is not enough: the container also needs the mounts and
  rights that these files give it.
- Pair a speaker on **Setup → Bluetooth speakers**: put it into pairing mode, **Scan for
  speakers**, then **Pair and add**.

What works: direct audio links (`.mp3`, `.m4a`, `.aac`, `.flac`, `.ogg`, `.wav`) and Jellyfin
music; Pause, Play and Stop, the volume slider and mute; now playing (title, position, duration).
Radio playlists (`.m3u`, `.pls`) do not play: use the address of the stream itself if it ends in
one of these.

Limits: audio only, no video; the *server* must be able to reach the stream URL (not the
speaker); the speaker's hardware volume is not changed, only mpv's own; music stops the moment
the speaker disconnects, or you disconnect it on the setup page, so it never continues on the
host's own audio output; one stream per speaker (no simultaneous playback on the same speaker).

See [Bluetooth speakers](bluetooth-speakers.md) for the full host checklist and every failure mode's fix.

## Discovery does not work

[Troubleshooting](troubleshooting.md#my-device-does-not-show-up) goes through the usual reasons: a
firewall, Docker Desktop, mesh Wi-Fi, VLANs. This section is about which network mDNS listens on.

mDNS is multicast and does not cross a Docker bridge network. Either run with
`network_mode: host` as the bundled compose file does, or add the device by address.

The start log says where mDNS discovery listens, for example
`mDNS discovery on 192.168.1.20 (eth0, the interface the host routes multicast through)`.
Unless told otherwise, discovery listens on the interface the host sends multicast through, never
on a loopback, link-local or VPN tunnel address, even where the host's name resolves to `127.0.1.1`
as on Debian, Ubuntu and Raspberry Pi OS. A host with no route for multicast (a network without a
gateway, or a VPN holding the route) listens on its name's address, or else on another of its
interfaces: a private network first, and a bridge kept for containers or virtual machines, such as
`docker0`, only when there is nothing else. When it cannot start, the log says
`Could not start mDNS discovery (…); use manual entry`, with the reason in the brackets.

After a power cut the server is often up before the router has given it an address. So while discovery could not start,
or listens on such a bridge only because there was nothing else, Home Control looks again every 30 seconds. It does so
too while the interface you named (see below) has only a `169.254` address, which network cards often give themselves
until the router answers. Once your network is there, discovery starts on it and the log names it, in a line like the
one above. Nothing has to be restarted.

Home Control knows such a bridge by the name that Docker and the like give it. If you gave a Docker network's bridge a
name of your own, such as `br-media`, name your own network as described below; otherwise discovery may stay on that
bridge.

When the logged interface is not the TVs' network (a VPN, a Docker bridge, a second network
card), name the right one: set `HOME_CONTROL_DISCOVERY_INTERFACE` to its name, such as `eth0`, or
to the host's address on it, under `environment:` in `compose.yaml`, or in the app's environment
variables on CasaOS. While the value names nothing the host can listen on, discovery is off and
the log says why.
