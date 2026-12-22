# 0014: An Android TV is known by its certificate, not by its address

**Date:** 2026-10-03
**Status:** Accepted
**Context:** the owner's ruling AC2 in the
[codebase review of 2026-10-03](../superpowers/reviews/2026-10-03-codebase-review.md#owners-rulings-2026-10-03),
built in December 2026.

## Decision

- **The certificate a TV presents at pairing is its identity.** Its fingerprint is stored with the device already, to
  pin the connection. The device's id and the alias of its key are still made from the address it was first paired at,
  but only as names: nothing reads the address out of them.
- **A pairing lands on the TV it reached.** If a registered Android TV has the certificate, the pairing is that
  device's: it keeps its id, its name and its other connections (Cast, a linked Jellyfin app) at the new address.
  Otherwise it is the TV registered at that address, reset since, or else a new device. The choice is made under the
  registry's lock (`DeviceEnrollment.adoptPaired`).
- **A TV that moved is followed.** When an Android TV announces itself over mDNS, or a session loses its TV,
  `Relocation` tries the paired TVs it cannot reach there: a TLS handshake with the key made for that TV, pinned to
  its certificate. One that succeeds is the proof, and moves the device. One that fails, or meets another certificate,
  changes nothing.

## Options considered

**Follow the mDNS announcement,** as Cast devices are followed by the id in theirs. An Android TV announces the name
its owner gave it, which can change and which two TVs can share, and anything on the network can announce it. So an
announcement only says where to look; the certificate says who is there.

## Consequences

- An id such as `192-168-1-20` may belong to a TV at another address. A TV paired at the old address later gets an id
  of its own, `192-168-1-20-2`.
- A reset TV presents a new certificate. It is recognised only while it is at the address it is registered at.
- A TV paired before fingerprints were stored has nothing to be recognised by, and is not followed until it is paired
  again.
- Following needs mDNS, so host networking. Without it, pairing the TV at its new address lands on the same device.
