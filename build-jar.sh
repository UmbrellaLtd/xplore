#!/usr/bin/env bash
# Builds an executable jar (xplore.jar) from src/. Needs javac and jar on the PATH (a JDK).
# Run the result with: java -jar xplore.jar
set -euo pipefail

cd "$(dirname "$0")"

for tool in javac jar; do
    command -v "$tool" >/dev/null || { echo "'$tool' not found on PATH (a JDK is required)" >&2; exit 1; }
done

build=$(mktemp -d)
trap 'rm -rf "$build"' EXIT

find src -name '*.java' > "$build/sources.txt"
javac -encoding UTF-8 -d "$build/classes" @"$build/sources.txt"
jar --create --file xplore.jar --main-class Main -C "$build/classes" .

echo "Built $(pwd)/xplore.jar - run with: java -jar xplore.jar"
