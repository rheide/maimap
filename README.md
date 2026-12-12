# MaiMap

MaiMap turns a saved Forge 1.12.2 or NeoForge 1.21.1 overworld into a 3D surface map you can open in a browser. It includes its own web server. You can publish an existing save first and add the server-side bridge later if you want the map to follow edits.

## AI slop disclaimer

All MaiMap project code is LLM-generated. Expect bugs. Back up your world and test on a copy before deploying. Third-party libraries and Minecraft assets belong to their respective authors.

## Try the static demo

[Explore the 1,000 × 1,000 block demo in your browser](https://htmlpreview.github.io/?https://github.com/rheide/maimap/blob/main/demo/index.html). The map is centered on X 1800, Z −13000.

To serve the [demo folder](demo/) locally, run this from the repository root:

```sh
python3 -m http.server 8000 --bind 127.0.0.1 --directory demo
```

Open [the local demo](http://127.0.0.1:8000/). Drag to pan, right-drag to orbit, and scroll to zoom. **Fit district** shows the full square. You can also copy the folder to a static web host. All textures, models, and terrain are included.

## MaiMap vs. Dynmap on Forge 1.12.2

| Feature | MaiMap hosted JAR | [Dynmap for Forge](https://www.curseforge.com/minecraft/mc-mods/dynmapforge) |
|---|---|---|
| Camera | Orbit, tilt and zoom in 3D | Pan and zoom in [configured views](https://github.com/webbukkit/dynmap/wiki/HD-Map-Configuration) |
| Terrain | Overworld surface | Flat, surface and cave maps |
| Rendering | Browser draws 3D geometry | Server renders image tiles |
| Lighting | Adjust the sun or follow world time | Configured shadows and day/night views |
| Players | Optional Dynmap player feed | Built-in player markers |

## Quick start with Forge or NeoForge

Choose one [experimental build](TECHNICAL.md#build-the-all-in-one-jar). Both include the map engine and web server. They use the Java installation already running Minecraft. No Python installation is needed.

| Minecraft | Loader | Java | File |
|---|---|---|---|
| 1.12.2 | Forge | 8 | `maimap.jar` |
| 1.21.1 | NeoForge | 21 | `maimap-neoforge-1.21.1.jar` |

Use 64-bit Java on x86-64 Linux or Windows. Remove older MaiMap JARs first. Test on a copy. The Java renderer supports saved overworld terrain and resource-pack JSON models. Custom renderers, modded block states and biome colors can differ from the game. The static demo uses the older capture tools.

| Where | How to start |
|---|---|
| Dedicated server | Stop the server, put the matching JAR in `mods/`, then start the server. Players install nothing. |
| Singleplayer | Put the JAR in your modded instance’s `mods/` folder and open a local world. Each save gets its own map. Leaving the world stops the map. Joining a remote server does not start one. |
| Standalone | From the server directory, run `java -jar maimap.jar` against an existing save, substituting your JAR filename. See [independent hosting](#run-independently-or-share-one-map). |

**Textures.** Singleplayer looks for the running client’s assets. On a server, MaiMap checks Minecraft and Prism Launcher installations. If the server account lacks the matching Minecraft client JAR, copy the [sample config](forge/maimap.properties) to `config/maimap.properties` before the first render and set `clientJar` to your local copy.

Open [the map](http://127.0.0.1:8139/) on the machine running MaiMap. The page refreshes while waiting for the first saved chunks. The Java builds have been tested standalone on Linux. In-game and Windows verification is pending.

### First-run defaults

MaiMap creates `config/maimap.properties` if absent. Restart the map or reopen the world after changing it. Windows paths can use forward slashes, for example `clientJar=C:/Minecraft/1.12.2.jar`.

| Setting | Default | What happens |
|---|---|---|
| `mode` | `hosted` | The map starts and stops with the game server. |
| `webEnabled` | `true` | Set to `false` to render without an HTTP listener. |
| `bind`, `port` | `127.0.0.1`, `8139` | Local access only. For LAN access, set `bind` to the server’s LAN IP. |
| `dataDir` | `maimap` | Reopens the existing map or creates one in an empty folder. |
| `centerX`, `centerZ`, `size` | `spawn`, `spawn`, `512` | New maps cover 512 × 512 blocks around overworld spawn. |
| `liveUpdates`, `bridgeDir` | `true`, `maimap-bridge` | Follows saved changes. Unexplored chunks stay blank until Minecraft saves them. |
| `workers`, `processMemoryMiB` | `1`, `768` | One extraction worker. Up to two workers share this Java heap limit. |
| `hourlyHistory`, `playersUrl` | `false`, empty | History and player markers are off. |

Singleplayer stores maps in `<dataDir>/singleplayer/<save-key>/`. Moving or renaming the save gives it a new key. To change bounds, choose a fresh `dataDir`. **Existing Python exports open read-only.** Use a fresh `dataDir` for live Java rendering. Keep the old map and its database together.

## Run independently or share one map

To run the renderer independently, use `java -jar /path/to/maimap.jar` from the server directory. Set `world` if your save folder differs from `world`. For live edits, install the same JAR on the game server with `mode=bridge`. A remote renderer needs read access to the save and mods and read/write access to the shared `bridgeDir`.

To keep a map online when Minecraft stops, leave the mod in `hosted` mode and start a second copy of the JAR with a separate properties file. **Only one process should update the map.**

| | Hosted JAR | Standalone reader |
|---|---|---|
| Example port | 8139 | 8140 |
| Shows published terrain and history | Yes | Yes |
| Writes updates and optional snapshots | Yes | No |
| Available while Minecraft is offline | No | Yes, with the last published map |

```sh
java -jar maimap.jar config/maimap-reader.properties
```

Set `readOnly=true`, `port=8140` and the same `dataDir` in the reader file. Use the matching JAR filename. The reader needs only the published site.

## Legacy 1.12.2 tools

The separate Python workflow below supports the older maps, modded render captures and seed explorer. Use a different output directory from the Java renderer.

### 1. Generate your first map

On the Linux machine that will build the map, use Python 3.11 or newer. Give it access to the Minecraft server directory, including the save and installed mods. For vanilla textures, make the Minecraft 1.12.2 client JAR available to the account running MaiMap at `~/.minecraft/versions/1.12.2/1.12.2.jar`. Standard Linux Prism Launcher installations are also detected.

From the MaiMap repository, set these paths. Change `world` if your save uses a different folder name.

```sh
export MC_SERVER="$HOME/minecraft-server"
export MC_WORLD="$MC_SERVER/world"
export MAP_SITE="$HOME/maimap-data/overworld"
mkdir -p "$(dirname "$MAP_SITE")"
```

Choose **X and Z coordinates in an area you have visited**. You can read them from Minecraft’s F3 screen. This example exports a 512 × 512 block square centered at X 0, Z 0. Replace those two numbers with your coordinates.

```sh
python3 district.py --server "$MC_SERVER" --world "$MC_WORLD" \
  --center 0 0 --size 512 --workers 4 --site "$MAP_SITE" --verify
```

When the command finishes, the map is at `$MAP_SITE/index.html`. Keep the adjacent `overworld.sqlite` and `overworld.json` files for live updates. To cover a larger area, increase `--size` up to 5000. To include terrain nobody has visited, see [pregenerating unexplored terrain](TECHNICAL.md#pregenerate-map-tiles-without-expanding-the-server-save).

### 2. Start the web server

```sh
python3 serve.py --site "$MAP_SITE" --port 8139
```

Open [the map on this machine](http://127.0.0.1:8139/). Drag to pan, right-drag to orbit, and scroll to zoom. Leave the command running while people browse. Press Ctrl+C to stop it.

**For access from your LAN**, start the server with `--bind 0.0.0.0` added to the command above. On another device, open `http://<map-host-LAN-IP>:8139/` using the map machine’s LAN address. If the host firewall filters incoming traffic, allow TCP port 8139 from your LAN.

### 3. Connect live updates to Minecraft (optional)

1. Get the built `maimap-bridge.jar`. In a built MaiMap checkout it lives at `forge/maimap-bridge.jar`. For a fresh source checkout, follow [building the bridge](TECHNICAL.md#build-the-forge-bridge).
2. Stop the Forge server normally, copy the JAR into its `mods/` folder, and restart Forge. Only the server operator installs the bridge. Players can join with their usual clients.
3. Stop the static map server from step 2. From the same MaiMap directory and shell, start it again with live updates enabled.

```sh
python3 serve.py --site "$MAP_SITE" --port 8139 \
  --generator-root "$MC_SERVER" --live-world "$MC_WORLD" \
  --bridge-dir "$MC_SERVER/maimap-bridge" --live-updates
```

Reload the map once. After you change a block and Minecraft saves its chunk, an open browser refreshes the affected terrain. To check the connection, open [the bridge clock](http://127.0.0.1:8139/clock.json?dimension=0) and look for `"connected": true` while the overworld is running. For a map process on a separate machine, point the paths at mounted server files so it can read the current save, mods, and bridge journals.

For blocks whose appearance depends on saved settings or neighboring blocks, you can [enable automatic Forge recapture](TECHNICAL.md#automatic-recapture-across-the-published-overworld).

To keep a browsable history, add `--hourly-history --keep-hourly-hours 48` to the web server command. **Timeline** then shows hourly captures for the most recent two days and one automatic capture per day for older dates.

## Browse a vanilla seed

Open `seed/vanilla/` on the map site, enter a Minecraft Java 1.12.2 seed, and select **Explore**. On first use the browser downloads the official client and server JARs from Mojang. You can also choose the files from your own installation. To use the explorer offline, save the page and runtime under **Local files and offline setup**, then open the saved page and select the runtime and both JARs. Each browser origin has its own local cache.

To host only the vanilla explorer, publish the contents of the `vanilla/` output directory. The [standalone build instructions](TECHNICAL.md#standalone-vanilla-explorer) describe how to generate it on a machine without Minecraft installed.

For the seed explorer, modded block captures, screenshot commands, storage measurements, and implementation notes, see the [technical guide](TECHNICAL.md).

## License

MaiMap’s original source code, documentation, and assets are licensed under [Creative Commons Attribution 4.0 International](LICENSE) ([CC BY 4.0](https://creativecommons.org/licenses/by/4.0/)). If you share or adapt them, credit the MaiMap contributors, link to the license, and indicate whether you made changes.

Third-party components, including Minecraft and mod textures and models in the demo, retain their own terms. The project license grants no rights to third-party trademarks.
