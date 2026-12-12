# MaiMap technical guide

For installation, your first map, and the web server, start with the [user guide](README.md).

Run the examples from this repository. Set `MC_SERVER` to the installation that holds the world, mods and configuration. For example, use `export MC_SERVER="$HOME/minecraft-server"`.

## Build the Forge bridge

The source checkout contains the bridge source and build script. Build on a development machine with Bash and a JDK that supports `javac --release 8` (for example JDK 17). The result targets Java 8. Set `MC_SERVER` to the installed Forge 1.12.2 pack. The script uses its `minecraft_server.1.12.2.jar` and ASM 5.2 library.

Use a ForgeGradle 1.12.2 development workspace with matching Forge and MCP mappings. Compile the workspace and run its `createMcpToSrg` task if needed. Supply the mapped Forge/Minecraft development JAR with named client and server classes, the MCP-to-SRG TSRG file, and Gson and Guava from the matching installation. In the workspace used here, the mapped JAR is under `build/fg_cache/` and the mapping file is `build/createMcpToSrg/output.tsrg`.

```sh
export MC_SERVER=/path/to/your/forge-server
bash forge/build.sh /path/to/mapped-forge.jar \
  /path/to/build/createMcpToSrg/output.tsrg \
  /path/to/gson-2.8.0.jar /path/to/guava-21.0.jar
```

Copy the resulting `forge/maimap-bridge.jar` to the server’s `mods/` directory while Forge is stopped. Start Forge with the server directory as its working directory so its `maimap-bridge/` journal is at the path used in the user guide.

The Forge registry ID stays unchanged for existing saves. When upgrading the optional capture worker, replace its JAR, use the `-Dmaimap.capture=true` flag and put its exchange files under `maimap-capture/`. The server journal is separate and defaults to `maimap-bridge/`.

## Build the all-in-one JAR

Build on Linux. Compile the Forge bridge above, then supply an unpacked relocatable, glibc Linux x86-64 CPython 3.12 prefix with SQLite, zlib, SSL and ctypes built into the executable. The tested build uses the uv-managed python-build-standalone distribution. A system interpreter with shared extension modules is unsuitable.

```sh
curl -fL https://www.python.org/ftp/python/3.13.12/python-3.13.12-embed-amd64.zip -o /tmp/maimap-python-win.zip
python3 forge/package.py "$HOME/.local/share/uv/python/cpython-3.12-linux-x86_64-gnu" /tmp/maimap-python-win.zip
java -jar forge/maimap.jar --help
```

Packaging verifies the [Windows embeddable archive checksum](https://www.python.org/downloads/release/python-31312/). The JAR contains the viewer, an allowlist of map modules and two runtimes. The JVM extracts only the matching runtime into a temporary directory under the Linux working directory or Windows temporary folder. Allow execution there. Normal shutdown removes the extracted files. The JAR contains no Minecraft assets or world generator. Check bundled runtime notices before redistributing binaries.

To test two successive integrated sessions without running Minecraft, use a fresh temporary working directory and a JDK that supports `--release 8`.

```sh
scratch=$(mktemp -d)
cp forge/maimap.jar "$scratch/"
javac --release 8 -cp forge/maimap.jar -d "$scratch" forge/SessionTest.java
(cd "$scratch" && java -cp ".:maimap.jar" local.maimap.SessionTest)
```

On Windows, use `.;maimap.jar` as the classpath. The test opens two waiting pages on the same port in sequence and checks that map and journal locations are distinct. Singleplayer keys use the save folder name and a hash of the canonical save path. An explicit `clientJar` overrides classpath lookup.

The service runs outside the game JVM. The default is one extraction worker, with two allowed. The default 1,536 MiB limit applies separately to the HTTP process, coordinator and each Python worker. Linux limits virtual address space. Windows uses a Job Object with a per-process committed memory limit and terminates its workers on host exit. The service serves a single 16–5,000 block square. The location table in each Anvil region filters missing chunks before extraction, including neighboring samples. It only consumes saved updates in the selected bounds. The bundled bridge queues coordinates on Forge chunk saves, without subscribing to per-block updates or hashing tile data. A low-priority thread coalesces saves and writes the journal and clock samples once a second. The game thread still samples dimension clocks. The hosted renderer competes for machine resources even though it runs outside the game JVM. Keep the lightweight bridge and separate capture tools for workflows that require client-side render passes. Only one service should manage rotation of a given server's journals.

### Smaller builds

The packaging command produces four alternatives in `forge/`. Sizes are approximate decimal MB. All four support hosted and standalone operation. Install only one.

| Artifact | Size | Python requirement |
|---|---:|---|
| `maimap.jar` | 25.68 MB | Both runtimes included |
| `maimap-linux.jar` | 14.65 MB | Linux x86-64 runtime included |
| `maimap-windows.jar` | 11.09 MB | Windows x86-64 runtime included |
| `maimap-slim.jar` | 0.145 MB | Local CPython 3.11+ with SQLite and the standard library |

Slim uses `python3` on Linux and `python.exe` on Windows. Set `pythonExecutable` in `config/maimap.properties` to an absolute executable path if Forge cannot find the interpreter. Use a regular Python installation that can import modules from the script directory. The separate `maimap-bridge.jar` only provides events and capture tools.

## Forge 1.21.1 feasibility

This is a port plan. The current implementation targets 1.12.2 only.

| Component | Proposed change |
|---|---|
| Forge entry point | Separate Java 8 and Java 21 builds. Share the map supervisor and journal protocol. |
| World reader | Select an adapter by save data version. Read only saved, complete chunks and expose section palettes, light, biomes and block entities. |
| Materials | Map namespaced block names and sorted state properties to compact local IDs. Resolve variants, multipart models, resource paths and biome tinting per version. |
| Geometry | Use dimension minimum Y and height. Keep the surface search, joins and coverage logic independent of legacy metadata. |
| Storage and browser | Keep SQLite tables, content hashes, history and HTTP routes. Add a versioned geometry and LOD encoding for signed heights. Retain existing decoders. |

[Forge 1.21.1](https://files.minecraftforge.net/net/minecraftforge/forge/index_1.21.1.html) uses the [Java 21 toolchain](https://docs.minecraftforge.net/en/1.21.x/gettingstarted/). Inspection of [Forge 52.1.0 sources](https://maven.minecraftforge.net/net/minecraftforge/forge/1.21.1-52.1.0/forge-1.21.1-52.1.0-sources.jar) confirms that `ChunkDataEvent.Save` is available. Queue coordinates and wait for disk publication as in the old bridge. Start with the overworld and retain dimension 0 in the journal. Use namespaced dimension keys for a future multi-dimension protocol.

[Mojang’s chunk format changes](https://www.minecraft.net/en-us/article/caves---cliffs--part-ii-out-today-java) moved block states and biomes into section palettes. The current `anvil.py` reads legacy `Level.Sections`, numeric IDs and nibbles. Both `district.py` and `live_refresh.py` look up the old FML registry. Move those dependencies behind the same adapter so bulk and incremental renders agree. The standalone reader must work without starting Forge.

The existing `storage.REC` and `wide_lod.CELL` both reject Y = −64, 256 and 319. A constant offset cannot fit 384 levels into 256 values. Add signed 16-bit heights for new detail, facade and overview records, and split overly tall rectangles. Update the CPU decoders and neighbor stitching in `viewer.js`. WebGL vertex positions already use floats. Keep old snapshots readable without rewriting them.

Prove the format first on a saved-world fixture spanning both height extremes, waterlogged stairs, connected panes and a biome boundary. Compare a full export with a live rebuild and open a legacy snapshot in the same viewer. Budget separately for Forge client model capture and seed generation.

## Pregenerate map tiles without expanding the server save

For a Forge 1.12.2 overworld, run this command from MaiMap:

```sh
./pregen-map-tiles --server "$MC_SERVER" --center 1856 -12848 --size 5000 \
  --site district-5000
```

The centre uses block X and Z. Size is the side length in blocks (16–5000). To request a single chunk, use size 16 and centre it on `chunkX * 16 + 8, chunkZ * 16 + 8`. The capture argument is optional. For another world under the same pack, pass `--world /path/to/save`. The command needs Java 8, the matching installed Forge pack and writable scratch space beside the map output. Serve the completed directory with `python3 serve.py --site district-5000 --port 8140`.

The command copies the relevant Anvil regions, registry, seed, configuration and saved structure metadata to a private working directory. One disposable Forge process fills missing chunks in batches with neighbouring chunks available for decoration. MaiMap then copies only the newly generated chunk records into its private input, builds geometry and zoom levels and removes both temporary worlds. The map retains a bitset of predicted chunk coordinates. The JSON report beside the output lists saved columns, predicted columns and predicted chunks. Predictions reflect the installed pack and generation order at export time. Use a consistent backup as the input for a reproducible capture of a busy server.

For saved terrain only, run `python3 district.py --server "$MC_SERVER" --center 1856 -12848 --size 5000 --site saved-5000 --verify`. The running Minecraft server does not need to be stopped for either command. The bridge supplies its clock and records block changes. With live updates enabled, the map worker rebuilds affected terrain after Minecraft saves the edited chunk.

## Wide views

Published districts at least 2,048 blocks across have a terrain pyramid in the site directory. Each compressed page holds 64 × 64 samples, four edge-height strips and a surface palette. A worker can build its textured mesh without fetching neighboring pages or full block models. The viewer selects a 16, 32, 64, 128 or 256 block spacing using screen scale, projected area and a smaller mobile budget. Closer views still use the original tiles.

Pages start on a common world grid. Each coarser sample chooses a real surface with the most frequent material and tint among its children, breaking ties by proximity to the median height. Thin structures can disappear at this scale. The source geometry remains in SQLite. The live publisher rebuilds affected pages, their boundary strips and parent pages. History manifests retain the original page hashes.

## Save an area as a PNG

Pass a published map directory with `--site`, or set `MAP_SITE`. The default is a 1920 × 1080 PNG centred on the map, written to `surface.png` in the current directory.

```sh
./gen-surface-pic --site "$MAP_SITE" --center 0 70 0 --tiles 8 4 --zoom 2 -o district.png
./gen-surface-pic --site "$MAP_SITE" --view 'http://localhost:8139/?x=0&y=70&z=0&az=45&pitch=30&span=48' --pixels 1536 1024 -o detail.png
```

`--tiles W H` specifies half-extents in 128-pixel tiles. Zoom zero gives 16 pixels per projected block and each zoom level halves that density. For the Dynmap Surface perspective (`iso_SE_30_hires`), add `--dynmap-grid` with `--tiles` and `--zoom` to match the tile boundaries used by dynmap-timemachine. Each zoom level snaps independently. A viewer URL supplies the centre, heading, pitch, span and manual sun settings. Match the browser canvas aspect ratio for the same framing. The renderer reads the local map files and works offline.

For repeatable shadows, set `--sun-az 225 --sun-alt 49` (the defaults) or use `--world-time 3000` for morning sunlight. Explicit angles override the matching URL settings. World time uses the vanilla Overworld sun path, repeating every 24,000 ticks. It affects shadow direction and visibility only. At night the map keeps its normal colors without sun shadows. Use `--no-shadows` to disable shadows at any time. Exports never follow the live clock.

Install Python 3, FFmpeg and Electron (set `MAIMAP_ELECTRON` to the executable if needed). On a Linux server without a graphical session, install `xvfb-run` and Xvfb. The command serves the export on a temporary loopback port, renders in a hidden window, and encodes the PNG one band at a time.

## Export a world

Run the exporter with Python 3.11+, a JDK, GNU cpio and bsdtar. The initial build downloads pinned VM and Java runtime dependencies. After that, the runtime cache can be reused offline. The local client JAR supplies vanilla assets. Use `--client` to select a different matching 1.12.2 JAR.

```sh
python3 export.py --server "$MC_SERVER" --output district-2000 --area 1856 -12848 2000 --capture review/capture/focal-capture.json
```

A running matching render worker can export the installed pack's block-state colors with `--worker-game /path/to/worker-game`. This reads tint indices from baked cube faces and calls Minecraft's registered block-color handlers. Add `--camera X Y Z` to capture geometry at a particular view. A later build can reuse the color file with `--tints /path/to/block-tints.json`. The colors apply throughout the district, including positions outside the captured views.

For position-dependent models, run the matching render worker on a copy of the save and use `--capture-region --worker-game /path/to/worker-game --area X Z SIZE`. It exports terrain quads in 64-block batches. For flowing water alone, use `--flowing-water` with the same worker and area. This captures Minecraft’s sloped surfaces and flow UVs at sunlit spreading and falling water, including neighbouring sources, and leaves the rest of the water in the compact terrain format. The worker reads runtime-generated textures from the stitched atlas and exports the registered state-to-model mapping alongside the tints.

Omit `--capture` when no matching game-renderer capture is available. Omit `--area` to export only the seed browser and generator bundles. The saved district and the seed generator serve different purposes. Player buildings and edits come from saved chunks. The generator reconstructs original terrain and decorations for unexplored positions.

Open `seed/index.html` and select a seed and profile. Vanilla opens the standalone explorer described below. The private Forge bundle contains the server code, Java guest, texture and model catalog, the saved Forge build, installed gameplay JARs, and the selected worldgen configs. The export report lists the included inputs and unresolved block metadata values. Supply additional pack-specific settings with repeated `--config` arguments. Custom client renderers can still use the optional render worker in `forge/`.

The district toolbar has a **Generate unexplored chunks** toggle. It starts a local worker on demand. Switching it off stops the worker and keeps the saved map available. Serve the export with byte-range support to load entries from the downloadable bundles independently. Add `--prewarm-vanilla` during export to checkpoint the vanilla JVM before it reads the seed. This increases bundle size and reduces first-chunk latency. Forge still starts cold for uncached, unbaked terrain. The district toggle checks published coverage first. Explicit prewarm and starter options also build a private vanilla bundle with its own asset page. Arbitrary new seeds use the vanilla generator. To make a known seed open immediately, add `--vanilla-starter-seed 12345` when running `export.py`. The default starter covers 9 × 9 chunks around the origin.

To prepare a different location in an existing vanilla bundle, run `python3 seed/vanilla_pack.py vanilla.maimap prepared.maimap --seed 12345 --chunk-center 10 -20 --radius 4`. This uses Java 8, bsdtar and the vanilla server and agent from that same bundle. Select the resulting file in the seed explorer. Prepared chunks work offline and use the same renderer as newly generated chunks. Java starts only when the current view needs terrain absent from both the bundle and browser cache.

For disconnected use, download the HTML and the desired `.maimap` file. Open the HTML locally, select the bundle and enter the seed. Terrain generation runs in a Web Worker. The guest's temporary world is discarded when the worker closes. Compressed chunk payloads are cached in the browser by generator signature, seed and coordinates.

The current viewer pans with a drag, orbits with right-drag or Shift-drag, and zooms with the scroll wheel. The camera stays above the horizon. The saved-chunk index supplied with the export keeps the district viewer from predicting over known player edits.

The bridge source retains opt-in client geometry capture. On a dedicated server it journals chunk changes and coalesced block states. Where a tile entity supplies a client update packet, the detailed local journal also records that packet. Render-time effects and block entities without a packet still require client support. The older installed bridge may have only the chunk journal.

The **Sun position** panel sets light-source azimuth clockwise from north and elevation above the horizon. **Follow server sun** reads the matching dimension through `/clock.json?dimension=0`. The Forge bridge publishes a dimension heartbeat every 100 world ticks in `maimap-bridge/clock-<dimension>.json`. Point `serve.py --bridge-dir` at that directory when it is mounted separately. The browser advances the sampled phase from a monotonic clock, synchronizes every 30 seconds, and eases small corrections over the next interval. Sun shadows switch off below the horizon. Baked vertex lighting retains its export-time appearance.

Use `export.py --capture-block namespace:name --worker-game ... --area X Z WIDTH` to collect all saved instances of a registry entry. The private renderer must have the same save, installed mods, and resource pack. Position-specific vertex colors share a geometry definition when two blocks submit the same shape. The private renderer records textured triangles and quads submitted through the Minecraft tessellator in the solid and translucent tile-entity passes, including overlays on baked blocks. Direct OpenGL draws outside the tessellator are unsupported.

A dated map snapshot references its own content-addressed catalog and terrain. Retain those files alongside the archived HTML to preserve old textures and models after a mod changes. Rebuild the latest catalog and refresh relevant position captures against the new pack when its appearance changes. The latest SQLite database is replaced on rebuild. New snapshots omit the live generator toggle. Archive the matching world-generation bundle separately to reproduce predictions for unexplored chunks.

## Earlier MaiMap prototypes

Open [the portable preview](preview.html) in a WebGL 2 browser. It contains five 96×96-block samples of the saved overworld. Glassworks opens on the blue-glass tower. Drag to orbit, shift-drag or right-drag to pan, and scroll to zoom. On touch screens, use one finger to orbit and two fingers to pan and zoom. Use the detail selector to compare the coarse geometry against the full model.

The same viewer can run on a machine without Minecraft, Java, or the world save. Copy the entire `preview-site` directory to a static web host. Its index includes the shared catalog and fetches immutable geometry files by area and detail level. The portable HTML embeds those files for offline review.

## Run it

From the MaiMap directory, the following commands rebuild the samples and serve them on loopback.

```sh
python3 build.py --server "$MC_SERVER" --verify-codecs --compact
python3 serve.py --port 8137
```

To build a different area, supply a center in **block coordinates**. Repeat `--area` to include several areas in the same atlas. Sizes from 16 through 192 are supported in this prototype.

```sh
python3 build.py --server "$MC_SERVER" --area Harbour -188 250 --size 128 --workers 4 --output harbour.html
python3 serve.py --site harbour-site
```

Build from a consistent copy of the save for a reproducible export. The supplied samples were read from the server directory without stopping Minecraft. The tool reads existing overworld regions and never requests chunk loads from the game.

## Current district catalog and distant glass

The 2,000 × 2,000 district references 17.18 MB of browser files including its HTML, excluding the optional seed runtime and review images. The catalog accounts for 8.45 MB. The SQLite archive takes 30.87 MB and keeps the original texture PNGs. The exporter shares model geometry across appearances and stores vertex lighting separately. The browser requests immutable material pages as tiles need them. With libpng available, the exporter prepares the same 32-pixel texture cells used by WebGL. Original PNG pages are supported as a fallback. Snapshots pin the catalog pages alongside terrain objects.

Coarse cells carry facade materials by direction and elevation. The exporter measures tall translucent facades in each 16-block column group. When these structures are large enough on screen, the viewer uses the detailed geometry for the facade and the floors behind it, including across tile boundaries. For the two- and four-block grids, the publisher writes a separate compressed geometry file for each tile with a qualifying facade or open span. The viewer clips its faces to the selected 16 × 16 cells and replaces those grid cells, preserving the occupied layers and openings. The eight- and sixteen-block grids still use a single surface height per cell. Ordinary opaque slab runs share larger quads with world-aligned UVs. [Matched blue glass screenshots](http://localhost:8139/review/glass-distance.png)

## What the storage tests found

All byte counts below are for real saved terrain. Each sample was encoded as unit faces, rectangles restricted to 16-block pages, rectangles spanning the sample, a heightfield with extra geometry, and dictionaries of exact 3×3, 4×4, 8×8 and 16×16 groups. Two additional candidates take out large rectangles before building the pattern dictionary. The builder measures the gzip-compressed result including placement tables and selects the smallest. With `--verify-codecs`, it decodes every candidate and checks the complete multiset of faces, material IDs, model instances and join masks against the input.

| Sample | Selected detailed format | Detail bytes | All three LODs, bytes | Existing Surface base tiles, bytes |
|---|---|---:|---:|---:|
| Spawn | Large rectangles and 3×3 patterns | 25,590 | 2,231 | 465,486 |
| Glassworks | Large rectangles and 3×3 patterns | 208,253 | 1,576 | 764,310 |
| Coast | Heightfield and rectangles | 10,557 | 890 | 423,276 |
| Highlands | 3×3 patterns | 62,854 | 3,210 | 823,504 |
| Forest | 3×3 patterns | 79,366 | 2,934 | 656,420 |

The five detailed payloads occupy **386,620 bytes**, compared with **869,563 bytes** for compressed unit-face records. All 15 coarse files together add **10,841 bytes**. The compact SQLite archive is **835,584 bytes**, including those payloads, 270,521 bytes of shared PNGs, the material and model catalog, indexes and SQLite pages.

The Dynmap column sums `ImageLen` for full zoom-zero `world/t` tiles touched by the projected unit-block bounds. All queried tiles existed. The tiles extend beyond the sample edges, can contain neighboring terrain, and may depict a different save time. The two renderers also differ in visual fidelity. This provides a reference footprint, not a whole-world compression ratio. Reproduce it for this server with `--dynmap-db ../mcforge12-2-dynmap.db`. The projection in [reference.py](reference.py) is specific to the installed southeast, 30°, 16-pixel-per-block perspective and 128-pixel tiles.

**Large flat areas and repeated structures behave differently.** The Coast rectangle encoder found one 3,900-block surface. In a generated ocean sample, the entire 64×64 surface became one rectangle, 29 bytes compressed. A regression fixture verifies that a uniform 100×100 surface becomes one rectangle and that adding a one-block hole preserves the hole. At Glassworks the selected encoding includes 519 large rectangles and avoids storing 281 duplicate pattern placements as separate definitions. Pattern identity includes material, model state, joined shape and connected-texture masks. Each placement supplies an origin and elevation. Dictionaries are local to an area and aligned to a fixed grid. Patterns shifted off that grid can be missed.

**Distance uses grouped terrain.** Each area has one detailed 3D payload and three coarse grids with 2-, 4- and 8-block cells. A coarse cell stores a representative height and dominant surface material. The browser builds the sides from neighboring heights. Thin structures, gaps under bridges, and railings can disappear at coarse detail. The HTTP viewer retrieves the selected level independently. The five sample groups are selectable islands. Continental navigation and a world-scale spatial index are outside this draft.

## Surface extraction and block appearance

The scanner reads legacy Anvil sections, saved skylight, biome IDs, the Forge registry, and the high ID nibbles used by this pack. A one-block halo supplies neighbors across chunk and region boundaries. Faces adjoining daylight and exposed partial models are retained. The default skylight cutoff of 1 keeps shaded exteriors and can include cave mouths. Raising the cutoff to 12 reduced Glassworks from 194,508 to 135,389 face or model records. It also removes some dark exterior detail. All threshold measurements are in [the build report](preview.json).

The renderer supports directional shadows, alpha-tested foliage, translucent glass and water, joined fences, gates, panes, straight-through walls, and inner and outer stairs. Supported connected textures use the four edge neighbors and four diagonals on the face, including the obscuring block one step outward. The compiler reads compatible native JSON cuboids, rotated elements, texture references and directional submodels from installed assets. The browser instances supported native meshes. Shape connectivity for native directional submodels uses a same-block neighbor heuristic.

I inspected the installed Dynmap 3.7-beta-6 bytecode for `PaneRenderer`, `FenceWallBlockRenderer`, `StairBlockRenderer`, and `CTMTexturePack`, plus its 1.12 texture and model definitions. The wall's upper neighbor can change its post, stair corners require additional neighbor guards, and a connected texture depends on which face is visible. The prototype implements these decisions for supported shapes. Chisel-style quarter-texture selection follows the 1.12 CTM layout. [Dynmap fence and wall renderer](https://raw.githubusercontent.com/webbukkit/dynmap/v3.0/DynmapCore/src/main/java/org/dynmap/hdmap/renderer/FenceWallBlockRenderer.java) · [CTM connection and quadrant rules](https://raw.githubusercontent.com/Chisel-Team/ConnectedTexturesMod/1.12/dev/src/main/java/team/chisel/ctm/client/util/CTMLogic.java)

**A mod can work without a special map definition.** The builder looks in the Minecraft client JAR and the installed mod JARs. Supply `--client-jar /path/to/minecraft-1.12.2-client.jar` if the local launcher copy is not detected. The normal build also uses existing Dynmap compatibility definitions where available. `--native-only` disables those definitions and Dynmap's bundled textures completely. Neither the viewer nor the HTTP server runs Dynmap.

I rebuilt all five samples in native-only mode. At Forest, 64 of 54,863 face or model records had no texture. At Glassworks, 107,058 records were unresolved, mainly in the Chisel-heavy construction. The compatibility-enabled Glassworks preview had 4,068 unresolved records. A resolved texture alone does not establish that a shape, orientation, or tint is correct. The report distinguishes representative variants and unknown textures. Unsupported appearances use fallback geometry or a neutral texture. Water levels are stepped, biome tints are grouped, and dynamic tile-entity renderers, animated textures, custom facade rules and arbitrary Java model loaders remain approximations. A pack-generated catalog of Forge's actual client-side baked models would address many of these cases without maintaining hand-authored mod mappings.

## Reading and writing in parallel

A configurable pool of worker **processes** reads, inflates and decodes many chunks concurrently. The coordinator assembles each area and its halo, resolves appearance, compares encodings and queues the result. A dedicated **database thread** owns the only writable SQLite connection. Its bounded queue applies backpressure. One transaction publishes a consistent catalog and scene set. A failed build rolls back to the previous atlas. Export reopens the committed database read-only. This draft processes geometry and compression one area at a time.

In a warm-cache benchmark of 290 chunk coordinates covering the five samples and their halos, one reader took **2.186 s** and four readers took **0.577 s**. These are medians of three runs per configuration, including transfer of the decoded arrays to the coordinator and hashing them there. All six output hashes matched. The measurement covers chunk input and decoding. It excludes model extraction, compression trials, SQLite publication and browser rendering.

## On-demand seed predictions

The map server can optionally accept prediction requests at `/predict`. Enable this only on a host that has the matching Forge pack, configs, Java 8 and a copy of the world metadata. Plain static serving needs none of them.

```sh
python3 serve.py --generator-root "$MC_SERVER" --port 8137
```

A request starts a separate Forge process in a temporary directory with its own config, world, registry metadata, loopback game port, and a spawn near the requested coordinates. It uses this world's `BIOMESOP` generator and options, runs Forge generation, exports the resulting surface, and discards the temporary Minecraft world. Forge **does write temporary region files**. Production chunks are never created or saved by this process. Requests that overlap saved chunks are rejected. The HTTP prototype permits one running job, coalesces duplicate requests and keeps up to 32 results for the serving session.

Two predictions were exercised. [The ocean at X 60000, Z −50000](seed-preview.html) had a uniform water surface. [The inland preview at X 1144, Z −904](seed-inland.html) took **50.6 seconds** for cold generator preparation, startup, generation and shutdown, before map export. The requested area had no saved chunks. The scratch world also generated nearby terrain that could be compared with eight previously saved chunks. All **2,048 biome IDs** and **1,683 of 2,048 column heights** agreed. The comparison cannot separate player edits from differences in decoration, generation order or pack history. Predictions remain separate from the saved map. [Inland measurements](seed-inland.json)

A warm worker and a persistent, versioned cache would be needed for seamless predictions while panning. To run the same experiment without HTTP:

```sh
python3 seed_preview.py --server "$MC_SERVER" 1144 -904 --size 64 --output inland.html
```

## Verification

```sh
cd ~/Maimap
python3 -m unittest -v test_surface
```

The regression fixtures cover rectangle coverage, pattern identity with differing joins, geometry round trips, a joined fence across a real region-coordinate boundary, connected-texture corners, and writer rollback. Browser checks exercised all five real scenes over HTTP, real mouse orbit events, zoom, shadows, and fine/coarse switching. Each scene rendered nonempty pixels with zero reported WebGL errors.

## Glassworks district

The expanded district is a 1,000×1,000-block square centered at X 1856, Z −12848. Its 64 terrain groups cover all one million saved columns. Open the browser on the host at [localhost:8138](http://127.0.0.1:8138/). Use **Fit district** for the entire area and **Reset view** to return to Glassworks. The viewer streams full detail near the camera target and coarser geometry in the distance. Nearby and distant groups can show a visible transition where fine geometry meets the stepped overview.

```sh
python3 district.py --server "$MC_SERVER" --verify
python3 serve.py --site glassworks-site --port 8138
```

The build workers handle chunk decoding, surface extraction and compression. Each group retains its neighbor context, and a single thread writes the finished groups to SQLite. The decoded chunk arrays matched the previous build on all 290 benchmark coordinates. Median warm-cache decode time with four workers fell from 0.577 to 0.131 seconds. The eight-worker district build took about 10 seconds, including output and geometry checks.

Detailed geometry totals **1,724,794 bytes**, compared with **3,915,130 bytes** for the same district using ordinary compressed rectangle records. Field ordering lets gzip compress coordinates, dimensions, materials and join masks in separate byte runs. The same comparison on the five smaller scenes cut the previous best combined payload from **386,884 to 179,293 bytes**. The district's coarse levels add **122,064 bytes** and the SQLite archive is **3,772,416 bytes**. The compressed browser catalog is downloaded separately. [District build measurements](glassworks-site.json)

The viewer uses a direct WebGL 2 implementation. During camera movement it caps pixel density at 1×, samples shadows once per fragment instead of nine times, and reuses the transparency sort between nearby angles. It restores full-quality shadows and exact-angle sorting after the camera settles. The close-up and district overview use the same camera controls.

## Rotation and Galacticraft Space Glass

**Isometric** restores the southeast, 30° camera angle at the current zoom and position. The two 90° buttons change the heading while preserving the tilt, position, and zoom. During a drag the district draws a resident 16-block overview mesh with a smaller framebuffer and without the expensive shadow and transparency passes. When the camera settles it returns to nearby full detail. Detail group selection depends on the camera target, so rotating in place keeps the same group geometry resident.

[Open a Galacticraft apartment example](http://127.0.0.1:8138/?x=1940&z=-13193&y=151&span=195). The saved building contains over 10,000 visible `galacticraftcore:space_glass_strong` blocks. Previously the atlas treated them as cubes with one texture. The [Space Glass adapter](space_glass.py) reads the installed JAR's layered blockstate JSON, follows the references to framed and unframed models, and uses each layer's own geometry, UVs, and texture. It selects variants from the saved neighbors so common straight runs, turns, intersections, and vertical frames use the mod's actual assets. All four variants present in the district were also resolved with Dynmap definitions disabled. The offline selector approximates some of Galacticraft's recursive and end-frame rules.

A generic exporter would run against the matching Minecraft client and mod pack. For each representative saved block and its neighbors, it would collect the actual and extended state and the baked quads emitted for each face and render layer. It would export their positions, resolved texture sprites and UVs, tint, alpha mode, and culling. Shared states and meshes can be cached by client, mod and resource-pack hashes. The scanner and viewer can then consume those meshes without implementing the shape-selection rules of each mod. Tile-entity renderers and other code that issues dynamic draw calls need a capture path beyond baked-model export.

## District measurements and time snapshots

The [comparison page](review/index.html) shows the two reported sites in MaiMap, Minecraft, and saved Dynmap imagery. The current build uses matching Minecraft client geometry for 2,196 blocks across those sites, including Ceramics, connected fences and leaves. Outside the captured positions it still uses the offline model resolver. Captures cover baked block geometry and first-frame texture pixels. Fluids, animation and custom dynamic draw calls still use separate rendering paths.

The independent map server serves the latest 5,000 × 5,000 export on port 8139. The original `district-2000` serving path remains compatible with existing URLs and snapshots. The browser can generate unexplored chunks on the client. The optional server-side `/predict` route also produces a standalone 16 × 16 preview. It reads saved chunks directly and generates unexplored chunks in a disposable Forge world. Only map output is retained in `on-demand-cache`. The map process reads the installed server bridge's batched chunk notifications at `/updates.json`. With `--live-updates`, a separate worker queues dirty chunks in SQLite, waits for Anvil saves, then publishes changed geometry and overview grids. Open viewers poll the publication pointer every three seconds. Pass `--live-tints` with the export's matching block-tints.json. Position-dependent tile entity models continue to use their last render-worker capture. The optional `--players-url 'http://127.0.0.1:8123/up/world/world/{time}'` reads Dynmap's public positions. Select a name in Players to follow. Manual panning releases the camera.

The Forge bridge runs on the server without a player-side installation. The same artifact has an optional client capture component for a separate render worker. With `-Dmaimap.capture=true`, write up to 128 world-space positions to `maimap-capture/capture-request.txt` in that client's working directory. The positions must be loaded. The worker writes `capture-result.json` and the referenced sprite PNGs. The standalone `capture_preview.py` displays a batch. The district builder accepts `--capture path/to/capture-result.json` and applies it at matching block positions in the saved world.

```sh
python3 district.py --server "$MC_SERVER" --size 2000 --site district-2000 \
  --capture review/capture/focal-capture.json --verify
python3 serve.py --site district-2000 --generator-root "$MC_SERVER" --port 8139
python3 snapshot.py district-2000 --at 2026-12-10T23:00:00Z
```

The snapshot command archives an immutable, dated entry point. Snapshots and the latest map share content-addressed terrain and catalog files. Keep blobs referenced by any dated manifest when pruning old files. The Timeline menu displays captured UTC timestamps and can play them in order at the current camera. The preview uses `--hourly-history --keep-hourly-hours 48`. Each UTC hour gets one actual capture timestamp. Older automatic captures roll up to the last available capture of each UTC day. Manual HTML snapshots are pinned. Identical consecutive automatic manifests share an inode. Run `python history_store.py district-2000` to preview the rollup and add `--apply` to run it. Live terrain refresh runs independently. With `--rotate-bridge-journals`, the single live consumer keeps roughly two hours of closed raw journals plus the current hour, and acknowledges all chunk notices into its durable SQLite queue before expiry. These snapshots contain rendered tiles and pinned catalog assets. A restorable world backup also requires the Minecraft save.


## Standalone vanilla explorer

Build with a JDK, Python 3.11+, cpio, bsdtar, and ASM debug-all 5.2. The build needs access to its pinned third-party runtime dependencies on first use.

```sh
./build-vanilla-explorer --output ./public-vanilla --asm /path/to/asm-debug-all-5.2.jar
```

Serve this directory with a static web server. It contains the standalone page and a game-free runtime. The browser checks the official 1.12.2 JAR lengths and Mojang SHA-1 values before caching local imports or downloads in IndexedDB. It reads the client's ZIP directory, resolves blockstate and parent model JSON, and extracts texture PNGs as materials appear. The server JAR is mounted into the local guest. Keep private Forge exports and older prewarmed vanilla bundles in a separate directory when publishing this page. [Minecraft EULA](https://www.minecraft.net/en-us/eula)

Above half a CSS pixel per block, the explorer requests decorated chunks. At half a pixel per block or below, it requests 8 × 8 surface cells per tile. The spacing is a power of two from 4 through 128 blocks and usually projects to 3–6 pixels. The agent queries the vanilla base terrain generator only for chunks containing samples and reads their height, biome, and surface state. The extra row and column supply shared tile edges. At 32-block spacing, a 256 × 256-block tile needs at most 81 base chunk evaluations including those edges. Exact chunks and sample tiles use separate browser cache keys. Trees, population features, and fine structures can appear as the camera zooms back in. This sampling mode is specific to the standalone vanilla overworld.

### Positioned multiblock captures

Rectangle capture asks the Minecraft client about saved tile entities throughout the rectangle, including controllers hidden by other structure cells. A client result with zero quads suppresses fallback geometry at that position. A nonempty result retains the controller's block-relative vertices, which can extend across several cells.

For live rebuilding, place a packed capture (the shapes/sprites/appearances/placements format from `capture_preview.pack_matching`) beside the map archive as `<site>.live-capture.json.gz`. Restart the map worker and rebuild the affected chunks. Keep this file with the live map inputs. The worker reapplies positions when the saved block registry name matches. Recapture after changing a structure's configuration or installing a different model. A capture represents a single render pose.

### Refresh programmable blocks from a saved area

Run a dedicated private Forge capture client with the current bridge build, matching mods and the fixture, capture and worldquads options enabled. Position the client so the entire watched rectangle and a one-block border are loaded. Start the live map publisher first. One watcher per site can track an inclusive X Y Z to X Y Z region in the overworld.

```sh
python3 live_capture.py --site "$MAP_SITE" --world "$MC_WORLD" --game "$CAPTURE_GAME" \
  --bounds 0 64 0 63 150 63 --watch
```

Every 15 seconds the watcher compares saved tile entity data, block states and direct neighbors. It also selects blocks whose published models have directional parts, so Forge can determine joins between different block types. Restart the watcher after adding new directional model types to the catalog. After a change it stages the area in the private client, asks Forge for the geometry and queues map rebuilds. The result takes precedence over older captures. Keep the client running and reserve it for this watcher. The client uses a disposable save and needs access to its own maimap-capture directory. Keep the render state and model files beside the map archive. Remove the state marker to force a capture after a resource change. The marker tracks saved data, so purely client-side animations are sampled only when captured.

### Automatic recapture across the published overworld

Use the matching bridge build on the server and in each dedicated render client. Start each client with a separate disposable game directory and fixture save, the same modpack and registry, and the capture settings described above. Supply one `--render-game` per running client to the live map server. The scheduler moves those clients to the work automatically. For an already running publisher, launch the scheduler separately instead.

```sh
python3 render_queue.py --site "$MAP_SITE" --world "$MC_WORLD" --game "$CAPTURE_GAME"
```

Repeat `--game` with different client directories for parallelism. Use one scheduler per map. Stop the bounded watcher before switching to automatic capture. The scheduler owns the map's live render overlay. Keep it beside the live SQLite file. A private client can generate terrain in its disposable fixture when it moves. The scheduler reads the production save and writes only to MaiMap and the private clients.

The bridge journals changed chunks and checks saved tile entity tags for changes that skipped the normal block callback. SQLite triggers enqueue work when the live publisher processes a saved update. The queue coalesces edits, retains work through restarts and retries failed requests. Workers compare each chunk and its neighbors against the last capture and render changed tile entities and directional models. A single writer combines results and schedules terrain publication. Existing areas refresh as edits arrive. The queue covers the current overworld export, including its clipped edge chunks. Keep the bridge journals and live database private.
