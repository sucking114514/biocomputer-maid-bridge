package com.lingsan1225.maiddispatch.phone;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlock;
import com.lingsan1225.maiddispatch.compat.biotech.BiotechCompat;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.Nameable;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.capabilities.Capabilities;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 选区贵重方块安全扫描器：
 * 检测玩家用 Progravity OS 框选的区域内是否包含带物品栏的容器、机械动力机器、
 * 女仆休息站、能工智人、床、随身工坊等贵重方块，供前端弹出防误拆二次确认警告。
 */
public final class PreciousBlockScanner {
    public static final int MAX_SCAN_VOLUME = 32 * 32 * 32;

    private static final Set<String> CREATE_NAMESPACES = Set.of(
        "create",
        "create_biotech",
        "createdieselgenerators",
        "createaddition",
        "createmetallurgy",
        "createoreexcavation",
        "create_enchantment_industry",
        "create_mechanical_spawner",
        "create_connected",
        "create_sa",
        "railways",
        "sliceanddice",
        "create_central_kitchen"
    );

    private PreciousBlockScanner() {}

    public static Map<String, Integer> scan(ServerLevel level, BlockPos posA, BlockPos posB) {
        Map<String, Integer> found = new LinkedHashMap<>();
        int minX = Math.min(posA.getX(), posB.getX());
        int minY = Math.min(posA.getY(), posB.getY());
        int minZ = Math.min(posA.getZ(), posB.getZ());
        int maxX = Math.max(posA.getX(), posB.getX());
        int maxY = Math.max(posA.getY(), posB.getY());
        int maxZ = Math.max(posA.getZ(), posB.getZ());

        long volume = (long) (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1);
        if (volume <= 0 || volume > MAX_SCAN_VOLUME) {
            return found;
        }

        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                for (int z = minZ; z <= maxZ; z++) {
                    cursor.set(x, y, z);
                    if (!level.isLoaded(cursor)) continue;
                    BlockState state = level.getBlockState(cursor);
                    if (state.isAir()) continue;
                    if (isPrecious(level, cursor, state)) {
                        String name = resolveBlockDisplayName(level, cursor, state);
                        found.merge(name, 1, Integer::sum);
                    }
                }
            }
        }
        return found;
    }

    public static boolean isPrecious(ServerLevel level, BlockPos pos, BlockState state) {
        Block block = state.getBlock();

        // 1. 女仆休息站 & 床
        if (block instanceof MaidRestStationBlock || block instanceof BedBlock) {
            return true;
        }

        // 2. 随身工坊全部方块（笼子 / 墙壁 / 扩建核心等）
        ResourceLocation key = BuiltInRegistries.BLOCK.getKey(block);
        if (key != null && "pocket_workshop".equals(key.getNamespace())) {
            return true;
        }

        // 3. 方块实体检测：能工智人、容器、物品处理能力、机械动力系列功能机器
        BlockEntity be = level.getBlockEntity(pos);
        if (be != null) {
            if (BiotechCompat.isBiocomputerBlockEntity(be) || be instanceof Container) {
                return true;
            }
            if (level.getCapability(Capabilities.ItemHandler.BLOCK, pos, state, be, null) != null) {
                return true;
            }
            if (key != null && CREATE_NAMESPACES.contains(key.getNamespace())) {
                return true;
            }
        }

        return false;
    }

    /**
     * 安全解析方块的完整显示名：
     * 优先读取 BlockEntity 的 Nameable 显示名（如精妙存储带木材前缀的「橡木铜箱子」），
     * 其次取方块对应物品堆栈的 hoverName，最后兜底方块名并清洗未填充的 %s 模板占位符。
     */
    public static String resolveBlockDisplayName(ServerLevel level, BlockPos pos, BlockState state) {
        String candidate = "";
        BlockEntity be = level.getBlockEntity(pos);
        if (be instanceof Nameable nameable) {
            try {
                String n = nameable.getDisplayName().getString();
                if (n != null && !n.isBlank() && !n.contains("%s")) {
                    return n.trim();
                }
                if (n != null && !n.isBlank()) candidate = n;
            } catch (Throwable ignored) {}
        }

        try {
            BlockHitResult fakeHit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
            ItemStack picked = state.getCloneItemStack(fakeHit, level, pos, null);
            if (picked != null && !picked.isEmpty()) {
                String n = picked.getHoverName().getString();
                if (n != null && !n.isBlank() && !n.contains("%s")) {
                    return n.trim();
                }
                if (candidate.isBlank() && n != null && !n.isBlank()) candidate = n;
            }
        } catch (Throwable ignored) {}

        Item item = state.getBlock().asItem();
        if (item != Items.AIR) {
            String n = new ItemStack(item).getHoverName().getString();
            if (n != null && !n.isBlank() && !n.contains("%s")) {
                return n.trim();
            }
            if (candidate.isBlank() && n != null && !n.isBlank()) candidate = n;
        }

        if (candidate.isBlank()) {
            candidate = state.getBlock().getName().getString();
        }
        return candidate.replace("%s", "").replace("%1$s", "").trim();
    }
}
