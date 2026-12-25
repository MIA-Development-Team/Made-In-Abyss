package com.altnoir.mementoinabyss.impl.lod.network;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.server.LodServer;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/** Only acknowledges a bounded network packet for flow control. Each section is self-contained. */
public record LodReceiptPayload(String linkId, long epoch, long id, boolean accepted)
        implements CustomPacketPayload {
    public static final Type<LodReceiptPayload> TYPE =
            new Type<>(MementoInAbyss.asResource("lod_receipt"));
    public static final StreamCodec<RegistryFriendlyByteBuf, LodReceiptPayload> STREAM_CODEC =
            StreamCodec.ofMember(LodReceiptPayload::encode, LodReceiptPayload::decode);

    public static LodReceiptPayload of(LodBatchPayload batch, boolean accepted) {
        return new LodReceiptPayload(batch.linkId(), batch.epoch(), batch.id(), accepted);
    }

    private void encode(RegistryFriendlyByteBuf buf) {
        buf.writeUtf(linkId, 256);
        buf.writeLong(epoch);
        buf.writeLong(id);
        buf.writeBoolean(accepted);
    }

    private static LodReceiptPayload decode(RegistryFriendlyByteBuf buf) {
        return new LodReceiptPayload(
                buf.readUtf(256), buf.readLong(), buf.readLong(), buf.readBoolean());
    }

    public static void handle(LodReceiptPayload payload, IPayloadContext context) {
        context.enqueueWork(
                () -> {
                    if (context.player() instanceof ServerPlayer player)
                        LodServer.receiveLodReceipt(player, payload);
                });
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
