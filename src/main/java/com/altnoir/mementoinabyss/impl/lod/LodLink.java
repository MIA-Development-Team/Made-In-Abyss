package com.altnoir.mementoinabyss.impl.lod;

import com.altnoir.mementoinabyss.MementoInAbyss;
import com.altnoir.mementoinabyss.infrastructure.worldgen.MiaHeight;
import com.altnoir.mementoinabyss.infrastructure.worldgen.OverworldAbyss;
import com.altnoir.mementoinabyss.infrastructure.worldgen.dimension.MiaDimensions;
import com.altnoir.mementoinabyss.infrastructure.worldgen.dimension.MiaEnvironmentAttributes;
import com.altnoir.mementoinabyss.infrastructure.worldgen.dimension.VerticalBoundary;
import com.altnoir.mementoinabyss.infrastructure.worldgen.dimension.VerticalDimensionCoordinates;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.attribute.EnvironmentAttribute;
import net.minecraft.world.attribute.EnvironmentAttributeMap;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.dimension.LevelStem;
import org.jspecify.annotations.Nullable;

/**
 * Resolves declared vertical views and the default overworld view into the Abyss below it.
 */
public record LodLink(
        net.minecraft.resources.Identifier id,
        ResourceKey<Level> source,
        ResourceKey<Level> target,
        MiaHeight sourceHeight,
        DimensionType sourceType,
        int displayYOffset) {
    public static final int CAPTURE_RADIUS = 6;

    // Keep the opposite rim and the shelves below it at block resolution even when
    // screen-space LOD has contracted. The two overlapping windows must fit SIDE.
    public int detailRadius(double x, double z) {
        if (!source.equals(MiaDimensions.THE_ABYSS_LEVEL)
                && !(source.equals(Level.OVERWORLD)
                        && MementoInAbyss.CONFIGS.worldGenSection.overworldAbyssEnabled.get()))
            return 0;
        int wall = OverworldAbyss.configuredRadius();
        // At most 640 (camera offset) + 576 (far rim) + 512 (camera
        // window) + 96 (retention) blocks across a 120-section directory.
        int radius = Math.min(576, wall + wall / 2);
        return Math.hypot(x, z) <= Math.min(640, 2 * wall) ? radius : 0;
    }

    public static LodLink local(Level level) {
        return new LodLink(
                level.dimension().identifier().withPrefix("local/"),
                level.dimension(),
                level.dimension(),
                MiaHeight.create(level.getMinY(), level.getHeight()),
                level.dimensionType(),
                0);
    }

    public boolean local() {
        return source.equals(target);
    }

    public double sourceY(double y) {
        return VerticalDimensionCoordinates.sourceY(y, displayYOffset);
    }

    /** Local terrain is always available, even outside a vertical connection. */
    public static List<LodLink> views(Level viewer, boolean connected) {
        if (!connected) return List.of(local(viewer));
        var result = new ArrayList<LodLink>();
        result.add(local(viewer));
        result.addAll(forTargets(viewer));
        return List.copyOf(result);
    }

    public static List<LodLink> forTargets(Level viewer) {
        return forTargets(viewer.registryAccess(), viewer.dimension(), viewer.dimensionType());
    }

    static List<LodLink> forTargets(
            RegistryAccess registries, ResourceKey<Level> target, DimensionType targetType) {
        List<LodLink> links = new ArrayList<>();
        EnvironmentAttributeMap attributes = targetType.attributes();
        if (attributes.contains(MiaEnvironmentAttributes.VERTICAL_BELOW)) {
            resolve(
                            registries,
                            target,
                            targetType,
                            boundary(attributes, MiaEnvironmentAttributes.VERTICAL_BELOW),
                            true)
                    .ifPresent(links::add);
        }
        if (attributes.contains(MiaEnvironmentAttributes.VERTICAL_ABOVE)) {
            resolve(
                            registries,
                            target,
                            targetType,
                            boundary(attributes, MiaEnvironmentAttributes.VERTICAL_ABOVE),
                            false)
                    .ifPresent(links::add);
        }
        // Keep the original dimension type; the central connection's teleport uses this same shift.
        if (target.equals(Level.OVERWORLD)
                && !attributes.contains(MiaEnvironmentAttributes.VERTICAL_BELOW)
                && !attributes.contains(MiaEnvironmentAttributes.VERTICAL_ABOVE)) {
            resolve(
                            registries,
                            target,
                            targetType,
                            new VerticalBoundary(MiaDimensions.THE_ABYSS_LEVEL),
                            true)
                    .ifPresent(links::add);
        }
        if (target.equals(MiaDimensions.THE_ABYSS_LEVEL)
                && !attributes.contains(MiaEnvironmentAttributes.VERTICAL_ABOVE)) {
            resolve(registries, target, targetType, new VerticalBoundary(Level.OVERWORLD), false)
                    .ifPresent(links::add);
        }
        return List.copyOf(links);
    }

    /**
     * Only the implicit overworld visual connection has a horizontal activation boundary.
     */
    public static boolean activeAt(Level viewer, double x, double z) {
        return activeAt(
                viewer.dimension(),
                viewer.dimensionType().attributes(),
                x,
                z,
                MementoInAbyss.CONFIGS.worldGenSection.overworldAbyssEnabled.get(),
                OverworldAbyss.configuredRadius());
    }

    static boolean activeAt(
            ResourceKey<Level> target,
            EnvironmentAttributeMap attributes,
            double x,
            double z,
            boolean enabled,
            int radius) {
        if (!target.equals(Level.OVERWORLD)
                || attributes.contains(MiaEnvironmentAttributes.VERTICAL_BELOW)
                || attributes.contains(MiaEnvironmentAttributes.VERTICAL_ABOVE)) return true;
        return enabled && OverworldAbyss.withinConnectionRange(x, z, radius);
    }

    private static Optional<LodLink> resolve(
            RegistryAccess registries,
            ResourceKey<Level> target,
            DimensionType targetType,
            VerticalBoundary boundary,
            boolean sourceIsBelow) {
        DimensionType sourceType = dimensionType(registries, boundary.dimension());
        if (sourceType == null) return Optional.empty();
        int sourceMaxY = sourceType.minY() + sourceType.height();
        int targetMaxY = targetType.minY() + targetType.height();
        int displayYOffset =
                sourceIsBelow
                        ? VerticalDimensionCoordinates.displayOffset(targetType.minY(), sourceMaxY)
                        : VerticalDimensionCoordinates.displayOffset(targetMaxY, sourceType.minY());
        var id = boundary.dimension().identifier();
        if (target.equals(Level.OVERWORLD)
                && boundary.dimension().equals(MiaDimensions.THE_ABYSS_LEVEL))
            id = MementoInAbyss.asResource("the_abyss_in_overworld");
        else if (target.equals(MiaDimensions.THE_ABYSS_LEVEL)
                && boundary.dimension().equals(Level.OVERWORLD))
            id = MementoInAbyss.asResource("overworld_in_the_abyss");
        else if (!sourceIsBelow
                && targetType.attributes().contains(MiaEnvironmentAttributes.VERTICAL_BELOW)
                && boundary(targetType.attributes(), MiaEnvironmentAttributes.VERTICAL_BELOW)
                        .dimension()
                        .equals(boundary.dimension()))
            id =
                    id.withPath(
                            path ->
                                    path
                                            + "/above_in/"
                                            + target.identifier().getNamespace()
                                            + "/"
                                            + target.identifier().getPath());
        return Optional.of(
                new LodLink(
                        id,
                        boundary.dimension(),
                        target,
                        new MiaHeight(sourceType.minY(), sourceType.height(), sourceMaxY),
                        sourceType,
                        displayYOffset));
    }

    private static VerticalBoundary boundary(
            EnvironmentAttributeMap attributes, EnvironmentAttribute<VerticalBoundary> attribute) {
        return attributes.applyModifier(attribute, attribute.defaultValue());
    }

    /**
     * Resolves the source dimension's type for LOD height/offset math.
     *
     * <p>{@link Registries#LEVEL_STEM} is worldgen-only and is not networked to clients.
     * {@link Registries#DIMENSION_TYPE} is. Falls back to the {@code <dimension>_type} naming used
     * by this mod's datapack when the stem registry is absent.
     */
    private static @Nullable DimensionType dimensionType(
            RegistryAccess registries, ResourceKey<Level> dimension) {
        ResourceKey<LevelStem> stem =
                ResourceKey.create(Registries.LEVEL_STEM, dimension.identifier());
        var fromStem =
                registries
                        .lookup(Registries.LEVEL_STEM)
                        .flatMap(lookup -> lookup.get(stem))
                        .map(holder -> holder.value().type().value());
        if (fromStem.isPresent()) return fromStem.get();

        ResourceKey<DimensionType> typeKey =
                ResourceKey.create(
                        Registries.DIMENSION_TYPE,
                        dimension.equals(Level.OVERWORLD)
                                ? dimension.identifier()
                                : dimension.identifier().withPath(path -> path + "_type"));
        return registries
                .lookup(Registries.DIMENSION_TYPE)
                .flatMap(lookup -> lookup.get(typeKey))
                .map(Holder.Reference::value)
                .orElse(null);
    }
}
