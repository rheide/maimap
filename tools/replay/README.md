# Review and repair a Forge 1.12.2 archive

Use this developer tool for an existing SQLite archive with saved Forge chunks. It checks actual visible face placements against the save, including every block inside merged rectangles. It selects unresolved materials, filename guesses, representative textures, and registry or compatibility substitutes for blocks already seen with custom geometry. It skips known sprite aliases. This is a list of suspects. A visually plausible but incorrect captured model can still pass.

Use a private test instance with the same trusted mods, resource pack, configuration and Java 8 as the world. Keep its game directory, saves and output separate from the real server. Never install the diagnostic client or Java agent on the server or a player client. The mod runs third-party block renderers and reads tile data locally. Keep the capture and bridge folders private. Never accept visitor uploads.

1. Build the normal Forge JAR. From the repository root with JDK 21 on PATH, set MC_SERVER to the Forge installation and use the four inputs to forge/build.sh plus the LWJGL 2 JAR and a new output directory.

   ```sh
   tools/replay/build.sh "$mapped" "$tsrg" "$gson" "$guava" "$lwjgl" /tmp/replay-build
   ```

2. Install only replay-client.jar from this build in the disposable client in place of MaiMap. Prepare a disposable singleplayer save named capture and an empty staging directory outside the server. Add these JVM arguments, adjusting the paths. Run the client and leave the fixture open. The source world is opened for reading only. The temporary integrated server can write to its own disposable save.

   ```text
   -javaagent:/tmp/replay-build/replay-agent.jar
   -Dmaimap.capture=true -Dmaimap.fixture=capture -Dmaimap.worldquads=true
   -Dmaimap.replaySource=/absolute/path/to/source/world
   -Dmaimap.captureRendered=/absolute/path/to/empty/staging
   ```

3. With the map service running and other capture writers paused, run the following command. Use the same save and staging paths as above. The last argument is the real bridge rendered directory. The staging directory must be separate.

   ```sh
   tools/replay/repair.sh /tmp/replay-build "$database" "$world" "$privateGame" "$staging" "$bridge/rendered"
   ```

The command prints a private work directory containing the queue and counts. The client reads the requested chunks and their saved neighbors, strips sign text and renders the requested blocks. Inspect maimap-capture/replay.log for missing blocks, unsupported draws and exceptions. The publisher checks the saved registry name and metadata again, merges nonempty results up to 4,096 faces, preserves unrelated rows and signals the ordinary live importer. Empty geometry needs review because it can also mean an unsupported renderer. The source save may change during a scan. Use a stable source for reproducible results.

The tool waits for both the private client and the map importer. To retry publishing a completed queue after an interruption, use the following command. Repeating unchanged results queues no new updates.

```sh
java -Xmx512m -cp "/tmp/replay-build:/tmp/replay-build/maimap-engine.jar" local.maimap.engine.PublishReplay "$world" "$work/queue" "$staging" "$bridge/rendered"
```

The command updates the current map. Historical snapshots and exported static sites are independent. Re-export static sites after the live importer finishes.
