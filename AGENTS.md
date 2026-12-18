# MaiMap release policy

Keep only the latest MaiMap release in `releases/`, with one versioned JAR for Forge 1.12.2 and one for NeoForge 1.21.1. Run `forge/release.sh` to build and verify both. Commit the new pair and the removal of superseded JARs together. Do not rewrite published history as part of routine releases.
