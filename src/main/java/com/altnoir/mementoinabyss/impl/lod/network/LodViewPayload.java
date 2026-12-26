package com.altnoir.mementoinabyss.impl.lod.network;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.server.LodServer;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/** The server supplies the position. The client only selects range and projected scale. */
public record LodViewPayload(String linkId, long sequence, int radius, int base)
        implements CustomPacketPayload {
    public static final Type<LodViewPayload> TYPE =
            new Type<>(
                    Identifier.fromNamespaceAndPath(MementoInAbyss.ID, "cross_dimension_lod_view"));
    public static final StreamCodec<RegistryFriendlyByteBuf, LodViewPayload> STREAM_CODEC =
            StreamCodec.ofMember(LodViewPayload::encode, LodViewPayload::decode);

    public LodViewPayload {
        if (linkId.isBlank()
                || linkId.length() > 256
                || sequence <= 0
                || radius < 16
                || radius > LodClipmap.MAX_RADIUS
                || radius % 16 != 0
                || base < LodClipmap.MIN_BASE
                || base > LodClipmap.BASE
                || base % 32 != 0) {
            throw new IllegalArgumentException("Invalid LOD view update");
        }
    }

    private void encode(RegistryFriendlyByteBuf buffer) {
        buffer.writeUtf(linkId, 256);
        buffer.writeLong(sequence);
        buffer.writeVarInt(radius);
        buffer.writeVarInt(base);
    }

    private static LodViewPayload decode(RegistryFriendlyByteBuf buffer) {
        return new LodViewPayload(
                buffer.readUtf(256), buffer.readLong(), buffer.readVarInt(), buffer.readVarInt());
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
