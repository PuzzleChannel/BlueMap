/*
 * This file is part of BlueMap, licensed under the MIT License (MIT).
 *
 * Copyright (c) Blue (Lukas Rieger) <https://bluecolored.de>
 * Copyright (c) contributors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */
package de.bluecolored.bluemap.fabric;

import com.flowpowered.math.vector.Vector2d;
import com.flowpowered.math.vector.Vector3d;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.markers.HtmlMarker;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.api.markers.POIMarker;
import de.bluecolored.bluemap.api.markers.ShapeMarker;
import de.bluecolored.bluemap.api.math.Color;
import de.bluecolored.bluemap.api.math.Shape;
import de.bluecolored.bluemap.core.logger.Logger;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.storage.LevelResource;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_DELETE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;

/**
 * Browser-map adapter for PuzzleChannel's paired mods:
 * - territory_map feature/vmwar-territory-api (Territory War API v3)
 * - vmwar feature/1.1.12-local-claim-overlay-transfer (VMWar 1.1.19, wars.dat)
 *
 * It consumes the same server-authoritative territory geometry that the in-game
 * renderer receives. No generic OPaC claim scanning or client-side Xaero data is used.
 */
final class TerritoryWebMapIntegration implements AutoCloseable {

    private static final String TERRITORY_API_REVISION = "territorymap:war_api_v3:revision";
    private static final String TERRITORY_API_SNAPSHOT = "territorymap:war_api_v3:snapshot";

    private static final String TERRITORY_MARKERS_ID = "vm-territories";
    private static final String CORE_MARKERS_ID = "vm-core-boundaries";
    private static final String FRONTIER_MARKERS_ID = "vm-frontier-boundaries";
    private static final String LABEL_MARKERS_ID = "vm-map-labels";
    private static final String WAR_MARKERS_ID = "vm-wars";

    private static final long MAX_TERRITORY_FILE_BYTES = 128L * 1024L * 1024L;
    private static final long MAX_WARS_FILE_BYTES = 64L * 1024L * 1024L;
    private static final int MAX_TERRITORIES = 20_000;
    private static final int MAX_LABELS = 20_000;
    private static final int MAX_TERRITORY_LABELS_PER_MAP = 800;
    private static final int MAX_CUSTOM_LABELS_PER_MAP = 1_200;
    // BlueMap distances are measured along the camera view plane in world blocks.
    // This approximates Territory Map's CITY_LABEL_MAX_WINDOW_SIZE / CUSTOM_LABEL_MAX_WINDOW_SIZE (18 * 512 blocks).
    private static final double GLOBAL_MARKER_MAX_DISTANCE = 100_000_000.0;
    private static final double SETTLEMENT_LABEL_MAX_DISTANCE = 9_216.0;
    private static final double CUSTOM_LABEL_MAX_DISTANCE = 9_216.0;
    private static final int MAX_WARS = 10_000;
    private static final int MAX_SECTOR_CHUNKS = 64;
    private static final int MAX_LIVES_ENTRIES = 100_000;
    private static final int MAX_BOUNDARY_EDGES = 600_000;

    private final MinecraftServer server;
    private final BlueMapAPI blueMap;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean pendingTerritoryRender = new AtomicBoolean(false);
    private final AtomicBoolean pendingWarRender = new AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicLong territoryRenderRequests = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong warRenderRequests = new java.util.concurrent.atomic.AtomicLong();
    private volatile long renderedTerritoryRequest;
    private volatile long renderedWarRequest;
    private final ExecutorService markerRenderer = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "BlueMap-VM-Territory-Renderer");
        thread.setDaemon(true);
        return thread;
    });

    private final Map<String, Float> overlayHeights = new HashMap<>();

    private volatile TerritorySnapshot diskSnapshot = TerritorySnapshot.empty();
    private volatile TerritorySnapshot territorySnapshot = TerritorySnapshot.empty();
    private volatile List<WarOverlay> warSnapshot = List.of();
    private volatile String apiSnapshotJson;
    private volatile long apiAppliedRevision = Long.MIN_VALUE;
    private volatile LongSupplier apiRevisionSupplier;
    private volatile Supplier<String> apiSnapshotSupplier;
    private volatile Path territoryFile;
    private volatile Path warFile;
    private volatile WatchService territoryWatchService;
    private volatile WatchService warWatchService;
    private volatile Thread territoryWatchThread;
    private volatile Thread warWatchThread;
    private long serverTicks;

    private record Area(int minX, int minZ, int maxX, int maxZ) {
        long chunkCount() {
            return ((long) maxX - minX + 1L) * ((long) maxZ - minZ + 1L);
        }

        boolean contains(int x, int z) {
            return x >= minX && x <= maxX && z >= minZ && z <= maxZ;
        }
    }

    private record TerritoryData(
            String id,
            String name,
            String dimension,
            String type,
            String warSide,
            int fillColor,
            int borderColor,
            int sideBorderColor,
            List<Area> areas,
            List<Area> coreAreas,
            List<Area> frontierAreas
    ) {
        boolean personal() {
            return id.startsWith("vmwp_");
        }
    }

    private record LabelData(String id, String text, String dimension, int x, int z, int color) {
    }

    private record TerritorySnapshot(
            List<TerritoryData> territories,
            List<LabelData> labels,
            long revision,
            boolean apiConnected
    ) {
        static TerritorySnapshot empty() {
            return new TerritorySnapshot(List.of(), List.of(), 0L, false);
        }
    }

    private record Cell(int x, int z) {
    }

    private record Vertex(int x, int z) {
    }

    private record Edge(Vertex from, Vertex to) {
    }

    private record Ring(List<Vertex> points, double signedArea) {
    }

    private record WarOverlay(
            String id,
            String attacker,
            String defender,
            String dimension,
            String state,
            double progress,
            int targetX,
            int targetZ,
            Set<Cell> chunks
    ) {
    }

    TerritoryWebMapIntegration(MinecraftServer server, BlueMapAPI blueMap) {
        this.server = Objects.requireNonNull(server);
        this.blueMap = Objects.requireNonNull(blueMap);
    }

    void start() {
        if (!running.compareAndSet(false, true)) return;

        cacheOverlayHeights();
        territoryFile = server.getWorldPath(LevelResource.ROOT)
                .resolve("data").resolve("territorymap").resolve("territories.json");
        warFile = server.getWorldPath(LevelResource.ROOT)
                .resolve("data").resolve("vmwar").resolve("wars.dat");

        loadTerritoryFile();
        connectTerritoryWarApi();
        startTerritoryFileWatcher();

        boolean vmWarLoaded = FabricLoader.getInstance().isModLoaded("vmwar");
        if (vmWarLoaded) {
            startWarFileWatcher();
        } else {
            Logger.global.logInfo("VMWar is not installed; skipping the VMWar war overlay.");
        }

        scheduleTerritoryRender();
        scheduleWarRender();

        Logger.global.logInfo("BlueMap VM integration enabled. Territory Map API v3: "
                + (apiRevisionSupplier != null) + "; VMWar data: " + warFile);
    }

    /**
     * Called on the logical server thread. Territory Map increments the revision
     * only after a persisted server-side edit, so the browser layer can cheaply
     * detect changes without polling or scanning world chunks.
     */
    void tick() {
        if (!running.get()) return;
        serverTicks++;
        if (serverTicks % 20L != 0L) return;

        if (apiRevisionSupplier == null || apiSnapshotSupplier == null) {
            connectTerritoryWarApi();
        }
        refreshTerritoryWarApiIfChanged();
    }

    private void connectTerritoryWarApi() {
        if (!FabricLoader.getInstance().isModLoaded("territorymap")) return;

        try {
            var objectShare = FabricLoader.getInstance().getObjectShare();
            Object revision = objectShare.get(TERRITORY_API_REVISION);
            Object snapshot = objectShare.get(TERRITORY_API_SNAPSHOT);
            if (!(revision instanceof LongSupplier revisionFunction)
                    || !(snapshot instanceof Supplier<?> snapshotFunction)) {
                return;
            }

            apiRevisionSupplier = revisionFunction;
            apiSnapshotSupplier = () -> {
                Object value = snapshotFunction.get();
                if (!(value instanceof String text)) {
                    throw new IllegalStateException("Territory Map API v3 returned a non-string snapshot.");
                }
                return text;
            };
            apiAppliedRevision = Long.MIN_VALUE;
            refreshTerritoryWarApiIfChanged();
        } catch (RuntimeException error) {
            Logger.global.logError("Could not connect to Territory Map War API v3.", error);
        }
    }

    private void refreshTerritoryWarApiIfChanged() {
        LongSupplier revisionFunction = apiRevisionSupplier;
        Supplier<String> snapshotFunction = apiSnapshotSupplier;
        if (revisionFunction == null || snapshotFunction == null) return;

        try {
            long revision = revisionFunction.getAsLong();
            if (revision == apiAppliedRevision) return;

            String json = snapshotFunction.get();
            TerritorySnapshot merged = mergeApiSnapshot(json, diskSnapshot);
            if (merged.revision() != revision) {
                // A territory edit raced the snapshot; retry on the next server tick.
                return;
            }

            apiSnapshotJson = json;
            apiAppliedRevision = revision;
            territorySnapshot = merged;
            scheduleTerritoryRender();
            scheduleWarRender();
        } catch (RuntimeException error) {
            Logger.global.logError("Could not refresh Territory Map War API v3 snapshot.", error);
        }
    }

    private void startTerritoryFileWatcher() {
        Path directory = territoryFile.getParent();
        try {
            Files.createDirectories(directory);
            territoryWatchService = FileSystems.getDefault().newWatchService();
            directory.register(territoryWatchService, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);
            territoryWatchThread = new Thread(this::watchTerritoryFile, "BlueMap-Territory-File-Watcher");
            territoryWatchThread.setDaemon(true);
            territoryWatchThread.start();
        } catch (IOException error) {
            Logger.global.logError("Could not watch Territory Map data file " + territoryFile + ".", error);
        }
    }

    private void watchTerritoryFile() {
        while (running.get()) {
            try {
                WatchKey key = territoryWatchService.take();
                boolean changed = false;
                for (var event : key.pollEvents()) {
                    Object context = event.context();
                    if (context instanceof Path changedPath
                            && changedPath.getFileName().equals(territoryFile.getFileName())) {
                        changed = true;
                    }
                }
                if (!key.reset()) break;
                if (!changed) continue;

                Thread.sleep(150L);
                TerritorySnapshot parsed = readTerritoryFile();
                if (parsed == null) continue;
                server.execute(() -> {
                    if (!running.get()) return;
                    diskSnapshot = parsed;
                    if (apiSnapshotJson != null) {
                        try {
                            territorySnapshot = mergeApiSnapshot(apiSnapshotJson, parsed);
                        } catch (RuntimeException error) {
                            Logger.global.logError("Could not merge Territory Map disk labels with API geometry.", error);
                            territorySnapshot = parsed;
                        }
                    } else {
                        territorySnapshot = parsed;
                    }
                    scheduleTerritoryRender();
                    scheduleWarRender();
                });
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (ClosedWatchServiceException closed) {
                break;
            } catch (Throwable error) {
                if (running.get()) Logger.global.logError("Territory Map file watcher failed.", error);
            }
        }
    }

    private void loadTerritoryFile() {
        TerritorySnapshot parsed = readTerritoryFile();
        if (parsed != null) {
            diskSnapshot = parsed;
            territorySnapshot = parsed;
        }
    }

    private TerritorySnapshot readTerritoryFile() {
        Path file = territoryFile;
        if (file == null || !Files.exists(file)) return TerritorySnapshot.empty();

        try {
            long size = Files.size(file);
            if (size > MAX_TERRITORY_FILE_BYTES) {
                throw new IOException("Territory Map data exceeds the 128 MiB safety limit.");
            }
            return decodeDiskSnapshot(Files.readString(file, StandardCharsets.UTF_8));
        } catch (Exception error) {
            Logger.global.logError("Could not read Territory Map data from " + file + "; keeping the last valid snapshot.", error);
            return null;
        }
    }

    private static TerritorySnapshot decodeDiskSnapshot(String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        List<TerritoryData> territories = new ArrayList<>();
        List<LabelData> labels = new ArrayList<>();

        JsonArray territoryArray = root.getAsJsonArray("territories");
        if (territoryArray != null) {
            if (territoryArray.size() > MAX_TERRITORIES) throw new IllegalArgumentException("Too many Territory Map entries.");
            for (JsonElement element : territoryArray) {
                JsonObject item = element.getAsJsonObject();
                String id = stringValue(item, "id", "");
                if (id.isBlank()) continue;
                String name = stringValue(item, "name", id);
                String dimension = stringValue(item, "dimension", "minecraft:overworld");
                String type = stringValue(item, "type", "COUNTRY");
                String warSide = nullableString(item, "warSide");
                int legacyColor = parseColor(stringValue(item, "color", "#42A85A"), 0x42A85A);
                int fillColor = parseColor(stringValue(item, "fillColor", null), legacyColor);
                int borderColor = parseColor(stringValue(item, "borderColor", null), fillColor);
                List<Area> areas = readDiskAreas(item.getAsJsonArray("areas"));
                List<Area> coreAreas = readDiskAreas(item.getAsJsonArray("coreAreas"));
                List<Area> frontierAreas = readDiskAreas(item.getAsJsonArray("frontierAreas"));

                territories.add(new TerritoryData(id, name, dimension, type, warSide,
                        fillColor, borderColor, borderColor, areas, coreAreas, frontierAreas));
            }
        }

        JsonArray labelsArray = root.getAsJsonArray("labels");
        if (labelsArray != null) {
            if (labelsArray.size() > MAX_LABELS) throw new IllegalArgumentException("Too many Territory Map labels.");
            for (JsonElement element : labelsArray) {
                JsonObject item = element.getAsJsonObject();
                String id = stringValue(item, "id", "");
                String text = stringValue(item, "text", "");
                String dimension = stringValue(item, "dimension", "minecraft:overworld");
                if (id.isBlank() || text.isBlank()) continue;
                int color = parseColor(stringValue(item, "color", "#FFFFFF"), 0xFFFFFF);
                labels.add(new LabelData(id, text, dimension,
                        intValue(item, "x", 0), intValue(item, "z", 0), color));
            }
        }
        return new TerritorySnapshot(List.copyOf(territories), List.copyOf(labels), 0L, false);
    }

    private static List<Area> readDiskAreas(JsonArray areas) {
        if (areas == null) return List.of();
        List<Area> result = new ArrayList<>(areas.size());
        for (JsonElement element : areas) {
            JsonObject area = element.getAsJsonObject();
            int minX = intValue(area, "minX", 0);
            int minZ = intValue(area, "minZ", 0);
            int maxX = intValue(area, "maxX", minX);
            int maxZ = intValue(area, "maxZ", minZ);
            if (validArea(minX, minZ, maxX, maxZ)) result.add(new Area(minX, minZ, maxX, maxZ));
        }
        return List.copyOf(result);
    }

    private static TerritorySnapshot mergeApiSnapshot(String json, TerritorySnapshot disk) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        if (!root.has("api") || root.get("api").getAsInt() != 3) {
            throw new IllegalArgumentException("Unsupported Territory Map War API version; expected v3.");
        }

        long revision = root.get("revision").getAsLong();
        Map<String, TerritoryData> diskById = new HashMap<>();
        for (TerritoryData territory : disk.territories()) diskById.put(territory.id(), territory);

        List<TerritoryData> territories = new ArrayList<>();
        JsonArray source = root.getAsJsonArray("territories");
        if (source != null) {
            if (source.size() > MAX_TERRITORIES) throw new IllegalArgumentException("Too many Territory Map API territories.");
            for (JsonElement element : source) {
                JsonObject item = element.getAsJsonObject();
                String id = stringValue(item, "id", "");
                if (id.isBlank()) continue;
                TerritoryData diskTerritory = diskById.get(id);
                String name = stringValue(item, "name", diskTerritory == null ? id : diskTerritory.name());
                String dimension = stringValue(item, "dimension", "minecraft:overworld");
                String type = stringValue(item, "type", diskTerritory == null ? "COUNTRY" : diskTerritory.type());
                String warSide = nullableString(item, "warSide");
                int borderColor = intValue(item, "borderColor", diskTerritory == null ? 0x8798AE : diskTerritory.borderColor());
                int sideBorderColor = intValue(item, "sideBorderColor", borderColor);
                int fillColor = diskTerritory == null ? borderColor : diskTerritory.fillColor();

                territories.add(new TerritoryData(
                        id, name, dimension, type, warSide, fillColor, borderColor, sideBorderColor,
                        readApiAreas(item.getAsJsonArray("areas")),
                        readApiAreas(item.getAsJsonArray("coreAreas")),
                        readApiAreas(item.getAsJsonArray("frontierAreas"))
                ));
            }
        }

        return new TerritorySnapshot(List.copyOf(territories), disk.labels(), revision, true);
    }

    private static List<Area> readApiAreas(JsonArray areas) {
        if (areas == null) return List.of();
        List<Area> result = new ArrayList<>(areas.size());
        for (JsonElement element : areas) {
            JsonArray rect = element.getAsJsonArray();
            if (rect.size() != 4) continue;
            int minX = rect.get(0).getAsInt();
            int minZ = rect.get(1).getAsInt();
            int maxX = rect.get(2).getAsInt();
            int maxZ = rect.get(3).getAsInt();
            if (validArea(minX, minZ, maxX, maxZ)) result.add(new Area(minX, minZ, maxX, maxZ));
        }
        return List.copyOf(result);
    }

    private static boolean validArea(int minX, int minZ, int maxX, int maxZ) {
        return minX <= maxX && minZ <= maxZ
                && Math.abs((long) minX) <= 1_000_000L
                && Math.abs((long) maxX) <= 1_000_000L
                && Math.abs((long) minZ) <= 1_000_000L
                && Math.abs((long) maxZ) <= 1_000_000L;
    }

    private static String stringValue(JsonObject object, String key, String fallback) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : fallback;
    }

    private static String nullableString(JsonObject object, String key) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : null;
    }

    private static int intValue(JsonObject object, String key, int fallback) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsInt() : fallback;
    }

    private static int parseColor(String value, int fallback) {
        if (value == null || value.isBlank()) return fallback;
        String normalized = value.trim().replace("#", "");
        if (normalized.startsWith("0x") || normalized.startsWith("0X")) normalized = normalized.substring(2);
        if (!normalized.matches("[0-9a-fA-F]{6}")) return fallback;
        return Integer.parseInt(normalized, 16) & 0x00FFFFFF;
    }

    private void startWarFileWatcher() {
        Path directory = warFile.getParent();
        try {
            Files.createDirectories(directory);
            loadWarFile();
            warWatchService = FileSystems.getDefault().newWatchService();
            directory.register(warWatchService, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);
            warWatchThread = new Thread(this::watchWarFile, "BlueMap-VMWar-File-Watcher");
            warWatchThread.setDaemon(true);
            warWatchThread.start();
        } catch (IOException error) {
            Logger.global.logError("Could not watch VMWar data file " + warFile + ".", error);
        }
    }

    private void watchWarFile() {
        while (running.get()) {
            try {
                WatchKey key = warWatchService.take();
                boolean changed = false;
                for (var event : key.pollEvents()) {
                    Object context = event.context();
                    if (context instanceof Path changedPath && changedPath.getFileName().equals(warFile.getFileName())) {
                        changed = true;
                    }
                }
                if (!key.reset()) break;
                if (!changed) continue;

                // VMWar writes wars.dat.tmp and atomically renames it over wars.dat.
                Thread.sleep(140L);
                List<WarOverlay> parsed = readWarFile();
                if (parsed == null) continue;
                server.execute(() -> {
                    if (!running.get()) return;
                    warSnapshot = parsed;
                    scheduleWarRender();
                });
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (ClosedWatchServiceException closed) {
                break;
            } catch (Throwable error) {
                if (running.get()) Logger.global.logError("VMWar file watcher failed.", error);
            }
        }
    }

    private void loadWarFile() {
        List<WarOverlay> parsed = readWarFile();
        if (parsed != null) warSnapshot = parsed;
    }

    /**
     * Reads the exact DataOutputStream format written by VMwar 1.1.19
     * (feature/1.1.12-local-claim-overlay-transfer), not the older Custom Claims format.
     */
    private List<WarOverlay> readWarFile() {
        Path file = warFile;
        if (file == null || !Files.exists(file)) return List.of();

        try {
            long size = Files.size(file);
            if (size > MAX_WARS_FILE_BYTES) throw new IOException("VMWar wars.dat exceeds the 64 MiB safety limit.");

            List<WarOverlay> result = new ArrayList<>();
            try (DataInputStream input = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
                int count = input.readInt();
                if (count < 0 || count > MAX_WARS) throw new IOException("Invalid VMWar entry count: " + count);

                for (int i = 0; i < count; i++) {
                    java.util.UUID id = new java.util.UUID(input.readLong(), input.readLong());
                    String attacker = input.readUTF();
                    String defender = input.readUTF();
                    String targetDimension = input.readUTF();
                    int targetX = input.readInt();
                    int targetZ = input.readInt();
                    input.readLong(); // createdAt
                    String state = input.readUTF();
                    double progress = input.readDouble();
                    input.readLong(); // activeAt

                    int sectorCount = input.readInt();
                    if (sectorCount < 1 || sectorCount > MAX_SECTOR_CHUNKS) {
                        throw new IOException("Invalid VMWar sector size: " + sectorCount);
                    }

                    Set<Cell> chunks = new HashSet<>();
                    for (int s = 0; s < sectorCount; s++) {
                        String dimension = input.readUTF();
                        int x = input.readInt();
                        int z = input.readInt();
                        if (!dimension.equals(targetDimension)) continue;
                        if (Math.abs((long) x) <= 1_000_000L && Math.abs((long) z) <= 1_000_000L) {
                            chunks.add(new Cell(x, z));
                        }
                    }

                    skipLives(input);
                    skipLives(input);

                    if (("ACTIVE".equals(state) || "PREPARING".equals(state))
                            && !targetDimension.isBlank()
                            && Math.abs((long) targetX) <= 1_000_000L
                            && Math.abs((long) targetZ) <= 1_000_000L) {
                        if (chunks.isEmpty()) chunks.add(new Cell(targetX, targetZ));
                        double safeProgress = Double.isFinite(progress) ? Math.max(0.0, Math.min(100.0, progress)) : 0.0;
                        result.add(new WarOverlay(id.toString(), attacker, defender, targetDimension,
                                state, safeProgress, targetX, targetZ, Set.copyOf(chunks)));
                    }
                }
            }
            return List.copyOf(result);
        } catch (IOException | RuntimeException error) {
            Logger.global.logError("Could not read VMWar wars.dat; retaining the last valid war snapshot.", error);
            return null;
        }
    }

    private static void skipLives(DataInputStream input) throws IOException {
        int count = input.readInt();
        if (count < 0 || count > MAX_LIVES_ENTRIES) throw new IOException("Invalid VMWar lives map size: " + count);
        for (int i = 0; i < count; i++) {
            input.readLong();
            input.readLong();
            input.readInt();
        }
    }

    private void cacheOverlayHeights() {
        for (ServerLevel level : server.getAllLevels()) {
            String dimension = level.dimension().identifier().toString();
            overlayHeights.put(dimension, level.getSeaLevel() + 1.0f);
        }
    }

    private void scheduleTerritoryRender() {
        if (!running.get()) return;
        territoryRenderRequests.incrementAndGet();
        if (!pendingTerritoryRender.compareAndSet(false, true)) return;

        try {
            markerRenderer.execute(() -> {
                try {
                    do {
                        long requested = territoryRenderRequests.get();
                        if (running.get()) renderTerritoryMarkers();
                        renderedTerritoryRequest = requested;
                    } while (running.get() && territoryRenderRequests.get() != renderedTerritoryRequest);
                } finally {
                    pendingTerritoryRender.set(false);
                    if (running.get() && territoryRenderRequests.get() != renderedTerritoryRequest) {
                        scheduleTerritoryRender();
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {
            pendingTerritoryRender.set(false);
        }
    }

    private void scheduleWarRender() {
        if (!running.get()) return;
        warRenderRequests.incrementAndGet();
        if (!pendingWarRender.compareAndSet(false, true)) return;

        try {
            markerRenderer.execute(() -> {
                try {
                    do {
                        long requested = warRenderRequests.get();
                        if (running.get()) renderWarMarkers();
                        renderedWarRequest = requested;
                    } while (running.get() && warRenderRequests.get() != renderedWarRequest);
                } finally {
                    pendingWarRender.set(false);
                    if (running.get() && warRenderRequests.get() != renderedWarRequest) {
                        scheduleWarRender();
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {
            pendingWarRender.set(false);
        }
    }

    private void renderTerritoryMarkers() {
        if (!running.get()) return;
        TerritorySnapshot snapshot = territorySnapshot;

        for (BlueMapMap map : blueMap.getMaps()) {
            String dimension = dimensionFromWorldId(map.getWorld().getId());
            MarkerSet territorySet = markerSet(map, TERRITORY_MARKERS_ID, "Территории");
            MarkerSet coreSet = markerSet(map, CORE_MARKERS_ID, "CORE — защищённое ядро");
            MarkerSet frontierSet = markerSet(map, FRONTIER_MARKERS_ID, "FRONTIER — пограничные зоны");
            MarkerSet labelSet = markerSet(map, LABEL_MARKERS_ID, "Подписи карты");

            territorySet.getMarkers().clear();
            coreSet.getMarkers().clear();
            frontierSet.getMarkers().clear();
            labelSet.getMarkers().clear();

            float y = overlayY(dimension);
            List<TerritoryData> territoryLabelCandidates = new ArrayList<>();
            List<Area> allCoreAreas = new ArrayList<>();
            Map<Integer, List<Area>> frontierAreasByColor = new LinkedHashMap<>();

            for (TerritoryData territory : snapshot.territories()) {
                if (!territory.dimension().equals(dimension)) continue;

                addAreaMarkers(map, territorySet, "territory:" + territory.id(),
                        territory.name(), territory.areas(), territory.borderColor(),
                        territory.fillColor(), territory.personal() ? 0.0f : 0.32f, 3, y);

                if (territory.personal()) continue;

                // Match TerritoryMapRenderer: CORE edges are merged into one cyan layer,
                // while FRONTIER edges are merged separately for each side colour.
                allCoreAreas.addAll(territory.coreAreas());
                if (!territory.frontierAreas().isEmpty()) {
                    frontierAreasByColor.computeIfAbsent(
                            territory.borderColor() & 0x00FFFFFF,
                            ignored -> new ArrayList<>()
                    ).addAll(territory.frontierAreas());
                }

                // Player-owned team frontier zones have borders but no territory-name POI.
                if (!"PLAYER".equals(territory.type())
                        && !territory.areas().isEmpty()
                        && !territoryLabel(territory).isBlank()) {
                    territoryLabelCandidates.add(territory);
                }
            }

            addAreaMarkers(map, coreSet, "core:combined", "CORE",
                    allCoreAreas, 0x8FD8FF, 0x8FD8FF, 0.0f, 2, y);

            for (Map.Entry<Integer, List<Area>> entry : frontierAreasByColor.entrySet()) {
                String colorKey = String.format("%06X", entry.getKey());
                addAreaMarkers(map, frontierSet, "frontier:" + colorKey, "FRONTIER",
                        entry.getValue(), entry.getKey(), entry.getKey(), 0.0f, 2, y);
            }

            // Match the client renderer's label priority while keeping every contour.
            // List.sort is stable: equal-priority labels keep TerritoryStore's insertion order.
            territoryLabelCandidates.sort(
                    Comparator.comparingInt((TerritoryData territory) -> territoryLabelRank(territory.type()))
            );
            int territoryLabelCount = 0;
            for (TerritoryData territory : territoryLabelCandidates) {
                if (territoryLabelCount >= MAX_TERRITORY_LABELS_PER_MAP) break;
                String label = territoryLabel(territory);
                double[] center = territoryLabelCenter(territory);
                int fontSize = territoryLabelFontSize(territory, label);
                if (fontSize <= 0) continue;

                Vector3d position = new Vector3d(center[0], y, center[1]);
                int labelColor = territoryLabelColor(territory);
                boolean settlement = "CITY".equals(territory.type()) || "CAPITAL".equals(territory.type());

                if (settlement) {
                    // Settlement labels keep their existing near-zoom visibility window.
                    HtmlMarker marker = new HtmlMarker(
                            label,
                            position,
                            territoryTextHtml(label, labelColor, fontSize)
                    );
                    marker.setStyleClasses(List.of("vm-territory-text-label"));
                    marker.setAnchor(0, fontSize / 2);
                    marker.setMinDistance(1.0);
                    marker.setMaxDistance(SETTLEMENT_LABEL_MAX_DISTANCE);
                    labelSet.put("territory-label:" + territory.id(), marker);
                } else {
                    // HTML markers use screen pixels, so a single fixed-size label looks
                    // oversized when the camera zooms out. Swap through smaller variants
                    // as camera distance grows; at world view the label is only 4px high.
                    double[] minDistances = {1.0, 9_216.0, 18_432.0, 36_864.0};
                    double[] maxDistances = {9_216.0, 18_432.0, 36_864.0, GLOBAL_MARKER_MAX_DISTANCE};
                    double[] sizeScales = {1.0, 0.62, 0.36, 0.18};

                    for (int level = 0; level < sizeScales.length; level++) {
                        int scaledFontSize = Math.max(4, (int) Math.round(fontSize * sizeScales[level]));
                        HtmlMarker marker = new HtmlMarker(
                                label,
                                position,
                                territoryTextHtml(label, labelColor, scaledFontSize)
                        );
                        marker.setStyleClasses(List.of("vm-territory-text-label"));
                        marker.setAnchor(0, scaledFontSize / 2);
                        marker.setMinDistance(minDistances[level]);
                        marker.setMaxDistance(maxDistances[level]);
                        labelSet.put("territory-label:" + territory.id() + ":zoom-" + level, marker);
                    }
                }
                territoryLabelCount++;
            }

            int customLabelCount = 0;
            for (LabelData label : snapshot.labels()) {
                if (!label.dimension().equals(dimension) || customLabelCount >= MAX_CUSTOM_LABELS_PER_MAP) continue;

                // Admin-created text labels use the same no-wrap HTML renderer as territory
                // names. POIMarker's default label width can wrap Cyrillic text one character
                // per line, which is especially noticeable for long custom labels.
                int fontSize = 14;
                HtmlMarker marker = new HtmlMarker(
                        escapeHtml(label.text()),
                        new Vector3d(label.x(), y, label.z()),
                        territoryTextHtml(label.text(), label.color(), fontSize)
                );
                marker.setStyleClasses(List.of("vm-territory-text-label"));
                marker.setAnchor(0, fontSize / 2);
                marker.setMinDistance(1.0);
                marker.setMaxDistance(CUSTOM_LABEL_MAX_DISTANCE);
                labelSet.put("custom-label:" + label.id(), marker);
                customLabelCount++;
            }

        }
    }

    private void renderWarMarkers() {
        if (!running.get()) return;
        List<WarOverlay> wars = warSnapshot;
        TerritorySnapshot snapshot = territorySnapshot;
        for (BlueMapMap map : blueMap.getMaps()) {
            String dimension = dimensionFromWorldId(map.getWorld().getId());
            MarkerSet warSet = markerSet(map, WAR_MARKERS_ID, "Войны VMWar");
            warSet.getMarkers().clear();
            renderWars(map, warSet, wars, snapshot, dimension, overlayY(dimension));
        }
    }

    private void addAreaMarkers(
            BlueMapMap map,
            MarkerSet markerSet,
            String markerPrefix,
            String label,
            List<Area> areas,
            int borderColor,
            int fillColor,
            float fillAlpha,
            int lineWidth,
            float y
    ) {
        if (areas == null || areas.isEmpty()) return;
        List<Ring> rings = traceRectangleBoundaries(areas);
        if (rings.isEmpty()) {
            Logger.global.logWarning("Could not trace BlueMap territory contour for " + markerPrefix + ".");
            return;
        }

        List<Ring> outerRings = new ArrayList<>();
        List<Ring> holeRings = new ArrayList<>();
        for (Ring ring : rings) {
            if (ring.signedArea() >= 0.0) outerRings.add(ring);
            else holeRings.add(ring);
        }
        if (outerRings.isEmpty() && !holeRings.isEmpty()) {
            Ring largest = holeRings.stream()
                    .max(Comparator.comparingDouble(r -> Math.abs(r.signedArea())))
                    .orElseThrow();
            outerRings.add(new Ring(largest.points(), Math.abs(largest.signedArea())));
            holeRings.remove(largest);
        }

        int index = 0;
        for (Ring outer : outerRings) {
            ShapeMarker marker = new ShapeMarker(escapeHtml(label), toShape(outer), y);
            marker.setColors(new Color(borderColor, 1.0f), new Color(fillColor, fillAlpha));
            marker.setLineWidth(lineWidth);
            marker.setDepthTestEnabled(false);
            marker.setMinDistance(1.0);
            marker.setMaxDistance(GLOBAL_MARKER_MAX_DISTANCE);
            for (Ring hole : holeRings) {
                if (contains(outer.points(), hole.points().getFirst())) marker.getHoles().add(toShape(hole));
            }
            markerSet.put(markerPrefix + ":" + index++, marker);
        }
    }

    /**
     * Computes a readable screen-space label size from the territory's largest
     * contiguous rectangle. Very small claims are intentionally left unlabeled
     * rather than drawing text outside their borders.
     */
    private static int territoryLabelFontSize(TerritoryData territory, String label) {
        long shortestSideBlocks = 0L;
        for (Area area : territory.areas()) {
            long widthBlocks = ((long) area.maxX() - area.minX() + 1L) * 16L;
            long depthBlocks = ((long) area.maxZ() - area.minZ() + 1L) * 16L;
            shortestSideBlocks = Math.max(shortestSideBlocks, Math.min(widthBlocks, depthBlocks));
        }

        if (shortestSideBlocks <= 0L || label == null || label.isBlank()) return 0;
        double estimatedTextWidthPerFontPixel = Math.max(4.0, label.length() * 0.80);
        double fittingFontSize = shortestSideBlocks / estimatedTextWidthPerFontPixel;
        if (fittingFontSize < 7.0) return 0;
        return (int) Math.max(7.0, Math.min(24.0, Math.floor(fittingFontSize)));
    }

    /**
     * HTML map text is anchored at the territory center instead of using a POI
     * label bubble. Explicit no-wrap rules prevent the browser from stacking
     * Cyrillic characters vertically when the marker's default width is narrow.
     */
    private static String territoryTextHtml(String text, int color, int fontSize) {
        String safeColor = String.format("%06X", color & 0x00FFFFFF);
        return "<div style=\"display:inline-block;position:relative;transform:translateX(-50%);"
                + "height:" + fontSize + "px;white-space:nowrap;overflow:visible;word-break:keep-all;overflow-wrap:normal;"
                + "writing-mode:horizontal-tb;text-align:center;line-height:" + fontSize + "px;font-family:Arial,sans-serif;"
                + "font-size:" + fontSize + "px;font-weight:800;letter-spacing:0.02em;"
                + "color:#" + safeColor + ";text-shadow:0 1px 3px #000,0 0 5px #000;"
                + "pointer-events:none;user-select:none;\">"
                + escapeHtml(text)
                + "</div>";
    }

    private static int territoryLabelRank(String type) {
        return switch (type) {
            case "COUNTRY" -> 0;
            case "CAPITAL" -> 1;
            case "CITY" -> 2;
            default -> 3;
        };
    }

    private static String territoryLabel(TerritoryData territory) {
        String name = territory.name() == null ? "" : territory.name().replace('\r', ' ').replace('\n', ' ').trim();
        if (name.isBlank()) return "";

        if ("COUNTRY".equals(territory.type())) {
            String side = normalizeSide(territory.warSide());
            if (side == null) side = normalizeSide(territory.id());
            return switch (side == null ? "" : side) {
                case "europe" -> "ЕВРОПА";
                case "africa" -> "АФРИКА";
                case "avstralia" -> "АЗИЯ";
                default -> name.toUpperCase(java.util.Locale.ROOT);
            };
        }
        return name;
    }

    private static String normalizeSide(String side) {
        if (side == null || side.isBlank()) return null;
        String normalized = side.trim().toLowerCase(java.util.Locale.ROOT);
        if ("asia".equals(normalized) || "australia".equals(normalized)) normalized = "avstralia";
        return normalized;
    }

    private static boolean containsChunk(List<Area> areas, int x, int z) {
        for (Area area : areas) if (area.contains(x, z)) return true;
        return false;
    }

    private static double[] territoryLabelCenter(TerritoryData territory) {
        double weightedX = 0.0;
        double weightedZ = 0.0;
        double total = 0.0;
        for (Area area : territory.areas()) {
            double weight = Math.max(1.0, (double) area.chunkCount());
            weightedX += ((double) area.minX() + area.maxX() + 1.0) * 8.0 * weight;
            weightedZ += ((double) area.minZ() + area.maxZ() + 1.0) * 8.0 * weight;
            total += weight;
        }
        if (total <= 0.0) return new double[]{0.0, 0.0};
        double x = weightedX / total;
        double z = weightedZ / total;
        int chunkX = (int) Math.floor(x / 16.0);
        int chunkZ = (int) Math.floor(z / 16.0);
        if (containsChunk(territory.areas(), chunkX, chunkZ)) return new double[]{x, z};

        Area largest = territory.areas().stream()
                .max(Comparator.comparingLong(Area::chunkCount)).orElseThrow();
        return new double[]{
                ((double) largest.minX() + largest.maxX() + 1.0) * 8.0,
                ((double) largest.minZ() + largest.maxZ() + 1.0) * 8.0
        };
    }

    private void renderWars(
            BlueMapMap map,
            MarkerSet warSet,
            List<WarOverlay> wars,
            TerritorySnapshot snapshot,
            String dimension,
            float y
    ) {
        for (WarOverlay war : wars) {
            if (!war.dimension().equals(dimension) || war.chunks().isEmpty()) continue;
            boolean active = "ACTIVE".equals(war.state());
            int accent = active ? 0xFF3B30 : 0xFFB020;
            int attackerColor = sideColor(snapshot, war.attacker());
            String attacker = sideDisplayName(snapshot, war.attacker());
            String defender = sideDisplayName(snapshot, war.defender());
            String phase = active ? "АКТИВНАЯ ВОЙНА" : "ПОДГОТОВКА К ВОЙНЕ";
            String label = attacker + " → " + defender + " · " + phase + " · " + Math.round(war.progress()) + "%";

            List<Ring> rings = traceCellBoundaries(war.chunks());
            if (!rings.isEmpty()) {
                List<Ring> outerRings = new ArrayList<>();
                List<Ring> holeRings = new ArrayList<>();
                for (Ring ring : rings) {
                    if (ring.signedArea() >= 0.0) outerRings.add(ring);
                    else holeRings.add(ring);
                }
                if (outerRings.isEmpty() && !holeRings.isEmpty()) {
                    Ring largest = holeRings.stream()
                            .max(Comparator.comparingDouble(r -> Math.abs(r.signedArea())))
                            .orElseThrow();
                    outerRings.add(new Ring(largest.points(), Math.abs(largest.signedArea())));
                    holeRings.remove(largest);
                }

                int index = 0;
                for (Ring outer : outerRings) {
                    ShapeMarker border = new ShapeMarker(escapeHtml(label), toShape(outer), y);
                    // The attacker's configured side colour ties the war sector to the same
                    // country palette used by Territory Map; the interior accent distinguishes phase.
                    border.setColors(new Color(attackerColor, 1.0f), new Color(accent, 0.16f));
                    border.setLineWidth(4);
                    border.setDepthTestEnabled(false);
                    border.setMinDistance(1.0);
                    border.setMaxDistance(GLOBAL_MARKER_MAX_DISTANCE);
                    for (Ring hole : holeRings) {
                        if (contains(outer.points(), hole.points().getFirst())) border.getHoles().add(toShape(hole));
                    }
                    warSet.put("war:" + war.id() + ":sector:" + index++, border);
                }
            }

            String warDetail = label + "\nСектор: " + war.chunks().size() + " чанков"
                    + "\nЦель: " + war.targetX() + ", " + war.targetZ();
            POIMarker warMarker = new POIMarker(
                    escapeHtml(label),
                    new Vector3d(((double) war.targetX() + 0.5) * 16.0, y,
                            ((double) war.targetZ() + 0.5) * 16.0)
            );
            warMarker.setDetail(colorLabelHtml(warDetail, accent));
            warMarker.setStyleClasses(List.of("vm-territory-label"));
            warMarker.setMinDistance(1.0);
            warMarker.setMaxDistance(GLOBAL_MARKER_MAX_DISTANCE);
            warSet.put("war:" + war.id() + ":label", warMarker);
        }
    }

    private static String sideDisplayName(TerritorySnapshot snapshot, String side) {
        if (side != null && side.startsWith("vmwp_")) return "ЛИЧНАЯ ТЕРРИТОРИЯ";
        String normalized = normalizeSide(side);
        if (normalized != null) {
            for (TerritoryData territory : snapshot.territories()) {
                if ("COUNTRY".equals(territory.type()) && normalized.equals(normalizeSide(territory.warSide()))) {
                    String label = territoryLabel(territory);
                    if (!label.isBlank()) return label;
                }
            }
        }
        return switch (normalized == null ? "" : normalized) {
            case "europe" -> "ЕВРОПА";
            case "africa" -> "АФРИКА";
            case "avstralia" -> "АЗИЯ";
            default -> side == null ? "НЕИЗВЕСТНАЯ СТОРОНА" : side;
        };
    }

    private static int sideColor(TerritorySnapshot snapshot, String side) {
        String normalized = normalizeSide(side);
        if (normalized != null) {
            for (TerritoryData territory : snapshot.territories()) {
                if (!"COUNTRY".equals(territory.type())) continue;
                String territorySide = normalizeSide(territory.warSide());
                if (territorySide == null) territorySide = normalizeSide(territory.id());
                if (normalized.equals(territorySide)) return territory.sideBorderColor();
            }
        }
        return 0xFFB020;
    }

    private static List<Ring> traceRectangleBoundaries(List<Area> areas) {
        if (areas == null || areas.isEmpty()) return List.of();

        if (areas.size() == 1) {
            Area area = areas.getFirst();
            List<Vertex> points = List.of(
                    new Vertex(area.minX(), area.minZ()),
                    new Vertex(area.maxX() + 1, area.minZ()),
                    new Vertex(area.maxX() + 1, area.maxZ() + 1),
                    new Vertex(area.minX(), area.maxZ() + 1)
            );
            return List.of(new Ring(points, signedArea(points)));
        }

        Set<Edge> remaining = new HashSet<>();
        long processedEdges = 0;
        for (Area area : areas) {
            long minX = area.minX();
            long minZ = area.minZ();
            long maxX = (long) area.maxX() + 1L;
            long maxZ = (long) area.maxZ() + 1L;
            long width = maxX - minX;
            long depth = maxZ - minZ;
            processedEdges += 2L * (width + depth);
            if (processedEdges > 10_000_000L) {
                Logger.global.logWarning("VM territory map: territory boundary input is too complex; skipped one territory.");
                return List.of();
            }

            for (long x = minX; x < maxX; x++) {
                toggleBoundaryEdge(remaining, new Edge(
                        new Vertex((int) x, (int) minZ),
                        new Vertex((int) (x + 1L), (int) minZ)
                ));
                toggleBoundaryEdge(remaining, new Edge(
                        new Vertex((int) (x + 1L), (int) maxZ),
                        new Vertex((int) x, (int) maxZ)
                ));
            }

            for (long z = minZ; z < maxZ; z++) {
                toggleBoundaryEdge(remaining, new Edge(
                        new Vertex((int) maxX, (int) z),
                        new Vertex((int) maxX, (int) (z + 1L))
                ));
                toggleBoundaryEdge(remaining, new Edge(
                        new Vertex((int) minX, (int) (z + 1L)),
                        new Vertex((int) minX, (int) z)
                ));
            }

            if (remaining.size() > MAX_BOUNDARY_EDGES) {
                Logger.global.logWarning("VM territory map: merged territory boundary exceeds the edge safety limit; skipped one territory.");
                return List.of();
            }
        }

        Map<Vertex, List<Edge>> outgoing = new HashMap<>();
        for (Edge edge : remaining) {
            outgoing.computeIfAbsent(edge.from(), ignored -> new ArrayList<>(2)).add(edge);
        }
        return traceEdgeSet(outgoing, remaining);
    }

    private static void toggleBoundaryEdge(Set<Edge> edges, Edge edge) {
        Edge reverse = new Edge(edge.to(), edge.from());
        if (!edges.remove(reverse)) edges.add(edge);
    }

    private static List<Ring> traceEdgeSet(Map<Vertex, List<Edge>> outgoing, Set<Edge> remaining) {
        List<Ring> rings = new ArrayList<>();
        while (!remaining.isEmpty()) {
            Edge first = remaining.iterator().next();
            List<Vertex> points = new ArrayList<>();
            points.add(first.from());
            Edge current = first;
            int guard = 0;

            while (true) {
                if (!remaining.remove(current)) break;
                points.add(current.to());
                if (current.to().equals(first.from())) break;
                if (++guard > MAX_BOUNDARY_EDGES) return List.of();

                List<Edge> candidates = outgoing.getOrDefault(current.to(), List.of()).stream()
                        .filter(remaining::contains)
                        .toList();
                if (candidates.isEmpty()) break;
                current = chooseNext(current, candidates);
            }

            if (points.size() < 4 || !points.getFirst().equals(points.getLast())) continue;
            points.removeLast();
            points = simplify(points);
            if (points.size() >= 3) rings.add(new Ring(List.copyOf(points), signedArea(points)));
        }

        return rings;
    }

    private static List<Ring> traceCellBoundaries(Set<Cell> cells) {
        Map<Vertex, List<Edge>> outgoing = new HashMap<>();
        Set<Edge> remaining = new HashSet<>();

        for (Cell cell : cells) {
            int x = cell.x();
            int z = cell.z();

            if (!cells.contains(new Cell(x, z - 1))) addEdge(new Edge(new Vertex(x, z), new Vertex(x + 1, z)), outgoing, remaining);
            if (!cells.contains(new Cell(x + 1, z))) addEdge(new Edge(new Vertex(x + 1, z), new Vertex(x + 1, z + 1)), outgoing, remaining);
            if (!cells.contains(new Cell(x, z + 1))) addEdge(new Edge(new Vertex(x + 1, z + 1), new Vertex(x, z + 1)), outgoing, remaining);
            if (!cells.contains(new Cell(x - 1, z))) addEdge(new Edge(new Vertex(x, z + 1), new Vertex(x, z)), outgoing, remaining);

            if (remaining.size() > MAX_BOUNDARY_EDGES) {
                Logger.global.logWarning("VM territory map: war sector outline exceeds the boundary edge safety limit; skipped one war outline.");
                return List.of();
            }
        }

        List<Ring> rings = new ArrayList<>();
        while (!remaining.isEmpty()) {
            Edge first = remaining.iterator().next();
            List<Vertex> points = new ArrayList<>();
            points.add(first.from());
            Edge current = first;
            int guard = 0;

            while (true) {
                if (!remaining.remove(current)) break;
                points.add(current.to());
                if (current.to().equals(first.from())) break;
                if (++guard > MAX_BOUNDARY_EDGES) return List.of();

                List<Edge> candidates = outgoing.getOrDefault(current.to(), List.of()).stream()
                        .filter(remaining::contains)
                        .toList();
                if (candidates.isEmpty()) break;
                current = chooseNext(current, candidates);
            }

            if (points.size() < 4 || !points.getFirst().equals(points.getLast())) continue;
            points.removeLast();
            points = simplify(points);
            if (points.size() >= 3) rings.add(new Ring(List.copyOf(points), signedArea(points)));
        }

        return rings;
    }

    private static void addEdge(Edge edge, Map<Vertex, List<Edge>> outgoing, Set<Edge> remaining) {
        outgoing.computeIfAbsent(edge.from(), ignored -> new ArrayList<>(2)).add(edge);
        remaining.add(edge);
    }

    private static Edge chooseNext(Edge previous, List<Edge> candidates) {
        int incoming = direction(previous);
        int[] preference = {(incoming + 1) & 3, incoming, (incoming + 3) & 3, (incoming + 2) & 3};
        for (int direction : preference) {
            for (Edge candidate : candidates) {
                if (direction(candidate) == direction) return candidate;
            }
        }
        return candidates.getFirst();
    }

    // 0=east, 1=south, 2=west, 3=north on the Minecraft X/Z map plane.
    private static int direction(Edge edge) {
        int dx = Integer.compare(edge.to().x(), edge.from().x());
        int dz = Integer.compare(edge.to().z(), edge.from().z());
        if (dx > 0 && dz == 0) return 0;
        if (dx == 0 && dz > 0) return 1;
        if (dx < 0 && dz == 0) return 2;
        if (dx == 0 && dz < 0) return 3;
        throw new IllegalArgumentException("Invalid non-axis-aligned claim boundary edge.");
    }

    private static List<Vertex> simplify(List<Vertex> input) {
        if (input.size() < 4) return input;
        List<Vertex> points = new ArrayList<>(input);
        boolean changed;
        do {
            changed = false;
            for (int i = 0; i < points.size() && points.size() >= 3; i++) {
                Vertex a = points.get(Math.floorMod(i - 1, points.size()));
                Vertex b = points.get(i);
                Vertex c = points.get((i + 1) % points.size());
                long cross = (long) (b.x() - a.x()) * (c.z() - b.z())
                        - (long) (b.z() - a.z()) * (c.x() - b.x());
                if (cross == 0) {
                    points.remove(i);
                    changed = true;
                    break;
                }
            }
        } while (changed);
        return points;
    }

    private static double signedArea(List<Vertex> points) {
        long area = 0;
        for (int i = 0; i < points.size(); i++) {
            Vertex a = points.get(i);
            Vertex b = points.get((i + 1) % points.size());
            area += (long) a.x() * b.z() - (long) b.x() * a.z();
        }
        return area / 2.0;
    }

    private static Shape toShape(Ring ring) {
        List<Vector2d> points = new ArrayList<>(ring.points().size());
        for (Vertex vertex : ring.points()) {
            points.add(new Vector2d((double) vertex.x() * 16.0, (double) vertex.z() * 16.0));
        }
        return new Shape(points);
    }

    private static double[] centerOfBounds(List<Vertex> points) {
        int minX = Integer.MAX_VALUE;
        int minZ = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxZ = Integer.MIN_VALUE;
        for (Vertex point : points) {
            minX = Math.min(minX, point.x());
            minZ = Math.min(minZ, point.z());
            maxX = Math.max(maxX, point.x());
            maxZ = Math.max(maxZ, point.z());
        }
        return new double[]{(minX + maxX) * 0.5, (minZ + maxZ) * 0.5};
    }

    private static boolean contains(List<Vertex> polygon, Vertex point) {
        boolean inside = false;
        for (int i = 0, j = polygon.size() - 1; i < polygon.size(); j = i++) {
            Vertex a = polygon.get(i);
            Vertex b = polygon.get(j);
            boolean intersects = ((a.z() > point.z()) != (b.z() > point.z()))
                    && (point.x() < (double) (b.x() - a.x()) * (point.z() - a.z()) / (b.z() - a.z()) + a.x());
            if (intersects) inside = !inside;
        }
        return inside;
    }


    private MarkerSet markerSet(BlueMapMap map, String id, String label) {
        return map.getMarkerSets().computeIfAbsent(id, ignored -> new MarkerSet(label, true, false));
    }

    private static String dimensionFromWorldId(String worldId) {
        int separator = worldId.lastIndexOf('#');
        return separator >= 0 ? worldId.substring(separator + 1) : worldId;
    }

    private float overlayY(String dimension) {
        return overlayHeights.getOrDefault(dimension, 64.0f);
    }

    private static String escapeHtml(String text) {
        return text
                .replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;")
                .replace("'", "&#39;");
    }

    private static int territoryLabelColor(TerritoryData territory) {
        return switch (territory.type()) {
            case "COUNTRY" -> lighten(territory.fillColor());
            case "CITY" -> 0x8BD3FF;
            case "CAPITAL" -> 0xFFD166;
            default -> territory.borderColor();
        };
    }

    private static int lighten(int rgb) {
        int red = ((rgb >> 16) & 0xFF);
        int green = ((rgb >> 8) & 0xFF);
        int blue = rgb & 0xFF;
        red = (red + 255) / 2;
        green = (green + 255) / 2;
        blue = (blue + 255) / 2;
        return (red << 16) | (green << 8) | blue;
    }

    /**
     * BlueMap renders POI details as HTML. Only trusted, locally generated color
     * markup is inserted; every name/label comes from server data and is escaped.
     */
    private static String colorLabelHtml(String text, int color) {
        String safeColor = String.format("%06X", color & 0x00FFFFFF);
        return "<span style=\"color:#" + safeColor
                + ";text-shadow:1px 1px 2px #000, -1px -1px 2px #000;\">"
                + escapeHtml(text).replace("\r\n", "<br>").replace("\n", "<br>").replace("\r", "<br>")
                + "</span>";
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) return;

        WatchService territoryWatcher = territoryWatchService;
        territoryWatchService = null;
        if (territoryWatcher != null) {
            try { territoryWatcher.close(); } catch (IOException ignored) { }
        }
        WatchService warsWatcher = warWatchService;
        warWatchService = null;
        if (warsWatcher != null) {
            try { warsWatcher.close(); } catch (IOException ignored) { }
        }

        Thread territoryThread = territoryWatchThread;
        territoryWatchThread = null;
        if (territoryThread != null) territoryThread.interrupt();
        Thread warsThread = warWatchThread;
        warWatchThread = null;
        if (warsThread != null) warsThread.interrupt();

        markerRenderer.shutdownNow();
        try {
            if (!markerRenderer.awaitTermination(5, TimeUnit.SECONDS)) {
                Logger.global.logWarning("VM territory map marker renderer did not stop within 5 seconds.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }

        territorySnapshot = TerritorySnapshot.empty();
        diskSnapshot = TerritorySnapshot.empty();
        warSnapshot = List.of();
        apiSnapshotJson = null;
        apiRevisionSupplier = null;
        apiSnapshotSupplier = null;
        overlayHeights.clear();
    }
}
