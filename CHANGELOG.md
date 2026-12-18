# MaiMap changelog

## 1.2.0

- Read baked models and observe visible Forge tile draws without asking the player’s game to render a second time. Update live textures in the viewer without reloading the page.

- Preview small Overworld edits before saves on hosted Forge 1.12.2 maps. Bound the preview queues, drop overloaded batches and reconcile with saved terrain. Connected viewers can receive change notifications and incremental tile updates.
- Restrict optional player markers to the local Dynmap feed. Existing settings for the exact default loopback feed keep working. Redirects and custom endpoints are disabled.
- Extend desktop 4-block detail to wider views. New wide openings show an 8-block preview while finer terrain loads. The detail menu now includes available overviews up to a 256-block grid.
- Load the live tile directory in 2,048-block pages as the camera approaches.
- Share more repeated model geometry across tiles, keeping translucent faces in their original order.
- Anticipate pans and warm nearby compressed meshes on desktop when the connection allows it.

- Use pure Java MVStore for live maps, dimension data, snapshots and browser caches. [Convert existing SQLite maps offline](tools/mvstore/README.md#upgrade-a-sqlite-map).
- Publish immutable updates with atomic file replacement so independent readers can follow the writer during compaction.
- Serve HTTP and HTTPS using the JDK over HTTP/1.1. HTTP/2 now requires a reverse proxy.
- Remove bundled Netty, SQLite JDBC, platform binaries and SLF4J from both mod packages.
- Add optional, read-only WebSocket streaming for cached full-detail meshes on the existing map ports. It uses the JDK and falls back to HTTP on disconnect.
- Start uncached builds earlier, reduce full-detail HTTP batch size and prefetch nearby geometry during rapid zooms. No changes to the storage format or Forge client capture protocol.
- Share repeated coordinate values while decoding model pages to keep complex tiles within the geometry worker heap.
- Avoid blocking reverse DNS lookups for remote HTTPS connections. Keep the same certificate, public port and HTTP/1.1 protocol.
- Stop taking cache images during drags and shadow transitions. Avoid resizing the visible canvas to cache extra terrain on large displays.
- Warm the Overworld index on startup and rebuild only affected regions for ordinary edits. Open tabs can fetch existing regions during refreshes.
- Increase the number of concurrent HTTP and HTTPS downloads so slow connections leave room for terrain requests. Idle workers exit after 30 seconds.
- Use G1 for large Java 8 hosted map processes to reduce pauses. Minecraft keeps its own JVM settings.

## 1.1.5

- Store live map metadata, placemarks and structures in each dimension’s SQLite database. Serve the viewer, screenshots and exports from committed tile references.
- Import earlier JSON snapshots into the timeline database. Keep disposable model lookups in the browser cache database.
- Remove the redundant imported catalog copy and obsolete region bookkeeping on upgrade.

## 1.1.4

- Keep the map visible during timeline playback and date changes. Use Back, Next and Latest to navigate without moving the camera.
- Add Forge 1.12.2 `mcmod.info` and declare the engine with Forge `ContainedDeps` and NeoForge 1.21.1 Jar-in-Jar metadata.
- Give Netty, Gson and SLF4J private package names. Load SQLite JDBC only in the separate map process to avoid conflicts with installed SQLite mods.
- Keep the existing mod IDs, configuration and map format. No additional mod is required.

## 1.1.3

- Reduce default map size, heap and caches. Make history, structures, player tracking and client sampling opt-in.
- Require Forge client and server consent for network captures. Require explicit permission for non-loopback web listeners.
- Verify save identity before serving or updating a map. Existing writers need [one-time migration](TECHNICAL.md#opening-a-pre-release-archive).
- Remove demo-specific scene selection and private preview assets from the distribution. Add four example configurations.

## 1.1.2

- Let trusted Forge 1.12.2 players send configured tile models and textures over the game connection. The client mod is optional. Server settings control operator access, additional trusted UUIDs, offline trust and bandwidth.
- Support nested saved dimension folders through `extraDimensions` and keep captures separate for each map.
- Recover missing connections during offline Forge replay and check for disconnected models regardless of registry name.

- Preserve clearance beneath multi-level structures over uneven ground, including high overhangs on mobile.
- Use baked Forge geometry for missing vanilla models, resolve both halves of tall plants, and sample the ground below crossed sprites in zoomed-out views. Saved dimension maps refresh affected tiles automatically.

## 1.1.1

- Generate shared terrain meshes directly in Java for both loaders. Remove the embedded JavaScript runtime and keep browser-side meshing available on cache misses.
- Save PNGs directly from either installed JAR with `--screenshot`, including on headless servers.
- Keep overview face textures separate from full model textures when a tile contains both.
- Package both loaders with the standard JDK archive tool and full Netty modules. Verify repeat builds, archive integrity and HTTP/2 on Java 8 and 21.
- Include third-party notices in both loaders and the embedded map engine, including the licenses for code incorporated into Netty.

### Startup

- Reuse lookup tables for unchanged model pages across restarts. MaiMap automatically rebuilds missing or damaged entries from the map.

### Live updates

- Keep the entire captured track footprint during saved-area refreshes, including empty cells beside a curved beam. These cells no longer turn into solid blocks or raise the terrain beneath the track.

- Rotate the save journal automatically after 4 MiB of committed updates. Preserve unread records and detect a replaced journal after a restart.

### Forge model checks

- Use a single optional Forge 1.12.2 registry ZIP. Export individual mods for sharing on request. Position captures stay private and take priority.

- Check linked tile entities across the save during full offline repairs, including assemblies with valid-looking cube textures. Accept empty supports beyond the current mesh bounds when matching renderer observations and sibling links corroborate the controller.

- Detect substituted cubes without requiring a previous client capture. Check installed multipart blockstates against visible faces and include windows in area replays.

### Viewer and web server

- Keep stacked block models visible when an adjoining room shares their grid cell. Preserve top-face colors in new grids and recover missing colors from detail already loaded by the viewer.

- Consolidate shared geometry, model groups and texture cells in one disposable SQLite cache beside the map. Existing cache files migrate automatically when their cache is enabled.

- Preserve the clearance below a bridge when a higher cable and a lower deck share the same grid cell over water.

- Separate temple types and verify structure pins against saved blocks. Locate strongholds at End portal rings and offer an optional layer for unverified records and predictions.
- Preserve recessed tower walls under wide balconies in two- and four-block views. Invalidate old cached meshes for those levels.

- Keep both openings above and below raised bridge decks in two- and four-block grid views. Keep thin arches above the roadway when the coarse grid samples the deck.

- Move Places beside the dimension selector and add a scrollable server command reference with a README link.

- Restore manual detail settings from shared links and omit the setting in Auto detail mode.

- Use blue-slate controls with orange and cyan accents throughout the live viewer and both static demos. Make server sun tracking opt-in.

- Add local pins with JSON import and export. Rotate the MaiMap logo to show north as the camera turns or tilts.

- Group placemarks into searchable categories with per-browser visibility settings. Use the category command to regroup pins without moving them.

- Keep nearby floors, glass and partitions visible behind tall glazed facades at intermediate zoom.
- Share opaque model geometry across tiles, release unused mobile tiles and pack instance positions into one buffer per tile.
- Add keyboard navigation, collapsible mobile controls, paired zoom and rotation buttons and a combined Shadows menu.

- Stream only the model groups needed by visible terrain. Keep original model precision, lighting and textures.

- Group repeated models by the flags that affect their appearance. Size mesh buffers for captured geometry and skip unused vertex allocations for rectangular terrain.
- Preserve wall panels and window frames under transparent roofs on wide maps using the detail already loaded for openings.

- Keep bridge openings visible on wide maps without building every nearby model after live repairs. Use compact grid materials and reuse mesh caches on LAN HTTP.
- Restore padded frame reuse during pans with server sunlight and soften shadows near the horizon.

- Switch between the Overworld, End and saved modded dimensions. Each has a separate database, map URL and history. The Nether is excluded.

- Load the live tile index by region, refresh available server meshes in open tabs and share a GPU upload budget while moving.
- Reuse decoded materials on mobile and limit parallel page decoding in both the live viewer and static exports.

- Refresh the district demo with Forge captures for connected steelwork, rooftop tanks and glass doors. Check their geometry after export.

- Reduce memory use when exporting a small area from a large map and share identical captured geometry across lighting variations.

- Recompress static assets losslessly at export time when it saves space.

- Keep short openings beneath elevated structures visible on the two-block grid, including tiles that only store full detail.
- Remove internal water faces around submerged plants and waterlogged models. Rebuild the village preview and its precomputed geometry.

- Add a 512 × 512 vanilla Minecraft 1.21.1 village demo with precomputed geometry.
- Update the modded demo and exports to use the optimized desktop renderer, parallel grid loading and persistent browser mesh caching.
- Automatically prepare shared geometry from published tiles after desktop visits. Refresh recent views after edits and stream the results through read-only routes.
- Retain higher terrain detail at wider desktop zooms. Accelerate grid merging with WebAssembly and reuse repeated opaque model attributes without reordering faces.
- Refresh newly visible terrain more often after long pans. Batch tile updates, read cached meshes in a worker and speed up depth sorting for glass and water.
- Store opaque rectangles once per face and reuse completed tile meshes in a bounded desktop browser cache. Cached views skip terrain prefetch and start meshing workers only on a miss.
- Load visible terrain directly at intermediate zoom on desktop. Share decoded grids between workers and pipeline HTTP/2 writes.
- Precompute browser texture cells within the existing model cache budget and preserve original PNGs where canvas color handling matters.
- Added optional HTTP/2 over TLS with separate HTTP and HTTPS switches, configurable ports and PEM certificate paths.
- Stream compressed region and asset batches so the viewer can decode each member as it arrives.
- Retain individual blocks over a larger area on desktop. Mobile limits stay unchanged.

### Server controls

- Operators and the server console can check status, start, stop or restart the hosted map without restarting Minecraft.
- Use `/maimap render` to rebuild a saved area, `fill` to cover gaps, and `cancel` to stop an area job. These commands never generate Minecraft chunks.

### Places and navigation
- Show saved biome names with live hover coordinates, including vertical biomes on 1.21.1.

- Add and remove placemarks from the console or in game. Search the scrollable Places list and sort by name or distance from the map center.
- Toggle structure layers for villages, strongholds and other recorded structures. Supported Forge pregeneration runs also supply predictions. Saved locations take precedence.
- See coordinates under the pointer. An approximation sign identifies simplified terrain.

### Forge 1.12.2 rendering
- Replay initial server tile updates in a detached neighborhood so saved network blocks render their actual connection arms.

- Match captures to saved Forge registry names before normalizing block colors and other variants. This keeps adjoining stained panes connected.
- Keep proven camera-facing sprites when a second capture freezes the same quad at a single angle.
- Repair unresolved materials on older generated terrain with isolated Forge defaults and remove unregistered numeric placeholders from detail and overview layers.
- Respect removed blocks that Forge substitutes with air. Keep registered blocks whose assets are missing available for recapture.
- Add [saved-world repair and verification](tools/replay/README.md) for hidden multiblock supports, paired blocks and renderers that need neighboring chunks attached during initialization.
- Limit pending geometry during bulk repairs and append compressed catalog rows without reprocessing older meshes on each write.

- Live updates to imported maps now use matching Forge captures, including custom multiblocks and invisible supports. This fixes cases where edits replaced a detailed model with cubes.
- Reuse an unambiguous captured sprite when an unresolved block has the same registry name and metadata. Static exports keep those sprite references.
- A trusted client can now refresh nearby models on a dedicated server through a private shared folder. The feature is optional and off by default.
- Recheck loaded chunks after edits, on reconnect, after texture reloads and periodically for silent changes. This includes configured textures that change without a block ID or metadata change.
- Split dense chunks into bounded batches. Publish the completed chunk together and keep previous observations where a renderer failed.
- Capture tile renderers that can bypass the tessellator using cached vertex buffers. This restores geometry such as sloped wings when a CPU rendering path is available.

See the [setup guide](README.md#refresh-configured-blocks-on-forge-1122) for capture requirements. Previously stored maps may need a fresh client visit to recover missing details.

### Timeline

- Fix 404 errors when a historical view spans multiple regions.

- Keep daily history indefinitely with `keepDailyForever=true`. The default retention schedule stays unchanged.
- Compact existing timeline records and load historical tile metadata by region. Share unchanged 16 × 16 groups of detailed geometry when the patch is smaller.
- Reclaim unused intermediate files on imported and native maps after a 24-hour grace period. Preserve overview files, historical model catalogs and geometry bases.
- Check the cached Forge bridge against its sources before packaging a release.

### Performance and reliability
- Serve compressed map assets directly from SQLite, reuse terrain across detail requests and snapshots, and retain four live revisions. Static exports remain self-contained.
- Stream shared mesh compression to reduce peak heap use. Keep pixel alignment stable as the live sun advances.
- Load the final terrain directly at regional desktop zoom. Reuse compressed downloads and decode individual models from indexed gzip pages. Stream large map publications to reduce peak Java heap use.

- Load textures and terrain together on desktop, reuse nearby tile data and batch display updates. Serve small tile responses promptly and rebuild the live index without decoding every palette.
- Store changed tile references in SQLite and stream timeline playback. Skip unchanged intervals and preserve existing snapshot files.
- Log unexpected hosted map exits and retry up to three times without restarting Minecraft.
- Keep finer terrain at regional desktop zoom levels while bounding the number of visible cells.
- Reduce the client capture time budget from 1.5 to 0.85 ms per frame. Back off when the integrated server is busy. Cache block names, halve the pending batch limit, reuse texture readback memory and coalesce client notifications for neighboring chunks.
- Refresh the map after an explicit capture even when a shared filesystem reports the same modification time. The server processes capture notifications on its journal thread.

## 1.0.0

Initial versioned release for Forge 1.12.2 and NeoForge 1.21.1.
