#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
if command -v node >/dev/null; then node "$root/engine/test/viewer-performance.cjs"; fi
client="$(realpath "$1")"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
cd "$tmp"
engine=maimap-engine.jar
jar xf "$root/forge/maimap-neoforge-1.21.1.jar" META-INF/jarjar/maimap-engine.jar
bash "$root/forge/extract-engine.sh" "$root/forge/maimap.jar" "$engine"
cmp META-INF/jarjar/maimap-engine.jar "$engine"
bash "$root/forge/compile-engine-tools.sh" "$engine" . "$root"/engine/test/*.java "$root"/tools/mvstore/TerrainTest.java
bash "$root/forge/compile-engine-tools.sh" "$engine" . "$root"/forge/src/local/maimap/{EditBuffer,SaveJournal,CapturePage,CapturePolicy,CaptureInbox,CaptureWire}.java "$root"/forge/{EditBufferTest,CaptureTest}.java
bash "$root/forge/compile-engine-tools.sh" "$engine" . "$root"/tools/replay/{RepairPlan,AreaPlan,AssemblyPlan,ProofTest,SupportProof,PublishReplay,VerifyReplay}.java
for jvm in "${JAVA8:-java}" java; do
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.ProofTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.SafetyTest
    "$jvm" -Xmx48m -cp ".:$engine" local.maimap.EditBufferTest
    "$jvm" -Xmx48m -cp ".:$engine" local.maimap.engine.LiveEditsTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.CaptureTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.HistoryTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.HistoryCleanupTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.PublishedTest
    "$jvm" -Xmx128m -cp ".:$engine" local.maimap.engine.TerrainTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.LiveIndexTest
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.LiveIndexTest --incremental
    "$jvm" -Xmx96m -cp ".:$engine" local.maimap.engine.TileStreamTest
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
# Test a portable export even when private visual regression fixtures are absent.
java -Xmx256m -cp ".:$engine" local.maimap.engine.StaticExport nearby-test/overworld crop
java -Xmx256m -cp ".:$engine" local.maimap.engine.StaticExport crop second
demo="${MAIMAP_TEST_DEMO:-$root/.local-fixtures/demo}"
if [[ -d "$demo" ]]; then
    java -Xmx256m -cp ".:$engine" local.maimap.engine.StructureTest "$demo"
    java -Xmx384m -cp ".:$engine" local.maimap.engine.StaticExport "$demo" tower 1844 -12854 128
    java -Xmx256m -cp ".:$engine" local.maimap.engine.StructureTest tower
    java -Xmx384m -cp ".:$engine" local.maimap.engine.StreetTest "$demo"
    java -Xmx384m -cp ".:$engine" local.maimap.engine.TrackTest "$demo"
fi
"${JAVA8:-java}" -Xmx96m -cp ".:$engine" local.maimap.engine.CatalogTest
if [[ -n "${MAIMAP_TEST_ARCHIVE:-}" ]]; then
    for check in StructureTest StreetTest AssemblyTest DishTest ConnectionTest WindowTest TrackTest; do
        java -Xmx768m -cp ".:$engine" "local.maimap.engine.$check" "$MAIMAP_TEST_ARCHIVE"
    done
fi
