#!/usr/bin/env bash
# Reuse complete function declarations from the live viewer.
set -eu
cd "$(dirname "$0")"
cat geometry.js
for name in batchFiles batchCatalog decode appearance packMesh stitch districtWorker; do
    sed -n -E "/^(async )?function $name\\(/,/^\\}/p" ../viewer.js
done
