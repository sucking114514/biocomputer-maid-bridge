package com.biofrontier.maidbridge.registry;

import com.biofrontier.maidbridge.BiocomputerMaidBridge;
import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;

public final class ModBlockEntities {
    public static final DeferredRegister<BlockEntityType<?>> BLOCK_ENTITIES =
        DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, BiocomputerMaidBridge.MOD_ID);

    @SuppressWarnings("ConstantConditions")
    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<MaidRestStationBlockEntity>> MAID_REST_STATION =
        BLOCK_ENTITIES.register(
            "maid_rest_station",
            () -> BlockEntityType.Builder.of(
                MaidRestStationBlockEntity::new,
                ModBlocks.MAID_REST_STATION.get()
            ).build(null)
        );

    private ModBlockEntities() {}
}
