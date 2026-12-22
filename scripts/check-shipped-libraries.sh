#!/usr/bin/env bash
# Checks the list of libraries that scripts/shipped-changes.sh compares against a jar this checkout has built. The list
# decides whether an update releases the app: a library that is missing from it would wait on main for a feature or a
# fix, and a test tool on it would release an app in which nothing has changed.
#
# usage: scripts/check-shipped-libraries.sh JAR
set -euo pipefail

jar="${1:?usage: scripts/check-shipped-libraries.sh JAR}"
scripts="$(cd "$(dirname "$0")" && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

./gradlew -q --no-configuration-cache --init-script "$scripts/shipped-libraries.init.gradle.kts" \
  "-PshippedLibrariesFile=$work/listed" shippedLibraries
# The modules of the build are in the jar as well: they are the app itself.
unzip -p "$jar" BOOT-INF/classpath.idx | sed -n 's|^- "BOOT-INF/lib/\(.*\)\.jar"$|\1|p' \
  | grep -v '^home-control-' > "$work/packed"
# Spring Boot leaves its starters out of the jar, because they only name other libraries.
awk -F '\t' '{ split($1, name, ":"); print name[2] "-" $2 }' "$work/listed" \
  | grep -v '^spring-boot-starter-' > "$work/expected"

if ! difference=$(diff <(sort "$work/expected") <(sort "$work/packed")); then
  echo "::error::scripts/shipped-libraries.init.gradle.kts does not list the libraries that are in $jar:"
  echo "(< is only on the list, > only in the jar)"
  echo "$difference"
  exit 1
fi
echo "The $(wc -l < "$work/packed") libraries in $jar are the ones an update of which releases the app."
