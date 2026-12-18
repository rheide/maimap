# MaiMap release policy

Keep only the latest MaiMap release in `releases/`, with one versioned JAR for Forge 1.12.2 and one for NeoForge 1.21.1. Run `forge/release.sh` to build and verify both. Commit the new pair and the removal of superseded JARs together. Do not rewrite published history as part of routine releases.

## Test resource limits

Do not run a full modded Minecraft client on the production server host. Run diagnostics in a separate environment. A Java heap limit excludes graphics and native allocations. On shared Linux hosts, serialize builds and tests with a single named systemd user unit, cap the entire process group with MemoryMax, and set MemorySwapMax=0. Check available memory and active jobs before launching.
