<p align="center"><img src="assets/maimap.png" width="210" alt="MaiMap"></p>

# MaiMap

Explore your Minecraft world in 3D from a browser. Fly to a landmark, share a view of your build, or play back how a town grew. On a multiplayer server, **players only need the map link**. The server operator installs MaiMap.

## [Try the interactive maps](https://maimap-previews.mrhazard.workers.dev/)

Open a preview in your browser. Drag to pan, right-drag to orbit and scroll to zoom. Use **Auto detail** to choose a fixed grid, up to 256 blocks on maps with wide overviews.

| [Vanilla village](https://maimap-previews.mrhazard.workers.dev/vanilla/) | [Glassworks district](https://maimap-previews.mrhazard.workers.dev/city/) | [Tidewick](https://maimap-previews.mrhazard.workers.dev/tidewick/) |
|:---:|:---:|:---:|
| [![Village on a wooded shoreline](assets/preview-vanilla.webp)](https://maimap-previews.mrhazard.workers.dev/vanilla/) | [![Glass towers and city streets](assets/preview-city.webp)](https://maimap-previews.mrhazard.workers.dev/city/) | [![Tidewick island and its bridges](assets/preview-tidewick.webp)](https://maimap-previews.mrhazard.workers.dev/tidewick/) |
| Vanilla 1.21.1 | Modded 1.12.2 | Modded 1.12.2 |

[Install MaiMap](#quick-start-with-forge-or-neoforge) · [Explore the map](#viewer-controls) · [Share with players](#sharing-safely) · [Server commands](#server-commands)

## Quick start with Forge or NeoForge

Choose the JAR that matches your Minecraft installation. MaiMap includes a web server. In hosted mode, it extracts its bundled map engine to a temporary directory and runs it in a separate process using Minecraft’s Java installation. The engine can start an additional Java worker when shared geometry caching is enabled.

| Minecraft | Loader | Java | Download |
|---|---|---|---|
| 1.12.2 | Forge | 8 | [MaiMap 1.2.0 for Forge](releases/maimap-1.2.0-forge-1.12.2.jar) |
| 1.21.1 | NeoForge | 21 | [MaiMap 1.2.0 for NeoForge](releases/maimap-1.2.0-neoforge-1.21.1.jar) |

**Upgrading from 1.1.x?** MaiMap 1.2.0 uses MVStore. [Convert a stopped copy of your SQLite map](tools/mvstore/README.md#upgrade-a-sqlite-map) before changing the JAR, or choose a fresh map directory. Keep the original for rollback.

Back up your world and test on a copy. Use 64-bit Java. Windows and in-game NeoForge support are untested.

- **Singleplayer** — Put the JAR in your instance’s `mods/` folder, launch Minecraft and open a world. The map runs while that world is open.
- **Dedicated server** — Stop the server, put the JAR in its `mods/` folder and start it again. If the server has no Minecraft client installation, [set the texture source](#textures-and-modded-blocks) before starting.

On the computer running MaiMap, visit [http://127.0.0.1:8139/](http://127.0.0.1:8139/). The page refreshes while it waits for the first saved chunks. For access from another device, see [Sharing safely](#sharing-safely).

The first map covers **256 × 256 blocks around spawn**. Blank areas may be outside that square or still unexplored. To map a distant build, stand near it in the Overworld and run `/maimap fill 256` as an operator.

## Viewer controls

| To | Use |
|---|---|
| Move around | Drag, use the arrow keys or press WASD |
| Look around | Right-drag to orbit, Q or E to rotate 90°, Page Up or Page Down to tilt |
| Zoom | Scroll or press + or − |
| Reset the view | Press I for an isometric view |
| Find coordinates | Hover over terrain and read X, Y and Z in the footer. The logo arrow points north. |
| Change lighting | Open **Shadows** to adjust the sun or follow the server clock |
| Share a view | Copy the browser URL after positioning the camera |

On a phone, tap the sliders icon to show the controls. **Dimension** appears when another dimension has mapped terrain. You can explore the Overworld, the End and saved modded dimensions. MaiMap skips the Nether.

**Places** lets you search by name or category and jump to a landmark. Choose **+ Local pin** to save a spot in this browser. Export local pins before clearing site data or changing browsers. Server pins are visible to everyone with map access.

## Live updates and timeline

Hosted Forge 1.12.2 maps can show ordinary Overworld block edits at full detail before Minecraft saves. Player placements and breaks take priority over background updates. This is on by default with live updates and needs no client mod. Until a trusted client supplies a position-specific appearance, dynamic blocks can show the default model. Set `livePreviews=false` to wait for saves. Temporary edits expire after 90 seconds and never enter history.

Large edits, wider views, other dimensions, standalone maps and NeoForge use saved chunks. Custom appearances may also need a fresh client capture. If a build looks out of date, wait for the next save, then check `/maimap status`.

When the server records history, open **Timeline** and choose a UTC date. **Back** and **Next** step through captures without moving the camera. **Play timeline** continues from a selected date or starts at the oldest available view from **Latest**. The map stays visible while the next capture loads.

![New buildings and roads fill in around downtown Tidewick from December 15 to 17](assets/tidewick-timeline.gif)

Choose **Latest** to return to the live map. Historical views hide Places because pins have no saved history.

To record history, set `historyEnabled=true` and restart. MaiMap checks hourly by default and skips unchanged intervals. It keeps all captures for 48 hours, then one per day up to 30 days, then one per month indefinitely. Set `keepMonthlyMonths=3` to limit monthly history to three months. Turning off recording leaves existing history visible.

## Configuration examples

MaiMap creates `config/maimap.properties` on first start. Copy a preset there before startup or merge selected settings into your file. Restart the server or reopen the singleplayer world to apply changes.

| Setup | What it does |
|---|---|
| [Local or singleplayer](examples/local.properties) | One worker, a 512 MiB map heap and live updates. History and player tracking are off. |
| [Community server](examples/community.properties) | A 512 × 512 starting area, a 1 GiB map heap, shared geometry and hourly history with a three-month limit. Requires a proxy for remote access. |
| [Trusted Forge capture](examples/forge-capture.properties) | Lets [authorized clients](#refresh-configured-blocks-on-forge-1122) supply modded block appearances. Add trusted player UUIDs first. |
| [Read-only viewer](examples/reader.properties) | Keeps a published map online when Minecraft stops. Use a [separate configuration file](#run-independently-or-share-one-map). |

The map uses memory in addition to Minecraft. See the [full settings file](forge/maimap.properties) for resource limits, map bounds, history and network options.

**Player markers** are off by default. With player consent, set `localPlayerMarkers=true` to show names and positions from Dynmap’s Overworld feed to everyone who can view the map. This requires Dynmap on the same machine at `127.0.0.1:8123`. Custom and remote player feed URLs are disabled.

### Faster zooming on live maps

Set `webSocketEnabled=true` and a positive `geometryCacheMiB` budget to stream cached full-detail tiles to desktop browsers. This is optional and off by default. The stream uses the same map port and TLS certificate. With a reverse proxy, forward WebSocket upgrades too. Browsers can fall back to HTTP. Add `stream=0` to the map URL to compare performance.

The stream accepts no uploads. [Trusted Forge clients](#refresh-configured-blocks-on-forge-1122) still send captures through Minecraft.

### Sharing safely

The built-in HTTP and HTTPS listeners use HTTP/1.1. For HTTP/2, put a reverse proxy in front of MaiMap. [HTTPS settings](TECHNICAL.md#web-transport)

**MaiMap has no built-in login.** Anyone who can reach it can see the published terrain, history, server pins and any enabled player or structure feeds.

- **Private server** — Keep `bind=127.0.0.1`. Put an authenticated HTTPS reverse proxy on the same machine, protect every route and share the proxy URL with players.
- **Trusted LAN** — Set `bind` to the server’s LAN address and `allowRemote=true`. Restrict the port to trusted devices in the firewall. Players use the server’s LAN address with port `8139`. Avoid public port forwarding.
- **Disable the built-in web server** — Set `webEnabled=false` to turn off both HTTP and HTTPS while the map continues to update.

## Server commands

Use the server console without the leading slash, or an in-game account with permission level 3 or higher. Run `/maimap help` for the full list.

| Command | Action |
|---|---|
| `/maimap status` | Check the map process and render progress |
| `/maimap fill 256` | Add missing saved terrain within 256 blocks of your position |
| `/maimap render 100 -100 256` | Rebuild the area around X 100, Z −100, including existing tiles |
| `/maimap cancel` | Stop the current area job and keep completed work |
| `/maimap mark Clock Tower` | Add a shared pin at your position |
| `/maimap markat 100 94 -100 Clock Tower` | Set a shared pin at specific X, Y and Z coordinates |
| `/maimap unmark Clock Tower` | Remove the named pin |
| `/maimap restart` | Restart MaiMap while players stay online |
| `/maimap stop` or `/maimap start` | Stop or start the hosted map |

Area and pin commands target the Overworld. Both `fill` and `render` accept `X Z radius` or just a radius in game. They read saved chunks only and process whole tiles, so coverage can extend beyond the requested square.

## Textures and modded blocks

MaiMap looks for matching Minecraft client assets automatically. If textures are missing on a dedicated server, set `clientJar` in `config/maimap.properties` to the path of the matching Minecraft client JAR. For a fresh server, copy the [default settings](forge/maimap.properties) first.

Custom shapes, animations and biome colors can differ from the game. In Forge 1.12.2 singleplayer, set `clientModels=true` and visit your build to sample nearby models.

### Export block models for Forge 1.12.2

For a dedicated server, use a client with matching mods and resource packs.

1. Install MaiMap on that client and add `-Dmaimap.exportModels=true` to the launcher’s JVM arguments.
2. Launch Minecraft and wait at the main menu for `[MaiMap] Exported` in the client log. Remove the JVM argument afterward.
3. Stop MaiMap, copy `maimap-models.zip` to the server root beside `mods/`, then start MaiMap again. Keep the ZIP private because it contains mod assets.

### Refresh configured blocks on Forge 1.12.2

Some machines need a nearby client to show their configured appearance. **Captures can include visible screen contents and persist in map history.** Only enable this for trusted players and servers.

On the server, set `clientCapture=true` and list trusted UUIDs in `clientCaptureTrustedPlayers`. On the client, install MaiMap and add both `-Dmaimap.clientCapture=true` and `-Dmaimap.captureServer=play.example.org` to the JVM arguments. Replace the example with the exact address you join, including the port if entered. Restart both sides and look at the build. Special models need to be visible during sampling. Unsupported draws keep the previous capture or the basic map appearance. See [capture details](TECHNICAL.md#forge-companion-uploads).

## Run independently or share one map

To render an existing save without starting Minecraft, run `java -jar mods/maimap-1.2.0-forge-1.12.2.jar` from the server directory with your installed JAR filename. Set `world` if the save folder has a different name. Stop the hosted map first.

To keep the map online while Minecraft is offline, save the [reader preset](examples/reader.properties) as `config/maimap-reader.properties`. Set the same `dataDir` as the hosted map, keep `readOnly=true` and use a different port. The preset uses port 8140.

From the server directory, run the following command with your installed JAR filename.

```sh
java -jar mods/maimap-1.2.0-forge-1.12.2.jar config/maimap-reader.properties
```

Keep both processes on the same local filesystem. Only one process should write to the map. Before moving a map, stop the processes and keep the entire map directory, databases and sidecar files together. Use fresh `dataDir` and `bridgeDir` paths for a different world.

See the [technical guide](TECHNICAL.md#using-the-installed-jar) for PNG screenshots and exporting a map to a static website.

## License

MaiMap’s original source code, documentation and assets are licensed under [CC BY 4.0](LICENSE). Credit the MaiMap contributors, link to the license and indicate any changes. Third-party components, Minecraft and mod assets retain their own terms. The license grants no rights to third-party trademarks.
