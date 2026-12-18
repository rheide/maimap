# Review and repair a Forge 1.12.2 archive

Use this developer tool for an existing map archive with saved Forge chunks. It checks actual visible face placements against the save, including every block inside merged rectangles. It selects unresolved materials, filename guesses, representative textures, all compatibility cubes (even without prior samples), and other registry or compatibility substitutes for blocks already seen with custom geometry. It also flags captured models that never reach a cell boundary, regardless of registry name. An isolated component may legitimately be disconnected. It skips known sprite aliases. This is a list of suspects. A visually plausible but incorrect captured model can still pass.

The default full repair also walks the saved region files for tile entities pointing to a shared position. This extra pass reads the entire saved world. It includes hidden parts and controllers even when the visible texture appears valid. The private `assembly-report` lists controller X, Y, Z, linked group size and suspect count. Packed absolute and relative positions are heuristics. A blank controller can be a legitimate renderer state. Inspect the replay log before treating a flagged group as an error.

Use a private test instance with the same trusted mods, resource pack, configuration and Java 8 as the world. Keep its game directory, saves and output separate from the real server. Never install the diagnostic client or Java agent on the server or a player client. The mod runs third-party block renderers and reads tile data locally. Keep the capture and bridge folders private. Never accept visitor uploads.

Run the fixture on a separate machine from the production server. Limit memory for the whole process group and verify it has exited before starting another. The fixture replays neighbor notifications on detached tile copies and applies Forge initial update tags to client tiles with custom update handlers. If a baked tile model stops short of every face, the fixture also renders the detached server view with the same Forge dispatcher. It keeps that result only if it reaches a cell boundary. The block implementation chooses the sides. It never runs these notifications against the production world. Inspect sync errors before publishing. Mods that require a full server tick or their own network protocol may need a real client visit.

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

For a smaller map-wide pass, append the installed mods directory. This limits the queue to suspect registry names with a matching multipart blockstate resource. For those names it includes hidden placements in the same saved chunks and their immediate neighbors, since removing an opaque substitute can expose another block. It reads the standard `assets/<namespace>/blockstates/<path>.json` location. Custom state mappers and resource packs can redirect that lookup, so a clean result only covers the matched resources.

```sh
tools/replay/repair.sh /tmp/replay-build "$database" "$world" "$privateGame" "$staging" "$bridge/rendered" "$mods"
```

For a complete review of a district, append the center X, center Z and radius in blocks to the command. The area planner reads every existing chunk intersecting that square, including hidden tile entities and likely connected shapes. It uses registry names to prioritize joins and calls the installed renderers for geometry. It never generates a missing chunk. A whole area job can take a long time and use substantial staging space.

```sh
tools/replay/repair.sh /tmp/replay-build "$database" "$world" "$privateGame" "$staging" "$bridge/rendered" 0 0 2000
```

The command prints a private work directory containing the queue and counts. The client reads the requested chunks and their saved neighbors, strips sign text and renders the requested blocks. Check the issues file in the work directory for missing blocks, unsupported draws, incomplete tile renders and exceptions. The publisher checks the saved registry name and metadata again, merges nonempty results up to 4,096 faces, preserves unrelated rows and signals the ordinary live importer. An empty draw alone never removes an existing model. The publisher accepts a block marked invisible by Minecraft when no tile renderer is registered. It also accepts a support if a matching saved owner has captured bounds covering the support center and either a packed position links them or the same registered block occupies an adjacent cell. These bounds are evidence for a shared model, not proof of visual parity. Review other empty draws separately. The source save may change during a scan. Use a stable source for reproducible results.

The tool waits for the private client and submits captures through the bridge. A nonzero exit with an issues file means some captures need review. The importer may still be processing queued changes. To retry publishing a completed queue after an interruption, use the following command. Repeating unchanged results queues no new updates.

```sh
java -Xmx512m -cp "/tmp/replay-build:/tmp/replay-build/maimap-engine.jar" local.maimap.engine.PublishReplay "$world" "$work/queue" "$staging" "$bridge/rendered" "$work/results"
```

When running PublishReplay directly for a large area, the JVM flag `-Dmaimap.areaRender=true` defers all importer notifications. Only use it if you will then run `maimap render X Z RADIUS` covering the full queue from the server console. The normal script sends notifications automatically.

## Verify publication

After the live importer has caught up, run this read-only check with the bridge root as the third argument. Use a new output path each time. Run it on a quiet map because new captures or a changing catalog can affect the comparison.

```sh
java -XX:ActiveProcessorCount=1 -Xmx1100m -cp "/tmp/replay-build:/tmp/replay-build/maimap-engine.jar" local.maimap.engine.VerifyReplay "$database" "$world" "$bridge" "$work/mismatches"
```

The verifier compares visible detail rows with trusted samples for the same saved block and metadata. It checks the published model including geometry, sprite IDs and colors. It exits with a failure and writes a position queue for mismatches. It also reports active compatibility cube faces separately, even when no sample exists. If a sibling `mods` directory is present next to the world, a matching multipart resource on a substituted cube fails verification. A zero unresolved count only describes registry resolution. The geometry comparison cannot verify blocks with no sample, blocks missing from the surface entirely, or a renderer that produced a plausible but incorrect capture. Inspect the renderer log and compare screenshots as well.

Repairs affect the current map. Historical snapshots and exported static sites are independent. Re-export static sites after the live importer finishes.

## Missing states on generated terrain

The verifier also checks the whole active detail layer for unresolved materials, including areas with no corresponding save. It reports the registry names and metadata even when there is no position to replay. An old unregistered numeric placeholder is discarded only if that ID is absent from the save registry. This also repairs the overview palette and facade bands.

When the underlying chunk was never saved, a tile entity's original contents cannot be recovered. To supply a default model for an unresolved state, run the isolated client with a separate empty staging directory. Prepare a queue containing one line with up to 16 registered states from the report. For example, to render an unconfigured container and blank sign, use the following commands.

```sh
printf '%s\n' 'defaults isolated minecraft:chest#2 minecraft:wall_sign#4' > "$work/defaults"
cp "$work/defaults" "$privateGame/maimap-capture/request.tmp"
mv "$privateGame/maimap-capture/request.tmp" "$privateGame/maimap-capture/replay.txt"
```

Wait for the replay log to report completion. Check for errors and then publish the defaults.

```sh
java -Xmx512m -cp "/tmp/replay-build:/tmp/replay-build/maimap-engine.jar" local.maimap.engine.PublishReplay "$world" "$work/defaults" "$staging" "$bridge/rendered"
```

Restart the map process with `maimap restart`. The writer uses the default states only for unresolved materials. Matching position captures still take priority. The isolated fixture uses temporary in-memory blocks. It does not write chunks to the Minecraft save.

## Recheck an entire block family

To include every saved placement of a block, even hidden ones, generate a queue with the same build and Java classpath as repair.sh. Use a separate staging directory for each dimension.

```sh
java -Xmx512m -Dmaimap.replayRoot="$world" -cp "$build:$build/maimap-engine.jar" local.maimap.engine.AreaPlan "$save" --block example:component "$queue"
```

Set `save` to the folder containing `region` and `world` to the root with `level.dat`. For another dimension, set `-Dmaimap.replayRoot` on the fixture and PublishReplay as well. Use the dimension folder as the replay source and PublishReplay input. Process the queue and inspect the log as in repair.sh. Use `-Dmaimap.areaRender=true` on PublishReplay for secondary dimensions and write to `bridgeDir/dimensions/<map key>/rendered`, where the key is the folder name from the map URL. Secondary maps monitor capture file times directly. The fixture uses the client world provider, so review blocks with dimension-dependent behavior before publishing.
