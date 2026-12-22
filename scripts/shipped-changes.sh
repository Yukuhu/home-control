#!/usr/bin/env bash
# Says what has changed between two commits in the third-party part of what ships: the libraries in the app's jar,
# and the base image of the runtime, which the plain and the -bluetooth image share. Prints one Markdown list item
# for each change and nothing if there is none, and fails if it cannot tell. scripts/release-plan.sh releases a patch
# for what it prints (docs/dev/ci-and-releases.md#updates-of-what-ships).
#
#   scripts/shipped-changes.sh v0.24.2 v0.25.0
#
# Gradle works out the libraries, in a copy of each commit beside the checkout, but only if a file has changed that can
# change them.
set -euo pipefail

if [[ $# -ne 2 ]]; then
  echo "usage: scripts/shipped-changes.sh FROM TO" >&2
  exit 2
fi
from="$1"
to="$2"
init_script="$(cd "$(dirname "$0")" && pwd)/shipped-libraries.init.gradle.kts"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
# For awk and sort alike.
export LC_ALL=C

# The image that the last stage of a commit's Dockerfile, the runtime, starts from.
base_image() {
  local commit="$1" image
  image=$(git show "$commit:Dockerfile" | awk 'toupper($1) == "FROM" { image = $2 } END { print image }')
  if [[ ! "$image" =~ ^[^@]+:[^@]+@sha256:[0-9a-f]{64}$ ]]; then
    echo "The Dockerfile's last stage at $commit starts from '$image', not from an image with a tag and a digest." >&2
    exit 1
  fi
  echo "$image"
}

# Lists the libraries in the jar a commit builds in $work/NAME.libraries, one `group:name<tab>version` a line.
libraries() {
  local name="$1" commit="$2"
  local checkout="$work/$name" list="$work/$name.libraries"
  mkdir "$checkout"
  git archive "$commit" | tar -x -C "$checkout"
  # Its output goes beside the list of changes, not into it.
  (cd "$checkout" && ./gradlew -q --no-configuration-cache --init-script "$init_script" \
    "-PshippedLibrariesFile=$list" shippedLibraries) >&2
  if [[ ! -s "$list" ]]; then
    echo "Gradle named no library of the jar at $commit." >&2
    exit 1
  fi
}

old_base=$(base_image "$from")
new_base=$(base_image "$to")
if [[ "${old_base%@*}" != "${new_base%@*}" ]]; then
  echo "* The base image: ${old_base%@*} to ${new_base%@*}"
elif [[ "$old_base" != "$new_base" ]]; then
  old_digest="${old_base#*@sha256:}"
  new_digest="${new_base#*@sha256:}"
  echo "* The base image ${new_base%@*}, rebuilt: sha256:${old_digest:0:12} to sha256:${new_digest:0:12}"
fi

# None of these can change a library. Everything else may, so a file nobody thought of is compared.
unrelated=(docs .github .guardrails .codex scripts casaos data src core/src protocols/src '*.md' 'compose*.yaml'
  Dockerfile .dockerignore .gitignore .editorconfig LICENSE)
status=0
git diff --quiet "$from" "$to" -- . "${unrelated[@]/#/:(exclude)}" || status=$?
if ((status == 0)); then
  exit 0
elif ((status != 1)); then
  exit "$status"
fi

libraries old "$from"
libraries new "$to"
awk -F '\t' '
  NR == FNR { old[$1] = $2; next }
  !($1 in old) { print "* " $1 ": " $2 " added" }
  ($1 in old) && old[$1] != $2 { print "* " $1 ": " old[$1] " to " $2 }
  { delete old[$1] }
  END { for (library in old) print "* " library ": " old[library] " removed" }
' "$work/old.libraries" "$work/new.libraries" | sort
