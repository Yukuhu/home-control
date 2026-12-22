# Architecture decisions

One file per decision, numbered in order. A decision is recorded when it is hard to reverse or would surprise someone
reading the code: which library or protocol implementation to use, what a module may depend on, what a data format
promises. Superseded decisions stay, marked as such.

| # | Decision | Status | Date |
| --- | --- | --- | --- |
| [0001](0001-cast-sender.md) | Google Cast: an in-house minimal CASTV2 sender instead of a library | Accepted | 2026-09-16 |
| [0002](0002-versioned-data-files-and-device-secrets.md) | Versioned data files, and device secrets that need no login | Accepted | 2026-09-29 |
| [0003](0003-workflow-chains.md) | Workflow chains: schema version 2, and response values in the editor | Accepted | 2026-09-29 |
| [0004](0004-device-control-from-sources.md) | Device control from content sources: service APIs stay in the source, device steps go through `DeviceCommands` | Accepted | 2026-09-29 |
| [0005](0005-outbound-http-for-content-sources.md) | Outbound HTTP for content sources: one guarded client, pinned addresses, one deadline, host-only failures | Accepted | 2026-09-30 |
| [0006](0006-gradle-modules.md) | Gradle modules, with the root project as the app | Accepted | 2026-10-01 |
| [0007](0007-theme-packages.md) | Installable presentation packages with permanent built-in themes | Accepted | 2026-10-02 |
| [0008](0008-automatic-dependency-checksums.md) | Automatic dependency checksum updates in the existing PR | Accepted | 2026-10-04 |
| [0009](0009-mac-media-center-protocol.md) | Mac Media Center control protocol | Accepted | 2026-12-06 |
| [0010](0010-mac-feed-and-requests.md) | A paired Mac reads the rows and plays on itself | Proposed | 2026-12-10 |
| [0011](0011-mac-jellyfin-sign-in.md) | A paired Mac signs in to Jellyfin as Home Control's user | Proposed | 2026-12-13 |
| [0012](0012-persistent-logins.md) | Logins outlive sessions in a store of their own | Accepted | 2026-10-03 |
| [0013](0013-sports-item-identity.md) | A sports event is known by its UID, not by when it starts | Accepted | 2026-10-03 |
| [0014](0014-android-tv-identity.md) | An Android TV is known by its certificate, not by its address | Accepted | 2026-10-03 |

New decisions take the next number and start as 0012 does: the number and the decision as the title, then the lines
**Date**, **Status** and, where something else led to it, **Context** and **Spec**, in bold. 0012 to 0014 were written
down in December 2026; their date is the day of the decision.
