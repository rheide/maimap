#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
if command -v node >/dev/null; then node "$root/engine/test/viewer-performance.cjs"; fi
client="$(realpath "$1")"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
cd "$tmp"
for file in maimap.jar maimap-neoforge-1.21.1.jar; do
    mkdir "$file.test"
    (cd "$file.test" && jar xf "$root/forge/$file" maimap-engine.jar)
done
cmp maimap.jar.test/maimap-engine.jar maimap-neoforge-1.21.1.jar.test/maimap-engine.jar
engine=maimap.jar.test/maimap-engine.jar
javac --release 8 -proc:none -cp "$engine" -d . "$root"/engine/test/*.java
javac --release 8 -proc:none -cp "$engine" -d . "$root"/forge/src/local/maimap/{SaveJournal,CapturePage,CapturePolicy,CaptureInbox,CaptureWire}.java "$root"/forge/CaptureTest.java
javac --release 8 -proc:none -cp "$engine" -d . "$root"/tools/replay/{RepairPlan,AreaPlan,AssemblyPlan,ProofTest,SupportProof,PublishReplay,VerifyReplay}.java
for jvm in "${JAVA8:-java}" java; do
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.ProofTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.CaptureTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.HistoryTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.HistoryCleanupTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.PublishedTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.LiveIndexTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.BrowserCacheTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.JournalRotationTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.GeometryTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.PictureTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.PlacesTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.StructureEvidenceTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.PregenTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.RendererTest
done
java -Xmx512m -cp ".:$engine" local.maimap.engine.Fixture "$client"
java -Xmx512m -cp ".:$engine" local.maimap.engine.DimensionsTest "$client"
"${JAVA8:-java}" -Xmx256m -cp ".:$engine" local.maimap.engine.Upgrade
java -Xmx512m -cp ".:$engine" local.maimap.engine.Upgrade "$client"
# Exercise automatic recovery only on a disposable child with no game or web listener.
mkdir recovery
javac --release 8 -proc:none -cp "$root/forge/maimap.jar" -d recovery "$root/forge/RecoveryTest.java"
(cd recovery && "${JAVA8:-java}" -Xmx96m -cp ".:$root/forge/maimap.jar" local.maimap.RecoveryTest)
# Re-exporting the checked-in site also tests pack slicing and palette restoration.
"${JAVA8:-java}" -Xmx256m -cp ".:$engine" local.maimap.engine.StaticExport "$root/demo" crop 1800 -13000 128
java -Xmx256m -cp ".:$engine" local.maimap.engine.StaticExport crop second
# Verify the export against known client captures before and after a crop.
java -Xmx256m -cp ".:$engine" local.maimap.engine.StructureTest "$root/demo"
java -Xmx384m -cp ".:$engine" local.maimap.engine.StaticExport "$root/demo" tower 1844 -12854 128
java -Xmx256m -cp ".:$engine" local.maimap.engine.StructureTest tower
java -Xmx384m -cp ".:$engine" local.maimap.engine.StreetTest "$root/demo"
java -Xmx384m -cp ".:$engine" local.maimap.engine.TrackTest "$root/demo"
"${JAVA8:-java}" -Xmx96m -cp ".:$engine" local.maimap.engine.CatalogTest
if [[ -n "${MAIMAP_TEST_ARCHIVE:-}" ]]; then
    for check in StructureTest StreetTest AssemblyTest DishTest ConnectionTest WindowTest TrackTest; do
        java -Xmx768m -cp ".:$engine" "local.maimap.engine.$check" "$MAIMAP_TEST_ARCHIVE"
    done
fi
