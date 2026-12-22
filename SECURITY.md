# Security policy

Please report a security problem privately, through
[a security advisory](https://github.com/Yukuhu/home-control/security/advisories/new), and not in a public issue. Say
which version you run, how you run it, and how to see the problem. Leave out your own passwords, tokens and pairing
keys.

There is one line of releases, and every fix on `main` is released at once. So please check with the image tag `latest`
first; the [releases](https://github.com/Yukuhu/home-control/releases) say what each version fixed.

[Security](docs/user/security.md) describes what Home Control protects and what it leaves to you. Two things are meant
as they are: without a login password anyone on the network can control the devices, and the app is not to be reached
from the internet without an authenticating reverse proxy in front of it.
