package com.altnoir.mementoinabyss.impl.lod.network;

import com.altnoir.mementoinabyss.MementoInAbyss;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** Low-frequency server state used only by the F3 cross-dimension LOD entry. */
public record LodDebugPayload(
        String linkId,
        int loaded,
        int saved,
        int generated,
        int hits,
        long cacheBytes,
        int generating,
        int failures,
        int queued,
        int active,
        int retrying)
        implements CustomPacketPayload {
    public static final Type<LodDebugPayload> TYPE =
            new Type<>(MementoInAbyss.asResource("cross_dimension_lod_debug"));
    public static final StreamCodec<RegistryFriendlyByteBuf, LodDebugPayload> STREAM_CODEC =
            StreamCodec.ofMember(LodDebugPayload::encode, LodDebugPayload::decode);

    private void encode(RegistryFriendlyByteBuf buffer) {
        buffer.writeUtf(linkId, 256);
        buffer.writeVarInt(loaded);
        buffer.writeVarInt(saved);
        buffer.writeVarInt(generated);
        buffer.writeVarInt(hits);
        buffer.writeVarLong(cacheBytes);
        buffer.writeVarInt(generating);
        buffer.writeVarInt(failures);
        buffer.writeVarInt(queued);
        buffer.writeVarInt(active);
        buffer.writeVarInt(retrying);
    }

    private static LodDebugPayload decode(RegistryFriendlyByteBuf buffer) {
        return new LodDebugPayload(
                buffer.readUtf(256),
                buffer.readVarInt(),
                buffer.readVarInt(),
                buffer.readVarInt(),
                buffer.readVarInt(),
                buffer.readVarLong(),
                buffer.readVarInt(),
                buffer.readVarInt(),
                buffer.readVarInt(),
                buffer.readVarInt(),
                buffer.readVarInt());
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
