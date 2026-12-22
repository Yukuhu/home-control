# 0012: Logins outlive sessions in a store of their own

**Date:** 2026-10-03
**Status:** Accepted
**Context:** the owner's ruling WS2 in the
[codebase review of 2026-10-03](../superpowers/reviews/2026-10-03-codebase-review.md#owners-rulings-2026-10-03),
built in #183.

## Decision

- **A login is remembered beside the session, not in it.** Sessions stay in memory. A browser that logs in also gets a
  random 256-bit token in a cookie of its own, `HOME_CONTROL_LOGIN`, for 30 days. A request without a session, after a
  restart or after hours without one, starts a new session from it.
- **`/data/logins.json` keeps no token.** `RememberedLogins` stores each token's SHA-256 hash, the version of the
  password it logged in with, and its end. Nothing in the file logs anyone in, so a copy of it opens no page. A plain
  hash is enough: the token is random, so there is nothing to guess.
- **The token is not rotated.** After a restart a page's requests arrive together, each with the same token, and each
  is let in with a session of its own. Every session made from a token ends with it.
- **The password version ends logins.** A new password has a new version, and no earlier login fits it.
- **Losing the file is harmless.** It logs every browser out. A file that cannot be read remembers nobody, and the
  next login replaces it.

## Options considered

### 1. Sessions persisted by the servlet container

`server.servlet.session.persistent` writes them out on an orderly stop alone, so a crash or a kill would log everyone
out, and what it writes is every attribute of a session.

### 2. The hash of the session id, instead of a token

The first proposal. The first request after a restart would use the entry up, because it gives the browser a new
session id, and the page's other requests, sent at the same time with the old one, would be refused.

## Consequences

- Whoever has the cookie is logged in until it expires, the browser logs out or the password changes. It is
  `HttpOnly`, `SameSite=Lax`, and `Secure` over HTTPS or with `HOME_CONTROL_SECURE_COOKIE`.
- A logout whose write fails holds until the next restart alone, and the page says so; a new password ends the login
  for good.
- The file needs no backup, and `HOME_CONTROL_RESET_LOGIN` does not need to know it: without its password version an
  entry fits nothing.
