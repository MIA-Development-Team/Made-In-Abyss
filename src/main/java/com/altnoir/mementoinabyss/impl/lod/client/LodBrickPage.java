package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.impl.lod.LodClipmap;
import com.altnoir.mementoinabyss.impl.lod.LodFluid;
import com.altnoir.mementoinabyss.impl.lod.network.LodBatchPayload.Section;
import java.util.Objects;
import java.util.zip.CRC32C;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.core.Registry;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.biome.Biome;
import org.jspecify.annotations.Nullable;

/** One section in brick order. Disk pages use local palette indices, never GPU slots.
 * The cache worker owns a page until it has been stored and handed to the render thread. */
final class LodBrickPage {
    private static final int MASK_START = 256 + 128;
    static final int WORDS = MASK_START + 4;
    private static final int OCCUPANCY_SHIFT = 23;
    private static final int UNIFORM_MATERIAL = 1 << (OCCUPANCY_SHIFT - 1);
    final long key, hash;
    private final int[] palette, biomes;
    private final int[] stack = new int[10];
    private final int[] @Nullable [] rows = new int[9][];
    private int @Nullable [] colors;

    private LodBrickPage(long key, long hash, int[] palette, int[] biomes) {
        this.key = key;
        this.hash = hash;
        this.palette = palette;
        this.biomes = biomes;
    }

    static LodBrickPage prepare(Section section, int minSection, int count) {
        var page =
                new LodBrickPage(
                        section.key(), section.contentHash(), section.palette(), section.biomes());
        boolean fluid = false;
        for (int state : page.palette) fluid |= LodFluid.kind(state) != 0;
        for (int i = 0; i < 8; i++) {
            int origin = 8 * ((i & 1) + 16 * ((i >> 1 & 1) + 16 * (i >> 2)));
            page.stack[i] = page.brick(section, i, origin, fluid);
        }
        if (section.light().length > 4096) {
            int y = LodClipmap.y(section.key(), minSection);
            int[] plane = page.rows[8] = new int[WORDS];
            if (y == 0) writePlane(plane, 0, section, 4096);
            if (y == count - 1) writePlane(plane, 64, section, y == 0 ? 4352 : 4096);
        }
        return page;
    }

    // Consume the page once. Links can share the disk format even when their
    // material tables were populated in a completely different order.
    int[] install(LodMaterials resolver, LodBuffer mixed, LodBuffer tints) {
        int[] ids = new int[palette.length];
        for (int i = 0; i < palette.length; i++)
            if (palette[i] != 0) ids[i] = resolver.id(palette[i]);
        for (int i = 0; i < 8; i++) {
            int tag = stack[i];
            if (tag >= 0) {
                stack[i] = (tag & ~65535) | ids[tag & 65535];
                continue;
            }
            int[] row = Objects.requireNonNull(rows[i]);
            for (int j = 0; j < 256; j++) {
                int pair = row[j];
                row[j] = ids[pair & 65535] | (ids[pair >>> 16] << 16);
            }
            int slot = mixed.intern(row);
            if (slot > LodBrickMap.SLOT_MASK)
                throw new IllegalStateException("LOD brick pool exhausted");
            stack[i] = tag | slot;
        }
        if (colors != null) stack[8] = tints.intern(colors) * tints.stride + 1;
        if (rows[8] != null) stack[9] = mixed.intern(rows[8]) + 1;
        return stack;
    }

    void write(FriendlyByteBuf buf) {
        buf.writeLong(key);
        buf.writeLong(hash);
        buf.writeShort(palette.length);
        writeWords(buf, palette);
        buf.writeByte(biomes.length);
        writeWords(buf, biomes);
        for (int i = 0; i < 8; i++) {
            buf.writeInt(stack[i]);
            if (stack[i] < 0) writeWords(buf, Objects.requireNonNull(rows[i]));
        }
        buf.writeBoolean(rows[8] != null);
        if (rows[8] != null) writeWords(buf, rows[8]);
        buf.writeInt(checksum(buf, buf.writerIndex()));
    }

    static LodBrickPage read(FriendlyByteBuf buf, long key, long hash) {
        int end = buf.writerIndex() - Integer.BYTES;
        if (hash == 0
                || buf.getInt(end) != checksum(buf, end)
                || buf.readLong() != key
                || buf.readLong() != hash) throw new IllegalArgumentException("Damaged LOD page");
        int count = buf.readUnsignedShort();
        if (count < 1 || count > 4096) throw new IllegalArgumentException("Invalid LOD palette");
        int[] palette = readWords(buf, count);
        int n = buf.readUnsignedByte();
        if (n != 1 && n != 64) throw new IllegalArgumentException("Invalid LOD biomes");
        var page = new LodBrickPage(key, hash, palette, readWords(buf, n));
        for (int i = 0; i < 8; i++) {
            int tag = page.stack[i] = buf.readInt();
            if (tag < 0) {
                int[] row = page.rows[i] = readWords(buf, WORDS);
                for (int j = 0; j < 256; j++)
                    if ((row[j] & 65535) >= count || (row[j] >>> 16) >= count)
                        throw new IllegalArgumentException("Invalid LOD material index");
            } else if ((tag & 65535) >= count)
                throw new IllegalArgumentException("Invalid LOD material index");
        }
        if (buf.readBoolean()) page.rows[8] = readWords(buf, WORDS);
        buf.skipBytes(Integer.BYTES);
        return page;
    }

    private static int checksum(FriendlyByteBuf buf, int length) {
        var crc = new CRC32C();
        crc.update(buf.array(), buf.arrayOffset(), length);
        return (int) crc.getValue();
    }

    private static void writeWords(FriendlyByteBuf buf, int[] words) {
        for (int word : words) buf.writeInt(word);
    }

    private static int[] readWords(FriendlyByteBuf buf, int length) {
        int[] words = new int[length];
        for (int i = 0; i < length; i++) words[i] = buf.readInt();
        return words;
    }

    void tint(Registry<Biome> registry) {
        if (palette.length == 1 && palette[0] == 0) return;
        int[] data = new int[64 * 4];
        colors = data;
        int x = SectionPos.x(key), z = SectionPos.z(key), level = LodClipmap.level(key);
        int[] ids = biomes;
        for (int i = 0; i < 64; i++) {
            int biomeId = ids[ids.length == 1 ? 0 : i];
            if (i >= 16 && (ids.length == 1 || ids[i - 16] == biomeId)) {
                System.arraycopy(data, (i - 16) * 4, data, i * 4, 4);
                continue;
            }
            var biome = registry.byId(biomeId);
            if (biome == null) continue;
            int wx = (x * 16 + (i & 3) * 4 + 2) << level, wz = (z * 16 + (i & 12) + 2) << level;
            data[4 * i] = BiomeColors.GRASS_COLOR_RESOLVER.getColor(biome, wx, wz);
            data[4 * i + 1] = BiomeColors.FOLIAGE_COLOR_RESOLVER.getColor(biome, wx, wz);
            data[4 * i + 2] = BiomeColors.DRY_FOLIAGE_COLOR_RESOLVER.getColor(biome, wx, wz);
            data[4 * i + 3] = BiomeColors.WATER_COLOR_RESOLVER.getColor(biome, wx, wz);
        }
    }

    private static void writePlane(int[] stack, int offset, Section section, int cursor) {
        for (int i = 0; i < 256; i += 4) {
            int packed = 0;
            for (int j = 0; j < 4; j++) packed |= section.light(cursor + i + j) << (j * 8);
            stack[offset + i / 4] = packed;
        }
    }

    private int brick(Section section, int index, int origin, boolean hasFluid) {
        int first = section.index(origin) | section.light(origin) << 16;
        if (palette.length == 1 && section.uniformLight()) return first;
        int[] data = null;
        int i = 0, mask = 0, uniform = UNIFORM_MATERIAL;
        for (int y = 0; y < 8; y++)
            for (int z = 0; z < 8; z++) {
                int row = origin + 16 * (z + y * 16);
                int octant = (y >= 4 ? 4 : 0) | (z >= 4 ? 2 : 0);
                for (int x = 0; x < 8; x++, i++) {
                    int material = section.index(row + x);
                    if (material != (first & 65535)) uniform = 0;
                    int light = section.light(row + x);
                    if (palette[material] != 0) mask |= 1 << (octant + (x >= 4 ? 1 : 0));
                    if (data == null) {
                        if ((material | light << 16) == first) continue;
                        data = new int[WORDS];
                        for (int j = 0; j < i; j++) put(data, j, first & 65535, first >>> 16);
                    }
                    put(data, i, material, light);
                }
            }
        if (data == null) return first;
        if (hasFluid && uniform == 0) markUniformCells(data);
        rows[index] = data;
        return Integer.MIN_VALUE | (mask << OCCUPANCY_SHIFT) | uniform;
    }

    // The index packs Y, Z and X as three bits each. Clear the low bits on each
    // axis to compare with the first material of the sub-brick, ignoring light.
    private static void markUniformCells(int[] data) {
        long pairs = -1L;
        int octants = 255;
        for (int i = 0; i < 512; i++) {
            int x = i & 7, z = i >> 3 & 7, y = i >> 6;
            int id = data[i >> 1] >>> ((i & 1) * 16) & 65535;
            if (id != (data[(i & 0b110_110_110) >> 1] & 65535))
                pairs &= ~(1L << ((x >> 1) + (z >> 1) * 4 + (y >> 1) * 16));
            if (id != (data[(i & 0b100_100_100) >> 1] & 65535))
                octants &= ~(1 << ((x >> 2) + (z >> 2) * 2 + (y >> 2) * 4));
        }
        data[MASK_START] = (int) pairs;
        data[MASK_START + 1] = (int) (pairs >>> 32);
        data[MASK_START + 2] = octants;
    }

    private static void put(int[] data, int i, int material, int light) {
        data[i >> 1] |= material << ((i & 1) * 16);
        data[256 + (i >> 2)] |= light << ((i & 3) * 8);
    }
}
