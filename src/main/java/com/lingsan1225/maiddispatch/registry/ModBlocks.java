package com.lingsan1225.maiddispatch.registry;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.CreativeWorkboxBlock;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.material.MapColor;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredRegister;

public final class ModBlocks {
    public static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(BiocomputerMaidBridge.MOD_ID);

    public static final DeferredBlock<MaidRestStationBlock> MAID_REST_STATION = BLOCKS.register(
        "maid_rest_station",
        () -> new MaidRestStationBlock(BlockBehaviour.Properties.of()
            .mapColor(MapColor.COLOR_PINK)
            .strength(2.5f, 6.0f)
            .sound(SoundType.CHERRY_WOOD)
            .noOcclusion()
            .lightLevel(state -> state.getValue(MaidRestStationBlock.PART).upOffset() == 1 ? 6 : 0))
    );

    public static final DeferredBlock<CreativeWorkboxBlock> CREATIVE_WORKBOX = BLOCKS.register(
        "creative_workbox",
        () -> new CreativeWorkboxBlock(BlockBehaviour.Properties.of()
            .mapColor(MapColor.COLOR_PURPLE)
            .strength(3.0f, 3600000.0f)
            .sound(SoundType.AMETHYST)
            .lightLevel(state -> 7))
    );

    private ModBlocks() {}
}
