# VM territory and war overlays

This branch keeps the upstream BlueMap browser map and adds server-side overlays for the VM territory system.

## What appears in the browser

The map receives three separate, toggleable marker sets:

- **Территории сервера** — territories saved by `territory_map`, including their fill and border colors.
- **Подписи карты** — independent text labels saved by `territory_map`.
- **Владения игроков** — player/party claims read from the Open Parties and Claims server API. Adjacent claimed chunks are merged into clean outlines, including holes and disconnected areas.
- **Войны** — preparation and active war sectors read from VMWar's persisted active-war list. Active sectors use a red outline; preparation sectors use an amber outline, with current progress shown as a visible label.

The overlay is generated server-side. People viewing the map in a browser do not need Xaero, BlueMap client files, or a client-side territory mod.

## Data sources

The integration reads the following existing server data; it does not replace either mod's storage:

- `<world-root>/data/territorymap/territories.json`
- `<world-root>/customclaims/war/active-wars.dat`
- Open Parties and Claims' public server API for player/party chunk claims and their display colors.

The territory and war files are watched for changes. Claim changes are mirrored through the OPaC claims-manager tracker. The browser markers refresh without requiring a restart.

## Fabric target

The Fabric implementation in this branch targets:

- Minecraft 26.2
- Fabric Loader 0.19.5
- Fabric API 0.161.0+26.2
- Java 25

Open Parties and Claims is an optional runtime integration for BlueMap itself. Install it on the server to display player/party claims; if it is absent, BlueMap and the custom territory/label overlays continue to work.

## Installation after a successful release build

1. Build the Fabric release with `./gradlew :fabric:release` from the repository root, or use the repository's GitHub Actions release artifact.
2. Install the produced Fabric BlueMap JAR on the server in place of upstream BlueMap.
3. Keep Open Parties and Claims, VMWar and territory_map installed as usual.
4. Configure BlueMap's web server and world maps using the normal upstream BlueMap instructions.

This branch is under development. The browser overlay has not yet been certified by a successful 26.2 build and an in-game/web-map test.
