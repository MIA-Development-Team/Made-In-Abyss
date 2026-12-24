package com.altnoir.mementoinabyss.impl.lod.network;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.server.LodServer;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/** Client preference used to stop server-side streaming work for that player. */
public record LodControlPayload(boolean active) implements CustomPacketPayload {
    public static final Type<LodControlPayload> TYPE =
            new Type<>(MementoInAbyss.asResource("cross_dimension_lod_control"));
    public static final StreamCodec<RegistryFriendlyByteBuf, LodControlPayload> STREAM_CODEC =
            StreamCodec.ofMember(LodControlPayload::encode, LodControlPayload::decode);

    private void encode(RegistryFriendlyByteBuf buffer) {
        buffer.writeBoolean(active);
    }

    private static LodControlPayload decode(RegistryFriendlyByteBuf buffer) {
        return new LodControlPayload(buffer.readBoolean());
    }

    public static void handle(LodControlPayload payload, IPayloadContext context) {
        context.enqueueWork(
                () -> {
                    if (context.player() instanceof ServerPlayer player) {
                        LodServer.setClientActive(player, payload.active);
                    }
                });
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
