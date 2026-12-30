package com.lingsan1225.maiddispatch.maid;

import com.lingsan1225.maiddispatch.block.CreativeWorkboxBlockEntity;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.compat.create.CreateCompat;
import com.lingsan1225.maiddispatch.compat.sophisticated.SophisticatedCompat;
import com.lingsan1225.maiddispatch.compat.sophisticated.SophisticatedStorageCompat;
import com.lingsan1225.maiddispatch.maid.jobs.HiddenJobSupport;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.item.ItemWirelessIO;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.BucketItem;
import net.minecraft.world.item.FlintAndSteelItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MilkBucketItem;
import net.minecraft.world.item.ShieldItem;
import net.minecraft.world.item.SolidBucketItem;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.CampfireBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity;
import net.minecraft.world.level.block.entity.CrafterBlockEntity;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity;
import net.minecraft.world.level.block.entity.DispenserBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.common.ItemAbilities;
import net.neoforged.neoforge.common.Tags;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

/**
 * 隙间（WirelessIO）与女仆工作区自由公用仓分流路由 & 防误存执行引擎：
 *
 * 1. 兼容式路由优先级（v2.1 Phase 0.5）：
 *    - 指定了非空标签（requestedTag）：仅精确匹配该标签的隙间，绝不降级通用隙间，也绝不访问工作区公用箱；
 *    - 未指定标签的取货：优先无标签通用取货隙间，取不到/未配置时回退工作区自由公用纯存储容器；
 *    - 未指定标签的存货：优先无标签通用存货隙间；若未配置通用存货隙间，则仅堆叠存入工作区中已有同类物品的自由公用箱；
 *    - 带非空标签的隙间容器（含双箱另一半）自动从工作区自由公用池中排除，杜绝误掏专用容器。
 * 2. 防误存底线：
 *    - 仅操作女仆背包与主副手（38 格），绝对不碰女仆专属饰品栏（Bauble）、Curios 栏与护甲栏；
 *    - 严格遵守休息站 38 格红叉禁止卸货矩阵 + 隙间自带槽位配置；
 *    - 叠加休息站 9 格防误存过滤（兼容机械动力过滤器/属性过滤器）与隙间自身 9 格黑白名单。
 */
public final class WirelessIORouter {
    public static final String STANDARD_TAG_ARMORY = StandardIoTag.ARMORY;
    public static final String STANDARD_TAG_TOOLBOX = StandardIoTag.TOOLBOX;
    public static final String STANDARD_TAG_PLAYER_BACKPACK = StandardIoTag.PLAYER_BACKPACK;
    public static final String BLOCK_BINDING_META_KEY = "MaidBridgeBlockBinding";
    /** 创造工作箱安全虚拟库存常量（避免 Integer.MAX_VALUE 相加溢出） */
    public static final int CREATIVE_VIRTUAL_STOCK = 1_000_000;

    /** 创造工作箱优先代表物品表：对工具/耗材/种子/弹药等谓词优先产出高阶实用物品 */
    private static final Item[] CREATIVE_REPRESENTATIVE_ITEMS = {
        Items.NETHERITE_PICKAXE,
        Items.NETHERITE_AXE,
        Items.NETHERITE_SHOVEL,
        Items.NETHERITE_HOE,
        Items.SHEARS,
        Items.FLINT_AND_STEEL,
        Items.WATER_BUCKET,
        Items.LAVA_BUCKET,
        Items.BUCKET,
        Items.TORCH,
        Items.COAL,
        Items.CHARCOAL,
        Items.BLAZE_ROD,
        Items.BONE_MEAL,
        Items.COBBLESTONE,
        Items.DIRT,
        Items.SAND,
        Items.GLASS,
        Items.OAK_LOG,
        Items.OAK_PLANKS,
        Items.STICK,
        Items.IRON_INGOT,
        Items.GOLD_INGOT,
        Items.DIAMOND,
        Items.NETHERITE_INGOT,
        Items.WHEAT_SEEDS,
        Items.CARROT,
        Items.POTATO,
        Items.BEETROOT_SEEDS,
        Items.SCAFFOLDING,
        Items.NETHERITE_SWORD,
        Items.BOW,
        Items.CROSSBOW,
        Items.ARROW,
        Items.FIREWORK_ROCKET,
        Items.SHIELD,
        Items.TOTEM_OF_UNDYING,
        Items.NETHERITE_HELMET,
        Items.NETHERITE_CHESTPLATE,
        Items.NETHERITE_LEGGINGS,
        Items.NETHERITE_BOOTS
    };

    /** P1 #7：短时结果缓存（同一 tick 窗口避免满包/满仓时每刻重复扫描全容器 × 全背包） */
    private record PublicContainersCache(long tick, @Nullable UUID actorUuid, List<BlockPos> containers) {}
    private record DepositableCache(long tick, boolean result) {}
    private static final int MAX_CACHE_ENTRIES = 256;
    private static final java.util.Map<String, PublicContainersCache> PUBLIC_CONTAINERS_CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Map<String, DepositableCache> DEPOSITABLE_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    private WirelessIORouter() {}

    public static void clearRuntimeCaches() {
        PUBLIC_CONTAINERS_CACHE.clear();
        DEPOSITABLE_CACHE.clear();
    }

    /**
     * 在车万女仆隙间自定义数据中写入绑定的容器维度、坐标与绑定者 UUID，防止跨维度同坐标掏空他人容器。
     */
    public static void writeBlockBindingMeta(ItemStack ioStack, ResourceLocation dimensionId, BlockPos pos, UUID binderUuid) {
        if (ioStack == null || ioStack.isEmpty() || dimensionId == null || pos == null) return;
        CompoundTag root = ioStack.getOrDefault(DataComponents.CUSTOM_DATA, CustomData.EMPTY).copyTag();
        CompoundTag sub = new CompoundTag();
        sub.putString("Dimension", dimensionId.toString());
        sub.putLong("Pos", pos.asLong());
        if (binderUuid != null) {
            sub.putUUID("BinderUuid", binderUuid);
        }
        root.put(BLOCK_BINDING_META_KEY, sub);
        ioStack.set(DataComponents.CUSTOM_DATA, CustomData.of(root));
    }

    public static void clearBlockBindingMeta(ItemStack ioStack) {
        if (ioStack == null || ioStack.isEmpty()) return;
        CustomData cd = ioStack.get(DataComponents.CUSTOM_DATA);
        if (cd == null) return;
        CompoundTag root = cd.copyTag();
        if (!root.contains(BLOCK_BINDING_META_KEY)) return;
        root.remove(BLOCK_BINDING_META_KEY);
        if (root.isEmpty()) {
            ioStack.remove(DataComponents.CUSTOM_DATA);
        } else {
            ioStack.set(DataComponents.CUSTOM_DATA, CustomData.of(root));
        }
    }

    @Nullable
    public static ServerPlayer resolveOnlineAccessActor(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable UUID operatorUuid
    ) {
        if (stationLevel.getServer() == null) return null;
        if (operatorUuid != null) {
            return stationLevel.getServer().getPlayerList().getPlayer(operatorUuid);
        }
        UUID owner = station.getOwnerUuid();
        if (owner != null) {
            return stationLevel.getServer().getPlayerList().getPlayer(owner);
        }
        return null;
    }

    /**
     * 严格校验休息站能否通过该隙间读写目标方块容器：
     * 1. 若隙间记录了绑定元数据（Dimension/Pos/BinderUuid），必须与当前休息站维度及绑定坐标完全一致；
     * 2. 必须存在在线授权操作者且通过 stationLevel.mayInteract(actor, targetPos)（双箱连带校验另一半）。
     */
    public static boolean canAccessBoundContainer(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        ItemStack ioStack,
        @Nullable BlockPos targetPos,
        @Nullable UUID operatorUuid
    ) {
        if (targetPos == null || !stationLevel.isLoaded(targetPos)) return false;
        UUID binderUuid = null;
        CustomData cd = ioStack.get(DataComponents.CUSTOM_DATA);
        if (cd != null) {
            CompoundTag root = cd.copyTag();
            if (root.contains(BLOCK_BINDING_META_KEY, CompoundTag.TAG_COMPOUND)) {
                CompoundTag meta = root.getCompound(BLOCK_BINDING_META_KEY);
                long metaPos = meta.getLong("Pos");
                String metaDim = meta.getString("Dimension");
                if (metaPos == targetPos.asLong() && !metaDim.isBlank()) {
                    if (!metaDim.equals(stationLevel.dimension().location().toString())) {
                        return false;
                    }
                    if (meta.hasUUID("BinderUuid")) {
                        binderUuid = meta.getUUID("BinderUuid");
                    }
                }
            }
        }
        UUID effectiveUuid = operatorUuid != null ? operatorUuid : (binderUuid != null && station.canOperatorAccess(binderUuid) ? binderUuid : station.getOwnerUuid());
        ServerPlayer actor = resolveOnlineAccessActor(stationLevel, station, effectiveUuid);
        if (actor == null) return false;
        if (!stationLevel.mayInteract(actor, targetPos)) return false;
        BlockPos half = getConnectedChestHalf(stationLevel, targetPos);
        return half == null || stationLevel.mayInteract(actor, half);
    }

    public record MatchedIO(
        int slotIndex,
        ItemStack ioStack,
        @Nullable BlockPos chestPos,
        boolean maidToChest,
        @Nullable BackpackCourierBinding backpackBinding
    ) {
        public boolean isBackpackCourier() {
            return backpackBinding != null;
        }

        /**
         * 女仆执行该隙间时的目标站位：普通箱子走到箱子旁，精妙背包快递隙间直接回休息站旁就地跨维度收发。
         */
        public BlockPos navigationTarget(BlockPos stationPos) {
            return (isBackpackCourier() || chestPos == null) ? stationPos : chestPos;
        }
    }

    private static String normalizeTag(@Nullable String requestedTag) {
        return StandardIoTag.normalize(requestedTag);
    }

    private static boolean isBlankTag(@Nullable String requestedTag) {
        return normalizeTag(requestedTag).isEmpty();
    }

    /**
     * 判断标签归一后是否为受物品准入白名单约束的标准世界容器标签（仅「工具箱」与「军械库」；「玩家背包」不参与标准物品分类准入）。
     */
    public static boolean isStandardContainerTag(@Nullable String tag) {
        String norm = normalizeTag(tag);
        return STANDARD_TAG_TOOLBOX.equals(norm) || STANDARD_TAG_ARMORY.equals(norm);
    }

    /**
     * 「工具箱」标准标签白名单：
     * 仅放行非战斗工具——镐、斧、锹、锄、剪刀、打火石与桶类（空桶/水桶/熔岩桶/细雪桶/奶桶及模组同类工具/桶）。
     * 火把、垫脚石/圆石、建材、矿石、食物、战利品、杂物一律返回 false。
     */
    public static boolean isToolboxItem(@Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        if (HiddenJobSupport.matchesToolType(stack, HiddenJobSupport.ToolKind.PICKAXE)
            || HiddenJobSupport.matchesToolType(stack, HiddenJobSupport.ToolKind.AXE)
            || HiddenJobSupport.matchesToolType(stack, HiddenJobSupport.ToolKind.SHOVEL)
            || HiddenJobSupport.matchesToolType(stack, HiddenJobSupport.ToolKind.HOE)
            || HiddenJobSupport.matchesToolType(stack, HiddenJobSupport.ToolKind.SHEARS)
            || stack.is(Tags.Items.TOOLS_SHEAR)) {
            return true;
        }
        if (stack.is(Items.FLINT_AND_STEEL)
            || stack.getItem() instanceof FlintAndSteelItem
            || stack.canPerformAction(ItemAbilities.FIRESTARTER_LIGHT)) {
            return true;
        }
        return stack.is(Items.BUCKET)
            || stack.is(Items.WATER_BUCKET)
            || stack.is(Items.LAVA_BUCKET)
            || stack.is(Items.POWDER_SNOW_BUCKET)
            || stack.is(Items.MILK_BUCKET)
            || stack.getItem() instanceof BucketItem
            || stack.getItem() instanceof SolidBucketItem
            || stack.getItem() instanceof MilkBucketItem
            || stack.is(Tags.Items.BUCKETS);
    }

    /**
     * 「军械库」标准标签白名单：
     * 盔甲、盾牌、近战武器（剑/矛等，明确排除斧头——斧头归工具箱）、远程武器（弓/弩/枪械/弹幕法器）与弹药。
     * 与 {@link #isToolboxItem(ItemStack)} 保持互斥，重叠物品优先归工具箱。
     */
    public static boolean isArmoryItem(@Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        if (isToolboxItem(stack)) return false;
        if (stack.getItem() instanceof AxeItem || stack.is(ItemTags.AXES)) return false;

        if (CombatSupportService.isArmorPiece(stack)
            || stack.is(Tags.Items.ARMORS)
            || stack.getItem() instanceof ArmorItem) {
            return true;
        }
        if (stack.is(Tags.Items.TOOLS_SHIELD)
            || stack.getItem() instanceof ShieldItem
            || stack.canPerformAction(ItemAbilities.SHIELD_BLOCK)) {
            return true;
        }
        if (CombatSupportService.isBowWeapon(stack)
            || CombatSupportService.isCrossbowWeapon(stack)
            || CombatSupportService.isGunItem(stack)
            || CombatSupportService.isDanmakuWeapon(stack)
            || CombatSupportService.isMeleeWeapon(stack)) {
            return true;
        }
        if (CombatSupportService.isArrowAmmo(stack) || stack.is(Items.FIREWORK_ROCKET)) {
            return true;
        }
        return !stack.is(Items.SHULKER_SHELL)
            && !stack.is(Items.NAUTILUS_SHELL)
            && CombatSupportService.isGenericGunAmmo(stack);
    }

    /**
     * 返回该物品按标准标签归类应优先进入的世界容器标准标签（{@code 工具箱} / {@code 军械库}），非标准白名单物品返回 null。
     */
    @Nullable
    public static String standardTagOf(@Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) return null;
        if (isToolboxItem(stack)) return STANDARD_TAG_TOOLBOX;
        if (isArmoryItem(stack)) return STANDARD_TAG_ARMORY;
        return null;
    }

    /**
     * 校验某物品是否允许进出带指定槽位标签的世界方块容器：
     * - 槽位标签归一后为「工具箱」或「军械库」时严格执行对应白名单；
     * - 空标签、自定义标签、「玩家背包」一律返回 true（不受标准准入限制）。
     */
    public static boolean passesStandardTagAdmission(@Nullable String slotTag, @Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        String norm = normalizeTag(slotTag);
        if (STANDARD_TAG_TOOLBOX.equals(norm)) {
            return isToolboxItem(stack);
        }
        if (STANDARD_TAG_ARMORY.equals(norm)) {
            return isArmoryItem(stack);
        }
        return true;
    }

    private static boolean passesIoStandardAdmission(MaidRestStationBlockEntity station, MatchedIO io, ItemStack stack) {
        if (io.isBackpackCourier()) return true;
        return passesStandardTagAdmission(station.getIoTag(io.slotIndex()), stack);
    }

    /**
     * 单件物品的有序投递目标方案：先按顺序尝试 {@code ioTargets}，若 {@code allowWorkspacePublicFallback} 为真再回退工作区自由公用箱。
     */
    public record DepositTargetPlan(List<MatchedIO> ioTargets, boolean allowWorkspacePublicFallback) {}

    private record DepositRouteContext(
        String normTag,
        List<MatchedIO> toolboxIos,
        List<MatchedIO> armoryIos,
        List<MatchedIO> directIos,
        boolean allowWorkspacePublicFallback,
        List<PublicStorageTarget> publicTargets
    ) {}

    private static DepositRouteContext buildDepositRouteContext(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable String requestedTag,
        @Nullable UUID operatorId,
        boolean includePlayerBackpacks
    ) {
        String normTag = normalizeTag(requestedTag);
        if (normTag.isEmpty()) {
            List<MatchedIO> toolboxIos = resolveWirelessIOs(station, true, STANDARD_TAG_TOOLBOX, operatorId, false);
            List<MatchedIO> armoryIos = resolveWirelessIOs(station, true, STANDARD_TAG_ARMORY, operatorId, false);
            List<MatchedIO> genericIos = resolveWirelessIOs(station, true, "", operatorId, includePlayerBackpacks);
            List<PublicStorageTarget> publicTargets = collectPublicStorageTargets(level, station, operatorId);
            return new DepositRouteContext(normTag, toolboxIos, armoryIos, genericIos, true, publicTargets);
        }
        if (isStandardContainerTag(normTag)) {
            List<MatchedIO> stdIos = resolveWirelessIOs(station, true, normTag, operatorId, false);
            List<PublicStorageTarget> publicTargets = collectPublicStorageTargets(level, station, operatorId);
            return new DepositRouteContext(normTag, List.of(), List.of(), stdIos, true, publicTargets);
        }
        if (STANDARD_TAG_PLAYER_BACKPACK.equals(normTag)) {
            List<MatchedIO> bpIos = includePlayerBackpacks ? findPlayerBackpackIOs(station, operatorId, normTag) : List.of();
            return new DepositRouteContext(normTag, List.of(), List.of(), bpIos, false, List.of());
        }
        List<MatchedIO> customIos = resolveWirelessIOs(station, true, normTag, operatorId, includePlayerBackpacks);
        return new DepositRouteContext(normTag, List.of(), List.of(), customIos, false, List.of());
    }

    private static DepositTargetPlan resolveDepositTargetsForItem(
        ServerLevel level,
        DepositRouteContext ctx,
        ItemStack stack
    ) {
        if (stack == null || stack.isEmpty()) {
            return new DepositTargetPlan(List.of(), false);
        }
        if (ctx.normTag().isEmpty()) {
            String stdTag = standardTagOf(stack);
            List<MatchedIO> stdIos = STANDARD_TAG_TOOLBOX.equals(stdTag)
                ? ctx.toolboxIos()
                : (STANDARD_TAG_ARMORY.equals(stdTag) ? ctx.armoryIos() : List.of());
            if (stdIos.isEmpty()) {
                return new DepositTargetPlan(ctx.directIos(), true);
            }
            if (ctx.directIos().isEmpty()) {
                return new DepositTargetPlan(stdIos, true);
            }
            List<MatchedIO> merged = new ArrayList<>(stdIos.size() + ctx.directIos().size());
            Set<BlockPos> seen = new HashSet<>();
            for (MatchedIO io : stdIos) {
                merged.add(io);
                if (io.chestPos() != null) {
                    seen.add(io.chestPos().immutable());
                    BlockPos half = getConnectedChestHalf(level, io.chestPos());
                    if (half != null) seen.add(half);
                }
            }
            for (MatchedIO io : ctx.directIos()) {
                if (!io.isBackpackCourier() && io.chestPos() != null && seen.contains(io.chestPos().immutable())) {
                    continue;
                }
                merged.add(io);
            }
            return new DepositTargetPlan(merged, true);
        }
        if (isStandardContainerTag(ctx.normTag())) {
            List<MatchedIO> matched = passesStandardTagAdmission(ctx.normTag(), stack) ? ctx.directIos() : List.of();
            return new DepositTargetPlan(matched, true);
        }
        return new DepositTargetPlan(ctx.directIos(), false);
    }

    /**
     * 解析单件物品在给定 {@code requestedTag} 上下文下的有序存放/退货目标链：
     * - 空标签：命中白名单先走对应标准世界容器（槽位顺序）→ 无标签通用隙间 → 工作区自由公用箱；非白名单跳过全部标准容器；
     * - 显式标准标签（工具箱/军械库）：白名单先走该标准世界容器，满/未配置回退自由公用箱；非白名单跳过标准容器直接进自由公用箱；
     * - 显式自定义标签：仅精确匹配该标签的隙间，无类别限制、不回退；
     * - 玩家背包/背包显示名：仅操作者本人（或无主旧版）精妙背包快递隙间，不参与标准准入、不回退世界箱。
     */
    public static DepositTargetPlan resolveDepositTargetsForItem(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable String requestedTag,
        ItemStack stack,
        @Nullable UUID operatorId
    ) {
        return resolveDepositTargetsForItem(level, station, requestedTag, stack, operatorId, true);
    }

    public static DepositTargetPlan resolveDepositTargetsForItem(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable String requestedTag,
        ItemStack stack,
        @Nullable UUID operatorId,
        boolean includePlayerBackpacks
    ) {
        level = resolveStationLevel(level, station);
        DepositRouteContext ctx = buildDepositRouteContext(level, station, requestedTag, operatorId, includePlayerBackpacks);
        return resolveDepositTargetsForItem(level, ctx, stack);
    }

    /**
     * 跨维度仓储统一解析：无论女仆当前在哪个维度施工，永远定位到老家休息站所在的 ServerLevel 读取隙间箱与工作区公用仓。
     */
    public static ServerLevel resolveStationLevel(ServerLevel fallback, @Nullable MaidRestStationBlockEntity station) {
        if (station != null && station.getLevel() instanceof ServerLevel sl) {
            return sl;
        }
        return fallback;
    }

    // ==================== Phase 0.5 工作区专用标签排除 & 纯存储白名单 ====================

    /**
     * 若给定坐标为已加载的双箱（非 SINGLE 的 ChestBlock），返回其相连另一半的坐标；否则返回 null。
     */
    @Nullable
    public static BlockPos getConnectedChestHalf(ServerLevel level, BlockPos pos) {
        if (pos == null || !level.isLoaded(pos)) return null;
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof ChestBlock && state.hasProperty(ChestBlock.TYPE)) {
            ChestType type = state.getValue(ChestBlock.TYPE);
            if (type != ChestType.SINGLE) {
                Direction connected = ChestBlock.getConnectedDirection(state);
                return pos.relative(connected).immutable();
            }
        }
        return null;
    }

    /**
     * 收集休息站中所有带非空 {@code ioTag} 隙间绑定的容器坐标；
     * 若绑定坐标为双箱（{@link ChestBlock} 且 {@code ChestType != SINGLE}），自动连带将另一半坐标加入排除集合。
     */
    public static Set<BlockPos> collectTaggedExcludedPositions(ServerLevel stationLevel, MaidRestStationBlockEntity station) {
        Set<BlockPos> excluded = new HashSet<>();
        ItemStackHandler ioHandler = station.getWirelessIoSlots();
        for (int i = 0; i < ioHandler.getSlots(); i++) {
            ItemStack stack = ioHandler.getStackInSlot(i);
            if (stack.isEmpty() || !(stack.getItem() instanceof ItemWirelessIO)) continue;
            String slotTag = normalizeTag(station.getIoTag(i));
            if (slotTag.isEmpty()) continue;

            BlockPos bindingPos = ItemWirelessIO.getBindingPos(stack);
            if (bindingPos == null) continue;

            BlockPos immutable = bindingPos.immutable();
            excluded.add(immutable);

            BlockPos otherHalf = getConnectedChestHalf(stationLevel, immutable);
            if (otherHalf != null) {
                excluded.add(otherHalf);
            }
        }
        return excluded;
    }

    /**
     * 纯存储容器白名单判定：
     * 仅放行原版箱子/陷阱箱/木桶/潜影盒、机械动力物品保险库、精妙存储纯存储箱/木桶/潜影盒及同类纯储物箱；
     * 严格排除熔炉/高炉/烟熏炉/酿造台/漏斗/溜槽/机械动力搅拌盆/打包机/合成器/休息站/战利品箱等一切机器或非纯储物方块。
     */
    public static boolean isPureStorageContainer(ServerLevel level, BlockPos pos, @Nullable BlockEntity be) {
        if (pos == null || !level.isLoaded(pos)) return false;
        BlockEntity resolvedBe = be != null ? be : level.getBlockEntity(pos);
        if (resolvedBe == null || resolvedBe.isRemoved()) return false;

        // 0. 创造工作箱直接放行，使 WorkspaceIndex 自动索引并支持隙间直接绑定
        if (resolvedBe instanceof CreativeWorkboxBlockEntity) {
            return true;
        }

        // 1. 强排除机器、物流转运与功能性容器方块
        if (resolvedBe instanceof MaidRestStationBlockEntity
            || resolvedBe instanceof AbstractFurnaceBlockEntity
            || resolvedBe instanceof BrewingStandBlockEntity
            || resolvedBe instanceof HopperBlockEntity
            || resolvedBe instanceof DispenserBlockEntity
            || resolvedBe instanceof CrafterBlockEntity
            || resolvedBe instanceof ChiseledBookShelfBlockEntity
            || resolvedBe instanceof DecoratedPotBlockEntity
            || resolvedBe instanceof JukeboxBlockEntity
            || resolvedBe instanceof CampfireBlockEntity
            || resolvedBe instanceof LecternBlockEntity) {
            return false;
        }

        BlockState state = resolvedBe.getBlockState();
        ResourceLocation blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        String ns = blockId != null ? blockId.getNamespace() : "";
        String path = blockId != null ? blockId.getPath().toLowerCase(Locale.ROOT) : "";

        // 排除战利品箱与能工智人等非玩家公用仓库方块
        if ("lootr".equals(ns) || "create_biotech".equals(ns)) {
            return false;
        }

        // 机械动力命名空间严格仅放行物品保险库，彻底屏蔽搅拌盆/溜槽/打包机/动力合成器/置物台等机器
        if ("create".equals(ns)) {
            if (!"item_vault".equals(path)) {
                return false;
            }
            IItemHandler vaultHandler = getBlockItemHandler(level, pos);
            return vaultHandler != null && vaultHandler.getSlots() > 0;
        }

        boolean whitelisted = (resolvedBe instanceof ChestBlockEntity)
            || (resolvedBe instanceof BarrelBlockEntity)
            || (resolvedBe instanceof ShulkerBoxBlockEntity);

        // 精妙存储（Sophisticated Storage，可选模组软兼容，不引入硬依赖类）
        if (!whitelisted && "sophisticatedstorage".equals(ns)) {
            whitelisted = isSophisticatedStoragePureContainerPath(path);
        }

        // 常见纯存储扩展模组白名单（铁箱子 / 扩展存储）
        if (!whitelisted && ("ironchest".equals(ns) || "expandedstorage".equals(ns))) {
            whitelisted = (path.contains("chest") || path.contains("barrel")) && !path.contains("controller");
        }

        if (!whitelisted) return false;

        IItemHandler handler = getBlockItemHandler(level, pos);
        return handler != null && handler.getSlots() > 0;
    }

    private static boolean isSophisticatedStoragePureContainerPath(String path) {
        if (path.contains("controller")
            || path.contains("storage_io")
            || path.contains("storage_input")
            || path.contains("storage_output")
            || path.contains("storage_link")) {
            return false;
        }
        return path.contains("chest") || path.contains("barrel") || path.contains("shulker_box");
    }

    /**
     * 解析工作区内所有「自由公用纯存储容器」代表坐标：
     * - 自动排除所有带非空标签隙间绑定的容器及其双箱另一半；
     * - 自动去重双箱两半，避免对同一个 54 格大箱子重复遍历；
     * - 逐容器校验在线操作者 mayInteract 权限（双箱连带校验另一半），并带 10 tick 短时结果缓存。
     */
    public static List<BlockPos> resolveFreeWorkspaceStorageContainers(ServerLevel level, MaidRestStationBlockEntity station) {
        return resolveFreeWorkspaceStorageContainers(level, station, null);
    }

    public static List<BlockPos> resolveFreeWorkspaceStorageContainers(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable UUID operatorUuid
    ) {
        level = resolveStationLevel(level, station);
        if (station.getWorkspaceBoxCount() <= 0) return List.of();
        ServerPlayer actor = resolveOnlineAccessActor(level, station, operatorUuid);
        if (actor == null) return List.of();

        long now = level.getGameTime();
        String cacheKey = level.dimension().location() + "@" + station.getBlockPos().asLong() + ":" + actor.getUUID();
        PublicContainersCache hit = PUBLIC_CONTAINERS_CACHE.get(cacheKey);
        if (hit != null && (now - hit.tick()) >= 0 && (now - hit.tick()) < 10L && actor.getUUID().equals(hit.actorUuid())) {
            return hit.containers();
        }

        List<BlockPos> cached = station.getWorkspaceIndex().getPureStorageContainers(level, station.getWorkspaceBoxes(), station.getBlockPos());
        if (cached.isEmpty()) return List.of();

        Set<BlockPos> excluded = collectTaggedExcludedPositions(level, station);
        Set<BlockPos> seen = new HashSet<>();
        List<BlockPos> result = new ArrayList<>();

        for (BlockPos pos : cached) {
            if (excluded.contains(pos) || !seen.add(pos)) continue;
            if (!level.isLoaded(pos) || !level.mayInteract(actor, pos)) continue;
            if (!isPureStorageContainer(level, pos, null)) continue;

            BlockPos otherHalf = getConnectedChestHalf(level, pos);
            if (otherHalf != null) {
                if (excluded.contains(otherHalf) || !level.mayInteract(actor, otherHalf)) continue;
                seen.add(otherHalf);
            }
            result.add(pos);
        }
        List<BlockPos> immutable = List.copyOf(result);
        if (PUBLIC_CONTAINERS_CACHE.size() > MAX_CACHE_ENTRIES) {
            PUBLIC_CONTAINERS_CACHE.clear();
        }
        PUBLIC_CONTAINERS_CACHE.put(cacheKey, new PublicContainersCache(now, actor.getUUID(), immutable));
        return immutable;
    }

    /**
     * 按标签解析匹配的纯世界容器隙间列表（默认排除玩家私人精妙背包，防止自动补料或无操作者路由越权访问他人背包）。
     */
    public static List<MatchedIO> resolveWirelessIOs(MaidRestStationBlockEntity station, boolean wantMaidToChest, @Nullable String requestedTag) {
        return resolveWirelessIOs(station, wantMaidToChest, requestedTag, null, false);
    }

    /**
     * 按标签与操作者归属解析匹配的隙间列表：
     * - 指定了非空标签：仅精确匹配该标签的隙间（绝不降级无标签隙间）；
     * - 未指定标签：返回所有无标签（留空）的通用隙间；
     * - 若 {@code includePlayerBackpacks} 为 true，精妙背包隙间仅在属于 {@code operatorUuid} 本人或无主旧版兼容时才放行，
     *   严禁跨玩家访问他人绑定的精妙背包！
     */
    public static List<MatchedIO> resolveWirelessIOs(
        MaidRestStationBlockEntity station,
        boolean wantMaidToChest,
        @Nullable String requestedTag,
        @Nullable UUID operatorUuid,
        boolean includePlayerBackpacks
    ) {
        String tag = normalizeTag(requestedTag);
        if (STANDARD_TAG_PLAYER_BACKPACK.equals(tag)) {
            return includePlayerBackpacks ? findPlayerBackpackIOs(station, operatorUuid, tag) : List.of();
        }
        boolean standardWorldOnly = isStandardContainerTag(tag);
        List<MatchedIO> matched = new ArrayList<>();
        Set<BlockPos> seenPositions = new HashSet<>();
        Set<UUID> seenBackpacks = new HashSet<>();

        ItemStackHandler ioHandler = station.getWirelessIoSlots();
        for (int i = 0; i < ioHandler.getSlots(); i++) {
            ItemStack stack = ioHandler.getStackInSlot(i);
            if (stack.isEmpty() || !(stack.getItem() instanceof ItemWirelessIO)) continue;

            BackpackCourierBinding bpBinding = SophisticatedCompat.isLoaded() ? BackpackCourierBinding.get(stack) : null;
            BlockPos bindingPos = ItemWirelessIO.getBindingPos(stack);
            if (bpBinding == null && bindingPos == null) continue;

            if (bpBinding != null) {
                if (!includePlayerBackpacks || standardWorldOnly) continue;
                if (bpBinding.ownerUuid() != null
                    && (operatorUuid == null || !operatorUuid.equals(bpBinding.ownerUuid()))) {
                    continue;
                }
            }

            String slotTag = normalizeTag(station.getIoTag(i));
            boolean tagMatches;
            if (tag.isEmpty()) {
                tagMatches = slotTag.isEmpty();
            } else if (bpBinding != null) {
                String displayLabel = resolveBackpackIoDisplayLabel(station, i, bpBinding);
                String normDisplay = normalizeTag(displayLabel);
                String normBackpack = normalizeTag(bpBinding.displayBackpackLabel());
                tagMatches = (!slotTag.isEmpty() && slotTag.equalsIgnoreCase(tag))
                    || normDisplay.equalsIgnoreCase(tag)
                    || normBackpack.equalsIgnoreCase(tag);
            } else {
                tagMatches = slotTag.equalsIgnoreCase(tag);
            }
            if (!tagMatches) continue;

            if (bpBinding != null) {
                if (!seenBackpacks.add(bpBinding.backpackUuid())) continue;
            } else if (bindingPos != null) {
                if (station.getLevel() instanceof ServerLevel stationLevel
                    && !canAccessBoundContainer(stationLevel, station, stack, bindingPos, operatorUuid)) {
                    continue;
                }
                if (!seenPositions.add(bindingPos.immutable())) continue;
            }

            matched.add(new MatchedIO(i, stack, bindingPos, wantMaidToChest, bpBinding));
        }
        return matched;
    }

    @Nullable
    private static UUID resolveMaidOrderOperator(@Nullable EntityMaid maid) {
        if (maid == null) return null;
        if (MaidBridgeExtension.TERMINAL_DATA_KEY != null) {
            com.lingsan1225.maiddispatch.data.MaidTerminalData td = maid.getOrCreateData(
                MaidBridgeExtension.TERMINAL_DATA_KEY,
                new com.lingsan1225.maiddispatch.data.MaidTerminalData()
            );
            if (td.getActiveOrder() != null && td.getActiveOrder().operatorId() != null) {
                return td.getActiveOrder().operatorId();
            }
        }
        return maid.getOwnerUUID();
    }

    /**
     * 查找休息站中绑定了精妙背包的快递隙间（单隙间双向支持「向背包补货」与「从背包卸货」，不限方向开关）：
     * - 优先返回属于 {@code operatorUuid} 本人的背包隙间；若该玩家未绑定本人背包，则兜底返回站内任意精妙背包隙间；
     * - 若指定了非空 {@code targetTag}，按休息站隙间标签（留空时回退背包名称）精准匹配目标背包。
     */
    public static List<MatchedIO> findPlayerBackpackIOs(
        MaidRestStationBlockEntity station,
        boolean wantMaidToChest,
        @Nullable UUID operatorUuid
    ) {
        return findPlayerBackpackIOs(station, operatorUuid, null);
    }

    public static List<MatchedIO> findPlayerBackpackIOs(
        MaidRestStationBlockEntity station,
        @Nullable UUID operatorUuid,
        @Nullable String targetTag
    ) {
        if (!SophisticatedCompat.isLoaded()) return List.of();
        String wantTag = normalizeTag(targetTag);
        List<MatchedIO> owned = new ArrayList<>();
        List<MatchedIO> fallback = new ArrayList<>();
        Set<UUID> ownedSeen = new HashSet<>();
        Set<UUID> fallbackSeen = new HashSet<>();
        ItemStackHandler ioHandler = station.getWirelessIoSlots();
        for (int i = 0; i < ioHandler.getSlots(); i++) {
            ItemStack stack = ioHandler.getStackInSlot(i);
            if (stack.isEmpty() || !(stack.getItem() instanceof ItemWirelessIO)) continue;
            BackpackCourierBinding bpBinding = BackpackCourierBinding.get(stack);
            if (bpBinding == null) continue;

            String displayLabel = resolveBackpackIoDisplayLabel(station, i, bpBinding);
            String slotTag = normalizeTag(station.getIoTag(i));
            if (!wantTag.isEmpty()) {
                String normDisplay = normalizeTag(displayLabel);
                String normBackpack = normalizeTag(bpBinding.displayBackpackLabel());
                boolean match = normDisplay.equalsIgnoreCase(wantTag)
                    || (!slotTag.isEmpty() && slotTag.equalsIgnoreCase(wantTag))
                    || normBackpack.equalsIgnoreCase(wantTag);
                if (!match) continue;
            }

            MatchedIO entry = new MatchedIO(i, stack, ItemWirelessIO.getBindingPos(stack), ItemWirelessIO.isMaidToChest(stack), bpBinding);
            if (operatorUuid != null && operatorUuid.equals(bpBinding.ownerUuid())) {
                if (ownedSeen.add(bpBinding.backpackUuid())) {
                    owned.add(entry);
                }
            } else if (bpBinding.ownerUuid() == null) {
                // 仅允许无主/旧版兼容绑定进入 fallback，严禁把属于其他玩家的背包隙间返回给他人
                if (fallbackSeen.add(bpBinding.backpackUuid())) {
                    fallback.add(entry);
                }
            }
        }
        return !owned.isEmpty() ? owned : fallback;
    }

    /**
     * 解析精妙背包隙间的显示标签：优先使用休息站「隙间」槽右侧填写的标签，留空时回退背包名称。
     */
    public static String resolveBackpackIoDisplayLabel(
        MaidRestStationBlockEntity station,
        int slotIndex,
        BackpackCourierBinding binding
    ) {
        String slotTag = normalizeTag(station.getIoTag(slotIndex));
        String raw = !slotTag.isEmpty() ? slotTag : binding.displayBackpackLabel();
        return com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads.truncateForPacket(raw, 64);
    }

    /**
     * 列出该玩家在当前休息站绑定的所有精妙背包隙间显示标签（按槽位去重，供手机后勤多背包目标切换使用）。
     */
    public static List<String> listPlayerBackpackLabels(
        MaidRestStationBlockEntity station,
        @Nullable UUID operatorUuid
    ) {
        List<MatchedIO> ios = findPlayerBackpackIOs(station, operatorUuid, null);
        if (ios.isEmpty()) return List.of();
        List<String> labels = new ArrayList<>(ios.size());
        for (MatchedIO io : ios) {
            if (io.backpackBinding() == null) continue;
            String label = resolveBackpackIoDisplayLabel(station, io.slotIndex(), io.backpackBinding());
            if (!label.isBlank() && !labels.contains(label)) {
                labels.add(label);
            }
        }
        return labels;
    }

    /**
     * 判断给定方块位置是否为潜影盒容器（兼容原版潜影盒与精妙存储潜影盒，防止不可嵌套物品被尝试塞入潜影盒）。
     */
    public static boolean isShulkerBoxContainer(ServerLevel level, @Nullable BlockPos pos) {
        if (pos == null || !level.isLoaded(pos)) return false;
        BlockEntity be = level.getBlockEntity(pos);
        if (be instanceof ShulkerBoxBlockEntity) return true;
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof net.minecraft.world.level.block.ShulkerBoxBlock) return true;
        ResourceLocation blockId = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        return blockId != null && blockId.getPath().toLowerCase(Locale.ROOT).contains("shulker_box");
    }

    /**
     * 判断物品是否不可嵌套放进容器物品（如原版潜影盒、精妙潜影盒等）。
     */
    public static boolean isItemNonNestable(@Nullable ItemStack stack) {
        return stack != null && !stack.isEmpty() && !stack.getItem().canFitInsideContainerItems();
    }

    private record PublicStorageTarget(BlockPos pos, IItemHandler handler, boolean shulkerBox, boolean creative) {}

    /**
     * 解析匹配的纯世界容器隙间（排除精妙背包快递隙间，避免背包补货/回收时与背包自身互相死循环）。
     */
    public static List<MatchedIO> resolveNonBackpackStorageIOs(
        MaidRestStationBlockEntity station,
        boolean wantMaidToChest,
        @Nullable String requestedTag
    ) {
        return resolveNonBackpackStorageIOs(station, wantMaidToChest, requestedTag, null);
    }

    public static List<MatchedIO> resolveNonBackpackStorageIOs(
        MaidRestStationBlockEntity station,
        boolean wantMaidToChest,
        @Nullable String requestedTag,
        @Nullable UUID operatorUuid
    ) {
        List<MatchedIO> all = resolveWirelessIOs(station, wantMaidToChest, requestedTag, operatorUuid, false);
        if (all.isEmpty()) return List.of();
        List<MatchedIO> filtered = new ArrayList<>(all.size());
        for (MatchedIO io : all) {
            if (!io.isBackpackCourier()) {
                filtered.add(io);
            }
        }
        return filtered;
    }

    /**
     * 解析一次存取任务的女仆导航落点：
     * 优先走匹配的隙间落点；若无标签且未配置通用隙间但工作区存在自由公用存储箱，则在休息站旁直接调度。
     */
    @Nullable
    public static BlockPos resolveRouteNavigationTarget(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        boolean wantMaidToChest,
        @Nullable String requestedTag
    ) {
        return resolveRouteNavigationTarget(level, station, wantMaidToChest, requestedTag, null, false);
    }

    /**
     * 解析一次存取任务的女仆导航落点（P1 #5：支持在有明确操作者/主人时放行其本人精妙背包快递隙间）。
     */
    @Nullable
    public static BlockPos resolveRouteNavigationTarget(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        boolean wantMaidToChest,
        @Nullable String requestedTag,
        @Nullable UUID operatorUuid,
        boolean includePlayerBackpacks
    ) {
        level = resolveStationLevel(level, station);
        String normTag = normalizeTag(requestedTag);
        List<MatchedIO> ios = resolveWirelessIOs(station, wantMaidToChest, normTag, operatorUuid, includePlayerBackpacks);
        if (!ios.isEmpty()) {
            return ios.getFirst().navigationTarget(station.getBlockPos());
        }
        if (wantMaidToChest && normTag.isEmpty()) {
            List<MatchedIO> toolboxIos = resolveWirelessIOs(station, true, STANDARD_TAG_TOOLBOX, operatorUuid, false);
            if (!toolboxIos.isEmpty()) {
                return toolboxIos.getFirst().navigationTarget(station.getBlockPos());
            }
            List<MatchedIO> armoryIos = resolveWirelessIOs(station, true, STANDARD_TAG_ARMORY, operatorUuid, false);
            if (!armoryIos.isEmpty()) {
                return armoryIos.getFirst().navigationTarget(station.getBlockPos());
            }
        }
        boolean allowPublicFallback = normTag.isEmpty() || (wantMaidToChest && isStandardContainerTag(normTag));
        if (allowPublicFallback && !resolveFreeWorkspaceStorageContainers(level, station, operatorUuid).isEmpty()) {
            return station.getBlockPos();
        }
        return null;
    }

    /**
     * 判断女仆当前可用背包（不含主副手）是否已经塞满。
     */
    public static boolean isMaidBackpackFull(EntityMaid maid) {
        IItemHandler backpack = maid.getAvailableBackpackInv();
        for (int i = 0; i < backpack.getSlots(); i++) {
            if (backpack.getStackInSlot(i).isEmpty()) {
                return false;
            }
        }
        return backpack.getSlots() > 0;
    }

    /**
     * 判断女仆背包中是否至少还有 1 格未受休息站红叉保护且未被隙间锁定的空槽。
     */
    public static boolean hasFreeUsableMaidSlot(
        @Nullable MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable List<Boolean> ioSlotConfig
    ) {
        IItemHandler backpack = maid.getAvailableBackpackInv();
        int limit = Math.min(36, backpack.getSlots());
        for (int i = 0; i < limit; i++) {
            if (station != null && station.isSlotProtected(i)) continue;
            if (isIoSlotBlocked(ioSlotConfig, i)) continue;
            if (backpack.getStackInSlot(i).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 计算女仆背包占用格数与总格数，供休息站 GUI 显示。
     */
    public static int[] getBackpackUsage(EntityMaid maid) {
        IItemHandler backpack = maid.getAvailableBackpackInv();
        int total = backpack.getSlots();
        int used = 0;
        for (int i = 0; i < total; i++) {
            if (!backpack.getStackInSlot(i).isEmpty()) used++;
        }
        return new int[]{used, total};
    }

    /**
     * 检查容器内是否已经存在至少一件同类（含组件一致）物品，用于无标签工作区卸货的“仅同类堆叠归档”防污染判定。
     */
    public static boolean containerContainsSameItem(IItemHandler handler, ItemStack candidate) {
        if (handler == null || candidate.isEmpty()) return false;
        for (int i = 0; i < handler.getSlots(); i++) {
            ItemStack existing = handler.getStackInSlot(i);
            if (!existing.isEmpty() && ItemStack.isSameItemSameComponents(existing, candidate)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 两级工作区公用箱可存判定：
     * 1. 优先检查是否存在已有同类物品且可继续堆叠的自由公用箱；
     * 2. 若无同类箱（例如新采集的原木/树苗或公用箱为空），回退检查任一有空位的自由公用箱，
     *    确保任务途中满包或主动卸货时能稳定利用工作区内未绑定隙间的公用箱；
     * 3. 不可嵌套物品（如潜影盒）自动跳过潜影盒容器目标。
     */
    private static boolean canDepositIntoPublicStorage(List<PublicStorageTarget> publicTargets, ItemStack candidate) {
        if (candidate.isEmpty() || publicTargets.isEmpty()) return false;
        boolean nonNestable = isItemNonNestable(candidate);
        ItemStack probe = candidate.copyWithCount(1);
        for (PublicStorageTarget target : publicTargets) {
            if (nonNestable && target.shulkerBox()) continue;
            if (!containerContainsSameItem(target.handler(), candidate)) continue;
            if (ItemHandlerHelper.insertItemStacked(target.handler(), probe, true).isEmpty()) {
                return true;
            }
        }
        for (PublicStorageTarget target : publicTargets) {
            if (nonNestable && target.shulkerBox()) continue;
            if (ItemHandlerHelper.insertItemStacked(target.handler(), probe, true).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static List<PublicStorageTarget> collectPublicStorageTargets(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable UUID operatorUuid
    ) {
        List<BlockPos> chests = resolveFreeWorkspaceStorageContainers(level, station, operatorUuid);
        if (chests.isEmpty()) return List.of();
        List<PublicStorageTarget> normalTargets = new ArrayList<>(chests.size());
        List<PublicStorageTarget> creativeTargets = new ArrayList<>();
        for (BlockPos pos : chests) {
            IItemHandler h = getBlockItemHandler(level, pos);
            if (h != null && h.getSlots() > 0) {
                boolean creative = CreativeWorkboxBlockEntity.isCreativeHandler(h);
                boolean shulker = !creative && isShulkerBoxContainer(level, pos);
                PublicStorageTarget target = new PublicStorageTarget(pos.immutable(), h, shulker, creative);
                if (creative) {
                    creativeTargets.add(target);
                } else {
                    normalTargets.add(target);
                }
            }
        }
        // 普通存货排在前面，创造工作箱排在最后作为兜底，避免优先吞掉本可存入普通箱的战利品
        if (!creativeTargets.isEmpty()) {
            normalTargets.addAll(creativeTargets);
        }
        return normalTargets;
    }

    /**
     * 检查女仆背包（含未保护主副手）里是否存在至少一件符合休息站隙间（或无标签工作区同类公用箱）与防误存规则的可卸货物品。
     * 带按 (station, maid, tag) 的 10 tick 短时结果缓存，防止满包/满仓时每 tick 嵌套扫描拖低 TPS。
     */
    public static boolean hasDepositableItem(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, @Nullable String requestedTag) {
        level = resolveStationLevel(level, station);
        if (CombatSupportService.hasArmoryProtectedState(maid)) {
            return computeHasDepositableItem(level, station, maid, requestedTag);
        }
        long now = level.getGameTime();
        String depKey = level.dimension().location() + "@" + station.getBlockPos().asLong() + "|" + maid.getUUID() + "|" + normalizeTag(requestedTag);
        DepositableCache cached = DEPOSITABLE_CACHE.get(depKey);
        if (cached != null && (now - cached.tick()) >= 0 && (now - cached.tick()) < 10L) {
            return cached.result();
        }
        boolean res = computeHasDepositableItem(level, station, maid, requestedTag);
        if (DEPOSITABLE_CACHE.size() > MAX_CACHE_ENTRIES) {
            DEPOSITABLE_CACHE.clear();
        }
        DEPOSITABLE_CACHE.put(depKey, new DepositableCache(now, res));
        return res;
    }

    private static boolean computeHasDepositableItem(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, @Nullable String requestedTag) {
        UUID operatorId = resolveMaidOrderOperator(maid);
        DepositRouteContext ctx = buildDepositRouteContext(level, station, requestedTag, operatorId, true);
        List<PublicStorageTarget> boundedPublicTargets = ctx.publicTargets().size() > 32
            ? ctx.publicTargets().subList(0, 32)
            : ctx.publicTargets();
        IItemHandler backpack = maid.getAvailableBackpackInv();
        IItemHandler hands = maid.getHandsInvWrapper();

        int bpSlots = Math.min(36, backpack.getSlots());
        for (int slot = 0; slot < bpSlots; slot++) {
            if (station.isSlotProtected(slot)) continue;
            ItemStack st = backpack.getStackInSlot(slot);
            if (CombatSupportService.isArmoryProtectedStack(maid, st)) continue;
            if (canDepositSlotItem(level, station, ctx, boundedPublicTargets, st, slot)) {
                return true;
            }
        }
        for (int h = 0; h < Math.min(2, hands.getSlots()); h++) {
            int idx = 36 + h;
            if (station.isSlotProtected(idx)) continue;
            ItemStack st = hands.getStackInSlot(h);
            if (CombatSupportService.isArmoryProtectedStack(maid, st)) continue;
            if (canDepositSlotItem(level, station, ctx, boundedPublicTargets, st, idx)) {
                return true;
            }
        }
        return false;
    }

    private static boolean canDepositSlotItem(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        DepositRouteContext ctx,
        List<PublicStorageTarget> boundedPublicTargets,
        ItemStack st,
        int matrixIdx
    ) {
        if (st.isEmpty() || !passesStationDepositSafetyFilter(level, station, st)) {
            return false;
        }
        DepositTargetPlan plan = resolveDepositTargetsForItem(level, ctx, st);
        boolean nonNestable = isItemNonNestable(st);
        ItemStack probe = st.copyWithCount(1);

        for (MatchedIO target : plan.ioTargets()) {
            List<Boolean> ioSlotConfig = ItemWirelessIO.getSlotConfig(target.ioStack());
            if (isIoSlotBlocked(ioSlotConfig, matrixIdx)) continue;
            if (!passesIoStandardAdmission(station, target, st)) continue;
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), target.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(target.ioStack());
            if (!passesIoFilter(ioFilter, ioBlacklist, st)) continue;

            if (target.isBackpackCourier()) {
                return true;
            }
            if (nonNestable && isShulkerBoxContainer(level, target.chestPos())) continue;
            IItemHandler chest = getBlockItemHandler(level, target.chestPos());
            if (chest != null && ItemHandlerHelper.insertItemStacked(chest, probe, true).isEmpty()) {
                return true;
            }
        }

        return plan.allowWorkspacePublicFallback()
            && !boundedPublicTargets.isEmpty()
            && canDepositIntoPublicStorage(boundedPublicTargets, st);
    }

    /**
     * 安全获取方块物品栏能力：优先 null（无方向限制），未命中时按六方向兜底，
     * 确保精妙存储箱子/木桶/限类桶、机械动力保险库与各类仅对特定面暴露能力的容器均能正常存取。
     */
    @Nullable
    public static IItemHandler getBlockItemHandler(ServerLevel level, @Nullable BlockPos pos) {
        if (pos == null || !level.isLoaded(pos)) return null;
        IItemHandler direct = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, null);
        if (direct != null) {
            return SophisticatedStorageCompat.wrapItemHandler(level.getBlockEntity(pos), direct);
        }
        for (Direction dir : Direction.values()) {
            IItemHandler sided = level.getCapability(Capabilities.ItemHandler.BLOCK, pos, dir);
            if (sided != null) {
                return SophisticatedStorageCompat.wrapItemHandler(level.getBlockEntity(pos), sided);
            }
        }
        return null;
    }

    /**
     * 执行女仆 -> 箱子 / 精妙背包 / 工作区同类公用箱卸货。
     * 返回实际转移出去的物品总数。
     */
    public static int depositByStationIO(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, @Nullable String requestedTag) {
        return depositByStationIO(level, station, maid, requestedTag, null, null, 0);
    }

    public static int depositByStationIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable String requestedTag,
        @Nullable String sourceComputerKey
    ) {
        return depositByStationIO(level, station, maid, requestedTag, sourceComputerKey, null, 0);
    }

    public static int depositByStationIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable String requestedTag,
        @Nullable String sourceComputerKey,
        @Nullable Predicate<ItemStack> extraItemFilter,
        int maxTotalCount
    ) {
        return depositByStationIO(level, station, maid, requestedTag, sourceComputerKey, extraItemFilter, maxTotalCount, false);
    }

    /**
     * 支持可选精准物品过滤、最大投递总量与静默单趟回执的卸货入口（逐件目标链路由）：
     * - 空标签：命中标准白名单的物品优先走对应标准世界容器（槽位顺序顺延）→ 无标签通用隙间 → 工作区自由公用箱；非白名单跳过全部标准容器；
     * - 显式标准标签（工具箱/军械库）：白名单进该标准世界容器，满/未配置回退自由公用箱；非白名单跳过标准容器直接进自由公用箱；
     * - 显式自定义标签 / 玩家背包：仅精确匹配该标签隙间或操作者本人精妙背包，不回退。
     */
    public static int depositByStationIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable String requestedTag,
        @Nullable String sourceComputerKey,
        @Nullable Predicate<ItemStack> extraItemFilter,
        int maxTotalCount,
        boolean suppressReceipt
    ) {
        level = resolveStationLevel(level, station);
        UUID operatorId = resolveMaidOrderOperator(maid);
        DepositRouteContext ctx = buildDepositRouteContext(level, station, requestedTag, operatorId, true);
        // 仅取背包 + 主副手（38格），永远不碰女仆专属饰品栏 / Curios / 护甲栏
        IItemHandler backpack = maid.getAvailableBackpackInv();
        IItemHandler hands = maid.getHandsInvWrapper();

        // 自定义标签或玩家背包标签：严格精确匹配，不回退公用箱
        if (!ctx.normTag().isEmpty() && !isStandardContainerTag(ctx.normTag())) {
            return depositToSpecificIOs(
                level, station, maid, ctx.directIos(), sourceComputerKey, extraItemFilter, maxTotalCount, suppressReceipt
            );
        }

        // 若空标签通用隙间中混有精妙背包快递隙间：先逐件填标准世界容器，再按序执行通用隙间（保留单背包汇总回执），最后余量回退公用箱
        boolean genericHasBackpack = false;
        if (ctx.normTag().isEmpty()) {
            for (MatchedIO io : ctx.directIos()) {
                if (io.isBackpackCourier()) {
                    genericHasBackpack = true;
                    break;
                }
            }
        }
        if (genericHasBackpack) {
            int totalMoved = 0;
            if (!ctx.toolboxIos().isEmpty() || !ctx.armoryIos().isEmpty()) {
                totalMoved += depositSlotsToStandardContainersOnly(
                    level, station, maid, backpack, 0, Math.min(36, backpack.getSlots()), ctx, extraItemFilter, maxTotalCount, totalMoved
                );
                if (maxTotalCount <= 0 || totalMoved < maxTotalCount) {
                    totalMoved += depositSlotsToStandardContainersOnly(
                        level, station, maid, hands, 36, Math.min(2, hands.getSlots()), ctx, extraItemFilter, maxTotalCount, totalMoved
                    );
                }
            }
            if (maxTotalCount <= 0 || totalMoved < maxTotalCount) {
                int remainingCap = maxTotalCount > 0 ? (maxTotalCount - totalMoved) : 0;
                totalMoved += depositToSpecificIOs(
                    level, station, maid, ctx.directIos(), sourceComputerKey, extraItemFilter, remainingCap, suppressReceipt
                );
            }
            if ((maxTotalCount <= 0 || totalMoved < maxTotalCount) && !ctx.publicTargets().isEmpty()) {
                totalMoved += depositSlotsIntoPublicStorage(
                    level, station, maid, backpack, 0, Math.min(36, backpack.getSlots()), ctx.publicTargets(), extraItemFilter, maxTotalCount, totalMoved
                );
                if (maxTotalCount <= 0 || totalMoved < maxTotalCount) {
                    totalMoved += depositSlotsIntoPublicStorage(
                        level, station, maid, hands, 36, Math.min(2, hands.getSlots()), ctx.publicTargets(), extraItemFilter, maxTotalCount, totalMoved
                    );
                }
            }
            return totalMoved;
        }

        // 纯世界容器链（空标签或显式标准标签）：逐件沿目标链投递，前容器满自动顺延下一个同级容器再进下一优先级
        int totalMoved = depositSlotsByRouteContext(
            level, station, maid, backpack, 0, Math.min(36, backpack.getSlots()), ctx, extraItemFilter, maxTotalCount, 0
        );
        if (maxTotalCount <= 0 || totalMoved < maxTotalCount) {
            totalMoved += depositSlotsByRouteContext(
                level, station, maid, hands, 36, Math.min(2, hands.getSlots()), ctx, extraItemFilter, maxTotalCount, totalMoved
            );
        }
        return totalMoved;
    }

    private static int depositSlotsToStandardContainersOnly(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        IItemHandler source,
        int matrixBaseOffset,
        int slotCount,
        DepositRouteContext ctx,
        @Nullable Predicate<ItemStack> extraItemFilter,
        int maxTotalCount,
        int alreadyMoved
    ) {
        int movedLocal = 0;
        for (int slot = 0; slot < slotCount; slot++) {
            if (maxTotalCount > 0 && (alreadyMoved + movedLocal) >= maxTotalCount) break;
            int matrixIdx = matrixBaseOffset + slot;
            if (station.isSlotProtected(matrixIdx)) continue;
            ItemStack inSlot = source.getStackInSlot(slot);
            if (inSlot.isEmpty()) continue;
            if (CombatSupportService.isArmoryProtectedStack(maid, inSlot)) continue;
            if (extraItemFilter != null && !extraItemFilter.test(inSlot)) continue;
            if (extraItemFilter == null && !passesStationDepositSafetyFilter(level, station, inSlot)) continue;

            String stdTag = standardTagOf(inSlot);
            List<MatchedIO> stdIos = STANDARD_TAG_TOOLBOX.equals(stdTag)
                ? ctx.toolboxIos()
                : (STANDARD_TAG_ARMORY.equals(stdTag) ? ctx.armoryIos() : List.of());
            if (stdIos.isEmpty()) continue;

            movedLocal += depositSlotIntoWorldIOs(
                level, station, source, slot, matrixIdx, stdIos, maxTotalCount, alreadyMoved + movedLocal
            );
        }
        return movedLocal;
    }

    private static int depositSlotsByRouteContext(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        IItemHandler source,
        int matrixBaseOffset,
        int slotCount,
        DepositRouteContext ctx,
        @Nullable Predicate<ItemStack> extraItemFilter,
        int maxTotalCount,
        int alreadyMoved
    ) {
        int movedLocal = 0;
        for (int slot = 0; slot < slotCount; slot++) {
            if (maxTotalCount > 0 && (alreadyMoved + movedLocal) >= maxTotalCount) break;
            int matrixIdx = matrixBaseOffset + slot;
            if (station.isSlotProtected(matrixIdx)) continue;
            ItemStack inSlot = source.getStackInSlot(slot);
            if (inSlot.isEmpty()) continue;
            if (CombatSupportService.isArmoryProtectedStack(maid, inSlot)) continue;
            if (extraItemFilter != null && !extraItemFilter.test(inSlot)) continue;
            if (extraItemFilter == null && !passesStationDepositSafetyFilter(level, station, inSlot)) continue;

            DepositTargetPlan plan = resolveDepositTargetsForItem(level, ctx, inSlot);
            if (!plan.ioTargets().isEmpty()) {
                movedLocal += depositSlotIntoWorldIOs(
                    level, station, source, slot, matrixIdx, plan.ioTargets(), maxTotalCount, alreadyMoved + movedLocal
                );
            }
            if (plan.allowWorkspacePublicFallback()
                && !ctx.publicTargets().isEmpty()
                && (maxTotalCount <= 0 || (alreadyMoved + movedLocal) < maxTotalCount)
                && !source.getStackInSlot(slot).isEmpty()) {
                movedLocal += depositSingleSlotIntoPublicStorage(
                    source, slot, ctx.publicTargets(), maxTotalCount, alreadyMoved + movedLocal
                );
            }
        }
        return movedLocal;
    }

    /**
     * 向指定一组隙间（例如玩家绑定精妙背包快递隙间，或非背包仓库隙间）定向卸货：
     * 对世界方块容器采用「逐件沿目标链投递」，自动遵循标准标签准入、多容器余量顺延、38 格红叉保护与隙间过滤；
     * 对精妙背包快递隙间保持按背包整批投递与单次回执。
     */
    public static int depositToSpecificIOs(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        List<MatchedIO> targets,
        @Nullable String sourceComputerKey,
        @Nullable Predicate<ItemStack> extraItemFilter,
        int maxTotalCount,
        boolean suppressReceipt
    ) {
        if (targets == null || targets.isEmpty()) return 0;
        level = resolveStationLevel(level, station);
        IItemHandler backpack = maid.getAvailableBackpackInv();
        IItemHandler hands = maid.getHandsInvWrapper();
        int totalMoved = 0;

        int i = 0;
        int n = targets.size();
        while (i < n) {
            if (maxTotalCount > 0 && totalMoved >= maxTotalCount) break;
            MatchedIO cur = targets.get(i);
            if (cur.isBackpackCourier()) {
                int remainingCap = maxTotalCount > 0 ? (maxTotalCount - totalMoved) : 0;
                totalMoved += SophisticatedCompat.depositToBackpack(
                    level, station, maid, cur.ioStack(), cur.backpackBinding(), sourceComputerKey,
                    extraItemFilter, remainingCap, suppressReceipt
                );
                i++;
                continue;
            }
            int segStart = i;
            while (i < n && !targets.get(i).isBackpackCourier()) {
                i++;
            }
            List<MatchedIO> worldSegment = targets.subList(segStart, i);
            totalMoved += depositSlotsIntoWorldIOs(
                level, station, maid, backpack, 0, Math.min(36, backpack.getSlots()), worldSegment, extraItemFilter, maxTotalCount, totalMoved
            );
            if (maxTotalCount <= 0 || totalMoved < maxTotalCount) {
                totalMoved += depositSlotsIntoWorldIOs(
                    level, station, maid, hands, 36, Math.min(2, hands.getSlots()), worldSegment, extraItemFilter, maxTotalCount, totalMoved
                );
            }
        }
        return totalMoved;
    }

    private static int depositSlotsIntoWorldIOs(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        IItemHandler source,
        int matrixBaseOffset,
        int slotCount,
        List<MatchedIO> worldTargets,
        @Nullable Predicate<ItemStack> extraItemFilter,
        int maxTotalCount,
        int alreadyMoved
    ) {
        int movedLocal = 0;
        for (int slot = 0; slot < slotCount; slot++) {
            if (maxTotalCount > 0 && (alreadyMoved + movedLocal) >= maxTotalCount) break;
            int matrixIdx = matrixBaseOffset + slot;
            if (station.isSlotProtected(matrixIdx)) continue;
            ItemStack inSlot = source.getStackInSlot(slot);
            if (inSlot.isEmpty()) continue;
            if (CombatSupportService.isArmoryProtectedStack(maid, inSlot)) continue;
            if (extraItemFilter != null && !extraItemFilter.test(inSlot)) continue;
            if (extraItemFilter == null && !passesStationDepositSafetyFilter(level, station, inSlot)) continue;

            movedLocal += depositSlotIntoWorldIOs(
                level, station, source, slot, matrixIdx, worldTargets, maxTotalCount, alreadyMoved + movedLocal
            );
        }
        return movedLocal;
    }

    private static int depositSlotIntoWorldIOs(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        IItemHandler source,
        int slot,
        int matrixIdx,
        List<MatchedIO> worldTargets,
        int maxTotalCount,
        int alreadyMoved
    ) {
        int movedLocal = 0;
        for (MatchedIO target : worldTargets) {
            if (maxTotalCount > 0 && (alreadyMoved + movedLocal) >= maxTotalCount) break;
            if (target.isBackpackCourier()) continue;
            ItemStack current = source.getStackInSlot(slot);
            if (current.isEmpty()) break;

            List<Boolean> ioSlotConfig = ItemWirelessIO.getSlotConfig(target.ioStack());
            if (isIoSlotBlocked(ioSlotConfig, matrixIdx)) continue;
            if (!passesIoStandardAdmission(station, target, current)) continue;
            if (isItemNonNestable(current) && isShulkerBoxContainer(level, target.chestPos())) continue;
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), target.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(target.ioStack());
            if (!passesIoFilter(ioFilter, ioBlacklist, current)) continue;

            IItemHandler chest = getBlockItemHandler(level, target.chestPos());
            if (chest == null) continue;

            int want = maxTotalCount > 0
                ? Math.min(current.getCount(), maxTotalCount - (alreadyMoved + movedLocal))
                : current.getCount();
            if (want <= 0) break;
            ItemStack extracted = source.extractItem(slot, want, true);
            if (extracted.isEmpty()) break;
            ItemStack remainder = ItemHandlerHelper.insertItemStacked(chest, extracted, false);
            int moved = extracted.getCount() - remainder.getCount();
            if (moved > 0) {
                source.extractItem(slot, moved, false);
                movedLocal += moved;
            }
        }
        return movedLocal;
    }

    private static int depositSingleSlotIntoPublicStorage(
        IItemHandler source,
        int slot,
        List<PublicStorageTarget> publicTargets,
        int maxTotalCount,
        int alreadyMoved
    ) {
        int movedLocal = 0;
        ItemStack initial = source.getStackInSlot(slot);
        if (initial.isEmpty()) return 0;
        boolean nonNestable = isItemNonNestable(initial);

        // 第一轮：优先堆叠存入已有同类物品的公用箱，保持基地分类整洁
        for (PublicStorageTarget target : publicTargets) {
            if (maxTotalCount > 0 && (alreadyMoved + movedLocal) >= maxTotalCount) break;
            if (nonNestable && target.shulkerBox()) continue;
            ItemStack current = source.getStackInSlot(slot);
            if (current.isEmpty()) break;
            if (!containerContainsSameItem(target.handler(), current)) continue;

            int want = maxTotalCount > 0
                ? Math.min(current.getCount(), maxTotalCount - (alreadyMoved + movedLocal))
                : current.getCount();
            ItemStack extracted = source.extractItem(slot, want, true);
            if (extracted.isEmpty()) continue;
            ItemStack remainder = ItemHandlerHelper.insertItemStacked(target.handler(), extracted, false);
            int moved = extracted.getCount() - remainder.getCount();
            if (moved > 0) {
                source.extractItem(slot, moved, false);
                movedLocal += moved;
            }
        }

        // 第二轮：若无同类箱或同类箱已满，回退存入按距离最近的可用空位公用箱（创造工作箱排最后）
        for (PublicStorageTarget target : publicTargets) {
            if (maxTotalCount > 0 && (alreadyMoved + movedLocal) >= maxTotalCount) break;
            if (nonNestable && target.shulkerBox()) continue;
            ItemStack current = source.getStackInSlot(slot);
            if (current.isEmpty()) break;

            int want = maxTotalCount > 0
                ? Math.min(current.getCount(), maxTotalCount - (alreadyMoved + movedLocal))
                : current.getCount();
            ItemStack extracted = source.extractItem(slot, want, true);
            if (extracted.isEmpty()) continue;
            ItemStack remainder = ItemHandlerHelper.insertItemStacked(target.handler(), extracted, false);
            int moved = extracted.getCount() - remainder.getCount();
            if (moved > 0) {
                source.extractItem(slot, moved, false);
                movedLocal += moved;
            }
        }
        return movedLocal;
    }

    /**
     * 仅向工作区自由公用存储箱卸货（两级策略：先同类堆叠，再最近有空位箱子；不可嵌套物品自动跳过潜影盒）。
     */
    public static int depositIntoWorkspacePublicStorage(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable Predicate<ItemStack> extraItemFilter,
        int maxTotalCount
    ) {
        List<PublicStorageTarget> publicTargets = collectPublicStorageTargets(level, station, resolveMaidOrderOperator(maid));
        if (publicTargets.isEmpty()) return 0;
        IItemHandler backpack = maid.getAvailableBackpackInv();
        IItemHandler hands = maid.getHandsInvWrapper();
        int totalMoved = depositSlotsIntoPublicStorage(
            level, station, maid, backpack, 0, Math.min(36, backpack.getSlots()), publicTargets, extraItemFilter, maxTotalCount, 0
        );
        if (maxTotalCount <= 0 || totalMoved < maxTotalCount) {
            totalMoved += depositSlotsIntoPublicStorage(
                level, station, maid, hands, 36, Math.min(2, hands.getSlots()), publicTargets, extraItemFilter, maxTotalCount, totalMoved
            );
        }
        return totalMoved;
    }

    /**
     * 将单个物品堆直接尝试存入基地非背包目标容器（优先非背包存货隙间，其次工作区自由公用存储箱；普通箱优先于创造工作箱）。
     * 若待存物品不可嵌套（如原版/精妙潜影盒），自动跳过所有潜影盒容器目标。
     *
     * @param simulate true 仅模拟可接收量，不实际改动任何容器；false 执行实际写入
     * @return 未能放入的余量
     */
    public static ItemStack insertStackIntoBaseDepositTargets(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable List<MatchedIO> depositIos,
        boolean allowWorkspacePublicFallback,
        @Nullable UUID operatorUuid,
        ItemStack stack,
        boolean checkStationSafetyFilter,
        boolean simulate
    ) {
        if (stack == null || stack.isEmpty()) return ItemStack.EMPTY;
        level = resolveStationLevel(level, station);
        if (checkStationSafetyFilter && !passesStationDepositSafetyFilter(level, station, stack)) {
            return stack.copy();
        }
        boolean nonNestable = isItemNonNestable(stack);
        ItemStack remaining = stack.copy();
        Set<BlockPos> visitedChests = new HashSet<>();

        if (depositIos != null) {
            for (MatchedIO io : depositIos) {
                if (remaining.isEmpty()) break;
                if (io.isBackpackCourier()) continue;
                BlockPos chestPos = io.chestPos();
                if (chestPos == null) continue;
                visitedChests.add(chestPos.immutable());
                BlockPos half = getConnectedChestHalf(level, chestPos);
                if (half != null) visitedChests.add(half);

                if (nonNestable && isShulkerBoxContainer(level, chestPos)) continue;
                if (!passesIoStandardAdmission(station, io, remaining)) continue;
                ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), io.ioStack());
                boolean ioBlacklist = ItemWirelessIO.isBlacklist(io.ioStack());
                if (!passesIoFilter(ioFilter, ioBlacklist, remaining)) continue;

                IItemHandler chest = getBlockItemHandler(level, chestPos);
                if (chest == null) continue;
                remaining = ItemHandlerHelper.insertItemStacked(chest, remaining, simulate);
            }
        }

        if (!remaining.isEmpty() && allowWorkspacePublicFallback) {
            List<PublicStorageTarget> publicTargets = collectPublicStorageTargets(level, station, operatorUuid);
            // 第一轮：优先同类堆叠箱
            for (PublicStorageTarget target : publicTargets) {
                if (remaining.isEmpty()) break;
                if (visitedChests.contains(target.pos())) continue;
                if (nonNestable && target.shulkerBox()) continue;
                if (!containerContainsSameItem(target.handler(), remaining)) continue;
                remaining = ItemHandlerHelper.insertItemStacked(target.handler(), remaining, simulate);
            }
            // 第二轮：普通箱/木桶/保险库/精妙箱优先，创造工作箱兜底
            for (PublicStorageTarget target : publicTargets) {
                if (remaining.isEmpty()) break;
                if (visitedChests.contains(target.pos())) continue;
                if (nonNestable && target.shulkerBox()) continue;
                remaining = ItemHandlerHelper.insertItemStacked(target.handler(), remaining, simulate);
            }
        }
        return remaining;
    }

    private static int depositSlotsIntoPublicStorage(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        IItemHandler source,
        int matrixBaseOffset,
        int slotCount,
        List<PublicStorageTarget> publicTargets,
        @Nullable Predicate<ItemStack> extraItemFilter,
        int maxTotalCount,
        int alreadyMoved
    ) {
        int movedLocal = 0;
        for (int slot = 0; slot < slotCount; slot++) {
            if (maxTotalCount > 0 && (alreadyMoved + movedLocal) >= maxTotalCount) break;
            int matrixIdx = matrixBaseOffset + slot;
            if (station.isSlotProtected(matrixIdx)) continue;

            ItemStack inSlot = source.getStackInSlot(slot);
            if (inSlot.isEmpty()) continue;
            if (CombatSupportService.isArmoryProtectedStack(maid, inSlot)) continue;
            if (extraItemFilter != null && !extraItemFilter.test(inSlot)) continue;
            if (extraItemFilter == null && !passesStationDepositSafetyFilter(level, station, inSlot)) continue;
            boolean nonNestable = isItemNonNestable(inSlot);

            // 第一轮：优先堆叠存入已有同类物品的公用箱，保持基地分类整洁
            for (PublicStorageTarget target : publicTargets) {
                if (maxTotalCount > 0 && (alreadyMoved + movedLocal) >= maxTotalCount) break;
                if (nonNestable && target.shulkerBox()) continue;
                ItemStack current = source.getStackInSlot(slot);
                if (current.isEmpty()) break;
                if (!containerContainsSameItem(target.handler(), current)) continue;

                int want = maxTotalCount > 0
                    ? Math.min(current.getCount(), maxTotalCount - (alreadyMoved + movedLocal))
                    : current.getCount();
                ItemStack extracted = source.extractItem(slot, want, true);
                if (extracted.isEmpty()) continue;
                ItemStack remainder = ItemHandlerHelper.insertItemStacked(target.handler(), extracted, false);
                int moved = extracted.getCount() - remainder.getCount();
                if (moved > 0) {
                    source.extractItem(slot, moved, false);
                    movedLocal += moved;
                }
            }

            // 第二轮：若无同类箱或同类箱已满，回退存入按距离最近的可用空位公用箱，防止任务途中满包卡死
            for (PublicStorageTarget target : publicTargets) {
                if (maxTotalCount > 0 && (alreadyMoved + movedLocal) >= maxTotalCount) break;
                if (nonNestable && target.shulkerBox()) continue;
                ItemStack current = source.getStackInSlot(slot);
                if (current.isEmpty()) break;

                int want = maxTotalCount > 0
                    ? Math.min(current.getCount(), maxTotalCount - (alreadyMoved + movedLocal))
                    : current.getCount();
                ItemStack extracted = source.extractItem(slot, want, true);
                if (extracted.isEmpty()) continue;
                ItemStack remainder = ItemHandlerHelper.insertItemStacked(target.handler(), extracted, false);
                int moved = extracted.getCount() - remainder.getCount();
                if (moved > 0) {
                    source.extractItem(slot, moved, false);
                    movedLocal += moved;
                }
            }
        }
        return movedLocal;
    }

    /**
     * 从指定一组隙间（例如玩家绑定精妙背包回收隙间）定向整包抽货至女仆背包。
     */
    public static int withdrawFromSpecificIOs(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        List<MatchedIO> targets,
        @Nullable String sourceComputerKey,
        boolean suppressReceipt
    ) {
        if (targets == null || targets.isEmpty()) return 0;
        IItemHandler backpack = maid.getAvailableBackpackInv();
        int totalMoved = 0;

        for (MatchedIO target : targets) {
            if (target.isBackpackCourier()) {
                totalMoved += SophisticatedCompat.withdrawFromBackpack(
                    level, station, maid, target.ioStack(), target.backpackBinding(), sourceComputerKey, suppressReceipt
                );
                continue;
            }
            IItemHandler chest = getBlockItemHandler(level, target.chestPos());
            if (chest == null) continue;

            List<Boolean> ioSlotConfig = ItemWirelessIO.getSlotConfig(target.ioStack());
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), target.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(target.ioStack());

            for (int cSlot = 0; cSlot < chest.getSlots(); cSlot++) {
                ItemStack inChest = chest.getStackInSlot(cSlot);
                if (inChest.isEmpty()) continue;
                if (!passesIoStandardAdmission(station, target, inChest)) continue;
                if (!passesIoFilter(ioFilter, ioBlacklist, inChest)) continue;

                ItemStack simulated = chest.extractItem(cSlot, inChest.getCount(), true);
                if (simulated.isEmpty()) continue;

                ItemStack remaining = insertIntoMaidBackpackRespectingLocks(backpack, simulated, ioSlotConfig, station);
                int moved = simulated.getCount() - remaining.getCount();
                if (moved > 0) {
                    chest.extractItem(cSlot, moved, false);
                    totalMoved += moved;
                }
            }
        }
        return totalMoved;
    }

    /**
     * 创造工作箱按需生成匹配物品：
     * 1) 优先从高阶代表表命中（工具/燃料/建材/种子/战斗装备）；
     * 2) 兜底顺序扫描物品注册表，命中即短路返回（遵守可选隙间过滤）。
     */
    public static ItemStack synthesizeMatchingItem(
        Predicate<ItemStack> matcher,
        int maxCount,
        @Nullable ItemStackHandler ioFilter,
        boolean ioBlacklist
    ) {
        if (maxCount <= 0 || matcher == null) return ItemStack.EMPTY;
        for (Item item : CREATIVE_REPRESENTATIVE_ITEMS) {
            ItemStack probe = new ItemStack(item, 1);
            if (probe.isEmpty()) continue;
            if (ioFilter != null && !passesIoFilter(ioFilter, ioBlacklist, probe)) continue;
            if (matcher.test(probe)) {
                int cap = Math.min(maxCount, Math.max(1, probe.getMaxStackSize()));
                return probe.copyWithCount(cap);
            }
        }
        for (Item item : BuiltInRegistries.ITEM) {
            if (item == Items.AIR) continue;
            ItemStack probe = new ItemStack(item, 1);
            if (probe.isEmpty()) continue;
            if (ioFilter != null && !passesIoFilter(ioFilter, ioBlacklist, probe)) continue;
            if (matcher.test(probe)) {
                int cap = Math.min(maxCount, Math.max(1, probe.getMaxStackSize()));
                return probe.copyWithCount(cap);
            }
        }
        return ItemStack.EMPTY;
    }

    /**
     * 判断当前休息站在给定标签下是否可达任意创造工作箱（含工作区自由公用仓）。
     */
    public static boolean hasAccessibleCreativeWorkbox(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable String requestedTag
    ) {
        return hasAccessibleCreativeWorkbox(level, station, requestedTag, null);
    }

    public static boolean hasAccessibleCreativeWorkbox(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable String requestedTag,
        @Nullable UUID operatorUuid
    ) {
        level = resolveStationLevel(level, station);
        for (MatchedIO io : resolveWirelessIOs(station, false, requestedTag, operatorUuid, false)) {
            if (!io.isBackpackCourier() && CreativeWorkboxBlockEntity.isCreativeWorkbox(level, io.chestPos())) {
                return true;
            }
        }
        if (isBlankTag(requestedTag)) {
            for (BlockPos pos : resolveFreeWorkspaceStorageContainers(level, station, operatorUuid)) {
                if (CreativeWorkboxBlockEntity.isCreativeWorkbox(level, pos)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 判断当前休息站在给定标签下能否由创造工作箱供应指定样例物品（遵守绑定隙间的黑白名单过滤）。
     */
    public static boolean canCreativeWorkboxSupply(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable String requestedTag,
        ItemStack sample
    ) {
        return canCreativeWorkboxSupply(level, station, requestedTag, sample, null);
    }

    public static boolean canCreativeWorkboxSupply(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable String requestedTag,
        ItemStack sample,
        @Nullable UUID operatorUuid
    ) {
        if (sample == null || sample.isEmpty()) return false;
        level = resolveStationLevel(level, station);
        if (isBlankTag(requestedTag)) {
            for (BlockPos pos : resolveFreeWorkspaceStorageContainers(level, station, operatorUuid)) {
                if (CreativeWorkboxBlockEntity.isCreativeWorkbox(level, pos)) {
                    return true;
                }
            }
        }
        for (MatchedIO io : resolveWirelessIOs(station, false, requestedTag, operatorUuid, false)) {
            if (io.isBackpackCourier() || !CreativeWorkboxBlockEntity.isCreativeWorkbox(level, io.chestPos())) {
                continue;
            }
            if (!passesIoStandardAdmission(station, io, sample)) {
                continue;
            }
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), io.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(io.ioStack());
            if (passesIoFilter(ioFilter, ioBlacklist, sample)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从指定一组隙间（可选叠加工作区自由公用箱）精准抽取满足条件的物品。
     */
    public static ItemStack pullFromSpecificIOs(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        List<MatchedIO> targets,
        boolean allowWorkspacePublicFallback,
        Predicate<ItemStack> matcher,
        int maxCount,
        @Nullable String sourceComputerKey,
        boolean suppressReceipt
    ) {
        level = resolveStationLevel(level, station);
        if (maxCount <= 0) return ItemStack.EMPTY;
        Set<BlockPos> visitedChests = new HashSet<>();
        List<MatchedIO> creativeIos = new ArrayList<>();
        boolean hasPublicCreativeWorkbox = false;

        if (targets != null) {
            for (MatchedIO io : targets) {
                if (io.isBackpackCourier()) {
                    ItemStack pulled = SophisticatedCompat.pullMatchingFromBackpack(
                        level, station, io.ioStack(), io.backpackBinding(), matcher, maxCount, sourceComputerKey, suppressReceipt
                    );
                    if (!pulled.isEmpty()) return pulled;
                    continue;
                }
                BlockPos chestPos = io.chestPos();
                if (chestPos == null) continue;
                visitedChests.add(chestPos.immutable());
                BlockPos half = getConnectedChestHalf(level, chestPos);
                if (half != null) visitedChests.add(half);

                if (CreativeWorkboxBlockEntity.isCreativeWorkbox(level, chestPos)) {
                    creativeIos.add(io);
                    continue;
                }

                IItemHandler chest = getBlockItemHandler(level, chestPos);
                if (chest == null) continue;
                for (int i = 0; i < chest.getSlots(); i++) {
                    ItemStack st = chest.getStackInSlot(i);
                    if (!st.isEmpty() && passesIoStandardAdmission(station, io, st) && matcher.test(st)) {
                        ItemStack extracted = chest.extractItem(i, Math.min(maxCount, st.getCount()), false);
                        if (!extracted.isEmpty()) return extracted;
                    }
                }
            }
        }

        if (allowWorkspacePublicFallback) {
            for (BlockPos chestPos : resolveFreeWorkspaceStorageContainers(level, station)) {
                if (visitedChests.contains(chestPos)) continue;
                if (CreativeWorkboxBlockEntity.isCreativeWorkbox(level, chestPos)) {
                    hasPublicCreativeWorkbox = true;
                    continue;
                }
                IItemHandler chest = getBlockItemHandler(level, chestPos);
                if (chest == null) continue;
                for (int i = 0; i < chest.getSlots(); i++) {
                    ItemStack st = chest.getStackInSlot(i);
                    if (!st.isEmpty() && matcher.test(st)) {
                        ItemStack extracted = chest.extractItem(i, Math.min(maxCount, st.getCount()), false);
                        if (!extracted.isEmpty()) return extracted;
                    }
                }
            }
        }

        // 真实仓库不足时，由可达的创造工作箱按需无限生成
        for (MatchedIO io : creativeIos) {
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), io.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(io.ioStack());
            Predicate<ItemStack> effectiveMatcher = s -> passesIoStandardAdmission(station, io, s) && matcher.test(s);
            ItemStack synth = synthesizeMatchingItem(effectiveMatcher, maxCount, ioFilter, ioBlacklist);
            if (!synth.isEmpty()) return synth;
        }
        if (hasPublicCreativeWorkbox) {
            return synthesizeMatchingItem(matcher, maxCount, null, false);
        }
        return ItemStack.EMPTY;
    }

    /**
     * 将女仆背包装不下的余量安全退回指定一组隙间（可选回退工作区自由公用箱）。
     */
    public static ItemStack putBackToSpecificIOs(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        List<MatchedIO> targets,
        boolean allowWorkspacePublicFallback,
        ItemStack leftover
    ) {
        if (leftover.isEmpty()) return ItemStack.EMPTY;
        ItemStack remaining = leftover.copy();
        if (targets != null) {
            boolean nonNestable = isItemNonNestable(remaining);
            for (MatchedIO io : targets) {
                if (remaining.isEmpty()) break;
                if (io.isBackpackCourier()) {
                    remaining = SophisticatedCompat.putBackToBackpack(level, io.backpackBinding(), remaining);
                    continue;
                }
                if (nonNestable && isShulkerBoxContainer(level, io.chestPos())) continue;
                IItemHandler chest = getBlockItemHandler(level, io.chestPos());
                if (chest == null) continue;
                remaining = ItemHandlerHelper.insertItemStacked(chest, remaining, false);
            }
        }
        if (!remaining.isEmpty() && allowWorkspacePublicFallback) {
            boolean nonNestable = isItemNonNestable(remaining);
            List<PublicStorageTarget> publicTargets = collectPublicStorageTargets(level, station, null);
            for (PublicStorageTarget target : publicTargets) {
                if (remaining.isEmpty()) break;
                if (nonNestable && target.shulkerBox()) continue;
                if (containerContainsSameItem(target.handler(), remaining)) {
                    remaining = ItemHandlerHelper.insertItemStacked(target.handler(), remaining, false);
                }
            }
            for (PublicStorageTarget target : publicTargets) {
                if (remaining.isEmpty()) break;
                if (nonNestable && target.shulkerBox()) continue;
                remaining = ItemHandlerHelper.insertItemStacked(target.handler(), remaining, false);
            }
        }
        return remaining;
    }

    /**
     * 执行箱子 / 精妙背包 / 工作区自由公用箱 -> 女仆取货：
     * - 指定标签：仅走精确匹配该标签的取货隙间；
     * - 未指定标签：优先走无标签通用取货隙间；若未取到任何物品，再回退工作区自由公用纯存储容器。
     */
    public static int withdrawByStationIO(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, @Nullable String requestedTag) {
        return withdrawByStationIO(level, station, maid, requestedTag, null);
    }

    public static int withdrawByStationIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable String requestedTag,
        @Nullable String sourceComputerKey
    ) {
        return withdrawByStationIO(level, station, maid, requestedTag, sourceComputerKey, false);
    }

    public static int withdrawByStationIO(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable String requestedTag,
        @Nullable String sourceComputerKey,
        boolean suppressReceipt
    ) {
        level = resolveStationLevel(level, station);
        UUID operatorId = resolveMaidOrderOperator(maid);
        List<MatchedIO> targets = resolveWirelessIOs(station, false, requestedTag, operatorId, true);
        IItemHandler backpack = maid.getAvailableBackpackInv();
        int totalMoved = 0;
        Set<BlockPos> visitedChests = new HashSet<>();

        for (MatchedIO target : targets) {
            if (target.isBackpackCourier()) {
                totalMoved += SophisticatedCompat.withdrawFromBackpack(
                    level, station, maid, target.ioStack(), target.backpackBinding(), sourceComputerKey, suppressReceipt
                );
                continue;
            }
            BlockPos chestPos = target.chestPos();
            if (chestPos != null) {
                visitedChests.add(chestPos.immutable());
                BlockPos half = getConnectedChestHalf(level, chestPos);
                if (half != null) visitedChests.add(half);
            }
            IItemHandler chest = getBlockItemHandler(level, chestPos);
            if (chest == null) continue;

            List<Boolean> ioSlotConfig = ItemWirelessIO.getSlotConfig(target.ioStack());
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), target.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(target.ioStack());

            for (int cSlot = 0; cSlot < chest.getSlots(); cSlot++) {
                ItemStack inChest = chest.getStackInSlot(cSlot);
                if (inChest.isEmpty()) continue;
                if (!passesIoStandardAdmission(station, target, inChest)) continue;
                if (!passesIoFilter(ioFilter, ioBlacklist, inChest)) continue;

                ItemStack simulated = chest.extractItem(cSlot, inChest.getCount(), true);
                if (simulated.isEmpty()) continue;

                ItemStack remaining = insertIntoMaidBackpackRespectingLocks(backpack, simulated, ioSlotConfig, station);
                int moved = simulated.getCount() - remaining.getCount();
                if (moved > 0) {
                    chest.extractItem(cSlot, moved, false);
                    totalMoved += moved;
                }
            }
        }

        // 无标签取货：若通用隙间未配置或未取到物品，回退工作区自由公用存储箱
        if (totalMoved == 0 && isBlankTag(requestedTag)) {
            for (BlockPos chestPos : resolveFreeWorkspaceStorageContainers(level, station, operatorId)) {
                if (visitedChests.contains(chestPos)) continue;
                IItemHandler chest = getBlockItemHandler(level, chestPos);
                if (chest == null) continue;
                for (int cSlot = 0; cSlot < chest.getSlots(); cSlot++) {
                    ItemStack inChest = chest.getStackInSlot(cSlot);
                    if (inChest.isEmpty()) continue;
                    ItemStack simulated = chest.extractItem(cSlot, inChest.getCount(), true);
                    if (simulated.isEmpty()) continue;

                    ItemStack remaining = insertIntoMaidBackpackRespectingLocks(backpack, simulated, null, station);
                    int moved = simulated.getCount() - remaining.getCount();
                    if (moved > 0) {
                        chest.extractItem(cSlot, moved, false);
                        totalMoved += moved;
                    }
                }
            }
        }
        return totalMoved;
    }

    // ==================== 按需取料 / 盘点 / 退回统一路由（兼顾通用隙间与工作区自由公用仓） ====================

    public static int countInStationWithdrawStorage(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable String requestedTag,
        Predicate<ItemStack> matcher
    ) {
        return countInStationWithdrawStorage(level, station, requestedTag, matcher, null);
    }

    public static int countInStationWithdrawStorage(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable String requestedTag,
        Predicate<ItemStack> matcher,
        @Nullable UUID operatorUuid
    ) {
        level = resolveStationLevel(level, station);
        int total = 0;
        Set<BlockPos> countedChests = new HashSet<>();
        List<MatchedIO> creativeIos = new ArrayList<>();
        boolean hasPublicCreativeWorkbox = false;

        List<MatchedIO> ios = resolveWirelessIOs(station, false, requestedTag, operatorUuid, false);
        for (MatchedIO io : ios) {
            if (io.isBackpackCourier()) {
                total += SophisticatedCompat.countMatchingInBackpack(level, io.ioStack(), io.backpackBinding(), matcher);
                continue;
            }
            BlockPos chestPos = io.chestPos();
            if (chestPos == null) continue;
            if (!countedChests.add(chestPos.immutable())) continue;
            BlockPos half = getConnectedChestHalf(level, chestPos);
            if (half != null) countedChests.add(half);

            if (CreativeWorkboxBlockEntity.isCreativeWorkbox(level, chestPos)) {
                creativeIos.add(io);
                continue;
            }

            IItemHandler chest = getBlockItemHandler(level, chestPos);
            if (chest == null) continue;
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), io.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(io.ioStack());
            for (int i = 0; i < chest.getSlots(); i++) {
                ItemStack st = chest.getStackInSlot(i);
                if (!st.isEmpty()
                    && passesIoStandardAdmission(station, io, st)
                    && passesIoFilter(ioFilter, ioBlacklist, st)
                    && matcher.test(st)) {
                    total += st.getCount();
                }
            }
        }

        if (isBlankTag(requestedTag)) {
            for (BlockPos chestPos : resolveFreeWorkspaceStorageContainers(level, station, operatorUuid)) {
                if (countedChests.contains(chestPos)) continue;
                if (CreativeWorkboxBlockEntity.isCreativeWorkbox(level, chestPos)) {
                    hasPublicCreativeWorkbox = true;
                    continue;
                }
                IItemHandler chest = getBlockItemHandler(level, chestPos);
                if (chest == null) continue;
                for (int i = 0; i < chest.getSlots(); i++) {
                    ItemStack st = chest.getStackInSlot(i);
                    if (!st.isEmpty() && matcher.test(st)) total += st.getCount();
                }
            }
        }

        if (total < CREATIVE_VIRTUAL_STOCK) {
            for (MatchedIO io : creativeIos) {
                ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), io.ioStack());
                boolean ioBlacklist = ItemWirelessIO.isBlacklist(io.ioStack());
                Predicate<ItemStack> effectiveMatcher = s -> passesIoStandardAdmission(station, io, s) && matcher.test(s);
                if (!synthesizeMatchingItem(effectiveMatcher, 1, ioFilter, ioBlacklist).isEmpty()) {
                    return CREATIVE_VIRTUAL_STOCK;
                }
            }
            if (hasPublicCreativeWorkbox && !synthesizeMatchingItem(matcher, 1, null, false).isEmpty()) {
                return CREATIVE_VIRTUAL_STOCK;
            }
        }
        return total;
    }

    public static ItemStack pullFromStationWithdrawStorage(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable String requestedTag,
        Predicate<ItemStack> matcher,
        int maxCount,
        @Nullable String sourceComputerKey,
        boolean suppressReceipt
    ) {
        return pullFromStationWithdrawStorage(level, station, requestedTag, matcher, maxCount, sourceComputerKey, suppressReceipt, null);
    }

    public static ItemStack pullFromStationWithdrawStorage(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable String requestedTag,
        Predicate<ItemStack> matcher,
        int maxCount,
        @Nullable String sourceComputerKey,
        boolean suppressReceipt,
        @Nullable UUID operatorUuid
    ) {
        level = resolveStationLevel(level, station);
        if (maxCount <= 0) return ItemStack.EMPTY;
        Set<BlockPos> visitedChests = new HashSet<>();
        List<MatchedIO> creativeIos = new ArrayList<>();
        boolean hasPublicCreativeWorkbox = false;

        List<MatchedIO> ios = resolveWirelessIOs(station, false, requestedTag, operatorUuid, false);
        for (MatchedIO io : ios) {
            if (io.isBackpackCourier()) {
                ItemStack pulled = SophisticatedCompat.pullMatchingFromBackpack(
                    level, station, io.ioStack(), io.backpackBinding(), matcher, maxCount, sourceComputerKey, suppressReceipt
                );
                if (!pulled.isEmpty()) return pulled;
                continue;
            }
            BlockPos chestPos = io.chestPos();
            if (chestPos == null) continue;
            if (!level.isLoaded(chestPos)) {
                if (chestPos.distSqr(station.getBlockPos()) > 64.0 * 64.0) continue;
                level.getChunk(chestPos);
            }
            visitedChests.add(chestPos.immutable());
            BlockPos half = getConnectedChestHalf(level, chestPos);
            if (half != null) visitedChests.add(half);

            if (CreativeWorkboxBlockEntity.isCreativeWorkbox(level, chestPos)) {
                creativeIos.add(io);
                continue;
            }

            IItemHandler chest = getBlockItemHandler(level, chestPos);
            if (chest == null) continue;
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), io.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(io.ioStack());
            for (int i = 0; i < chest.getSlots(); i++) {
                ItemStack st = chest.getStackInSlot(i);
                if (!st.isEmpty()
                    && passesIoStandardAdmission(station, io, st)
                    && passesIoFilter(ioFilter, ioBlacklist, st)
                    && matcher.test(st)) {
                    ItemStack extracted = chest.extractItem(i, Math.min(maxCount, st.getCount()), false);
                    if (!extracted.isEmpty()) return extracted;
                }
            }
        }

        // 无标签取货：通用隙间未命中时无缝回退工作区自由公用纯存储容器
        if (isBlankTag(requestedTag)) {
            for (BlockPos chestPos : resolveFreeWorkspaceStorageContainers(level, station, operatorUuid)) {
                if (visitedChests.contains(chestPos)) continue;
                if (CreativeWorkboxBlockEntity.isCreativeWorkbox(level, chestPos)) {
                    hasPublicCreativeWorkbox = true;
                    continue;
                }
                IItemHandler chest = getBlockItemHandler(level, chestPos);
                if (chest == null) continue;
                for (int i = 0; i < chest.getSlots(); i++) {
                    ItemStack st = chest.getStackInSlot(i);
                    if (!st.isEmpty() && matcher.test(st)) {
                        ItemStack extracted = chest.extractItem(i, Math.min(maxCount, st.getCount()), false);
                        if (!extracted.isEmpty()) return extracted;
                    }
                }
            }
        }

        // 真实仓库不足时，由可达的创造工作箱按需无限生成
        for (MatchedIO io : creativeIos) {
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), io.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(io.ioStack());
            Predicate<ItemStack> effectiveMatcher = s -> passesIoStandardAdmission(station, io, s) && matcher.test(s);
            ItemStack synth = synthesizeMatchingItem(effectiveMatcher, maxCount, ioFilter, ioBlacklist);
            if (!synth.isEmpty()) return synth;
        }
        if (hasPublicCreativeWorkbox) {
            return synthesizeMatchingItem(matcher, maxCount, null, false);
        }
        return ItemStack.EMPTY;
    }

    public static ItemStack putBackToStationWithdrawStorage(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable String requestedTag,
        ItemStack leftover
    ) {
        return putBackToStationWithdrawStorage(level, station, requestedTag, leftover, null);
    }

    public static ItemStack putBackToStationWithdrawStorage(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        @Nullable String requestedTag,
        ItemStack leftover,
        @Nullable UUID operatorUuid
    ) {
        level = resolveStationLevel(level, station);
        if (leftover.isEmpty()) return ItemStack.EMPTY;
        ItemStack remaining = leftover.copy();
        boolean nonNestable = isItemNonNestable(remaining);
        DepositTargetPlan plan = resolveDepositTargetsForItem(level, station, requestedTag, remaining, operatorUuid, false);
        Set<BlockPos> visitedChests = new HashSet<>();

        for (MatchedIO io : plan.ioTargets()) {
            if (remaining.isEmpty()) break;
            if (io.isBackpackCourier()) {
                remaining = SophisticatedCompat.putBackToBackpack(level, io.backpackBinding(), remaining);
                continue;
            }
            BlockPos chestPos = io.chestPos();
            if (chestPos == null) continue;
            visitedChests.add(chestPos.immutable());
            BlockPos half = getConnectedChestHalf(level, chestPos);
            if (half != null) visitedChests.add(half);

            if (nonNestable && isShulkerBoxContainer(level, chestPos)) continue;
            if (!passesIoStandardAdmission(station, io, remaining)) continue;
            ItemStackHandler ioFilter = ItemWirelessIO.getFilterList(level.registryAccess(), io.ioStack());
            boolean ioBlacklist = ItemWirelessIO.isBlacklist(io.ioStack());
            if (!passesIoFilter(ioFilter, ioBlacklist, remaining)) continue;

            IItemHandler chest = getBlockItemHandler(level, chestPos);
            if (chest == null) continue;
            remaining = ItemHandlerHelper.insertItemStacked(chest, remaining, false);
        }

        if (!remaining.isEmpty() && plan.allowWorkspacePublicFallback()) {
            List<PublicStorageTarget> publicTargets = collectPublicStorageTargets(level, station, operatorUuid);
            // 优先退回已有同类物品的公用箱，其次兜底任一有空位的公用箱（创造工作箱排最后）防止丢物品
            for (PublicStorageTarget target : publicTargets) {
                if (remaining.isEmpty()) break;
                if (visitedChests.contains(target.pos())) continue;
                if (nonNestable && target.shulkerBox()) continue;
                if (containerContainsSameItem(target.handler(), remaining)) {
                    remaining = ItemHandlerHelper.insertItemStacked(target.handler(), remaining, false);
                }
            }
            for (PublicStorageTarget target : publicTargets) {
                if (remaining.isEmpty()) break;
                if (visitedChests.contains(target.pos())) continue;
                if (nonNestable && target.shulkerBox()) continue;
                remaining = ItemHandlerHelper.insertItemStacked(target.handler(), remaining, false);
            }
        }
        return remaining;
    }

    public static ItemStack insertIntoMaidBackpackRespectingLocks(IItemHandler backpack, ItemStack stack, @Nullable List<Boolean> ioSlotConfig) {
        return insertIntoMaidBackpackRespectingLocks(backpack, stack, ioSlotConfig, null);
    }

    public static ItemStack insertIntoMaidBackpackRespectingLocks(
        IItemHandler backpack,
        ItemStack stack,
        @Nullable List<Boolean> ioSlotConfig,
        @Nullable MaidRestStationBlockEntity station
    ) {
        ItemStack remaining = stack.copy();
        int limit = Math.min(36, backpack.getSlots());
        // 先尝试堆叠到已有相同物品的未锁定、未保护槽
        for (int i = 0; i < limit && !remaining.isEmpty(); i++) {
            if (station != null && station.isSlotProtected(i)) continue;
            if (isIoSlotBlocked(ioSlotConfig, i)) continue;
            ItemStack existing = backpack.getStackInSlot(i);
            if (!existing.isEmpty() && ItemStack.isSameItemSameComponents(existing, remaining)) {
                remaining = backpack.insertItem(i, remaining, false);
            }
        }
        // 再尝试放入未锁定、未保护空槽
        for (int i = 0; i < limit && !remaining.isEmpty(); i++) {
            if (station != null && station.isSlotProtected(i)) continue;
            if (isIoSlotBlocked(ioSlotConfig, i)) continue;
            if (backpack.getStackInSlot(i).isEmpty()) {
                remaining = backpack.insertItem(i, remaining, false);
            }
        }
        return remaining;
    }

    public static boolean isIoSlotBlocked(@Nullable List<Boolean> slotConfig, int idx) {
        if (slotConfig == null || idx < 0 || idx >= slotConfig.size()) return false;
        return Boolean.TRUE.equals(slotConfig.get(idx));
    }

    /**
     * 休息站全局防误存 9 格过滤（兼容机械动力 Filter / AttributeFilter）：
     * - 9 格全空时直接放行（仅受 38 格红叉保护）；
     * - 黑名单模式：匹配到过滤项则禁止卸货；
     * - 白名单模式：必须匹配到至少一项才允许卸货。
     */
    public static boolean passesStationDepositSafetyFilter(ServerLevel level, MaidRestStationBlockEntity station, ItemStack candidate) {
        ItemStackHandler filterInv = station.getFilterSlots();
        boolean hasAnyFilter = false;
        boolean matched = false;
        for (int i = 0; i < filterInv.getSlots(); i++) {
            ItemStack fStack = filterInv.getStackInSlot(i);
            if (fStack.isEmpty()) continue;
            hasAnyFilter = true;
            if (CreateCompat.testFilterItem(level, fStack, candidate)) {
                matched = true;
                break;
            }
        }
        if (!hasAnyFilter) return true;
        return station.isFilterBlacklist() ? !matched : matched;
    }

    /**
     * 解析军械库（Armory）容器处理器列表（供「女仆支援」武装空降借出与归还装备）：
     * - 指定了非空 armoryTag（如 "军械库"）：匹配休息站内所有标签等于该值的隙间（不区分存/取方向，放 1 张即可双向借还）；
     * - 留空时：依次回退无标签通用取货隙间与工作区自由公用纯存储容器。
     */
    public static List<IItemHandler> resolveArmoryHandlers(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        @Nullable String armoryTag
    ) {
        stationLevel = resolveStationLevel(stationLevel, station);
        String tag = normalizeTag(armoryTag);
        List<IItemHandler> handlers = new ArrayList<>();
        Set<BlockPos> seen = new HashSet<>();

        ItemStackHandler ioHandler = station.getWirelessIoSlots();
        for (int i = 0; i < ioHandler.getSlots(); i++) {
            ItemStack stack = ioHandler.getStackInSlot(i);
            if (stack.isEmpty() || !(stack.getItem() instanceof ItemWirelessIO)) continue;
            String slotTag = normalizeTag(station.getIoTag(i));
            boolean tagMatches = tag.isEmpty()
                ? slotTag.isEmpty()
                : slotTag.equalsIgnoreCase(tag);
            if (!tagMatches) continue;

            BlockPos bindingPos = ItemWirelessIO.getBindingPos(stack);
            if (bindingPos == null || !seen.add(bindingPos.immutable())) continue;
            if (!canAccessBoundContainer(stationLevel, station, stack, bindingPos, station.getOwnerUuid())) continue;
            BlockPos otherHalf = getConnectedChestHalf(stationLevel, bindingPos);
            if (otherHalf != null) seen.add(otherHalf);

            IItemHandler h = getBlockItemHandler(stationLevel, bindingPos);
            if (h != null && h.getSlots() > 0) {
                handlers.add(h);
            }
        }

        if (handlers.isEmpty() && tag.isEmpty()) {
            for (BlockPos pos : resolveFreeWorkspaceStorageContainers(stationLevel, station)) {
                if (!seen.add(pos)) continue;
                IItemHandler h = getBlockItemHandler(stationLevel, pos);
                if (h != null && h.getSlots() > 0) {
                    handlers.add(h);
                }
            }
        }
        // 普通军械箱排前、创造工作箱排后，便于借装优先用实物、归还优先回实物箱
        handlers.sort((a, b) -> Boolean.compare(
            CreativeWorkboxBlockEntity.isCreativeHandler(a),
            CreativeWorkboxBlockEntity.isCreativeHandler(b)
        ));
        return handlers;
    }

    public static boolean passesIoFilter(ItemStackHandler ioFilter, boolean isBlacklist, ItemStack candidate) {
        boolean hasAny = false;
        boolean matched = false;
        for (int i = 0; i < ioFilter.getSlots(); i++) {
            ItemStack f = ioFilter.getStackInSlot(i);
            if (f.isEmpty()) continue;
            hasAny = true;
            if (ItemStack.isSameItem(f, candidate)) {
                matched = true;
                break;
            }
        }
        if (!hasAny) return true; // 隙间 9 格过滤全空时默认不过滤、全放行（避免新合成隙间默认白名单空槽静默拦截一切物品）
        return isBlacklist ? !matched : matched;
    }
}
