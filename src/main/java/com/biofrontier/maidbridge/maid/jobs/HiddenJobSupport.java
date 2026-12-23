package com.biofrontier.maidbridge.maid.jobs;

import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.biofrontier.maidbridge.compat.sophisticated.SophisticatedCompat;
import com.biofrontier.maidbridge.data.StationTaskOrder;
import com.biofrontier.maidbridge.maid.WirelessIORouter;
import com.biofrontier.maidbridge.phone.PhoneWishData;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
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
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.common.ItemAbilities;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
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

    public enum ToolKind {
        AXE("斧头"),
        PICKAXE("镐子"),
        SHOVEL("铁锹"),
        HOE("锄头"),
        SHEARS("剪刀");

        private final String displayName;

        ToolKind(String displayName) {
            this.displayName = displayName;
        }

        public String displayName() {
            return displayName;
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

        public void clear(@Nullable ServerLevel level, @Nullable EntityMaid maid) {
            if (activePos != null && level != null && maid != null) {
                level.destroyBlockProgress(maid.getId(), activePos, -1);
            }
            activePos = null;
            elapsedTicks = 0;
        }

        public boolean tickBreak(ServerLevel level, EntityMaid maid, BlockPos pos, BlockState state, int totalTicks) {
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
        ToolRequirement req = resolveToolRequirement(state, station.isShearFoliage());
        if (req.kind() == null) {
            switchToBareHand(maid, station);
            return ToolPrepResult.READY;
        }
        boolean needHarvestTier = req.required() && state.requiresCorrectToolForDrops();
        if (ensureUsableToolForBlock(level, station, maid, order.ioTag(), req.kind(), state, needHarvestTier)) {
            return ToolPrepResult.READY;
        }
        if (req.required()) {
            // 区分“完全没有该类工具”与“有该类工具但挖掘等级不足（如木镐挖铁矿/石镐挖钻石矿）”
            if (needHarvestTier && hasAnyToolOfKind(level, station, maid, order.ioTag(), req.kind())) {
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
        ToolKind kind
    ) {
        if (matchesTool(maid.getMainHandItem(), kind)) return true;
        if (countInMaid(maid, s -> matchesTool(s, kind)) > 0) return true;
        return countInStationWithdrawIO(level, station, ioTag, s -> matchesTool(s, kind)) > 0;
    }

    public static boolean matchesToolForBlock(ItemStack stack, ToolKind kind, BlockState state, boolean requireHarvestTier) {
        if (!matchesTool(stack, kind)) return false;
        if (requireHarvestTier && state.requiresCorrectToolForDrops() && !stack.isCorrectToolForDrops(state)) {
            return false;
        }
        return true;
    }

    /**
     * 确保女仆主手装备一把能挖掘目标方块的可用工具（支持按挖掘等级过滤并从背包/隙间挑最优工具）：
     * 1. 主手已满足工具类型与挖掘等级 → 直接沿用，不频繁换手；
     * 2. 从背包挑挖掘速度最快且满足挖掘等级的一把换到主手；
     * 3. 背包也没有 → 从休息站取货隙间换领一把满足条件的工具。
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

        // 2. 从休息站取货隙间绑定的箱子/精妙背包换领一把满足等级条件的工具
        ItemStack fromChest = pullFromStationWithdrawIO(
            level, station, ioTag, s -> matchesToolForBlock(s, kind, state, requireHarvestTier), 1
        );
        if (!fromChest.isEmpty()) {
            swapIntoMainHand(level, maid, station, fromChest);
            return true;
        }
        return false;
    }

    /**
     * 确保女仆主手装备一把可用的指定类型工具：
     * 1. 主手已满足 → 直接通过；
     * 2. 从背包挑一把可用工具换到主手；
     * 3. 背包也没有 → 从休息站取货隙间（精确标签或通用隙间）自动换领一把新工具！
     */
    public static boolean ensureUsableTool(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, String ioTag, ToolKind kind) {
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

        // 2. 从休息站取货隙间绑定的箱子换领一把新工具
        ItemStack fromChest = pullFromStationWithdrawIO(level, station, ioTag, s -> matchesTool(s, kind), 1);
        if (!fromChest.isEmpty()) {
            swapIntoMainHand(level, maid, station, fromChest);
            return true;
        }
        return false;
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
        // 工具收回背包时允许优先回到靠前的工具槽/保护槽，避免后续卸货误收工具
        ItemStack rem = ItemHandlerHelper.insertItemStacked(maid.getAvailableBackpackInv(), main.copy(), false);
        if (rem.isEmpty()) {
            maid.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        }
    }

    public static boolean ensureItemInMainHand(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, String ioTag, Predicate<ItemStack> matcher) {
        ItemStack main = maid.getMainHandItem();
        if (!main.isEmpty() && matcher.test(main)) return true;

        IItemHandler bp = maid.getAvailableBackpackInv();
        for (int i = 0; i < bp.getSlots(); i++) {
            ItemStack st = bp.getStackInSlot(i);
            if (!st.isEmpty() && matcher.test(st)) {
                ItemStack pulled = bp.extractItem(i, st.getCount(), false);
                if (!pulled.isEmpty()) {
                    swapIntoMainHand(level, maid, pulled);
                    return true;
                }
            }
        }

        ItemStack fromChest = pullFromStationWithdrawIO(level, station, ioTag, matcher, 16);
        if (!fromChest.isEmpty()) {
            swapIntoMainHand(level, maid, fromChest);
            return true;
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
            ItemStack rem = ItemHandlerHelper.insertItemStacked(maid.getAvailableBackpackInv(), oldMain, false);
            if (!rem.isEmpty()) {
                level.addFreshEntity(new ItemEntity(level, maid.getX(), maid.getY() + 0.5, maid.getZ(), rem));
            }
        }
    }

    /**
     * 消耗 1 件匹配材料（先从背包/副手/主手扣，没有则自动从休息站取货隙间拉一小批补进背包再扣）。
     */
    public static boolean consumeOneMaterial(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, String ioTag, Predicate<ItemStack> matcher) {
        if (consumeOneFromMaid(maid, matcher)) return true;

        ItemStack pulled = pullFromStationWithdrawIO(level, station, ioTag, matcher, 16);
        if (pulled.isEmpty()) return false;

        pulled.shrink(1);
        if (!pulled.isEmpty()) {
            ItemStack rem = ItemHandlerHelper.insertItemStacked(maid.getAvailableBackpackInv(), pulled, false);
            if (!rem.isEmpty()) {
                level.addFreshEntity(new ItemEntity(level, maid.getX(), maid.getY() + 0.4, maid.getZ(), rem));
            }
        }
        return true;
    }

    public static boolean consumeOneFromMaid(EntityMaid maid, Predicate<ItemStack> matcher) {
        IItemHandler bp = maid.getAvailableBackpackInv();
        for (int i = 0; i < bp.getSlots(); i++) {
            ItemStack st = bp.getStackInSlot(i);
            if (!st.isEmpty() && matcher.test(st)) {
                if (!bp.extractItem(i, 1, false).isEmpty()) return true;
            }
        }
        ItemStack main = maid.getMainHandItem();
        if (!main.isEmpty() && matcher.test(main)) {
            main.shrink(1);
            return true;
        }
        ItemStack off = maid.getOffhandItem();
        if (!off.isEmpty() && matcher.test(off)) {
            off.shrink(1);
            return true;
        }
        return false;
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
        int total = 0;
        List<WirelessIORouter.MatchedIO> ios = WirelessIORouter.resolveWirelessIOs(station, false, ioTag);
        for (WirelessIORouter.MatchedIO io : ios) {
            if (io.isBackpackCourier()) {
                total += SophisticatedCompat.countMatchingInBackpack(level, io.ioStack(), io.backpackBinding(), matcher);
                continue;
            }
            IItemHandler chest = WirelessIORouter.getBlockItemHandler(level, io.chestPos());
            if (chest == null) continue;
            for (int i = 0; i < chest.getSlots(); i++) {
                ItemStack st = chest.getStackInSlot(i);
                if (!st.isEmpty() && matcher.test(st)) total += st.getCount();
            }
        }
        return total;
    }

    public static ItemStack pullFromStationWithdrawIO(ServerLevel level, MaidRestStationBlockEntity station, String ioTag, Predicate<ItemStack> matcher, int maxCount) {
        return pullFromStationWithdrawIO(level, station, ioTag, matcher, maxCount, null, false);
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
        List<WirelessIORouter.MatchedIO> ios = WirelessIORouter.resolveWirelessIOs(station, false, ioTag);
        for (WirelessIORouter.MatchedIO io : ios) {
            if (io.isBackpackCourier()) {
                ItemStack pulled = SophisticatedCompat.pullMatchingFromBackpack(
                    level, station, io.ioStack(), io.backpackBinding(), matcher, maxCount, sourceComputerKey, suppressReceipt
                );
                if (!pulled.isEmpty()) return pulled;
                continue;
            }
            IItemHandler chest = WirelessIORouter.getBlockItemHandler(level, io.chestPos());
            if (chest == null) continue;
            for (int i = 0; i < chest.getSlots(); i++) {
                ItemStack st = chest.getStackInSlot(i);
                if (!st.isEmpty() && matcher.test(st)) {
                    ItemStack extracted = chest.extractItem(i, Math.min(maxCount, st.getCount()), false);
                    if (!extracted.isEmpty()) return extracted;
                }
            }
        }
        return ItemStack.EMPTY;
    }

    /**
     * 安全将装不下的余量退回取货隙间绑定的原容器或精妙背包，防止多趟装货过程中丢失物品。
     */
    public static ItemStack putBackToStationWithdrawIO(ServerLevel level, MaidRestStationBlockEntity station, String ioTag, ItemStack leftover) {
        if (leftover.isEmpty()) return ItemStack.EMPTY;
        ItemStack remaining = leftover.copy();
        List<WirelessIORouter.MatchedIO> ios = WirelessIORouter.resolveWirelessIOs(station, false, ioTag);
        for (WirelessIORouter.MatchedIO io : ios) {
            if (remaining.isEmpty()) break;
            if (io.isBackpackCourier()) {
                remaining = SophisticatedCompat.putBackToBackpack(level, io.backpackBinding(), remaining);
                continue;
            }
            IItemHandler chest = WirelessIORouter.getBlockItemHandler(level, io.chestPos());
            if (chest == null) continue;
            remaining = ItemHandlerHelper.insertItemStacked(chest, remaining, false);
        }
        return remaining;
    }

    /**
     * 破坏方块并自动将掉落物直收进女仆背包：
     * - 严格遵循挖掘等级与工具类型（canHarvestDrops）；
     * - 原生走 Block.getDrops 享受时运（Fortune）、精准采集（Silk Touch）、剪刀及全部 NeoForge GLM 战利品修改器；
     * - 额外兼容第三方模组的自动熔炼（Auto-Smelt / Smelting / Molten）类附魔；
     * - 正常扣减耐久（原生享受耐久 Unbreaking 附魔减耗）。
     */
    public static void breakBlockAndCollect(ServerLevel level, EntityMaid maid, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.isAir()) return;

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
        level.removeBlock(pos, false);
        maid.swing(InteractionHand.MAIN_HAND);

        IItemHandler bp = maid.getAvailableBackpackInv();
        for (ItemStack drop : drops) {
            if (drop.isEmpty()) continue;
            ItemStack rem = ItemHandlerHelper.insertItemStacked(bp, drop.copy(), false);
            if (!rem.isEmpty()) {
                level.addFreshEntity(new ItemEntity(level, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, rem));
            }
        }

        if (!tool.isEmpty() && tool.isDamageableItem()) {
            boolean shouldDamage = state.getDestroySpeed(level, pos) > 0.0F || isShearableFoliage(state);
            if (shouldDamage) {
                tool.hurtAndBreak(1, maid, EquipmentSlot.MAINHAND);
            }
        }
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
     * 放置方块并播放原生放置音效与轻盈粒子。
     */
    public static void placeBlockWithEffects(ServerLevel level, EntityMaid maid, BlockPos pos, BlockState targetState) {
        level.setBlock(pos, targetState, Block.UPDATE_ALL);
        maid.swing(InteractionHand.MAIN_HAND);
        SoundType st = targetState.getSoundType(level, pos, maid);
        level.playSound(null, pos, st.getPlaceSound(), SoundSource.BLOCKS, (st.getVolume() + 1.0F) / 2.0F, st.getPitch() * 0.9F);
        level.sendParticles(
            new BlockParticleOption(ParticleTypes.BLOCK, targetState),
            pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5,
            6, 0.25, 0.25, 0.25, 0.05
        );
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

    public static void notifyPhone(ServerLevel level, MaidRestStationBlockEntity station, StationTaskOrder order, String message) {
        notifyPhone(level, station, order, message, false);
    }

    public static void notifyPhone(ServerLevel level, MaidRestStationBlockEntity station, StationTaskOrder order, String message, boolean isError) {
        if (order.notifyPlayerId() != null && order.sourceComputerKey() != null && !order.sourceComputerKey().isBlank()) {
            PhoneWishData.get(level).pushDirectNotification(
                level,
                order.notifyPlayerId(),
                order.sourceComputerKey(),
                "【" + station.getStationName() + "】",
                message,
                isError
            );
        }
    }
}
