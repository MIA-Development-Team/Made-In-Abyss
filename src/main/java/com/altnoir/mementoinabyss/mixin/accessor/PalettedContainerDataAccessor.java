package com.altnoir.mementoinabyss.mixin.accessor;

import net.minecraft.util.BitStorage;
import net.minecraft.world.level.chunk.Palette;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "net.minecraft.world.level.chunk.PalettedContainer$Data")
public interface PalettedContainerDataAccessor<T> {
    @Accessor("palette")
    Palette<T> mia$palette();

    @Accessor("storage")
    BitStorage mia$storage();
}
