#!/usr/bin/env bash
# Decides whether this run of CI releases the app, and as which version (docs/dev/ci-and-releases.md#releases). The
# jar job of .github/workflows/ci.yml runs it at the top of its checkout, with the whole history and every tag:
#
# - If the changelog action found a feature or a fix since the last release, that is released, as the action says.
# - If it found none, a patch is released if what ships has changed: a library in the jar, or the image's base image
#   (scripts/shipped-changes.sh). An update of a build or test tool changes neither.
# - Either way, nothing is released from a commit that is older than the newest release.
#
# It reads its input from the environment, because commit messages are untrusted text:
#   SKIPPED    'true' if no commit since the last release is a feature or a fix, 'false' if one is
#   NEXT, TAG  the version the action proposes and its tag; only read if SKIPPED is 'false'
#   CHANGELOG  the release notes the action wrote; only read if SKIPPED is 'false'
#   ON_MAIN    'true' if this run may release; any other run only says what merging would release
#   NOTES      the file to write the release notes to
# It writes release to $GITHUB_OUTPUT, version, majorminor, tag and previous (the last release's tag) as well if it is
# 'true', and what it decided to $GITHUB_STEP_SUMMARY. If it cannot decide, it fails and releases nothing.
set -euo pipefail

fail() {
  printf '::error::%s\n' "$@"
  exit 1
}

release_nothing() {
  local reason="$1"
  echo "$reason" | tee -a "$GITHUB_STEP_SUMMARY"
  echo "release=false" >> "$GITHUB_OUTPUT"
  exit 0
}

scripts="$(cd "$(dirname "$0")" && pwd)"
previous=$(git describe --tags --abbrev=0 --match 'v[0-9]*' 2>/dev/null || echo v0.0.0)

if [[ "$SKIPPED" != true && "$SKIPPED" != false ]]; then
  fail "The changelog action did not say whether there is anything to release."
fi
# A breaking change makes the action propose 1.0.0. The project stays below 1.0 until that is chosen deliberately,
# here.
if [[ "$SKIPPED" == false && "$previous" == v0.* && "$NEXT" != 0.* ]]; then
  fail "Refusing to promote $previous to $NEXT. This project stays pre-1.0:" \
    "write a breaking change as feat: or fix:, with no line of its body beginning with the words breaking change, \
and revert one that is on main already (docs/dev/ci-and-releases.md#releases). Change this check deliberately if \
1.0 is intended."
fi
# A run of an older commit, started again: what it would release is in a later release already, or was undone, and
# publishing it would move `latest` back.
newest=$(git for-each-ref --count=1 --sort=-version:refname --format='%(refname:short)' 'refs/tags/v[0-9]*')
if [[ -n "$newest" && "$newest" != "$previous" ]]; then
  release_nothing "$newest was released from another commit than this one, whose last release is $previous:\
 nothing will be published."
fi

if [[ "$SKIPPED" == false ]]; then
  notes=$CHANGELOG
  changes=
else
  if [[ ! "$previous" =~ ^v([0-9]+\.[0-9]+)\.([0-9]+)$ || "$previous" == v0.0.0 ]]; then
    release_nothing "No releasable commits, and no release to compare with: nothing will be published."
  fi
  NEXT="${BASH_REMATCH[1]}.$((BASH_REMATCH[2] + 1))"
  TAG="v$NEXT"
  changes=$("$scripts/shipped-changes.sh" "$previous" HEAD) \
    || fail "Cannot tell whether a library or the base image that ships has changed since $previous, so nothing is \
released. The log above says why. Run the job again; if it keeps failing, a feat: or fix: commit releases without \
the comparison (docs/dev/ci-and-releases.md#updates-of-what-ships)."
  if [[ -z "$changes" ]]; then
    release_nothing "No releasable commits since $previous, and the libraries and the base image that ship are the \
same: nothing will be published."
  fi
  notes=$'### Dependency updates\n\n'"$changes"
fi

if [[ "$ON_MAIN" != true ]]; then
  release_nothing "Merging this would release $TAG (now $previous).${changes:+$'\n\n'$changes}"
fi
echo "Releasing $TAG (was $previous).${changes:+$'\n\n'$changes}" | tee -a "$GITHUB_STEP_SUMMARY"
printf '%s\n' "$notes" > "$NOTES"
{
  echo "release=true"
  echo "version=$NEXT"
  echo "majorminor=${NEXT%.*}"
  echo "tag=$TAG"
  echo "previous=$previous"
} >> "$GITHUB_OUTPUT"
