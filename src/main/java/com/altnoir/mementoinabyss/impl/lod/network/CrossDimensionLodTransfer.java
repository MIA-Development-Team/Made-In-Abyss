package com.altnoir.mementoinabyss.impl.lod.network;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.world.level.ChunkPos;

/** Section cell widths in Y order. Zero means outside the requested footprint.
 * A camera move can change the layout without changing the source revision, so deltas
 * identify the last committed transfer, not just its terrain revision. */
public record CrossDimensionLodTransfer(
        String linkId,
        int displayYOffset,
        int radius,
        long streamEpoch,
        long transferId,
        long baseTransferId,
        long targetRevision,
        int chunkX,
        int chunkZ,
        int minY,
        List<Integer> cells,
        int updateCount) {
    public CrossDimensionLodTransfer {
        cells = List.copyOf(cells);
        if (linkId.isBlank()
                || linkId.length() > 256
                || displayYOffset < -65_536
                || displayYOffset > 65_536
                || radius <= 0
                || radius > 16_384
                || streamEpoch <= 0
                || baseTransferId < 0
                || targetRevision <= 0
                || baseTransferId >= transferId
                || minY < -65_536
                || minY > 65_536
                || minY % 16 != 0
                || cells.isEmpty()
                || cells.size() > 1024
                || updateCount < 0)
            throw new IllegalArgumentException("Invalid LOD transfer envelope");
        int volume = 0, resident = 0;
        for (int cell : cells) {
            if (cell == 0) continue;
            if (cell < 1 || cell > 16 || Integer.bitCount(cell) != 1)
                throw new IllegalArgumentException("Invalid LOD section cell size");
            int width = 16 / cell;
            volume += width * width * width;
            resident++;
        }
        if (volume > 262144
                || resident == 0
                || updateCount > resident
                || baseTransferId == 0 && updateCount != resident)
            throw new IllegalArgumentException("Invalid LOD transfer layout");
    }

    public int sectionCount() {
        return cells.size();
    }

    void encode(RegistryFriendlyByteBuf buffer) {
        buffer.writeUtf(linkId, 256);
        buffer.writeInt(displayYOffset);
        buffer.writeVarInt(radius);
        buffer.writeLong(streamEpoch);
        buffer.writeLong(transferId);
        buffer.writeLong(baseTransferId);
        buffer.writeLong(targetRevision);
        buffer.writeInt(chunkX);
        buffer.writeInt(chunkZ);
        buffer.writeInt(minY);
        buffer.writeVarInt(sectionCount());
        for (int cell : cells) buffer.writeByte(cell);
        buffer.writeVarInt(updateCount);
    }

    static CrossDimensionLodTransfer decode(RegistryFriendlyByteBuf buffer) {
        return new CrossDimensionLodTransfer(
                buffer.readUtf(256),
                buffer.readInt(),
                buffer.readVarInt(),
                buffer.readLong(),
                buffer.readLong(),
                buffer.readLong(),
                buffer.readLong(),
                buffer.readInt(),
                buffer.readInt(),
                buffer.readInt(),
                readCells(buffer),
                buffer.readVarInt());
    }

    private static List<Integer> readCells(RegistryFriendlyByteBuf buffer) {
        int count = buffer.readVarInt();
        if (count < 1 || count > 1024)
            throw new IllegalArgumentException("Invalid LOD section count");
        List<Integer> cells = new ArrayList<>(count);
        for (int i = 0; i < count; i++) cells.add((int) buffer.readUnsignedByte());
        return cells;
    }

    int encodedSize() {
        int utfBytes = linkId.getBytes(StandardCharsets.UTF_8).length;
        return VarInt.getByteSize(utfBytes)
                + utfBytes
                + 4
                + VarInt.getByteSize(radius)
                + 32
                + 8
                + sectionCount()
                + 4
                + VarInt.getByteSize(sectionCount())
                + VarInt.getByteSize(updateCount);
    }

    public boolean replacement() {
        return baseTransferId == 0;
    }

    public long chunkKey() {
        return ChunkPos.pack(chunkX, chunkZ);
    }
}
