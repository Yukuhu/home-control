# CI and releases

What runs on every push and pull request, and how releases are made.

## Jobs

`.github/workflows/ci.yml` runs on every push to `main` and on every pull request.

| Job | What it does |
| --- | --- |
| Find out what changed | Decides with `scripts/code-changed.sh` whether a pull request changes anything besides documentation; if it does not, the jobs that build and test are left out. A push to `main` runs them all. |
| Check the documentation's links | Checks with `scripts/doc-links/check.py` that every link to a file or a heading of this repository leads somewhere, in the guides, the pages and the issue forms. It runs for a documentation-only pull request too. |
| Check commit messages | On a pull request, checks with `scripts/check-commits.sh` that every commit message follows Conventional Commits, from which releases and the changelog are made, and that none marks a breaking change. |
| Verify dependency checksums | Tests the Python scripts, and resolves all dependency configurations, and the formatter Spotless fetches, before the builds and browser tests. For a Dependabot update needing metadata, prepares a candidate and waits for an automatic commit and strict rerun. |
| Update dependency checksums | Independently verifies new hashes on a fresh runner, commits metadata to the existing Dependabot PR, and triggers strict CI on that commit. |
| Share the dependencies with the other jobs | On a push to `main`, if there is no copy of exactly this build's dependencies yet, downloads and verifies all of them and saves them for the jobs of later runs; see [Shared dependencies](#shared-dependencies). No other job waits for it. |
| Build the jar | Decides with `scripts/release-plan.sh` whether the run releases, and as which version, and builds the one jar of the run; every image that is tested or published is built from it. |
| Build and test | Runs `./gradlew build` with every module's tests and uploads their results and reports, with one coverage report for all modules. |
| Build the self-contained image | Builds `Dockerfile` from source, as `docker compose up --build` does, without pushing it. |
| Smoke-test the image on amd64, arm64 | Builds the image that is published from the run's jar, natively on each architecture, starts it with only the rights `compose.yaml` and the CasaOS manifest leave it, waits until its healthcheck reports it healthy, has it store a login password, also as root as on CasaOS, and checks that running out of memory stops it with exit code 3; for a release, it pushes that image by digest. |
| Smoke-test the Bluetooth image on amd64, arm64 | The same for the `-bluetooth` variant, with the rights Docker gives by default, in its own job so that it never gates the release. |
| Browser tests (Chromium) | Runs the Playwright tests in Chromium, records their JavaScript coverage for SonarCloud, and tests the pull request summary script. |
| Browser tests (Firefox) | Runs the Playwright tests in Firefox. |
| Browser tests (WebKit) | Runs the Playwright tests in WebKit. |
| SonarCloud quality gate | Scans the Java, browser, PR-summary, and Python script coverage reports; on pull requests it waits for the quality gate. |
| Generate the dependency graph | Resolves the build's dependencies with Gradle and uploads the graph, with a token that cannot write to the repository; see [Why three jobs handle the dependency graph](testing.md#why-three-jobs-handle-the-dependency-graph). The release waits for none of the three. |
| Submit the dependency graph | Submits the uploaded graph, so that Dependabot alerts cover it. It has a token that can write to the repository, and runs neither Gradle nor code of the project. |
| Dependency vulnerabilities | On a pull request, reviews the dependencies it changes against the submitted graph. |
| Scan the code (…) | Runs CodeQL on the application, the scripts and the workflow, one job for each language, and reports what it finds as code scanning alerts. It fails if a scan cannot run, not if it finds something. The release does not wait for it. |
| Summarise the run on the pull request | Writes one comment per pull request with the run's results, replaced on every run. |
| Release | On a push to `main` that releases, publishes the images the smoke tests ran under the release's tags, then creates the tag and the GitHub release, and attests where the image was built. It builds nothing. |
| Release the Bluetooth image | After the release, publishes and attests the tested `-bluetooth` images, if they passed their smoke tests. |
| CI passed | The one check `main` requires: it passes only if every job it needs passed or was left out on purpose. |

The checksum gate prepares candidates for Dependabot's Gradle updates in a read-only job with an isolated
cache. A separate job in the same workflow validates the new hashes against canonical repository downloads
and commits metadata to the original dependency branch with a GitHub App token. That push starts a new run;
only strict verification of committed metadata unblocks builds and `CI passed`. Stale runs do not overwrite
the branch or its current PR summary. See [Dependabot updates](testing.md#dependabot-updates) for setup and
troubleshooting, and [ADR 0008](../adr/0008-automatic-dependency-checksums.md) for the trust policy.

## Shared dependencies

Maven Central and the Gradle plugin portal answer a burst of requests from shared runners with 429 (Too Many
Requests), which has failed runs before they compiled anything. So the jobs share one copy of the build's
dependencies and ask the repositories only for what it lacks:

- `Share the dependencies with the other jobs` runs on `main`. When the version catalog, the checksums or the
  Gradle wrapper have changed, or GitHub has removed the copy, which it does after a week without use, the job
  downloads every dependency to an empty Gradle home, verifies it strictly, and saves the files to the Actions
  cache. If a download fails, the job warns and the next push to `main` tries again; if a checksum is missing or
  wrong, it fails.
- The action `.github/actions/shared-dependencies` restores them in every job that runs Gradle, and names them to
  Gradle as a [read-only dependency cache](https://docs.gradle.org/current/userguide/dependency_caching.html#sec:shared-readonly-cache)
  with `GRADLE_RO_DEP_CACHE`. Gradle checks the files it uses from there against `gradle/verification-metadata.xml`,
  as after a download, except in `Generate the dependency graph` and `Scan the code (java-kotlin)`, whose tools switch
  verification off. A pull request that changes a dependency gets the last copy `main` saved and downloads the
  difference.
- `Build the self-contained image` hands them to the `Dockerfile`, in place of its empty `dependencies` stage, but
  only a copy of exactly this build's dependencies. When a dependency or a checksum has changed, it starts from
  nothing, as a household that builds from source does. The copy also holds what Gradle has already read from
  the files, and that hides a missing checksum of a parent POM.
- `Scan the code (java-kotlin)` also puts them into Gradle's own cache. CodeQL runs Gradle to learn which libraries the
  code uses, and looks for their jars only there. A rate limit does not fail that job, but it leaves CodeQL
  without most of the types it needs.

The checksum job of a Dependabot update does without them: it generates checksums, and does that from an empty
cache. `SharedDependenciesTest` checks that a job that runs Gradle uses the shared dependencies.

The cache of `gradle/actions/setup-gradle` alone is not enough. After a job on `main` it removes every file Gradle did
not use in that job, and Gradle does not count the POM and module files, which it reads once and then keeps in a form
of its own. Verification needs the originals, so the jobs of the next runs downloaded some 400 of them each. That
cache still keeps what the build produces: compiled scripts, transformed jars and task outputs.

What is left to download can still meet a 429, above all a library that a pull request adds: it is in no copy until
`main` has saved it, so all jobs ask for it at the same moment. Gradle retries, doubling its wait, and after its last
try disables the repository for the rest of the build. `gradle.properties` gives it eight tries from two seconds, about
four minutes in all, instead of three tries within three seconds.

## CI quality gate

The `SonarCloud quality gate` job scans the results of `Build and test`,
`Browser tests (Chromium)`, and `Verify dependency checksums` with SonarCloud. The checksum
job exports the branch coverage of the Python scripts, the link check included, with a
hash-pinned coverage.py tool and an 80% minimum.
The browser tests run in one job for each
browser; the scan waits for Chromium alone, the one browser that records which JavaScript
ran. On pull requests, it waits for the quality gate, so a failed scan, failed gate, or
missing `SONAR_TOKEN` fails the job. Main-branch
scans update the analysis baseline without waiting for the gate. Keep `SONAR_TOKEN` in both
the GitHub Actions and Dependabot secret stores. GitHub does not provide that secret to fork
pull requests, so their build stays red until a separate scan path is configured.
The Java coverage it reads is one JaCoCo report over every module, which the build job
uploads with every module's test results.

`main` requires one check, `CI passed`. It passes only if every other job passed or was left
out on purpose, so a job is enforced by adding it to that job's `needs` in
`.github/workflows/ci.yml`, not in the repository's settings.

The `Scan the code` jobs read Java from its source, without a build. On a pull request a
scan reports only what it finds in the lines that changed; the alerts are under the
repository's Security tab.

A pull request that changes only documentation builds and tests nothing: only its links and
its commit messages are checked, and `CI passed` passes for it. Documentation is what
`scripts/code-changed.sh` lists: `docs/`, the Markdown files at the top of the repository, the
licence, and the issue and pull request templates. A guide that a test reads is code all the
same, so a change to it alone runs the whole build: the user guides in `docs/user/`, whose
names for places on the setup page `SetupLabelsInGuidesTest` checks, and
`docs/bluetooth-speakers.md`.
A push to `main` always runs every job.

After every pull request run, CI comments the results on the pull request: the test counts
of both suites, each failed test with its message, the quality gate with the conditions that
failed, and the image jobs. Each run replaces the comment of the previous one, and the
comment names the commit it belongs to. Pull requests from forks get no comment. The comment
is written by `scripts/pr-summary`; run its tests with `npm ci && npm test` in that
directory. CI runs them with coverage, which SonarCloud counts like the coverage of the
dashboard's JavaScript.

## Releases

Versions are derived from [conventional commit](https://www.conventionalcommits.org)
messages, and a push to `main` releases automatically:

| Commit type | Effect |
|---|---|
| `feat:` | Minor bump |
| `fix:`, `revert:` | Patch bump |
| `docs:`, `ci:`, `chore:`, `test:`, `refactor:`, `build:` | No release, unless [what ships](#updates-of-what-ships) has changed: then a patch bump |
| A breaking change: `!` before the colon, or a line of the body that begins with the words breaking change | No release: the run stops with an error |

These are the types `scripts/check-commits.sh` accepts. It refuses `perf:`, which the changelog action
would release as a patch, so a performance improvement worth releasing is a `fix:`. It also refuses a `feat` or
`fix` with the scope `ci`, `test`, `tests`, `e2e`, `build`, `docs` or `deps-dev`, which would release an app in which
nothing has changed: such a change takes that part's own type, such as `ci: …`.

A breaking change makes the changelog action propose 1.0.0. This project stays below 1.0 until that is
chosen deliberately, by changing the checks in `scripts/release-plan.sh` and `scripts/check-commits.sh`. Until then
the `Check commit messages` job refuses such a commit in every pull request, one that changes only
documentation included, and the `Build the jar` job stops with an error instead of releasing. If such a
commit reaches `main` all the same, pushed without a pull request, every run of `main` stops there, and so
does every pull request that changes code, because the commit stays among those since the last tag.

So write a breaking change as `feat:` or `fix:`, and describe the break in the body in words such as
"This breaks …". The changelog action takes any line of the body that begins with the words
`breaking change` or `breaking-change`, in any letter case, for a breaking-change footer, even where
wrapping the body put those words at the start of a line.

To clear a breaking change that reached `main`, revert it with `git revert <hash>`, which writes
`This reverts commit <hash>.` in the body, in a pull request of its own. The changelog action leaves
a reverted commit out together with its revert, so the next run of `main` releases again. Then land
the change once more with a message that is not breaking.

### Updates of what ships

A library or a base image that reaches the household is released when its update reaches `main`, whatever its
commit is called. So Dependabot's `build(deps): …` releases a patch if it changes what is in the app or its image, and
an update of a build or test tool releases nothing. Dependabot puts the minor and patch updates of the libraries into
one pull request a week and those of the tools into another (`.github/dependabot.yml`), so that a week's updates of
the libraries make one release. A new entry of the version catalog goes into one of its two groups;
`DependabotConfigTest` says which.

If no commit since the last release is a feature or a fix, `scripts/release-plan.sh` has `scripts/shipped-changes.sh`
compare this commit with the last release:

- **the libraries in the jar:** the third-party part of the classpath `bootJar` packs. Gradle resolves it in a copy of
  each of the two commits, so nothing has to be recorded with a release. That takes a minute or so, and happens only
  if a file has changed since the last release that can change a library: the build scripts, `gradle/`, or one the
  script does not know. `scripts/check-shipped-libraries.sh` checks in every `Build the jar` job that the list is the
  one in the jar, so that a test tool never gets onto it;
- **the base image:** the image and digest in the last `FROM` of the `Dockerfile`, which the plain and the
  `-bluetooth` image share. The other stages only build.

If they differ, the run releases a patch, and its notes name what changed:

```text
### Dependency updates

* The base image eclipse-temurin:25-jre, rebuilt: sha256:9d77fb5aea60 to sha256:daac5882d913
* tools.jackson.core:jackson-databind: 3.3.0 to 3.3.1
```

If they cannot be compared, for example because a download fails, the job fails and nothing is released. Run it again.
If it keeps failing, a `feat:` or `fix:` commit releases without the comparison. When there is one anyway, nothing is
compared, and an update goes out with that release without being named in its notes.

Two updates are not seen. A library copied into the repository, such as htmx in `static/vendor`, looks like any other
source file, so commit its update as a `fix:`. The packages that the `-bluetooth` image installs from Ubuntu have no
version here; a release installs them anew when the base image has changed.

To see what an update would release, compare two commits. It takes a JDK:

```bash
scripts/shipped-changes.sh v0.24.2 v0.25.0
```

### From the version to the image

A release builds the jar with that version, publishes the multi-arch image, then
creates the tag and the GitHub release from the generated changelog — in that
order, so a failed build never leaves a tag pointing at an image that was never
pushed.

An older run of `main` that is started again releases nothing once a newer version is out, because that would
move `latest` back to older code. `scripts/release-plan.sh` sees to it when all jobs run again. When only the failed
ones do, the two jobs that publish images stop with an error (`scripts/check-newest-release.sh`).

The `Release` job stops with an error of its own when it is started again after it had pushed its tag. The image is
out under all its tags by then, but what comes after the tag may be missing. Make the GitHub release by hand, with the
notes that the run keeps among its artifacts:

```bash
gh run download <run id> --name release-notes
gh release create v0.27.0 --verify-tag --title v0.27.0 --notes-file notes.md
```

Only CI can sign the attestation, and only CI publishes the `-bluetooth` image; both come with the next release.

The image that is published is the image that was tested. The `Build the jar` job
builds the one jar of a run. The `Smoke-test the image on amd64` and `… on arm64`
jobs each build the image from it, natively on a runner of that architecture, and
start it; for a release they then push that image without a tag. Once the tests, the
image checks, the three browser suites and the SonarCloud scan have passed, the `Release`
job gives those two images the tags of the release, as one multi-arch image. It waits for
the scan to run, not for its [quality gate](#ci-quality-gate), which counts on pull requests
alone. It builds nothing itself, and it waits for neither the three dependency graph jobs nor
the Bluetooth image.

`Smoke-test the Bluetooth image on …` does the same for the `-bluetooth` variant,
which `Release the Bluetooth image` publishes after the release, without holding it
up. A variant that fails its smoke test is not published, and `latest-bluetooth`
stays at the release before.

Every published image carries an attestation, signed by GitHub, of the workflow run and the
commit it was built from, and a list of what it contains. To check an image before running it:

```bash
gh attestation verify oci://ghcr.io/yukuhu/home-control:latest --repo Yukuhu/home-control
```

Pull requests run the same jobs without pushing anything, and the `Build the jar`
job says in its summary which version merging would release. The same check runs
against a local build on any Linux Docker host, a Raspberry Pi included:

```bash
docker build -t home-control:smoke . && scripts/smoke-test-image.sh home-control:smoke
```
