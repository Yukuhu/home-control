#!/usr/bin/env bash
# Checks commit subjects, one per line on standard input, against Conventional Commits: releases and the changelog
# are made from them (docs/dev/ci-and-releases.md). Prints every subject that does not follow them, and fails if
# there is one. CI runs it on every commit of a pull request:
#
#   git log --no-merges --format=%s BASE..HEAD | scripts/check-commits.sh
set -euo pipefail

# A type, an optional (scope), an optional !, then ": " and a description; or what GitHub's Revert button writes,
# Revert "<the reverted subject>", which the changelog reads as a revert too. A ! marks a breaking change, which
# passes here but stops the release while the project is below 1.0 (docs/dev/ci-and-releases.md#releases).
pattern='^(feat|fix|refactor|test|docs|build|ci|chore|revert)(\([^()]+\))?!?: [^[:space:]]|^Revert ".+"$'
# A feature or a fix releases the app. One of a part that is not in it would release the same app again, so it takes
# that part's own type.
unshipped='^(feat|fix)\((ci|test|tests|e2e|build|docs|deps-dev)\)!?: '
bad=0
while IFS= read -r subject || [[ -n "$subject" ]]; do
  if [[ ! "$subject" =~ $pattern ]]; then
    echo "Not a Conventional Commit: $subject"
    bad=$((bad + 1))
  elif [[ "$subject" =~ $unshipped ]]; then
    case "${BASH_REMATCH[2]}" in
      tests | e2e) type=test ;;
      deps-dev) type=build ;;
      *) type="${BASH_REMATCH[2]}" ;;
    esac
    echo "Releases an unchanged app: $subject (write $type: instead)"
    bad=$((bad + 1))
  fi
done
if ((bad > 0)); then
  echo "$bad commit message(s) do not start with a type (feat, fix, refactor, test, docs, build, ci, chore or" \
    "revert), an optional (scope) and \": \", or release what is not in the app; see AGENTS.md. Reword them, for" \
    "example with git rebase -i."
  exit 1
fi
echo "Every commit message follows Conventional Commits."
