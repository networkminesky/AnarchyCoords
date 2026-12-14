package com.jtprince.coordinateoffset.paper.adapter;

import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUnloadChunk;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerUpdateViewPosition;
import com.jtprince.coordinateoffset.CoordinateOffsetCore;
import com.jtprince.coordinateoffset.adapter.OffsetPlayer;
import com.jtprince.coordinateoffset.adapter.OffsetSwapper;
import com.jtprince.coordinateoffset.paper.CoordinateOffsetPaperPlugin;
import io.papermc.paper.FeatureHooks;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftChunk;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Immediately swaps a player's offset and simulates a teleport.
 *
 * <p>Chunk and entity state is only touched on the region that owns it. Folia 26.3 patches
 * {@code CraftEntity#getHandle()} with a region check; {@code CraftPlayer#getHandle()} is explicitly
 * exempt from that check. Entity visibility is only re-tracked when the viewer and the entity share
 * the current region, because Folia's own {@code CraftPlayer#trackAndShowEntity} guards
 * {@code TrackedEntity#updatePlayer} behind both region checks, and that method reads the viewer's
 * position, chunk view and {@code canSee} state.</p>
 */
@NullMarked
public class PaperOffsetSwapper implements OffsetSwapper {
    /** Nearby chunks first; a few per tick avoids a client packet-flood kick. */
    private static final int CHUNKS_PER_TICK = 4;
    private static final int MAX_REGION_RETRIES = 2;

    private final CoordinateOffsetPaperPlugin plugin;
    private final ConcurrentHashMap<UUID, ChunkRefreshTask> chunkRefreshTasks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ScheduledTask> chunkRefreshSchedulers = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Integer> refreshGeneration = new ConcurrentHashMap<>();
    private final AtomicInteger lastTickExceptionPrinted = new AtomicInteger(Integer.MIN_VALUE);

    public PaperOffsetSwapper(CoordinateOffsetPaperPlugin plugin) {
        this.plugin = plugin;
    }

    /** Folia: chunk refresh uses per-player schedulers instead of global tick events. */
    public void initialize() {
        // no-op
    }

    public void shutdown() {
        for (ScheduledTask task : chunkRefreshSchedulers.values()) {
            task.cancel();
        }
        chunkRefreshSchedulers.clear();
        chunkRefreshTasks.clear();
        refreshGeneration.clear();
    }

    /** Cancels any in-flight refresh for a leaving player so no task survives a reconnect. */
    public void cleanupPlayer(UUID playerId) {
        ScheduledTask task = chunkRefreshSchedulers.remove(playerId);
        if (task != null) {
            task.cancel();
        }
        chunkRefreshTasks.remove(playerId);
        refreshGeneration.remove(playerId);
    }

    @Override
    public void forceOffsetSwap(OffsetPlayer offsetPlayer) {
        Player player = (Player) offsetPlayer.getPlatformPlayerObject();
        if (!Bukkit.isOwnedByCurrentRegion(player)) {
            player.getScheduler().run(plugin, task -> {
                if (player.isOnline()) {
                    forceOffsetSwap(offsetPlayer);
                }
            }, null);
            return;
        }

        /* Timing of these packets is important. See OffsetChangeSequencePaper.md */
        List<Chunk> chunksClosestFirst = sendUnloadAllSentChunksPackets(player);

        /*
         * This call sends RESPAWN, PLAYER_POSITION_AND_LOOK and SPAWN_POSITION. PLAYER_POSITION_AND_LOOK
         * is what swaps nextOffset into current on the Netty listener, so it must happen before the
         * chunk/entity refresh below.
         *
         * Paper's implementation also walks every online player to rewrite the tab list. That walk is
         * not region-safe and is a known Folia cost; replacing it would drop the respawn sequence this
         * swap depends on.
         */
        player.setPlayerProfile(player.getPlayerProfile());

        Location location = player.getLocation();
        PacketEvents.getAPI().getPlayerManager().sendPacket(player,
            new WrapperPlayServerUpdateViewPosition(location.getBlockX() >> 4, location.getBlockZ() >> 4));

        refreshChunksAndEntities(player, chunksClosestFirst);
    }

    /**
     * Chunks the player has been sent, closest first.
     *
     * <p>Must be called on the player's owning region thread.</p>
     */
    public List<Chunk> getSentChunksClosestFirst(Player player) {
        int cx = player.getChunk().getX();
        int cz = player.getChunk().getZ();
        //noinspection UnstableApiUsage
        Set<Chunk> sent = player.getSentChunks();
        if (sent.isEmpty()) {
            return List.of();
        }
        Chunk[] chunks = sent.toArray(new Chunk[0]);
        Arrays.sort(chunks, (left, right) -> Integer.compare(distanceSquared(left, cx, cz), distanceSquared(right, cx, cz)));
        return new ArrayList<>(Arrays.asList(chunks));
    }

    /**
     * Tells the client to unload every chunk it has been sent, furthest first.
     *
     * <p>Must be called on the player's owning region thread. Chunk coordinates are read here;
     * callers may keep the returned list and only use {@link Chunk#getX()}/{@link Chunk#getZ()} later.</p>
     */
    public List<Chunk> sendUnloadAllSentChunksPackets(Player player) {
        List<Chunk> chunksClosestFirst = getSentChunksClosestFirst(player);
        for (int i = chunksClosestFirst.size() - 1; i >= 0; i--) {
            Chunk chunk = chunksClosestFirst.get(i);
            PacketEvents.getAPI().getPlayerManager().sendPacket(player,
                new WrapperPlayServerUnloadChunk(chunk.getX(), chunk.getZ()));
        }
        return chunksClosestFirst;
    }

    /**
     * Resends loaded chunks and re-tracks entities over subsequent ticks.
     *
     * <p>Safe to call from any thread; work is hopped to the player's region before chunk state is read.</p>
     */
    public void refreshChunksAndEntities(Player player, List<Chunk> chunks) {
        if (!Bukkit.isOwnedByCurrentRegion(player)) {
            List<Chunk> captured = List.copyOf(chunks);
            player.getScheduler().run(plugin, task -> {
                if (player.isOnline()) {
                    refreshChunksAndEntities(player, captured);
                }
            }, null);
            return;
        }

        UUID playerId = player.getUniqueId();
        int generation = refreshGeneration.merge(playerId, 1, Integer::sum);
        ScheduledTask previous = chunkRefreshSchedulers.remove(playerId);
        if (previous != null) {
            previous.cancel();
        }

        int count = chunks.size();
        int[] chunkX = new int[count];
        int[] chunkZ = new int[count];
        for (int i = 0; i < count; i++) {
            Chunk chunk = chunks.get(i);
            chunkX[i] = chunk.getX();
            chunkZ[i] = chunk.getZ();
        }
        ChunkRefreshTask refreshTask = new ChunkRefreshTask(
            generation,
            Bukkit.getCurrentTick(),
            player.getWorld().getUID(),
            chunkX,
            chunkZ
        );
        chunkRefreshTasks.put(playerId, refreshTask);

        ScheduledTask scheduled = player.getScheduler().runAtFixedRate(
            plugin,
            scheduledTask -> tickChunkRefresh(playerId, scheduledTask),
            null,
            1L,
            1L
        );
        chunkRefreshSchedulers.put(playerId, scheduled);
    }

    private void tickChunkRefresh(UUID playerId, ScheduledTask scheduledTask) {
        ChunkRefreshTask task = chunkRefreshTasks.get(playerId);
        if (task == null || task.generation != refreshGeneration.getOrDefault(playerId, -1)) {
            scheduledTask.cancel();
            chunkRefreshSchedulers.remove(playerId, scheduledTask);
            return;
        }

        Player player = Bukkit.getPlayer(playerId);
        if (player == null || !player.isOnline() || !player.getWorld().getUID().equals(task.worldId)) {
            finishChunkRefresh(playerId, scheduledTask, task);
            return;
        }

        World world = player.getWorld();
        int dispatched = 0;
        while (dispatched < CHUNKS_PER_TICK && task.index < task.chunkX.length) {
            int chunkX = task.chunkX[task.index];
            int chunkZ = task.chunkZ[task.index];
            task.index++;
            dispatched++;
            dispatchChunk(playerId, task.generation, world, chunkX, chunkZ);
        }
        if (task.index >= task.chunkX.length) {
            finishChunkRefresh(playerId, scheduledTask, task);
        }
    }

    private void dispatchChunk(UUID playerId, int generation, World world, int chunkX, int chunkZ) {
        if (Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ)) {
            refreshChunkOnOwningRegion(playerId, generation, world, chunkX, chunkZ, MAX_REGION_RETRIES);
            return;
        }
        Bukkit.getRegionScheduler().run(plugin, world, chunkX, chunkZ, task ->
            refreshChunkOnOwningRegion(playerId, generation, world, chunkX, chunkZ, MAX_REGION_RETRIES));
    }

    private void refreshChunkOnOwningRegion(
        UUID playerId,
        int generation,
        World world,
        int chunkX,
        int chunkZ,
        int retriesLeft
    ) {
        if (!generationMatches(playerId, generation)) {
            return;
        }
        if (!Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ)) {
            if (retriesLeft <= 0) {
                return;
            }
            Bukkit.getRegionScheduler().run(plugin, world, chunkX, chunkZ, task ->
                refreshChunkOnOwningRegion(playerId, generation, world, chunkX, chunkZ, retriesLeft - 1));
            return;
        }
        if (!world.isChunkLoaded(chunkX, chunkZ)) {
            return;
        }

        Chunk chunk = world.getChunkAt(chunkX, chunkZ, false);
        Player player = Bukkit.getPlayer(playerId);
        if (player == null || !player.isOnline()) {
            return;
        }
        if (Bukkit.isOwnedByCurrentRegion(player)) {
            if (!player.getWorld().getUID().equals(world.getUID()) || !player.isChunkSent(chunk)) {
                return;
            }
            refreshChunkForPlayer(player, chunk);
            refreshEntitiesInChunk(player, chunk);
            return;
        }

        /*
         * Viewer and chunk are on different regions. Confirm the client still has the chunk on the
         * player thread, then come back here for the chunk handle. Do not call isChunkSent, getWorld,
         * hideEntity or showEntity on this region.
         */
        player.getScheduler().run(plugin, task -> {
            if (!generationMatches(playerId, generation) || !player.isOnline()) {
                return;
            }
            if (!player.getWorld().getUID().equals(world.getUID()) || !player.isChunkSent(chunk)) {
                return;
            }
            Bukkit.getRegionScheduler().run(plugin, world, chunkX, chunkZ, regionTask -> {
                if (!generationMatches(playerId, generation) || !Bukkit.isOwnedByCurrentRegion(world, chunkX, chunkZ)) {
                    return;
                }
                if (!player.isOnline() || !world.isChunkLoaded(chunkX, chunkZ)) {
                    return;
                }
                refreshChunkForPlayer(player, chunk);
                refreshEntitiesInChunk(player, chunk);
            });
        }, null);
    }

    private void refreshEntitiesInChunk(Player viewer, Chunk chunk) {
        /*
         * Only the same-region path can safely re-track entities. For a viewer in another region the
         * tracker update would read the viewer's position/chunk view/canSee off-region, which Folia's
         * own CraftPlayer#trackAndShowEntity explicitly guards against. The chunk itself was already
         * refreshed above, so border entities simply keep their current pairings until the tracker
         * re-evaluates them (next move/section update). No crash, no real-coordinate leak.
         */
        if (!Bukkit.isOwnedByCurrentRegion(viewer)) {
            return;
        }
        Entity[] entities;
        try {
            entities = chunk.getEntities();
        } catch (IllegalStateException ignored) {
            return;
        }
        UUID viewerId = viewer.getUniqueId();
        for (Entity entity : entities) {
            if (viewerId.equals(entity.getUniqueId())) {
                continue;
            }
            if (!Bukkit.isOwnedByCurrentRegion(entity)) {
                continue;
            }
            retrackSameRegion(viewer, entity);
        }
    }

    /** Viewer and entity are both owned by the current region, so the Bukkit visibility API is legal. */
    private void retrackSameRegion(Player viewer, Entity entity) {
        if (!entity.isTrackedBy(viewer)) {
            return;
        }
        viewer.hideEntity(plugin, entity);
        viewer.showEntity(plugin, entity);
    }

    private void finishChunkRefresh(UUID playerId, ScheduledTask scheduledTask, ChunkRefreshTask task) {
        if (CoordinateOffsetCore.get().isDebugEnabled()) {
            CoordinateOffsetCore.get().getLogger().info("Chunks refreshed in " +
                (Bukkit.getCurrentTick() - task.startTick) +
                " ticks for " + playerId);
        }
        scheduledTask.cancel();
        chunkRefreshSchedulers.remove(playerId, scheduledTask);
        chunkRefreshTasks.remove(playerId, task);
    }

    private void refreshChunkForPlayer(Player player, Chunk chunk) {
        if (!Bukkit.isOwnedByCurrentRegion(chunk.getWorld(), chunk.getX(), chunk.getZ())) {
            return;
        }
        try {
            /*
             * NMS: only way to refresh one chunk for a single player. The chunk handle is owned by this
             * region. CraftPlayer#getHandle() is exempt from Folia's region check, and
             * FeatureHooks#sendChunkRefreshPackets only reads the connection and calls send, so it is
             * safe with a viewer in a neighbouring region.
             */
            FeatureHooks.sendChunkRefreshPackets(
                List.of(((CraftPlayer) player).getHandle()),
                (LevelChunk) ((CraftChunk) chunk).getHandle(ChunkStatus.FULL)
            );
        } catch (Exception e) {
            logRefreshFailure(player, chunk, e);
        }
    }

    private void logRefreshFailure(Player player, Object target, Exception e) {
        int tick = Bukkit.getCurrentTick();
        int previous = lastTickExceptionPrinted.get();
        if (tick - previous <= 10 || !lastTickExceptionPrinted.compareAndSet(previous, tick)) {
            return;
        }
        plugin.getLogger().warning("Failed to refresh " + target + " for " + player.getName()
            + " (" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")");
    }

    private boolean generationMatches(UUID playerId, int generation) {
        return refreshGeneration.getOrDefault(playerId, -1) == generation;
    }

    private static int distanceSquared(Chunk chunk, int originX, int originZ) {
        int dx = chunk.getX() - originX;
        int dz = chunk.getZ() - originZ;
        return dx * dx + dz * dz;
    }

    private static final class ChunkRefreshTask {
        private final int generation;
        private final int startTick;
        private final UUID worldId;
        private final int[] chunkX;
        private final int[] chunkZ;
        private int index;

        private ChunkRefreshTask(int generation, int startTick, UUID worldId, int[] chunkX, int[] chunkZ) {
            this.generation = generation;
            this.startTick = startTick;
            this.worldId = worldId;
            this.chunkX = chunkX;
            this.chunkZ = chunkZ;
        }
    }
}
