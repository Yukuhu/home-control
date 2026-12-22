#!/usr/bin/env bash
# Checks commit subjects, one per line on standard input, against Conventional Commits: releases and the changelog
# are made from them (docs/dev/ci-and-releases.md). With --bodies it checks the lines of the commits' bodies instead,
# for one that marks a breaking change. Prints every line that is refused, and fails if there is one. CI runs both on
# every commit of a pull request:
#
#   git log --no-merges --format=%s BASE..HEAD | scripts/check-commits.sh
#   git log --no-merges --format=%b BASE..HEAD | scripts/check-commits.sh --bodies
set -euo pipefail

# A breaking change stops every run of main while the project is below 1.0, and a pull request of documentation alone
# builds nothing that would stop at it before (docs/dev/ci-and-releases.md#releases).
write_it_instead="Write a breaking change as feat: or fix:, and say \"This breaks ...\" in the body, with no line that \
begins with the words breaking change (docs/dev/ci-and-releases.md#releases)."
if [[ "${1:-}" == --bodies ]]; then
  # What the changelog action takes for the footer of a breaking change, on any line and in any letter case.
  marked=$(grep -Ei '^[[:space:]|*]*breaking[ -]change([:[:space:]]|$)' || true)
  if [[ -n "$marked" ]]; then
    sed 's/^/Marks a breaking change: /' <<< "$marked"
    echo "$write_it_instead"
    exit 1
  fi
  echo "No commit message marks a breaking change in its body."
  exit 0
fi

# A type, an optional (scope), an optional !, then ": " and a description; or what GitHub's Revert button writes,
# Revert "<the reverted subject>", which the changelog reads as a revert too. The ! marks a breaking change.
pattern='^(feat|fix|refactor|test|docs|build|ci|chore|revert)(\([^()]+\))?!?: [^[:space:]]|^Revert ".+"$'
breaking='^[a-z]+(\([^()]+\))?!: '
# A feature or a fix releases the app. One of a part that is not in it would release the same app again, so it takes
# that part's own type.
unshipped='^(feat|fix)\((ci|test|tests|e2e|build|docs|deps-dev)\): '
bad=0
while IFS= read -r subject || [[ -n "$subject" ]]; do
  if [[ ! "$subject" =~ $pattern ]]; then
    echo "Not a Conventional Commit: $subject"
    bad=$((bad + 1))
  elif [[ "$subject" =~ $breaking ]]; then
    echo "Marks a breaking change: $subject"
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
    "revert), an optional (scope) and \": \", or release what is not in the app, or mark a breaking change; see" \
    "AGENTS.md. Reword them, for example with git rebase -i. $write_it_instead"
  exit 1
fi
echo "Every commit message follows Conventional Commits."
