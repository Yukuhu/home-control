<!--
Releases and the changelog are generated from the commit messages that land on main.
Please write them as Conventional Commits: feat: …, fix: …, refactor: …, test: …, docs: …, build: …
Write a breaking change as feat: or fix: and say "This breaks …" in the body. CI stops at a ! before the
colon, and at any line of a message that begins with the words breaking change, in any letter case,
because this project stays below 1.0 (docs/dev/ci-and-releases.md#releases).
-->

## Summary

<!-- What changes, and why. Describe behaviour, not the diff. -->

## Linked issue

<!-- "Closes #123", or "None". -->

## How it was tested

<!-- Tests added or changed, and anything you checked by hand (device, browser, deployment). -->

## Checklist

- [ ] Commit messages follow Conventional Commits
- [ ] `scripts/gradle.sh build` passes locally
- [ ] Tests cover the changed behaviour
- [ ] README or docs are updated if user-visible behaviour changed
- [ ] No secrets, tokens or credentialed URLs in code, logs or fixtures

If this PR… (tick what applies)

- [ ] changes the format of a file under `/data`: the old format is still read, and migrated
- [ ] adds or renames a property: it has a row in `docs/user/configuration.md`, and an old name keeps working (`LegacyPropertyNames`)
- [ ] makes a decision that is hard to reverse: it has a record in `docs/adr/`
