#!/usr/bin/env bash
# Run next to an isolated Forge renderer. Keep the web server out of this trust boundary.
set -euo pipefail
if (( $# != 6 && $# != 9 && $# != 7 )); then
    echo "Usage: $0 BUILD DATABASE WORLD PRIVATE_GAME STAGING RENDERED [X Z RADIUS | MULTIPART_MODS_DIR]" >&2
    exit 2
fi
build="$(realpath "$1")"
db="$(realpath "$2")"
world="$(realpath "$3")"
capture="$(realpath "$4/maimap-capture")"
stage="$(realpath "$5")"
dest="$(realpath "$6")"
[[ "$stage" != "$dest" && -d "$dest/ready" && "$world" != "$(realpath "$4")"/saves/* ]]
if [[ -e "$capture/replay.txt" || -e "$capture/active.txt" || -n "$(ls -A "$stage")" ]]; then
    echo "Use an idle renderer and an empty staging directory." >&2
    exit 1
fi
work="$(mktemp -d "$capture/audit-XXXXXXXX")"
echo "Audit files in $work"
run_tool(){
    java -XX:ActiveProcessorCount=1 -Xmx768m -cp "$build:$build/maimap-engine.jar" "local.maimap.engine.$1" "${@:2}"
}
if (( $# == 9 )); then
    run_tool AreaPlan "$world" "$7" "$8" "$9" "$work/queue" | tee "$work/report"
elif (( $# == 7 )); then
    [[ -d "$7" ]]
    run_tool RepairPlan "$db" "$world" "$work/queue" "$7" | tee "$work/report"
else
    run_tool RepairPlan "$db" "$world" "$work/visible" | tee "$work/report"
    run_tool AssemblyPlan "$world" "$dest" "$work/queue" "$work/visible" > "$work/assembly-report"
fi
[[ -s "$work/queue" ]] || exit 0
start=0
if [[ -f "$capture/replay.log" ]]; then start=$(wc -c < "$capture/replay.log"); fi
cp "$work/queue" "$work/request"
mv "$work/request" "$capture/replay.txt"
while [[ -e "$capture/replay.txt" || -e "$capture/active.txt" ]]; do sleep 2; done
tail -c "+$((start+1))" "$capture/replay.log" > "$work/results"
grep -qx done "$work/results" || { echo "Incomplete replay" >&2; exit 1; }
grep -E '^(missing|failed|renderer|connection-error|sync-error|load-error|error) ' "$work/results" > "$work/issues" || true
if [[ -s "$work/issues" ]]; then echo "Review $work/issues for partial or failed captures" >&2; fi
run_tool PublishReplay "$world" "$work/queue" "$stage" "$dest" "$work/results"
if [[ -s "$work/issues" ]]; then exit 1; fi
