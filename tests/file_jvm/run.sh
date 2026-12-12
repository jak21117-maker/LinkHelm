#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/../.."
tmp=$(mktemp -d);trap 'rm -rf "$tmp"' EXIT
src=app/src/main/java/com/linkhelm/app
kotlinc tests/file_jvm/stubs/*.kt "$src/FileTransfer.kt" tests/file_jvm/FileLoopbackTest.kt -nowarn -include-runtime -d "$tmp/file.jar"
java -jar "$tmp/file.jar"
