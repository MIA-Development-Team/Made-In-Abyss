package com.altnoir.mementoinabyss.impl.lod.network;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodLightLayers;
import com.altnoir.mementoinabyss.impl.lod.LodQuality;
import com.google.common.hash.Hashing;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import lombok.Getter;
import lombok.experimental.Accessors;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;

/** Independently applicable clipmap sections, grouped only to amortize packet overhead. */
public record LodBatchPayload(
        String linkId, long epoch, long id, int radius, List<Section> sections)
        implements CustomPacketPayload {
    public static final int MAX_ENCODED_BYTES = 32 * 1024;
    public static final int MAX_SECTIONS = 128;
    public static final Type<LodBatchPayload> TYPE =
            new Type<>(MementoInAbyss.asResource("lod_sections"));
    public static final StreamCodec<RegistryFriendlyByteBuf, LodBatchPayload> STREAM_CODEC =
            StreamCodec.ofMember(LodBatchPayload::encode, LodBatchPayload::decode);

    public LodBatchPayload {
        if (linkId.isBlank()
                || linkId.length() > 256
                || epoch <= 0
                || id <= 0
                || radius < 1
                || radius > LodClipmap.MAX_RADIUS
                || sections.isEmpty()
                || sections.size() > MAX_SECTIONS)
            throw new IllegalArgumentException("Invalid LOD batch");
        sections = List.copyOf(sections);
        if (size(linkId, radius, sections) > MAX_ENCODED_BYTES)
            throw new IllegalArgumentException("Oversized LOD batch");
    }

    public static int headerSize(String linkId, int radius, int count) {
        int length = linkId.getBytes(StandardCharsets.UTF_8).length;
        return VarInt.getByteSize(length)
                + length
                + 16
                + VarInt.getByteSize(radius)
                + VarInt.getByteSize(count)
                + 4;
    }

    private static int size(String linkId, int radius, List<Section> sections) {
        int bytes = headerSize(linkId, radius, sections.size());
        for (var section : sections) bytes += section.encodedSize;
        return bytes;
    }

    public int encodedSize() {
        return size(linkId, radius, sections);
    }

    public int retainedBytes() {
        int bytes = 128;
        for (var section : sections)
            bytes +=
                    168
                            + section.biomes.length * Integer.BYTES
                            + section.light.length
                            + section.palette.length * Integer.BYTES
                            + section.indices.getRaw().length * Long.BYTES;
        return bytes;
    }

    private static int checksum(RegistryFriendlyByteBuf buffer, int start, int end) {
        var crc = new CRC32();
        crc.update(buffer.nioBuffer(start, end - start));
        return (int) crc.getValue();
    }

    private void encode(RegistryFriendlyByteBuf buffer) {
        int start = buffer.writerIndex();
        buffer.writeUtf(linkId, 256);
        buffer.writeLong(epoch);
        buffer.writeLong(id);
        buffer.writeVarInt(radius);
        buffer.writeVarInt(sections.size());
        for (Section section : sections) section.write(buffer);
        buffer.writeInt(checksum(buffer, start, buffer.writerIndex()));
    }

    private static LodBatchPayload decode(RegistryFriendlyByteBuf buffer) {
        if (buffer.readableBytes() > MAX_ENCODED_BYTES)
            throw new IllegalArgumentException("Oversized LOD batch");
        int start = buffer.readerIndex();
        String link = buffer.readUtf(256);
        long epoch = buffer.readLong(), id = buffer.readLong();
        int radius = buffer.readVarInt(), count = buffer.readVarInt();
        if (count < 1 || count > MAX_SECTIONS)
            throw new IllegalArgumentException("Invalid LOD batch count");
        List<Section> sections = new ArrayList<>(count);
        for (int i = 0; i < count; i++) sections.add(Section.read(buffer));
        if (buffer.readableBytes() != Integer.BYTES
                || checksum(buffer, start, buffer.readerIndex()) != buffer.readInt())
            throw new IllegalArgumentException("Invalid LOD batch length or checksum");
        return new LodBatchPayload(link, epoch, id, radius, sections);
    }

    /** Native YZX order (X fastest). The palette holds block IDs or LodFluid entries. Zero is air. */
    @Accessors(fluent = true)
    public static final class Section {
        @Getter private final long key;
        private volatile long hash;
        @Getter private final int[] palette, biomes;
        @Getter private final BitStorage indices;
        @Getter private final byte[] light;
        @Getter private final int encodedSize, quality;
        @Getter private final LodQuality minimum;

        public Section(
                long key,
                int[] biomes,
                int[] palette,
                BitStorage indices,
                byte[] light,
                int quality) {
            this.quality = quality;
            minimum = LodQuality.minimum(quality);
            int level = LodClipmap.level(key);
            if ((level == 0 && (minimum == LodQuality.PREVIEW || quality != minimum.uniform()))
                    || level >= LodClipmap.LEVELS
                    || palette.length == 0
                    || palette.length > 4096
                    || indices.getSize() != 4096
                    || indices.getBits() != 32 - Integer.numberOfLeadingZeros(palette.length - 1)
                    || (biomes.length != 1 && biomes.length != 64)
                    || light.length < 1
                    || light.length > 4608)
                throw new IllegalArgumentException("Invalid LOD section");
            int bytes = Long.BYTES + Short.BYTES + 1 + VarInt.getByteSize(palette.length);
            for (int id : biomes) {
                if (id < 0) throw new IllegalArgumentException("Invalid biome");
                bytes += VarInt.getByteSize(id);
            }
            for (int state : palette) {
                if (state < 0) throw new IllegalArgumentException("Negative block state");
                bytes += VarInt.getByteSize(state);
            }
            if ((1 << indices.getBits()) != palette.length) {
                for (int i = 0; i < indices.getSize(); i++)
                    if (indices.get(i) >= palette.length)
                        throw new IllegalArgumentException("Invalid LOD palette index");
            }
            this.key = key;
            this.biomes = biomes;
            this.palette = palette;
            this.indices = indices;
            this.light = light;
            this.encodedSize =
                    bytes
                            + indices.getRaw().length * Long.BYTES
                            + VarInt.getByteSize(light.length)
                            + light.length;
        }

        public boolean preview(int octant) {
            return ((quality >> (2 * octant)) & 3) == LodQuality.PREVIEW.ordinal();
        }

        public void write(FriendlyByteBuf buffer) {
            buffer.writeLong(key);
            buffer.writeShort(quality);
            buffer.writeByte(biomes.length);
            for (int id : biomes) buffer.writeVarInt(id);
            buffer.writeVarInt(palette.length);
            for (int state : palette) buffer.writeVarInt(state);
            for (long word : indices.getRaw()) buffer.writeLong(word);
            buffer.writeVarInt(light.length);
            buffer.writeBytes(light);
        }

        public boolean validFor(int minSection, int count) {
            int level = LodClipmap.level(key);
            int y = LodClipmap.y(key, minSection);
            int size = level == 0 ? LodLightLayers.packedSize(y, count) : 4096;
            return y >= 0
                    && y < Math.ceilDiv(count, 1 << level)
                    && (light.length == 1 || light.length == size);
        }

        public static Section read(FriendlyByteBuf buffer) {
            long key = buffer.readLong();
            int quality = buffer.readUnsignedShort();
            int count = buffer.readUnsignedByte();
            if (count != 1 && count != 64)
                throw new IllegalArgumentException("Invalid biome count");
            int[] biomes = new int[count];
            for (int i = 0; i < count; i++) biomes[i] = buffer.readVarInt();
            int paletteSize = buffer.readVarInt();
            int volume = 4096;
            if (paletteSize <= 0 || paletteSize > volume) {
                throw new IllegalArgumentException("Invalid LOD section header");
            }
            int[] palette = new int[paletteSize];
            for (int i = 0; i < paletteSize; i++) palette[i] = buffer.readVarInt();
            int bits = Integer.SIZE - Integer.numberOfLeadingZeros(paletteSize - 1);
            BitStorage indices =
                    bits == 0 ? new ZeroBitStorage(volume) : new SimpleBitStorage(bits, volume);
            long[] raw = indices.getRaw();
            for (int i = 0; i < raw.length; i++) raw[i] = buffer.readLong();
            int sizeBytes = buffer.readVarInt();
            if (sizeBytes < 1 || sizeBytes > 4608)
                throw new IllegalArgumentException("Invalid LOD light volume");
            byte[] light = new byte[sizeBytes];
            buffer.readBytes(light);
            return new Section(key, biomes, palette, indices, light, quality);
        }

        /** Zero is reserved for a cache miss. */
        public long contentHash() {
            if (hash != 0) return hash;
            var digest =
                    Hashing.murmur3_128()
                            .newHasher()
                            .putLong(key)
                            .putInt(quality)
                            .putInt(biomes.length)
                            .putInt(palette.length);
            for (int sample : biomes) digest.putInt(sample);
            for (int state : palette) digest.putInt(state);
            for (long word : indices.getRaw()) digest.putLong(word);
            long value = digest.putBytes(light).hash().asLong();
            hash = value == 0 ? 1 : value;
            return hash;
        }

        public boolean uniformLight() {
            return light.length == 1;
        }

        public int light(int index) {
            return light[uniformLight() ? 0 : index] & 255;
        }

        public int index(int i) {
            return indices.get(i);
        }
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
