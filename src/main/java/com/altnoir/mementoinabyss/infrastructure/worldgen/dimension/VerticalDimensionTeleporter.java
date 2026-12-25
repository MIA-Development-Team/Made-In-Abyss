package com.altnoir.mementoinabyss.infrastructure.worldgen.dimension;

import com.altnoir.mementoinabyss.impl.lod.LodLink;
import com.altnoir.mementoinabyss.infrastructure.worldgen.OverworldAbyss;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;

/** Use the exact boundary planes used by the LOD renderer. */
public final class VerticalDimensionTeleporter {
    private static final int RADIUS = 1;
    private static final double LIMIT = 29_999_872.0;
    private static final Set<Relative> KEEP_VELOCITY =
            Set.of(Relative.DELTA_X, Relative.DELTA_Y, Relative.DELTA_Z);
    private static final Map<UUID, Crossing> waiting = new HashMap<>();

    // Only needed if the player outruns generation. Retain the actual overshoot and velocity.
    private record Crossing(ServerLevel source, ServerLevel destination, double y, Vec3 velocity) {}

    public static void tick(MinecraftServer server) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            Crossing pending = waiting.remove(player.getUUID());
            if (!player.isAlive() || player.isRemoved() || player.isChangingDimension()) continue;
            var level = player.level();
            if (!LodLink.activeAt(level, player.getX(), player.getZ())) continue;
            for (var link : LodLink.forTargets(level)) {
                boolean below =
                        link.sourceHeight().maxY() + link.displayYOffset() == level.getMinY();
                int boundary = below ? level.getMinY() : level.getMinY() + level.getHeight();
                double distance = below ? player.getY() - boundary : boundary - player.getY();
                Vec3 motion = player.getKnownMovement();
                double speed = below ? -motion.y : motion.y;
                if (distance > Math.clamp(speed * 40, 64, 256)) continue;
                if (link.source().equals(Level.OVERWORLD)
                        && level.dimension().equals(MiaDimensions.THE_ABYSS_LEVEL)
                        && !OverworldAbyss.withinConnectionRange(
                                player.getX(), player.getZ(), OverworldAbyss.configuredRadius()))
                    continue;
                ServerLevel destination = server.getLevel(link.source());
                if (destination == null
                        || destination.getMinY() != link.sourceHeight().minY()
                        || destination.getHeight() != link.sourceHeight().height()) continue;

                double scale =
                        DimensionType.getTeleportationScale(
                                level.dimensionType(), destination.dimensionType());
                double x = Mth.clamp(player.getX() * scale, -LIMIT, LIMIT);
                double z = Mth.clamp(player.getZ() * scale, -LIMIT, LIMIT);
                boolean held =
                        pending != null
                                && pending.source == level
                                && pending.destination == destination
                                && distance < 0.1
                                && speed >= 0;
                boolean crossed = below ? distance < 0 : distance <= 0;
                if (!crossed && !held) {
                    if (speed > 0 || distance < 16) {
                        double lead = Math.min(10, distance / Math.max(speed, 0.1));
                        preload(
                                destination,
                                x + motion.x * scale * lead,
                                z + motion.z * scale * lead);
                    }
                    continue;
                }

                ChunkPos center = preload(destination, x, z);
                Crossing crossing =
                        held
                                ? pending
                                : new Crossing(
                                        level, destination, link.sourceY(player.getY()), motion);
                if (!ready(destination, center)) {
                    waiting.put(player.getUUID(), crossing);
                    if (crossed)
                        player.connection.teleport(
                                player.getX(),
                                boundary + (below ? .01 : -.01),
                                player.getZ(),
                                player.getYRot(),
                                player.getXRot());
                    break;
                }
                player.teleport(
                        new TeleportTransition(
                                destination,
                                new Vec3(x, crossing.y, z),
                                held ? crossing.velocity : Vec3.ZERO,
                                player.getYRot(),
                                player.getXRot(),
                                held ? Set.of() : KEEP_VELOCITY,
                                TeleportTransition.PLACE_PORTAL_TICKET));
                break;
            }
        }
    }

    private static ChunkPos preload(ServerLevel destination, double x, double z) {
        var pos = ChunkPos.containing(BlockPos.containing(x, 0, z));
        // A loading-only vanilla ticket expires 20 ticks after the last approach. Overlapping
        // players renew it independently without removing each other's tickets.
        destination.getChunkSource().addTicketWithRadius(TicketType.PLAYER_SPAWN, pos, RADIUS);
        return pos;
    }

    private static boolean ready(ServerLevel level, ChunkPos center) {
        for (int dz = -RADIUS; dz <= RADIUS; dz++)
            for (int dx = -RADIUS; dx <= RADIUS; dx++)
                if (level.getChunkSource().getChunkNow(center.x() + dx, center.z() + dz) == null)
                    return false;
        return true;
    }

    public static void remove(ServerPlayer player) {
        waiting.remove(player.getUUID());
    }

    public static void clear() {
        waiting.clear();
    }

    private VerticalDimensionTeleporter() {}
}
