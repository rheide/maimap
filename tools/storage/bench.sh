#!/usr/bin/env bash
# JDK 21. Use a real disk for the temporary stores, not a tmpfs.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
db="$(realpath "$1")"
scratch="$(mktemp -d "$2/maimap-storage.XXXXXXXX")"
trap 'rm -rf -- "$scratch"' EXIT
cd "$scratch"
bash "$root/forge/extract-engine.sh" "$root/releases/maimap-1.1.5-forge-1.12.2.jar" maimap-engine.jar
curl -fsSL --retry 2 https://repo.maven.apache.org/maven2/com/h2database/h2-mvstore/2.2.224/h2-mvstore-2.2.224.jar -o mv.jar
echo '10c78293cb07bbeeb37b0cc2c919a7909e95c9e4eef0467f21bf961b2492214c  mv.jar' | sha256sum -c -
javac -proc:none -cp mv.jar -d . "$root/tools/storage/StorageBench.java"
java -XX:ActiveProcessorCount=2 -Xmx512m -cp .:maimap-engine.jar:mv.jar StorageBench "$db" .
