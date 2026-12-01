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
import com.flowpowered.math.vector.Vector2i;
import com.flowpowered.math.vector.Vector3d;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import de.bluecolored.bluemap.api.AssetStorage;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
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

import java.io.IOException;
import java.io.OutputStream;
import java.util.function.BiConsumer;
import java.nio.charset.StandardCharsets;
import java.nio.file.ClosedWatchServiceException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.TimeUnit;

import static java.nio.file.StandardWatchEventKinds.ENTRY_CREATE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_DELETE;
import static java.nio.file.StandardWatchEventKinds.ENTRY_MODIFY;

/**
 * Publishes the server's territory data as native BlueMap markers.
 *
 * Sources:
 * - territory_map: editable territories and independent text labels saved in the world data folder.
 * - Open Parties and Claims: player/party chunk claims, read from the public server API.
 *
 * This runs on the server side. Browser viewers do not need Xaero or any client mod.
 */
final class TerritoryWebMapIntegration implements AutoCloseable {

    private static final String TERRITORY_MARKERS_ID = "vm-territories";
    private static final String CLAIM_MARKERS_ID = "vm-player-claims";
    private static final String LABEL_MARKERS_ID = "vm-map-labels";
    private static final String WAR_MARKERS_ID = "vm-active-wars";
    private static final long MAX_TERRITORY_FILE_BYTES = 128L * 1024L * 1024L;
    private static final int MAX_BOUNDARY_EDGES = 600_000;

    private final MinecraftServer server;
    private final BlueMapAPI blueMap;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Map<String, List<ClaimData>> claimsByDimension = new ConcurrentHashMap<>();
    private final Map<String, String> iconUrlsByDimensionAndColor = new HashMap<>();
    private final Map<String, Float> overlayHeights = new ConcurrentHashMap<>();
    private final AtomicBoolean pendingWarRender = new AtomicBoolean(false);
    private final Map<String, AtomicLong> claimRevisions = new ConcurrentHashMap<>();
    private final Set<String> pendingClaimRenders = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean pendingTerritoryRender = new AtomicBoolean(false);
    private final ExecutorService markerRenderer = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "BlueMap-VM-Territory-Renderer");
        thread.setDaemon(true);
        return thread;
    });

    private volatile TerritorySnapshot territorySnapshot = TerritorySnapshot.empty();
    private volatile Path territoryFile;
    private volatile Path warFile;
    private volatile WatchService warWatchService;
    private volatile Thread warWatchThread;
    private volatile WatchService watchService;
    private volatile Thread watchThread;
    private AutoCloseable openPacProvider;

    private record Area(int minX, int minZ, int maxX, int maxZ) {
    }

    private record TerritoryData(
            String id,
            String name,
            String dimension,
            int fillColor,
            int borderColor,
            List<Area> areas
    ) {
    }

    private record LabelData(String id, String text, String dimension, int x, int z, int color) {
    }

    private record TerritorySnapshot(List<TerritoryData> territories, List<LabelData> labels) {
        static TerritorySnapshot empty() {
            return new TerritorySnapshot(List.of(), List.of());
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

    private record ClaimGroupKey(String ownerId, int subConfigIndex, String displayName, int color) {
    }

    private record ClaimData(int chunkX, int chunkZ, String ownerId, int subConfigIndex, String displayName, int color) {
    }

    private record WarOverlay(
            String id,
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
        startTerritoryFileWatcher();
        startWarFileWatcher();

        if (FabricLoader.getInstance().isModLoaded("openpartiesandclaims")) {
            try {
                // Keep OPaC's classes isolated from this class so BlueMap still runs
                // when OPaC is not installed.
                Class<?> providerType = Class.forName(
                        "de.bluecolored.bluemap.fabric.OpenPacTerritoryProvider",
                        true,
                        getClass().getClassLoader()
                );
                java.lang.reflect.Constructor<?> constructor = providerType.getDeclaredConstructor(
                        MinecraftServer.class,
                        BiConsumer.class
                );
                constructor.setAccessible(true);
                BiConsumer<String, List<?>> callback = this::onClaimsUpdated;
                Object provider = constructor.newInstance(server, callback);
                java.lang.reflect.Method startMethod = providerType.getDeclaredMethod("start");
                startMethod.setAccessible(true);
                startMethod.invoke(provider);
                openPacProvider = (AutoCloseable) provider;
            } catch (Throwable error) {
                Logger.global.logError("VM territory map: could not connect to Open Parties and Claims.", error);
                openPacProvider = null;
            }
        } else {
            Logger.global.logInfo("VM territory map: Open Parties and Claims is not installed; custom territories and labels will still be shown.");
        }

        scheduleTerritoryRender();
        scheduleWarRender();
        for (String dimension : claimsByDimension.keySet()) {
            scheduleClaimsRender(dimension);
        }

        Logger.global.logInfo("VM territory map integration enabled.");
    }

    private void startWarFileWatcher() {
        Path warDirectory = server.getWorldPath(LevelResource.ROOT)
                .resolve("customclaims")
                .resolve("war");
        warFile = warDirectory.resolve("active-wars.dat");

        try {
            Files.createDirectories(warDirectory);
            loadWarFile();
            warWatchService = FileSystems.getDefault().newWatchService();
            warDirectory.register(warWatchService, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);
            warWatchThread = new Thread(this::watchWarFile, "BlueMap-VM-War-File-Watcher");
            warWatchThread.setDaemon(true);
            warWatchThread.start();
        } catch (IOException error) {
            Logger.global.logError("VM territory map: failed to watch " + warFile, error);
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

                // WarStorage writes the complete list in one operation. Debounce the
                // filesystem event so a partially written line is never rendered.
                Thread.sleep(120L);
                List<WarOverlay> parsed = readWarFile();
                if (parsed != null) {
                    server.execute(() -> {
                        if (!running.get()) return;
                        warSnapshot = parsed;
                        scheduleWarRender();
                    });
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (ClosedWatchServiceException closed) {
                break;
            } catch (Throwable error) {
                if (running.get()) Logger.global.logError("VM territory map: error while watching active wars.", error);
            }
        }
    }

    private volatile List<WarOverlay> warSnapshot = List.of();

    private void loadWarFile() {
        List<WarOverlay> parsed = readWarFile();
        if (parsed != null) warSnapshot = parsed;
    }

    private List<WarOverlay> readWarFile() {
        Path file = warFile;
        if (file == null || !Files.exists(file)) return List.of();

        try {
            long bytes = Files.size(file);
            if (bytes > 64L * 1024L * 1024L) throw new IOException("Active wars file exceeds the 64 MiB safety limit.");
            List<WarOverlay> result = new ArrayList<>();
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    String[] fields = line.split("\\|", -1);
                    // Older WarData versions stored only the target chunk; current versions
                    // append the full conquest sector in field 19 (zero-based).
                    if (fields.length < 12) continue;

                    String state = fields[6];
                    if (!"ACTIVE".equals(state) && !"PREPARING".equals(state)) continue;

                    String dimension = decodeBase64(fields[3]);
                    int targetX = Integer.parseInt(fields[4]);
                    int targetZ = Integer.parseInt(fields[5]);
                    if (Math.abs((long) targetX) > 1_000_000L || Math.abs((long) targetZ) > 1_000_000L) continue;
                    double progress = Math.max(0.0, Math.min(100.0, Double.parseDouble(fields[7])));
                    String sector = fields.length >= 20 ? decodeBase64(fields[19]) : "";

                    Set<Cell> chunks = new HashSet<>();
                    for (String item : sector.split(";")) {
                        if (item.isBlank()) continue;
                        String[] coordinates = item.split(",", 2);
                        if (coordinates.length != 2) continue;
                        int x = Integer.parseInt(coordinates[0]);
                        int z = Integer.parseInt(coordinates[1]);
                        if (Math.abs((long) x) <= 1_000_000L && Math.abs((long) z) <= 1_000_000L) {
                            chunks.add(new Cell(x, z));
                        }
                        if (chunks.size() >= 200_000) break;
                    }
                    if (chunks.isEmpty()) chunks.add(new Cell(targetX, targetZ));
                    if (!dimension.isBlank()) {
                        result.add(new WarOverlay(fields[0], dimension, state, progress, targetX, targetZ, Set.copyOf(chunks)));
                    }
                } catch (RuntimeException malformedLine) {
                    Logger.global.logWarning("VM territory map: skipped one malformed active-war entry.");
                }
            }
            return List.copyOf(result);
        } catch (IOException error) {
            Logger.global.logError("VM territory map: could not read " + file + "; keeping the last valid war snapshot.", error);
            return null;
        }
    }

    private static String decodeBase64(String value) {
        if (value == null || value.isBlank()) return "";
        return new String(java.util.Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
    }

    private void startTerritoryFileWatcher() {
        Path dataDirectory = server.getWorldPath(LevelResource.ROOT)
                .resolve("data")
                .resolve("territorymap");

        territoryFile = dataDirectory.resolve("territories.json");

        try {
            Files.createDirectories(dataDirectory);
            loadTerritoryFile();
            watchService = FileSystems.getDefault().newWatchService();
            dataDirectory.register(watchService, ENTRY_CREATE, ENTRY_MODIFY, ENTRY_DELETE);

            watchThread = new Thread(this::watchTerritoryFile, "BlueMap-Territory-File-Watcher");
            watchThread.setDaemon(true);
            watchThread.start();
        } catch (IOException error) {
            Logger.global.logError("VM territory map: failed to watch " + territoryFile, error);
        }
    }

    private void watchTerritoryFile() {
        while (running.get()) {
            try {
                WatchKey key = watchService.take();
                boolean changed = false;

                for (var event : key.pollEvents()) {
                    Object context = event.context();
                    if (context instanceof Path path && path.getFileName().equals(territoryFile.getFileName())) {
                        changed = true;
                    }
                }

                if (!key.reset()) break;
                if (!changed) continue;

                // TerritoryStore persists by writing a temporary file and atomically replacing
                // territories.json. A short debounce waits for that replacement to complete.
                Thread.sleep(180L);
                TerritorySnapshot parsed = readTerritoryFile();
                if (parsed != null) {
                    server.execute(() -> {
                        if (!running.get()) return;
                        territorySnapshot = parsed;
                        scheduleTerritoryRender();
                    });
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (ClosedWatchServiceException closed) {
                break;
            } catch (Throwable error) {
                if (running.get()) {
                    Logger.global.logError("VM territory map: error while watching territory data.", error);
                }
            }
        }
    }

    private void loadTerritoryFile() {
        TerritorySnapshot parsed = readTerritoryFile();
        if (parsed != null) territorySnapshot = parsed;
    }

    private TerritorySnapshot readTerritoryFile() {
        Path file = territoryFile;
        if (file == null || !Files.exists(file)) return TerritorySnapshot.empty();

        try {
            long size = Files.size(file);
            if (size > MAX_TERRITORY_FILE_BYTES) {
                throw new IOException("Territory data exceeds the 128 MiB safety limit.");
            }
            String json = Files.readString(file, StandardCharsets.UTF_8);
            return decodeTerritorySnapshot(json);
        } catch (Exception error) {
            Logger.global.logError("VM territory map: could not read " + file + "; keeping the last valid snapshot.", error);
            return null;
        }
    }

    private static TerritorySnapshot decodeTerritorySnapshot(String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        List<TerritoryData> territories = new ArrayList<>();
        List<LabelData> labels = new ArrayList<>();

        JsonArray territoryArray = root.getAsJsonArray("territories");
        if (territoryArray != null) {
            for (JsonElement element : territoryArray) {
                JsonObject item = element.getAsJsonObject();
                String id = stringValue(item, "id", "");
                String name = stringValue(item, "name", id);
                String dimension = stringValue(item, "dimension", "minecraft:overworld");
                int legacyColor = parseColor(stringValue(item, "color", "#42A85A"), 0x42A85A);
                int fillColor = parseColor(stringValue(item, "fillColor", null), legacyColor);
                int borderColor = parseColor(stringValue(item, "borderColor", null), fillColor);

                List<Area> areas = new ArrayList<>();
                JsonArray areaArray = item.getAsJsonArray("areas");
                if (areaArray != null) {
                    for (JsonElement areaElement : areaArray) {
                        JsonObject area = areaElement.getAsJsonObject();
                        int minX = intValue(area, "minX", 0);
                        int minZ = intValue(area, "minZ", 0);
                        int maxX = intValue(area, "maxX", minX);
                        int maxZ = intValue(area, "maxZ", minZ);
                        boolean validCoordinates = Math.abs((long) minX) <= 1_000_000L
                                && Math.abs((long) maxX) <= 1_000_000L
                                && Math.abs((long) minZ) <= 1_000_000L
                                && Math.abs((long) maxZ) <= 1_000_000L;
                        if (validCoordinates && minX <= maxX && minZ <= maxZ) {
                            areas.add(new Area(minX, minZ, maxX, maxZ));
                        }
                    }
                }

                if (!id.isBlank() && !dimension.isBlank() && !areas.isEmpty()) {
                    territories.add(new TerritoryData(id, name, dimension, fillColor, borderColor, List.copyOf(areas)));
                }
            }
        }

        JsonArray labelArray = root.getAsJsonArray("labels");
        if (labelArray != null) {
            for (JsonElement element : labelArray) {
                JsonObject item = element.getAsJsonObject();
                String id = stringValue(item, "id", "");
                String text = stringValue(item, "text", "");
                String dimension = stringValue(item, "dimension", "minecraft:overworld");
                int x = intValue(item, "x", 0);
                int z = intValue(item, "z", 0);
                int color = parseColor(stringValue(item, "color", "#FFFFFF"), 0xFFFFFF);

                if (!id.isBlank() && !text.isBlank() && !dimension.isBlank()) {
                    labels.add(new LabelData(id, text, dimension, x, z, color));
                }
            }
        }

        return new TerritorySnapshot(List.copyOf(territories), List.copyOf(labels));
    }

    private static String stringValue(JsonObject object, String key, String fallback) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : fallback;
    }

    private static int intValue(JsonObject object, String key, int fallback) {
        return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsInt() : fallback;
    }

    private static int parseColor(String value, int fallback) {
        if (value == null || value.isBlank()) return fallback;
        String normalized = value.trim().replace("#", "");
        if (normalized.startsWith("0x") || normalized.startsWith("0X")) {
            normalized = normalized.substring(2);
        }
        if (!normalized.matches("[0-9a-fA-F]{6}")) return fallback;
        return Integer.parseInt(normalized, 16) & 0x00FFFFFF;
    }

    private void onClaimsUpdated(String dimension, List<?> rawClaims) {
        if (!running.get()) return;

        List<ClaimData> claims = new ArrayList<>(rawClaims.size());
        for (Object rawClaim : rawClaims) {
            claims.add(new ClaimData(
                    recordInt(rawClaim, "chunkX"),
                    recordInt(rawClaim, "chunkZ"),
                    recordString(rawClaim, "ownerId"),
                    recordInt(rawClaim, "subConfigIndex"),
                    recordString(rawClaim, "displayName"),
                    recordInt(rawClaim, "color")
            ));
        }

        claimsByDimension.put(dimension, List.copyOf(claims));
        claimRevisions.computeIfAbsent(dimension, ignored -> new AtomicLong()).incrementAndGet();
        scheduleClaimsRender(dimension);
    }

    private static Object recordValue(Object record, String component) {
        try {
            java.lang.reflect.Method accessor = record.getClass().getDeclaredMethod(component);
            accessor.setAccessible(true);
            return accessor.invoke(record);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Could not read Open Parties and Claims data component '" + component + "'.", error);
        }
    }

    private static int recordInt(Object record, String component) {
        return ((Number) recordValue(record, component)).intValue();
    }

    private static String recordString(Object record, String component) {
        return (String) recordValue(record, component);
    }

    private void cacheOverlayHeights() {
        for (ServerLevel level : server.getAllLevels()) {
            String dimension = level.dimension().identifier().toString();
            overlayHeights.put(dimension, level.getMaxY() + 1.0f);
        }
    }

    private void scheduleTerritoryRender() {
        if (!running.get() || !pendingTerritoryRender.compareAndSet(false, true)) return;
        try {
            markerRenderer.execute(() -> {
                pendingTerritoryRender.set(false);
                if (running.get()) renderTerritoryMaps();
            });
        } catch (RejectedExecutionException ignored) {
            pendingTerritoryRender.set(false);
        }
    }

    private void scheduleClaimsRender(String dimension) {
        if (!running.get() || !pendingClaimRenders.add(dimension)) return;
        try {
            markerRenderer.execute(() -> {
                long revision = claimRevisions.computeIfAbsent(dimension, ignored -> new AtomicLong()).get();
                try {
                    if (running.get()) renderClaimsForDimension(dimension);
                } finally {
                    pendingClaimRenders.remove(dimension);
                    if (running.get()) {
                        AtomicLong latestRevision = claimRevisions.get(dimension);
                        if (latestRevision != null && latestRevision.get() != revision) {
                            scheduleClaimsRender(dimension);
                        }
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {
            pendingClaimRenders.remove(dimension);
        }
    }

    private void scheduleWarRender() {
        if (!running.get() || !pendingWarRender.compareAndSet(false, true)) return;
        try {
            markerRenderer.execute(() -> {
                pendingWarRender.set(false);
                if (running.get()) renderWarMaps();
            });
        } catch (RejectedExecutionException ignored) {
            pendingWarRender.set(false);
        }
    }

    private void renderWarMaps() {
        if (!running.get()) return;
        List<WarOverlay> wars = warSnapshot;
        for (BlueMapMap map : blueMap.getMaps()) {
            String dimension = dimensionFromWorldId(map.getWorld().getId());
            MarkerSet warSet = markerSet(map, WAR_MARKERS_ID, "Войны");
            warSet.getMarkers().clear();

            float y = overlayY(dimension);
            for (WarOverlay war : wars) {
                if (!war.dimension().equals(dimension)) continue;

                List<Ring> rings = traceCellBoundaries(war.chunks());
                if (rings.isEmpty()) continue;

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

                int color = "ACTIVE".equals(war.state()) ? 0xFF3B30 : 0xFFB020;
                String phase = "ACTIVE".equals(war.state()) ? "АКТИВНАЯ ВОЙНА" : "ПОДГОТОВКА К ВОЙНЕ";
                String label = phase + " · " + Math.round(war.progress()) + "%";
                int component = 0;
                for (Ring outer : outerRings) {
                    ShapeMarker border = new ShapeMarker(label, toShape(outer), y);
                    border.setColors(new Color(color, 1.0f), new Color(color, 0.24f));
                    border.setLineWidth(4);
                    border.setDepthTestEnabled(false);
                    for (Ring hole : holeRings) {
                        if (contains(outer.points(), hole.points().getFirst())) border.getHoles().add(toShape(hole));
                    }
                    warSet.put("war:" + war.id() + ":sector:" + component++, border);
                }

                double targetX = ((double) war.targetX() + 0.5) * 16.0;
                double targetZ = ((double) war.targetZ() + 0.5) * 16.0;
                POIMarker warLabel = new POIMarker(
                        escapeHtml(label),
                        new Vector3d(targetX, y, targetZ),
                        colorIcon(map, color),
                        new Vector2i(16, 16)
                );
                warLabel.setDetail(escapeHtml(label + "\nЧанков в секторе: " + war.chunks().size()
                        + "\nЦель: " + war.targetX() + ", " + war.targetZ()));
                warLabel.setStyleClasses(List.of("vm-territory-label"));
                warSet.put("war:" + war.id() + ":label", warLabel);
            }
        }
    }

    private void renderTerritoryMaps() {
        if (!running.get()) return;

        TerritorySnapshot snapshot = territorySnapshot;
        for (BlueMapMap map : blueMap.getMaps()) {
            String dimension = dimensionFromWorldId(map.getWorld().getId());
            MarkerSet territorySet = markerSet(map, TERRITORY_MARKERS_ID, "Территории сервера");
            MarkerSet labelSet = markerSet(map, LABEL_MARKERS_ID, "Подписи карты");

            territorySet.getMarkers().clear();
            labelSet.getMarkers().clear();
            iconUrlsByDimensionAndColor.clear();

            float y = overlayY(dimension);
            for (TerritoryData territory : snapshot.territories()) {
                if (!territory.dimension().equals(dimension)) continue;
                addTerritoryMarkers(map, territorySet, territory, y);
            }

            for (LabelData label : snapshot.labels()) {
                if (!label.dimension().equals(dimension)) continue;
                String icon = colorIcon(map, label.color());
                POIMarker marker = new POIMarker(
                        escapeHtml(label.text()),
                        new Vector3d(label.x(), y, label.z()),
                        icon,
                        new Vector2i(16, 16)
                );
                marker.setDetail(escapeHtml(label.text()));
                marker.setStyleClasses(List.of("vm-territory-label"));
                labelSet.put("label:" + label.id(), marker);
            }
        }
    }

    private void addTerritoryMarkers(BlueMapMap map, MarkerSet markerSet, TerritoryData territory, float y) {
        List<Ring> rings = traceRectangleBoundaries(territory.areas());
        if (rings.isEmpty()) {
            Logger.global.logWarning("VM territory map: could not trace the boundary of territory '" + territory.id() + "'.");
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

        Ring largestOuter = null;
        int componentIndex = 0;
        for (Ring outer : outerRings) {
            ShapeMarker marker = new ShapeMarker(escapeHtml(territory.name()), toShape(outer), y);
            marker.setColors(
                    new Color(territory.borderColor(), 1.0f),
                    new Color(territory.fillColor(), 0.20f)
            );
            marker.setLineWidth(3);
            marker.setDepthTestEnabled(false);

            for (Ring hole : holeRings) {
                if (contains(outer.points(), hole.points().getFirst())) {
                    marker.getHoles().add(toShape(hole));
                }
            }

            markerSet.put("territory:" + territory.id() + ":border:" + componentIndex++, marker);
            if (largestOuter == null || Math.abs(outer.signedArea()) > Math.abs(largestOuter.signedArea())) {
                largestOuter = outer;
            }
        }

        if (largestOuter != null && !territory.name().isBlank()) {
            double[] center = centerOfBounds(largestOuter.points());
            POIMarker name = new POIMarker(
                    escapeHtml(territory.name()),
                    new Vector3d(center[0] * 16.0, y, center[1] * 16.0),
                    colorIcon(map, territory.borderColor()),
                    new Vector2i(16, 16)
            );
            name.setDetail(escapeHtml(territory.name()));
            name.setStyleClasses(List.of("vm-territory-label"));
            markerSet.put("territory-name:" + territory.id(), name);
        }
    }

    /**
     * Merges the chunk-aligned rectangles that represent one saved territory.
     * Shared edges are cancelled, leaving only the real outer borders and holes.
     * Work is proportional to the rectangles' perimeters rather than their area.
     */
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

    private void renderClaimsForDimension(String dimension) {
        if (!running.get()) return;

        List<ClaimData> claims = claimsByDimension.getOrDefault(dimension, List.of());
        Map<ClaimGroupKey, Set<Cell>> groups = new LinkedHashMap<>();
        for (ClaimData claim : claims) {
            ClaimGroupKey key = new ClaimGroupKey(
                    claim.ownerId(),
                    claim.subConfigIndex(),
                    claim.displayName(),
                    claim.color() & 0x00FFFFFF
            );
            groups.computeIfAbsent(key, ignored -> new HashSet<>()).add(new Cell(claim.chunkX(), claim.chunkZ()));
        }

        float y = overlayY(dimension);
        for (BlueMapMap map : blueMap.getMaps()) {
            if (!dimensionFromWorldId(map.getWorld().getId()).equals(dimension)) continue;

            MarkerSet markerSet = markerSet(map, CLAIM_MARKERS_ID, "Владения игроков");
            markerSet.getMarkers().clear();
            iconUrlsByDimensionAndColor.clear();

            for (Map.Entry<ClaimGroupKey, Set<Cell>> entry : groups.entrySet()) {
                renderClaimGroup(map, markerSet, entry.getKey(), entry.getValue(), y);
            }
        }
    }

    private void renderClaimGroup(
            BlueMapMap map,
            MarkerSet markerSet,
            ClaimGroupKey group,
            Set<Cell> cells,
            float y
    ) {
        if (cells.isEmpty()) return;

        List<Ring> rings = traceCellBoundaries(cells);
        if (rings.isEmpty()) return;

        List<Ring> outerRings = new ArrayList<>();
        List<Ring> holeRings = new ArrayList<>();
        for (Ring ring : rings) {
            if (ring.signedArea() >= 0.0) outerRings.add(ring);
            else holeRings.add(ring);
        }

        if (outerRings.isEmpty() && !holeRings.isEmpty()) {
            Ring largest = holeRings.stream().max(Comparator.comparingDouble(r -> Math.abs(r.signedArea()))).orElseThrow();
            outerRings.add(new Ring(largest.points(), Math.abs(largest.signedArea())));
            holeRings.remove(largest);
        }

        String groupKey = group.ownerId() + ":" + group.subConfigIndex();
        String icon = colorIcon(map, group.color());
        int componentIndex = 0;

        for (Ring outer : outerRings) {
            Shape outerShape = toShape(outer);
            ShapeMarker marker = new ShapeMarker(escapeHtml(group.displayName()), outerShape, y);
            marker.setColors(
                    new Color(group.color(), 1.0f),
                    new Color(group.color(), 0.18f)
            );
            marker.setLineWidth(2);
            marker.setDepthTestEnabled(false);

            for (Ring hole : holeRings) {
                if (contains(outer.points(), hole.points().getFirst())) {
                    marker.getHoles().add(toShape(hole));
                }
            }

            String markerId = "claim:" + groupKey + ":border:" + componentIndex;
            markerSet.put(markerId, marker);

            double[] center = centerOfBounds(outer.points());
            POIMarker ownerMarker = new POIMarker(
                    escapeHtml(group.displayName()),
                    new Vector3d(center[0] * 16.0, y, center[1] * 16.0),
                    icon,
                    new Vector2i(16, 16)
            );
            ownerMarker.setDetail(escapeHtml("Владелец: " + group.displayName() + "\nЧанков: " + cells.size()));
            ownerMarker.setStyleClasses(List.of("vm-territory-label"));
            markerSet.put("claim:" + groupKey + ":name:" + componentIndex, ownerMarker);

            componentIndex++;
        }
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
                Logger.global.logWarning("VM territory map: claim outline exceeds the boundary edge safety limit; skipped one owner outline.");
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

    private String colorIcon(BlueMapMap map, int color) {
        String normalized = String.format("%06X", color & 0x00FFFFFF);
        String cacheKey = map.getId() + ":" + normalized;
        String cached = iconUrlsByDimensionAndColor.get(cacheKey);
        if (cached != null) return cached;

        String assetName = "vm-territories/marker-" + normalized.toLowerCase() + ".svg";
        try {
            AssetStorage assets = map.getAssetStorage();
            if (!assets.assetExists(assetName)) {
                String svg = """
                        <svg xmlns="http://www.w3.org/2000/svg" width="32" height="32" viewBox="0 0 32 32">
                          <circle cx="16" cy="16" r="12" fill="#%s" stroke="#ffffff" stroke-width="3"/>
                          <circle cx="16" cy="16" r="4" fill="#ffffff"/>
                        </svg>
                        """.formatted(normalized);
                try (OutputStream output = assets.writeAsset(assetName)) {
                    output.write(svg.getBytes(StandardCharsets.UTF_8));
                }
            }
            String url = assets.getAssetUrl(assetName);
            iconUrlsByDimensionAndColor.put(cacheKey, url);
            return url;
        } catch (IOException error) {
            Logger.global.logError("VM territory map: could not create map marker icon.", error);
            return "assets/poi.svg";
        }
    }

    @Override
    public void close() {
        if (!running.compareAndSet(true, false)) return;

        AutoCloseable provider = openPacProvider;
        openPacProvider = null;
        if (provider != null) {
            try {
                provider.close();
            } catch (Exception error) {
                Logger.global.logWarning("VM territory map: failed to close the Open Parties and Claims listener: " + error.getMessage());
            }
        }

        WatchService warWatcher = warWatchService;
        warWatchService = null;
        if (warWatcher != null) {
            try {
                warWatcher.close();
            } catch (IOException ignored) {
            }
        }
        Thread warThread = warWatchThread;
        warWatchThread = null;
        if (warThread != null) warThread.interrupt();

        WatchService watcher = watchService;
        watchService = null;
        if (watcher != null) {
            try {
                watcher.close();
            } catch (IOException ignored) {
            }
        }

        Thread thread = watchThread;
        watchThread = null;
        if (thread != null) thread.interrupt();
        claimsByDimension.clear();
        overlayHeights.clear();
        warSnapshot = List.of();
        claimRevisions.clear();
        pendingClaimRenders.clear();
        markerRenderer.shutdownNow();
        try {
            if (!markerRenderer.awaitTermination(5, TimeUnit.SECONDS)) {
                Logger.global.logWarning("VM territory map: marker renderer did not stop within 5 seconds.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
