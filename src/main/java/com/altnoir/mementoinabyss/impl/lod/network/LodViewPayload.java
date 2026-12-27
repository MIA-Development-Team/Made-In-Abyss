package com.altnoir.mementoinabyss.impl.lod.network;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodView;
import com.altnoir.mementoinabyss.impl.lod.LodView.Projection;
import com.altnoir.mementoinabyss.impl.lod.server.LodServer;
import java.util.Arrays;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/** One projection for all source layers. The server always supplies the eye position. */
public record LodViewPayload(long sequence, int radius, Projection projection, long[] visibility)
        implements CustomPacketPayload {
    public static final Type<LodViewPayload> TYPE =
            new Type<>(
                    Identifier.fromNamespaceAndPath(MementoInAbyss.ID, "cross_dimension_lod_view"));
    public static final StreamCodec<RegistryFriendlyByteBuf, LodViewPayload> STREAM_CODEC =
            StreamCodec.ofMember(LodViewPayload::encode, LodViewPayload::decode);

    public LodViewPayload {
        if (sequence <= 0
                || radius < 16
                || radius > LodClipmap.MAX_RADIUS
                || radius % 16 != 0
                || (visibility.length != 0 && visibility.length != LodView.TILES))
            throw new IllegalArgumentException("Invalid LOD view update");
    }

    // New depth bands can refine the view while other levels are still loading.
    // Accumulate only within the same projection so alternating rays and foliage
    // cannot cause a release/reload loop at silhouettes.
    public LodViewPayload refine(LodViewPayload update) {
        long[] fresh = update.visibility;
        long[] merged = null;
        for (int i = 0; i < fresh.length; i++) {
            long prior = visibility.length == 0 ? 0 : visibility[i];
            if ((fresh[i] & ~prior) == 0) continue;
            if (merged == null) merged = Arrays.copyOf(visibility, fresh.length);
            merged[i] |= fresh[i];
        }
        return merged == null
                ? this
                : new LodViewPayload(update.sequence, radius, projection, merged);
    }

    private static void row(RegistryFriendlyByteBuf buf, Vec3 v) {
        buf.writeFloat((float) v.x).writeFloat((float) v.y).writeFloat((float) v.z);
    }

    private static Vec3 row(RegistryFriendlyByteBuf buf) {
        return new Vec3(buf.readFloat(), buf.readFloat(), buf.readFloat());
    }

    private void encode(RegistryFriendlyByteBuf buf) {
        buf.writeVarLong(sequence);
        buf.writeVarInt(radius);
        row(buf, projection.right());
        row(buf, projection.up());
        row(buf, projection.forward());
        buf.writeFloat(projection.pixelScale());
        buf.writeByte(projection.detail());
        buf.writeBoolean(visibility.length != 0);
        for (long bits : visibility) buf.writeVarLong(bits);
    }

    private static LodViewPayload decode(RegistryFriendlyByteBuf buf) {
        long sequence = buf.readVarLong();
        int radius = buf.readVarInt();
        var projection =
                new Projection(
                        row(buf), row(buf), row(buf), buf.readFloat(), buf.readUnsignedByte());
        long[] visibility = new long[buf.readBoolean() ? LodView.TILES : 0];
        for (int i = 0; i < visibility.length; i++) visibility[i] = buf.readVarLong();
        return new LodViewPayload(sequence, radius, projection, visibility);
    }

    public static void handle(LodViewPayload payload, IPayloadContext context) {
        context.enqueueWork(
                () -> {
                    if (context.player() instanceof ServerPlayer player)
                        LodServer.receiveView(player, payload);
                });
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
