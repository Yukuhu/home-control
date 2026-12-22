# 0009: Mac Media Center control protocol

**Date:** 2026-12-06
**Status:** Accepted

## Context

Mac Media Center (MMC) is a macOS app that turns a Mac into a media device. Home Control needs to send it remote
keys and links, and show its current app, power and now-playing. No existing protocol fits, so the two projects
share a small one, protocol v1. It carries a device secret over a home network, and the Mac's certificate is
self-signed.

## Decision

The MMC is the server and Home Control dials it. Every Home Control adapter dials its device, so the adapter
lifecycle, reconnecting and error handling stay the same as for the TV adapters.

The transport is wss only, on the fixed port 47800, path `/hc`. There is no `ws://` fallback.

Trust is on first use. While pairing, Home Control records the SHA-256 fingerprint of the Mac's certificate and
pins it afterwards. The fingerprint is stored as a plain adapter setting, as Android TV does. A different
certificate later means the Mac's identity changed, so the device shows UNPAIRED and Home Control stops
reconnecting until the user pairs again.

The client key issued at pairing is a device secret, stored through the pairing-key store and never logged or
shown.

Messages are JSON text frames, each an object with a `type`. Both sides name the features they support in
`hello` and `welcome` (`control.v1` today). Reading is tolerant: unknown types, fields and values are ignored,
so a newer Mac does not break an older Home Control.

`ping` and `pong` provide liveness. The JDK WebSocket client cannot detect a silently dropped peer, so Home
Control pings on an interval and reconnects when the Mac stops answering.

The `mac` module is off by default until the first public MMC release. Then protocol v1 is frozen, and each
version stays compatible with the previous one (N and N-1).

The source of truth for the wire format and its fixtures is
[`docs/protocol/v1`](https://github.com/Yukuhu/Mac-Media-Center/tree/main/docs/protocol/v1) in the
[Mac Media Center repository](https://github.com/Yukuhu/Mac-Media-Center). Home Control keeps byte-identical copies of
the fixtures for its tests.

## Consequences

- A Mac that reinstalls or loses its data must be paired again; this is deliberate.
- There is no certificate authority to maintain, but the network is trusted at each pairing: a user who pairs on a
  hostile network trusts it. A changed certificate later leads to a re-pair, which trusts the network again.
- Both repositories test against byte-identical copies of the fixtures; Home Control's tests read only its own copy.
  The MMC repository's `scripts/check-fixtures.sh` and its end-to-end run against Home Control fail when the copies
  differ.
- Reading tolerantly means a new field needs no Home Control release, but a changed meaning does.
