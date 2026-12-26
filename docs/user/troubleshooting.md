# Troubleshooting

- [My device does not show up](#my-device-does-not-show-up) on **Setup**
- [What a device's status means](#what-a-devices-status-means)
- [Play fails](#play-fails)
- [The log](#the-log)

Bluetooth speakers have [a table of their own](bluetooth-speakers.md#failure-modes).

## My device does not show up

Devices announce themselves on the network in two ways, and Home Control listens for both. Which one your device uses
says where to look:

| Device | Found over | Can be added by address on **Setup** |
|---|---|---|
| Android TV, Shield | mDNS, UDP 5353 | yes |
| Cast receivers | mDNS, UDP 5353 | no |
| LG and Samsung TVs | SSDP, UDP 1900 | yes |
| DLNA/UPnP and Sonos speakers | SSDP, UDP 1900 | no |
| Mac Media Center (off until you switch its module on) | not searched for | yes, always |

Both ways use multicast, which networks and firewalls drop far more often than ordinary connections. So a device that
stays away from the list can often still be controlled: **add it by address**. Go through this list first:

1. The device is switched on, not in standby, and in the same network as the machine Home Control runs on, not in the
   guest Wi-Fi.
2. It is not in your list of devices already. A Cast receiver or a speaker inside a TV you have paired joins that TV
   instead of being listed.
3. Its [module](configuration.md#module-switches) is on. The line with `Modules:` in the start log lists them.
4. The container runs with `network_mode: host`, as in the bundled `compose.yaml`. Multicast does not cross a Docker
   bridge network.
5. The log names the right network for mDNS, or says why it could not start. See
   [Discovery does not work](devices.md#discovery-does-not-work).
6. Give it a minute: Home Control searches over SSDP once a minute. It takes about as long to notice a network that came
   up after it had started, as after a power cut.

If the device is still missing, one of the following is the usual reason.

### The host's firewall

With `network_mode: host` the host's own firewall applies to Home Control, and Docker opens no ports in it. Home
Control needs these to come in from your network:

| Port | For |
|---|---|
| TCP 8080, or your `SERVER_PORT` | the page itself |
| UDP 5353 to 224.0.0.251 | mDNS: Android TV and Cast |
| UDP 1900 to 239.255.255.250 | SSDP: what TVs and speakers announce |
| UDP from the devices to a port that changes with every start | SSDP: their answers to a search |

The last row is the one that is usually missing. The question goes to a multicast address and the answer comes from
the device's own, so a firewall that lets answers in does not recognise it as one. Allow UDP from your own network
instead. Put your network in place of `192.168.1.0/24`:

```sh
# ufw (Ubuntu, Debian)
sudo ufw allow proto udp from 192.168.1.0/24 to any
sudo ufw allow proto tcp from 192.168.1.0/24 to any port 8080

# firewalld (Fedora, openSUSE, RHEL)
sudo firewall-cmd --permanent --add-rich-rule='rule family="ipv4" source address="192.168.1.0/24" protocol value="udp" accept'
sudo firewall-cmd --permanent --add-rich-rule='rule family="ipv4" source address="192.168.1.0/24" port port="8080" protocol="tcp" accept'
sudo firewall-cmd --reload
```

That lets every device in your home network reach every UDP service on the host. If that is too much for you, allow
only UDP 5353 and 1900, which ufw does by default: TVs and speakers are then found only when they announce themselves,
which can take a while.

### Another program holds port 1900

Media servers and other smart home software use SSDP too. Most share the port. One that does not leaves this line in
Home Control's start log when it was there first:

```text
Not listening for SSDP announcements (Address already in use); periodic searches still run
```

TVs and speakers are still found, by the search once a minute. Only their own announcements are missed, so one that
was just switched on can take up to a minute to appear. `sudo ss -ulpn 'sport = :1900'` on the host names the program.
Switch its DLNA or SSDP server off if you do not need it, then restart Home Control, which tries the port only when it
starts.

`SSDP search is unavailable (…); add smart TVs by address` is worse: no search can be sent at all, and the reason is
in the brackets.

### Docker Desktop on macOS or Windows

Docker Desktop runs containers in a virtual machine, and multicast from your network does not reach it,
`network_mode: host` or not. No device is found there, and Wake-on-LAN cannot switch a TV on. In `compose.yaml`, put
`ports: ["8080:8080"]` in place of `network_mode: host`, as the comment below that line says, and add your TVs by
address. Cast receivers and Wi-Fi speakers can only be found, so they need Home Control on a Linux machine: a Raspberry
Pi, a NAS or a small PC. A virtual machine does too if its network adapter is bridged to your network rather than behind
NAT.

### Mesh Wi-Fi, access points and switches

- **Guest network, client isolation** (also "AP isolation" or "wireless isolation"): devices cannot reach each other
  at all. Put the device in the main network, or switch the isolation off. Adding by address does not help here.
- **IGMP snooping:** a switch or access point that passes multicast only to those who asked for it, and forgets them
  after a few minutes when nothing in the network asks again. A typical sign is that TVs and speakers are found soon
  after a start and later not any more. Switch on the "IGMP querier" of the router or of one switch, or switch the
  snooping off. mDNS should not be affected, so Android TVs and Cast receivers may well be found while LG TVs, Samsung
  TVs and speakers are not.
- **Mesh systems** may pass on multicast poorly between their nodes. Connect the machine Home Control runs on by cable
  to the main node, and try the device near the same node.

### VLANs

Multicast stays in its own network, so Home Control finds nothing in another VLAN. What helps:

- **Add the device by address.** The router must let the host open TCP connections to it: 6466 and 6467 for an Android
  TV, 3001 (3000 on old models) for LG, 8001, 8002 and 8080 for Samsung, 47800 for Mac Media Center. Some TVs,
  Samsung's above all, refuse connections from another network than their own whatever the router allows. Wake-on-LAN
  does not cross either.
- **For Android TV and Cast**, an mDNS repeater ("mDNS reflector", "Bonjour gateway") in the router carries the
  announcements across. The host must also reach the device over TCP: Cast uses port 8009.
- **For speakers** the simplest way is to give the host a leg in their VLAN: a second network interface or a VLAN
  interface. Home Control listens for SSDP on every interface, but sends its search only where the host sends
  multicast. An SSDP relay helps only if it keeps the sender's address, because Home Control reads a device's
  description only from the address that announced it.

With several networks on the host, mDNS listens on one of them. `HOME_CONTROL_DISCOVERY_INTERFACE`
[chooses which](devices.md#discovery-does-not-work); it does not change SSDP.

## What a device's status means

The device strip on the dashboard shows the status next to the name.

| Status | What it means |
|---|---|
| **Connected** | Home Control can control the device. |
| **Connecting…** | A connection is being made. That takes a few seconds; if it keeps coming back, something drops the connection: a firewall, or the device is at another address. |
| **Offline** | Home Control has no connection to the device. The causes are below; for most it keeps trying by itself. |
| **Needs pairing again** | The device no longer accepts Home Control: it was reset, or the pairing was removed or denied on it. It can also mean that another TV now has its address. An Android TV that only turned Home Control away for a while comes back by itself. When it adds **accept the request on the TV's screen**, do that: the TV is asking right now. **Pair again** opens the device on **Setup**; [Pairing](devices.md#pairing) says where to pair it, and when not to at its old address. |

What makes a device **Offline**:

- **The device is off or in standby.** It reconnects by itself when it is back.
- **Its address changed.** Android TVs and Cast receivers are followed when they announce themselves over mDNS. For
  the others press **Forget** on **Setup** and add the device again. An address reservation in your router keeps it
  from happening again. A Sonos room is **Offline** also when another Sonos speaker answers at its address now, so that
  nothing plays in the wrong room. When two rooms traded addresses, forget both before you add them again.
- **A Samsung TV waits for an answer.** Choose **Allow** on its screen. Home Control asks again at growing intervals,
  of up to five minutes.
- **A Bluetooth speaker** was switched on after Home Control started, or was out of range: play something on it, or
  press **Connect** on **Setup → Bluetooth speakers**.
- **Its [module](configuration.md#module-switches) is switched off.**

A device that is joined from several, such as a TV with its Cast receiver, shows the status of its first part.

## Play fails

Before anything plays, the play sheet says what it is going to do, for example
`Play on Shield · Open in the Netflix app`. When there is no way, it says `Cannot play on …` and why:

| The sheet says | Meaning |
|---|---|
| `this device cannot open app links` | The title opens in an app, and this device cannot open apps from a link: a speaker or a Chromecast, say. Pick a TV. A TV whose module is switched off says the same. |
| `this device is not a Cast receiver` | The title can only be cast. Add the TV's Cast receiver on **Setup**, or pick another device. |
| `this device cannot play a direct stream` | The title is a stream, which needs a Cast receiver or a speaker. |
| `the stream was not accepted` | The device plays streams, but not of this kind. |
| `a Bluetooth speaker plays audio streams only` | Videos belong on a TV. |
| `This item has nothing playable` | The source knows the title but no link to it. If the sheet offers it, paste the link to pin it. |

After you press **Play**, the message at the bottom of the page says how it went. With another play sheet open by then,
it is at the top of that sheet. There, and once you have started something else, it begins with the title it is about.

- `Open in the Netflix app on Shield`: the device accepted it. A TV may accept a link even if no app on it can open
  it, so five seconds later `If nothing started on Shield, the app for this link may not be installed.` may follow,
  unless you have started something else by then. It only means that the TV reported no change. If the TV did not open
  the title, install the app or sign in to it, then try again. **Test deep link** on **Setup** checks with a YouTube
  video whether links reach the device at all.
- `… failed: … Next: …`: the first way failed, for the reason named, and there is another. **Try …** takes it; Home
  Control never does that by itself. The message then says `Starting playback…` until the device has answered.
- `… failed: … There is no other way to play this on …`: that was the only or the last way.
- `Cannot reach the server`: your browser got no answer from Home Control. Look at the device before you press
  **Play** again.

The reason in the middle is the same as for a failed remote key:

| The reason says | Usual cause, and what to do |
|---|---|
| `… is not connected` | See **Offline** [above](#what-a-devices-status-means). |
| `… must be paired again before it can be controlled` | Pair it again from **Setup**. |
| `… could not be reached to …` | The connection broke while the command was under way. Try again; if it keeps happening, it is the network. |
| `… did not answer in time when asked to …` | The device is starting up or busy. Try again in a moment. |
| `… refused to load the media: …`, `… refused to play the stream (…)` | The Cast receiver or the speaker could not play the stream. Often it cannot reach it: receivers and speakers fetch a stream from Jellyfin themselves, at the address **Setup** shows under Jellyfin as `TVs and speakers use …`. If they cannot reach that one, connect Jellyfin again with another [Address for TVs and speakers](sources.md#connecting-jellyfin). |
| `… is off and no MAC address is known for Wake-on-LAN; …` | Switch the TV on by hand once while Home Control runs, or enter its MAC address on **Setup**. |
| `… is switched off on this server` | The source's module is off. See [Module switches](configuration.md#module-switches). |

How a way is chosen, and what each service can do, is in [Play routes](sources.md#play-routes),
[Netflix, Prime Video and DAZN](sources.md#netflix-prime-video-and-dazn) and [YouTube](sources.md#youtube).

## The log

Failed commands and plays are in the log, with more detail than the message on the page.
[Logs and log levels](configuration.md#logs-and-log-levels) says how to read it, how to see more of one part and what
is safe to paste. For a device that does not show up, set `LOGGING_LEVEL_DEV_ANDRE_HOMECONTROL_DISCOVERY=DEBUG`.

If the container starts again and again, look at the end of its log. Below `APPLICATION FAILED TO START` it says what
stops the start and what to do, for example that `HOME_CONTROL_SECRET` is not the value your passwords were saved with
or that a file in the data directory is damaged.

If none of this helps, open [a bug report](https://github.com/Yukuhu/home-control/issues/new/choose) with the status
the device shows, the message on the page and the part of the log around it.
