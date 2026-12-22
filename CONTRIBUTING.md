# Contributing

- [AGENTS.md](AGENTS.md) says how to build and test, and has the rules every change follows. You need Docker or Podman,
  and no JDK: `scripts/gradle.sh build` builds the app and runs its tests, and `scripts/e2e.sh` runs those in a browser.
- [Architecture](docs/dev/architecture.md), [Testing](docs/dev/testing.md) and
  [CI and releases](docs/dev/ci-and-releases.md) explain the code. For a new device or service, start with
  [Adding a device adapter or content source](docs/dev/architecture.md#adding-a-device-adapter-or-content-source).
- Report a bug or ask for something with an [issue](https://github.com/Yukuhu/home-control/issues/new/choose), and a
  security problem [privately](SECURITY.md).
