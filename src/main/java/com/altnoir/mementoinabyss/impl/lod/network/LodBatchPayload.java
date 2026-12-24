package com.altnoir.mementoinabyss.impl.lod.network;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.google.common.hash.Hashing;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;
import lombok.Getter;
import lombok.experimental.Accessors;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import org.jspecify.annotations.Nullable;

/** One bounded part of an atomic column transfer. The last part also carries the commit marker. */
public record LodBatchPayload(LodTransfer transfer, List<Section> sections, boolean commit)
        implements CustomPacketPayload {
    public static final int MAX_ENCODED_BYTES = 32 * 1024;
    public static final int MAX_SECTIONS = 128;
    public static final Type<LodBatchPayload> TYPE =
            new Type<>(
                    Identifier.fromNamespaceAndPath(
                            MementoInAbyss.ID, "cross_dimension_lod_batch"));
    public static final StreamCodec<RegistryFriendlyByteBuf, LodBatchPayload> STREAM_CODEC =
            StreamCodec.ofMember(LodBatchPayload::encode, LodBatchPayload::decode);

    public LodBatchPayload {
        if (sections.size() > MAX_SECTIONS
                || sections.size() > transfer.updateCount()
                || sections.isEmpty() && !commit) {
            throw new IllegalArgumentException("Invalid LOD batch");
        }
        sections = List.copyOf(sections);
        boolean[] seen = new boolean[transfer.sectionCount()];
        for (Section section : sections) {
            int size = 16 / section.cellSize();
            if (section.sectionY() >= seen.length
                    || seen[section.sectionY()]
                    || section.cellSize() != transfer.cells().get(section.sectionY())
                    || section.revision() != transfer.targetRevision()
                    || section.volume() != size * size * size
                    || section.light.length != 1
                            && section.light.length
                                    != lightSize(size, section.sectionY, transfer.sectionCount())) {
                throw new IllegalArgumentException("Invalid LOD batch section layout/revision");
            }
            seen[section.sectionY()] = true;
        }
        if (encodedSize(transfer, sections) > MAX_ENCODED_BYTES)
            throw new IllegalArgumentException("Oversized LOD batch");
    }

    /** Returns null when the remaining tick budget cannot fit the next section. Never exceeds either bound. */
    public static @Nullable LodBatchPayload pack(
            LodTransfer transfer, List<Section> updates, int offset, int byteBudget) {
        if (updates.size() != transfer.updateCount() || offset < 0 || offset > updates.size()) {
            throw new IllegalArgumentException("Invalid LOD batch cursor");
        }
        int limit = Math.min(byteBudget, MAX_ENCODED_BYTES);
        // Reserve the largest possible section-count VarInt, including when crossing 127 entries.
        int bytes = headerSize(transfer) + VarInt.getByteSize(MAX_SECTIONS);
        if (bytes > limit) return null;
        int end = offset;
        while (end < updates.size() && end - offset < MAX_SECTIONS) {
            int next = updates.get(end).encodedSize();
            if (bytes + next > limit) break;
            bytes += next;
            end++;
        }
        if (end == offset && offset < updates.size()) return null;
        return new LodBatchPayload(transfer, updates.subList(offset, end), end == updates.size());
    }

    /** Estimate the heap occupied by decoded sections in the receive queue. */
    public int retainedBytes() {
        int bytes = 128 + transfer.sectionCount() * Integer.BYTES;
        for (var section : sections)
            bytes +=
                    168
                            + section.light.length
                            + section.palette().length * Integer.BYTES
                            + section.indices.getRaw().length * Long.BYTES;
        return bytes;
    }

    public int encodedSize() {
        return encodedSize(transfer, sections);
    }

    private static int encodedSize(LodTransfer t, List<Section> sections) {
        int bytes = headerSize(t) + VarInt.getByteSize(sections.size());
        for (Section section : sections) bytes += section.encodedSize();
        return bytes;
    }

    private static int headerSize(LodTransfer t) {
        return t.encodedSize() + 1 + 4; // commit and CRC
    }

    // YZX volume, then the exterior bottom/top plane on the two dimension boundaries.
    private static int lightSize(int width, int section, int count) {
        return width * width * (width + (section == 0 ? 1 : 0) + (section == count - 1 ? 1 : 0));
    }

    private static int checksum(RegistryFriendlyByteBuf buffer, int start, int end) {
        var crc = new CRC32();
        crc.update(buffer.nioBuffer(start, end - start));
        return (int) crc.getValue();
    }

    private void encode(RegistryFriendlyByteBuf buffer) {
        int start = buffer.writerIndex();
        transfer.encode(buffer);
        buffer.writeBoolean(commit);
        buffer.writeVarInt(sections.size());
        for (Section section : sections) section.write(buffer);
        buffer.writeInt(checksum(buffer, start, buffer.writerIndex()));
    }

    private static LodBatchPayload decode(RegistryFriendlyByteBuf buffer) {
        if (buffer.readableBytes() > MAX_ENCODED_BYTES)
            throw new IllegalArgumentException("Oversized LOD batch");
        int start = buffer.readerIndex();
        var transfer = LodTransfer.decode(buffer);
        boolean commit = buffer.readBoolean();
        int count = buffer.readVarInt();
        if (count < 0
                || count > MAX_SECTIONS
                || count > transfer.updateCount()
                || count == 0 && !commit) {
            throw new IllegalArgumentException("Invalid LOD batch count");
        }
        List<Section> sections = new ArrayList<>(count);
        for (int n = 0; n < count; n++) {
            sections.add(Section.read(buffer, transfer.cells()));
        }
        if (buffer.readableBytes() != Integer.BYTES
                || checksum(buffer, start, buffer.readerIndex()) != buffer.readInt())
            throw new IllegalArgumentException("Invalid LOD batch length or checksum");
        return new LodBatchPayload(transfer, sections, commit);
    }

    /** Native YZX order (X fastest). Palette values are state IDs, with zero denoting air. */
    @Accessors(fluent = true)
    public static final class Section {
        @Getter private final int sectionY, biome, cellSize;
        @Getter private final long revision;
        @Getter private final int[] palette;
        @Getter private final BitStorage indices;
        @Getter private final byte[] light;
        @Getter private final int encodedSize;

        public Section(
                int sectionY,
                long revision,
                int biome,
                int[] palette,
                BitStorage indices,
                byte[] light) {
            if (sectionY < 0
                    || sectionY >= 1024
                    || revision <= 0
                    || biome < 0
                    || palette.length == 0
                    || light.length < 1
                    || light.length > 4608
                    || indices.getSize() < palette.length
                    || indices.getSize() > 4096
                    || indices.getBits()
                            != Integer.SIZE - Integer.numberOfLeadingZeros(palette.length - 1)) {
                throw new IllegalArgumentException("Invalid LOD section");
            }
            int bytes =
                    VarInt.getByteSize(sectionY)
                            + Long.BYTES
                            + VarInt.getByteSize(biome)
                            + VarInt.getByteSize(palette.length);
            for (int state : palette) {
                if (state < 0) throw new IllegalArgumentException("Negative block state");
                bytes += VarInt.getByteSize(state);
            }
            if ((1 << indices.getBits()) != palette.length) {
                for (int i = 0; i < indices.getSize(); i++)
                    if (indices.get(i) >= palette.length)
                        throw new IllegalArgumentException("Invalid LOD palette index");
            }
            this.cellSize =
                    switch (indices.getSize()) {
                        case 4096 -> 1;
                        case 512 -> 2;
                        case 64 -> 4;
                        case 8 -> 8;
                        case 1 -> 16;
                        default -> throw new IllegalArgumentException("Invalid LOD section volume");
                    };
            this.sectionY = sectionY;
            this.biome = biome;
            this.revision = revision;
            this.palette = palette;
            this.indices = indices;
            this.light = light;
            this.encodedSize = bytes + indices.getRaw().length * Long.BYTES + 1 + light.length;
        }

        public void write(FriendlyByteBuf buffer) {
            buffer.writeVarInt(sectionY);
            buffer.writeLong(revision);
            buffer.writeVarInt(biome);
            buffer.writeVarInt(palette.length);
            for (int state : palette) buffer.writeVarInt(state);
            for (long word : indices.getRaw()) buffer.writeLong(word);
            buffer.writeBoolean(light.length == 1);
            buffer.writeBytes(light);
        }

        public static Section read(FriendlyByteBuf buffer, List<Integer> cells) {
            int index = buffer.readVarInt();
            long revision = buffer.readLong();
            int biome = buffer.readVarInt();
            int paletteSize = buffer.readVarInt();
            if (index < 0 || index >= cells.size() || cells.get(index) == 0)
                throw new IllegalArgumentException("Invalid LOD section index");
            int size = 16 / cells.get(index);
            int volume = size * size * size;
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
            int sizeBytes = buffer.readBoolean() ? 1 : lightSize(size, index, cells.size());
            byte[] light = new byte[sizeBytes];
            buffer.readBytes(light);
            return new Section(index, revision, biome, palette, indices, light);
        }

        /** Zero is reserved for a cache miss. Revisions are local to a server session. */
        public long contentHash() {
            var hash =
                    Hashing.murmur3_128()
                            .newHasher()
                            .putInt(sectionY)
                            .putInt(cellSize)
                            .putInt(biome)
                            .putInt(palette.length);
            for (int state : palette) hash.putInt(state);
            for (long word : indices.getRaw()) hash.putLong(word);
            long value = hash.putBytes(light).hash().asLong();
            return value == 0 ? 1 : value;
        }

        public boolean uniformLight() {
            return light.length == 1;
        }

        public int light(int index) {
            return light[uniformLight() ? 0 : index] & 255;
        }

        public int volume() {
            return indices.getSize();
        }

        public int index(int i) {
            return indices.get(i);
        }

        public boolean sameContent(Section other) {
            return sectionY == other.sectionY
                    && biome == other.biome
                    && revision == other.revision
                    && Arrays.equals(palette, other.palette)
                    && Arrays.equals(light, other.light)
                    && volume() == other.volume()
                    && Arrays.equals(indices.getRaw(), other.indices.getRaw());
        }
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
