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

import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import xaero.pac.common.claims.player.api.IPlayerChunkClaimAPI;
import xaero.pac.common.claims.tracker.api.IClaimsManagerListenerAPI;
import xaero.pac.common.server.api.OpenPACServerAPI;
import xaero.pac.common.server.claims.api.IServerClaimsManagerAPI;
import xaero.pac.common.server.claims.api.IServerDimensionClaimsManagerAPI;
import xaero.pac.common.server.claims.api.IServerRegionClaimsAPI;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Reads Open Parties and Claims through its public server API.
 *
 * The API exposes the stored region stream, so this does not scan world chunks
 * or depend on players being online. Claim changes are mirrored incrementally.
 */
final class OpenPacTerritoryProvider implements IClaimsManagerListenerAPI, AutoCloseable {

    record Claim(
            int chunkX,
            int chunkZ,
            String ownerId,
            int subConfigIndex,
            String displayName,
            int color
    ) {
    }

    private record PendingChunkChange(
            Identifier dimension,
            int chunkX,
            int chunkZ,
            IPlayerChunkClaimAPI claim
    ) {
    }

    private final MinecraftServer server;
    private volatile BiConsumer<String, List<Claim>> updateListener;
    private final Map<Identifier, Map<Long, Claim>> claimsByDimension = new ConcurrentHashMap<>();
    private final Set<Identifier> pendingDimensions = ConcurrentHashMap.newKeySet();
    private final Set<Identifier> pendingDimensionRefreshes = ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<PendingChunkChange> pendingChunkChanges = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean chunkDrainScheduled = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private IServerClaimsManagerAPI claimsManager;
    private static OpenPacTerritoryProvider activeProvider;

    OpenPacTerritoryProvider(MinecraftServer server, BiConsumer<String, List<Claim>> updateListener) {
        this.server = server;
        this.updateListener = updateListener;
    }

    static synchronized OpenPacTerritoryProvider acquire(
            MinecraftServer server,
            BiConsumer<String, List<Claim>> updateListener
    ) {
        if (activeProvider == null || activeProvider.server != server || activeProvider.closed.get()) {
            activeProvider = new OpenPacTerritoryProvider(server, updateListener);
            activeProvider.start();
        } else {
            activeProvider.updateListener = updateListener;
            activeProvider.refreshAllDimensions();
        }
        return activeProvider;
    }

    static synchronized void shutdown(MinecraftServer server) {
        OpenPacTerritoryProvider provider = activeProvider;
        if (provider == null || provider.server != server) return;
        activeProvider = null;
        provider.close();
    }

    void release() {
        updateListener = null;
    }

    void start() {
        if (closed.get()) return;

        OpenPACServerAPI api = OpenPACServerAPI.get(server);
        claimsManager = api.getServerClaimsManager();
        claimsManager.getTracker().register(this);

        refreshAllDimensions();
    }

    private void refreshAllDimensions() {
        if (closed.get() || claimsManager == null) return;

        Set<Identifier> discovered = ConcurrentHashMap.newKeySet();
        claimsManager.getDimensionStream().forEach(dimension -> {
            Identifier id = dimension.getDimension();
            discovered.add(id);
            refreshDimension(dimension);
        });

        for (Identifier existing : Set.copyOf(claimsByDimension.keySet())) {
            if (!discovered.contains(existing)) {
                claimsByDimension.remove(existing);
                publish(existing);
            }
        }
    }

    private void refreshDimension(Identifier id) {
        if (closed.get() || claimsManager == null) return;

        IServerDimensionClaimsManagerAPI dimension = claimsManager.getDimension(id);
        if (dimension == null) {
            claimsByDimension.remove(id);
            publish(id);
            return;
        }

        refreshDimension(dimension);
    }

    private void refreshDimension(IServerDimensionClaimsManagerAPI dimension) {
        Identifier id = dimension.getDimension();
        Map<Long, Claim> snapshot = new ConcurrentHashMap<>();

        dimension.getRegionStream().forEach(region -> readRegion(id, region, snapshot));
        claimsByDimension.put(id, snapshot);
        publish(id);
    }

    private void readRegion(Identifier dimension, IServerRegionClaimsAPI region, Map<Long, Claim> destination) {
        int baseX = region.getX() * 32;
        int baseZ = region.getZ() * 32;

        for (int localX = 0; localX < 32; localX++) {
            for (int localZ = 0; localZ < 32; localZ++) {
                IPlayerChunkClaimAPI claim = region.get(localX, localZ);
                if (claim == null) continue;

                int chunkX = baseX + localX;
                int chunkZ = baseZ + localZ;
                Claim converted = toClaim(dimension, chunkX, chunkZ, claim);
                destination.put(chunkKey(chunkX, chunkZ), converted);
            }
        }
    }

    private Claim toClaim(Identifier dimension, int chunkX, int chunkZ, IPlayerChunkClaimAPI state) {
        String name = claimsManager.getFullName(state, dimension, true).getString();
        if (name == null || name.isBlank()) {
            name = claimsManager.getDefaultName(state, true).getString();
        }

        return new Claim(
                chunkX,
                chunkZ,
                state.getPlayerId().toString(),
                state.getSubConfigIndex(),
                name == null || name.isBlank() ? "Территория" : name,
                claimsManager.getColor(state, dimension) & 0x00FFFFFF
        );
    }

    @Override
    public void onChunkChange(Identifier dimension, int chunkX, int chunkZ, IPlayerChunkClaimAPI claim) {
        if (closed.get()) return;
        if (server.isSameThread()) {
            applyChunkChange(dimension, chunkX, chunkZ, claim);
            return;
        }

        pendingChunkChanges.add(new PendingChunkChange(dimension, chunkX, chunkZ, claim));
        scheduleChunkChangeDrain();
    }

    private void scheduleChunkChangeDrain() {
        if (closed.get() || !chunkDrainScheduled.compareAndSet(false, true)) return;
        server.execute(this::drainChunkChanges);
    }

    private void drainChunkChanges() {
        if (closed.get()) {
            pendingChunkChanges.clear();
            chunkDrainScheduled.set(false);
            return;
        }

        // Bound each pass so a large import/transfer cannot monopolize one server tick.
        int processed = 0;
        PendingChunkChange change;
        while (processed < 2048 && (change = pendingChunkChanges.poll()) != null) {
            applyChunkChange(change.dimension(), change.chunkX(), change.chunkZ(), change.claim());
            processed++;
        }

        if (!pendingChunkChanges.isEmpty()) {
            server.execute(this::drainChunkChanges);
            return;
        }

        chunkDrainScheduled.set(false);
        // Close the race where an event arrives between the final poll and clearing the flag.
        if (!pendingChunkChanges.isEmpty()) scheduleChunkChangeDrain();
    }

    private void applyChunkChange(Identifier dimension, int chunkX, int chunkZ, IPlayerChunkClaimAPI claim) {
        if (closed.get()) return;

        Map<Long, Claim> claims = claimsByDimension.computeIfAbsent(dimension, ignored -> new ConcurrentHashMap<>());
        long key = chunkKey(chunkX, chunkZ);
        if (claim == null) {
            claims.remove(key);
        } else {
            claims.put(key, toClaim(dimension, chunkX, chunkZ, claim));
        }
        schedulePublish(dimension);
    }

    @Override
    public void onDimensionChange(Identifier dimension) {
        if (closed.get() || !pendingDimensionRefreshes.add(dimension)) return;
        server.execute(() -> {
            pendingDimensionRefreshes.remove(dimension);
            if (!closed.get()) refreshDimension(dimension);
        });
    }

    @Override
    public void onWholeRegionChange(Identifier dimension, int regionX, int regionZ) {
        if (closed.get()) return;
        Runnable refresh = () -> refreshRegion(dimension, regionX, regionZ);
        if (server.isSameThread()) refresh.run();
        else server.execute(refresh);
    }

    private void refreshRegion(Identifier dimension, int regionX, int regionZ) {
        if (closed.get() || claimsManager == null) return;

        IServerDimensionClaimsManagerAPI dimensionManager = claimsManager.getDimension(dimension);
        Map<Long, Claim> claims = claimsByDimension.computeIfAbsent(dimension, ignored -> new ConcurrentHashMap<>());
        int baseX = regionX * 32;
        int baseZ = regionZ * 32;

        // A whole-region notification affects exactly 32x32 chunks. Do not rescan
        // every region in the dimension for this event.
        for (int localX = 0; localX < 32; localX++) {
            for (int localZ = 0; localZ < 32; localZ++) {
                claims.remove(chunkKey(baseX + localX, baseZ + localZ));
            }
        }

        IServerRegionClaimsAPI region = dimensionManager == null ? null : dimensionManager.getRegion(regionX, regionZ);
        if (region != null) readRegion(dimension, region, claims);
        schedulePublish(dimension);
    }

    private void schedulePublish(Identifier dimension) {
        if (closed.get() || !pendingDimensions.add(dimension)) return;

        server.execute(() -> {
            pendingDimensions.remove(dimension);
            if (!closed.get()) publish(dimension);
        });
    }

    private void publish(Identifier dimension) {
        if (closed.get()) return;

        Map<Long, Claim> claims = claimsByDimension.get(dimension);
        List<Claim> snapshot = claims == null ? List.of() : new ArrayList<>(claims.values());
        BiConsumer<String, List<Claim>> listener = updateListener;
        if (listener != null) listener.accept(dimension.toString(), List.copyOf(snapshot));
    }

    private static long chunkKey(int x, int z) {
        return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        pendingDimensions.clear();
        pendingDimensionRefreshes.clear();
        pendingChunkChanges.clear();
        claimsByDimension.clear();
        updateListener = null;
        claimsManager = null;
    }
}
