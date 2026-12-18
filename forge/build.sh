#!/usr/bin/env bash
set -euo pipefail
here="$(cd -- "$(dirname -- "$0")" && pwd)"
root="${MC_SERVER:?Set MC_SERVER to the Forge server directory}"
mapped="$(realpath "$1")"
mappings="$(realpath "$2")"
asm="$root/libraries/org/ow2/asm/asm-debug-all/5.2/asm-debug-all-5.2.jar"
gson="$(realpath "$3")"
guava="$(realpath "$4")"
mkdir -p "$here/.build"
scratch="$(mktemp -d)"
trap 'rm -rf -- "$scratch"' EXIT
mkdir -p "$scratch/classes" "$scratch/tool"
"${JAVAC:-javac}" --release 8 -proc:none -cp "$mapped:$gson:$guava:$root/libraries/java3d/vecmath/1.5.2/vecmath-1.5.2.jar:$root/minecraft_server.1.12.2.jar" -d "$scratch/classes" "$here"/src/local/maimap/*.java
"${JAVAC:-javac}" --release 8 -cp "$asm" -d "$scratch/tool" "$here/Remap.java"
"${JAVA:-java}" -cp "$asm:$scratch/tool" Remap "$mappings" "$mapped" "$scratch/classes" "$here/.build/maimap-bridge.jar"
mkdir -p "$scratch/META-INF"
cp "$here/../LICENSE" "$scratch/META-INF/LICENSE"
"${JAR:-jar}" uf "$here/.build/maimap-bridge.jar" -C "$scratch" META-INF/LICENSE
(cd "$here" && sha256sum src/local/maimap/*.java Remap.java build.sh .build/maimap-bridge.jar >.build/maimap-bridge.jar.sha256)
