# 0002: Versioned data files and device secrets

**Date:** 2026-09-29
**Amended:** 2026-12-19 — pairing keys are looked after whatever module is on.
**Amended:** 2026-12-22 — a file with skipped entries is kept before a write drops them; a second process on the same
directory is refused.
**Status:** Accepted
**Context:** Phase 2B (storage) of the architecture roadmap.
**Spec:** `docs/superpowers/specs/2026-09-29-phase-2b-storage-design.md`.

## Context

Every store under `/data` wrote its own file its own way. Only `secrets.json` had a real format version, and only it
and `secret.key` were forced to disk before the rename. The other problems:

- `devices.json` was a bare array.
- `sources.json` flattened nested data into prefixed strings (`link.<device>`, `playlist.<id>`).
- webOS client keys and Tizen tokens sat in plain text in `devices.json`.
- The Android TV keystore was world-readable, and protected by a password everyone knew (`shield`, or `change-me` from
  `compose.yaml`).
- The login existed exactly while secrets existed: removing the last one removed it too.

## Decision

- **One writer.** Every file under `/data` is written through `storage.AtomicFiles`: an owner-only temp file, forced to
  disk, moved atomically over the target, and the directory synced. The one exception is the empty `.lock`, which
  holds no state: it is opened in place, because a lock is on the file itself and not on its name.
- **One process per directory.** A store writes what it has in memory, so two processes on one directory would undo
  each other's changes. The `DataDirectory` bean holds an exclusive lock on `.lock` for the life of the application
  context, and writes the host's name and its process id to `.lock-owner` (through `AtomicFiles`), so that a second
  process can refuse to start and name the first. The system releases the lock when a process dies. The lock is best
  effort: on a file system that refuses locks the app warns and starts, and on NFS or SMB a lock may not reach the
  other host. Contexts of one JVM share it, as the tests' cached contexts do.
- **One versioned layer.** Every JSON store holds a `storage.VersionedJsonFile`. It:
  - reads the file once and serves it from memory;
  - migrates it forward on that first read, keeping the original once as `<name>.v<n>.json`;
  - refuses a file a newer Home Control wrote;
  - keeps the file once as `<name>.rejected-<epoch second>.json` before the first write that would drop an entry its
    store skipped. The store says so with `keepBeforeNextWrite()`; the pins, the sports settings and the source
    preferences do. `logins.json` does not: an unreadable login has nothing in it to repair.
- **New versions.**
  - `devices.json` 3: `{"version": 3, "devices": [...]}`. Versions 1 and 2 were bare arrays.
  - `sources.json` 2: each section is its source's settings record as JSON. A version 1 section waits under
    `unmigrated` until its source converts it, so the store needs no source's types and a switched-off source keeps
    its settings.
- **Two kinds of secrets.** Names starting with `device.` are device secrets and never need the login: TV pairing keys
  and the keystore password. Every other secret is an account credential and needs the household login. The login is
  set and removed on purpose, and cannot be removed while an account credential exists. `core.DeviceSecrets` is all an
  adapter sees.
- **TV pairing keys are device secrets.** A webOS client key or Tizen token is stored under a random reference kept in
  the device's settings, so merge and split carry it along and forgetting the device removes it.
- **The keystore password is generated** with the keystore unless one is configured. A keystore still under a shipped
  default is re-protected at startup.
- **The adapters check and migrate their own settings.** `DeviceAdapter.validate` and `DeviceAdapter.migrate` run when
  the device manager starts, so the registry no longer knows any adapter.
- **Pairing keys are looked after whatever module is on.** `adapters.support.PromptPairingKeys`, which the device
  package calls through `core.StoredPairingKeys`, moves a webOS `clientKey` or Tizen `token` still in `devices.json`
  into a device secret when the device manager starts, and removes a device's webOS, Tizen or Mac key when the device
  is forgotten, even while that adapter's module is off. At startup, after every entry is migrated and before anything
  connects, it also removes any such key that no registered device names, as a pairing, merge or migration that
  stopped half-way can leave one. It never does so while no device is registered, and it touches only names of the
  form `device.webos.<ref>.client-key`, `device.tizen.<ref>.token` and `device.mac.<ref>.client-key`, so the Android
  TV keystore's password stays. It holds no protocol code and makes no bean of a module. It
  and `JsonFileDeviceRegistry.withoutTvKeys` are the named exceptions to "the registry knows no adapter", and it is
  the one code that runs for a switched-off module's data. A new adapter whose pairing key is a device secret named
  by `keyRef` adds itself to `PairingKeys.Family`, and to `withoutTvKeys` too if a version kept its key in
  `devices.json`.

## Consequences

- An upgraded install cannot be downgraded by swapping the image alone: an older image reads neither the new formats
  nor the re-protected keystore. Only a copy of the whole data directory from before the upgrade rolls it back; the
  `<name>.v<n>.json` copies are for inspection and a manual repair, and a copy of the keystore under its old password
  is deliberately not kept.
- A store no longer notices its file being changed behind its back. Edit files under `/data` only while the app is
  stopped.
- `secrets.json` now also holds the TV pairing keys and the keystore password. Deleting it unpairs every TV, so a
  forgotten login password is reset with `HOME_CONTROL_RESET_LOGIN=true` instead. The reset runs once and is
  remembered in `/data` until a start without the setting, so a setting left in place never removes a new password.
- Installs that pair a TV get `secrets.json` and `secret.key` even without a login.
- Switching a module off no longer leaves a TV's key in plain text in `devices.json`, nor a device's key in
  `secrets.json` once the device is forgotten meanwhile.
