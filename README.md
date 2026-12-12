# MaiMap

MaiMap turns a Minecraft Forge 1.12.2 world into a 3D surface map you can open in a browser. It includes its own web server. You can publish an existing save first and add the server-side bridge later if you want the map to follow edits.

## Try the static demo

[Explore the 1,000 × 1,000 block demo in your browser](https://htmlpreview.github.io/?https://github.com/rheide/maimap/blob/main/demo/index.html). The map is centered on X 1800, Z −13000.

To serve the [demo folder](demo/) locally, run this from the repository root:

```sh
python3 -m http.server 8000 --bind 127.0.0.1 --directory demo
```

Open [the local demo](http://127.0.0.1:8000/). Drag to pan, right-drag to orbit, and scroll to zoom. **Fit district** shows the full square. You can also copy the folder to a static web host. All textures, models, and terrain are included.

## Run the all-in-one JAR

The experimental [Linux x86-64 build](TECHNICAL.md#build-the-all-in-one-jar) includes the web server, map renderer and runtime. It reads saved Forge 1.12.2 overworld chunks only. Unexplored areas stay blank until Minecraft saves them. Players need no client mod.

1. Choose one launch method below. Both use [config/maimap.properties](forge/maimap.properties), created on first run. Copy the sample there first if you want to customize the initial map.
2. Set `clientJar` to your local Minecraft 1.12.2 client JAR for vanilla textures if you don't have the standard launcher or Prism installation. The server's installed mods supply additional assets. Some custom client-rendered models need a separate capture.
3. Open [the local map](http://127.0.0.1:8139/). The initial map covers 512 × 512 blocks around spawn. The waiting page refreshes automatically. To share it on a trusted LAN, set `bind` to the server's LAN address and open that address in your browser. Choose a free `port` if another preview is running.

**Start with Forge.** While the server is stopped, put `maimap.jar` in `mods/` and remove any lightweight bridge JAR first, including older `surfaceatlas-bridge.jar` builds. They have the same mod ID. Leave `mode=hosted`. Forge starts and stops the map with the dedicated server.

**Run independently.** From the server directory, run the following command with the path to the built JAR.

```sh
java -jar /path/to/maimap.jar
```

For live edits in this mode, install the same JAR in Forge and set `mode=bridge` so only the independent process serves the map. Set `world` to the save folder if it isn't called `world`. You can also supply a different properties file as the last command argument.

**Connect the bridge.** Set `bridgeDir` to a shared folder for chunk save notifications and dimension clocks. The default is `maimap-bridge` under the server directory. On a second machine, mount that folder read/write and set `bridgeDir` to the mount path in the independent process's properties file. Give the renderer read access to the save and mod files too. Only one renderer should consume the journal. No bridge network port is needed.

**Choose a map folder.** Set `dataDir` to an empty directory for a new map or to your existing map directory to continue using its terrain and history. The default is `maimap`. For a map built with the command-line tools, point to the folder containing `index.html` and leave its matching SQLite database and JSON report alongside it. Stop any other updater first.

`centerX`, `centerZ` and `size` apply only when creating a map. Choose a new folder to change the bounds. Set `hourlyHistory=true` to keep hourly snapshots and roll older ones up to daily. Use a comma-separated list in `bind` to listen on multiple local addresses. Configuration changes take effect on restart.

## Run from source

The following steps are an alternative for running MaiMap with your own Python installation.

## 1. Generate your first map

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

## 2. Start the web server

```sh
python3 serve.py --site "$MAP_SITE" --port 8139
```

Open [the map on this machine](http://127.0.0.1:8139/). Drag to pan, right-drag to orbit, and scroll to zoom. Leave the command running while people browse. Press Ctrl+C to stop it.

**For access from your LAN**, start the server with `--bind 0.0.0.0` added to the command above. On another device, open `http://<map-host-LAN-IP>:8139/` using the map machine’s LAN address. If the host firewall filters incoming traffic, allow TCP port 8139 from your LAN.

## 3. Connect live updates to Minecraft (optional)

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
