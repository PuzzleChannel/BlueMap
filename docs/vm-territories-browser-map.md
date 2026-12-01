# PuzzleChannel BlueMap — Territory Map and VMWar integration

This branch keeps the upstream BlueMap browser map and adds native server-side overlays for the paired PuzzleChannel mods.

## Exact compatibility targets

The integration is built around these project branches, not generic claim-provider APIs:

- `PuzzleChannel/territory_map` — `feature/vmwar-territory-api`, Territory Map 0.5.14 / Territory War API v3.
- `PuzzleChannel/vmwar` — `feature/1.1.12-local-claim-overlay-transfer`, VMWar 1.1.19.
- Minecraft 26.2, Java 25, Fabric API 0.161.0+26.2.
- Fabric Loader 0.20.1 or newer (required by VMWar 1.1.19).

BlueMap uses Fabric's ObjectShare API to read `territorymap:war_api_v3:revision` and `territorymap:war_api_v3:snapshot`. It does not import Territory Map or VMWar implementation classes and does not depend on Open Parties and Claims.

## Browser map layers

- **Территории** — every territory's outer contour and fill, using the configured fill and border colors. Personal territory outlines remain visible, while their fills/names are hidden like the in-game renderer.
- **CORE — защищённое ядро** — merged cyan contours from all `coreAreas`, so shared edges between adjacent territories are not drawn twice.
- **FRONTIER — пограничные зоны** — contours merged by the territory border colour from `frontierAreas`; unaffiliated `vmwp_` personal territories are excluded, while team-linked PLAYER frontier zones retain their outlines.
- **Подписи карты** — territory names and free-form text labels. Country-side names use the same Russian display names as the client (ЕВРОПА, АФРИКА, АЗИЯ); city/capital names and custom label text come from Territory Map. Country labels remain visible at global scale; city, capital and custom labels fade beyond approximately 12,288 blocks from the camera. Label priority is COUNTRY → CAPITAL → CITY.
- **Войны VMWar** — preparation and active war sectors with a sector outline, attacker/defender names, progress, and target coordinates.

Each layer is a native toggleable BlueMap marker set. Territory, CORE, FRONTIER and war contours remain visible across the full world-map scale. The map is rendered on the server; browser visitors do not need Xaero or any client-side territory mod.

## Data flow

Territory geometry and ownership metadata come from Territory Map's versioned API v3. Fill colors and independent text labels are read from:

`<world-root>/data/territorymap/territories.json`

War state is read from the exact VMWar 1.1.19 binary format:

`<world-root>/data/vmwar/wars.dat`

Both files are watched for atomic replacements. Territory API revisions are checked on the server tick (once per second), so edits, captures, team-side synchronization and war progress update the browser markers without a server restart. No world-chunk scan is used to reconstruct territory ownership.

## Build

From the repository root:

```bash
./gradlew :fabric:release
```

Install the resulting Fabric BlueMap JAR on the server alongside the matching `territory_map` and `vmwar` builds. Configure BlueMap's web server and world maps using the normal upstream BlueMap instructions.

This branch is still under development until GitHub Actions reports a successful build and the overlays have been checked against a live 26.2 world.
