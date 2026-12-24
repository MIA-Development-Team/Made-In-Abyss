package com.altnoir.mementoinabyss.impl.lod.server;

import com.altnoir.mementoinabyss.MementoInAbyss;
import java.util.UUID;
import net.minecraft.core.UUIDUtil;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

/** Stable cache namespace independent of the server address, player and world seed. */
final class LodWorldId extends SavedData {
    static final SavedDataType<LodWorldId> TYPE =
            new SavedDataType<>(
                    MementoInAbyss.asResource("lod_world_id"),
                    () -> new LodWorldId(UUID.randomUUID()),
                    UUIDUtil.CODEC.fieldOf("id").xmap(LodWorldId::new, data -> data.id).codec());
    final UUID id;

    private LodWorldId(UUID id) {
        this.id = id;
    }
}
