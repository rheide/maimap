#!/usr/bin/env bash
# JDK 21, Linux. Only use an offline snapshot as input.
set -euo pipefail
umask 077
root=$(cd "$(dirname "$0")/../.." && pwd)
if [[ $# != 2 ]]; then echo "Usage: $0 OFFLINE_SQLITE_SNAPSHOT NEW_DESTINATION" >&2; exit 2; fi
src=$(realpath "$1")
dest=$(realpath -m "$2")
[[ -f "$src/overworld.sqlite" && ! -e "$dest" && "$dest/" != "$src/"* ]] || exit 2
scratch=$(mktemp -d "$(dirname "$dest")/.mv-stage.XXXXXXXX")
trap 'rm -rf -- "$scratch"' EXIT
cd "$root"
reader="$scratch/reader.jar"
bash forge/extract-engine.sh releases/maimap-1.2.0-forge-1.12.2.jar "$reader"
bash forge/extract-engine.sh releases/maimap-1.1.5-forge-1.12.2.jar "$scratch/engine.jar"
curl -fsSL https://repo.maven.apache.org/maven2/com/h2database/h2-mvstore/2.2.224/h2-mvstore-2.2.224.jar -o "$scratch/mv.jar"
echo "10c78293cb07bbeeb37b0cc2c919a7909e95c9e4eef0467f21bf961b2492214c  $scratch/mv.jar" | sha256sum -c -
bash forge/compile-engine-tools.sh "$scratch/engine.jar" "$scratch" tools/mvstore/PrepareCopy.java
bash forge/compile-engine-tools.sh "$reader" "$scratch" tools/mvstore/CheckMaps.java
javac --release 8 -proc:none -cp "$scratch/mv.jar" -d "$scratch" engine/src/local/maimap/engine/MvFormat.java tools/mvstore/Convert.java
# Never run the release migration on the user's source directory.
cp -a --reflink=auto "$src" "$scratch/source"
cd "$scratch"
jvm=(java -XX:ActiveProcessorCount=2)
"${jvm[@]}" -Xmx2048m -cp .:engine.jar local.maimap.engine.PrepareCopy --disposable-copy source
"${jvm[@]}" -Xmx512m -cp .:engine.jar:mv.jar local.maimap.engine.Convert source output
"${jvm[@]}" -Xmx560m -cp "$reader:.:maimap-sqlite.jar" local.maimap.engine.CheckMaps source output
mv -T --no-clobber output "$dest"
[[ ! -e output ]]
