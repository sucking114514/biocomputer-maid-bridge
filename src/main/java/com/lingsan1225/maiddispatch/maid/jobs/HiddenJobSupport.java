package com.lingsan1225.maiddispatch.maid.jobs;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.AlertState;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.compat.sophisticated.SophisticatedCompat;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.phone.PhoneWishData;
import com.lingsan1225.maiddispatch.phone.StationMessages;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.init.InitEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.HoeItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.PickaxeItem;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.item.ShovelItem;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.item.crafting.SmeltingRecipe;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.BushBlock;
import net.minecraft.world.level.block.DeadBushBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.TallGrassBlock;
import net.minecraft.world.level.block.VineBlock;
import net.minecraft.world.level.block.WebBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.common.ItemAbilities;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * 隐藏工程工种公共底座：
 * - 严格按方块类型匹配与切换主手工具（镐/铲/斧/剪刀/空手），耐久 ≤ 2 自动从休息站取货隙间换新；
 * - 从背包或休息站取货隙间自动拉料；
 * - 干净破坏方块并把掉落物直接收入背包（满包溢出才掉地上）；
 * - 向 Progravity OS 手机发送实时进度/缺料/缺工具推送。
 */
public final class HiddenJobSupport {
    private HiddenJobSupport() {}

    /** 与普通玩家相近的放置方块节奏（8 tick ≈ 0.4 秒/格，约 2.5 格/秒） */
    public static final int PLACE_INTERVAL_TICKS = 8;
    /** 连续挖掘两格方块之间的自然冷却（与原版玩家连挖冷却 4~5 tick 一致） */
    public static final int POST_BREAK_COOLDOWN_TICKS = 4;

    private static final Map<UUID, String> PENDING_SHORTAGE_ABORTS = new ConcurrentHashMap<>();

    /**
     * 统一缺料/缺工具放弃任务并报警入口（#15）：
     * 1. 触发休息站声光/比较器/跑屏告警（AlertState.MISSING_SUPPLY）；
     * 2. 向手机推送明确缺少物资名的错误通知；
     * 3. 登记待处理的女仆缺料放弃标记，由 TerminalBehavior 在清订单前完成安全卸货与缺料气泡提示。
     */
    public static void triggerShortageAbort(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        StationTaskOrder order,
        @Nullable Component missingItem,
        Component phoneMessage
    ) {
        Component safeItem = missingItem != null
            ? missingItem
            : Component.translatable("message.biocomputer_maid_bridge.job.shortage.essential_supply");
        String rawName = safeItem.getString();
        String cleanName = rawName == null || rawName.isBlank()
            ? Component.translatable("message.biocomputer_maid_bridge.job.shortage.essential_supply").getString()
            : rawName.trim();
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
        station.setAlertState(stationLevel, AlertState.MISSING_SUPPLY, cleanName);
        notifyPhone(level, station, order, phoneMessage, true);
        if (PENDING_SHORTAGE_ABORTS.size() > 256) {
            PENDING_SHORTAGE_ABORTS.clear();
        }
        PENDING_SHORTAGE_ABORTS.put(maid.getUUID(), cleanName);
    }

    @Nullable
    public static String consumePendingShortageAbort(UUID maidUuid) {
        return maidUuid == null ? null : PENDING_SHORTAGE_ABORTS.remove(maidUuid);
    }

    public static void clearPendingShortageAbort(UUID maidUuid) {
        if (maidUuid != null) {
            PENDING_SHORTAGE_ABORTS.remove(maidUuid);
        }
    }

    /**
     * 稳态施工站定辅助（#12 / #13）：每 tick 擦除拾取 AI 与行走目标、阻尼水平惯性并锁定朝向目标方块，
     * 彻底杜绝车万女仆自带拾取 AI 把女仆拉出触及范围导致挖掘裂纹归零或站桩偏移。
     */
    public static void stabilizeMaidForWork(EntityMaid maid, @Nullable BlockPos lookTarget) {
        maid.getBrain().eraseMemory(InitEntities.VISIBLE_PICKUP_ENTITIES.get());
        maid.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
        maid.getNavigation().stop();
        Vec3 dm = maid.getDeltaMovement();
        if (dm.x * dm.x + dm.z * dm.z > 1.0E-4) {
            maid.setDeltaMovement(dm.x * 0.2, dm.y, dm.z * 0.2);
        }
        if (lookTarget != null) {
            maid.getLookControl().setLookAt(
                lookTarget.getX() + 0.5,
                lookTarget.getY() + 0.5,
                lookTarget.getZ() + 0.5,
                30.0F,
                30.0F
            );
        }
    }

    @Nullable
    public static MaidRestStationBlockEntity resolveBoundStation(@Nullable ServerLevel level, @Nullable EntityMaid maid) {
        if (level == null || maid == null || level.getServer() == null) return null;
        if (com.lingsan1225.maiddispatch.maid.MaidBridgeExtension.TERMINAL_DATA_KEY == null) return null;
        com.lingsan1225.maiddispatch.data.MaidTerminalData td = maid.getOrCreateData(
            com.lingsan1225.maiddispatch.maid.MaidBridgeExtension.TERMINAL_DATA_KEY,
            new com.lingsan1225.maiddispatch.data.MaidTerminalData()
        );
        BlockPos stationPos = td.getStationPos();
        if (stationPos == null) return null;
        ServerLevel stationLevel = level.getServer().getLevel(td.getStationDimensionKey());
        if (stationLevel == null || !stationLevel.isLoaded(stationPos)) return null;
        return stationLevel.getBlockEntity(stationPos) instanceof MaidRestStationBlockEntity be ? be : null;
    }

    /**
     * 安全将非食物物品收入女仆背包：跳过休息站所有受保护槽位（含 0 号食物专槽与红叉保护槽），
     * 优先合并到未保护同类物品槽，其次放入未保护空槽，装不下的余量返回给调用方处理。
     */
    public static ItemStack insertIntoMaidBackpackRespectingProtection(
        @Nullable ServerLevel level,
        @Nullable MaidRestStationBlockEntity station,
        EntityMaid maid,
        ItemStack stack
    ) {
        if (stack == null || stack.isEmpty()) return ItemStack.EMPTY;
        MaidRestStationBlockEntity effectiveStation = station != null ? station : resolveBoundStation(level, maid);
        return WirelessIORouter.insertIntoMaidBackpackRespectingLocks(
            maid.getAvailableBackpackInv(),
            stack,
            null,
            effectiveStation
        );
    }

    @Nullable
    public static UUID resolveOperatorId(@Nullable EntityMaid maid, @Nullable StationTaskOrder order) {
        if (order != null && order.operatorId() != null) return order.operatorId();
        if (maid != null && com.lingsan1225.maiddispatch.maid.MaidBridgeExtension.TERMINAL_DATA_KEY != null) {
            com.lingsan1225.maiddispatch.data.MaidTerminalData td = maid.getOrCreateData(
                com.lingsan1225.maiddispatch.maid.MaidBridgeExtension.TERMINAL_DATA_KEY,
                new com.lingsan1225.maiddispatch.data.MaidTerminalData()
            );
            if (td.getActiveOrder() != null && td.getActiveOrder().operatorId() != null) {
                return td.getActiveOrder().operatorId();
            }
        }
        return maid != null ? maid.getOwnerUUID() : null;
    }

    public enum ToolKind {
        AXE("message.biocomputer_maid_bridge.tool.axe"),
        PICKAXE("message.biocomputer_maid_bridge.tool.pickaxe"),
        SHOVEL("message.biocomputer_maid_bridge.tool.shovel"),
        HOE("message.biocomputer_maid_bridge.tool.hoe"),
        SHEARS("message.biocomputer_maid_bridge.tool.shears");

        private final String translationKey;

        ToolKind(String translationKey) {
            this.translationKey = translationKey;
        }

        public Component displayComponent() {
            return Component.translatable(translationKey);
        }

        public String logName() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }

        public static Component displayComponentOrGeneric(@Nullable ToolKind kind) {
            return kind != null
                ? kind.displayComponent()
                : Component.translatable("message.biocomputer_maid_bridge.tool.generic");
        }

        public static Component displayComponentOrDefault(@Nullable ToolKind kind, ToolKind fallback) {
            return (kind != null ? kind : fallback).displayComponent();
        }
    }

    /**
     * 单个方块对应的工具需求：
     * - kind == null：柔软/普通方块，应切空手挖；
     * - required == true：必须持有对应工具（且满足挖掘等级），缺少则绝不空手/低级镐硬挖；
     * - required == false：优先切对应工具，缺少时切空手继续挖。
     */
    public record ToolRequirement(@Nullable ToolKind kind, boolean required) {}

    /**
     * 工具准备结果：区分“就绪 / 缺少该类工具 / 有同类工具但挖掘等级不够”。
     */
    public record ToolPrepResult(boolean ready, @Nullable ToolKind missingKind, boolean insufficientTier) {
        public static final ToolPrepResult READY = new ToolPrepResult(true, null, false);

        public static ToolPrepResult missing(ToolKind kind) {
            return new ToolPrepResult(false, kind, false);
        }

        public static ToolPrepResult lowTier(ToolKind kind) {
            return new ToolPrepResult(false, kind, true);
        }
    }

    /**
     * 拟真挖掘进度跟踪器：按原版玩家挖掘时间逐刻蓄力、挥手、敲击音效并同步方块裂纹（0~9），
     * 进度条满才真正破坏方块，彻底告别“一碰就碎”的瞬挖感。
     */
    public static final class BlockBreakTracker {
        @Nullable
        private BlockPos activePos;
        private int elapsedTicks = 0;

        public boolean isBreaking(@Nullable BlockPos pos) {
            return pos != null && activePos != null && activePos.equals(pos) && elapsedTicks > 0;
        }

        public void clear(@Nullable ServerLevel level, @Nullable EntityMaid maid) {
            if (activePos != null && level != null && maid != null) {
                level.destroyBlockProgress(maid.getId(), activePos, -1);
            }
            activePos = null;
            elapsedTicks = 0;
        }

        public boolean tickBreak(ServerLevel level, EntityMaid maid, BlockPos pos, BlockState state, int totalTicks) {
            stabilizeMaidForWork(maid, pos);
            if (totalTicks <= 1) {
                clear(level, maid);
                return true;
            }
            if (activePos == null || !activePos.equals(pos)) {
                clear(level, maid);
                activePos = pos.immutable();
                elapsedTicks = 0;
            }

            elapsedTicks++;
            if (elapsedTicks == 1 || elapsedTicks % 5 == 0) {
                maid.swing(InteractionHand.MAIN_HAND);
                SoundType st = state.getSoundType(level, pos, maid);
                level.playSound(
                    null, pos, st.getHitSound(), SoundSource.BLOCKS,
                    (st.getVolume() + 0.5F) * 0.25F, st.getPitch() * 0.5F
                );
            }

            if (elapsedTicks >= totalTicks) {
                level.destroyBlockProgress(maid.getId(), pos, -1);
                activePos = null;
                elapsedTicks = 0;
                return true;
            }

            int stage = Math.min(9, (elapsedTicks * 10) / totalTicks);
            level.destroyBlockProgress(maid.getId(), pos, stage);
            return false;
        }
    }

    public static boolean isShearableFoliage(BlockState state) {
        Block b = state.getBlock();
        return state.is(BlockTags.LEAVES)
            || b instanceof LeavesBlock
            || b instanceof TallGrassBlock
            || b instanceof VineBlock
            || b instanceof DeadBushBlock
            || b instanceof WebBlock
            || (b instanceof BushBlock && state.canBeReplaced());
    }

    /**
     * 统一按方块类型解析工具需求：
     * 1. 草/树叶：开启「剪草叶」时强制剪刀，关闭时切空手；
     * 2. 石头/矿物/金属块（#mineable/pickaxe）：强制用镐，缺镐绝不空手挖；
     * 3. 泥土/沙子/沙砾/雪（#mineable/shovel）：优先用锹，缺锹切空手；
     * 4. 原木/木板/木质（#mineable/axe）：优先用斧，缺斧切空手；
     * 5. 干草/下界疣等（#mineable/hoe）：优先用锄，缺锄切空手；
     * 6. 其他 requiresCorrectToolForDrops 方块：兜底强制用镐；
     * 7. 其余柔软方块：切空手。
     */
    public static ToolRequirement resolveToolRequirement(BlockState state, boolean shearFoliage) {
        if (isShearableFoliage(state)) {
            return shearFoliage
                ? new ToolRequirement(ToolKind.SHEARS, true)
                : new ToolRequirement(null, false);
        }
        if (state.is(BlockTags.MINEABLE_WITH_PICKAXE)) {
            return new ToolRequirement(ToolKind.PICKAXE, true);
        }
        if (state.is(BlockTags.MINEABLE_WITH_SHOVEL)) {
            return new ToolRequirement(ToolKind.SHOVEL, false);
        }
        if (state.is(BlockTags.MINEABLE_WITH_AXE)) {
            return new ToolRequirement(ToolKind.AXE, false);
        }
        if (state.is(BlockTags.MINEABLE_WITH_HOE)) {
            return new ToolRequirement(ToolKind.HOE, false);
        }
        if (state.requiresCorrectToolForDrops()) {
            return new ToolRequirement(ToolKind.PICKAXE, true);
        }
        return new ToolRequirement(null, false);
    }

    public static ToolKind requiredToolFor(BlockState state) {
        ToolRequirement req = resolveToolRequirement(state, true);
        return req.kind() != null ? req.kind() : ToolKind.SHOVEL;
    }

    /**
     * 判断物品是否属于指定工具类型（兼容原版与模组自定义工具，不检查耐久）。
     */
    public static boolean matchesToolType(ItemStack stack, ToolKind kind) {
        if (stack.isEmpty()) return false;
        return switch (kind) {
            case AXE -> stack.getItem() instanceof AxeItem
                || stack.is(ItemTags.AXES)
                || stack.canPerformAction(ItemAbilities.AXE_DIG);
            case PICKAXE -> stack.getItem() instanceof PickaxeItem
                || stack.is(ItemTags.PICKAXES)
                || stack.canPerformAction(ItemAbilities.PICKAXE_DIG);
            case SHOVEL -> stack.getItem() instanceof ShovelItem
                || stack.is(ItemTags.SHOVELS)
                || stack.canPerformAction(ItemAbilities.SHOVEL_DIG);
            case HOE -> stack.getItem() instanceof HoeItem
                || stack.is(ItemTags.HOES)
                || stack.canPerformAction(ItemAbilities.HOE_DIG);
            case SHEARS -> stack.getItem() instanceof ShearsItem
                || stack.canPerformAction(ItemAbilities.SHEARS_HARVEST)
                || stack.canPerformAction(ItemAbilities.SHEARS_DIG);
        };
    }

    public static boolean matchesTool(ItemStack stack, ToolKind kind) {
        if (!matchesToolType(stack, kind)) return false;
        if (stack.isDamageableItem() && (stack.getMaxDamage() - stack.getDamageValue()) <= 2) {
            return false; // 即将损坏（剩余耐久 <= 2）视为不可用，触发换新工具
        }
        return true;
    }

    /**
     * 统一的挖掘前工具准备入口（供整地、伐木、蓝图清障共用）：
     * - 必须工具（镐、剪草叶开启时的剪刀）：校验工具类型 + 挖掘等级（Tier），主手 → 背包 → 取货隙间挑最快且达标的一把；
     *   若仅有低级工具（如木镐遇铁矿/钻石矿）或完全缺工具，返回对应失败结果，绝不把珍贵矿石挖废！
     * - 可选工具（斧、锹、锄）：优先切对口最快工具，缺则自动切空手继续挖；
     * - 柔软方块：自动切空手。
     */
    public static ToolPrepResult prepareToolForBlock(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        StationTaskOrder order,
        BlockState state
    ) {
        UUID opId = resolveOperatorId(maid, order);
        ToolRequirement req = resolveToolRequirement(state, station.isShearFoliage());
        if (req.kind() == null) {
            switchToBareHand(maid, station);
            return ToolPrepResult.READY;
        }
        boolean needHarvestTier = req.required() && state.requiresCorrectToolForDrops();
        if (ensureUsableToolForBlock(level, station, maid, order.ioTag(), req.kind(), state, needHarvestTier, opId)) {
            return ToolPrepResult.READY;
        }
        if (req.required()) {
            // 区分“完全没有该类工具”与“有该类工具但挖掘等级不足（如木镐挖铁矿/石镐挖钻石矿）”
            if (needHarvestTier && hasAnyToolOfKind(level, station, maid, order.ioTag(), req.kind(), opId)) {
                return ToolPrepResult.lowTier(req.kind());
            }
            return ToolPrepResult.missing(req.kind());
        }
        switchToBareHand(maid, station);
        return ToolPrepResult.READY;
    }

    /**
     * 判断当前主手工具是否满足产出该方块掉落物的完整条件（严格遵循原版工具类型 + 挖掘等级 Tier 规则）。
     */
    public static boolean canHarvestDrops(BlockState state, ItemStack tool) {
        if (!state.requiresCorrectToolForDrops()) return true;
        if (tool.isEmpty()) return false;
        return tool.isCorrectToolForDrops(state);
    }

    private static boolean hasAnyToolOfKind(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        ToolKind kind,
        @Nullable UUID operatorId
    ) {
        if (matchesTool(maid.getMainHandItem(), kind)) return true;
        if (countInMaid(maid, s -> matchesTool(s, kind)) > 0) return true;
        return countInToolboxOrWithdrawIO(level, station, ioTag, s -> matchesTool(s, kind), operatorId) > 0;
    }

    public static boolean matchesToolForBlock(ItemStack stack, ToolKind kind, BlockState state, boolean requireHarvestTier) {
        if (stack.isEmpty()) return false;
        if (stack.isDamageableItem() && (stack.getMaxDamage() - stack.getDamageValue()) <= 2) {
            return false;
        }
        boolean matchedKind = matchesToolType(stack, kind);
        // 兜底兼容第三方模组多功能工具（如矿工钻头/万能镐斧）：即使未继承原版子类，只要对该方块具备明显挖掘加速也认可
        if (!matchedKind && kind != ToolKind.SHEARS && stack.getDestroySpeed(state) > 1.5F) {
            matchedKind = true;
        }
        if (!matchedKind) return false;
        if (requireHarvestTier && state.requiresCorrectToolForDrops() && !stack.isCorrectToolForDrops(state)) {
            return false;
        }
        return true;
    }

    /**
     * 确保女仆主手装备一把能挖掘目标方块的可用工具（支持按挖掘等级过滤、从背包/隙间挑最优工具，缺失时自动合成）：
     */
    public static boolean ensureUsableToolForBlock(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        ToolKind kind,
        BlockState state,
        boolean requireHarvestTier
    ) {
        return ensureUsableToolForBlock(level, station, maid, ioTag, kind, state, requireHarvestTier, resolveOperatorId(maid, null));
    }

    public static boolean ensureUsableToolForBlock(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        ToolKind kind,
        BlockState state,
        boolean requireHarvestTier,
        @Nullable UUID operatorId
    ) {
        UUID effOp = resolveOperatorId(maid, null);
        if (operatorId != null) effOp = operatorId;
        ItemStack main = maid.getMainHandItem();
        if (matchesToolForBlock(main, kind, state, requireHarvestTier)) return true;

        // 1. 从女仆背包挑最合适的一把（达标且综合挖掘速度最快）
        IItemHandler bp = maid.getAvailableBackpackInv();
        int bestSlot = -1;
        float bestSpeed = -1.0F;
        for (int i = 0; i < bp.getSlots(); i++) {
            ItemStack cand = bp.getStackInSlot(i);
            if (!matchesToolForBlock(cand, kind, state, requireHarvestTier)) continue;
            float spd = computeEffectiveSpeed(level, state, cand);
            if (spd > bestSpeed) {
                bestSpeed = spd;
                bestSlot = i;
            }
        }
        if (bestSlot >= 0) {
            ItemStack pulled = bp.extractItem(bestSlot, 1, false);
            if (!pulled.isEmpty()) {
                swapIntoMainHand(level, maid, station, pulled);
                return true;
            }
        }

        // 2. 优先从休息站「工具箱」隙间换领，其次回退取货隙间/工作区公用仓/创造工作箱
        ItemStack fromChest = pullFromToolboxOrWithdrawIO(
            level, station, ioTag, s -> matchesToolForBlock(s, kind, state, requireHarvestTier), 1, effOp
        );
        if (!fromChest.isEmpty()) {
            swapIntoMainHand(level, maid, station, fromChest);
            return true;
        }

        // 3. 仓库无可用工具时，优先在工作区按材质优先级自行合成达标工具并装备到主手
        return CraftingBridgeService.tryAutoCraftTool(level, station, maid, ioTag, kind, state, requireHarvestTier, effOp);
    }

    /**
     * 确保女仆主手装备一把可用的指定类型工具（背包 → 工具箱/仓库 → 工作区自动合成）：
     */
    public static boolean ensureUsableTool(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, String ioTag, ToolKind kind) {
        return ensureUsableTool(level, station, maid, ioTag, kind, resolveOperatorId(maid, null));
    }

    public static boolean ensureUsableTool(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        ToolKind kind,
        @Nullable UUID operatorId
    ) {
        UUID effOp = operatorId != null ? operatorId : resolveOperatorId(maid, null);
        ItemStack main = maid.getMainHandItem();
        if (matchesTool(main, kind)) return true;

        // 1. 从女仆背包找可用工具
        IItemHandler bp = maid.getAvailableBackpackInv();
        int foundSlot = -1;
        for (int i = 0; i < bp.getSlots(); i++) {
            if (matchesTool(bp.getStackInSlot(i), kind)) {
                foundSlot = i;
                break;
            }
        }
        if (foundSlot >= 0) {
            ItemStack pulled = bp.extractItem(foundSlot, 1, false);
            if (!pulled.isEmpty()) {
                swapIntoMainHand(level, maid, station, pulled);
                return true;
            }
        }

        // 2. 优先从休息站「工具箱」隙间换领，其次回退取货隙间/工作区公用仓/创造工作箱
        ItemStack fromChest = pullFromToolboxOrWithdrawIO(level, station, ioTag, s -> matchesTool(s, kind), 1, effOp);
        if (!fromChest.isEmpty()) {
            swapIntoMainHand(level, maid, station, fromChest);
            return true;
        }

        // 3. 仓库无可用工具时，优先在工作区自行合成并装备到主手
        return CraftingBridgeService.tryAutoCraftTool(level, station, maid, ioTag, kind, null, false, effOp);
    }

    /**
     * 将女仆主手清空为“空手”（把原主手工具安全收回背包非锁定槽；背包满时才留原地，确保不会拿错误工具乱挖）。
     */
    public static void switchToBareHand(EntityMaid maid) {
        switchToBareHand(maid, null);
    }

    public static void switchToBareHand(EntityMaid maid, @Nullable MaidRestStationBlockEntity station) {
        ItemStack main = maid.getMainHandItem();
        if (main.isEmpty()) return;
        // 工具收回背包时跳过受保护槽位（含 0 号食物专槽）；按实际剩余写回主手，杜绝部分入包刷整组物品
        ServerLevel sl = maid.level() instanceof ServerLevel serverLevel ? serverLevel : null;
        ItemStack rem = insertIntoMaidBackpackRespectingProtection(sl, station, maid, main.copy());
        maid.setItemInHand(InteractionHand.MAIN_HAND, rem.isEmpty() ? ItemStack.EMPTY : rem);
    }

    public static boolean ensureItemInMainHand(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, String ioTag, Predicate<ItemStack> matcher) {
        return ensureItemInMainHand(level, station, maid, ioTag, matcher, null, resolveOperatorId(maid, null));
    }

    public static boolean ensureItemInMainHand(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        Predicate<ItemStack> matcher,
        @Nullable ItemStack craftTemplate,
        @Nullable UUID operatorId
    ) {
        UUID effOp = operatorId != null ? operatorId : resolveOperatorId(maid, null);
        ItemStack main = maid.getMainHandItem();
        if (!main.isEmpty() && matcher.test(main)) return true;

        IItemHandler bp = maid.getAvailableBackpackInv();
        for (int i = 0; i < bp.getSlots(); i++) {
            ItemStack st = bp.getStackInSlot(i);
            if (!st.isEmpty() && matcher.test(st)) {
                ItemStack pulled = bp.extractItem(i, st.getCount(), false);
                if (!pulled.isEmpty()) {
                    swapIntoMainHand(level, maid, station, pulled);
                    return true;
                }
            }
        }

        ItemStack fromChest = pullFromToolboxOrWithdrawIO(level, station, ioTag, matcher, 16, effOp);
        if (!fromChest.isEmpty()) {
            swapIntoMainHand(level, maid, station, fromChest);
            return true;
        }

        if (craftTemplate != null && !craftTemplate.isEmpty()) {
            CraftingBridgeService.CraftResult crafted = CraftingBridgeService.tryAutoSupplyMissing(
                level, station, maid, craftTemplate.copyWithCount(1), 16, ioTag, effOp
            );
            if (crafted.producedNow()) {
                for (int i = 0; i < bp.getSlots(); i++) {
                    ItemStack st = bp.getStackInSlot(i);
                    if (!st.isEmpty() && matcher.test(st)) {
                        ItemStack pulled = bp.extractItem(i, st.getCount(), false);
                        if (!pulled.isEmpty()) {
                            swapIntoMainHand(level, maid, station, pulled);
                            return true;
                        }
                    }
                }
                ItemStack fromStorage = pullFromToolboxOrWithdrawIO(level, station, ioTag, matcher, 16, effOp);
                if (!fromStorage.isEmpty()) {
                    swapIntoMainHand(level, maid, station, fromStorage);
                    return true;
                }
            }
        }
        return false;
    }

    public static void swapIntoMainHand(ServerLevel level, EntityMaid maid, ItemStack newMain) {
        swapIntoMainHand(level, maid, null, newMain);
    }

    public static void swapIntoMainHand(ServerLevel level, EntityMaid maid, @Nullable MaidRestStationBlockEntity station, ItemStack newMain) {
        ItemStack oldMain = maid.getMainHandItem().copy();
        maid.setItemInHand(InteractionHand.MAIN_HAND, newMain);
        if (!oldMain.isEmpty()) {
            ItemStack rem = insertIntoMaidBackpackRespectingProtection(level, station, maid, oldMain);
            if (!rem.isEmpty()) {
                level.addFreshEntity(new ItemEntity(level, maid.getX(), maid.getY() + 0.5, maid.getZ(), rem));
            }
        }
    }

    /**
     * 判断物品是否携带非空容器内容（潜影盒/收纳袋/容器方块实体数据），防止被当作普通建材消耗或洗白。
     */
    public static boolean hasNonEmptyContainerContents(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        var container = stack.get(DataComponents.CONTAINER);
        if (container != null && container.nonEmptyStream().findAny().isPresent()) {
            return true;
        }
        var bundle = stack.get(DataComponents.BUNDLE_CONTENTS);
        if (bundle != null && !bundle.isEmpty()) {
            return true;
        }
        var beData = stack.get(DataComponents.BLOCK_ENTITY_DATA);
        if (beData != null && !beData.isEmpty()) {
            return true;
        }
        return false;
    }

    /**
     * 消耗 1 件匹配材料（先从背包/副手/主手扣，没有则自动从休息站取货隙间拉一小批补进背包再扣）。
     */
    public static boolean consumeOneMaterial(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, String ioTag, Predicate<ItemStack> matcher) {
        return !extractOneMaterial(level, station, maid, ioTag, matcher).isEmpty();
    }

    /**
     * 抽取 1 件真实匹配材料并返回实际扣出的物品栈（保留完整组件，便于放置失败时精确原样退回）。
     */
    public static ItemStack extractOneMaterial(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, String ioTag, Predicate<ItemStack> matcher) {
        return extractOneMaterial(level, station, maid, ioTag, matcher, null, resolveOperatorId(maid, null));
    }

    public static ItemStack extractOneMaterial(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        Predicate<ItemStack> matcher,
        @Nullable ItemStack craftTemplate,
        @Nullable UUID operatorId
    ) {
        UUID effOp = operatorId != null ? operatorId : resolveOperatorId(maid, null);
        ItemStack fromMaid = extractOneFromMaid(maid, matcher);
        if (!fromMaid.isEmpty()) return fromMaid;

        ItemStack pulled = pullFromStationWithdrawIO(level, station, ioTag, matcher, 16, effOp);
        if (pulled.isEmpty() && craftTemplate != null && !craftTemplate.isEmpty()) {
            CraftingBridgeService.CraftResult crafted = CraftingBridgeService.tryAutoSupplyMissing(
                level, station, maid, craftTemplate.copyWithCount(1), 16, ioTag, effOp
            );
            if (crafted.producedNow()) {
                fromMaid = extractOneFromMaid(maid, matcher);
                if (!fromMaid.isEmpty()) return fromMaid;
                pulled = pullFromStationWithdrawIO(level, station, ioTag, matcher, 16, effOp);
            }
        }
        if (pulled.isEmpty()) return ItemStack.EMPTY;

        ItemStack single = pulled.split(1);
        if (!pulled.isEmpty()) {
            ItemStack rem = insertIntoMaidBackpackRespectingProtection(level, station, maid, pulled);
            if (!rem.isEmpty()) {
                rem = putBackToStationWithdrawIO(level, station, ioTag, rem, effOp);
            }
            if (!rem.isEmpty()) {
                level.addFreshEntity(new ItemEntity(level, maid.getX(), maid.getY() + 0.4, maid.getZ(), rem));
            }
        }
        return single;
    }

    public static boolean consumeOneFromMaid(EntityMaid maid, Predicate<ItemStack> matcher) {
        return !extractOneFromMaid(maid, matcher).isEmpty();
    }

    public static ItemStack extractOneFromMaid(EntityMaid maid, Predicate<ItemStack> matcher) {
        IItemHandler bp = maid.getAvailableBackpackInv();
        for (int i = 0; i < bp.getSlots(); i++) {
            ItemStack st = bp.getStackInSlot(i);
            if (!st.isEmpty() && matcher.test(st)) {
                ItemStack ex = bp.extractItem(i, 1, false);
                if (!ex.isEmpty()) return ex;
            }
        }
        ItemStack main = maid.getMainHandItem();
        if (!main.isEmpty() && matcher.test(main)) {
            return main.split(1);
        }
        ItemStack off = maid.getOffhandItem();
        if (!off.isEmpty() && matcher.test(off)) {
            return off.split(1);
        }
        return ItemStack.EMPTY;
    }

    public static int countInMaid(EntityMaid maid, Predicate<ItemStack> matcher) {
        int total = 0;
        IItemHandler bp = maid.getAvailableBackpackInv();
        for (int i = 0; i < bp.getSlots(); i++) {
            ItemStack st = bp.getStackInSlot(i);
            if (!st.isEmpty() && matcher.test(st)) total += st.getCount();
        }
        if (!maid.getMainHandItem().isEmpty() && matcher.test(maid.getMainHandItem())) total += maid.getMainHandItem().getCount();
        if (!maid.getOffhandItem().isEmpty() && matcher.test(maid.getOffhandItem())) total += maid.getOffhandItem().getCount();
        return total;
    }

    public static int countInStationWithdrawIO(ServerLevel level, MaidRestStationBlockEntity station, String ioTag, Predicate<ItemStack> matcher) {
        return countInStationWithdrawIO(level, station, ioTag, matcher, null);
    }

    public static int countInStationWithdrawIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        String ioTag,
        Predicate<ItemStack> matcher,
        @Nullable UUID operatorId
    ) {
        return WirelessIORouter.countInStationWithdrawStorage(level, station, ioTag, matcher, operatorId);
    }

    /**
     * 工具与桶类优先盘点：未指定专用标签时先查「工具箱」标准世界容器（严格应用工具箱白名单准入），再叠加无标签通用隙间/工作区公用仓；
     * 指定显式标签（含标准/自定义/玩家背包）时不做工具箱优先，仅精确走该标签路径。
     */
    public static int countInToolboxOrWithdrawIO(ServerLevel level, MaidRestStationBlockEntity station, String ioTag, Predicate<ItemStack> matcher) {
        return countInToolboxOrWithdrawIO(level, station, ioTag, matcher, null);
    }

    public static int countInToolboxOrWithdrawIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        String ioTag,
        Predicate<ItemStack> matcher,
        @Nullable UUID operatorId
    ) {
        int total = 0;
        if (ioTag == null || ioTag.isBlank()) {
            total += WirelessIORouter.countInStationWithdrawStorage(
                level, station, WirelessIORouter.STANDARD_TAG_TOOLBOX,
                s -> WirelessIORouter.isToolboxItem(s) && matcher.test(s),
                operatorId
            );
            if (total >= WirelessIORouter.CREATIVE_VIRTUAL_STOCK) {
                return WirelessIORouter.CREATIVE_VIRTUAL_STOCK;
            }
        }
        int rest = WirelessIORouter.countInStationWithdrawStorage(level, station, ioTag, matcher, operatorId);
        if (rest >= WirelessIORouter.CREATIVE_VIRTUAL_STOCK) {
            return WirelessIORouter.CREATIVE_VIRTUAL_STOCK;
        }
        return total + rest;
    }

    /**
     * 工具与桶类优先拉取：未指定专用标签时先从「工具箱」标准世界容器取出（严格应用工具箱白名单准入），没有再回退无标签通用隙间/工作区公用仓；
     * 指定显式标签（含标准/自定义/玩家背包）时不做工具箱优先，仅精确走该标签路径。
     */
    public static ItemStack pullFromToolboxOrWithdrawIO(ServerLevel level, MaidRestStationBlockEntity station, String ioTag, Predicate<ItemStack> matcher, int maxCount) {
        return pullFromToolboxOrWithdrawIO(level, station, ioTag, matcher, maxCount, null);
    }

    public static ItemStack pullFromToolboxOrWithdrawIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        String ioTag,
        Predicate<ItemStack> matcher,
        int maxCount,
        @Nullable UUID operatorId
    ) {
        if (ioTag == null || ioTag.isBlank()) {
            ItemStack fromToolbox = WirelessIORouter.pullFromStationWithdrawStorage(
                level, station, WirelessIORouter.STANDARD_TAG_TOOLBOX,
                s -> WirelessIORouter.isToolboxItem(s) && matcher.test(s),
                maxCount, null, false, operatorId
            );
            if (!fromToolbox.isEmpty()) {
                return fromToolbox;
            }
        }
        return pullFromStationWithdrawIO(level, station, ioTag, matcher, maxCount, null, false, operatorId);
    }

    public static ItemStack pullFromStationWithdrawIO(ServerLevel level, MaidRestStationBlockEntity station, String ioTag, Predicate<ItemStack> matcher, int maxCount) {
        return pullFromStationWithdrawIO(level, station, ioTag, matcher, maxCount, null, false, null);
    }

    public static ItemStack pullFromStationWithdrawIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        String ioTag,
        Predicate<ItemStack> matcher,
        int maxCount,
        @Nullable UUID operatorId
    ) {
        return pullFromStationWithdrawIO(level, station, ioTag, matcher, maxCount, null, false, operatorId);
    }

    public static ItemStack pullFromStationWithdrawIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        String ioTag,
        Predicate<ItemStack> matcher,
        int maxCount,
        @org.jetbrains.annotations.Nullable String sourceComputerKey,
        boolean suppressReceipt
    ) {
        return pullFromStationWithdrawIO(level, station, ioTag, matcher, maxCount, sourceComputerKey, suppressReceipt, null);
    }

    public static ItemStack pullFromStationWithdrawIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        String ioTag,
        Predicate<ItemStack> matcher,
        int maxCount,
        @org.jetbrains.annotations.Nullable String sourceComputerKey,
        boolean suppressReceipt,
        @Nullable UUID operatorId
    ) {
        return WirelessIORouter.pullFromStationWithdrawStorage(
            level, station, ioTag, matcher, maxCount, sourceComputerKey, suppressReceipt, operatorId
        );
    }

    /**
     * 安全将装不下的余量退回取货隙间绑定的原容器、精妙背包或工作区自由公用仓，防止多趟装货过程中丢失物品。
     */
    public static ItemStack putBackToStationWithdrawIO(ServerLevel level, MaidRestStationBlockEntity station, String ioTag, ItemStack leftover) {
        return putBackToStationWithdrawIO(level, station, ioTag, leftover, null);
    }

    public static ItemStack putBackToStationWithdrawIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        String ioTag,
        ItemStack leftover,
        @Nullable UUID operatorId
    ) {
        return WirelessIORouter.putBackToStationWithdrawStorage(level, station, ioTag, leftover, operatorId);
    }

    /**
     * 统一防吞物安全退料：先尝试放入女仆背包 → 余量退回休息站仓库隙间 → 满箱时安全掉落在女仆脚下，绝不凭空消失。
     */
    public static void refundItemSafely(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        ItemStack stack
    ) {
        if (stack == null || stack.isEmpty()) return;
        ItemStack rem = insertIntoMaidBackpackRespectingProtection(level, station, maid, stack.copy());
        if (!rem.isEmpty()) {
            rem = putBackToStationWithdrawIO(level, station, ioTag, rem, resolveOperatorId(maid, null));
            if (!rem.isEmpty()) {
                BiocomputerMaidBridge.LOGGER.warn(
                    "refundItemSafely fallback drop: item={} count={} pos=({}, {}, {})",
                    rem.getItem(),
                    rem.getCount(),
                    String.format(java.util.Locale.ROOT, "%.2f", maid.getX()),
                    String.format(java.util.Locale.ROOT, "%.2f", maid.getY() + 0.35),
                    String.format(java.util.Locale.ROOT, "%.2f", maid.getZ())
                );
                net.minecraft.world.Containers.dropItemStack(level, maid.getX(), maid.getY() + 0.35, maid.getZ(), rem);
            }
        }
    }

    /**
     * 为保护/权限模组兼容事件构造隔离的 {@link FakePlayer} 身份（携带真实玩家 {@code GameProfile} 以保留领地/团队 UUID 判定）。
     * 该事件仅用于保护/权限模组兼容，绝不可把真实 {@link ServerPlayer} 暴露给会执行玩家动作的监听器（如 FTB Ultimine）。
     */
    public static FakePlayer createSyntheticEventActor(ServerLevel level, ServerPlayer actor) {
        return createSyntheticEventActor(level, null, actor);
    }

    /**
     * 同 {@link #createSyntheticEventActor(ServerLevel, ServerPlayer)}，并同步女仆当前坐标到 {@link FakePlayer}。
     */
    public static FakePlayer createSyntheticEventActor(ServerLevel level, @Nullable EntityMaid maid, ServerPlayer actor) {
        FakePlayer eventActor = FakePlayerFactory.get(level, actor.getGameProfile());
        if (maid != null) {
            eventActor.setPos(maid.getX(), maid.getY(), maid.getZ());
        }
        return eventActor;
    }

    /**
     * 校验当前自动化女仆是否有权破坏目标方块（要求操作者或主人在线，且通过 mayInteract 与 BlockEvent.BreakEvent）。
     * 注意：事件仅用于保护/权限模组兼容，必须通过 {@link FakePlayer} 隔离身份，绝不可把真实 {@link ServerPlayer}
     * 暴露给会执行玩家动作的监听器（如 FTB Ultimine）。
     */
    public static boolean canBreakBlockWithActor(ServerLevel level, EntityMaid maid, BlockPos pos, BlockState state) {
        if (!level.isLoaded(pos) || state.isAir() || state.getDestroySpeed(level, pos) < 0.0F) return false;
        ServerPlayer actor = resolveOnlineOrderActor(level, maid);
        if (actor == null) return false;
        if (!level.mayInteract(actor, pos)) return false;
        FakePlayer eventActor = createSyntheticEventActor(level, maid, actor);
        BlockEvent.BreakEvent breakEvt = new BlockEvent.BreakEvent(level, pos, state, eventActor);
        NeoForge.EVENT_BUS.post(breakEvt);
        return !breakEvt.isCanceled();
    }

    /**
     * 破坏方块并自动将掉落物直收进女仆背包：
     * - 严格遵循挖掘等级与工具类型（canHarvestDrops）；
     * - 原生走 Block.getDrops 享受时运（Fortune）、精准采集（Silk Touch）、剪刀及全部 NeoForge GLM 战利品修改器；
     * - 额外兼容第三方模组的自动熔炼（Auto-Smelt / Smelting / Molten）类附魔；
     * - 正常扣减耐久（原生享受耐久 Unbreaking 附魔减耗）。
     */
    public static boolean breakBlockAndCollect(ServerLevel level, EntityMaid maid, BlockPos pos) {
        return breakBlockAndCollect(level, maid, pos, false);
    }

    /**
     * 同上，支持将背包放不下的溢出掉落物直接生成在女仆脚边（供采矿连锁采集使用，防止掉落进深矿坑卡住女仆）。
     * 内置三层安全护栏：
     * 1. 不可破坏方块（destroySpeed < 0）底层兜底拦截；
     * 2. 要求下发操作者或女仆主人在线，并校验 ServerLevel.mayInteract 与 NeoForge BlockEvent.BreakEvent（兼容主流领地保护模组）；
     * 3. 仅当 removeBlock 成功时才产出掉落与扣除工具耐久。
     */
    public static boolean breakBlockAndCollect(ServerLevel level, EntityMaid maid, BlockPos pos, boolean overflowAtMaid) {
        if (!level.isLoaded(pos)) return false;
        BlockState state = level.getBlockState(pos);
        if (!canBreakBlockWithActor(level, maid, pos, state)) return false;

        ItemStack tool = maid.getMainHandItem();
        BlockEntity be = level.getBlockEntity(pos);
        // 严格遵循原版掉落前置：需要正确工具及足够挖掘等级才产出掉落物
        List<ItemStack> drops = canHarvestDrops(state, tool)
            ? Block.getDrops(state, level, pos, be, maid, tool)
            : List.of();
        if (!drops.isEmpty() && hasAutoSmeltEnchantment(level, tool)) {
            drops = applyAutoSmelt(level, pos, drops);
        }

        level.levelEvent(2001, pos, Block.getId(state));
        if (!level.removeBlock(pos, false)) return false;
        maid.swing(InteractionHand.MAIN_HAND);

        MaidRestStationBlockEntity boundStation = resolveBoundStation(level, maid);
        double dropX = overflowAtMaid ? maid.getX() : (pos.getX() + 0.5);
        double dropY = overflowAtMaid ? (maid.getY() + 0.35) : (pos.getY() + 0.5);
        double dropZ = overflowAtMaid ? maid.getZ() : (pos.getZ() + 0.5);
        for (ItemStack drop : drops) {
            if (drop.isEmpty()) continue;
            ItemStack rem = insertIntoMaidBackpackRespectingProtection(level, boundStation, maid, drop.copy());
            if (!rem.isEmpty()) {
                level.addFreshEntity(new ItemEntity(level, dropX, dropY, dropZ, rem));
            }
        }

        if (!tool.isEmpty() && tool.isDamageableItem()) {
            boolean shouldDamage = state.getDestroySpeed(level, pos) > 0.0F || isShearableFoliage(state);
            if (shouldDamage) {
                tool.hurtAndBreak(1, maid, EquipmentSlot.MAINHAND);
            }
        }
        return true;
    }

    /**
     * 解析当前执行订单对应的在线操作者玩家（优先订单 operatorUuid，其次女仆主人），用于领地与交互权限校验。
     */
    @Nullable
    public static net.minecraft.server.level.ServerPlayer resolveOnlineOrderActor(ServerLevel level, EntityMaid maid) {
        if (level.getServer() == null) return null;
        if (com.lingsan1225.maiddispatch.maid.MaidBridgeExtension.TERMINAL_DATA_KEY != null) {
            com.lingsan1225.maiddispatch.data.MaidTerminalData td = maid.getOrCreateData(
                com.lingsan1225.maiddispatch.maid.MaidBridgeExtension.TERMINAL_DATA_KEY,
                new com.lingsan1225.maiddispatch.data.MaidTerminalData()
            );
            StationTaskOrder ord = td.getActiveOrder();
            if (ord != null && ord.operatorId() != null) {
                net.minecraft.server.level.ServerPlayer op = level.getServer().getPlayerList().getPlayer(ord.operatorId());
                if (op != null) return op;
            }
        }
        if (maid.getOwner() instanceof net.minecraft.server.level.ServerPlayer ownerSp) {
            return ownerSp;
        }
        return null;
    }

    /**
     * 检测工具是否带有自动熔炼类附魔（兼容各类模组常见命名，精准采集时自动让位避免冲突）。
     */
    private static boolean hasAutoSmeltEnchantment(ServerLevel level, ItemStack tool) {
        if (tool.isEmpty()) return false;
        if (getEnchantmentLevel(level, tool, Enchantments.SILK_TOUCH) > 0) return false;
        ItemEnchantments enchs = tool.getTagEnchantments();
        if (enchs.isEmpty()) return false;
        for (var entry : enchs.entrySet()) {
            if (entry.getIntValue() <= 0) continue;
            Optional<net.minecraft.resources.ResourceKey<Enchantment>> keyOpt = entry.getKey().unwrapKey();
            if (keyOpt.isEmpty()) continue;
            ResourceLocation rl = keyOpt.get().location();
            String path = rl.getPath().toLowerCase(java.util.Locale.ROOT);
            if (path.contains("auto_smelt") || path.contains("autosmelt")
                || path.contains("smelting") || path.contains("smelter")
                || path.contains("fiery_touch") || path.contains("molten")) {
                return true;
            }
        }
        return false;
    }

    private static List<ItemStack> applyAutoSmelt(ServerLevel level, BlockPos pos, List<ItemStack> drops) {
        List<ItemStack> result = new ArrayList<>(drops.size());
        boolean smeltedAny = false;
        for (ItemStack drop : drops) {
            if (drop.isEmpty()) continue;
            Optional<RecipeHolder<SmeltingRecipe>> recipe = level.getRecipeManager()
                .getRecipeFor(RecipeType.SMELTING, new SingleRecipeInput(drop), level);
            if (recipe.isPresent()) {
                ItemStack out = recipe.get().value().getResultItem(level.registryAccess()).copy();
                if (!out.isEmpty()) {
                    out.setCount(out.getCount() * drop.getCount());
                    result.add(out);
                    smeltedAny = true;
                    continue;
                }
            }
            result.add(drop);
        }
        if (smeltedAny) {
            level.sendParticles(
                ParticleTypes.FLAME,
                pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5,
                4, 0.2, 0.2, 0.2, 0.02
            );
        }
        return result;
    }

    public static int getEnchantmentLevel(ServerLevel level, ItemStack stack, net.minecraft.resources.ResourceKey<Enchantment> key) {
        if (stack.isEmpty()) return 0;
        HolderLookup.RegistryLookup<Enchantment> lookup = level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        Optional<Holder.Reference<Enchantment>> holder = lookup.get(key);
        return holder.map(stack::getEnchantmentLevel).orElse(0);
    }

    /**
     * 计算工具对指定方块的真实原版挖掘速度（含工具材质速度 + 效率 Efficiency 附魔 level² + 1）。
     */
    public static float computeEffectiveSpeed(ServerLevel level, BlockState state, ItemStack tool) {
        float baseSpeed = tool.isEmpty() ? 1.0F : Math.max(1.0F, tool.getDestroySpeed(state));
        if (baseSpeed > 1.0F) {
            int eff = getEnchantmentLevel(level, tool, Enchantments.EFFICIENCY);
            if (eff > 0) {
                baseSpeed += (float) (eff * eff + 1);
            }
        }
        return baseSpeed;
    }

    /**
     * 放置方块并播放原生放置音效与轻盈粒子；
     * 要求在线操作者通过 ServerLevel.mayInteract 与 NeoForge BlockEvent.EntityPlaceEvent（兼容领地保护模组，
     * 通过 {@link FakePlayer} 隔离事件身份以避免第三方监听器误将女仆放置当作真实玩家动作），
     * 若无权、被事件取消或 setBlock 返回 false，则自动回滚并返回 false 让调用方退还物品。
     */
    public static boolean placeBlockWithEffects(ServerLevel level, EntityMaid maid, BlockPos pos, BlockState targetState) {
        if (!level.isLoaded(pos)) return false;
        ServerPlayer actor = resolveOnlineOrderActor(level, maid);
        if (actor == null || !level.mayInteract(actor, pos)) {
            return false;
        }
        net.neoforged.neoforge.common.util.BlockSnapshot snapshot =
            net.neoforged.neoforge.common.util.BlockSnapshot.create(level.dimension(), level, pos);
        BlockState placedAgainst = level.getBlockState(pos.below());
        if (!level.setBlock(pos, targetState, Block.UPDATE_ALL)) {
            return false;
        }
        FakePlayer eventActor = createSyntheticEventActor(level, maid, actor);
        BlockEvent.EntityPlaceEvent placeEvt = new BlockEvent.EntityPlaceEvent(snapshot, placedAgainst, eventActor);
        NeoForge.EVENT_BUS.post(placeEvt);
        if (placeEvt.isCanceled()) {
            snapshot.restore(Block.UPDATE_ALL);
            return false;
        }
        maid.swing(InteractionHand.MAIN_HAND);
        SoundType st = targetState.getSoundType(level, pos, maid);
        level.playSound(null, pos, st.getPlaceSound(), SoundSource.BLOCKS, (st.getVolume() + 1.0F) / 2.0F, st.getPitch() * 0.9F);
        level.sendParticles(
            new BlockParticleOption(ParticleTypes.BLOCK, targetState),
            pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5,
            6, 0.25, 0.25, 0.25, 0.05
        );
        return true;
    }

    /**
     * 严格按 Minecraft 原版玩家挖掘时间公式计算单格需要消耗的刻数：
     * ticks = ceil(hardness * (canHarvest ? 30 : 100) / effectiveSpeed)
     * - 瞬挖方块（hardness <= 0.05）：1 tick；
     * - 完整享受工具材质速度（木/石/铁/钻/合金/金）与效率附魔加速（效率 V 可达秒挖）；
     * - 空手/低速工具自然慢于高等级工具，与玩家实际手感一致。
     */
    public static int computeBreakIntervalTicks(ServerLevel level, BlockPos pos, BlockState state, ItemStack tool) {
        float hardness = state.getDestroySpeed(level, pos);
        if (hardness <= 0.05F) return 1;
        float speed = computeEffectiveSpeed(level, state, tool);
        float mult = canHarvestDrops(state, tool) ? 30.0F : 100.0F;
        return Math.max(1, (int) Math.ceil((hardness * mult) / speed));
    }

    public static void notifyPhone(ServerLevel level, MaidRestStationBlockEntity station, StationTaskOrder order, Component message, boolean isError) {
        if (order.notifyPlayerId() != null && order.sourceComputerKey() != null && !order.sourceComputerKey().isBlank()) {
            PhoneWishData.get(level).pushDirectNotification(
                level,
                order.notifyPlayerId(),
                order.sourceComputerKey(),
                StationMessages.stationSender(station.getStationName()),
                message,
                isError
            );
        }
    }
}
