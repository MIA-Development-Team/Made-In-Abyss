package com.altnoir.mementoinabyss.impl.lod.network;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.server.LodServer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.UUID;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.handling.IPayloadContext;

/** A server-selected list of cache probes or releases. Only nonempty probes need a reply. */
public record LodCachePayload(
        String linkId,
        UUID world,
        long epoch,
        long id,
        int radius,
        boolean release,
        List<Request> requests)
        implements CustomPacketPayload {
    public static final Type<LodCachePayload> TYPE =
            new Type<>(MementoInAbyss.asResource("lod_cache"));
    public static final StreamCodec<RegistryFriendlyByteBuf, LodCachePayload> STREAM_CODEC =
            StreamCodec.ofMember(LodCachePayload::encode, LodCachePayload::decode);

    public static final int MAX_REQUESTS = 512;

    public record Request(long key) {}

    public LodCachePayload {
        if (linkId.isBlank()
                || linkId.length() > 256
                || epoch <= 0
                || id <= 0
                || radius < 1
                || radius > LodClipmap.MAX_RADIUS
                || requests.size() > MAX_REQUESTS)
            throw new IllegalArgumentException("Invalid LOD request");
        requests = List.copyOf(requests);
    }

    private void encode(RegistryFriendlyByteBuf buf) {
        buf.writeUtf(linkId, 256);
        buf.writeUUID(world);
        buf.writeLong(epoch);
        buf.writeLong(id);
        buf.writeVarInt(radius);
        buf.writeBoolean(release);
        buf.writeVarInt(requests.size());
        for (var request : requests) {
            buf.writeLong(request.key);
        }
    }

    private static LodCachePayload decode(RegistryFriendlyByteBuf buf) {
        String link = buf.readUtf(256);
        UUID world = buf.readUUID();
        long epoch = buf.readLong(), id = buf.readLong();
        int radius = buf.readVarInt();
        boolean release = buf.readBoolean();
        int count = buf.readVarInt();
        if (epoch <= 0
                || id <= 0
                || radius < 1
                || radius > LodClipmap.MAX_RADIUS
                || count < 0
                || count > MAX_REQUESTS)
            throw new IllegalArgumentException("Invalid LOD cache request");
        var requests = new ArrayList<Request>(count);
        for (int i = 0; i < count; i++) {
            requests.add(new Request(buf.readLong()));
        }
        return new LodCachePayload(link, world, epoch, id, radius, release, requests);
    }

    @Override
    public Type<LodCachePayload> type() {
        return TYPE;
    }

    /** Zero means missing or coarser than requested. The reply cannot select positions. */
    public record Reply(String linkId, long epoch, long id, long[] hashes)
            implements CustomPacketPayload {
        public static final Type<Reply> TYPE =
                new Type<>(MementoInAbyss.asResource("lod_cache_reply"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Reply> STREAM_CODEC =
                StreamCodec.ofMember(Reply::encode, Reply::decode);

        private void encode(RegistryFriendlyByteBuf buf) {
            buf.writeUtf(linkId, 256);
            buf.writeLong(epoch);
            buf.writeLong(id);
            buf.writeVarInt(hashes.length);
            var present = new BitSet(hashes.length);
            for (int i = 0; i < hashes.length; i++) if (hashes[i] != 0) present.set(i);
            buf.writeFixedBitSet(present, hashes.length);
            for (long hash : hashes) if (hash != 0) buf.writeLong(hash);
        }

        private static Reply decode(RegistryFriendlyByteBuf buf) {
            String link = buf.readUtf(256);
            long epoch = buf.readLong(), id = buf.readLong();
            int count = buf.readVarInt();
            if (count < 1 || count > MAX_REQUESTS)
                throw new IllegalArgumentException("Invalid LOD reply size");
            var hashes = new long[count];
            var present = buf.readFixedBitSet(count);
            for (int i = 0; i < count; i++) if (present.get(i)) hashes[i] = buf.readLong();
            return new Reply(link, epoch, id, hashes);
        }

        public static void handle(Reply payload, IPayloadContext context) {
            context.enqueueWork(
                    () -> {
                        if (context.player() instanceof ServerPlayer player)
                            LodServer.receiveCache(player, payload);
                    });
        }

        @Override
        public Type<Reply> type() {
            return TYPE;
        }
    }
}
