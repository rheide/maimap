# JourneyMap integration proposal

**Status** — Design for future work. The first target is Minecraft 1.12.2 with Forge and JourneyMap 5.5.5.

The priority is to show shared MaiMap placemarks in JourneyMap and keep them current. Personal waypoint exchange comes next. A top-down terrain layer is a separate experiment.

## Shared placemarks

Keep MaiMap authoritative for server placemarks. An optional client component in the MaiMap JAR would register with JourneyMap when installed. Players without the integration should still be able to join. Dedicated servers must never load JourneyMap client classes.

1. Negotiate support over the existing Minecraft connection. Send a snapshot of the placemarks the player may see, including the dimension, coordinates, category and a stable ID that survives renames. This avoids requiring each player to configure the web server address or certificate.
2. Create read-only, nonpersistent JourneyMap waypoints. Map MaiMap categories to waypoint groups and let each player choose which groups to display. Scope preferences by server and world.
3. Send additions, edits and deletions with a revision number. Request a fresh snapshot after a missed revision or reconnect. Apply changes on the client thread. Keep disk reads and serialization off the server tick thread.
4. On disconnect, remove only entries owned by the integration. Preserve personal waypoints even when names and coordinates match.

Keep editing permissions with MaiMap's existing operator commands. For independently hosted maps, establish how the bridge obtains the current placemark list before choosing a transport. Keep JourneyMap-specific code in a client adapter so another minimap could reuse the protocol.

**First acceptance test** — Connect two players with different visibility preferences. Add, rename, move, recategorize and delete a server pin. Check both clients through a dimension change and reconnect. Verify that private pins survive, hidden groups stay hidden and a client without MaiMap can still join.

## Personal waypoints

Start with JourneyMap JSON import and export in the browser's **Places** menu. Preview the destination world and dimensions, flag name conflicts, and preserve colors and categories where possible. Test a round trip against files from the target JourneyMap version.

Keep personal waypoints, death locations and resource discoveries private by default. Import into local browser storage. Require explicit selection and authorization before sharing anything with a server.

JourneyMap 5.5.5 exposes plugin-owned waypoints and groups. Its public client API does not appear to offer general enumeration or edit notifications for personal waypoints. Before attempting automatic two-way sync, prototype an opt-in local file reader or a MaiMap-managed personal group. Decide how to pair a browser with a player, handle conflicting edits and prevent sync loops. Avoid writing JourneyMap's live files directly.

## Top-down terrain experiment

Render north-up orthographic tiles on demand from MaiMap's existing terrain and detail levels. Reuse the same tiles in a browser top-down view and a JourneyMap image overlay. Request only the visible bounds at the current zoom. Cache by world, dimension, tile, resolution and terrain revision. Cancel obsolete requests on pan or zoom.

First test a single known tile across zoom levels and negative coordinates. Check overlay ordering, transparency and whether locally explored terrain can take precedence. If JourneyMap cannot put the overlay behind explored terrain, offer a switchable layer. Respect server exploration rules and keep this feature opt-in. Browsing must never generate or save Minecraft chunks.

In the reverse direction, JourneyMap's `requestMapTile()` could provide imagery for local comparisons. Keep client imagery and geometry out of the shared server cache.

## API notes and later ideas

The [JourneyMap API](https://github.com/TeamJM/journeymap-api) changes between releases. The initial inspection of the 5.5.5 JAR found `Waypoint`, `WaypointGroup`, `ImageOverlay`, `IClientAPI.getUIState()` and `DISPLAY_UPDATE`. Verify behavior in a running client before committing to the design, especially waypoint persistence, category visibility and overlay ordering.

Later candidates include opening MaiMap at JourneyMap's current center, sending a temporary navigation destination to Minecraft, and optional overlays for verified structures, transit routes or historical snapshots.
