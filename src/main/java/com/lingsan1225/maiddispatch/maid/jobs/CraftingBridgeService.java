package com.lingsan1225.maiddispatch.maid.jobs;

import com.lingsan1225.maiddispatch.block.CraftingPolicy;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.compat.create.CreateCompat;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.workspace.WorkspaceIndex;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.item.crafting.ShapelessRecipe;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * 双轨自动合成核心引擎（v2.1 Phase 2 + Phase 6 共用内核）：
 * - 轨道 A1：Create 6.0 库存网 & 工厂仪表直连（{@link CreateFactoryBridge}）；
 * - 轨道 A2：多方块「工厂标记卡」投料取货（{@link FactoryContractCardItem}）；
 * - 轨道 B：支持 2×2 免工作台手搓与工作台 1~3 层安全递归手搓（带总步数预算防卡顿、全链路透传 operatorId 与创造工作箱）。
 */
public final class CraftingBridgeService {
    private static final int MAX_RECURSION_DEPTH = 3;
    private static final int MAX_PLAN_STEPS = 4000;
    private static final long FACTORY_ORDER_COOLDOWN_TICKS = 100L; // 同站同物 5 秒防抖
    private static final long TOOL_CRAFT_FAIL_COOLDOWN_TICKS = 40L; // 同站同女仆同类工具合成失败 2 秒防抖

    private static final int MAX_RECENT_FACTORY_ORDERS = 256;
    private static final Map<String, Long> RECENT_FACTORY_ORDERS = new ConcurrentHashMap<>();
    private static final Map<String, Long> RECENT_TOOL_CRAFT_FAILS = new ConcurrentHashMap<>();

    private CraftingBridgeService() {}

    public static void clearRecentFactoryOrders() {
        RECENT_FACTORY_ORDERS.clear();
        RECENT_TOOL_CRAFT_FAILS.clear();
    }

    private static void recordToolCraftFail(String key, long now) {
        if (RECENT_TOOL_CRAFT_FAILS.size() >= MAX_RECENT_FACTORY_ORDERS) {
            RECENT_TOOL_CRAFT_FAILS.entrySet().removeIf(
                e -> now < e.getValue() || (now - e.getValue()) >= TOOL_CRAFT_FAIL_COOLDOWN_TICKS
            );
            if (RECENT_TOOL_CRAFT_FAILS.size() >= MAX_RECENT_FACTORY_ORDERS) {
                RECENT_TOOL_CRAFT_FAILS.clear();
            }
        }
        RECENT_TOOL_CRAFT_FAILS.put(key, now);
    }

    @Nullable
    private static UUID resolveEffectiveOperator(@Nullable EntityMaid maid, @Nullable UUID explicitOperatorId) {
        if (explicitOperatorId != null) return explicitOperatorId;
        if (maid == null) return null;
        if (com.lingsan1225.maiddispatch.maid.MaidBridgeExtension.TERMINAL_DATA_KEY != null) {
            com.lingsan1225.maiddispatch.data.MaidTerminalData td = maid.getOrCreateData(
                com.lingsan1225.maiddispatch.maid.MaidBridgeExtension.TERMINAL_DATA_KEY,
                new com.lingsan1225.maiddispatch.data.MaidTerminalData()
            );
            if (td.getActiveOrder() != null && td.getActiveOrder().operatorId() != null) {
                return td.getActiveOrder().operatorId();
            }
        }
        return maid.getOwnerUUID();
    }

    private static void recordFactoryOrder(String key, long now) {
        if (RECENT_FACTORY_ORDERS.size() >= MAX_RECENT_FACTORY_ORDERS) {
            RECENT_FACTORY_ORDERS.entrySet().removeIf(
                e -> now < e.getValue() || (now - e.getValue()) >= FACTORY_ORDER_COOLDOWN_TICKS
            );
            if (RECENT_FACTORY_ORDERS.size() >= MAX_RECENT_FACTORY_ORDERS) {
                RECENT_FACTORY_ORDERS.clear();
            }
        }
        RECENT_FACTORY_ORDERS.put(key, now);
    }

    public enum CraftOutcome {
        CRAFTED_HAND,         // 已在工作台现场手搓出货
        COLLECTED_FACTORY,    // 已从 A2 工厂输出口拿到现成成品
        DISPATCHED_FACTORY,   // 已向 A1 Create 工厂或 A2 工厂输入口投料下单，等待出货
        POLICY_OFF,           // 策略关闭
        NO_CRAFTING_TABLE,    // 缺少可用工作台
        MISSING_INGREDIENTS,  // 原料或产线不足
        COOLDOWN              // 刚下单仍在等待产线产出
    }

    public record CraftResult(CraftOutcome outcome, int producedCount, Component detail, @Nullable BlockPos usedTablePos) {
        public boolean producedNow() {
            return outcome == CraftOutcome.CRAFTED_HAND || outcome == CraftOutcome.COLLECTED_FACTORY;
        }

        public boolean orderedAsync() {
            return outcome == CraftOutcome.DISPATCHED_FACTORY || outcome == CraftOutcome.COOLDOWN;
        }
    }

    /**
     * 查找休息站可用的工作台：
     * 1) 优先从女仆工作区 {@link WorkspaceIndex} 找最近工作台；
     * 2) 未划工作区或工作区内无工作台时，兜底扫描休息站周围 8 格内的 {@link CraftingTableBlock}。
     */
    @Nullable
    public static BlockPos findAvailableCraftingTable(ServerLevel stationLevel, MaidRestStationBlockEntity station, BlockPos refPos) {
        BlockPos fromWorkspace = station.getWorkspaceIndex().findNearestFunctionalBlock(
            stationLevel, station.getWorkspaceBoxes(), station.getBlockPos(), refPos, WorkspaceIndex.FunctionalBlockKind.CRAFTING_TABLE
        );
        if (fromWorkspace != null) return fromWorkspace;

        BlockPos center = station.getBlockPos();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -8; dx <= 8; dx++) {
            for (int dy = -3; dy <= 4; dy++) {
                for (int dz = -8; dz <= 8; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    if (!stationLevel.isLoaded(p)) continue;
                    if (stationLevel.getBlockState(p).getBlock() instanceof CraftingTableBlock) {
                        double d = p.distSqr(refPos);
                        if (d < bestDist) {
                            bestDist = d;
                            best = p.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    /**
     * 按休息站当前 {@link CraftingPolicy} 尝试自动补齐缺料（供蓝图建造、平铺填坑、区域插火把等缺料时调用）。
     */
    public static CraftResult tryAutoSupplyMissing(
        ServerLevel maidLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        ItemStack wanted,
        int neededCount,
        String ioTag
    ) {
        return tryAutoSupplyMissing(maidLevel, station, maid, wanted, neededCount, ioTag, resolveEffectiveOperator(maid, null));
    }

    public static CraftResult tryAutoSupplyMissing(
        ServerLevel maidLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        ItemStack wanted,
        int neededCount,
        String ioTag,
        @Nullable UUID operatorId
    ) {
        if (wanted.isEmpty() || neededCount <= 0) {
            return new CraftResult(CraftOutcome.MISSING_INGREDIENTS, 0,
                Component.translatable("message.biocomputer_maid_bridge.job.craft.invalid_target"), null);
        }
        UUID effOp = resolveEffectiveOperator(maid, operatorId);
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(maidLevel, station);
        station.recordMissingMaterial(wanted, neededCount, stationLevel.getGameTime());

        CraftingPolicy policy = station.getCraftingPolicy();
        if (policy == CraftingPolicy.OFF) {
            return new CraftResult(CraftOutcome.POLICY_OFF, 0,
                Component.translatable("message.biocomputer_maid_bridge.job.craft.policy_off"), null);
        }

        if (policy == CraftingPolicy.FACTORY_FIRST) {
            CraftResult factoryRes = tryFactoryTracks(stationLevel, station, maid, wanted, neededCount, ioTag, effOp);
            if (factoryRes.producedNow() || factoryRes.orderedAsync()) {
                return factoryRes;
            }
            if (station.isCraftFallbackToHandcraft()) {
                return tryHandcraftAtTable(stationLevel, station, maid, wanted, neededCount, ioTag, null, false, effOp);
            }
            return factoryRes;
        }

        // HANDCRAFT_FIRST：先尝试 2×2 免工作台 / 工作台 1~3 层递归手搓，无法搓再交给工厂
        CraftResult handRes = tryHandcraftAtTable(stationLevel, station, maid, wanted, neededCount, ioTag, null, false, effOp);
        if (handRes.producedNow()) {
            return handRes;
        }
        CraftResult factoryRes = tryFactoryTracks(stationLevel, station, maid, wanted, neededCount, ioTag, effOp);
        return (factoryRes.producedNow() || factoryRes.orderedAsync()) ? factoryRes : handRes;
    }

    /**
     * 按工具类型与目标方块挖掘等级自动筛选材质优先级并递归手搓一把达标工具，成功后直接装备到女仆主手。
     * 材质优先级偏向实用节约：常规优先石/铁/木，仅当矿石需要更高等级（如钻石矿/黑曜石）或低阶缺料时自动升阶。
     */
    public static boolean tryAutoCraftTool(
        ServerLevel maidLevel,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        HiddenJobSupport.ToolKind kind,
        @Nullable BlockState targetState,
        boolean requireHarvestTier,
        @Nullable UUID operatorId
    ) {
        if (kind == null || maid == null || station == null) return false;
        if (station.getCraftingPolicy() == CraftingPolicy.OFF) return false;

        UUID effOp = resolveEffectiveOperator(maid, operatorId);
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(maidLevel, station);
        long now = stationLevel.getGameTime();
        String blockId = targetState != null ? BuiltInRegistries.BLOCK.getKey(targetState.getBlock()).toString() : "any";
        String failKey = stationLevel.dimension().location() + "@" + station.getBlockPos().asLong()
            + "@" + maid.getUUID() + "@" + kind.name() + "@" + (requireHarvestTier ? blockId : "notier");
        Long lastFail = RECENT_TOOL_CRAFT_FAILS.get(failKey);
        if (lastFail != null && now >= lastFail && (now - lastFail) < TOOL_CRAFT_FAIL_COOLDOWN_TICKS) {
            return false;
        }

        for (Item toolItem : toolCandidatesFor(kind)) {
            ItemStack probe = new ItemStack(toolItem, 1);
            if (targetState != null && requireHarvestTier && targetState.requiresCorrectToolForDrops()
                && !probe.isCorrectToolForDrops(targetState)) {
                continue;
            }
            CraftResult res = tryAutoSupplyMissing(stationLevel, station, maid, probe, 1, ioTag, effOp);
            if (res.producedNow()) {
                Predicate<ItemStack> craftedMatcher = s -> s.is(toolItem)
                    && (!s.isDamageableItem() || (s.getMaxDamage() - s.getDamageValue()) > 2);
                ItemStack readyTool = HiddenJobSupport.extractOneFromMaid(maid, craftedMatcher);
                if (readyTool.isEmpty()) {
                    readyTool = HiddenJobSupport.pullFromToolboxOrWithdrawIO(
                        stationLevel, station, ioTag, craftedMatcher, 1, effOp
                    );
                }
                if (!readyTool.isEmpty()) {
                    HiddenJobSupport.swapIntoMainHand(maidLevel, maid, station, readyTool);
                    RECENT_TOOL_CRAFT_FAILS.remove(failKey);
                    return true;
                }
                if (HiddenJobSupport.matchesToolForBlock(maid.getMainHandItem(), kind,
                    targetState != null ? targetState : net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(),
                    requireHarvestTier && targetState != null)) {
                    RECENT_TOOL_CRAFT_FAILS.remove(failKey);
                    return true;
                }
            }
        }
        recordToolCraftFail(failKey, now);
        return false;
    }

    private static List<Item> toolCandidatesFor(HiddenJobSupport.ToolKind kind) {
        return switch (kind) {
            case PICKAXE -> List.of(Items.STONE_PICKAXE, Items.IRON_PICKAXE, Items.WOODEN_PICKAXE, Items.DIAMOND_PICKAXE);
            case AXE -> List.of(Items.STONE_AXE, Items.IRON_AXE, Items.WOODEN_AXE, Items.DIAMOND_AXE);
            case SHOVEL -> List.of(Items.STONE_SHOVEL, Items.IRON_SHOVEL, Items.WOODEN_SHOVEL, Items.DIAMOND_SHOVEL);
            case HOE -> List.of(Items.STONE_HOE, Items.WOODEN_HOE, Items.IRON_HOE, Items.DIAMOND_HOE);
            case SHEARS -> List.of(Items.SHEARS);
        };
    }

    /**
     * 强制仅尝试工厂轨道（A2 标记卡优先，其次 A1 Create 6.0 库存网/工厂仪表）。
     */
    public static CraftResult tryFactoryTracks(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        ItemStack wanted,
        int neededCount,
        String ioTag
    ) {
        return tryFactoryTracks(stationLevel, station, maid, wanted, neededCount, ioTag, resolveEffectiveOperator(maid, null));
    }

    public static CraftResult tryFactoryTracks(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        ItemStack wanted,
        int neededCount,
        String ioTag,
        @Nullable UUID operatorId
    ) {
        // 1) A2 多方块工厂标记卡：先查输出口现成成品，再往输入口投料
        CraftResult a2 = tryContractCardFactory(stationLevel, station, maid, wanted, neededCount, ioTag, operatorId);
        if (a2.producedNow() || a2.orderedAsync()) {
            return a2;
        }

        // 2) A1 Create 6.0 库存网 & 工厂仪表直连（带 5 秒冷却防抖；未安装机械动力时自动跳过）
        if (!ModCompat.isCreateLoaded()) {
            return new CraftResult(CraftOutcome.MISSING_INGREDIENTS, 0,
                Component.translatable("message.biocomputer_maid_bridge.job.craft.no_card_and_no_create"), null);
        }
        String cdKey = cooldownKey(stationLevel, station.getBlockPos(), wanted.getItem());
        long now = stationLevel.getGameTime();
        Long last = RECENT_FACTORY_ORDERS.get(cdKey);
        if (last != null && now >= last && (now - last) < FACTORY_ORDER_COOLDOWN_TICKS) {
            return new CraftResult(CraftOutcome.COOLDOWN, 0,
                Component.translatable("message.biocomputer_maid_bridge.job.craft.create_order_cooldown"), null);
        }

        CreateCompat.FactoryOrderOutcome a1 = CreateCompat.tryOrderFromCreateNetwork(stationLevel, station, wanted, neededCount);
        if (a1.ordered()) {
            recordFactoryOrder(cdKey, now);
            return new CraftResult(CraftOutcome.DISPATCHED_FACTORY, 0, a1.detail(), null);
        }
        return new CraftResult(CraftOutcome.MISSING_INGREDIENTS, 0, a1.detail(), null);
    }

    /**
     * 轨道 A2：多方块工厂标记卡执行引擎。
     * - 若输出口已有匹配产物：直接取走装入女仆背包或工作区仓库；
     * - 否则按卡片快照原料（或自动推导原版配方原料）批量投料进入输入口，等待产线加工完成。
     */
    public static CraftResult tryContractCardFactory(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        ItemStack wanted,
        int neededCount,
        String ioTag
    ) {
        return tryContractCardFactory(stationLevel, station, maid, wanted, neededCount, ioTag, resolveEffectiveOperator(maid, null));
    }

    public static CraftResult tryContractCardFactory(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        ItemStack wanted,
        int neededCount,
        String ioTag,
        @Nullable UUID operatorId
    ) {
        UUID effOp = resolveEffectiveOperator(maid, operatorId);
        ItemStackHandler cardSlots = station.getFactoryCardSlots();
        ResourceLocation stationDim = stationLevel.dimension().location();

        for (int i = 0; i < cardSlots.getSlots(); i++) {
            ItemStack card = cardSlots.getStackInSlot(i);
            if (card.isEmpty() || !(card.getItem() instanceof FactoryContractCardItem)) continue;
            FactoryContractCardItem.ContractSpec spec = FactoryContractCardItem.readSpec(card, stationLevel.registryAccess());
            if (!spec.hasIoContract()) continue;
            if (spec.dimension() != null && !spec.dimension().equals(stationDim)) continue;
            if (!FactoryContractCardItem.isPortWithinStationRange(station, spec.inputPos())
                || !FactoryContractCardItem.isPortWithinStationRange(station, spec.outputPos())) continue;
            if (!ItemStack.isSameItem(spec.outputItem(), wanted)) continue;

            // 1) 先检查输出口是否已有成品可收
            IItemHandler outHandler = WirelessIORouter.getBlockItemHandler(stationLevel, spec.outputPos());
            if (outHandler != null) {
                int pulled = pullMatchingFromHandler(outHandler, wanted, neededCount, stationLevel, station, maid);
                if (pulled > 0) {
                    return new CraftResult(CraftOutcome.COLLECTED_FACTORY, pulled,
                        Component.translatable("message.biocomputer_maid_bridge.job.craft.card_collected", wanted.getHoverName(), pulled),
                        spec.outputPos());
                }
            }

            // 2) 检查防抖冷却，防止机器还在加工时重复把原料塞爆
            String cdKey = cooldownKey(stationLevel, station.getBlockPos(), wanted.getItem()) + "@card" + i;
            long now = stationLevel.getGameTime();
            Long last = RECENT_FACTORY_ORDERS.get(cdKey);
            if (last != null && now >= last && (now - last) < FACTORY_ORDER_COOLDOWN_TICKS) {
                return new CraftResult(CraftOutcome.COOLDOWN, 0,
                    Component.translatable("message.biocomputer_maid_bridge.job.craft.card_processing", wanted.getHoverName()),
                    spec.inputPos());
            }

            // 3) 确定单批原料清单（优先卡片快照，空快照则尝试自动匹配原版合成/烧炼配方）
            List<ItemStack> batchInputs = spec.inputItems();
            int perBatchOut = Math.max(1, spec.outputCount());
            if (batchInputs.isEmpty()) {
                batchInputs = inferSimpleInputsForOutput(stationLevel, wanted);
            }
            if (batchInputs.isEmpty()) {
                continue;
            }

            IItemHandler inHandler = WirelessIORouter.getBlockItemHandler(stationLevel, spec.inputPos());
            if (inHandler == null) continue;

            int batches = Math.min(16, (neededCount + perBatchOut - 1) / perBatchOut);
            // 校验库存是否够至少 1 批（按完整组件语义匹配，避免误抽附魔书/药水/受损装备/定制组件物品）
            int affordableBatches = batches;
            for (ItemStack req : batchInputs) {
                int have = countMatchingStackFromAllSources(stationLevel, station, maid, ioTag, req, effOp);
                affordableBatches = Math.min(affordableBatches, have / Math.max(1, req.getCount()));
            }
            if (affordableBatches <= 0) {
                continue;
            }

            // 先模拟测试输入口能否全部容纳这批原料
            List<ItemStack> toFeed = new ArrayList<>();
            boolean canFitAll = true;
            for (ItemStack req : batchInputs) {
                ItemStack feedStack = req.copyWithCount(req.getCount() * affordableBatches);
                ItemStack rem = ItemHandlerHelper.insertItemStacked(inHandler, feedStack, true);
                if (!rem.isEmpty()) {
                    canFitAll = false;
                    break;
                }
                toFeed.add(feedStack);
            }
            if (!canFitAll) {
                // 尝试降为 1 批
                if (affordableBatches > 1) {
                    affordableBatches = 1;
                    toFeed.clear();
                    canFitAll = true;
                    for (ItemStack req : batchInputs) {
                        ItemStack feedStack = req.copy();
                        ItemStack rem = ItemHandlerHelper.insertItemStacked(inHandler, feedStack, true);
                        if (!rem.isEmpty()) {
                            canFitAll = false;
                            break;
                        }
                        toFeed.add(feedStack);
                    }
                }
                if (!canFitAll) continue;
            }

            // 真实扣料并投递进输入口（保留真实组件，绝不以 new ItemStack 洗白）
            for (ItemStack feedStack : toFeed) {
                ItemStack pulled = extractMatchingStackFromAllSources(stationLevel, station, maid, ioTag, feedStack, feedStack.getCount(), effOp);
                if (!pulled.isEmpty()) {
                    ItemStack rem = ItemHandlerHelper.insertItemStacked(inHandler, pulled, false);
                    if (!rem.isEmpty()) {
                        deliverProduct(stationLevel, station, maid, rem);
                    }
                }
            }
            recordFactoryOrder(cdKey, now);
            return new CraftResult(CraftOutcome.DISPATCHED_FACTORY, 0,
                Component.translatable("message.biocomputer_maid_bridge.job.craft.card_fed", affordableBatches, wanted.getHoverName()),
                spec.inputPos());
        }
        return new CraftResult(CraftOutcome.MISSING_INGREDIENTS, 0,
            Component.translatable("message.biocomputer_maid_bridge.job.craft.no_matching_card"), null);
    }

    /**
     * 轨道 B：工作台 1~3 层安全递归手搓核心执行器（默认交付至女仆非保护背包，供施工缺料补货用）。
     */
    public static CraftResult tryHandcraftAtTable(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        ItemStack wanted,
        int neededCount,
        String ioTag,
        @Nullable BlockPos explicitTablePos
    ) {
        return tryHandcraftAtTable(stationLevel, station, maid, wanted, neededCount, ioTag, explicitTablePos, false, resolveEffectiveOperator(maid, null));
    }

    /**
     * 轨道 B：工作台 1~3 层安全递归手搓核心执行器。
     */
    public static CraftResult tryHandcraftAtTable(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        ItemStack wanted,
        int neededCount,
        String ioTag,
        @Nullable BlockPos explicitTablePos,
        boolean deliverToStorageFirst
    ) {
        return tryHandcraftAtTable(stationLevel, station, maid, wanted, neededCount, ioTag, explicitTablePos, deliverToStorageFirst, resolveEffectiveOperator(maid, null));
    }

    /**
     * 轨道 B：支持 2×2 免工作台手搓 + 3×3 工作台 1~3 层安全递归手搓核心执行器。
     *
     * @param explicitTablePos 若调用方已让女仆走到某张工作台旁则直接复用，否则自动查找工作区/周边 8 格工作台。
     * @param deliverToStorageFirst true 表示工坊主动制造：成品与余料优先直接入仓库（存货隙间/工作区公用箱）。
     * @param operatorId 触发本次合成的在线操作者 UUID，用于工作区容器与隙间权限校验。
     */
    public static CraftResult tryHandcraftAtTable(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        ItemStack wanted,
        int neededCount,
        String ioTag,
        @Nullable BlockPos explicitTablePos,
        boolean deliverToStorageFirst,
        @Nullable UUID operatorId
    ) {
        if (wanted.isEmpty() || neededCount <= 0) {
            return new CraftResult(CraftOutcome.MISSING_INGREDIENTS, 0,
                Component.translatable("message.biocomputer_maid_bridge.job.craft.invalid_target"), null);
        }
        UUID effOp = resolveEffectiveOperator(maid, operatorId);
        stationLevel = WirelessIORouter.resolveStationLevel(stationLevel, station);
        BlockPos refPos = maid != null && maid.level() == stationLevel ? maid.blockPosition() : station.getBlockPos();
        BlockPos tablePos = explicitTablePos != null ? explicitTablePos : findAvailableCraftingTable(stationLevel, station, refPos);

        // 单轮最多规划 256 件，大单由调用方按需循环补足，防止单 tick 卡顿
        int cappedCount = Math.min(neededCount, 256);
        Map<Item, Integer> stockPool = snapshotAvailableCounts(stationLevel, station, maid, ioTag, effOp);
        Map<Item, Integer> plannedConsume = new LinkedHashMap<>();
        Map<Item, Integer> surplusOutputs = new LinkedHashMap<>();

        List<RecipeHolder<CraftingRecipe>> allRecipes = stationLevel.getRecipeManager().getAllRecipesFor(RecipeType.CRAFTING);
        int[] stepBudget = new int[]{MAX_PLAN_STEPS};

        boolean hasTableAccess = tablePos != null || stockPool.getOrDefault(Items.CRAFTING_TABLE, 0) > 0;
        int produced;
        if (hasTableAccess) {
            produced = planCraftItem(
                stationLevel, allRecipes, wanted.getItem(), cappedCount, 0,
                new HashSet<>(), stockPool, plannedConsume, surplusOutputs, false, stepBudget
            );
        } else {
            // 无工作台时优先尝试 2×2 免工作台手搓（木板/木棍/火把等）
            produced = planCraftItem(
                stationLevel, allRecipes, wanted.getItem(), cappedCount, 0,
                new HashSet<>(), stockPool, plannedConsume, surplusOutputs, true, stepBudget
            );
            if (produced <= 0) {
                // 3×3 配方缺工作台时：若工作区有木板/原木，自动评估先 2×2 合成 1 张工作台并归库，再继续递归 3×3 合成
                Map<Item, Integer> tableStock = copyStockPool(stockPool);
                Map<Item, Integer> tableConsume = new LinkedHashMap<>();
                Map<Item, Integer> tableSurplus = new LinkedHashMap<>();
                int[] tableBudget = new int[]{MAX_PLAN_STEPS};
                int tableOut = planCraftItem(
                    stationLevel, allRecipes, Items.CRAFTING_TABLE, 1, 0,
                    new HashSet<>(), tableStock, tableConsume, tableSurplus, true, tableBudget
                );
                if (tableOut >= 1) {
                    tableSurplus.merge(Items.CRAFTING_TABLE, tableOut, Integer::sum);
                    int[] fullBudget = new int[]{MAX_PLAN_STEPS};
                    int fullOut = planCraftItem(
                        stationLevel, allRecipes, wanted.getItem(), cappedCount, 0,
                        new HashSet<>(), tableStock, tableConsume, tableSurplus, false, fullBudget
                    );
                    if (fullOut > 0) {
                        stockPool = tableStock;
                        plannedConsume = tableConsume;
                        surplusOutputs = tableSurplus;
                        produced = fullOut;
                        hasTableAccess = true;
                    }
                }
            }
        }

        if (produced <= 0) {
            if (!hasTableAccess && requiresCraftingTableFor(stationLevel, allRecipes, wanted.getItem())) {
                return new CraftResult(CraftOutcome.NO_CRAFTING_TABLE, 0,
                    Component.translatable("message.biocomputer_maid_bridge.job.craft.no_crafting_table"), null);
            }
            return new CraftResult(CraftOutcome.MISSING_INGREDIENTS, 0,
                Component.translatable("message.biocomputer_maid_bridge.job.craft.missing_ingredients_or_recipe", wanted.getHoverName()),
                tablePos);
        }

        // 事务性校验并真实扣减全部底座原料
        Map<Item, ItemStack> actuallyExtracted = new LinkedHashMap<>();
        for (Map.Entry<Item, Integer> e : plannedConsume.entrySet()) {
            int req = e.getValue();
            if (req <= 0) continue;
            ItemStack pulled = extractItemFromAllSources(stationLevel, station, maid, ioTag, e.getKey(), req, effOp);
            if (pulled.getCount() < req) {
                // 回滚已扣物品
                if (!pulled.isEmpty()) deliverWorkshopProduct(stationLevel, station, maid, pulled);
                for (ItemStack prev : actuallyExtracted.values()) {
                    deliverWorkshopProduct(stationLevel, station, maid, prev);
                }
                return new CraftResult(CraftOutcome.MISSING_INGREDIENTS, 0,
                    Component.translatable("message.biocomputer_maid_bridge.job.craft.extract_conflict_rollback"), tablePos);
            }
            actuallyExtracted.put(e.getKey(), pulled);
        }

        // 产出最终成品 + 递归中间步骤产生的余料（例如 1 原木搓 4 木板，只用 2 块，剩余 2 块木板归还仓库不吞料！）
        if (deliverToStorageFirst) {
            deliverWorkshopProduct(stationLevel, station, maid, new ItemStack(wanted.getItem(), produced));
            for (Map.Entry<Item, Integer> extra : surplusOutputs.entrySet()) {
                if (extra.getValue() > 0) {
                    deliverWorkshopProduct(stationLevel, station, maid, new ItemStack(extra.getKey(), extra.getValue()));
                }
            }
        } else {
            deliverProduct(stationLevel, station, maid, new ItemStack(wanted.getItem(), produced));
            for (Map.Entry<Item, Integer> extra : surplusOutputs.entrySet()) {
                if (extra.getValue() > 0) {
                    deliverWorkshopProduct(stationLevel, station, maid, new ItemStack(extra.getKey(), extra.getValue()));
                }
            }
        }

        // 在工作台旁或女仆/站旁播放挥手动画、木工合成音效与粒子
        playCraftEffects(stationLevel, tablePos != null ? tablePos : refPos, maid);

        return new CraftResult(
            CraftOutcome.CRAFTED_HAND,
            produced,
            Component.translatable(
                tablePos != null
                    ? "message.biocomputer_maid_bridge.job.craft.handcrafted_table"
                    : "message.biocomputer_maid_bridge.job.craft.handcrafted",
                wanted.getHoverName(),
                produced
            ),
            tablePos
        );
    }

    private static boolean isHandcraft2x2Recipe(CraftingRecipe recipe) {
        if (recipe instanceof ShapedRecipe shaped) {
            return shaped.getWidth() <= 2 && shaped.getHeight() <= 2;
        }
        if (recipe instanceof ShapelessRecipe) {
            int nonEmpty = 0;
            for (Ingredient ing : recipe.getIngredients()) {
                if (!ing.isEmpty()) nonEmpty++;
            }
            return nonEmpty <= 4;
        }
        return recipe.canCraftInDimensions(2, 2);
    }

    private static boolean requiresCraftingTableFor(
        ServerLevel level,
        List<RecipeHolder<CraftingRecipe>> allRecipes,
        Item targetItem
    ) {
        boolean hasAny3x3 = false;
        for (RecipeHolder<CraftingRecipe> holder : allRecipes) {
            CraftingRecipe recipe = holder.value();
            if (recipe.isSpecial()) continue;
            ItemStack result = recipe.getResultItem(level.registryAccess());
            if (result.isEmpty() || result.getItem() != targetItem || result.isEnchanted()) continue;
            if (isHandcraft2x2Recipe(recipe)) {
                return false;
            }
            hasAny3x3 = true;
        }
        return hasAny3x3;
    }

    /**
     * 1~3 层安全递归规划算法（带总规划步数上限防止卡顿）：
     * 优先选消耗已有库存最多的合法变体；若某槽原料缺货且 depth < MAX_RECURSION_DEPTH，尝试递归子合成。
     * 返回实际规划产出的目标数量（0 表示失败，且保证失败时不污染 stockPool / plannedConsume）。
     */
    private static int planCraftItem(
        ServerLevel level,
        List<RecipeHolder<CraftingRecipe>> allRecipes,
        Item targetItem,
        int wantedCount,
        int depth,
        Set<Item> visiting,
        Map<Item, Integer> stockPool,
        Map<Item, Integer> plannedConsume,
        Map<Item, Integer> surplusOutputs,
        boolean only2x2,
        int[] stepBudget
    ) {
        if (wantedCount <= 0 || depth > MAX_RECURSION_DEPTH || stepBudget[0] <= 0 || !visiting.add(targetItem)) {
            return 0;
        }
        stepBudget[0]--;
        try {
            List<CraftingRecipe> candidates = new ArrayList<>();
            for (RecipeHolder<CraftingRecipe> holder : allRecipes) {
                CraftingRecipe recipe = holder.value();
                if (recipe.isSpecial()) continue;
                if (only2x2 && !isHandcraft2x2Recipe(recipe)) continue;
                ItemStack result = recipe.getResultItem(level.registryAccess());
                if (result.isEmpty() || result.getItem() != targetItem) continue;
                // 跳过带有特殊附魔/自定义组件输出的不可逆特殊配方
                if (result.isEnchanted()) continue;
                NonNullList<Ingredient> ings = recipe.getIngredients();
                if (ings.isEmpty()) continue;
                candidates.add(recipe);
            }
            if (candidates.isEmpty()) return 0;

            // 优先选单次产出数量高或所需槽位简洁的配方
            candidates.sort(Comparator.comparingInt((CraftingRecipe r) -> {
                int nonEmpty = 0;
                for (Ingredient ing : r.getIngredients()) {
                    if (!ing.isEmpty()) nonEmpty++;
                }
                return nonEmpty;
            }));

            for (CraftingRecipe recipe : candidates) {
                if (stepBudget[0] <= 0) break;
                ItemStack resStack = recipe.getResultItem(level.registryAccess());
                int perBatch = Math.max(1, resStack.getCount());
                int neededBatches = (wantedCount + perBatch - 1) / perBatch;

                // 逐批规划，哪怕只够做部分批次也能尽可能多地完成（对顶层手动手搓尤其友好；子递归要求满足全量）
                int minBatches = depth == 0 ? 1 : neededBatches;
                int plannedBatches = 0;

                Map<Item, Integer> workStock = copyStockPool(stockPool);
                Map<Item, Integer> workConsume = new LinkedHashMap<>(plannedConsume);
                Map<Item, Integer> workSurplus = new LinkedHashMap<>(surplusOutputs);

                for (int b = 0; b < neededBatches && stepBudget[0] > 0; b++) {
                    Map<Item, Integer> snapStock = copyStockPool(workStock);
                    Map<Item, Integer> snapConsume = new LinkedHashMap<>(workConsume);
                    Map<Item, Integer> snapSurplus = new LinkedHashMap<>(workSurplus);

                    if (planSingleRecipeBatch(level, allRecipes, recipe, depth, visiting, workStock, workConsume, workSurplus, only2x2, stepBudget)) {
                        plannedBatches++;
                    } else {
                        workStock = snapStock;
                        workConsume = snapConsume;
                        workSurplus = snapSurplus;
                        break;
                    }
                }

                if (plannedBatches >= minBatches) {
                    stockPool.clear();
                    stockPool.putAll(workStock);
                    plannedConsume.clear();
                    plannedConsume.putAll(workConsume);
                    surplusOutputs.clear();
                    surplusOutputs.putAll(workSurplus);
                    int totalOut = plannedBatches * perBatch;
                    if (depth > 0 && totalOut > wantedCount) {
                        // 子递归多搓出的余料记入当前可用虚拟池与最终余料，供同批后续槽位直接复用！
                        int extra = totalOut - wantedCount;
                        stockPool.merge(targetItem, extra, Integer::sum);
                        surplusOutputs.merge(targetItem, extra, Integer::sum);
                        return wantedCount;
                    }
                    return totalOut;
                }
            }
            return 0;
        } finally {
            visiting.remove(targetItem);
        }
    }

    private static boolean planSingleRecipeBatch(
        ServerLevel level,
        List<RecipeHolder<CraftingRecipe>> allRecipes,
        CraftingRecipe recipe,
        int depth,
        Set<Item> visiting,
        Map<Item, Integer> stockPool,
        Map<Item, Integer> plannedConsume,
        Map<Item, Integer> surplusOutputs,
        boolean only2x2,
        int[] stepBudget
    ) {
        for (Ingredient ing : recipe.getIngredients()) {
            if (ing.isEmpty()) continue;
            if (stepBudget[0] <= 0) return false;
            stepBudget[0]--;
            ItemStack[] matching = ing.getItems();
            if (matching.length == 0) return false;

            // 1) 优先选用当前库存数量最多的合法变体（跳过含复杂 NBT 或容器留存类如满桶的变体）
            Item bestAvailable = null;
            int bestCount = 0;
            for (ItemStack opt : matching) {
                if (opt.isEmpty() || opt.hasCraftingRemainingItem()) continue;
                int have = stockPool.getOrDefault(opt.getItem(), 0);
                if (have > bestCount) {
                    bestCount = have;
                    bestAvailable = opt.getItem();
                }
            }

            if (bestAvailable != null && bestCount > 0) {
                consumeFromVirtualPool(bestAvailable, 1, stockPool, plannedConsume, surplusOutputs);
                continue;
            }

            // 2) 库存不足时，若深度允许则递归尝试子合成
            if (depth >= MAX_RECURSION_DEPTH || stepBudget[0] <= 0) {
                return false;
            }
            boolean subOk = false;
            Set<Item> triedItems = new HashSet<>();
            for (ItemStack opt : matching) {
                if (stepBudget[0] <= 0) break;
                if (opt.isEmpty() || opt.hasCraftingRemainingItem()) continue;
                Item subItem = opt.getItem();
                if (!triedItems.add(subItem)) continue;
                int subGot = planCraftItem(level, allRecipes, subItem, 1, depth + 1, visiting, stockPool, plannedConsume, surplusOutputs, only2x2, stepBudget);
                if (subGot >= 1) {
                    subOk = true;
                    break;
                }
            }
            if (!subOk) return false;
        }
        return true;
    }

    private static void consumeFromVirtualPool(
        Item item,
        int count,
        Map<Item, Integer> stockPool,
        Map<Item, Integer> plannedConsume,
        Map<Item, Integer> surplusOutputs
    ) {
        stockPool.merge(item, -count, Integer::sum);
        // 优先抵消本次递归刚产生的余料，剩余部分才从真实仓库扣减
        int sur = surplusOutputs.getOrDefault(item, 0);
        if (sur >= count) {
            surplusOutputs.put(item, sur - count);
        } else {
            if (sur > 0) surplusOutputs.put(item, 0);
            plannedConsume.merge(item, count - sur, Integer::sum);
        }
    }

    /**
     * 判断是否为无附加组件/无耐久损耗/无容器内容/无存储附魔的纯默认原料栈。
     * 用于常规按 Item 计数的合成/烧炼/切石/堆肥原料筛选，防止误抽受损装备、附魔书、药水、潜影盒等导致免费修装备或洗组件。
     */
    public static boolean isPlainIngredientStack(ItemStack st) {
        if (st == null || st.isEmpty()) return false;
        if (st.isEnchanted() || st.isDamaged()) return false;
        if (!st.getComponentsPatch().isEmpty()) return false;
        var storedEnch = st.get(DataComponents.STORED_ENCHANTMENTS);
        if (storedEnch != null && !storedEnch.isEmpty()) return false;
        if (HiddenJobSupport.hasNonEmptyContainerContents(st)) return false;
        var potion = st.get(DataComponents.POTION_CONTENTS);
        if (potion != null && (potion.potion().isPresent() || potion.customEffects().iterator().hasNext())) return false;
        return true;
    }

    /**
     * 感知创造工作箱的轻量库存视图：
     * - keySet()/entrySet() 仅包含真实仓库/背包中存在的物品（防止自动烧炼/自动堆肥扫描全注册表）；
     * - 对指定 Item 按键查询（get/getOrDefault）时，若可达创造工作箱可供应则至少返回 CREATIVE_VIRTUAL_STOCK，不误报缺料。
     */
    private static final class CreativeAwareStockMap extends HashMap<Item, Integer> {
        private final Predicate<Item> creativeSupplier;

        private CreativeAwareStockMap(Map<Item, Integer> base, Predicate<Item> creativeSupplier) {
            super(base);
            this.creativeSupplier = creativeSupplier;
        }

        private CreativeAwareStockMap copy() {
            return new CreativeAwareStockMap(this, this.creativeSupplier);
        }

        @Override
        public Integer get(Object key) {
            Integer real = super.get(key);
            if (key instanceof Item item && creativeSupplier.test(item)) {
                int baseVal = real == null ? 0 : real;
                return Math.max(baseVal, WirelessIORouter.CREATIVE_VIRTUAL_STOCK);
            }
            return real;
        }

        @Override
        public Integer getOrDefault(Object key, Integer defaultValue) {
            Integer v = get(key);
            return v != null ? v : defaultValue;
        }

        @Override
        public Integer merge(Item key, Integer value, java.util.function.BiFunction<? super Integer, ? super Integer, ? extends Integer> remappingFunction) {
            if (!super.containsKey(key) && creativeSupplier.test(key)) {
                super.put(key, WirelessIORouter.CREATIVE_VIRTUAL_STOCK);
            }
            return super.merge(key, value, remappingFunction);
        }
    }

    private static Map<Item, Integer> copyStockPool(Map<Item, Integer> pool) {
        if (pool instanceof CreativeAwareStockMap cam) {
            return cam.copy();
        }
        return new HashMap<>(pool);
    }

    /**
     * 统计女仆背包（跳过保护格）+ 休息站取货隙间 + 工作区自由公用仓的各类纯默认原料总量。
     * 若可达源包含创造工作箱，返回感知虚拟库存的视图（keySet 仍仅枚举真实库存，避免误触发全物品烧炼/堆肥）。
     */
    public static Map<Item, Integer> snapshotAvailableCounts(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        String ioTag
    ) {
        return snapshotAvailableCounts(stationLevel, station, maid, ioTag, resolveEffectiveOperator(maid, null));
    }

    public static Map<Item, Integer> snapshotAvailableCounts(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        String ioTag,
        @Nullable UUID operatorId
    ) {
        UUID effOp = resolveEffectiveOperator(maid, operatorId);
        stationLevel = WirelessIORouter.resolveStationLevel(stationLevel, station);
        Map<Item, Integer> counts = new HashMap<>();

        if (maid != null) {
            IItemHandler bp = maid.getAvailableBackpackInv();
            int slots = Math.min(36, bp.getSlots());
            for (int i = 0; i < slots; i++) {
                if (station.isSlotProtected(i)) continue;
                ItemStack st = bp.getStackInSlot(i);
                if (isPlainIngredientStack(st)) {
                    counts.merge(st.getItem(), st.getCount(), Integer::sum);
                }
            }
        }

        Set<BlockPos> seen = new HashSet<>();
        for (WirelessIORouter.MatchedIO io : WirelessIORouter.resolveWirelessIOs(station, false, ioTag, effOp, false)) {
            BlockPos pos = io.chestPos();
            if (pos == null) continue;
            if (!seen.add(pos.immutable())) continue;
            BlockPos half = WirelessIORouter.getConnectedChestHalf(stationLevel, pos);
            if (half != null) seen.add(half);
            accumulateHandlerCounts(WirelessIORouter.getBlockItemHandler(stationLevel, pos), counts);
        }

        if (ioTag == null || ioTag.isBlank()) {
            for (BlockPos pos : WirelessIORouter.resolveFreeWorkspaceStorageContainers(stationLevel, station, effOp)) {
                if (!seen.add(pos.immutable())) continue;
                accumulateHandlerCounts(WirelessIORouter.getBlockItemHandler(stationLevel, pos), counts);
            }
        }

        if (WirelessIORouter.hasAccessibleCreativeWorkbox(stationLevel, station, ioTag, effOp)) {
            final ServerLevel resolvedLevel = stationLevel;
            return new CreativeAwareStockMap(
                counts,
                item -> item != null && WirelessIORouter.canCreativeWorkboxSupply(resolvedLevel, station, ioTag, new ItemStack(item, 1), effOp)
            );
        }
        return counts;
    }

    private static void accumulateHandlerCounts(@Nullable IItemHandler handler, Map<Item, Integer> counts) {
        if (handler == null) return;
        for (int i = 0; i < handler.getSlots(); i++) {
            ItemStack st = handler.getStackInSlot(i);
            if (isPlainIngredientStack(st)) {
                counts.merge(st.getItem(), st.getCount(), Integer::sum);
            }
        }
    }

    /**
     * 按完整组件语义统计女仆背包（跳过保护格）+ 取货隙间 + 工作区自由公用仓中与模板完全一致的物品总量。
     */
    public static int countMatchingStackFromAllSources(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        String ioTag,
        ItemStack template
    ) {
        return countMatchingStackFromAllSources(stationLevel, station, maid, ioTag, template, resolveEffectiveOperator(maid, null));
    }

    public static int countMatchingStackFromAllSources(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        String ioTag,
        ItemStack template,
        @Nullable UUID operatorId
    ) {
        if (template == null || template.isEmpty()) return 0;
        UUID effOp = resolveEffectiveOperator(maid, operatorId);
        int total = 0;
        if (maid != null) {
            IItemHandler bp = maid.getAvailableBackpackInv();
            int slots = Math.min(36, bp.getSlots());
            for (int i = 0; i < slots; i++) {
                if (station.isSlotProtected(i)) continue;
                ItemStack st = bp.getStackInSlot(i);
                if (!st.isEmpty() && ItemStack.isSameItemSameComponents(st, template)) {
                    total += st.getCount();
                }
            }
        }
        total += WirelessIORouter.countInStationWithdrawStorage(
            stationLevel, station, ioTag,
            st -> !st.isEmpty() && ItemStack.isSameItemSameComponents(st, template),
            effOp
        );
        if (total < WirelessIORouter.CREATIVE_VIRTUAL_STOCK
            && WirelessIORouter.canCreativeWorkboxSupply(stationLevel, station, ioTag, template, effOp)) {
            return WirelessIORouter.CREATIVE_VIRTUAL_STOCK;
        }
        return total;
    }

    /**
     * 按完整组件语义从全源抽取与模板完全一致的真实物品栈，禁止用 new ItemStack 重建洗组件。
     */
    public static ItemStack extractMatchingStackFromAllSources(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        String ioTag,
        ItemStack template,
        int count
    ) {
        return extractMatchingStackFromAllSources(stationLevel, station, maid, ioTag, template, count, resolveEffectiveOperator(maid, null));
    }

    public static ItemStack extractMatchingStackFromAllSources(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        String ioTag,
        ItemStack template,
        int count,
        @Nullable UUID operatorId
    ) {
        if (template == null || template.isEmpty() || count <= 0) return ItemStack.EMPTY;
        UUID effOp = resolveEffectiveOperator(maid, operatorId);
        int remaining = count;
        ItemStack accumulated = ItemStack.EMPTY;

        if (maid != null && remaining > 0) {
            IItemHandler bp = maid.getAvailableBackpackInv();
            int slots = Math.min(36, bp.getSlots());
            for (int i = 0; i < slots && remaining > 0; i++) {
                if (station.isSlotProtected(i)) continue;
                ItemStack st = bp.getStackInSlot(i);
                if (!st.isEmpty() && ItemStack.isSameItemSameComponents(st, template)) {
                    ItemStack ex = bp.extractItem(i, Math.min(remaining, st.getCount()), false);
                    if (!ex.isEmpty()) {
                        if (accumulated.isEmpty()) {
                            accumulated = ex.copy();
                        } else if (ItemStack.isSameItemSameComponents(accumulated, ex)) {
                            accumulated.grow(ex.getCount());
                        } else {
                            deliverWorkshopProduct(stationLevel, station, maid, ex);
                            continue;
                        }
                        remaining -= ex.getCount();
                    }
                }
            }
        }

        int perPullCap = Math.max(1, template.getMaxStackSize());
        while (remaining > 0) {
            ItemStack pulled = WirelessIORouter.pullFromStationWithdrawStorage(
                stationLevel, station, ioTag,
                st -> !st.isEmpty() && ItemStack.isSameItemSameComponents(st, template),
                Math.min(remaining, perPullCap),
                null,
                true,
                effOp
            );
            if (pulled.isEmpty()) break;
            if (accumulated.isEmpty()) {
                accumulated = pulled.copy();
            } else if (ItemStack.isSameItemSameComponents(accumulated, pulled)) {
                accumulated.grow(pulled.getCount());
            } else {
                deliverWorkshopProduct(stationLevel, station, maid, pulled);
                break;
            }
            remaining -= pulled.getCount();
        }
        if (remaining > 0 && WirelessIORouter.canCreativeWorkboxSupply(stationLevel, station, ioTag, template, effOp)) {
            if (accumulated.isEmpty()) {
                accumulated = template.copyWithCount(remaining);
            } else if (ItemStack.isSameItemSameComponents(accumulated, template)) {
                accumulated.grow(remaining);
            }
        }
        return accumulated;
    }

    /**
     * 依次从女仆背包（非保护格）、休息站取货隙间、工作区自由公用仓抽取指定数量的纯默认原料栈（返回真实抽出栈，绝不重建）。
     */
    public static ItemStack extractItemFromAllSources(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        String ioTag,
        Item targetItem,
        int count
    ) {
        return extractItemFromAllSources(stationLevel, station, maid, ioTag, targetItem, count, resolveEffectiveOperator(maid, null));
    }

    public static ItemStack extractItemFromAllSources(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        String ioTag,
        Item targetItem,
        int count,
        @Nullable UUID operatorId
    ) {
        if (targetItem == null || count <= 0) return ItemStack.EMPTY;
        UUID effOp = resolveEffectiveOperator(maid, operatorId);
        int remaining = count;
        ItemStack accumulated = ItemStack.EMPTY;

        if (maid != null && remaining > 0) {
            IItemHandler bp = maid.getAvailableBackpackInv();
            int slots = Math.min(36, bp.getSlots());
            for (int i = 0; i < slots && remaining > 0; i++) {
                if (station.isSlotProtected(i)) continue;
                ItemStack st = bp.getStackInSlot(i);
                if (st.getItem() == targetItem && isPlainIngredientStack(st)) {
                    ItemStack ex = bp.extractItem(i, Math.min(remaining, st.getCount()), false);
                    if (!ex.isEmpty()) {
                        if (accumulated.isEmpty()) {
                            accumulated = ex.copy();
                        } else if (ItemStack.isSameItemSameComponents(accumulated, ex)) {
                            accumulated.grow(ex.getCount());
                        } else {
                            deliverWorkshopProduct(stationLevel, station, maid, ex);
                            continue;
                        }
                        remaining -= ex.getCount();
                    }
                }
            }
        }

        int perPullCap = Math.max(1, targetItem.getDefaultMaxStackSize());
        while (remaining > 0) {
            ItemStack pulled = WirelessIORouter.pullFromStationWithdrawStorage(
                stationLevel, station, ioTag,
                st -> st.getItem() == targetItem && isPlainIngredientStack(st),
                Math.min(remaining, perPullCap),
                null,
                true,
                effOp
            );
            if (pulled.isEmpty()) break;
            if (accumulated.isEmpty()) {
                accumulated = pulled.copy();
            } else if (ItemStack.isSameItemSameComponents(accumulated, pulled)) {
                accumulated.grow(pulled.getCount());
            } else {
                deliverWorkshopProduct(stationLevel, station, maid, pulled);
                break;
            }
            remaining -= pulled.getCount();
        }
        if (remaining > 0 && WirelessIORouter.canCreativeWorkboxSupply(stationLevel, station, ioTag, new ItemStack(targetItem, 1), effOp)) {
            if (accumulated.isEmpty()) {
                accumulated = new ItemStack(targetItem, remaining);
            } else {
                accumulated.grow(remaining);
            }
        }
        return accumulated;
    }

    /**
     * 将合成/工厂产出的物品安全交付（优先进女仆非保护背包格，装不下时归入休息站存货隙间或工作区公用箱）。
     * 用于建筑/填坑/插火把中途缺料补货。
     */
    public static void deliverProduct(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        ItemStack product
    ) {
        if (product.isEmpty()) return;
        ItemStack rem = product.copy();
        if (maid != null) {
            rem = insertIntoUnprotectedMaidBackpack(station, maid, rem);
        }
        if (!rem.isEmpty()) {
            rem = insertIntoStationStorage(stationLevel, station, rem);
        }
        if (!rem.isEmpty()) {
            dropOverflow(stationLevel, station, maid, rem);
        }
    }

    /**
     * 工坊/工厂成品直出入库交付：优先直接归入休息站存货隙间与工作区公用存储箱，
     * 仓库全满时再暂存到女仆非保护背包格（配合完工自动卸货，彻底避免成品留在女仆保护格里不入库）。
     */
    public static void deliverWorkshopProduct(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid,
        ItemStack product
    ) {
        if (product.isEmpty()) return;
        ItemStack rem = insertIntoStationStorage(stationLevel, station, product.copy());
        if (!rem.isEmpty() && maid != null) {
            rem = insertIntoUnprotectedMaidBackpack(station, maid, rem);
        }
        if (!rem.isEmpty()) {
            dropOverflow(stationLevel, station, maid, rem);
        }
    }

    private static ItemStack insertIntoStationStorage(ServerLevel stationLevel, MaidRestStationBlockEntity station, ItemStack stack) {
        if (stack.isEmpty()) return ItemStack.EMPTY;
        List<WirelessIORouter.MatchedIO> depositIos = WirelessIORouter.resolveWirelessIOs(station, true, "");
        return WirelessIORouter.putBackToSpecificIOs(stationLevel, station, depositIos, true, stack);
    }

    private static ItemStack insertIntoUnprotectedMaidBackpack(MaidRestStationBlockEntity station, EntityMaid maid, ItemStack stack) {
        if (stack.isEmpty()) return ItemStack.EMPTY;
        IItemHandler bp = maid.getAvailableBackpackInv();
        ItemStack rem = stack.copy();
        int slots = Math.min(36, bp.getSlots());
        // 先堆叠到已有同类物品的非保护格
        for (int i = 0; i < slots && !rem.isEmpty(); i++) {
            if (station.isSlotProtected(i)) continue;
            ItemStack cur = bp.getStackInSlot(i);
            if (!cur.isEmpty() && ItemStack.isSameItemSameComponents(cur, rem)) {
                rem = bp.insertItem(i, rem, false);
            }
        }
        // 再放进空的非保护格
        for (int i = 0; i < slots && !rem.isEmpty(); i++) {
            if (station.isSlotProtected(i)) continue;
            if (bp.getStackInSlot(i).isEmpty()) {
                rem = bp.insertItem(i, rem, false);
            }
        }
        return rem;
    }

    private static void dropOverflow(ServerLevel stationLevel, MaidRestStationBlockEntity station, @Nullable EntityMaid maid, ItemStack rem) {
        BlockPos dropPos = maid != null ? maid.blockPosition() : station.getBlockPos().above();
        net.minecraft.world.Containers.dropItemStack(
            maid != null && maid.level() instanceof ServerLevel ml ? ml : stationLevel,
            dropPos.getX() + 0.5, dropPos.getY() + 0.5, dropPos.getZ() + 0.5, rem
        );
    }

    private static int pullMatchingFromHandler(
        IItemHandler handler,
        ItemStack wanted,
        int maxCount,
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable EntityMaid maid
    ) {
        int remaining = maxCount;
        int total = 0;
        for (int i = 0; i < handler.getSlots() && remaining > 0; i++) {
            ItemStack st = handler.getStackInSlot(i);
            if (st.isEmpty() || !ItemStack.isSameItem(st, wanted)) continue;
            ItemStack ex = handler.extractItem(i, Math.min(remaining, st.getCount()), false);
            if (!ex.isEmpty()) {
                total += ex.getCount();
                remaining -= ex.getCount();
                deliverProduct(stationLevel, station, maid, ex);
            }
        }
        return total;
    }

    private static List<ItemStack> inferSimpleInputsForOutput(ServerLevel level, ItemStack wanted) {
        // 先试原版合成配方
        for (RecipeHolder<CraftingRecipe> holder : level.getRecipeManager().getAllRecipesFor(RecipeType.CRAFTING)) {
            CraftingRecipe r = holder.value();
            if (r.isSpecial()) continue;
            if (!ItemStack.isSameItem(r.getResultItem(level.registryAccess()), wanted)) continue;
            Map<Item, Integer> reqs = new LinkedHashMap<>();
            boolean valid = true;
            for (Ingredient ing : r.getIngredients()) {
                if (ing.isEmpty()) continue;
                ItemStack[] opts = ing.getItems();
                if (opts.length == 0 || opts[0].isEmpty()) { valid = false; break; }
                reqs.merge(opts[0].getItem(), 1, Integer::sum);
            }
            if (valid && !reqs.isEmpty()) {
                List<ItemStack> out = new ArrayList<>();
                reqs.forEach((item, cnt) -> out.add(new ItemStack(item, cnt)));
                return out;
            }
        }
        // 再试原版烧炼配方
        for (var holder : level.getRecipeManager().getAllRecipesFor(RecipeType.SMELTING)) {
            if (!ItemStack.isSameItem(holder.value().getResultItem(level.registryAccess()), wanted)) continue;
            var ings = holder.value().getIngredients();
            if (!ings.isEmpty() && ings.get(0).getItems().length > 0) {
                return List.of(ings.get(0).getItems()[0].copyWithCount(1));
            }
        }
        return List.of();
    }

    public static void playCraftEffects(ServerLevel level, BlockPos tablePos, @Nullable EntityMaid maid) {
        if (maid != null) {
            maid.swing(InteractionHand.MAIN_HAND);
        }
        level.playSound(null, tablePos, SoundEvents.WOOD_HIT, SoundSource.BLOCKS, 0.7f, 1.15f);
        level.playSound(null, tablePos, SoundEvents.VILLAGER_WORK_TOOLSMITH, SoundSource.BLOCKS, 0.45f, 1.25f);
        level.sendParticles(
            ParticleTypes.HAPPY_VILLAGER,
            tablePos.getX() + 0.5, tablePos.getY() + 1.05, tablePos.getZ() + 0.5,
            5, 0.28, 0.15, 0.28, 0.02
        );
    }

    private static String cooldownKey(ServerLevel level, BlockPos stationPos, Item item) {
        ResourceLocation id = BuiltInRegistries.ITEM.getKey(item);
        return level.dimension().location() + "@" + stationPos.asLong() + "@" + id;
    }
}
