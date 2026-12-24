package com.altnoir.mementoinabyss.impl.lod.network;

import com.altnoir.mementoinabyss.MementoInAbyss;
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

/** A bounded, ordered list of server-selected columns. Replies cannot select coordinates. */
public record LodCachePayload(
        String linkId, UUID world, long epoch, long id, int radius, List<Request> requests)
        implements CustomPacketPayload {
    public static final Type<LodCachePayload> TYPE =
            new Type<>(MementoInAbyss.asResource("lod_cache"));
    public static final StreamCodec<RegistryFriendlyByteBuf, LodCachePayload> STREAM_CODEC =
            StreamCodec.ofMember(LodCachePayload::encode, LodCachePayload::decode);

    public record Request(long key, List<Integer> cells) {}

    public static int batchSize(int height) {
        // Leave room for packet headers even when every section has a distinct hash.
        return Math.min(64, 3500 / height);
    }

    private void encode(RegistryFriendlyByteBuf buf) {
        buf.writeUtf(linkId, 256);
        buf.writeUUID(world);
        buf.writeLong(epoch);
        buf.writeLong(id);
        buf.writeVarInt(radius);
        buf.writeVarInt(requests.size());
        for (var request : requests) {
            buf.writeLong(request.key);
            buf.writeVarInt(request.cells.size());
            for (int cell : request.cells) buf.writeByte(cell);
        }
    }

    private static LodCachePayload decode(RegistryFriendlyByteBuf buf) {
        String link = buf.readUtf(256);
        UUID world = buf.readUUID();
        long epoch = buf.readLong(), id = buf.readLong();
        int radius = buf.readVarInt(), count = buf.readVarInt();
        if (epoch <= 0 || id <= 0 || radius < 1 || radius > 2048 || count < 1 || count > 64)
            throw new IllegalArgumentException("Invalid LOD cache request");
        var requests = new ArrayList<Request>(count);
        for (int i = 0; i < count; i++) {
            long key = buf.readLong();
            var cells = LodTransfer.readCells(buf);
            if (count > batchSize(cells.size()))
                throw new IllegalArgumentException("Oversized LOD cache request");
            requests.add(new Request(key, cells));
        }
        return new LodCachePayload(link, world, epoch, id, radius, requests);
    }

    @Override
    public Type<LodCachePayload> type() {
        return TYPE;
    }

    /** Empty array for a missing column. Zero for a missing or insufficiently detailed section. */
    public record Reply(String linkId, long epoch, long id, List<long[]> hashes)
            implements CustomPacketPayload {
        public static final Type<Reply> TYPE =
                new Type<>(MementoInAbyss.asResource("lod_cache_reply"));
        public static final StreamCodec<RegistryFriendlyByteBuf, Reply> STREAM_CODEC =
                StreamCodec.ofMember(Reply::encode, Reply::decode);

        private void encode(RegistryFriendlyByteBuf buf) {
            buf.writeUtf(linkId, 256);
            buf.writeLong(epoch);
            buf.writeLong(id);
            buf.writeVarInt(hashes.size());
            for (long[] column : hashes) {
                buf.writeVarInt(column.length);
                var present = new BitSet(column.length);
                for (int y = 0; y < column.length; y++) if (column[y] != 0) present.set(y);
                buf.writeFixedBitSet(present, column.length);
                for (long hash : column) if (hash != 0) buf.writeLong(hash);
            }
        }

        private static Reply decode(RegistryFriendlyByteBuf buf) {
            String link = buf.readUtf(256);
            long epoch = buf.readLong(), id = buf.readLong();
            int count = buf.readVarInt();
            if (count < 1 || count > 64)
                throw new IllegalArgumentException("Invalid LOD reply size");
            var hashes = new ArrayList<long[]>(count);
            for (int n = 0; n < count; n++) {
                int size = buf.readVarInt();
                if (size < 0 || size > 1024 || size * count > 3500)
                    throw new IllegalArgumentException("Invalid LOD digest count");
                long[] column = new long[size];
                var present = buf.readFixedBitSet(size);
                for (int y = 0; y < size; y++) if (present.get(y)) column[y] = buf.readLong();
                hashes.add(column);
            }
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
