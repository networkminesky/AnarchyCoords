package com.jtprince.coordinateoffset.paper;

import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.manager.server.ServerVersion;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerInitializeWorldBorder;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWorldBorderCenter;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWorldBorderSize;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayWorldBorderLerpSize;
import com.jtprince.coordinateoffset.CoordinateOffsetCore;
import com.jtprince.coordinateoffset.FixedOffset;
import com.jtprince.coordinateoffset.paper.adapter.PaperOffsetPlayer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.entity.Player;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

import java.util.EnumSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * World border packets require special handling, since applying a plain offset would run into two problems:
 * <ul>
 *     <li>The player can intercept the packet and use it to derive their offset.</li>
 *     <li>World border coordinates apply world scaling for some reason (the only packets that seem to...)</li>
 * </ul>
 * <a href="https://github.com/joshuaprince/CoordinateOffset/wiki/Implications-and-Limitations#world-border">Wiki</a>
 *
 * <p>Border geometry is world/global state. It is snapshotted on the global region thread and only read
 * from the Netty packet thread. Movement never touches {@link World#getWorldBorder()}.</p>
 */
@NullMarked
class WorldBorderObfuscator {
    private static final double BASELINE_SIZE = 60_000_000;

    private final CoordinateOffsetPaperPlugin plugin;
    private final ConcurrentHashMap<UUID, Probe> probes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Boolean> refreshQueued = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, BorderSnapshot> snapshots = new ConcurrentHashMap<>();

    WorldBorderObfuscator(CoordinateOffsetPaperPlugin plugin) {
        this.plugin = plugin;
    }

    void tryUpdatePlayerBorders(Player player, Location movingTo) {
        World world = movingTo.getWorld();
        if (world == null) {
            return;
        }
        UUID playerId = player.getUniqueId();
        probes.put(playerId, new Probe(
            world.getUID(),
            movingTo.getX(),
            movingTo.getZ(),
            world.getEnvironment() == World.Environment.NETHER,
            world.getViewDistance()
        ));
        if (refreshQueued.putIfAbsent(playerId, Boolean.TRUE) != null) {
            return;
        }
        player.getScheduler().run(plugin, task -> readPlayerBorder(player, playerId), () -> refreshQueued.remove(playerId));
    }

    void onPlayerDisconnect(UUID playerUuid) {
        probes.remove(playerUuid);
        refreshQueued.remove(playerUuid);
        snapshots.remove(playerUuid);
    }

    boolean enableObfuscation() {
        return CoordinateOffsetCore.get().getConfig().getObfuscateWorldBorder();
    }

    /**
     * Rewrites a border packet using the last snapshot. Safe on the Netty thread: no Bukkit world or
     * entity state is read here. Missing snapshot fully obfuscates rather than leaking the real border.
     */
    void translate(PacketSendEvent packet, Player player) {
        UUID playerId = player.getUniqueId();
        BorderSnapshot snapshot = snapshots.get(playerId);
        if (snapshot == null) {
            requestRefresh(player, playerId);
        }
        FixedOffset offset = CoordinateOffsetCore.get().getOffsetHolder().getOffset(new PaperOffsetPlayer(player)).offset();

        double scaleFactor = 1.0;
        if (packet.getServerVersion().isOlderThan(ServerVersion.V_1_21_9) && snapshot != null && snapshot.nether()) {
            scaleFactor = 8.0;
        }

        EnumSet<Wall> seenWalls = snapshot == null ? EnumSet.noneOf(Wall.class) : snapshot.seenWalls();
        if (!enableObfuscation() ||
                (seenWalls.contains(Wall.X_POSITIVE) && seenWalls.contains(Wall.X_NEGATIVE)) ||
                (seenWalls.contains(Wall.Z_POSITIVE) && seenWalls.contains(Wall.Z_NEGATIVE))) {
            if (packet.getPacketType().equals(PacketType.Play.Server.INITIALIZE_WORLD_BORDER)) {
                WrapperPlayServerInitializeWorldBorder wrapper = new WrapperPlayServerInitializeWorldBorder(packet);
                wrapper.setX(wrapper.getX() - (offset.x() * scaleFactor));
                wrapper.setZ(wrapper.getZ() - (offset.z() * scaleFactor));
                wrapper.setPortalTeleportBoundary(60_000_000);
            } else if (packet.getPacketType().equals(PacketType.Play.Server.WORLD_BORDER_CENTER)) {
                WrapperPlayServerWorldBorderCenter wrapper = new WrapperPlayServerWorldBorderCenter(packet);
                wrapper.setX(wrapper.getX() - (offset.x() * scaleFactor));
                wrapper.setZ(wrapper.getZ() - (offset.z() * scaleFactor));
            }
            return;
        }

        double centerX = 0.0;
        double centerZ = 0.0;
        final double diameter = BASELINE_SIZE;
        if (snapshot != null && seenWalls.size() >= 1) {
            double realCenterX = snapshot.centerX();
            double realCenterZ = snapshot.centerZ();
            double size = snapshot.size();
            if (seenWalls.contains(Wall.X_POSITIVE)) {
                centerX = (realCenterX + size / 2) - (BASELINE_SIZE / 2) - offset.x();
            }
            if (seenWalls.contains(Wall.X_NEGATIVE)) {
                centerX = (realCenterX - size / 2) + (BASELINE_SIZE / 2) - offset.x();
            }
            if (seenWalls.contains(Wall.Z_POSITIVE)) {
                centerZ = (realCenterZ + size / 2) - (BASELINE_SIZE / 2) - offset.z();
            }
            if (seenWalls.contains(Wall.Z_NEGATIVE)) {
                centerZ = (realCenterZ - size / 2) + (BASELINE_SIZE / 2) - offset.z();
            }
        }

        if (packet.getPacketType().equals(PacketType.Play.Server.INITIALIZE_WORLD_BORDER)) {
            var wrapper = new WrapperPlayServerInitializeWorldBorder(packet);
            wrapper.setX(centerX * scaleFactor);
            wrapper.setZ(centerZ * scaleFactor);
            wrapper.setOldDiameter(diameter);
            wrapper.setNewDiameter(diameter);
            wrapper.setPortalTeleportBoundary(60_000_000);
        } else if (packet.getPacketType().equals(PacketType.Play.Server.WORLD_BORDER_CENTER)) {
            var wrapper = new WrapperPlayServerWorldBorderCenter(packet);
            wrapper.setX(centerX * scaleFactor);
            wrapper.setZ(centerZ * scaleFactor);
        } else if (packet.getPacketType().equals(PacketType.Play.Server.WORLD_BORDER_LERP_SIZE)) {
            var wrapper = new WrapperPlayWorldBorderLerpSize(packet);
            wrapper.setOldDiameter(diameter);
            wrapper.setNewDiameter(diameter);
        } else if (packet.getPacketType().equals(PacketType.Play.Server.WORLD_BORDER_SIZE)) {
            var wrapper = new WrapperPlayServerWorldBorderSize(packet);
            wrapper.setDiameter(diameter);
        }
    }

    private void requestRefresh(Player player, UUID playerId) {
        if (refreshQueued.putIfAbsent(playerId, Boolean.TRUE) != null) {
            return;
        }
        player.getScheduler().run(plugin, task -> readPlayerBorder(player, playerId), () -> refreshQueued.remove(playerId));
    }

    private void readPlayerBorder(Player player, UUID playerId) {
        if (!player.isOnline()) {
            refreshQueued.remove(playerId);
            return;
        }
        Probe probe = probes.get(playerId);
        if (probe == null) {
            refreshQueued.remove(playerId);
            return;
        }
        WorldBorder override = player.getWorldBorder();
        BorderGeometry playerBorder = override == null ? null : BorderGeometry.from(override);
        Bukkit.getGlobalRegionScheduler().run(plugin, task -> captureWorldBorder(player, playerId, probe, playerBorder));
    }

    private void captureWorldBorder(Player player, UUID playerId, Probe probe, @Nullable BorderGeometry playerBorder) {
        refreshQueued.remove(playerId);
        Probe latest = probes.get(playerId);
        if (latest != null) {
            probe = latest;
        }
        World world = Bukkit.getWorld(probe.worldId());
        if (world == null) {
            return;
        }
        BorderGeometry geometry = playerBorder != null ? playerBorder : BorderGeometry.from(world.getWorldBorder());
        EnumSet<Wall> seen = visibleBorders(probe, geometry);
        BorderSnapshot previous = snapshots.put(playerId, new BorderSnapshot(
            seen,
            geometry.centerX(),
            geometry.centerZ(),
            geometry.size(),
            probe.nether()
        ));
        if (previous != null && previous.seenWalls().equals(seen)) {
            return;
        }
        if (CoordinateOffsetCore.get().isDebugEnabled()) {
            CoordinateOffsetCore.get().getLogger().info("Seen walls update for " + player.getName() + ": " + seen);
        }
        if (!player.isOnline() || !enableObfuscation()) {
            return;
        }
        player.getScheduler().run(plugin, task -> {
            if (player.isOnline()) {
                try {
                    player.setWorldBorder(player.getWorldBorder());
                } catch (NoSuchMethodError ignored) {
                    // Older Paper builds without the per-player border setter.
                }
            }
        }, null);
    }

    private static EnumSet<Wall> visibleBorders(Probe probe, BorderGeometry geometry) {
        double viewDistanceBlocks = probe.viewDistanceChunks() * 16.0;
        double xMax = geometry.centerX() + geometry.size() / 2;
        double xMin = geometry.centerX() - geometry.size() / 2;
        double zMax = geometry.centerZ() + geometry.size() / 2;
        double zMin = geometry.centerZ() - geometry.size() / 2;

        EnumSet<Wall> seen = EnumSet.noneOf(Wall.class);
        if (xMax - probe.x() < viewDistanceBlocks) {
            seen.add(Wall.X_POSITIVE);
        }
        if (probe.x() - xMin < viewDistanceBlocks) {
            seen.add(Wall.X_NEGATIVE);
        }
        if (zMax - probe.z() < viewDistanceBlocks) {
            seen.add(Wall.Z_POSITIVE);
        }
        if (probe.z() - zMin < viewDistanceBlocks) {
            seen.add(Wall.Z_NEGATIVE);
        }
        return seen;
    }

    private record Probe(UUID worldId, double x, double z, boolean nether, int viewDistanceChunks) {}

    private record BorderGeometry(double centerX, double centerZ, double size) {
        private static BorderGeometry from(WorldBorder border) {
            Location center = border.getCenter();
            return new BorderGeometry(center.getX(), center.getZ(), border.getSize());
        }
    }

    private record BorderSnapshot(
        EnumSet<Wall> seenWalls,
        double centerX,
        double centerZ,
        double size,
        boolean nether
    ) {}

    enum Wall {
        X_POSITIVE,
        X_NEGATIVE,
        Z_POSITIVE,
        Z_NEGATIVE
    }
}
