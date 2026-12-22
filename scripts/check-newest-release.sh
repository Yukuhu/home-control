#!/usr/bin/env bash
# Fails unless the newest release of the repository is the one named. The jobs of .github/workflows/ci.yml that give
# images the tags of a release run it first: the failed jobs of an older run can be started again long after a newer
# release, and would move `latest` back to older code.
#
# usage: scripts/check-newest-release.sh TAG [OWN_TAG]
#
# TAG is v0.0.0 before the first release, as in scripts/release-plan.sh. OWN_TAG is the tag that the job is about to
# make: if this commit has it already, the job failed after making it, and the error says so.
set -euo pipefail

expected="${1:?usage: scripts/check-newest-release.sh TAG [OWN_TAG]}"
own="${2:-}"
# Asks the repository on GitHub, because the checkout of these jobs has no tags.
newest=$(git ls-remote --tags --refs --sort=version:refname origin 'v[0-9]*' | tail -n 1)
newest="${newest##*refs/tags/}"
newest="${newest:-v0.0.0}"
if [[ "$newest" == "$expected" ]]; then
  exit 0
fi
if [[ "$newest" == "$own" ]]; then
  # A later run may have released the same version from its own commit. The tag names its commit in the entry that
  # ends in ^{}, the last of the two.
  tagged=$(git ls-remote origin "refs/tags/$own" "refs/tags/$own^{}" | tail -n 1 | cut -f 1)
  if [[ "$tagged" == "$(git rev-parse HEAD)" ]]; then
    echo "::error::This run has already published and tagged $own. It cannot go on from there, and the GitHub release," \
      "the attestation or the Bluetooth image may be missing: see" \
      "docs/dev/ci-and-releases.md#from-the-version-to-the-image."
    exit 1
  fi
fi
echo "::error::The newest release is $newest, not $expected: another one came in after this run began. Nothing is" \
  "published here, because that would move the latest image back to older code."
exit 1
