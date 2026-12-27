package com.altnoir.mementoinabyss.impl.lod.client;

import com.altnoir.mementoinabyss.compat.MiaMods;
import com.altnoir.mementoinabyss.compat.iris.IrisRenderCompat;
import com.altnoir.mementoinabyss.compat.sodium.SodiumLodCompat;
import com.altnoir.mementoinabyss.impl.lod.LodFluid;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.ARGB;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.neoforged.neoforge.client.config.NeoForgeClientConfig;
import org.jspecify.annotations.Nullable;

/** Each face has a base and optional overlay, each with an affine UV map, tint and lighting. */
final class LodMaterials {
    private static final Direction[] FACES = {
        Direction.WEST,
        Direction.EAST,
        Direction.DOWN,
        Direction.UP,
        Direction.NORTH,
        Direction.SOUTH
    };
    private static final int LAYER_WORDS = 8;
    private static final int CUTOUT = 1 << 28;
    private static final int GEOMETRY_WORD =
            2 * LAYER_WORDS - 1; // Unused first overlay's light field
    // The final layer carries per-material metadata, independent of the six face pairs.
    private static final int PACK_ID = 12 * LAYER_WORDS + 7;
    final LodBuffer table = new LodBuffer(13 * LAYER_WORDS);
    private @Nullable Object2IntMap<BlockState> blockIds;

    private final Map<Integer, Integer> byState = new HashMap<>();
    private final List<Integer> states = new ArrayList<>();
    private final Set<TextureAtlasSprite> sprites = new HashSet<>();
    private int resolved;

    LodMaterials() {
        table.allocate(); // zero denotes air
    }

    int id(int state) {
        int kind = LodFluid.kind(state);
        int bed = kind == 0 ? 0 : LodFluid.bed(state);
        Integer existing = byState.get(state);
        if (existing != null) return existing;
        int bedMaterial = bed == 0 ? 0 : id(bed);
        // Reserve 0xffff for an untextured solid if the stream exhausts the 16-bit palette.
        if (table.size() == 0xffff) return 0xffff;
        int slot = table.allocate();
        if (kind != 0) {
            // Install geometry immediately, even if sprite resolution is deferred to a later frame.
            table.get(slot)[GEOMETRY_WORD] =
                    LodFluid.interval(state, LodFluid.block(state).getFluidState(), bedMaterial);
        }
        // Geometry can be visible before the model queue reaches this material.
        table.get(slot)[PACK_ID] = packId(state);
        byState.put(state, slot);
        states.add(state);
        return slot;
    }

    private int packId(int state) {
        if (blockIds == null) return 0;
        var block = LodFluid.kind(state) != 0 ? LodFluid.block(state) : Block.stateById(state);
        return blockIds.getOrDefault(block, 0);
    }

    int pending() {
        return states.size() - resolved;
    }

    void reload() {
        for (int i = 1; i <= resolved; i++) {
            var data = table.get(i);
            int interval = LodFluid.kind(states.get(i - 1)) != 0 ? data[GEOMETRY_WORD] : 0;
            Arrays.fill(data, 0, PACK_ID, 0);
            if (LodFluid.kind(interval) != 0) data[GEOMETRY_WORD] = interval;
            table.dirty.set(i);
        }
        sprites.clear();
        resolved = 0;
    }

    void prepare(ClientLevel level, CardinalLighting lighting) {
        var ids = IrisRenderCompat.blockIds();
        if (ids != blockIds) {
            // Changing a pack does not necessarily rebake the block models.
            blockIds = ids;
            for (int i = 0; i < states.size(); i++) {
                table.get(i + 1)[PACK_ID] = packId(states.get(i));
                table.dirty.set(i + 1);
            }
        }
        for (int budget = 16; budget > 0 && resolved < states.size(); budget--) {
            resolve(level, states.get(resolved), resolved + 1, lighting);
            resolved++;
        }
        if (MiaMods.SODIUM.isLoaded())
            for (TextureAtlasSprite sprite : sprites) SodiumLodCompat.markSpriteActive(sprite);
    }

    private void resolve(ClientLevel level, int material, int slot, CardinalLighting lighting) {
        var mc = Minecraft.getInstance();
        var modelSet = mc.getModelManager().getBlockStateModelSet();
        boolean liquid = LodFluid.kind(material) != 0;
        var state = liquid ? LodFluid.block(material) : Block.stateById(material);
        var biome = level.registryAccess().lookupOrThrow(Registries.BIOME).byId(0);
        var view = new TintView(biome, state, lighting);
        if (liquid) {
            resolveFluid(slot, state, view, lighting);
            return;
        }
        List<BlockStateModelPart> parts = new ArrayList<>();
        modelSet.get(state)
                .collectParts(view, BlockPos.ZERO, state, RandomSource.create(0L), parts);
        int[] data = table.get(slot);
        int emission = state.getLightEmission(view, BlockPos.ZERO);
        // Bits 0..7 face shade, 8..11 block emission, 12..15 AO, blocking, diagonal, emissive.
        // Bits 16..23 hold the AO sample brightness and 24..27 the quad's own emission.
        int properties =
                emission << 8
                        | Math.round(state.getShadeBrightness(view, BlockPos.ZERO) * 255) << 16;
        if (state.isViewBlocking(view, BlockPos.ZERO) && state.getLightDampening() != 0)
            properties |= 1 << 13;
        if (state.emissiveRendering(view, BlockPos.ZERO)) properties |= 1 << 15;
        boolean perPart =
                NeoForgeClientConfig.INSTANCE.handleAmbientOcclusionPerPart.getAsBoolean();
        for (int face = 0; face < FACES.length; face++) {
            Direction direction = FACES[face];
            int offset = face * 2 * LAYER_WORDS;
            int layers = 0;
            for (var part : parts) {
                boolean ao =
                        switch ((perPart ? part : parts.getFirst()).ambientOcclusion()) {
                            case TRUE -> true;
                            case DEFAULT -> emission == 0;
                            case FALSE -> false;
                        };
                for (int pass = 0; pass < 2; pass++) {
                    for (var quad : part.getQuads(pass == 0 ? direction : null)) {
                        if (quad.direction() != direction || layers == 2) continue;
                        var info = quad.materialInfo();
                        view.channel = 0;
                        int tint = quad.bakedColors().color(0);
                        if (info.isTinted()) {
                            var source = mc.getBlockColors().getTintSource(state, info.tintIndex());
                            if (source != null)
                                tint =
                                        ARGB.multiply(
                                                tint,
                                                biome == null
                                                        ? source.color(state)
                                                        : source.colorInWorld(
                                                                state, view, BlockPos.ZERO));
                        }
                        float shade = info.shade() ? lighting.byFace(direction) : lighting.up();
                        writeLayer(
                                data,
                                offset + layers++ * LAYER_WORDS,
                                info.sprite(),
                                quad,
                                (tint & 0xffffff) | (view.channel << 24),
                                shade,
                                properties | info.lightEmission() << 24,
                                info.ambientOcclusion() && ao);
                    }
                }
            }
            if (layers == 0)
                writeLayer(
                        data,
                        offset,
                        modelSet.getParticleMaterial(state, view, BlockPos.ZERO).sprite(),
                        null,
                        0xffffff,
                        lighting.byFace(direction),
                        properties,
                        emission == 0);
        }
        if (state.is(BlockTags.LEAVES)) data[GEOMETRY_WORD] |= CUTOUT;
        table.dirty.set(slot);
    }

    private void resolveFluid(int slot, BlockState state, TintView view, CardinalLighting light) {
        var fluid = state.getFluidState();
        var model = Minecraft.getInstance().getModelManager().getFluidStateModelSet().get(fluid);
        var source = model.fluidTintSource();
        // Biome water colors may be 24-bit RGB. The animated atlas supplies the opacity.
        int tint = source == null ? -1 : source.colorInWorld(fluid, state, view, BlockPos.ZERO);
        int[] data = table.get(slot);
        int properties = (255 << 16) | (state.getLightEmission(view, BlockPos.ZERO) << 8);
        for (int face = 0; face < FACES.length; face++) {
            var direction = FACES[face];
            boolean side = direction.getAxis() != Direction.Axis.Y;
            var sprite =
                    side || (direction == Direction.UP && !fluid.isSource())
                            ? model.flowingMaterial().sprite()
                            : model.stillMaterial().sprite();
            float shade = light.byFace(direction) * (side ? light.up() : 1);
            writeLayer(
                    data,
                    face * 2 * LAYER_WORDS,
                    sprite,
                    null,
                    (tint & 0xffffff) | (view.channel << 24),
                    shade,
                    properties,
                    false);
        }
        table.dirty.set(slot);
    }

    private void writeLayer(
            int[] data,
            int offset,
            TextureAtlasSprite sprite,
            @Nullable BakedQuad quad,
            int tint,
            float shade,
            int light,
            boolean ao) {
        sprites.add(sprite);
        long origin = UVPair.pack(sprite.getU0(), sprite.getV0());
        long u = UVPair.pack(sprite.getU1(), sprite.getV0());
        long v = UVPair.pack(sprite.getU0(), sprite.getV1());
        if (quad != null) {
            // Match the shader's ZY, XZ and XY projections, including mirrored or rotated faces.
            var axis = quad.direction().getAxis();
            for (int i = 0; i < 4; i++) {
                var p = quad.position(i);
                float a = axis == Direction.Axis.X ? p.z() : p.x();
                float b = axis == Direction.Axis.Y ? p.z() : p.y();
                if (i == 0 && (a < .5f) != (b < .5f)) light |= 1 << 14;
                if (a < .5f && b < .5f) origin = quad.packedUV(i);
                else if (b < .5f) u = quad.packedUV(i);
                else if (a < .5f) v = quad.packedUV(i);
            }
        }
        float x = UVPair.unpackU(origin), y = UVPair.unpackV(origin);
        data[offset] = Float.floatToRawIntBits(x);
        data[offset + 1] = Float.floatToRawIntBits(y);
        data[offset + 2] = Float.floatToRawIntBits(UVPair.unpackU(u) - x);
        data[offset + 3] = Float.floatToRawIntBits(UVPair.unpackV(u) - y);
        data[offset + 4] = Float.floatToRawIntBits(UVPair.unpackU(v) - x);
        data[offset + 5] = Float.floatToRawIntBits(UVPair.unpackV(v) - y);
        data[offset + 6] = tint;
        data[offset + 7] = Math.round(shade * 255) | light | (ao ? 1 << 12 : 0);
    }

    /** Resolve vanilla tint providers against the source section, even on a remote server. */
    private static final class TintView implements BlockAndTintGetter {
        private final @Nullable Biome biome;
        private final BlockState state;

        @lombok.Getter
        @lombok.experimental.Accessors(fluent = true)
        private final CardinalLighting cardinalLighting;

        private int channel;

        private TintView(@Nullable Biome biome, BlockState state, CardinalLighting lighting) {
            this.biome = biome;
            this.state = state;
            cardinalLighting = lighting;
        }

        @Override
        public int getBlockTint(BlockPos pos, ColorResolver resolver) {
            if (resolver == BiomeColors.GRASS_COLOR_RESOLVER) channel = 1;
            else if (resolver == BiomeColors.FOLIAGE_COLOR_RESOLVER) channel = 2;
            else if (resolver == BiomeColors.DRY_FOLIAGE_COLOR_RESOLVER) channel = 3;
            else if (resolver == BiomeColors.WATER_COLOR_RESOLVER) channel = 4;
            else return biome == null ? -1 : resolver.getColor(biome, pos.getX(), pos.getZ());
            return -1;
        }

        @Override
        public BlockState getBlockState(BlockPos pos) {
            return pos.equals(BlockPos.ZERO) ? state : EMPTY.getBlockState(pos);
        }

        @Override
        public FluidState getFluidState(BlockPos pos) {
            return getBlockState(pos).getFluidState();
        }

        @Override
        public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
            return null;
        }

        @Override
        public LevelLightEngine getLightEngine() {
            return LevelLightEngine.EMPTY;
        }

        @Override
        public int getHeight() {
            return 16;
        }

        @Override
        public int getMinY() {
            return 0;
        }
    }
}
