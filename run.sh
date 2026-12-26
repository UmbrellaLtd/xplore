#!/usr/bin/env bash
# Runs xplore.jar, building it first if it is missing. Extra arguments are passed to the JVM,
# e.g. ./run.sh -Xmx4g
set -euo pipefail

cd "$(dirname "$0")"

command -v java >/dev/null || { echo "'java' not found on PATH" >&2; exit 1; }
[ -f xplore.jar ] || ./build-jar.sh

exec java "$@" -jar xplore.jar
