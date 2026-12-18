# MaiMap technical guide

For installation, your first map, and the web server, start with the [user guide](README.md).
Planned integrations are documented separately in the [JourneyMap proposal](docs/journeymap.md).


## Using the installed JAR

Download the [Forge 1.12.2 JAR](releases/maimap-1.2.0-forge-1.12.2.jar) or [NeoForge 1.21.1 JAR](releases/maimap-1.2.0-neoforge-1.21.1.jar) and put it in the server’s `mods` folder. Start Minecraft normally. MaiMap writes `config/maimap.properties` on first start and serves the map at `http://127.0.0.1:8139/` by default. See the [installation guide](README.md#quick-start-with-forge-or-neoforge) for textures, client captures and network settings.

Run the commands below from the server directory using the same Java installation as Minecraft. For NeoForge, replace `mods/maimap-1.2.0-forge-1.12.2.jar` with `mods/maimap-1.2.0-neoforge-1.21.1.jar`. All commands here use the installed JAR. You can skip the source and build sections.

| Task | Command |
|---|---|
| List entry points | `java -jar mods/maimap-1.2.0-forge-1.12.2.jar --help` |
| Save a PNG | `java -jar mods/maimap-1.2.0-forge-1.12.2.jar --screenshot --site maimap/overworld -o surface.png` |
| Export a 1,000 × 1,000 static map | `java -jar mods/maimap-1.2.0-forge-1.12.2.jar --export maimap/overworld my-map 100 -100 1000` |
| Check a Forge pregen job | `java -jar mods/maimap-1.2.0-forge-1.12.2.jar pregen --center 100 -100 --radius 500 --dry-run` |
| Run a separate read-only host | `java -jar mods/maimap-1.2.0-forge-1.12.2.jar config/maimap-reader.properties` |

For the reader, **first** create the [read-only configuration](README.md#run-independently-or-share-one-map) with `readOnly=true`, a different port and the same `dataDir`. Only one writer can own the map. The screenshot and export commands read the published map directly and exit. They can run with Minecraft online or offline. For custom paths, replace `maimap/overworld` with the published directory beside its live MVStore files.

**Standalone pre-generation for Forge 1.12.2** runs only when an operator invokes `pregen`. The dry run above checks the job. For actual generation, each worker copies the local Forge installation, mods and configuration into a temporary workspace and launches a separate Java process with a loopback-only Forge server. Only use a trusted modpack. On Linux the worker uses `nice` and `ionice` when available. Hosted mapping reads saved chunks and never starts these Forge workers.

## Screenshots

No display, browser, source checkout or additional software is required. The camera center uses X, Y and Z in blocks. Span is the vertical field of view in blocks. The file defaults to `surface.png` in the current directory and replaces an existing file of the same name.

```sh
java -jar mods/maimap-1.2.0-forge-1.12.2.jar --screenshot --site maimap/overworld --center 100 149 -100 --pixels 1280 720 --span 340 --sun-az 225 --sun-alt 49 -o surface.png
```

To reuse a view, copy the map URL after positioning the camera. Quote it so your shell preserves the ampersands. The command reads coordinates from the URL locally. Choose the correct dimension with `--site`.

```sh
java -jar mods/maimap-1.2.0-forge-1.12.2.jar --screenshot --site maimap/overworld --view "http://127.0.0.1:8139/?x=100&y=149&z=-100&az=45&pitch=30&span=340" -o town.png
```

| Option | Effect |
|---|---|
| `--pixels W H` | Set PNG size, default 1920 × 1080. |
| `--az 45 --pitch 30` | Set camera heading and elevation in degrees. Pitch ranges from 12 to 85. |
| `--sun-az 225 --sun-alt 49` | Set fixed lighting. These are also the defaults unless the URL specifies angles. |
| `--world-time 6000` | Use the overworld sun at a tick count instead of explicit sun angles. |
| `--no-shadows` | Skip the sun depth pass. |
| `--dynmap-grid --tiles 8 4 --zoom 2` | Align to the Dynmap grid with 256 pixels per tile. Use with `--center` and omit `--span`. |

The PNG uses the latest saved map at full detail, including captured blocks and rails. It excludes UI, players, pins and history. The software renderer shares the map’s geometry but uses a fixed shadow map, nearest mip level and up to two translucent layers per pixel. Glass, fine lines and shadows can differ from the WebGL viewer. Large images render in bands and can take substantially longer. The command never loads Minecraft chunks.

## Adding Minecraft versions

* Keep loader APIs in the [Forge](forge/src/local/maimap/Bridge.java) or [NeoForge](neoforge/src/local/maimap/NeoBridge.java) entry point. The NeoForge adapter targets 21.1.372 on Java 21. Both share the supervisor, asynchronous save journal and clock sampler. Events carry only dimension, chunk coordinates and time. The map process opens saved regions read-only. It has no Minecraft classpath and cannot request chunks from a server.
* Add save adapters in [WorldSource](engine/src/local/maimap/engine/WorldSource.java) and asset handling in [Models](engine/src/local/maimap/engine/Models.java). Data versions 1343 and 3955 cover the two current targets. Unsupported saves fail explicitly. The 1.12.2 reader expects the Forge registry. Modern palette decoding supports full chunks, padded long arrays, signed section Y and waterlogging. Region compression supports gzip, zlib and uncompressed chunks. LZ4, complete biome tinting, arbitrary custom renderers and automatic client model capture are outside this first port.
* Both readers feed the same [surface extractor](engine/src/local/maimap/engine/Surface.java). Keep new adapters within the same material and geometry contract. Future game versions that fit this contract require no schema or viewer changes. Genuinely new rendering primitives may require an extension.

### Modded block appearance

The Java map writer resolves models from resource files. The model report beside the database lists the material sources referenced by the latest surface tiles, grouped by state. A state can have several sources across different positions.

| Source | Meaning |
|---|---|
| `forge` | Geometry observed in a loaded Forge 1.12.2 singleplayer world |
| `forge-registry` | Baked model from a matching Forge client, keyed by registry name and saved metadata |
| `model` | Resource model, possibly the first variant if state properties were unavailable |
| `texture` | Same-name texture without a usable model |
| `particle` | Approximate surface using the model’s particle sprite |
| `unresolved` | No usable texture. The viewer uses its placeholder. |

A resolved texture does not guarantee the correct shape. With `clientModels=true` in singleplayer the client samples loaded mod blocks up to eight chunks away using Forge baked models and, optionally, the tile renderer’s normal tessellator submissions. The bridge writes local samples under `rendered/` in the save-specific bridge directory. The writer checks coordinates, registry name and saved metadata before using a sample. Empty or missed observations preserve the previous sample. Sampling can take a minute or more. Reloading resources or reopening the world starts another pass.

For special renderers the companion watches up to four selected tile entities for one render frame. A temporary delegate forwards each normal call, copies supported atlas vertices from a duplicate buffer view and restores the uploader in a finally block. It never asks for a second draw or changes the VBO setting. The observer skips offscreen tiles, fast batched renderers, non-atlas textures and unavailable CPU sprite pixels. A newly placed block can show the basic preview until a capture arrives and the server reconciles the saved terrain.

Sampling shares the render thread with the game. The time budget can be exceeded by a single expensive renderer. Shaders, direct OpenGL calls, very large meshes, animation and renderer-generated text may be missing or look different. A map can include visible content from custom screens. Inspect it before sharing. Disabling sampling stops new captures and leaves cached geometry and history in place. A dedicated Minecraft server has no client renderer. It cannot reproduce arbitrary client-side models from server JARs alone.

The optional Forge 1.12.2 client export runs at the main menu with `-Dmaimap.exportModels=true`. It enumerates registered saved states, queries all supported render layers, six faces and unculled quads, and saves first-frame sprites at 32 × 32. It skips missing sprites, custom render types and meshes exceeding 4,096 quads. It retries some failures using an isolated block surrounded by air. No chunk is loaded. Check `mods.tsv` and `coverage.tsv` inside `maimap-models.zip` for provenance and results. Keep the file private because it contains mod assets.

Each server has one optional registry input, `maimap-models.zip`. MaiMap opens that ZIP once per model loader and reads individual states as needed. The `--export-models` command creates offline copies only. MaiMap never scans for additional ZIPs in export directories.

Each dimension has its own live `<site>.mv`, `<site>/snapshots/timeline.mv` and disposable `<site>-cache.mv`. The live store holds terrain, models, sprites, identity, placemarks, structures and publication metadata. Every base file can have a matching `.head` and multiple `.run.*` files. Back up the entire directory with the writer stopped. Copying the base alone loses updates.

[Convert a SQLite map offline](tools/mvstore/README.md#upgrade-a-sqlite-map) into a separate directory and point both the writer and any mirrors at the new location. The writer refuses an unconverted SQLite map.

When reopening an imported map for live updates, MaiMap derives lookup tables and simplified grid materials from the published model pages in the map database. The disposable `<site>-cache.mv` database caches up to 32 MiB of these results. Each record uses the content hash of its source page and a checksum. Changed, missing or damaged records rebuild during startup. The cache is disposable. Remove its entire file set only while stopped.

The writer reads the ZIP from the configured server root. For modded blocks, a matching observation at the position takes priority, then the registry model, then resource files. A default state can lack joins, biome colors, placement variants, animation or tile data. Forge registry coverage measures availability of geometry. It cannot verify in-world appearance. Changing the export triggers a rebuild of current Java-format tiles on startup. Older imported maps only replace unresolved modded materials, preserving existing captures and stored terrain. This first upgrade can take several minutes and use additional disk space. It cannot reveal surfaces omitted by the original scan.

Both the archive writer and new maps read position samples from the bridge. Keep the matching `rendered/` directory with a save when moving a map. An empty sample can suppress a multiblock support. Overwriting it with a default cube can hide the entire structure. A dedicated server cannot run a client renderer by itself. See [trusted client setup](README.md#refresh-configured-blocks-on-forge-1122) for automatic refresh.

The sampler checks already loaded overworld chunks within eight chunks of the player. It alternates first visits with overdue refreshes. A client block update schedules the affected chunk and touching boundary neighbors, even if metadata is unchanged. The minimum interval between scans is five seconds. Singleplayer saves also qualify after 30 seconds. A five-minute sweep catches silent changes visible to the client. These are scheduling thresholds, not delivery guarantees. Reopening a world or reloading textures clears scan and sprite caches. Mod changes take effect when the updated client revisits the area. Unvisited captures remain available. The sampler cannot detect data a mod never sends to the client.

The client budgets 0.85 ms per frame for scanning. In singleplayer the budget drops to 0.25 ms when recent server ticks average at least 35 ms and scanning pauses at 45 ms. A single Forge renderer can overrun that budget. One background writer compresses batches of up to 24,576 quads and 4,096 positions. Failed positions retain existing observations. Completed files replace the previous chunk atomically. A trusted multiplayer client signals changed chunks with coordinate markers under `rendered/ready/`. The server drains up to 128 markers per refresh interval (about 12 seconds) through its existing save journal. Only the server writes the journal. The share grants write access to map assets, so restrict it to one trusted producer. Server address matching is a client-side safeguard, not authentication. No client observations are accepted over the public map HTTP interface.

For an unresolved archive material the viewer can reuse a single centered, camera-facing quad captured for the same registry name and metadata. Multiple captures disable this fallback. The catalog carries a material reference so detailed tiles can deduplicate exposed faces into one sprite per block at load time. Static exports remap both ends of this reference.

### Surface format 1

The live store uses typed key-value maps for blobs, scenes, LODs and catalog data. A `map_state` row records bounds, a save path fingerprint and the committed journal offset. The single writer replaces changed tiles and assigns stable catalog indices. The browser requests content-addressed gzip resources. The published table maps their public names to compressed data in blobs. Only registered names are served. Reads use pinned immutable generations, and responses release their cursors before network writes. The revisions table keeps the latest four cumulative patches so clients can skip intermediate changes. Its manifest includes vertical bounds and tile palettes. For older 1.12.2 sites with a paged catalog and MC01 archive, `ArchiveUpdates` uses the existing tile origins and preserves captured material numbers. It imports the previous journal position where available, then stores the cursor in `map_journal` in the same transaction as the terrain and revision. It patches existing tiles within published coverage, including wide pages. It does not recapture dynamic client models. The archive mode retains older objects for snapshot compatibility. Reserve `readOnly=true` for an explicit second reader.

* Detail marker `J` uses 15 byte planes in little-endian field order. Each row contains local X (u8), absolute Y (i32), local Z, side, width and depth or height (u8 each), local material (u32) and auxiliary data (u16).
* Grid marker `G` is followed by tile size and stride (u8 each), then row-major cells containing Y (i32), local material plus one (u32, zero for absent) and auxiliary data (u16). Current strides are 2, 4, 8 and 16.
* Keep asset indices stable across saves. A changed PNG gets a new digest. Timeline versions and older snapshot manifests keep the original blobs reachable. The [timeline settings](README.md#live-updates-and-timeline) control retention. Both writers use the same collection policy for published assets. Use a fresh directory for a complete rebake after asset changes.

## Saved dimensions

The engine discovers Forge `DIM*/region` folders and NeoForge `dimensions/<namespace>/<path>/region` folders alongside the save's `DIM1` End. It excludes `DIM-1` and `minecraft:the_nether`. The root supplies the data version and registries. Each dimension supplies its own region files and biome palettes. Discovery runs every 15 seconds when idle. One coordinator rotates through maps and submits one tile at a time to the existing worker pool. It compares region file times and fingerprints Anvil slot locations and timestamps per 128-block tile, including the chunk border used for neighbor joins. A completed cell is recorded even when its saved chunks contain only air. With `liveUpdates=false`, existing dimensions get an initial pass only.

The primary writer lock covers the sibling `overworld-dimensions` tree. Each surface has its own MVStore file set, catalog, history and publication. The HTTP and HTTPS listeners dispatch `/d/<key>/` only to registered maps. A read-only mirror discovers published maps from `dimension.txt` without a Minecraft save. Secondary maps use browser-side meshing and the shared model export. Position-specific Overworld samples cannot be reused across dimensions. Forge numeric clocks are read per dimension. Without a clock, the viewer uses manual lighting.

## Live publication

The Overworld writer consumes the save journal. Forge queues the dimension, coordinates and time of saved chunks. NeoForge journals Overworld saves. A background thread coalesces repeated notifications and appends to `updates.tsv` once a second. The map process polls every two seconds and waits for the region timestamp before reading. For existing 1.12.2 archives it handles up to 128 distinct overworld chunks per batch, waits at least 1.2 seconds and retries stale timestamps for up to 20 seconds. A waiting entry can delay later entries. A fresh map batches up to 32 dirty tiles and uses 1.5 and 30 seconds respectively.

The bridge locks `updates.lock` before opening `updates.tsv` for append. Once the map writer has committed at least 4 MiB, it takes the same lock and atomically replaces the journal with a fresh generation header and the exact unread suffix. A busy lock or more than 256 KiB still unread defers rotation. A new generation invalidates the old database offset even if the replacement has already grown past it. A standalone renderer and its bridge must share a filesystem that supports cross-process file locks and atomic replacement. Update both components together. Use one consuming map writer per bridge directory. Read-only mirrors do not consume the journal.

The browser polls `live-revision.json` every three seconds. Revisions include tile descriptors so a tab can skip intermediate updates. Model pages can grow while the viewer retains the current meshes. A changed sprite atlas or a change in tile coverage can require a page reload. Snapshot viewers stay pinned to their date.

For gzip-capable browsers the HTTP server sends tile bounds and content-addressed region references. Each region groups tile origins in a 512 × 512 block square, including negative coordinates. The browser fetches compressed palettes and file lists as needed. Immutable batches list the hashes of existing assets and share the static viewer’s download cache, decompression and overview path. A live edit retains unchanged members and fetches changed files individually. The full on-disk manifest stays available for screenshots, snapshots and export.

## Viewer branding

The README uses `assets/maimap.png`. After replacing that file with artwork of the same proportions, run `java assets/ViewerIcon.java` with a JDK 21 from the repository root. This embeds the 80 × 80 emblem in `viewer.html`. Rebuild the JARs and regenerate static exports to pick up the new header and favicon.

## Static downloads

The offline exporter tries maximum gzip compression on each asset and keeps the smaller encoding. This only affects export time. The browser still decodes ordinary gzip members.

Static exports group compressed assets by detail level and location in content-addressed binary files. The viewer downloads each requested file as a Blob. URL fragments identify byte offsets locally. Workers share downloads and decompress the members they need. Wide views start with an 8-block grid while the final detail loads. Close links go straight to the requested detail. Tile palettes are stored as compressed JSON in the page. Re-exporting an existing static site verifies pack hashes.

## Opening a pre-release archive

1. Stop the writer. Back up the map folder, adjacent databases and bridge directory. Preserve your settings. Older configs can still enable capture, structure publishing, tracking or history. Review them before starting. LAN listeners require `allowRemote=true`.
2. On first start with a pre-1.1.3 archive the writer stops before serving it and logs an `adoptExistingMap` value. Verify that the archive belongs to the selected save. Only then copy that exact line into the properties file and restart. Remove the line after successful migration. A boolean cannot approve a migration.
3. Keep the save identity in the live map database. The writer checks a digest of the save path, directory identity and world seed before opening the listener. The read-only mirror serves its selected publication independently of any save.

For a replacement world use fresh `dataDir` and `bridgeDir` paths. A changed save directory can trigger a mismatch even after restoring a backup. Replacing files in place with another world using the same seed may go undetected. Stop any independent mirrors before switching worlds.

## Timeline storage and recovery

The writer reconciles the published index with `snapshots/timeline.mv` on the first eligible interval after startup. It tracks subsequent changed tile keys in memory, including removals and refreshed overview pages. Individual tile records reference immutable assets. Each row is valid from its first timestamp up to, and excluding, its replacement. One MVStore publication commits the versions and date together. If no descriptor changed, the timeline gains no entry. Expiration deletes closed versions only when no retained date needs them.

The history store uses compact binary descriptors with a fixed DEFLATE dictionary, indexed 512-block regions and separate bounds. Retain the corresponding live store for model pages and other content-addressed assets.

The full timeline endpoint streams the selected versions as compressed JSON in a read transaction. The viewer requests `?packed=1` to get bounds, overview levels and catalog references. Detailed rows come from `/history-region/<timestamp>/<region>` as they become visible. Old gzip snapshots are projected into the same layout on demand. Only the last legacy projection is cached.

For S and J detail geometry, compare groups of records by their origin in a tile-local 16 × 16 grid. Keep the new group order and changed groups as a compressed patch when it saves space. Retain a full base and verify the decoded geometry before accepting a patch. Single-file and batch HTTP reads can reconstruct retired detail assets directly from that base. No playback depends on replaying a chain of patches. Other formats and small or expensive changes retain whole files.

A background scan checks the timeline. The writer checks the latest publication, including wide pages, before retiring published names and their unreferenced blobs. An unused asset must survive two scans at least 24 hours apart. A pass removes up to 2,048 files and checks archive scene, LOD and sprite references before releasing terrain blobs. Background compaction combines updates. Deletions hide data in the immutable base without shrinking it. Snapshot retention and file reclamation are separate operations.

The writer no longer reparses the complete HTML and builds another complete JSON string for each snapshot. Hosted recovery uses the existing supervisor thread. It waits for the child process to exit, reports the exit status and retries with bounded delays. It does not monitor stalled requests or restart Minecraft.

Forge tile entity capture temporarily requests the non-VBO path during the synchronous renderer call so that tessellator submissions remain observable. The original setting is restored in a finally block. An empty result gets a second attempt with the original VBO setting. MaiMap never combines the two passes. Direct GPU draws with no CPU path still require separate support.

### Model delivery

Automatic two- and four-block grids retain clipped structure pages. When a repair refers to a whole detail tile, the worker extracts floors and undersides from hinted columns and cuts openings in grid walls. It also samples the same faces along walls at least 12 blocks high, restoring material strips within the stitched faces without filling openings. Sampling is limited to 65,536 wall cells per tile. The hosted writer projects texture and color data into a bounded 16 MiB in-memory cache served through `batch/grid1`. Missing projections and model placements use the full catalog.

The live viewer uses `batch/parts1` to request 16-record groups from 512-record model pages. Workers share compressed groups by page hash and group number. Up to 16 groups travel together. The server stores each compressed group in its own MVStore entry and rebases each group’s lighting offsets while keeping global geometry references intact. On a miss the viewer requests the corresponding whole page through `batch/mesh1`. The host prepares groups on demand within the same cache budget. A derived page uses little-endian offsets for individual material records, a Float64 dictionary and Uint16 geometry indices. A low-priority encoder builds missing gzip pages as requests arrive. Requests can use the original encoding while the cache warms up. Read-only servers reuse existing pages. The cache is disposable and has a default disk budget of 128 MiB. The authoritative model pages, snapshot references and static exports keep their existing formats.

The mobile viewer decodes up to two model pages at once in one worker. It budgets 1.5 MiB for raw pages and another 1.5 MiB for decoded materials, apart from the current job. During movement the upload lanes share a 1 MiB mobile or 4 MiB desktop target per animation frame. An indivisible instance buffer can exceed this target.

## Web transport

The live HTML stores tile bounds in 512-block groups. Each group starts with its signed grid coordinates. Tile records contain publication ordinal, X, Z, width, depth, minimum and maximum Y, and version or zero. Ordinal and position use deltas from the preceding record, starting at zero. The viewer expands groups on demand, including for edits outside the current view. Prediction metadata stays in the archive.

The JDK serves HTTP/1.1 over plain HTTP or HTTPS. To enable HTTPS set `httpsEnabled=true`, `httpsPort=8140` (or any unused port), `httpsCert` to a PEM certificate chain with the leaf first, and `httpsKey` to the corresponding unencrypted PKCS#8 PEM key. Relative paths resolve from the server directory. Protect the key and keep it outside the map folder. Set `httpEnabled=false` for HTTPS only. A reverse proxy can terminate HTTP/2 and forward to a loopback HTTP listener. The viewer polls for revisions over HTTP with either transport.

With `webSocketEnabled=false` (the default), for non-loopback HTTPS binds, the engine relays encrypted bytes to its own ephemeral loopback HTTPS listener. This keeps the JDK HTTPS server from resolving each visitor’s IP address before the handshake. The relay runs one selector thread with up to 64 connections per bind and two 16 KiB buffers per connection. The HTTPS handler sees a loopback peer. Apply any source IP restrictions at the external firewall or proxy. No separate proxy installation or additional firewall port is needed.

With `webSocketEnabled=true`, a Java socket listener on each configured port accepts HTTP/1.1 and WebSocket upgrades. HTTPS and WSS terminate TLS at this listener. Ordinary requests pass to the JDK HTTP handler on a private, ephemeral loopback port. This hop is plaintext, so use a trusted host. Each bind allows 16 streaming sessions and up to 96 transport threads shared with ordinary connections. Idle threads retire after 15 seconds. No separate service or extra public port is required.

A desktop browser connects to `/_maimap/_` for the main map or `/_maimap/<dimension>` for another map. Use a reverse proxy that protects these paths, preserves Host and Origin, and forwards the upgrade using the same scheme. An HTTPS proxy with a plain HTTP upstream will fail the strict origin check and use HTTP batches instead.

The `maimap.v1` protocol accepts masked binary requests for cache hashes, cancellations, acknowledgements and change subscriptions. Camera selection, short-range prediction and cache inventory stay in the browser. It requests the two nearest full-detail meshes during fast approaches and cancels queued work when the selection changes. The server sends existing gzip members in chunks of at most 60 KiB with at most 12 unacknowledged frames. Each response has a big-endian request ID and total compressed size. A size of zero indicates a cache miss. Web requests cannot create capture records or supply geometry. The trusted Minecraft capture channel remains independent.

For maps with more than 64 regions, the live page lists content-addressed directories covering 2,048 × 2,048 blocks. The browser requests visible directories with a border for stitching. Static exports and snapshots retain self-contained indexes.

The renderer draws identical opaque model templates from a shared GPU buffer while any resident tile uses them. Each independently downloadable mesh still contains its own templates. Placements use compact offsets only when translation reproduces the expanded vertex coordinates exactly. Translucent faces stay in draw order.

Desktop viewers can warm up to two nearby compressed meshes during a pan or after 450 ms at rest. This uses the existing 12 MiB stream buffer. Static exports with precomputed geometry warm one pack at a time. Mobile and data-saver sessions skip predictive requests.

A one-byte opcode 5 subscribes to change notices (request ID and size both zero). Viewers fetch `live-changes.json?since=REVISION` on notification and periodically for recovery. A matching previous revision can use a patch of up to 128 tiles and 4 Mi characters of JSON. Readers further behind use the published revision.

With `livePreviews=true`, the hosted Forge 1.12.2 Overworld bridge uses 64 slots. Sixteen are reserved for player placements and breaks. At tick end it checks up to 16 final block states in already loaded chunks. The other 48 slots collect ordinary world notifications. A background thread drains it every 125 ms. The writer limits input to eight batches of 4,096 characters, 256 distinct edits and 16 saved chunks including neighbors per refresh. Each refresh has a shared 4 MiB NBT decoding allowance and a 128 KiB limit on numeric JSON output. These budgets exclude JVM object overhead and decoded block arrays. An oversized batch falls back to saves without clearing unrelated previews. Player actions take priority over background edits in the input queue, edit table and read budget. When the table fills, the oldest background edit expires first. Small batches share the read budget across refreshes. Only changed blocks and nearby faces need new reads. A verified later save supersedes those hints after publication. Previews expire after 90 seconds and never enter the map, history or persistent mesh cache.

The normal WebSocket path carries full-detail geometry and predicted nearby meshes. Smaller dependency requests, wide grids, snapshots, mobile and static maps retain their existing loading paths. The optional `stream=all` query also sends model part requests over the socket when capacity permits. `stream=0` disables WebSocket use for that tab. A stalled or disconnected stream releases outstanding requests to the ordinary HTTP path.

Each batch identifies immutable members by hash. A little-endian table gives the cumulative end offsets of up to 16 gzip members, including the table itself. Responses are capped at 4 MiB, or 16 MiB for atlas batches containing original PNGs. The server flushes at member boundaries. The viewer can decompress completed members before the rest arrive and retry individual URLs on failure.

The same cache budget covers `batch/atlas1` pages keyed by source hash. Each signed little-endian length represents a PNG when positive or a 32×32 RGBA cell when −4096. The writer preserves PNGs with color profiles, grayscale or ambiguous alpha rounding for canvas decoding. Pages with a mix of encodings work during warmup. The browser retries original assets individually if a batch fails.

Desktop live views share an 8 MiB decoded grid cache across workers and retain up to 20 MiB of expanded catalog pages across workers. At intermediate zoom they skip the coarse pass. The viewer looks up finished meshes before requesting any tile payloads. Missing tiles still share the same compressed region, terrain and model batches.

### Reusable desktop meshes

Opaque axis-aligned faces share a four-corner WebGL primitive. Each instance supplies a 32-byte record with the origin, far endpoints, texture, tint, direction and join fields. Sorted translucent faces, custom UVs and nonrectangular geometry use the existing vertex path. The instance path participates in picking, culling and both camera and shadow draws.

The live desktop viewer uses IndexedDB with SHA-256 keys. On LAN HTTP a JavaScript implementation computes the same content identifiers as Web Crypto. It caches only requested detail levels 1, 2 and 4, skipping provisional coverage and wide pages. Mesh keys hash the format version, catalog, scene origin, detail and grid mode, tile position, dimensions and content version, and the same data for adjacent tiles used for stitching. Tiles without individual versions use the immutable region hash. Any catalog change conservatively invalidates persistent geometry. Bump `meshFormat` for changes to meshing semantics or layout.

A dedicated worker reads and decompresses cached meshes on demand, transferring each decoded buffer to the viewer. While panning, the viewer checks coverage every 90 ms and batches tile arrivals for 32 ms. For one second after movement, new arrivals can trigger progress draws every 64 ms. Transparent groups of at least 256 faces use a stable radix sort on float depth keys.

After GPU upload a worker encodes finished geometry as 32-bit words. Two bits per word select the same field in the preceding record, a short backward reference, a dictionary reference or a literal. The background queue accepts up to 32 MiB of geometry. The browser evicts the oldest entries above 128 MiB of encoded payloads or 4,096 tiles. Browser storage overhead varies. Blocked storage, full quotas and unreadable entries fall back to normal rendering. The map archive, exports and historical snapshots retain their original formats.

The live viewer sends a GET for a settled selection after 650 ms. This carries a grid mode and up to 1,024 ordinals in the published map. The server resolves positions, neighbors, source assets, versions and output keys itself. No request accepts geometry, file paths, executable code or world data. The host holds up to 2,048 recent tasks in memory. Repeated interest and newer views take priority. The index tracks recently requested terrain for live edits. Changes are coalesced and rechecked for ten minutes after the last request. No task calls the Minecraft world or generator.

With shared geometry enabled, the writable map host owns one low-priority Java worker, using its own JVM and a 320 MiB heap limit. MeshTerrain and MeshSpans extract the visible surfaces from published assets. MeshBuilder writes compact WebGL buffers in bounded segments. MeshCatalog retains up to 32 MiB of decoded asset bytes between jobs. The worker has a 60-second job and idle timeout. Errors leave ordinary browser meshing available. The cache is derived from public map data and can retain old meshes until eviction. Set the compressed payload budgets with `geometryCacheMiB` and `modelCacheMiB`. The geometry cache also limits entries to 4,096 and uses demand order for eviction. Models, including all groups of a page, expire together in insertion order. The budget covers active payloads. Immutable runs and superseded data add disk overhead. Static exports and history are independent.

The host owns a separate `<site>-cache.mv` store. One writer drains up to 32 entries per commit from a queue bounded by 64 entries and 8 MiB. A full queue skips optional writes. The geometry index and its payloads publish together. To clear this cache stop the writer and mirrors and remove only the matching `<site>-cache.mv` and `<site>-cache.mv.*` files.

The desktop viewer checks its own cache first. HTTP batches group up to three full-detail keys or twelve grid keys in camera order on live maps. The read-only server routes stream a little-endian offset table followed by individual gzip members, with a maximum of 16 members and 16 MiB per request. Missing members invalidate that batch and the viewer rebuilds locally. After a new view settles, eligible desktop tabs revalidate the index at most once every 15 seconds. Unchanged indexes return HTTP 304. Refreshing the index does not evict displayed geometry.

Both loader builds compile the same Java 8 mesh worker. When changing the geometry format, compare decoded buffers and draw metadata against `viewer.js` and update both producers together.

Packed static exports derive their browser cache identity from the catalog, scene descriptors and compressed palettes before palette restoration. The scene contains immutable, content-addressed pack references. Desktop clients can read baked gzip members from an optional `meshes` table of mesh keys to pack ranges. The hosted vanilla village uses this table for all 256 full-detail tiles in the 2,000 × 2,000 preview. The smaller repository copy includes all 16 full-detail tiles. Its 512 × 512 area is centered at X 656, Z −304 on Java Edition 1.21.1 seed 42. To compare browser builds with the precomputed version, append `?sharedMeshes=0` to the locally hosted demo URL. The modded city demo and regular exports use the original packs and build missing geometry in the browser. No static page sends cache demand to the map API.

Run `electron review/mesh-cache.cjs` to check codec round trips, cache invalidation and eviction in an isolated browser partition.

## Developer tools

These sections are for contributors building from source.

Run these development examples from a source checkout. Set `MC_SERVER` to the installation that holds the world, mods and configuration. For example, use `export MC_SERVER="$HOME/minecraft-server"`.

### Build the Forge bridge

The source checkout contains the bridge source and build script. Build on a development machine with Bash and a JDK that supports `javac --release 8` (for example JDK 17). The result targets Java 8. Set `MC_SERVER` to the installed Forge 1.12.2 pack. The script uses its `minecraft_server.1.12.2.jar` and ASM 5.2 library.

Use a ForgeGradle 1.12.2 development workspace with matching Forge and MCP mappings. Compile the workspace and run its `createMcpToSrg` task if needed. Supply the mapped Forge/Minecraft development JAR with named client and server classes, the MCP-to-SRG TSRG file, and Gson and Guava from the matching installation. In the workspace used here, the mapped JAR is under `build/fg_cache/` and the mapping file is `build/createMcpToSrg/output.tsrg`.

```sh
export MC_SERVER=/path/to/your/forge-server
bash forge/build.sh /path/to/mapped-forge.jar \
  /path/to/build/createMcpToSrg/output.tsrg \
  /path/to/gson-2.8.0.jar /path/to/guava-21.0.jar
```

The intermediate `forge/.build/maimap-bridge.jar` is only used during packaging. Install the packaged JAR for both hosted and bridge modes.

## Build the all-in-one JAR

Use Bash, curl, sha256sum and a JDK 21 on Linux. For the 1.12.2 package, build the bridge above first. The dependency script verifies pinned hashes. Its NeoForge path downloads the official 1.21.1 client and mappings into a local development directory and remaps the compile classpath. Neither Minecraft nor the development classpath goes into the mod.

```sh
deps="$HOME/.cache/maimap-build"
bash forge/dependencies.sh "$deps" both
bash forge/package.sh "$deps" both
java -jar forge/maimap.jar --help
java -jar forge/maimap-neoforge-1.21.1.jar --help
```

The local build outputs are `forge/maimap.jar` and `forge/maimap-neoforge-1.21.1.jar`. The same JAR targets every operating system for each loader. Distribute only the file for your Minecraft version.

For a release, use the following command with the same prepared dependencies and bridge. It requires Java 8 for compatibility tests, OpenSSL and curl with HTTPS support.

```sh
JAVA8=/path/to/java8/bin/java bash forge/release.sh "$deps"
```

Both packages use ordinary JAR compression and fixed timestamps. The release script builds twice, compares bytes, validates the archives, checks the engine dependencies, exercises HTTPS using a temporary loopback certificate and runs engine tests before copying both files to `releases/`. Keep versions synchronized across both loaders.

Substitute `forge` or `neoforge` for `both` in both scripts to build a single target. The NeoForge target does not require a 1.12.2 workspace. The Forge target skips the modern client download. Refresh the bridge with `forge/build.sh` after editing its sources.

Both packages contain the same Java 8 engine JAR, viewer, Gson and H2 MVStore. The outer JAR starts a separate JVM using the current Java installation. The 512 MiB default limits heap. One or two extraction workers share that heap. Map storage and web serving run outside the game JVM.

### Embedded engine

The Forge 1.12.2 package includes `mcmod.info` with the original `surfaceatlas_bridge` ID. Its manifest declares `ContainedDeps: maimap-engine.jar`. Forge extracts the library from `META-INF/libraries/` using its versioned `Maven-Artifact` coordinate. NeoForge 1.21.1 uses `META-INF/jarjar/metadata.json` to select the same engine under `META-INF/jarjar/`. The engine declares the automatic module `local.maimap.engine`. See [Forge dependency extraction](https://docs.minecraftforge.net/en/1.12.x/gettingstarted/dependencymanagement/) and [NeoForge Jar-in-Jar](https://docs.neoforged.net/toolchain/docs/dependencies/jarinjar/).

ASM relocates Gson and H2 MVStore under `local.maimap.shaded` at build time to isolate them from mod dependencies. The map engine bundles no native libraries, JDBC driver or Netty classes. Forge network packets use the buffer API supplied by the game.

### Local checks

See [MVStore design, migration and measurements](tools/mvstore/README.md) and the earlier [published asset benchmark](tools/storage/README.md).

Run the session test in an empty directory. It starts two waiting pages on the same port in sequence. It requires no Minecraft process.

```sh
scratch=$(mktemp -d)
cp forge/maimap.jar "$scratch/"
javac --release 8 -cp forge/maimap.jar -d "$scratch" forge/SessionTest.java
(cd "$scratch" && java -cp ".:maimap.jar" local.maimap.SessionTest)
```

To check the shared engine against the official 1.21.1 assets, run the following after building both packages. The fixture uses a new synthetic region containing Y −64 and Y 319, waterlogged stairs, joined panes and two biomes. It checks detail and LOD output and updates a Java 8 database on Java 21 while retaining earlier tile files.

```sh
JAVA8=/path/to/java8/bin/java bash engine/test/check.sh "$deps/client"
```

Set `MAIMAP_TEST_ARCHIVE` to the reference archive directory beside its live MVStore file set for the location-specific regressions, including the cross-chunk dish and smaller antenna. The standard suite exercises synthetic links, empty supports, stale owners and portal rings without that private archive. Run `node engine/test/viewer-performance.cjs` to check the viewer mesher and layer filters separately.

## Vanilla seed explorer

Build the standalone 1.12.2 explorer on Linux with a JDK 21, Bash, curl, sha256sum, GNU find, cpio, gzip, bsdtar and ASM debug-all 5.2. The first build downloads pinned runtime dependencies. Serve the output directory over HTTP.

```sh
./build-vanilla-explorer --output ./public-vanilla --asm /path/to/asm-debug-all-5.2.jar
```

### Forge companion uploads

Forge 1.12.2 uses the optional `MaiMapModels1` channel. Both sides must opt in as described in the [capture guide](README.md#refresh-configured-blocks-on-forge-1122). The dedicated server grants a connected player permission by UUID or op status. An offline server must explicitly enable offline trust. Clients sample non-vanilla tile entities in loaded Overworld chunks up to eight chunks away. The network path skips sign tiles and empty renders. This does not run Minecraft world generation. A resource reload, nearby block notification or periodic rescan revisits the model. A mod that never sends its changed appearance to the client cannot be captured this way.

The client writer offers a compressed batch digest and sprite IDs. A connection-local cache skips the last identical batch for a chunk. The server requests missing 32×32 pixel arrays, verifies their IDs and encodes its own PNGs. Geometry is a bounded gzip stream of typed quads. No network packet specifies a filesystem path. The server checks up to 64 placements per sender per tick against an already loaded chunk watched by that player. A single background writer merges valid rows into the existing capture page and signals the normal journal. This validates block identities but cannot prove the client drew them truthfully.

For manual shared-folder capture, set both `-Dmaimap.captureServer=play.example.org` and `-Dmaimap.captureRendered=/private/bridge/rendered` on one trusted client with write access. An active Forge grant takes precedence. Disable network capture when using a separate shared-folder writer. Keep these folders private.

### HTTPS viewer regression test

For development, run Electron against a trusted local HTTPS mirror with a working GPU. For the remote HTTPS path, set `MAIMAP_TEST_HOST` to the trusted server IP and use that IP in the URL. Loopback alone does not exercise visitor address resolution. Pass multiple quoted URLs to compare builds using the same camera and an empty browser profile for each run. The test prints the negotiated protocol, first visible terrain and time to settle with shadows after navigation, zoom and drag. Times are in milliseconds and include a 160 ms stability check. Compare detail steps and mesh counts alongside timings.

```sh
electron engine/test/https-viewer.cjs 'https://127.0.0.1:8140/?x=1856&y=149&z=-12848&az=45&pitch=30&span=1692.0938&sunSync=0'
```
Set `MAIMAP_INTERRUPT=1` to zoom and drag as soon as the first terrain appears. The result includes whether loading was still active and the time to check camera displacement after the first two mouse moves.

Set `MAIMAP_ZOOM_IN=1` for a ten-step zoom from the wide view into full detail. Set `MAIMAP_EXPECT_STREAM=1` to require actual deliveries on a map with a warm geometry cache. Use the same URL with `stream=0` and unset the delivery assertion to compare HTTP.
