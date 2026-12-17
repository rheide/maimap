<p align="center"><img src="assets/maimap.png" width="210" alt="MaiMap"></p>

# MaiMap 1.1.4

[What changed in 1.1.4](CHANGELOG.md)

MaiMap turns a saved Forge 1.12.2 or NeoForge 1.21.1 overworld into a 3D surface map you can open in a browser. It includes its own web server. You can publish an existing save first and add the server-side bridge later if you want the map to follow edits.

**Experimental software.** MaiMap was developed with AI-generated code. Back up your world and test on a copy before deployment. See [configuration examples](#configuration-examples) and [upgrade instructions](#upgrading-an-existing-map).

## Quick start with Forge or NeoForge

Download one experimental build from the table below. Both include the map engine and web server. They use the Java installation already running Minecraft.

| Minecraft | Loader | Java | File |
|---|---|---|---|
| 1.12.2 | Forge | 8 | [maimap-1.1.4-forge-1.12.2.jar](releases/maimap-1.1.4-forge-1.12.2.jar) |
| 1.21.1 | NeoForge | 21 | [maimap-1.1.4-neoforge-1.21.1.jar](releases/maimap-1.1.4-neoforge-1.21.1.jar) |

Use 64-bit Java on x86-64 Linux or Windows. Remove older MaiMap JARs first. Test on a copy. The Java renderer supports saved overworld terrain and resource-pack JSON models. Custom renderers, modded block states and biome colors can differ from the game.

| Where | How to start |
|---|---|
| Dedicated server | Stop the server, put the matching JAR in `mods/`, then start the server. Players install nothing. |
| Singleplayer | Put the JAR in your modded instance’s `mods/` folder and open a local world. Each save gets its own map. Leaving the world stops the map. Joining a remote server does not start one. |
| Standalone | From the server directory, run `java -jar mods/maimap-1.1.4-forge-1.12.2.jar` against an existing save, substituting your JAR filename. See [independent hosting](#run-independently-or-share-one-map). |

**Textures.** Singleplayer looks for the running client’s assets. On a server, MaiMap checks Minecraft and Prism Launcher installations. If the server account lacks the matching Minecraft client JAR, copy the [sample config](forge/maimap.properties) to `config/maimap.properties` before the first render and set `clientJar` to your local copy.

**Modded blocks.** On Forge 1.12.2 servers, [export block models](#export-block-models-for-forge-1122) for more accurate shapes and textures. In Forge singleplayer, enable `clientModels=true`, then walk near your build and leave the world open while MaiMap samples loaded models. Details appear in batches.

Hosted mode starts a separate Java process using Minecraft’s Java installation. Its web server listens only on the local machine by default. Set `webEnabled=false` to disable the web server.

On the machine running MaiMap, open `http://127.0.0.1:8139/` or the address shown in the startup log if you changed the settings. The page refreshes while waiting for the first saved chunks. The hosted Forge build and both standalone builds have been tested on Linux. NeoForge in-game and Windows testing is pending.

## Viewer controls

Drag to pan, right-drag to orbit and scroll to zoom. Shared links remember manual detail levels. Choose **Auto detail** to remove that setting from the URL. The logo arrow points north (−Z). **Shadows** starts with fixed lighting. Enable **Follow server sun** to follow the world clock. Pan with the arrow keys or WASD, zoom with + or −, rotate 90° with Q or E, and tilt with Page Up or Page Down. Press I for isometric view. On phones, tap the sliders to show the controls. Open **Shadows** to toggle shadows or adjust the sun.

## Export a standalone map

From the server directory, export a 1,000 × 1,000 square centered on X 100, Z −100. Use the JAR you installed in `mods/`. For NeoForge, substitute `maimap-1.1.4-neoforge-1.21.1.jar`.

```sh
java -jar mods/maimap-1.1.4-forge-1.12.2.jar --export maimap/overworld ./my-map 100 -100 1000
```

Use the published directory containing `index.html` and a **new output folder**. The last three numbers are center X, center Z and size in blocks. Omit all three to export the full map. Both commands read the published terrain without starting Minecraft or generating chunks.

Upload the output folder to a static web host. Serve `pack-*.bin` as binary files. These files can be cached indefinitely because their names change with their contents. Let the browser revalidate `index.html` on each visit. No HTTP range support is needed.

The browser needs HTTP access to the files. No MaiMap process, database, save, player feed or live connection is required. The export is a snapshot. Repeat the command with a new folder to refresh it.

## MaiMap vs. Dynmap on Forge 1.12.2

| Feature | MaiMap hosted JAR | [Dynmap for Forge](https://www.curseforge.com/minecraft/mc-mods/dynmapforge) |
|---|---|---|
| Camera | Orbit, tilt and zoom in 3D | Pan and zoom in [configured views](https://github.com/webbukkit/dynmap/wiki/HD-Map-Configuration) |
| Terrain | Saved surfaces except the Nether | Flat, surface and cave maps |
| Rendering | Browser draws 3D geometry | Server renders image tiles |
| Lighting | Manual angles by default. Enable **Follow server sun** in **Shadows** to sync with the server | Configured shadows and day/night views |
| Players | Optional Dynmap player feed | Built-in player markers |

## Export block models for Forge 1.12.2

This optional export lets a dedicated or standalone map use the shapes and textures that Forge prepares on a client, even for blocks nobody has placed yet. Only the person making the export needs MaiMap on their client. Without the ZIP, the server uses resource files. NeoForge 1.21.1 also uses resource files.

1. Choose a Forge 1.12.2 client instance with matching mod versions and the resource packs you want the map to use. Put `maimap-1.1.4-forge-1.12.2.jar` in that instance’s `mods/` folder.
2. Add `-Dmaimap.exportModels=true` to the instance’s **JVM arguments** in your launcher.
3. Launch Minecraft and stay at the main menu. No world is needed. Wait for `[MaiMap] Exported` in the client log. The message gives the full path to `maimap-models.zip`.
4. Remove the JVM argument. Copy the ZIP intact to the **server root**, beside the `mods/` folder. Start MaiMap to load it. If the hosted map is already running, use `/maimap stop` before replacing the ZIP and `/maimap start` afterward.

Repeat after changing mods or resource packs. Keep the ZIP private because it contains mod assets. The export cannot capture every connection, animation or configured machine. See [model sources and limitations](TECHNICAL.md#modded-block-appearance) for how to check coverage.

### Optional sharing

From the server root, use the registry ZIP made above and a new output directory. Replace `examplemod` with the namespace before the colon in a block ID.

```sh
java -jar mods/maimap-1.1.4-forge-1.12.2.jar --export-models maimap-models.zip packs examplemod
```

Omit the last argument for one ZIP per namespace. Each ZIP includes the registry models, referenced sprites and a version manifest. Use only trusted packs that match the client setup. Check redistribution permissions for included assets before sharing.

MaiMap reads only `maimap-models.zip` in the server root. Leave the original ZIP in place for full coverage. A recipient who needs just one mod can use its exported ZIP as `maimap-models.zip`. This replaces all existing definitions, so use a full client export for a mixed modpack.

These packs contain no placement coordinates. A machine's configured appearance, connected parts or a multiblock drawn by a tile renderer may still need a client visit. Keep `maimap-bridge/rendered/` private. It contains world-specific captures and can include visible screen contents.

### Refresh configured blocks on Forge 1.12.2

Install the same Forge 1.12.2 MaiMap JAR on the dedicated server and on a trusted player's client. Enable `clientCapture=true` on the server and add the player’s UUID to `clientCaptureTrustedPlayers`. On the client add both `-Dmaimap.clientCapture=true` and `-Dmaimap.captureServer=play.example.org` to the launcher JVM arguments. Replace the example with the exact address you join, including a port if entered. Restart both sides and visit the edited area. The opted-in client sends configured modded tile models and textures from nearby loaded Overworld chunks over the Minecraft connection. No shared drive or extra port is needed. Joining a remote server starts no local MaiMap web server or database. Other players can join without MaiMap.

Configure the server in `config/maimap.properties` and restart Minecraft.

| Setting | Default | Effect |
|---|---|---|
| `clientCapture` | `false` | Accept model captures from authorized clients. |
| `clientCaptureTrustOps` | `false` | Authorize operators automatically. Turn off for UUID-only access. |
| `clientCaptureTrustedPlayers` | empty | Additional comma-separated player UUIDs, independent of operator status. |
| `clientCaptureBandwidthKiB` | `256` | Upload budget per client in KiB/s, from 1 to 2048. |
| `clientCaptureAllowOffline` | `false` | Allow the same trust rules on offline-mode servers. Offline identities can be impersonated. |

**Only authorize trusted players.** Their resource packs affect the map and custom screens can expose visible content. Remove the client opt-in to stop future uploads. Without an address restriction, any server granting permission can receive captures from an opted-in client. Existing captures can remain in the map and history. Singleplayer keeps its local sampling settings.

Changes appear after the client renders the block and the map processes the saved chunk. Without a trusted client nearby, the map uses the last matching capture or its default model. See [capture details](TECHNICAL.md#forge-companion-uploads) and the [offline repair tool](tools/replay/README.md).

## Configuration examples

For a fresh installation, copy one of these files to `config/maimap.properties` before starting Minecraft. For an existing installation, merge the settings you want and keep your own paths. Omitted keys use the [bundled defaults](forge/maimap.properties). Existing files are never overwritten.

| Use case | What to expect |
|---|---|
| [Local or singleplayer](examples/local.properties) | A 256 × 256 starting area, one worker and a 512 MiB map heap. Live edits stay on. No snapshots, background geometry or player tracking. |
| [Community server](examples/community.properties) | A 512 × 512 starting area, 1 GiB map heap, shared geometry and hourly snapshots with monthly retention up to three months. Put an authenticated HTTPS proxy on the same machine. |
| [Trusted Forge capture](examples/forge-capture.properties) | Add trusted UUIDs and follow the [client opt-in steps](#refresh-configured-blocks-on-forge-1122). The empty list authorizes nobody. |
| [Read-only mirror](examples/reader.properties) | Save separately as `config/maimap-reader.properties`. [Launch it independently](#run-independently-or-share-one-map) on port 8140 to serve an existing publication while Minecraft is offline. |

The map process uses its own heap alongside Minecraft. JVM overhead, native memory, the terrain database and history are outside the cache budgets. Raise `processMemoryMiB` if a large modpack exhausts the heap. Use `/maimap fill 256` near a build to expand coverage manually.

### Sharing safely

**MaiMap has no built-in login.** Anyone who can reach the listener can see published terrain, server pins and existing history, including enabled player and structure feeds. For private remote access keep `bind=127.0.0.1` and use an authenticated reverse proxy covering every route. Block direct access to the backend ports. HTTPS encrypts traffic but does not identify visitors.

For a trusted LAN only, restrict the port to trusted devices in the host firewall, set `bind` to the server’s LAN address and explicitly set `allowRemote=true`. This applies to HTTP and HTTPS. Avoid public port forwarding. Set `webEnabled=false` for a writer with no listener.

### Upgrading an existing map

1. Stop the writer. Back up the map folder, adjacent databases and bridge directory. Preserve your settings. Older configs can still enable capture, structure publishing, tracking or history. Review them before starting. LAN listeners now require `allowRemote=true`.
2. On first start with a pre-1.1.3 archive the writer stops before serving it and logs an `adoptExistingMap` value. Verify that the archive belongs to the selected save. Only then copy that exact line into the properties file and restart. Remove the line after successful migration. A boolean cannot approve a migration.
3. Keep the new `overworld.world-id` file beside the archive. The writer checks a digest of the save path, directory identity and world seed before opening the listener. The map format stays the same. The read-only mirror serves its selected publication independently of any save.

For a replacement world use fresh `dataDir` and `bridgeDir` paths. A changed save directory can trigger a mismatch even after restoring a backup. Replacing files in place with another world using the same seed may go undetected. Stop any independent mirrors before switching worlds.

### First-run defaults

MaiMap creates `config/maimap.properties` if absent. Restart Minecraft or reopen the singleplayer world to reload hosted settings. For standalone hosting, restart MaiMap. Windows paths can use forward slashes, for example `clientJar=C:/Minecraft/1.12.2.jar`.

| Setting | Default | What happens |
|---|---|---|
| `mode` | `hosted` | The map starts and stops with the game server. |
| `webEnabled` | `true` | Set to `false` to disable both web listeners. |
| `httpEnabled` | `true` | Enable plain HTTP on `port`. |
| `httpsEnabled`, `httpsPort` | `false`, `8140` | Enable HTTP/2 over TLS on the same bind addresses. Use a different port from HTTP when both run. |
| `httpsCert`, `httpsKey` | empty | Paths to your PEM certificate chain and unencrypted PKCS#8 private key. |
| `bind`, `port` | `127.0.0.1`, `8139` | Local access only. See [sharing safely](#sharing-safely) for LAN access. |
| `allowRemote` | `false` | Require explicit permission for addresses outside loopback. |
| `adoptExistingMap` | empty | Confirm a specific pre-1.1.3 archive and save once. |
| `dataDir` | `maimap` | Reopens the existing map or creates one in an empty folder. |
| `centerX`, `centerZ`, `size` | `spawn`, `spawn`, `256` | New maps cover 256 × 256 blocks around overworld spawn. |
| `clientModels`, `clientTileRenderers` | `false`, `false` | Forge 1.12.2 singleplayer only. Enable client models for nearby block sampling. Tile renderers also require client models and can expose screen content. |
| `playerRadius` | `0` | With live updates, a positive value fills missing saved terrain within that many chunks of each overworld player, including outside the initial square. Set to 0 to disable or choose 1–32. |
| `liveUpdates`, `bridgeDir` | `true`, `maimap-bridge` | Follows saved changes. Unexplored chunks stay blank unless you run pregen. |
| `workers`, `processMemoryMiB` | `1`, `512` | One extraction worker. Up to two workers share this Java heap limit. |
| `geometryCacheMiB` | `0` | Disk budget for automatically generated geometry. Set to zero to stop background generation. |
| `modelCacheMiB` | `32` | Shared disk limit for compressed browser models and 32×32 texture cells. Set to zero to serve original assets only. |
| `structureLayers` | `false` | Publish indexed structure locations to anyone with viewer access. Set to `false` to hide them. |
| `playersUrl` | empty | Player markers are off. |

**Faster repeat visits** — On desktop over HTTPS or localhost, MaiMap can keep up to 128 MiB of reusable mesh data in the browser. Tiles are built as you browse. Each device fills its own cache. To bypass it, add `meshCache=0` to the map URL. Clear site data to remove cached geometry from a shared device. This cache uses no server database space.

**Optional HTTP/2** — Set `httpsEnabled=true`, provide absolute paths for `httpsCert` and `httpsKey`, then restart. Keep the private key outside the map folder and readable only by the server account. Open `https://your-host:8140/` using a hostname covered by the certificate. Self-signed certificates need browser approval. Use a current Java 8 update or newer with ALPN. The JAR includes the HTTP/2 server. To require HTTPS, set `httpEnabled=false`.

In singleplayer, open the viewer at the address in the log (default `http://127.0.0.1:8139/`) on the same computer while the world is open. Look for `[MaiMap]` in the instance’s `logs/latest.log` for the exact map folder, listening address and startup errors. The default database is `maimap/singleplayer/<save-key>/overworld.sqlite` and the viewer files are in the adjacent `overworld/` folder. Moving or renaming the save gives it a new key. To change bounds, choose a fresh `dataDir`. For an existing 1.12.2 map, set `dataDir` to the directory containing `index.html`. Keep its matching SQLite archive and sidecars alongside it. The Java writer updates the published tiles in place. Use `readOnly=true` only when you want a viewer without updates.

### Automatic shared geometry

Set `geometryCacheMiB=128` and restart the writer. Open a live map on desktop over HTTPS or localhost. Once the view settles, MaiMap queues the visible tiles on the host. The first visitor can browse immediately while the host prepares geometry for future visits. Recent views refresh after edits. Visitors cannot upload geometry.

The host runs one background Java worker on demand with a 320 MiB heap limit, separate from the map process. It exits after about a minute of inactivity. A read-only mirror can serve the cache without starting a worker. To bypass shared geometry on one visit, append `&sharedMeshes=0` to a map URL with coordinates.

MaiMap stores shared geometry, models and texture cells in one disposable database beside the map, usually `overworld-cache.sqlite`. The host automatically imports older cache files for enabled caches. You can skip the cache and its `-wal` and `-shm` files in backups. MaiMap rebuilds missing entries as people browse.

## Server commands

In hosted mode, use the Minecraft server console or an operator account with permission level 3 or higher. Omit the leading slash in the console. Use `/maimap help` to list the commands. In the viewer, select **?** beside **Places** for a compact command reference and a link to this README.

| Command | What it does |
|---|---|
| `/maimap status` | Show the map process state and the latest area render progress or result. |
| `/maimap restart` | Restart only the map process with the current settings. Minecraft and connected players stay online. |
| `/maimap stop` | Stop the hosted map and web server. Wait for `status` to show Stopped before replacing map files. |
| `/maimap start` | Start the stopped map and resume following saved changes if live updates are enabled. |
| `/maimap render 100 -100 256` | Rebuild existing map tiles and fill gaps around overworld X 100, Z −100. |
| `/maimap fill 100 -100 256` | Add missing saved terrain. Skip fully mapped tiles. |
| `/maimap mark Clock Tower` | Save your current overworld position. |
| `/maimap markat 100 94 -100 Clock Tower` | Save an explicit X Y Z position from the console or in game. |
| `/maimap mark North Station \| Rail Stops` | Save a pin in a category. The same suffix works with `markat`. |
| `/maimap category North Station \| Transit` | Change an existing pin’s category without moving it. |
| `/maimap category North Station \| -` | Return the pin to Uncategorized. |
| `/maimap unmark Clock Tower` | Remove a placemark by name. |
| `/maimap cancel` | Cancel the current manual area job. Completed work stays on the map. |

If the hosted map process exits unexpectedly, Minecraft logs the failure and retries after 5, 15 and 60 seconds. Ten minutes of uptime resets the retry count. Use `/maimap status` to check recovery. A deliberate stop stays stopped.

Use `render X Z radius` or `fill X Z radius`. Overworld players can omit both coordinates, for example `/maimap fill 256`. The radius is 0–4,096 blocks along each axis. MaiMap processes whole tiles intersecting that square, so it can include some terrain beyond the edges.

**Both commands read saved chunks only.** Wait for Minecraft to save recent edits first. Neither command generates chunks. Only one area job runs at a time. Restarting the map ends that job. To preview unexplored terrain, see [standalone pregen](#preview-unexplored-terrain-on-forge-1122).

## Map storage and dimensions

Use the **Dimension** menu next to the logo to switch between the Overworld, the End and saved modded dimensions. Each map has a shareable URL and its own timeline. The menu appears when a second map has terrain. The Nether is skipped.

On Forge and NeoForge, MaiMap discovers saved dimension folders automatically. It builds the extra maps in the background and picks up changes after Minecraft saves them. Empty dimensions stay hidden. This uses the same surface view everywhere, so a dimension with a solid roof will show that roof.

If a mod stores dimensions one folder deeper, list their save-relative paths in `config/maimap.properties`, for example `extraDimensions=example/DIM-2,example/DIM20`. Restart MaiMap to pick up the setting. Only include folders you want to publish.

The Overworld keeps its original URL and database. Additional maps live in the adjacent `overworld-dimensions/` directory. For example, the End uses `overworld-dimensions/dim1.sqlite` and `overworld-dimensions/dim1/`. Include that directory when moving the map. To export the End, use its folder as the input to `export-demo`.

Area commands, placemark commands, the player feed, position-specific Forge captures and standalone pregen currently target the Overworld.

Keep `overworld.sqlite` and the adjacent `overworld/` folder together. SQLite stores the compressed terrain, detail levels, models and textures. The folder holds the viewer index, history and overlays. Stop the writer before moving these files and include any SQLite sidecars. Use [Export a standalone map](#export-a-standalone-map) to make a self-contained website.

## Places and coordinates

Open **Places** to expand categories. Each checkbox shows or hides that category’s pins on the map. The browser remembers hidden categories. The main **Placemarks** checkbox switches all pins off and back on while keeping those choices.

Search by pin or category name, then select a result or press Enter to fly there. Selecting a hidden pin turns its category back on. **A–Z** sorts names within categories. The **target** icon sorts by horizontal distance from the map center and puts the category with the nearest match first.

**Local pins.** In **Places**, choose **+ Local pin** to start at the map center. Adjust the coordinates, name and optional category, then save. Use **Edit** to change or delete a local pin. The list labels pins **Local** or **Server**. A cyan diamond marks local pins on the map. Matching names from the two sources can coexist.

**Import** merges a JSON array of pins into this browser, skipping existing local names regardless of case. **Export** downloads only local pins as `maimap-local-places.json`. Each entry looks like `{"name":"North Station","x":100,"y":94,"z":-100,"category":"Transit"}`. The browser stores pins in localStorage for this map. Export them before clearing site data, changing browsers or switching between HTTP and HTTPS. Local pins also work in static demos.

**Server pins.** Each pin belongs to one category. Pins without one appear under **Uncategorized**. Reusing a pin name moves it and keeps its category unless you specify a new one. Names ignore case and can include spaces. Anyone with map access can see server pin names, categories and coordinates. The viewer checks for changes every five seconds.

With `structureLayers=true`, choose structure layers in **Places**. Layers start off. MaiMap checks existing saved chunks for characteristic blocks and hides unconfirmed locations by default. Stronghold pins mark complete End portal rings. Desert pyramids, jungle temples, witch huts and igloos have separate layers. Surface pins use the saved height at the marked column.

Turn on **Include unverified** for dashed pins from incomplete saves, unsupported structures and standalone seed predictions. Checks run incrementally and never generate terrain. Modified or partially explored structures may be missed. Forge 1.12.2 uses saved structure records. NeoForge indexes starts as it reads chunks.

The current map stores server pins and structures in `places.json` and `structures.json.gz` in the map directory. These files are not versioned with terrain or included in static exports. Historical views hide Places, including local pins. Choose **Latest** to see them again.

Move the mouse over terrain to see X, Y and Z in the footer. Each live map also shows the biome when the map process can read that saved chunk. Static exports, snapshots and unsaved terrain omit biome names. The reading follows the visible surface. **≈** indicates simplified terrain. Zoom in for block detail.

## Live updates and timeline

With `playerRadius` above zero the bridge replaces `nearby.tsv` with current player chunk coordinates, without names or a movement history. The map worker fills gaps in tile-sized batches. Missing chunks wait for a Minecraft save. This never starts world generation.

MaiMap follows Minecraft’s chunk saves. Several edits in one chunk can appear together after the next save. Allow a few more seconds for the map to read the saved data, rebuild affected tiles and publish them. The browser checks every three seconds while the tab is visible. Snapshot timing is independent of live updates.

Ordinary edits and new models that reuse existing textures update in place. A change to the texture atlas or tile coverage can still reload the page at your current camera position.

Set `historyEnabled=true` in `config/maimap.properties` on the writer and restart to start recording.

Open **Timeline** and choose a capture by its UTC timestamp. **Back** and **Next** step through captures at the same camera position. From **Latest**, **Play timeline** starts at the oldest capture with terrain in view. From a historical date, playback continues from that capture. The map stays visible while the next view loads. **Latest** ends playback and returns to the live map.

![Tidewick from December 13 to 17, from original terrain to a city with roads, towers and bridges](assets/tidewick-timeline.gif)

*Tidewick, December 2026. Selected captures include a regenerated pre-build view.*

| Setting | Default | Meaning |
|---|---|---|
| `historyEnabled` | `false` | Record changes at most once per UTC interval. Turning this off leaves existing history available. |
| `snapshotIntervalMinutes` | `60` | Minutes between checks. Choose a whole number that divides 1440 evenly, such as 15, 60 or 1440. |
| `historyCleanup` | `true` | Automatically remove excess snapshots. Set to `false` to keep every capture. |
| `keepHourlyHours` | `48` | Keep every capture this many hours, even with a shorter interval. |
| `keepDailyForever` | `false` | Set to `true` to keep the earliest available snapshot per UTC day indefinitely after the hourly window. This overrides both age settings below. |
| `keepDailyDays` | `30` | After the first window, keep one per UTC day up to this age in days. Zero skips this tier. |
| `keepMonthlyMonths` | `0` | Then keep one per UTC month. Zero keeps those indefinitely. A positive value expires older months by age. |

The first snapshot records the map index once. Later dates store only changed map tile references, overview pages and metadata in `snapshots/timeline.sqlite`. Unchanged intervals add no date. Each map tile normally spans 128 × 128 blocks (8 × 8 Minecraft chunks). Unchanged terrain and textures are shared. Keep the map directory together when moving it.

For permanent daily history, set `keepDailyForever=true` and leave `historyCleanup=true`. Days with no changes reuse the previous state. Old dates already removed by a previous retention policy cannot be recovered. Both imported and newly generated maps automatically reclaim unused files after a grace period of at least 24 hours.

The first start with an older timeline upgrades its SQLite index. Update any separate read-only servers too. See [timeline storage and recovery](TECHNICAL.md#timeline-storage-and-recovery).

Cleanup follows the retention settings. It keeps the first available capture in each older day or month. Ages count from the present. Shortening retention can permanently remove dates on the next run. Removing snapshots from an existing 1.12.2 archive does not reclaim all of its stored assets. Snapshots preserve the rendered view only. Keep separate backups of your Minecraft save.


## Preview unexplored terrain on Forge 1.12.2

From a configured dedicated server directory, use Java 8 to check the destination and workload first. The second command generates the same area.

```sh
java -jar mods/maimap-1.1.4-forge-1.12.2.jar pregen --center 100 -100 --radius 500 --dry-run
java -jar mods/maimap-1.1.4-forge-1.12.2.jar pregen --center 100 -100 --radius 500
```

Radius is in blocks on both axes, including the center. This example covers 1,001 × 1,001 blocks. Omit `--center X Z` to use world spawn. Rerun the same command to resume. Run `java -jar mods/maimap-1.1.4-forge-1.12.2.jar pregen --help` for path overrides.

MaiMap runs Forge in temporary directories with your mods and world settings. It adds surface tiles to the configured map and leaves the Minecraft save alone. Actual terrain can differ from predictions. With live updates enabled, subsequent saves take precedence. The hosted mod never starts generation itself.

**Running alongside Minecraft** uses CPU, memory and disk even though generation runs outside the game. Start with the defaults of `--workers 1 --memory 4G --pause-ms 1000`. The memory setting divides the Forge heap budget between at most two workers. Leave extra room for Java, the map process and temporary files. Increase the pause between batches to reduce load. Linux workers also request low CPU and idle disk priority.

For the least impact, run on another machine with a matching server copy and local save. Use `--data-dir ./staging --queue-only`. Transfer only the completed `.ready` files under `staging/overworld.pregen/<world-key>/` to the same key under `<published-folder>.pregen/` beside the live map. Copy under a temporary name and rename to `.ready` when complete. A running MaiMap writer imports them automatically. Use trusted mods and check any external database, network or absolute file settings before running extra Forge instances.

## Run independently or share one map

To run the renderer independently, use `java -jar mods/maimap-1.1.4-forge-1.12.2.jar` from the server directory. Set `world` if your save folder differs from `world`. For live edits, install the same JAR on the game server with `mode=bridge`. A remote renderer needs read access to the save and mods and read/write access to the shared `bridgeDir`.

To keep a map online when Minecraft stops, leave the mod in `hosted` mode and start a second copy of the JAR with a separate properties file. **Only one process should update the map.**

| | Hosted JAR | Standalone reader |
|---|---|---|
| Example port | 8139 | 8140 |
| Shows published terrain and history | Yes | Yes |
| Writes updates and optional snapshots | Yes | No |
| Available while Minecraft is offline | No | Yes, with the last published map |

```sh
java -jar mods/maimap-1.1.4-forge-1.12.2.jar config/maimap-reader.properties
```

Set `readOnly=true`, `port=8140` and the same `dataDir` in the reader file. Use the matching JAR filename. Both processes need the map directory and its adjacent SQLite database on the same local filesystem.

## Save a screenshot

Run this from the server directory. Use your installed JAR and the map folder containing `index.html`. The command works on a headless server with only Java.

```sh
java -jar mods/maimap-1.1.4-forge-1.12.2.jar --screenshot --site maimap/overworld --center 100 149 -100 --pixels 1280 720 --span 340 -o surface.png
```

See [screenshot options](TECHNICAL.md#screenshots) to reuse a map URL, set the sun or align to a Dynmap grid.

## License

MaiMap’s original source code, documentation, and assets are licensed under [Creative Commons Attribution 4.0 International](LICENSE) ([CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)). If you share or adapt them, credit the MaiMap contributors, link to the license, and indicate whether you made changes.

Third-party components, including Minecraft and mod textures and models in exported maps, retain their own terms. The project license grants no rights to third-party trademarks.
