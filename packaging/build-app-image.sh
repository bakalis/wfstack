#!/usr/bin/env bash
# Builds target/app-image/wfstack: the tool with its own Java, for this OS and CPU only.
# Needs `mvn package` first and a JDK 21 or newer. On Windows, run it in Git Bash.
set -euo pipefail
cd "$(dirname "$0")/.."

jpackage="${JAVA_HOME:+$JAVA_HOME/bin/}jpackage"
rm -rf target/app-image target/app-input
mkdir -p target/app-input
cp target/wfstack-*-all.jar target/app-input/wfstack.jar

options=()
case "$(uname -s)" in
  MINGW* | MSYS* | CYGWIN*) options+=(--win-console) ;;
esac
# No --app-version: macOS refuses versions that start with 0. `wfstack --version` is right.
"$jpackage" --type app-image --name wfstack --dest target/app-image \
  --input target/app-input --main-jar wfstack.jar ${options[@]+"${options[@]}"}
rm -r target/app-input
echo "Built $(ls -d target/app-image/*)"
