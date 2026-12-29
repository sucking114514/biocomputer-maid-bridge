package com.lingsan1225.maiddispatch.registry;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.CreativeWorkboxBlockEntity;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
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

    @SuppressWarnings("ConstantConditions")
    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<CreativeWorkboxBlockEntity>> CREATIVE_WORKBOX =
        BLOCK_ENTITIES.register(
            "creative_workbox",
            () -> BlockEntityType.Builder.of(
                CreativeWorkboxBlockEntity::new,
                ModBlocks.CREATIVE_WORKBOX.get()
            ).build(null)
        );

    private ModBlockEntities() {}
}
