package com.lingsan1225.maiddispatch.block;

import com.lingsan1225.maiddispatch.api.MaidBridgeTaskRegistry;
import com.lingsan1225.maiddispatch.data.MaidTerminalData;
import com.lingsan1225.maiddispatch.data.OrderTracker;
import com.lingsan1225.maiddispatch.data.StationRegistryData;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem;
import com.lingsan1225.maiddispatch.item.WarpDispatchUpgradeItem;
import com.lingsan1225.maiddispatch.maid.CombatSupportService;
import com.lingsan1225.maiddispatch.compat.create.CreateCompat;
import com.lingsan1225.maiddispatch.maid.StationSeatHelper;
import com.lingsan1225.maiddispatch.maid.MaidBridgeExtension;
import com.lingsan1225.maiddispatch.maid.StandardIoTag;
import com.lingsan1225.maiddispatch.maid.StationWarpHelper;
import com.lingsan1225.maiddispatch.maid.TerminalBehavior;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.menu.MaidRestStationMenu;
import com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads;
import com.lingsan1225.maiddispatch.phone.PhoneWishData;
import com.lingsan1225.maiddispatch.phone.ProgravityPhoneItem;
import com.lingsan1225.maiddispatch.phone.StationMessages;
import com.lingsan1225.maiddispatch.phone.StationNames;
import com.lingsan1225.maiddispatch.registry.ModBlockEntities;
import com.lingsan1225.maiddispatch.workspace.WorkspaceBox;
import com.lingsan1225.maiddispatch.workspace.WorkspaceIndex;
import com.github.tartaricacid.touhoulittlemaid.api.task.IMaidTask;
import com.github.tartaricacid.touhoulittlemaid.entity.chatbubble.implement.TextChatBubbleData;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.entity.task.TaskManager;
import com.github.tartaricacid.touhoulittlemaid.item.ItemWirelessIO;
import net.minecraft.world.item.FishingRodItem;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ShearsItem;
import net.minecraft.world.item.ShovelItem;
import net.neoforged.neoforge.common.ItemAbilities;
import net.neoforged.neoforge.items.IItemHandler;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.Containers;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.entity.schedule.Activity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 「女仆休息站」核心方块实体（仅挂载在 BOTTOM_LEFT 主格）。
 * 负责坐垫 BFS 扩容（单站上限 8 座）、小队花名册、轮询/顺序/随机派单、FIFO 队列、
 * 6 槽带蛙港标签隙间、38 格防误存矩阵 + 9 格过滤、单站黑白名单与布谷鸟/跑屏/比较器告警。
 */
public class MaidRestStationBlockEntity extends BlockEntity implements MenuProvider {
    public static final int MAX_SEATS = 8;
    public static final int IO_SLOT_COUNT = 6;
    public static final int FILTER_SLOT_COUNT = 9;
    public static final int CANTEEN_SLOT_COUNT = 9;
    public static final int CANTEEN_TARGET_PER_MAID = 16;
    public static final int UPGRADE_SLOT_COUNT = 1;
    public static final int FACTORY_CARD_SLOT_COUNT = 6;
    public static final int PROTECTED_SLOT_COUNT = 38;
    public static final int MAX_QUEUE_SIZE = 32;
    public static final int MAX_WORKSPACE_BOXES = WorkspaceBox.MAX_BOXES_PER_STATION;
    public static final long MAX_WORKSPACE_VOLUME = WorkspaceBox.MAX_TOTAL_UNION_VOLUME;
    public static final int MAX_WORKSPACE_DISTANCE = WorkspaceBox.MAX_DISTANCE_FROM_STATION;

    public enum WorkspaceEditResult {
        OK,
        MAX_BOXES_EXCEEDED,
        TOO_FAR_FROM_STATION,
        VOLUME_LIMIT_EXCEEDED,
        INVALID_BOX
    }

    public static final class BoundMaidEntry {
        public final UUID maidUuid;
        public BlockPos seatPos;
        public String cachedName;

        public BoundMaidEntry(UUID maidUuid, BlockPos seatPos, String cachedName) {
            this.maidUuid = maidUuid;
            this.seatPos = seatPos.immutable();
            this.cachedName = cachedName == null ? "Maid" : cachedName;
        }
    }

    private String stationName = StationNames.DEFAULT_STATION_NAME;
    @Nullable
    private UUID ownerUuid;
    private String ownerName = "";
    private boolean useWhitelist = true;
    private final Map<UUID, String> accessList = new LinkedHashMap<>();

    private DispatchPolicy dispatchPolicy = DispatchPolicy.ROUND_ROBIN;
    private int roundRobinCursor = 0;

    private AlertState alertState = AlertState.NONE;
    private String alertDetail = "";
    private String alertDetailJson = "";
    private static final int MAX_ALERT_DETAIL_JSON_LEN = 4096;
    private int cuckooTimerTicks = 0;
    private int cuckooSecondChimeDelay = -1;

    private final List<BlockPos> connectedSeats = new ArrayList<>();
    private final List<BoundMaidEntry> boundMaids = new ArrayList<>();
    private final Deque<StationTaskOrder> taskQueue = new ArrayDeque<>();
    private final List<WorkspaceBox> workspaceBoxes = new ArrayList<>();
    private final WorkspaceIndex workspaceIndex = new WorkspaceIndex();
    private boolean workspaceInitialScanPending = false;

    private final String[] ioTags = new String[IO_SLOT_COUNT];
    private final boolean[] protectedSlots = new boolean[PROTECTED_SLOT_COUNT];
    private int foodSlotIndex = 0; // 默认女仆背包第 1 格为专属食物格（-1 表示未指定），自动受防误存保护
    private boolean filterIsBlacklist = true;
    private boolean filterGhostMigrated = true;
    private boolean shearFoliage = false;

    // Phase 5：「隙间跃迁升级」与「女仆支援（武装空降）」配置（按战斗模式独立维护配装模板与弹药数量）
    private static final int MAX_PENDING_ARMORY_HEAL_NOTICES = 16;

    private record PendingArmoryHealNotice(UUID maidUuid, String maidName, int recoveredCount, List<String> lostDetails) {}

    private int supportCount = 1;
    private String supportCombatMode = "attack";
    private String armoryIoTag = WirelessIORouter.STANDARD_TAG_ARMORY;
    private boolean supportLowHpRetreat = true;
    private final Map<String, ItemStack[]> armoryTemplatesByMode = new LinkedHashMap<>();
    private final Map<String, Integer> supportAmmoCountByMode = new LinkedHashMap<>();
    private final List<PendingArmoryHealNotice> pendingArmoryHealNotices = new ArrayList<>();

    // Phase 2：缺料双轨自动合成策略 & 多方块工厂标记卡槽 & 缺料传感记忆
    private CraftingPolicy craftingPolicy = CraftingPolicy.HANDCRAFT_FIRST;
    private boolean craftFallbackToHandcraft = true;
    private String factoryFrogAddress = "";
    private String lastMissingItemId = "";
    private int lastMissingCount = 0;
    private long lastMissingTick = -1000L;

    private boolean seatRescanPending = false;
    private int tickCounter = 0;

    // 客户端屏面显示缓存（从 updateTag 同步）
    private int clientIdleCount = 0;
    private int clientTotalCount = 0;
    private int clientSeatCount = 0;
    private int clientQueueSize = 0;
    private int clientWorkspaceBoxCount = 0;
    private boolean clientHasWarpUpgrade = false;

    private final ItemStackHandler wirelessIoSlots = new ItemStackHandler(IO_SLOT_COUNT) {
        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return stack.getItem() instanceof ItemWirelessIO;
        }

        @Override
        public int getSlotLimit(int slot) {
            return 1;
        }

        @Override
        protected void onContentsChanged(int slot) {
            setChanged();
        }
    };

    private final ItemStackHandler filterSlots = new ItemStackHandler(FILTER_SLOT_COUNT) {
        @Override
        public int getSlotLimit(int slot) {
            return 1;
        }

        @Override
        protected void onContentsChanged(int slot) {
            setChanged();
        }
    };

    private final ItemStackHandler canteenSlots = new ItemStackHandler(CANTEEN_SLOT_COUNT) {
        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return isEdibleFood(stack);
        }

        @Override
        protected void onContentsChanged(int slot) {
            setChanged();
        }
    };

    private final IItemHandler externalCanteenInput = new IItemHandler() {
        @Override
        public int getSlots() {
            return canteenSlots.getSlots();
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            return canteenSlots.getStackInSlot(slot);
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            if (!isEdibleFood(stack)) return stack;
            return canteenSlots.insertItem(slot, stack, simulate);
        }

        @Override
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            return ItemStack.EMPTY; // 外部漏斗只进不出，防止食堂食物被误抽走
        }

        @Override
        public int getSlotLimit(int slot) {
            return canteenSlots.getSlotLimit(slot);
        }

        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return isEdibleFood(stack);
        }
    };

    public static boolean isEdibleFood(ItemStack stack) {
        return stack != null && !stack.isEmpty() && stack.getFoodProperties(null) != null;
    }

    private final ItemStackHandler upgradeSlots = new ItemStackHandler(UPGRADE_SLOT_COUNT) {
        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return stack.getItem() instanceof WarpDispatchUpgradeItem;
        }

        @Override
        public int getSlotLimit(int slot) {
            return 1;
        }

        @Override
        protected void onContentsChanged(int slot) {
            setChanged();
            syncToClients();
        }
    };

    private final ItemStackHandler factoryCardSlots = new ItemStackHandler(FACTORY_CARD_SLOT_COUNT) {
        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return stack.getItem() instanceof FactoryContractCardItem;
        }

        @Override
        public int getSlotLimit(int slot) {
            return 1;
        }

        @Override
        protected void onContentsChanged(int slot) {
            setChanged();
        }
    };

    public MaidRestStationBlockEntity(BlockPos pos, BlockState state) {
        super(ModBlockEntities.MAID_REST_STATION.get(), pos, state);
        Arrays.fill(ioTags, "");
        initDefaultArmoryLoadouts();
        // 默认仅保护主手(36)与副手(37)，避免把无扩展背包女仆的全部 6 格基础背包锁死导致无法卸货
        protectedSlots[36] = true;
        protectedSlots[37] = true;
    }

    private void initDefaultArmoryLoadouts() {
        armoryTemplatesByMode.clear();
        supportAmmoCountByMode.clear();
        for (String mode : CombatSupportService.ALL_COMBAT_MODES) {
            ItemStack[] arr = new ItemStack[CombatSupportService.TEMPLATE_SLOT_COUNT];
            Arrays.fill(arr, ItemStack.EMPTY);
            armoryTemplatesByMode.put(mode, arr);
            supportAmmoCountByMode.put(mode, CombatSupportService.defaultAmmoCountForMode(mode));
        }
    }

    // ==================== 生命周期与 Ticker ====================

    public void onStationInitialized(ServerLevel level) {
        StationRegistryData.get(level).registerOrUpdate(worldPosition, stationName);
        rescanSeats(level);
        syncToClients();
    }

    public void onStationBroken(ServerLevel level) {
        StationRegistryData.get(level).remove(worldPosition);
        workspaceIndex.cancelPendingScan(level, worldPosition);
        workspaceIndex.clearAllCaches();
        // 解除所有女仆绑定并切为休闲模式（保持 Home，跨维度女仆先归还军械并传回）
        for (BoundMaidEntry entry : new ArrayList<>(boundMaids)) {
            EntityMaid maid = StationWarpHelper.findMaidAcrossDimensions(level.getServer(), entry.maidUuid, level);
            if (maid != null) {
                MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
                if (data.hasActiveOrder() && data.getActiveOrder() != null) {
                    StationTaskOrder activeOrd = data.getActiveOrder();
                    OrderTracker.markWorkerDone(activeOrd.batchId(), OrderTracker.STATUS_RECALLED);
                    if (activeOrd.jobId() != null) {
                        ServerLevel targetLvl = StationWarpHelper.resolveLevel(level.getServer(), activeOrd.targetDimension());
                        CreateCompat.cleanupSchematicSession(targetLvl != null ? targetLvl : level, activeOrd.jobId());
                    }
                }
                if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
                    CombatSupportService.settleArmoryOnUnbind(level, this, maid, data, CombatSupportService.LOSS_REASON_UNBIND);
                }
                if (!maid.level().dimension().equals(level.dimension())) {
                    maid = StationWarpHelper.warpMaid(maid, level, worldPosition);
                }
                detachMaidToIdle(maid, Component.translatable("bubble.biocomputer_maid_bridge.station_broken"));
            }
        }
        for (StationTaskOrder ord : taskQueue) {
            OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_RECALLED);
            if (ord.jobId() != null) {
                ServerLevel targetLvl = StationWarpHelper.resolveLevel(level.getServer(), ord.targetDimension());
                CreateCompat.cleanupSchematicSession(targetLvl != null ? targetLvl : level, ord.jobId());
            }
        }
        boundMaids.clear();
        taskQueue.clear();

        // 掉落饰品栏、食堂食物槽、升级槽与工厂卡槽内的真实物品（幽灵过滤槽与支援模板槽不掉落）
        for (int i = 0; i < wirelessIoSlots.getSlots(); i++) {
            ItemStack st = wirelessIoSlots.getStackInSlot(i);
            if (!st.isEmpty()) Containers.dropItemStack(level, worldPosition.getX() + 0.5, worldPosition.getY() + 0.5, worldPosition.getZ() + 0.5, st);
        }
        if (!filterGhostMigrated) {
            for (int i = 0; i < filterSlots.getSlots(); i++) {
                ItemStack st = filterSlots.getStackInSlot(i);
                if (!st.isEmpty()) Containers.dropItemStack(level, worldPosition.getX() + 0.5, worldPosition.getY() + 0.5, worldPosition.getZ() + 0.5, st);
            }
        }
        for (int i = 0; i < canteenSlots.getSlots(); i++) {
            ItemStack st = canteenSlots.getStackInSlot(i);
            if (!st.isEmpty()) Containers.dropItemStack(level, worldPosition.getX() + 0.5, worldPosition.getY() + 0.5, worldPosition.getZ() + 0.5, st);
        }
        for (int i = 0; i < upgradeSlots.getSlots(); i++) {
            ItemStack st = upgradeSlots.getStackInSlot(i);
            if (!st.isEmpty()) Containers.dropItemStack(level, worldPosition.getX() + 0.5, worldPosition.getY() + 0.5, worldPosition.getZ() + 0.5, st);
        }
        for (int i = 0; i < factoryCardSlots.getSlots(); i++) {
            ItemStack st = factoryCardSlots.getStackInSlot(i);
            if (!st.isEmpty()) Containers.dropItemStack(level, worldPosition.getX() + 0.5, worldPosition.getY() + 0.5, worldPosition.getZ() + 0.5, st);
        }
    }

    @Override
    public void setRemoved() {
        if (level instanceof ServerLevel sl) {
            workspaceIndex.cancelPendingScan(sl, worldPosition);
        }
        super.setRemoved();
    }

    public static void serverTick(Level level, BlockPos pos, BlockState state, MaidRestStationBlockEntity be) {
        if (!(level instanceof ServerLevel sl)) return;
        be.tickCounter++;

        // 0. 存档加载后若存在工作区盒子，首次进入 serverTick 时启动异步分片扫描
        if (be.workspaceInitialScanPending) {
            be.workspaceInitialScanPending = false;
            be.workspaceIndex.invalidateAndScheduleScan(sl, be.worldPosition, be.workspaceBoxes);
        }

        // 1. 坐垫重扫描（邻格变化触发或每 20 tick 定期核验坐垫方块与车万女仆坐垫实体的增减）
        if (be.seatRescanPending || be.tickCounter % 20 == 0) {
            be.seatRescanPending = false;
            be.rescanSeats(sl);
        }

        // 2. 告警原版钟声（每 5 秒循环）& 满包自动解除检测
        if (be.alertState.isAlerting()) {
            be.tickAlarmBell(sl);
            if (be.alertState == AlertState.FULL && be.tickCounter % 40 == 0) {
                be.checkAutoClearFullAlert(sl);
            }
        } else {
            be.cuckooTimerTicks = 0;
            be.cuckooSecondChimeDelay = -1;
        }

        // 3. 每 10 tick 尝试从 FIFO 队列派单给空闲上班女仆
        if (be.tickCounter % 10 == 0 && !be.taskQueue.isEmpty()) {
            be.tryDispatchQueuedOrder(sl);
        }

        // 4. 每 40 tick（2 秒）食堂食物均分给已入队女仆的专属食物格 + 刷新客户端屏面数字缓存
        if (be.tickCounter % 40 == 0) {
            be.tickDistributeCanteenFood(sl);
            be.syncScreenSummaryIfChanged(sl);
        }
    }

    private void tickAlarmBell(ServerLevel level) {
        if (cuckooTimerTicks <= 0) {
            double x = worldPosition.getX() + 0.5;
            double y = worldPosition.getY() + 1.5;
            double z = worldPosition.getZ() + 0.5;
            level.playSound(null, x, y, z, SoundEvents.BELL_BLOCK, SoundSource.BLOCKS, 1.4f, 1.0f);
            cuckooTimerTicks = 100; // 每 5 秒循环敲响一次原版钟声，直到自动排障或玩家点击清除告警
        } else {
            cuckooTimerTicks--;
        }
    }

    private void checkAutoClearFullAlert(ServerLevel level) {
        boolean anyStillFull = false;
        for (BoundMaidEntry entry : boundMaids) {
            Entity e = level.getEntity(entry.maidUuid);
            if (e instanceof EntityMaid maid) {
                MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
                if (data.isAwaitingFullClear()) {
                    if (!WirelessIORouter.isMaidBackpackFull(maid)) {
                        data.setAwaitingFullClear(false);
                        maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
                    } else {
                        anyStillFull = true;
                    }
                } else if (data.hasActiveOrder()
                    && data.getActiveOrder() != null
                    && data.getActiveOrder().kind() == StationTaskOrder.OrderKind.DEPOSIT
                    && WirelessIORouter.isMaidBackpackFull(maid)) {
                    anyStillFull = true;
                }
            }
        }
        if (!anyStillFull) {
            setAlertState(level, AlertState.NONE, "");
        }
    }

    public void refreshFullAlertState(ServerLevel level) {
        if (this.alertState == AlertState.FULL) {
            checkAutoClearFullAlert(level);
        }
    }

    // ==================== 坐垫 BFS 扩容与女仆绑定 ====================

    public void scheduleSeatRescan(ServerLevel level) {
        this.seatRescanPending = true;
    }

    /**
     * 以底层两格（BOTTOM_LEFT + BOTTOM_RIGHT）的外围同一高度水平四向为起点执行 BFS，
     * 兼容机械动力原版 16 色坐垫（装 Create 时）与车万女仆坐垫实体（EntityChair），单站上限 8 座。
     */
    public void rescanSeats(ServerLevel level) {
        BlockState state = getBlockState();
        if (!(state.getBlock() instanceof MaidRestStationBlock)) return;
        Direction facing = state.getValue(MaidRestStationBlock.FACING);
        BlockPos bottomLeft = worldPosition;
        BlockPos bottomRight = MaidRestStationBlock.getPartPos(worldPosition, facing, StationPart.BOTTOM_RIGHT);

        Set<BlockPos> visited = new HashSet<>();
        visited.add(bottomLeft);
        visited.add(bottomRight);

        Deque<BlockPos> queue = new ArrayDeque<>();
        for (BlockPos base : new BlockPos[]{bottomLeft, bottomRight}) {
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                BlockPos nb = base.relative(dir);
                if (visited.add(nb) && isCreateOriginalSeat(level, nb)) {
                    queue.add(nb);
                }
            }
        }

        List<BlockPos> found = new ArrayList<>();
        while (!queue.isEmpty() && found.size() < MAX_SEATS) {
            BlockPos cur = queue.poll();
            StationSeatHelper.claimSeatIfTouhouChair(level, cur);
            found.add(cur.immutable());
            for (Direction dir : Direction.Plane.HORIZONTAL) {
                BlockPos nb = cur.relative(dir);
                if (visited.add(nb) && isCreateOriginalSeat(level, nb)) {
                    queue.add(nb);
                }
            }
        }

        boolean seatsChanged = !found.equals(connectedSeats);
        connectedSeats.clear();
        connectedSeats.addAll(found);

        // 核验所有已绑定女仆的坐垫是否仍在连通集合内；若被敲掉则强制切为休闲模式并保持 Home、解绑注销
        Set<BlockPos> seatSet = new HashSet<>(connectedSeats);
        boolean listChanged = false;
        var it = boundMaids.iterator();
        while (it.hasNext()) {
            BoundMaidEntry entry = it.next();
            EntityMaid maid = StationWarpHelper.findMaidAcrossDimensions(level.getServer(), entry.maidUuid, level);
            if (!seatSet.contains(entry.seatPos)) {
                if (maid != null) {
                    MaidTerminalData td = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
                    if (td.hasActiveOrder() && td.getActiveOrder() != null) {
                        StationTaskOrder ord = td.getActiveOrder();
                        OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_RECALLED);
                        if (ord.jobId() != null) {
                            CreateCompat.releaseSchematicClaims(ord.jobId(), maid.getUUID());
                            cleanupSchematicIfUnused(level, ord.jobId(), ord.targetDimension(), maid.getUUID());
                        }
                    }
                    if (td.hasLoanedArmoryGear() || td.hasStashedOriginalGear()) {
                        CombatSupportService.SelfHealResult heal = CombatSupportService.settleArmoryOnUnbind(
                            level, this, maid, td, CombatSupportService.LOSS_REASON_UNBIND
                        );
                        if (heal.returnedItems() > 0 || heal.lostReleasedCount() > 0) {
                            recordAutoHealedArmoryNotice(maid.getUUID(), maid.getDisplayName().getString(), heal.returnedItems(), heal.lostDetails());
                        }
                    }
                    detachMaidToIdle(maid, Component.translatable("bubble.biocomputer_maid_bridge.seat_removed"));
                }
                it.remove();
                listChanged = true;
                continue;
            }
            if (maid != null) {
                if (!maid.isAlive()) {
                    MaidTerminalData deadData = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
                    if (deadData.hasActiveOrder() && deadData.getActiveOrder() != null) {
                        StationTaskOrder ord = deadData.getActiveOrder();
                        OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_FAILED);
                        if (ord.jobId() != null) {
                            CreateCompat.releaseSchematicClaims(ord.jobId(), maid.getUUID());
                            cleanupSchematicIfUnused(level, ord.jobId(), ord.targetDimension(), maid.getUUID());
                        }
                    }
                    if (deadData.hasLoanedArmoryGear() || deadData.hasStashedOriginalGear()) {
                        CombatSupportService.onMaidDeathRecoverGear(level, maid, deadData);
                    }
                    it.remove();
                    listChanged = true;
                } else {
                    entry.cachedName = maid.getDisplayName().getString();
                    // 若女仆被外部切换到了其他模式，自动从本站注销并结束其活动批次防止串行链死等
                    if (!MaidBridgeExtension.TERMINAL_TASK_UID.equals(maid.getTask().getUid())) {
                        MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
                        if (data.isBound() && worldPosition.equals(data.getStationPos())) {
                            if (data.hasActiveOrder() && data.getActiveOrder() != null) {
                                OrderTracker.markWorkerDone(data.getActiveOrder().batchId(), OrderTracker.STATUS_RECALLED);
                            }
                            if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
                                CombatSupportService.SelfHealResult heal = CombatSupportService.settleArmoryOnUnbind(
                                    level, this, maid, data, CombatSupportService.LOSS_REASON_UNBIND
                                );
                                if (heal.returnedItems() > 0 || heal.lostReleasedCount() > 0) {
                                    recordAutoHealedArmoryNotice(maid.getUUID(), maid.getDisplayName().getString(), heal.returnedItems(), heal.lostDetails());
                                }
                            }
                            data.unbind();
                            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
                        }
                        it.remove();
                        listChanged = true;
                    }
                }
            }
        }

        if (seatsChanged || listChanged) {
            setChanged();
            syncToClients();
        }
    }

    /**
     * 判断给定坐标是否为合法的休息站待命坐垫（装 Create 时兼容机械动力原版 16 色坐垫 + 车万女仆坐垫实体；未装 Create 时识别车万女仆坐垫实体）。
     */
    public static boolean isCreateOriginalSeat(Level level, BlockPos pos) {
        return StationSeatHelper.isValidStationSeat(level, pos);
    }

    public static void detachMaidToIdle(EntityMaid maid, @Nullable Component bubbleMsg) {
        MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
        BlockPos oldSeat = data.getSeatPos();
        if ((data.hasLoanedArmoryGear() || data.hasStashedOriginalGear())
            && maid.level() instanceof ServerLevel sl) {
            ServerLevel stationLevel = data.isBound()
                ? StationWarpHelper.resolveLevel(sl.getServer(), data.getStationDimension())
                : null;
            MaidRestStationBlockEntity station = data.isBound()
                ? StationWarpHelper.resolveStation(sl.getServer(), data.getStationDimension(), data.getStationPos(), true)
                : null;
            CombatSupportService.SelfHealResult heal = CombatSupportService.settleArmoryOnUnbind(
                stationLevel != null ? stationLevel : sl, station, maid, data, CombatSupportService.LOSS_REASON_UNBIND
            );
            if (station != null && (heal.returnedItems() > 0 || heal.lostReleasedCount() > 0)) {
                station.recordAutoHealedArmoryNotice(
                    maid.getUUID(), maid.getDisplayName().getString(), heal.returnedItems(), heal.lostDetails()
                );
            }
        }
        data.unbind();
        maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        if (maid.level() instanceof ServerLevel sl && (maid.isPassenger() || maid.isMaidInSittingPose())) {
            TerminalBehavior.dismountFromSeat(sl, maid, oldSeat, null);
        } else {
            if (maid.isPassenger()) maid.stopRiding();
            maid.setInSittingPose(false);
        }
        maid.setHomeModeEnable(true);
        maid.setTask(TaskManager.getIdleTask());
        if (bubbleMsg != null) {
            maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(bubbleMsg));
        }
    }

    public boolean hasFreeSeat(ServerLevel level) {
        return findFreeSeat(null) != null;
    }

    @Nullable
    public BlockPos findFreeSeat(@Nullable UUID ignoreMaidUuid) {
        Set<BlockPos> occupied = new HashSet<>();
        for (BoundMaidEntry e : boundMaids) {
            if (ignoreMaidUuid == null || !ignoreMaidUuid.equals(e.maidUuid)) {
                occupied.add(e.seatPos);
            }
        }
        for (BlockPos seat : connectedSeats) {
            if (!occupied.contains(seat)) {
                return seat;
            }
        }
        return null;
    }

    /**
     * 女仆尝试入驻本站：分配空坐垫并写入小队花名册。
     */
    @Nullable
    public BlockPos tryBindMaid(ServerLevel level, EntityMaid maid) {
        if (!maid.isHomeModeEnable()) return null;
        if (!canOperatorAccess(maid.getOwnerUUID())) return null;

        for (BoundMaidEntry e : boundMaids) {
            if (e.maidUuid.equals(maid.getUUID())) {
                e.cachedName = maid.getDisplayName().getString();
                return e.seatPos;
            }
        }
        rescanSeats(level);
        BlockPos freeSeat = findFreeSeat(maid.getUUID());
        if (freeSeat == null) return null;

        boundMaids.add(new BoundMaidEntry(maid.getUUID(), freeSeat, maid.getDisplayName().getString()));
        MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
        data.bind(level.dimension().location(), worldPosition, freeSeat);
        maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        // 把小家限制中心与 SchedulePos.workPos 同步到坐垫，确保待命时不乱跑
        maid.getSchedulePos().setWorkPos(freeSeat);
        maid.getSchedulePos().setDimension(level.dimension().location());
        maid.restrictTo(freeSeat, 32);

        setChanged();
        syncToClients();
        return freeSeat;
    }

    public void unbindMaid(UUID maidUuid) {
        if (boundMaids.removeIf(e -> e.maidUuid.equals(maidUuid))) {
            setChanged();
            syncToClients();
        }
    }

    // ==================== 队列、派单与召回 ====================

    public record EnqueueResult(boolean accepted, @Nullable UUID effectiveBatchId, boolean deduplicated) {}

    public boolean enqueueOrder(ServerLevel level, StationTaskOrder order) {
        return enqueueOrderWithResult(level, order).accepted();
    }

    /**
     * 入队并返回实际生效的批次 ID，确保串行任务链在命中去重或空包忽略时绝不依赖幽灵批次造成永久死等：
     * - 忽略空包卸货单：结束新批次并返 effectiveBatchId=null；
     * - 命中队内/在途等价订单：结束冗余新批次并返既有订单的真实 batchId；
     * - 队列已满：返 accepted=false；
     * - 正常入队：返 order.batchId()。
     */
    public EnqueueResult enqueueOrderWithResult(ServerLevel level, StationTaskOrder order) {
        // 0. 主动卸货智能防堵：若当前既无女仆在外出作业，也无任何女仆带有可卸货物品，直接忽略这条空包卸货单，避免堵死队列
        if (order.kind() == StationTaskOrder.OrderKind.DEPOSIT
            && !hasAnyBusyMaid(level)
            && !anyBoundMaidHasDepositableItem(level, order.ioTag())) {
            OrderTracker.markWorkerDone(order.batchId(), OrderTracker.STATUS_DONE);
            return new EnqueueResult(true, null, false);
        }
        // 1. 队内去重：队列里已有完全等价的任务就不重复入队，但把依赖重定向到既有任务批次
        for (StationTaskOrder existing : taskQueue) {
            if (order.isEquivalentTo(existing)) {
                if (order.batchId() != null && !order.batchId().equals(existing.batchId())) {
                    OrderTracker.markWorkerDone(order.batchId(), OrderTracker.STATUS_DONE);
                }
                return new EnqueueResult(true, existing.batchId(), true);
            }
        }
        // 2. 在途去重：小队里已有女仆正在执行完全等价的任务，不重复派出第二只女仆抢同一块地
        for (BoundMaidEntry entry : boundMaids) {
            EntityMaid maid = StationWarpHelper.findMaidAcrossDimensions(level.getServer(), entry.maidUuid, level);
            if (maid != null && maid.isAlive()) {
                MaidTerminalData td = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
                if (td.hasActiveOrder() && td.getActiveOrder() != null && order.isEquivalentTo(td.getActiveOrder())) {
                    UUID existingBatch = td.getActiveOrder().batchId();
                    if (order.batchId() != null && !order.batchId().equals(existingBatch)) {
                        OrderTracker.markWorkerDone(order.batchId(), OrderTracker.STATUS_DONE);
                    }
                    return new EnqueueResult(true, existingBatch, true);
                }
            }
        }
        if (taskQueue.size() >= MAX_QUEUE_SIZE) {
            return new EnqueueResult(false, null, false);
        }
        taskQueue.addLast(order);
        setChanged();
        tryDispatchQueuedOrder(level);
        syncToClients();
        return new EnqueueResult(true, order.batchId(), false);
    }

    /**
     * 全站广播卸货：
     * 找出所有当前空闲（含处于 awaitingFullClear 满包告警的待命女仆）且身上确实带有符合规则可卸货物品的女仆，
     * 逐一派发卸货（避免只派给 1 名空包女仆空跑，并让满包告警女仆在卸货后自动解除告警）。
     */
    public int dispatchDepositForAllWithItems(ServerLevel level, StationTaskOrder baseOrder) {
        List<EntityMaid> allIdle = collectIdleWorkingMaids(level, true);
        int dispatched = 0;
        for (EntityMaid maid : allIdle) {
            if (!WirelessIORouter.hasDepositableItem(level, this, maid, baseOrder.ioTag())) {
                continue;
            }
            UUID batchId = OrderTracker.startBatch(baseOrder.sourceComputerKey(), 1);
            dispatchOrderToMaid(level, maid, baseOrder.withBatchAndJob(batchId, null));
            dispatched++;
        }
        if (dispatched > 0) {
            setChanged();
            syncToClients();
        }
        return dispatched;
    }

    /**
     * 蓝图建造派单（单女仆稳定施工版）：
     * 固定只派出 1 名女仆承建同一张蓝图，避免多女仆卡清场与互抢材料导致的误报缺料。
     */
    public int enqueueCollaborativeSchematicBuild(ServerLevel level, StationTaskOrder baseOrder, UUID jobId) {
        int recruitCount = 1;
        UUID batchId = OrderTracker.startBatch(baseOrder.sourceComputerKey(), recruitCount);
        if (taskQueue.size() >= MAX_QUEUE_SIZE) {
            OrderTracker.markWorkerDone(batchId, OrderTracker.STATUS_RECALLED);
            return 0;
        }
        taskQueue.addLast(baseOrder.withBatchAndJob(batchId, jobId));
        setChanged();
        tryDispatchQueuedOrder(level);
        syncToClients();
        return recruitCount;
    }

    /**
     * 检查某批次是否仍在休息站队列中或正在由任何绑定女仆执行（即使存档刚重载、OrderTracker 内存已清空也能准确识别，防止并发抢跑）。
     */
    private boolean isBatchActiveInStation(ServerLevel level, @Nullable UUID batchId) {
        if (batchId == null) return false;
        for (StationTaskOrder q : taskQueue) {
            if (batchId.equals(q.batchId())) return true;
        }
        for (BoundMaidEntry entry : boundMaids) {
            EntityMaid maid = StationWarpHelper.findMaidAcrossDimensions(level.getServer(), entry.maidUuid, level);
            if (maid != null && maid.isAlive()) {
                MaidTerminalData td = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
                if (td.hasActiveOrder() && td.getActiveOrder() != null && batchId.equals(td.getActiveOrder().batchId())) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isDependencyWaiting(ServerLevel level, @Nullable UUID depBatchId) {
        if (depBatchId == null) return false;
        if (isBatchActiveInStation(level, depBatchId)) return true;
        return !OrderTracker.isBatchDone(depBatchId);
    }

    private boolean isDependencyAborted(@Nullable UUID depBatchId) {
        if (depBatchId == null) return false;
        String outcome = OrderTracker.getBatchOutcome(depBatchId);
        return OrderTracker.STATUS_RECALLED.equals(outcome) || OrderTracker.STATUS_FAILED.equals(outcome);
    }

    /**
     * 非阻塞队列派单：
     * 按 FIFO 顺序逐条检查队列，若队头任务暂时没有符合工具/条件的空闲女仆，跳过它继续匹配后续任务（彻底消除队头死锁）；
     * 同时若队内存在「主动卸货」单且此时没有任何女仆在外出作业、也没有任何女仆有可卸货物品，自动清理该冗余空单。
     */
    private void tryDispatchQueuedOrder(ServerLevel level) {
        if (taskQueue.isEmpty()) return;

        List<EntityMaid> allIdle = collectIdleWorkingMaids(level);
        boolean anyBusy = hasAnyBusyMaid(level);
        boolean changed = false;

        var it = taskQueue.iterator();
        while (it.hasNext()) {
            StationTaskOrder candidateOrder = it.next();

            // 串行任务链检查：必须等前序批次在站内和 OrderTracker 双重确认彻底完工后才派发；
            // 若前序批次失败（FAILED）或被召回（RECALLED），级联中止整条后续链防止在失败现场误操作。
            if (candidateOrder.dependsOnBatchId() != null) {
                if (isDependencyWaiting(level, candidateOrder.dependsOnBatchId())) {
                    continue;
                }
                if (isDependencyAborted(candidateOrder.dependsOnBatchId())) {
                    OrderTracker.markWorkerDone(candidateOrder.batchId(), OrderTracker.STATUS_RECALLED);
                    it.remove();
                    changed = true;
                    continue;
                }
            }

            // 清理已失去意义的空包卸货单（例如紧跟在派遣后面的卸货单，等作业女仆完工自动卸货后已无货可卸）
            if (candidateOrder.kind() == StationTaskOrder.OrderKind.DEPOSIT
                && !anyBusy
                && !anyBoundMaidHasDepositableItem(level, candidateOrder.ioTag())) {
                it.remove();
                changed = true;
                continue;
            }

            if (allIdle.isEmpty()) continue;

            List<EntityMaid> qualified = new ArrayList<>();
            for (EntityMaid m : allIdle) {
                if (isMaidQualifiedForOrder(level, m, candidateOrder)) {
                    qualified.add(m);
                }
            }
            if (qualified.isEmpty()) {
                // 不阻塞后续任务，继续检查队列中的下一条！
                continue;
            }

            EntityMaid chosen = selectMaidByPolicy(level, qualified);
            if (chosen == null) continue;

            it.remove();
            allIdle.remove(chosen);
            dispatchOrderToMaid(level, chosen, candidateOrder);
            anyBusy = true;
            changed = true;
        }

        if (changed) {
            setChanged();
            syncToClients();
        }
    }

    private void dispatchOrderToMaid(ServerLevel level, EntityMaid chosen, StationTaskOrder order) {
        // 若目标任务支持从背包自动装备所需工具到主手（如剪刀/鱼竿/火把），立即触发
        if (order.kind() == StationTaskOrder.OrderKind.MAID_TASK) {
            MaidBridgeTaskRegistry.resolve(order.modeKey(), order.externalTaskId())
                .flatMap(MaidBridgeTaskRegistry::resolveMaidTask)
                .ifPresent(task -> task.onFunctionCallSwitch(chosen));
        }

        MaidTerminalData data = chosen.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
        data.setStationDimension(level.dimension().location());
        boolean hasTool = !chosen.getMainHandItem().isEmpty();
        data.startOrder(order, level.getGameTime(), hasTool);
        chosen.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        TerminalBehavior.dismountFromSeat(level, chosen, data.getSeatPos(), order.targetPos());

        // 若目标在不同维度、超距 (>80 格) 或隔未加载区块，且本站已插「隙间跃迁升级」，直接隙间跃迁部署到目标安全落点
        boolean isDirectIoOnly = (order.kind() == StationTaskOrder.OrderKind.DEPOSIT
            || order.kind() == StationTaskOrder.OrderKind.WITHDRAW
            || order.kind() == StationTaskOrder.OrderKind.COURIER_SORT);
        EntityMaid activeMaid = chosen;
        if (!isDirectIoOnly && hasWarpDispatchUpgrade()) {
            ServerLevel targetLevel = StationWarpHelper.resolveLevel(
                level.getServer(), order.resolveTargetDimension(level.dimension().location())
            );
            if (targetLevel != null && StationWarpHelper.shouldWarpToTarget(level, chosen, targetLevel, order.targetPos())) {
                activeMaid = StationWarpHelper.warpMaid(chosen, targetLevel, order.targetPos());
            }
        }

        // 出发瞬间把 SchedulePos.workPos 移到女仆脚下，防止 SchedulePos.tick(每40刻) 把她用紫粒子拉回坐垫
        activeMaid.getSchedulePos().setDimension(activeMaid.level().dimension().location());
        activeMaid.getSchedulePos().setWorkPos(activeMaid.blockPosition());
        activeMaid.restrictTo(activeMaid.blockPosition(), 32);
        activeMaid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
            Component.translatable("bubble.biocomputer_maid_bridge.order_accepted")
        ));

        // 若此前是无法到达或缺少物资告警，成功派单时自动解除
        if (alertState == AlertState.UNREACHABLE || alertState == AlertState.MISSING_SUPPLY) {
            setAlertState(level, AlertState.NONE, "");
        }
    }

    private boolean hasAnyBusyMaid(ServerLevel level) {
        for (BoundMaidEntry entry : boundMaids) {
            EntityMaid maid = StationWarpHelper.findMaidAcrossDimensions(level.getServer(), entry.maidUuid, level);
            if (maid != null && maid.isAlive()) {
                MaidTerminalData td = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
                if (td.hasActiveOrder()) return true;
            }
        }
        return false;
    }

    private boolean anyBoundMaidHasDepositableItem(ServerLevel level, String ioTag) {
        for (BoundMaidEntry entry : boundMaids) {
            Entity e = level.getEntity(entry.maidUuid);
            if (e instanceof EntityMaid maid && maid.isAlive()) {
                if (WirelessIORouter.hasDepositableItem(level, this, maid, ioTag)) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean hasOtherWorkerOrQueuedForJob(ServerLevel stationLevel, @Nullable UUID jobId, @Nullable UUID excludeMaidUuid) {
        if (jobId == null) return false;
        for (StationTaskOrder ord : taskQueue) {
            if (jobId.equals(ord.jobId())) return true;
        }
        for (BoundMaidEntry entry : boundMaids) {
            if (excludeMaidUuid != null && excludeMaidUuid.equals(entry.maidUuid)) continue;
            EntityMaid m = StationWarpHelper.findMaidAcrossDimensions(stationLevel.getServer(), entry.maidUuid, stationLevel);
            if (m != null && m.isAlive()) {
                MaidTerminalData td = m.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
                if (td.hasActiveOrder() && td.getActiveOrder() != null && jobId.equals(td.getActiveOrder().jobId())) {
                    return true;
                }
            }
        }
        return false;
    }

    private void cleanupSchematicIfUnused(ServerLevel stationLevel, @Nullable UUID jobId, @Nullable net.minecraft.resources.ResourceLocation targetDim, @Nullable UUID excludeMaidUuid) {
        if (jobId == null) return;
        if (!hasOtherWorkerOrQueuedForJob(stationLevel, jobId, excludeMaidUuid)) {
            ServerLevel targetLvl = StationWarpHelper.resolveLevel(stationLevel.getServer(), targetDim);
            CreateCompat.cleanupSchematicSession(targetLvl != null ? targetLvl : stationLevel, jobId);
        }
    }

    public void cancelQueuedOrder(int index) {
        if (index < 0 || index >= taskQueue.size()) return;
        int cur = 0;
        var it = taskQueue.iterator();
        while (it.hasNext()) {
            StationTaskOrder ord = it.next();
            if (cur == index) {
                OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_RECALLED);
                it.remove();
                if (ord.jobId() != null && this.level instanceof ServerLevel sl) {
                    cleanupSchematicIfUnused(sl, ord.jobId(), ord.targetDimension(), null);
                }
                setChanged();
                syncToClients();
                return;
            }
            cur++;
        }
    }

    public void clearTaskQueue() {
        if (!taskQueue.isEmpty()) {
            List<StationTaskOrder> removed = new ArrayList<>(taskQueue);
            taskQueue.clear();
            for (StationTaskOrder ord : removed) {
                OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_RECALLED);
                if (ord.jobId() != null && this.level instanceof ServerLevel sl) {
                    cleanupSchematicIfUnused(sl, ord.jobId(), ord.targetDimension(), null);
                }
            }
            setChanged();
            syncToClients();
        }
    }

    private String computeOrderWaitReason(ServerLevel level, StationTaskOrder order, List<EntityMaid> allIdle, boolean anyBusy) {
        if (order.dependsOnBatchId() != null && isDependencyWaiting(level, order.dependsOnBatchId())) {
            return "waiting_dep";
        }
        if (allIdle.isEmpty()) {
            if (anyBusy) return "busy";
            boolean anyLoaded = false;
            for (BoundMaidEntry entry : boundMaids) {
                Entity e = level.getEntity(entry.maidUuid);
                if (e instanceof EntityMaid m && m.isAlive()) {
                    anyLoaded = true;
                    if (m.getScheduleDetail() != Activity.WORK) return "off_duty";
                }
            }
            return anyLoaded ? "busy" : "no_maid";
        }
        for (EntityMaid m : allIdle) {
            if (isMaidQualifiedForOrder(level, m, order)) {
                return "ready";
            }
        }
        if (order.kind() == StationTaskOrder.OrderKind.DEPOSIT) {
            return "empty_bag";
        }
        return "no_tool";
    }

    /**
     * 校验女仆是否具备执行某条任务的基础工具/物品条件：
     * - 剪羊毛/挤奶/插火把/钓鱼/铲雪/采蜜要求主手或背包有对应工具；
     * - 主动卸货要求背包里确实有符合隙间规则的可卸货物品，避免空包女仆白跑一趟。
     */
    private boolean isMaidQualifiedForOrder(ServerLevel level, EntityMaid maid, StationTaskOrder order) {
        if (order.kind() == StationTaskOrder.OrderKind.DEPOSIT) {
            return WirelessIORouter.hasDepositableItem(level, this, maid, order.ioTag());
        }
        if (order.kind() != StationTaskOrder.OrderKind.MAID_TASK) return true;
        var specOpt = MaidBridgeTaskRegistry.resolve(order.modeKey(), order.externalTaskId());
        if (specOpt.isEmpty()) return true;
        var spec = specOpt.get();
        var taskOpt = MaidBridgeTaskRegistry.resolveMaidTask(spec);
        if (taskOpt.isPresent()) {
            IMaidTask task = taskOpt.get();
            if (!task.isEnable(maid)) return false;
        }
        String alias = spec.alias();
        return switch (alias) {
            case "shears" -> maidHasMatchingItem(maid, st -> st.getItem() instanceof ShearsItem || st.canPerformAction(ItemAbilities.SHEARS_HARVEST));
            case "milk" -> maidHasMatchingItem(maid, st -> st.is(Items.BUCKET));
            case "torch" -> maidHasMatchingItem(maid, st -> st.is(Items.TORCH));
            case "fishing" -> maidHasMatchingItem(maid, st -> st.getItem() instanceof FishingRodItem);
            case "snow" -> maidHasMatchingItem(maid, st -> st.getItem() instanceof ShovelItem);
            case "honey" -> maidHasMatchingItem(maid, st -> st.getItem() instanceof ShearsItem || st.is(Items.GLASS_BOTTLE));
            default -> true;
        };
    }

    private static boolean maidHasMatchingItem(EntityMaid maid, java.util.function.Predicate<ItemStack> pred) {
        if (pred.test(maid.getMainHandItem()) || pred.test(maid.getOffhandItem())) return true;
        IItemHandler bp = maid.getAvailableBackpackInv();
        for (int i = 0; i < bp.getSlots(); i++) {
            ItemStack st = bp.getStackInSlot(i);
            if (!st.isEmpty() && pred.test(st)) return true;
        }
        return false;
    }

    private List<EntityMaid> collectIdleWorkingMaids(ServerLevel level) {
        return collectIdleWorkingMaids(level, false);
    }

    private List<EntityMaid> collectIdleWorkingMaids(ServerLevel level, boolean includeAwaitingFullClear) {
        List<EntityMaid> list = new ArrayList<>();
        for (BoundMaidEntry entry : boundMaids) {
            Entity e = level.getEntity(entry.maidUuid);
            if (!(e instanceof EntityMaid maid) || !maid.isAlive()) continue;
            if (!MaidBridgeExtension.TERMINAL_TASK_UID.equals(maid.getTask().getUid())) continue;
            if (!maid.isHomeModeEnable()) continue;
            // 严格遵守女仆日程表：仅工作时间（Activity.WORK）接受派单
            if (maid.getScheduleDetail() != Activity.WORK) continue;

            MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
            if (!data.hasActiveOrder() && (includeAwaitingFullClear || !data.isAwaitingFullClear())) {
                list.add(maid);
            }
        }
        return list;
    }

    @Nullable
    private EntityMaid selectMaidByPolicy(ServerLevel level, List<EntityMaid> idleCandidates) {
        if (idleCandidates.isEmpty()) return null;
        return switch (dispatchPolicy) {
            case PRIORITY_ORDER -> idleCandidates.getFirst();
            case RANDOM -> idleCandidates.get(level.random.nextInt(idleCandidates.size()));
            case ROUND_ROBIN -> {
                // 从 roundRobinCursor 开始绕 boundMaids 一圈找第一个空闲候选者
                int n = boundMaids.size();
                if (n == 0) yield idleCandidates.getFirst();
                Set<UUID> idleIds = new HashSet<>();
                for (EntityMaid m : idleCandidates) idleIds.add(m.getUUID());
                for (int offset = 0; offset < n; offset++) {
                    int idx = (roundRobinCursor + offset) % n;
                    UUID id = boundMaids.get(idx).maidUuid;
                    if (idleIds.contains(id)) {
                        roundRobinCursor = (idx + 1) % n;
                        for (EntityMaid m : idleCandidates) {
                            if (m.getUUID().equals(id)) yield m;
                        }
                    }
                }
                yield idleCandidates.getFirst();
            }
        };
    }

    public int getIdleWorkingMaidCount(ServerLevel level) {
        return collectIdleWorkingMaids(level).size();
    }

    public int recallMaids(ServerLevel level, @Nullable String modeFilter) {
        String filter = modeFilter == null ? "" : modeFilter.trim();
        int recalled = 0;

        // 同步清理排队中的对应任务
        if (filter.isEmpty()) {
            List<StationTaskOrder> removed = new ArrayList<>(taskQueue);
            taskQueue.clear();
            for (StationTaskOrder ord : removed) {
                OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_RECALLED);
                if (ord.jobId() != null) {
                    ServerLevel targetLvl = StationWarpHelper.resolveLevel(level.getServer(), ord.targetDimension());
                    CreateCompat.cleanupSchematicSession(targetLvl != null ? targetLvl : level, ord.jobId());
                }
            }
        } else {
            taskQueue.removeIf(o -> {
                boolean match = filter.equalsIgnoreCase(o.modeKey())
                    || (o.externalTaskId() != null && filter.equalsIgnoreCase(o.externalTaskId().toString()));
                if (match) {
                    OrderTracker.markWorkerDone(o.batchId(), OrderTracker.STATUS_RECALLED);
                    if (o.jobId() != null) {
                        ServerLevel targetLvl = StationWarpHelper.resolveLevel(level.getServer(), o.targetDimension());
                        CreateCompat.cleanupSchematicSession(targetLvl != null ? targetLvl : level, o.jobId());
                    }
                }
                return match;
            });
        }

        for (BoundMaidEntry entry : boundMaids) {
            EntityMaid maid = StationWarpHelper.findMaidAcrossDimensions(level.getServer(), entry.maidUuid, level);
            if (maid == null) continue;
            MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
            if (!data.hasActiveOrder()) continue;
            StationTaskOrder ord = data.getActiveOrder();
            if (!filter.isEmpty()) {
                boolean match = filter.equalsIgnoreCase(ord.modeKey())
                    || (ord.externalTaskId() != null && filter.equalsIgnoreCase(ord.externalTaskId().toString()))
                    || filter.equalsIgnoreCase(ord.kind().name());
                if (!match) continue;
            }
            if (ord != null) {
                OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_RECALLED);
                if (ord.jobId() != null) {
                    ServerLevel targetLvl = StationWarpHelper.resolveLevel(level.getServer(), ord.targetDimension());
                    CreateCompat.cleanupSchematicSession(targetLvl != null ? targetLvl : level, ord.jobId());
                }
            }
            boolean wasCombatSupport = data.isInCombatSupport()
                || (ord != null && ord.kind() == StationTaskOrder.OrderKind.COMBAT_SUPPORT);
            if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
                CombatSupportService.SelfHealResult heal = CombatSupportService.selfHealResidualArmoryLedger(
                    level, this, maid, data, CombatSupportService.LOSS_REASON_MISSING_ON_MAID
                );
                if (heal.lostReleasedCount() > 0) {
                    recordAutoHealedArmoryNotice(maid.getUUID(), maid.getDisplayName().getString(), 0, heal.lostDetails());
                }
            }
            depositRecalledMaidItems(level, maid, ord, wasCombatSupport);
            data.clearOrder();
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
            EntityMaid returnedMaid = maid;
            if (!maid.level().dimension().equals(level.dimension())
                || (data.getSeatPos() != null && maid.distanceToSqr(data.getSeatPos().getX() + 0.5, data.getSeatPos().getY() + 0.5, data.getSeatPos().getZ() + 0.5) > 9.0)) {
                returnedMaid = StationWarpHelper.warpMaidHomeToSeat(maid, data);
            }
            returnedMaid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                Component.translatable("bubble.biocomputer_maid_bridge.recalled")
            ));
            recalled++;
        }
        setChanged();
        syncToClients();
        return recalled;
    }

    public boolean isMaidBound(@Nullable UUID maidUuid) {
        if (maidUuid == null) return false;
        for (BoundMaidEntry e : boundMaids) {
            if (e.maidUuid.equals(maidUuid)) return true;
        }
        return false;
    }

    public void recallSingleMaid(ServerLevel level, UUID maidUuid) {
        if (!isMaidBound(maidUuid)) return;
        EntityMaid maid = StationWarpHelper.findMaidAcrossDimensions(level.getServer(), maidUuid, level);
        if (maid != null) {
            MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
            if (data.hasActiveOrder()) {
                StationTaskOrder ord = data.getActiveOrder();
                if (ord != null) {
                    OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_RECALLED);
                    if (ord.jobId() != null) {
                        CreateCompat.releaseSchematicClaims(ord.jobId(), maid.getUUID());
                        cleanupSchematicIfUnused(level, ord.jobId(), ord.targetDimension(), maid.getUUID());
                    }
                }
                boolean wasCombatSupport = data.isInCombatSupport()
                    || (ord != null && ord.kind() == StationTaskOrder.OrderKind.COMBAT_SUPPORT);
                if (data.hasLoanedArmoryGear() || data.hasStashedOriginalGear()) {
                    CombatSupportService.SelfHealResult heal = CombatSupportService.selfHealResidualArmoryLedger(
                        level, this, maid, data, CombatSupportService.LOSS_REASON_MISSING_ON_MAID
                    );
                    if (heal.lostReleasedCount() > 0) {
                        recordAutoHealedArmoryNotice(maid.getUUID(), maid.getDisplayName().getString(), 0, heal.lostDetails());
                    }
                }
                depositRecalledMaidItems(level, maid, ord, wasCombatSupport);
                data.clearOrder();
                maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
                EntityMaid returnedMaid = maid;
                if (!maid.level().dimension().equals(level.dimension())
                    || (data.getSeatPos() != null && maid.distanceToSqr(data.getSeatPos().getX() + 0.5, data.getSeatPos().getY() + 0.5, data.getSeatPos().getZ() + 0.5) > 9.0)) {
                    returnedMaid = StationWarpHelper.warpMaidHomeToSeat(maid, data);
                }
                returnedMaid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                    Component.translatable("bubble.biocomputer_maid_bridge.recalled")
                ));
            }
        }
        setChanged();
        syncToClients();
    }

    /**
     * 紧急召回 / 单人召回时的统一安全卸货：
     * 必须在 {@code returnGearAndRestore} 之后、{@code data.clearOrder()} 之前调用，
     * 以保留 {@code ord.operatorId()} 通过容器访问权限校验。
     */
    private void depositRecalledMaidItems(
        ServerLevel level,
        EntityMaid maid,
        @Nullable StationTaskOrder ord,
        boolean wasCombatSupport
    ) {
        String srcKey = ord != null ? ord.sourceComputerKey() : null;
        boolean isBackpackCourierOrder = ord != null
            && ord.kind() == StationTaskOrder.OrderKind.COURIER_SORT
            && (com.lingsan1225.maiddispatch.maid.jobs.CourierSortJob.MODE_BACKPACK_RESTOCK.equalsIgnoreCase(ord.modeKey())
                || com.lingsan1225.maiddispatch.maid.jobs.CourierSortJob.MODE_BACKPACK_COLLECT.equalsIgnoreCase(ord.modeKey()));
        if (isBackpackCourierOrder) {
            List<WirelessIORouter.MatchedIO> baseIos = WirelessIORouter.resolveNonBackpackStorageIOs(this, true, "", ord.operatorId());
            if (!baseIos.isEmpty()) {
                WirelessIORouter.depositToSpecificIOs(level, this, maid, baseIos, srcKey, null, 0, false);
            }
            WirelessIORouter.depositIntoWorkspacePublicStorage(level, this, maid, null, 0);
            return;
        }

        String orderTag = (!wasCombatSupport && ord != null && ord.ioTag() != null) ? ord.ioTag().trim() : "";
        if (!orderTag.isEmpty()) {
            WirelessIORouter.depositByStationIO(level, this, maid, orderTag, srcKey);
        }
        WirelessIORouter.depositByStationIO(level, this, maid, "", srcKey);
    }

    // ==================== Phase 5：开关式「女仆支援（武装空降）」 ====================

    public record CombatSupportDeployResult(
        int deployedCount,
        int totalEquippedSlots,
        boolean ammoShortage,
        int totalAmmoNeeded,
        int totalAmmoAvailable,
        int recoveredLegacyCount,
        int lostReleasedCount,
        int unreturnedOnMaidCount,
        String zeroEquipReason,
        String failureReason,
        @Nullable Component zeroEquipReasonComponent,
        @Nullable Component lostDetailsSummaryComponent,
        @Nullable Component unreturnedDetailsSummaryComponent,
        @Nullable Component failureReasonComponent
    ) {
        public static CombatSupportDeployResult failed(Component reason) {
            Component safe = reason == null ? Component.empty() : reason;
            return new CombatSupportDeployResult(
                0, 0, false, 0, 0, 0, 0, 0,
                "", safe.getString(),
                null, null, null, safe
            );
        }

        public static CombatSupportDeployResult failed(String reason) {
            String safe = reason == null ? "" : reason;
            return new CombatSupportDeployResult(
                0, 0, false, 0, 0, 0, 0, 0,
                "", safe,
                null, null, null, Component.literal(safe)
            );
        }
    }

    public record CombatSupportWithdrawResult(
        int recalledCount,
        int totalReturnedItems,
        int totalDepositedLoot,
        int lostCount,
        int unreturnedCount,
        Component lostDetailsSummaryComponent,
        Component unreturnedDetailsSummaryComponent
    ) {}

    /**
     * 记录一次后台首刻自愈/退场结算产生的遗留军械回收或遗失审计摘要，
     * 便于玩家下次呼叫「女仆支援」时收到清晰的一次性回执。
     */
    public void recordAutoHealedArmoryNotice(
        @Nullable UUID maidUuid,
        @Nullable String maidName,
        int recoveredCount,
        @Nullable List<String> lostDetails
    ) {
        List<String> cleanLost = lostDetails == null ? List.of() : lostDetails.stream()
            .filter(s -> s != null && !s.isBlank())
            .toList();
        if (recoveredCount <= 0 && cleanLost.isEmpty()) return;

        UUID id = maidUuid != null ? maidUuid : new UUID(0L, 0L);
        String name = (maidName == null || maidName.isBlank()) ? "女仆" : maidName;
        pendingArmoryHealNotices.add(new PendingArmoryHealNotice(id, name, Math.max(0, recoveredCount), List.copyOf(cleanLost)));
        while (pendingArmoryHealNotices.size() > MAX_PENDING_ARMORY_HEAL_NOTICES) {
            pendingArmoryHealNotices.remove(0);
        }
        setChanged();
        syncToClients();
    }

    private static String truncateAlertDetail(String text) {
        if (text == null) return "";
        return text.length() <= 96 ? text : (text.substring(0, 95) + "…");
    }

    private static String serializeAlertDetailComponent(HolderLookup.Provider registries, @Nullable Component detail) {
        if (detail == null) return "";
        try {
            String json = Component.Serializer.toJson(detail, registries);
            if (json.length() <= MAX_ALERT_DETAIL_JSON_LEN) {
                return json;
            }
            return Component.Serializer.toJson(Component.literal(truncateAlertDetail(detail.getString())), registries);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static Component buildArmoryAlertDetailComponent(
        int lostCount,
        Component lostSummaryComp,
        int unreturnedCount,
        Component unreturnedSummaryComp
    ) {
        if (lostCount > 0 && unreturnedCount > 0) {
            return Component.translatable(
                "message.biocomputer_maid_bridge.alert.armory_both",
                lostSummaryComp, unreturnedSummaryComp
            );
        }
        if (lostCount > 0) {
            return Component.translatable(
                "message.biocomputer_maid_bridge.alert.armory_lost",
                lostSummaryComp
            );
        }
        return Component.translatable(
            "message.biocomputer_maid_bridge.alert.armory_unreturned",
            unreturnedSummaryComp
        );
    }

    public int getActiveCombatSupportCount(ServerLevel level) {
        int count = 0;
        for (BoundMaidEntry entry : boundMaids) {
            EntityMaid maid = StationWarpHelper.findMaidAcrossDimensions(level.getServer(), entry.maidUuid, level);
            if (maid == null || !maid.isAlive()) continue;
            MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
            if (data.isInCombatSupport() || (data.hasActiveOrder() && data.getActiveOrder() != null
                && data.getActiveOrder().kind() == StationTaskOrder.OrderKind.COMBAT_SUPPORT)) {
                count++;
            }
        }
        return count;
    }

    public CombatSupportDeployResult deployCombatSupport(ServerLevel stationLevel, ServerPlayer player, String stationKey) {
        if (!hasWarpDispatchUpgrade()) {
            return CombatSupportDeployResult.failed(
                Component.translatable("message.biocomputer_maid_bridge.support.need_warp_upgrade")
            );
        }
        List<EntityMaid> idleCandidates = new ArrayList<>(collectIdleWorkingMaids(stationLevel));
        int want = Math.max(1, Math.min(4, supportCount));
        List<EntityMaid> selectedMaids = new ArrayList<>();
        for (int i = 0; i < want && !idleCandidates.isEmpty(); i++) {
            EntityMaid chosen = selectMaidByPolicy(stationLevel, idleCandidates);
            if (chosen == null) break;
            idleCandidates.remove(chosen);
            selectedMaids.add(chosen);
        }
        if (selectedMaids.isEmpty()) {
            return CombatSupportDeployResult.failed(
                Component.translatable("message.biocomputer_maid_bridge.support.no_idle_maid")
            );
        }

        String activeMode = getSupportCombatMode();
        int perMaidTargetAmmo = getSupportAmmoCount(activeMode);
        int deployNum = selectedMaids.size();
        int totalAmmoNeeded = CombatSupportService.modeNeedsAmmo(activeMode) ? (perMaidTargetAmmo * deployNum) : 0;
        int totalAmmoAvailable = totalAmmoNeeded > 0
            ? CombatSupportService.countAvailableAmmoForMode(stationLevel, this, activeMode)
            : 0;
        boolean ammoShortage = totalAmmoNeeded > 0 && totalAmmoAvailable < totalAmmoNeeded;
        int baseQuota = ammoShortage ? (totalAmmoAvailable / deployNum) : perMaidTargetAmmo;
        int remQuota = ammoShortage ? (totalAmmoAvailable % deployNum) : 0;

        int deployed = 0;
        int totalEquipped = 0;
        int totalRecovered = 0;
        int totalLostReleased = 0;
        int totalUnreturnedOnMaid = 0;
        int armoryUnavailableCount = 0;
        List<Component> allLostDetailComponents = new ArrayList<>();
        List<Component> allUnreturnedDetailComponents = new ArrayList<>();

        ServerLevel playerLevel = player.serverLevel();
        // P1 #4：空降前先核验玩家周边存在安全实心落脚点，防止在飞行/岩浆/虚空上方呼叫支援把女仆传进危险位置
        BlockPos verifiedDropPos = StationWarpHelper.findSafeWarpPos(playerLevel, player.blockPosition());
        if (verifiedDropPos == null) {
            Component unsafeComp = Component.translatable("message.biocomputer_maid_bridge.support.unsafe_drop_pos");
            player.displayClientMessage(
                Component.translatable("message.biocomputer_maid_bridge.support.action_error", unsafeComp), true
            );
            return CombatSupportDeployResult.failed(unsafeComp);
        }

        // 合并消费此前后台首刻自愈留存的一次性旧账提示，避免存档刚加载完成自愈后玩家毫不知情
        if (!pendingArmoryHealNotices.isEmpty()) {
            for (PendingArmoryHealNotice notice : pendingArmoryHealNotices) {
                totalRecovered += notice.recoveredCount();
                Component noticeMaidComp = (notice.maidName() == null || notice.maidName().isBlank() || "女仆".equals(notice.maidName()))
                    ? Component.translatable("message.biocomputer_maid_bridge.default_maid_name")
                    : Component.literal(notice.maidName());
                for (String lostItem : notice.lostDetails()) {
                    allLostDetailComponents.add(StationMessages.maidDetailEntry(noticeMaidComp, Component.literal(lostItem)));
                    totalLostReleased++;
                }
            }
            pendingArmoryHealNotices.clear();
        }

        for (int i = 0; i < selectedMaids.size(); i++) {
            EntityMaid chosen = selectedMaids.get(i);
            int thisQuota = ammoShortage ? (baseQuota + (i < remQuota ? 1 : 0)) : perMaidTargetAmmo;

            MaidTerminalData data = chosen.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
            data.setStationDimension(stationLevel.dimension().location());
            // 先在休息站穿戴军械库装备（按均分后弹药配额领取），同步完成遗留旧账回收/遗失审计并暂存原工程工具
            CombatSupportService.EquipArmoryResult eqRes = CombatSupportService.equipFromArmoryDetailed(
                stationLevel, this, chosen, data, thisQuota
            );
            Component maidNameComp = chosen.getDisplayName();
            totalEquipped += eqRes.equippedParts();
            totalRecovered += eqRes.recoveredCount();
            totalLostReleased += eqRes.lostReleasedCount();
            for (Component dc : eqRes.lostDetailComponents()) {
                allLostDetailComponents.add(StationMessages.maidDetailEntry(maidNameComp, dc));
            }
            if ("armory_unavailable".equals(eqRes.blockReason())) {
                armoryUnavailableCount++;
            } else if (eqRes.remainingUnreturnedCount() > 0) {
                totalUnreturnedOnMaid += eqRes.remainingUnreturnedCount();
                for (Component dc : eqRes.unreturnedDetailComponents()) {
                    allUnreturnedDetailComponents.add(StationMessages.maidDetailEntry(maidNameComp, dc));
                }
            }

            StationTaskOrder order = new StationTaskOrder(
                StationTaskOrder.OrderKind.COMBAT_SUPPORT,
                activeMode,
                null,
                player.blockPosition(),
                18,
                0,
                armoryIoTag,
                player.getUUID(),
                stationLevel.getGameTime(),
                OrderTracker.startBatch(stationKey, 1),
                null,
                null,
                "",
                0,
                false,
                stationKey,
                player.getUUID(),
                null,
                null,
                null,
                playerLevel.dimension().location()
            );

            data.startOrder(order, stationLevel.getGameTime(), !chosen.getMainHandItem().isEmpty());
            data.setInCombatSupport(true);
            chosen.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);

            // 脱座并播放隙间跃迁空降到玩家身边
            EntityMaid arrived = StationWarpHelper.warpMaid(chosen, playerLevel, player.blockPosition());
            arrived.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                Component.translatable("bubble.biocomputer_maid_bridge.combat_support_arrived")
            ));
            deployed++;
        }

        Component lostSummaryComp = StationMessages.joinSummary(allLostDetailComponents, 4);
        Component unreturnedSummaryComp = StationMessages.joinSummary(allUnreturnedDetailComponents, 4);
        Component zeroEquipReasonComp = null;
        if (deployed > 0 && totalEquipped == 0) {
            if (armoryUnavailableCount >= deployed) {
                if (armoryIoTag == null || armoryIoTag.isBlank()) {
                    zeroEquipReasonComp = Component.translatable("message.biocomputer_maid_bridge.support.zero_equip.no_armory");
                } else {
                    zeroEquipReasonComp = Component.translatable(
                        "message.biocomputer_maid_bridge.support.zero_equip.no_armory_tag",
                        StandardIoTag.displayComponent(armoryIoTag)
                    );
                }
            } else if (totalUnreturnedOnMaid > 0) {
                zeroEquipReasonComp = Component.translatable("message.biocomputer_maid_bridge.support.zero_equip.unreturned_full");
            } else {
                zeroEquipReasonComp = Component.translatable(
                    "message.biocomputer_maid_bridge.support.zero_equip.empty_or_mismatch",
                    CombatSupportService.combatModeDisplayComponent(activeMode)
                );
            }
        }
        String zeroEquipReason = zeroEquipReasonComp == null ? "" : zeroEquipReasonComp.getString();

        if (deployed > 0) {
            // 1. 遗留旧账找回归还 / 遗失清理提示
            if (totalRecovered > 0 || totalLostReleased > 0) {
                Component equipTail = Component.translatable(totalEquipped > 0
                    ? "message.biocomputer_maid_bridge.support.heal_tail_reequipped"
                    : "message.biocomputer_maid_bridge.support.heal_tail_deployed");
                Component healComp;
                if (totalRecovered > 0 && totalLostReleased > 0) {
                    healComp = Component.translatable(
                        "message.biocomputer_maid_bridge.support.heal_both",
                        totalRecovered, totalLostReleased, lostSummaryComp, equipTail
                    );
                } else if (totalRecovered > 0) {
                    healComp = Component.translatable(
                        "message.biocomputer_maid_bridge.support.heal_recovered",
                        totalRecovered, equipTail
                    );
                } else {
                    healComp = Component.translatable(
                        "message.biocomputer_maid_bridge.support.heal_lost",
                        totalLostReleased, lostSummaryComp, equipTail
                    );
                }
                player.displayClientMessage(healComp, false);
            }

            // 2. 个别借出装备因军械库已满留在女仆身上（不阻塞其余槽位配装）
            if (totalUnreturnedOnMaid > 0) {
                player.displayClientMessage(
                    Component.translatable(
                        "message.biocomputer_maid_bridge.support.unreturned_on_maid",
                        totalUnreturnedOnMaid, unreturnedSummaryComp
                    ),
                    false
                );
            }

            // 3. 0 件装备时明确提示原因，不再静默空降
            if (totalEquipped == 0 && zeroEquipReasonComp != null) {
                player.displayClientMessage(
                    Component.translatable(
                        "message.biocomputer_maid_bridge.support.zero_equip_notice",
                        deployed, zeroEquipReasonComp
                    ),
                    false
                );
            }

            // 4. 若存在遗失或未结清借出明细，同步记录到休息站告警与手机通知，方便玩家追踪去向
            if (totalLostReleased > 0 || totalUnreturnedOnMaid > 0) {
                AlertState nextAlert = totalLostReleased > 0 ? AlertState.MISSING_SUPPLY : AlertState.FULL;
                Component alertDetailComp = buildArmoryAlertDetailComponent(
                    totalLostReleased, lostSummaryComp, totalUnreturnedOnMaid, unreturnedSummaryComp
                );
                setAlertState(stationLevel, nextAlert, alertDetailComp);

                if (stationKey != null && !stationKey.isBlank()) {
                    Component auditMsg;
                    if (totalLostReleased > 0 && totalUnreturnedOnMaid > 0) {
                        auditMsg = Component.translatable(
                            "message.biocomputer_maid_bridge.support.audit_both",
                            totalLostReleased, lostSummaryComp, totalUnreturnedOnMaid, unreturnedSummaryComp
                        );
                    } else if (totalLostReleased > 0) {
                        auditMsg = Component.translatable(
                            "message.biocomputer_maid_bridge.support.audit_lost_only",
                            totalLostReleased, lostSummaryComp
                        );
                    } else {
                        auditMsg = Component.translatable(
                            "message.biocomputer_maid_bridge.support.audit_unreturned_only",
                            totalUnreturnedOnMaid, unreturnedSummaryComp
                        );
                    }
                    PhoneWishData.get(playerLevel).pushDirectNotification(
                        playerLevel,
                        player.getUUID(),
                        stationKey,
                        StationMessages.stationArmoryAuditSender(stationName),
                        auditMsg,
                        true
                    );
                }
            }
        }

        if (ammoShortage && deployed > 0) {
            Component hintComp = totalAmmoAvailable <= 0
                ? Component.translatable("message.biocomputer_maid_bridge.support.ammo_none", totalAmmoNeeded)
                : Component.translatable(
                    "message.biocomputer_maid_bridge.support.ammo_shortage",
                    totalAmmoNeeded, totalAmmoAvailable, deployed, baseQuota
                );
            player.displayClientMessage(hintComp, true);
        }

        if (deployed > 0) {
            setChanged();
            syncToClients();
        }
        return new CombatSupportDeployResult(
            deployed,
            totalEquipped,
            ammoShortage,
            totalAmmoNeeded,
            totalAmmoAvailable,
            totalRecovered,
            totalLostReleased,
            totalUnreturnedOnMaid,
            zeroEquipReason,
            "",
            zeroEquipReasonComp,
            lostSummaryComp,
            unreturnedSummaryComp,
            null
        );
    }

    public CombatSupportWithdrawResult withdrawCombatSupport(ServerLevel stationLevel) {
        int recalled = 0;
        int returnedItems = 0;
        int depositedLoot = 0;
        int lostCount = 0;
        int unreturnedCount = 0;
        List<Component> lostDetailComponents = new ArrayList<>();
        List<Component> unreturnedDetailComponents = new ArrayList<>();

        for (BoundMaidEntry entry : boundMaids) {
            EntityMaid maid = StationWarpHelper.findMaidAcrossDimensions(stationLevel.getServer(), entry.maidUuid, stationLevel);
            if (maid == null || !maid.isAlive()) continue;
            MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
            boolean isSupport = data.isInCombatSupport()
                || (data.hasActiveOrder() && data.getActiveOrder() != null
                && data.getActiveOrder().kind() == StationTaskOrder.OrderKind.COMBAT_SUPPORT);
            if (!isSupport) continue;

            StationTaskOrder ord = data.getActiveOrder();
            if (ord != null) {
                OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_RECALLED);
            }
            // 1. 先全容器/附近掉落物对账归位，归还军械库装备与剩余弹药并还原原工程工具；确认遗失条目直接转入遗失审计避免卡账
            CombatSupportService.SelfHealResult heal = CombatSupportService.selfHealResidualArmoryLedger(
                stationLevel, this, maid, data, CombatSupportService.LOSS_REASON_MISSING_ON_MAID
            );
            returnedItems += heal.returnedItems();
            Component maidNameComp = maid.getDisplayName();
            if (heal.lostReleasedCount() > 0) {
                lostCount += heal.lostReleasedCount();
                for (Component dc : heal.lostDetailComponents()) {
                    lostDetailComponents.add(StationMessages.maidDetailEntry(maidNameComp, dc));
                }
            }
            if (heal.remainingOnMaidCount() > 0) {
                unreturnedCount += heal.remainingOnMaidCount();
                for (Component dc : heal.remainingOnMaidDetailComponents()) {
                    unreturnedDetailComponents.add(StationMessages.maidDetailEntry(maidNameComp, dc));
                }
            }
            // 2. 再自动卸货一次，清理战斗途中拾取的战利品（严格遵守防误存矩阵、食物专槽与 9 格过滤）
            depositedLoot += WirelessIORouter.depositByStationIO(
                stationLevel, this, maid, "", ord != null ? ord.sourceComputerKey() : null
            );
            data.clearOrder();
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);

            EntityMaid homeMaid = StationWarpHelper.warpMaidHomeToSeat(maid, data);
            homeMaid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                Component.translatable("bubble.biocomputer_maid_bridge.combat_support_withdrawn")
            ));
            recalled++;
        }

        Component lostSummaryComp = StationMessages.joinSummary(lostDetailComponents, 4);
        Component unreturnedSummaryComp = StationMessages.joinSummary(unreturnedDetailComponents, 4);
        if (lostCount > 0 || unreturnedCount > 0) {
            AlertState nextAlert = lostCount > 0 ? AlertState.MISSING_SUPPLY : AlertState.FULL;
            Component alertDetailComp = buildArmoryAlertDetailComponent(
                lostCount, lostSummaryComp, unreturnedCount, unreturnedSummaryComp
            );
            setAlertState(stationLevel, nextAlert, alertDetailComp);
        }

        if (recalled > 0) {
            setChanged();
            syncToClients();
        }
        return new CombatSupportWithdrawResult(
            recalled, returnedItems, depositedLoot, lostCount, unreturnedCount,
            lostSummaryComp, unreturnedSummaryComp
        );
    }

    public void moveMaidOrder(UUID maidUuid, int delta) {
        int idx = -1;
        for (int i = 0; i < boundMaids.size(); i++) {
            if (boundMaids.get(i).maidUuid.equals(maidUuid)) {
                idx = i;
                break;
            }
        }
        if (idx < 0) return;
        int target = idx + delta;
        if (target < 0 || target >= boundMaids.size()) return;
        Collections.swap(boundMaids, idx, target);
        setChanged();
        syncToClients();
    }

    // ==================== 告警、权限与配置 Setter ====================

    public void setAlertState(ServerLevel level, AlertState newState, String detail) {
        String safeDetail = detail == null ? "" : detail;
        applyAlertState(level, newState, safeDetail, "");
    }

    public void setAlertState(ServerLevel level, AlertState newState, @Nullable Component detailComponent) {
        String nextJson = (newState.isAlerting() && detailComponent != null)
            ? serializeAlertDetailComponent(level.registryAccess(), detailComponent)
            : "";
        applyAlertState(level, newState, "", nextJson);
    }

    private void applyAlertState(ServerLevel level, AlertState newState, String nextDetail, String nextDetailJson) {
        boolean changed = this.alertState != newState
            || !this.alertDetail.equals(nextDetail)
            || !this.alertDetailJson.equals(nextDetailJson);
        this.alertState = newState;
        this.alertDetail = nextDetail;
        this.alertDetailJson = nextDetailJson;
        if (newState.isAlerting()) {
            this.cuckooTimerTicks = 0; // 立刻响第一声布谷鸟提醒
        }
        if (changed) {
            // 同步更新全部 4 个子格的 ALERT 方块状态与底层比较器信号
            BlockState masterState = getBlockState();
            if (masterState.getBlock() instanceof MaidRestStationBlock) {
                Direction facing = masterState.getValue(MaidRestStationBlock.FACING);
                for (StationPart part : StationPart.values()) {
                    BlockPos p = MaidRestStationBlock.getPartPos(worldPosition, facing, part);
                    BlockState s = level.getBlockState(p);
                    if (s.getBlock() instanceof MaidRestStationBlock && s.getValue(MaidRestStationBlock.ALERT) != newState) {
                        level.setBlock(p, s.setValue(MaidRestStationBlock.ALERT, newState), Block.UPDATE_ALL);
                    }
                    if (part.isBottom()) {
                        level.updateNeighbourForOutputSignal(p, masterState.getBlock());
                    }
                }
            }
            setChanged();
            syncToClients();
        }
    }

    public boolean canOperatorAccess(@Nullable UUID operatorId) {
        if (ownerUuid == null) return true;
        if (operatorId == null) return false; // 站点已归属时严禁放行 null 操作者（防红石能工智人越权操控）
        if (ownerUuid.equals(operatorId)) return true; // 管理员始终拥有最高权限
        boolean listed = accessList.containsKey(operatorId);
        return useWhitelist ? listed : !listed;
    }

    public boolean isAdmin(@Nullable UUID playerId) {
        return ownerUuid == null || (playerId != null && ownerUuid.equals(playerId));
    }

    @Nullable
    public UUID getOwnerUuid() {
        return ownerUuid;
    }

    public void setOwner(UUID uuid, String name) {
        this.ownerUuid = uuid;
        this.ownerName = name == null ? "" : name;
        setChanged();
    }

    public void setStationName(ServerLevel level, String newName) {
        String clean = ProgravityPhoneItem.sanitizeAlias(newName);
        if (clean.isEmpty()) clean = StationNames.DEFAULT_STATION_NAME;
        this.stationName = clean;
        StationRegistryData.get(level).registerOrUpdate(worldPosition, clean);
        setChanged();
        syncToClients();
        PhoneSyncPayloads.syncStationNameToPhones(level, worldPosition, clean);
    }

    public void setDispatchPolicy(DispatchPolicy policy) {
        this.dispatchPolicy = policy == null ? DispatchPolicy.ROUND_ROBIN : policy;
        setChanged();
        syncToClients();
    }

    public void setIoTag(int slot, String tag) {
        if (slot < 0 || slot >= IO_SLOT_COUNT) return;
        ioTags[slot] = StandardIoTag.normalizeForStorage(tag);
        setChanged();
    }

    public String getIoTag(int slot) {
        if (slot < 0 || slot >= IO_SLOT_COUNT) return "";
        return ioTags[slot] == null ? "" : ioTags[slot];
    }

    public void toggleProtectedSlot(int index) {
        if (index < 0 || index >= PROTECTED_SLOT_COUNT) return;
        protectedSlots[index] = !protectedSlots[index];
        setChanged();
    }

    public boolean isSlotProtected(int index) {
        if (index < 0 || index >= PROTECTED_SLOT_COUNT) return true;
        if (foodSlotIndex >= 0 && index == foodSlotIndex) return true;
        return protectedSlots[index];
    }

    public int getFoodSlotIndex() {
        return foodSlotIndex;
    }

    public void toggleFoodSlotIndex(int index) {
        if (index < 0 || index >= 36) return;
        this.foodSlotIndex = (this.foodSlotIndex == index) ? -1 : index;
        setChanged();
    }

    public void setFilterGhostSlot(int slot, ItemStack stack) {
        if (slot < 0 || slot >= FILTER_SLOT_COUNT) return;
        filterGhostMigrated = true;
        filterSlots.setStackInSlot(slot, (stack == null || stack.isEmpty()) ? ItemStack.EMPTY : stack.copyWithCount(1));
        setChanged();
    }

    public ItemStackHandler getCanteenSlots() {
        return canteenSlots;
    }

    public IItemHandler getExternalCanteenInputHandler() {
        return externalCanteenInput;
    }

    /**
     * 统计女仆当前实际持有的全部可食用食物数量：
     * 遍历可用背包全部格 + 主手 + 副手 + 隐藏格（MaidHideInventory[0]）。
     */
    public static int countCarriedEdibleFood(@Nullable EntityMaid maid) {
        if (maid == null) return 0;
        int total = 0;
        IItemHandler bp = maid.getAvailableBackpackInv();
        if (bp != null) {
            for (int i = 0; i < bp.getSlots(); i++) {
                ItemStack st = bp.getStackInSlot(i);
                if (isEdibleFood(st)) {
                    total += st.getCount();
                }
            }
        }
        ItemStack main = maid.getMainHandItem();
        if (isEdibleFood(main)) {
            total += main.getCount();
        }
        ItemStack off = maid.getOffhandItem();
        if (isEdibleFood(off)) {
            total += off.getCount();
        }
        ItemStackHandler hideInv = maid.getHideInv();
        if (hideInv != null && hideInv.getSlots() > 0) {
            ItemStack hide = hideInv.getStackInSlot(0);
            if (isEdibleFood(hide)) {
                total += hide.getCount();
            }
        }
        return total;
    }

    /**
     * 计算女仆距离食堂每人持有上限（{@link #CANTEEN_TARGET_PER_MAID}）的剩余可补给配额。
     */
    public static int remainingCanteenQuota(@Nullable EntityMaid maid) {
        return Math.max(0, CANTEEN_TARGET_PER_MAID - countCarriedEdibleFood(maid));
    }

    /**
     * 快速检查女仆主手、副手或隐藏格中是否滞留了可食用食物。
     */
    public static boolean hasHandheldOrHiddenFood(@Nullable EntityMaid maid) {
        if (maid == null) return false;
        if (isEdibleFood(maid.getMainHandItem()) || isEdibleFood(maid.getOffhandItem())) {
            return true;
        }
        ItemStackHandler hideInv = maid.getHideInv();
        return hideInv != null && hideInv.getSlots() > 0 && isEdibleFood(hideInv.getStackInSlot(0));
    }

    /**
     * 主动回收女仆主手、副手与隐藏格（MaidHideInventory[0]）中的剩余食物：
     * 仅在非进食状态且女仆处于待命（无在途订单）或武装支援（COMBAT_SUPPORT）时执行，
     * 优先并回食物专槽，其次放入未受保护的背包同类未满格/空格；绝不触碰非食物物品，放不下时保持原位不丢弃不复制。
     */
    public static boolean reclaimMaidHandheldFood(ServerLevel level, @Nullable MaidRestStationBlockEntity station, @Nullable EntityMaid maid) {
        if (level == null || station == null || maid == null || !maid.isAlive()) return false;
        if (maid.isUsingItem()) return false;
        if (MaidBridgeExtension.TERMINAL_DATA_KEY == null) return false;
        if (!MaidBridgeExtension.TERMINAL_TASK_UID.equals(maid.getTask().getUid())) return false;

        MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
        if (!data.isBound()) return false;
        StationTaskOrder activeOrder = data.getActiveOrder();
        boolean isIdle = !data.hasActiveOrder();
        boolean isCombatSupport = data.isInCombatSupport()
            || (activeOrder != null && activeOrder.kind() == StationTaskOrder.OrderKind.COMBAT_SUPPORT);
        if (!isIdle && !isCombatSupport) return false;

        IItemHandler bp = maid.getAvailableBackpackInv();
        if (bp == null || bp.getSlots() <= 0) return false;

        boolean movedAny = false;
        if (reclaimFoodFromHand(station, maid, bp, InteractionHand.MAIN_HAND)) {
            movedAny = true;
        }
        if (reclaimFoodFromHand(station, maid, bp, InteractionHand.OFF_HAND)) {
            movedAny = true;
        }
        if (reclaimFoodFromHideInv(station, maid, bp)) {
            movedAny = true;
        }
        return movedAny;
    }

    private static boolean reclaimFoodFromHand(MaidRestStationBlockEntity station, EntityMaid maid, IItemHandler bp, InteractionHand hand) {
        ItemStack held = maid.getItemInHand(hand);
        if (!isEdibleFood(held)) return false;
        int beforeCount = held.getCount();
        ItemStack remaining = insertFoodIntoMaidBackpack(station, bp, held);
        if (remaining.getCount() == beforeCount) {
            return false;
        }
        maid.setItemInHand(hand, remaining.isEmpty() ? ItemStack.EMPTY : remaining);
        return true;
    }

    private static boolean reclaimFoodFromHideInv(MaidRestStationBlockEntity station, EntityMaid maid, IItemHandler bp) {
        ItemStackHandler hideInv = maid.getHideInv();
        if (hideInv == null || hideInv.getSlots() <= 0) return false;
        ItemStack hidden = hideInv.getStackInSlot(0);
        if (!isEdibleFood(hidden)) return false;
        ItemStack extracted = hideInv.extractItem(0, hidden.getCount(), false);
        if (extracted.isEmpty()) return false;
        int extractedCount = extracted.getCount();
        ItemStack remaining = insertFoodIntoMaidBackpack(station, bp, extracted);
        if (!remaining.isEmpty()) {
            ItemStack leftover = hideInv.insertItem(0, remaining, false);
            if (!leftover.isEmpty()) {
                hideInv.setStackInSlot(0, leftover);
            }
        }
        return remaining.getCount() < extractedCount;
    }

    private static ItemStack insertFoodIntoMaidBackpack(MaidRestStationBlockEntity station, IItemHandler bp, ItemStack stack) {
        ItemStack remaining = stack.copy();
        int foodSlot = station.getFoodSlotIndex();
        int slots = bp.getSlots();

        // 1. 优先按原始槽位并回食物专槽（空槽或同物品同组件且未满）
        if (foodSlot >= 0 && foodSlot < slots && !remaining.isEmpty()) {
            ItemStack existing = bp.getStackInSlot(foodSlot);
            if (existing.isEmpty() || ItemStack.isSameItemSameComponents(existing, remaining)) {
                remaining = bp.insertItem(foodSlot, remaining, false);
            }
        }
        // 2. 其次并入背包中未受保护的同类未满格
        if (!remaining.isEmpty()) {
            for (int i = 0; i < slots && !remaining.isEmpty(); i++) {
                if (i == foodSlot || station.isSlotProtected(i)) continue;
                ItemStack existing = bp.getStackInSlot(i);
                if (!existing.isEmpty() && ItemStack.isSameItemSameComponents(existing, remaining)) {
                    remaining = bp.insertItem(i, remaining, false);
                }
            }
        }
        // 3. 最后放入背包中未受保护的空格
        if (!remaining.isEmpty()) {
            for (int i = 0; i < slots && !remaining.isEmpty(); i++) {
                if (i == foodSlot || station.isSlotProtected(i)) continue;
                if (bp.getStackInSlot(i).isEmpty()) {
                    remaining = bp.insertItem(i, remaining, false);
                }
            }
        }
        return remaining;
    }

    /**
     * 休息站食堂自动均分逻辑（每 2 秒执行一次）：
     * 按「女仆实际持有的全部食物总量最少」的顺序轮流补粮（含背包全部格、主副手与隐藏格，每人总上限 16 份），
     * 若目标女仆的专属食物格放着非食物物品则跳过不覆盖，保护玩家手动放置的道具。
     */
    private void tickDistributeCanteenFood(ServerLevel level) {
        if (foodSlotIndex < 0 || foodSlotIndex >= 36 || boundMaids.isEmpty()) return;
        if (!hasAnyCanteenFood()) return;

        List<EntityMaid> candidates = new ArrayList<>();
        for (BoundMaidEntry entry : boundMaids) {
            EntityMaid maid = StationWarpHelper.findMaidAcrossDimensions(level.getServer(), entry.maidUuid, level);
            if (maid == null || !maid.isAlive()) continue;
            if (!maid.isUsingItem() && hasHandheldOrHiddenFood(maid)) {
                reclaimMaidHandheldFood(level, this, maid);
            }
            IItemHandler bp = maid.getAvailableBackpackInv();
            if (bp == null || foodSlotIndex >= bp.getSlots()) continue;
            ItemStack cur = bp.getStackInSlot(foodSlotIndex);
            if (!cur.isEmpty() && !isEdibleFood(cur)) continue;
            int quota = remainingCanteenQuota(maid);
            if (quota <= 0) continue;
            int slotCap = cur.isEmpty()
                ? bp.getSlotLimit(foodSlotIndex)
                : Math.min(bp.getSlotLimit(foodSlotIndex), cur.getMaxStackSize());
            int limit = Math.min(cur.getCount() + quota, slotCap);
            if (cur.getCount() < limit && findMatchingCanteenSlot(cur) >= 0) {
                candidates.add(maid);
            }
        }
        if (candidates.isEmpty()) return;

        int rounds = Math.min(8, candidates.size() * 2);
        for (int r = 0; r < rounds && !candidates.isEmpty(); r++) {
            EntityMaid hungriest = null;
            int minCarried = Integer.MAX_VALUE;
            int bestSrcSlot = -1;
            for (EntityMaid m : candidates) {
                IItemHandler bp = m.getAvailableBackpackInv();
                if (bp == null || foodSlotIndex >= bp.getSlots()) continue;
                ItemStack cur = bp.getStackInSlot(foodSlotIndex);
                if (!cur.isEmpty() && !isEdibleFood(cur)) continue;
                int carried = countCarriedEdibleFood(m);
                int quota = Math.max(0, CANTEEN_TARGET_PER_MAID - carried);
                if (quota <= 0) continue;
                int slotCap = cur.isEmpty()
                    ? bp.getSlotLimit(foodSlotIndex)
                    : Math.min(bp.getSlotLimit(foodSlotIndex), cur.getMaxStackSize());
                int limit = Math.min(cur.getCount() + quota, slotCap);
                if (cur.getCount() >= limit) continue;
                int srcSlot = findMatchingCanteenSlot(cur);
                if (srcSlot < 0) continue;
                if (carried < minCarried) {
                    minCarried = carried;
                    hungriest = m;
                    bestSrcSlot = srcSlot;
                }
            }
            if (hungriest == null || bestSrcSlot < 0) break;

            IItemHandler bp = hungriest.getAvailableBackpackInv();
            ItemStack simPulled = canteenSlots.extractItem(bestSrcSlot, 1, true);
            if (simPulled.isEmpty()) break;
            int simCount = simPulled.getCount();
            ItemStack simRem = bp.insertItem(foodSlotIndex, simPulled.copy(), true);
            int canInsert = simCount - simRem.getCount();
            if (canInsert <= 0) {
                candidates.remove(hungriest);
                continue;
            }

            ItemStack extracted = canteenSlots.extractItem(bestSrcSlot, canInsert, false);
            if (extracted.isEmpty()) break;
            int extractedCount = extracted.getCount();
            ItemStack rem = bp.insertItem(foodSlotIndex, extracted.copy(), false);
            if (!rem.isEmpty()) {
                canteenSlots.insertItem(bestSrcSlot, rem, false);
                if (rem.getCount() >= extractedCount) {
                    candidates.remove(hungriest);
                }
            }
        }
    }

    private boolean hasAnyCanteenFood() {
        for (int i = 0; i < canteenSlots.getSlots(); i++) {
            if (isEdibleFood(canteenSlots.getStackInSlot(i))) return true;
        }
        return false;
    }

    private int findMatchingCanteenSlot(ItemStack existingInFoodSlot) {
        if (!existingInFoodSlot.isEmpty()) {
            for (int i = 0; i < canteenSlots.getSlots(); i++) {
                ItemStack st = canteenSlots.getStackInSlot(i);
                if (isEdibleFood(st) && ItemStack.isSameItemSameComponents(existingInFoodSlot, st)) {
                    return i;
                }
            }
            return -1;
        }
        for (int i = 0; i < canteenSlots.getSlots(); i++) {
            if (isEdibleFood(canteenSlots.getStackInSlot(i))) return i;
        }
        return -1;
    }

    public boolean[] getProtectedSlotsCopy() {
        return Arrays.copyOf(protectedSlots, protectedSlots.length);
    }

    public void setFilterBlacklist(boolean blacklist) {
        this.filterIsBlacklist = blacklist;
        setChanged();
    }

    public boolean isFilterBlacklist() {
        return filterIsBlacklist;
    }

    public void setUseWhitelist(boolean whitelist) {
        this.useWhitelist = whitelist;
        setChanged();
    }

    public boolean isUseWhitelist() {
        return useWhitelist;
    }

    public void toggleAccessPlayer(UUID uuid, String name) {
        if (ownerUuid != null && ownerUuid.equals(uuid)) return; // 管理员自身不放入黑白名单
        if (accessList.containsKey(uuid)) {
            accessList.remove(uuid);
        } else {
            accessList.put(uuid, name == null ? uuid.toString() : name);
        }
        setChanged();
    }

    // ==================== GUI 打开与完整快照同步 ====================

    public void openGuiFor(ServerPlayer player) {
        // 旧存档平滑迁移：曾放在原真实过滤槽的物品安全退还给玩家，同时保留 1 份幽灵模板
        if (!filterGhostMigrated) {
            filterGhostMigrated = true;
            for (int i = 0; i < filterSlots.getSlots(); i++) {
                ItemStack st = filterSlots.getStackInSlot(i);
                if (!st.isEmpty()) {
                    ItemStack refund = st.copy();
                    if (!player.getInventory().add(refund)) {
                        player.drop(refund, false);
                    }
                    filterSlots.setStackInSlot(i, st.copyWithCount(1));
                }
            }
            setChanged();
        }
        player.openMenu(this, buf -> {
            buf.writeBlockPos(worldPosition);
            buf.writeNbt(buildGuiSnapshot((ServerLevel) player.level()));
        });
    }

    @Override
    public Component getDisplayName() {
        return Component.translatable("block.biocomputer_maid_bridge.maid_rest_station");
    }

    @Nullable
    @Override
    public AbstractContainerMenu createMenu(int containerId, Inventory playerInventory, Player player) {
        return new MaidRestStationMenu(containerId, playerInventory, this);
    }

    /**
     * 打包完整 GUI 快照（含实时女仆状态、头像实体 ID、背包格数、在线玩家列表等）。
     */
    public CompoundTag buildGuiSnapshot(ServerLevel level) {
        CompoundTag tag = new CompoundTag();
        tag.putString("StationName", stationName);
        if (ownerUuid != null) tag.putUUID("OwnerUuid", ownerUuid);
        tag.putString("OwnerName", ownerName);
        tag.putBoolean("UseWhitelist", useWhitelist);
        tag.putString("DispatchPolicy", dispatchPolicy.getSerializedName());
        tag.putString("AlertState", alertState.getSerializedName());
        tag.putString("AlertDetail", alertDetail);
        if (!alertDetailJson.isEmpty()) {
            tag.putString("AlertDetailJson", alertDetailJson);
        }
        tag.putInt("SeatCount", connectedSeats.size());
        tag.putInt("QueueSize", taskQueue.size());
        tag.putBoolean("FilterBlacklist", filterIsBlacklist);
        tag.putInt("FoodSlotIndex", foodSlotIndex);
        tag.putBoolean("ShearFoliage", shearFoliage);

        ListTag filterTplTag = new ListTag();
        for (int i = 0; i < FILTER_SLOT_COUNT; i++) {
            ItemStack st = filterSlots.getStackInSlot(i);
            if (!st.isEmpty()) {
                var saved = st.copyWithCount(1).saveOptional(level.registryAccess());
                filterTplTag.add(saved instanceof CompoundTag ct ? ct : new CompoundTag());
            } else {
                filterTplTag.add(new CompoundTag());
            }
        }
        tag.put("FilterTemplates", filterTplTag);

        // Phase 5：隙间跃迁升级与武装支援配置快照（按当前模式输出对应配装与弹药数量）
        String activeSupportMode = getSupportCombatMode();
        tag.putBoolean("HasWarpUpgrade", hasWarpDispatchUpgrade());
        tag.putInt("SupportCount", supportCount);
        tag.putString("SupportCombatMode", activeSupportMode);
        tag.putInt("SupportAmmoCount", getSupportAmmoCount(activeSupportMode));
        tag.putString("ArmoryIoTag", armoryIoTag);
        tag.putBoolean("SupportLowHpRetreat", supportLowHpRetreat);
        tag.putInt("CombatSupportActiveCount", getActiveCombatSupportCount(level));

        // Phase 2：自动合成策略与工厂标记卡摘要快照
        tag.putString("CraftingPolicy", craftingPolicy.getSerializedName());
        tag.putBoolean("CraftFallbackToHandcraft", craftFallbackToHandcraft);
        tag.putString("FactoryFrogAddress", factoryFrogAddress == null ? "" : factoryFrogAddress);
        ListTag cardEntries = new ListTag();
        for (int i = 0; i < FACTORY_CARD_SLOT_COUNT; i++) {
            ItemStack card = factoryCardSlots.getStackInSlot(i);
            CompoundTag entry = new CompoundTag();
            if (!card.isEmpty() && card.getItem() instanceof FactoryContractCardItem) {
                FactoryContractCardItem.ContractSpec spec = FactoryContractCardItem.readSpec(card, level.registryAccess());
                if (!spec.outputItem().isEmpty()) {
                    entry.putString("Kind", "output");
                    var saved = spec.outputItem().copyWithCount(1).saveOptional(level.registryAccess());
                    if (saved instanceof CompoundTag ct) {
                        entry.put("OutputStack", ct);
                    }
                    entry.putInt("OutputCount", spec.outputCount());
                    entry.putInt("InputPortCount", spec.inputPorts().size());
                    entry.putInt("OutputPortCount", spec.outputPorts().size());
                } else if (spec.hasNetworkBinding()) {
                    entry.putString("Kind", "network");
                    entry.putString("NetworkId", spec.networkId().toString());
                } else {
                    entry.putString("Kind", "unbound");
                }
            } else {
                entry.putString("Kind", "empty");
            }
            cardEntries.add(entry);
        }
        tag.put("FactoryCardEntries", cardEntries);
        ListTag armoryTplTag = new ListTag();
        ItemStack[] activeTemplates = getOrCreateArmoryTemplates(activeSupportMode);
        for (int i = 0; i < CombatSupportService.TEMPLATE_SLOT_COUNT; i++) {
            ItemStack st = activeTemplates[i];
            if (st != null && !st.isEmpty()) {
                var saved = st.copyWithCount(1).saveOptional(level.registryAccess());
                armoryTplTag.add(saved instanceof CompoundTag ct ? ct : new CompoundTag());
            } else {
                armoryTplTag.add(new CompoundTag());
            }
        }
        tag.put("ArmoryTemplate", armoryTplTag);

        ListTag ioTagList = new ListTag();
        for (int i = 0; i < IO_SLOT_COUNT; i++) {
            ioTagList.add(StringTag.valueOf(getIoTag(i)));
        }
        tag.put("IoTags", ioTagList);

        byte[] protBytes = new byte[PROTECTED_SLOT_COUNT];
        for (int i = 0; i < PROTECTED_SLOT_COUNT; i++) {
            protBytes[i] = (byte) (protectedSlots[i] ? 1 : 0);
        }
        tag.putByteArray("ProtectedSlots", protBytes);

        // 女仆列表实时状态（支持跨维度查找外勤女仆）与遗失军械审计摘要
        ListTag maidList = new ListTag();
        int totalLostArmoryCount = 0;
        ListTag lostArmorySummaryJson = new ListTag();
        for (BoundMaidEntry entry : boundMaids) {
            CompoundTag mTag = new CompoundTag();
            mTag.putUUID("Uuid", entry.maidUuid);
            mTag.putString("Name", entry.cachedName);
            mTag.putLong("SeatPos", entry.seatPos.asLong());

            EntityMaid maid = StationWarpHelper.findMaidAcrossDimensions(level.getServer(), entry.maidUuid, level);
            if (maid != null) {
                boolean sameDim = maid.level().dimension().equals(level.dimension());
                mTag.putInt("EntityId", sameDim ? maid.getId() : -1);
                String liveName = maid.getDisplayName().getString();
                mTag.putString("Name", liveName);
                MaidTerminalData td = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
                if (td.hasLostArmoryGear()) {
                    ListTag lost = td.getLostArmoryGear();
                    totalLostArmoryCount += lost.size();
                    Component maidNameComp = maid.getDisplayName();
                    for (int li = lost.size() - 1; li >= 0 && lostArmorySummaryJson.size() < 6; li--) {
                        Component descComp = CombatSupportService.describeLedgerEntryComponent(level.registryAccess(), lost.getCompound(li));
                        Component entryComp = StationMessages.maidDetailEntry(maidNameComp, descComp);
                        try {
                            lostArmorySummaryJson.add(StringTag.valueOf(
                                Component.Serializer.toJson(entryComp, level.registryAccess())
                            ));
                        } catch (Exception ignored) {
                            // skip entry if serialization unexpectedly fails
                        }
                    }
                }
                String status;
                if (maid.getScheduleDetail() != Activity.WORK) {
                    status = "off_duty";
                } else if (td.hasActiveOrder()) {
                    status = "working";
                } else {
                    status = "idle";
                }
                mTag.putString("Status", status);
                if (td.hasActiveOrder() && td.getActiveOrder() != null) {
                    StationTaskOrder act = td.getActiveOrder();
                    mTag.putString("ActiveKind", act.kind().name());
                    mTag.putString("ActiveMode", act.modeKey() == null ? "" : act.modeKey());
                    mTag.putString("ActiveExt", act.externalTaskId() == null ? "" : act.externalTaskId().toString());
                    mTag.putBoolean("ActiveTempDep", td.isTempDepositing());
                    mTag.putBoolean("ActivePostDep", td.isPostTaskDepositing());
                }
                int[] usage = WirelessIORouter.getBackpackUsage(maid);
                mTag.putInt("InvUsed", usage[0]);
                mTag.putInt("InvTotal", usage[1]);
                mTag.putBoolean("Loaded", sameDim);
            } else {
                mTag.putInt("EntityId", -1);
                mTag.putString("Status", "unloaded");
                mTag.putInt("InvUsed", 0);
                mTag.putInt("InvTotal", 0);
                mTag.putBoolean("Loaded", false);
            }
            maidList.add(mTag);
        }
        tag.put("Maids", maidList);
        tag.putInt("LostArmoryCount", totalLostArmoryCount);
        tag.put("LostArmorySummary", new ListTag());
        tag.put("LostArmorySummaryJson", lostArmorySummaryJson);

        // 排队任务列表实时快照（供「任务队列」标签页查看、诊断与单条取消）
        List<EntityMaid> idleNow = collectIdleWorkingMaids(level);
        boolean busyNow = hasAnyBusyMaid(level);
        ListTag queueList = new ListTag();
        int qIdx = 0;
        for (StationTaskOrder ord : taskQueue) {
            CompoundTag qTag = new CompoundTag();
            qTag.putInt("Index", qIdx++);
            qTag.putString("Kind", ord.kind().name());
            qTag.putString("ModeKey", ord.modeKey() == null ? "" : ord.modeKey());
            qTag.putString("ExternalTaskId", ord.externalTaskId() == null ? "" : ord.externalTaskId().toString());
            qTag.putInt("PosX", ord.targetPos().getX());
            qTag.putInt("PosY", ord.targetPos().getY());
            qTag.putInt("PosZ", ord.targetPos().getZ());
            qTag.putInt("Radius", ord.radius());
            qTag.putInt("Duration", ord.durationSeconds());
            qTag.putString("IoTag", ord.ioTag() == null ? "" : ord.ioTag());
            qTag.putString("WaitReason", computeOrderWaitReason(level, ord, idleNow, busyNow));
            queueList.add(qTag);
        }
        tag.put("TaskQueue", queueList);

        // 黑白名单成员
        ListTag accessTagList = new ListTag();
        for (Map.Entry<UUID, String> e : accessList.entrySet()) {
            CompoundTag p = new CompoundTag();
            p.putUUID("Uuid", e.getKey());
            p.putString("Name", e.getValue());
            accessTagList.add(p);
        }
        tag.put("AccessList", accessTagList);

        // 当前在线玩家列表（供管理员一键勾选）
        ListTag onlineList = new ListTag();
        if (level.getServer() != null) {
            for (ServerPlayer sp : level.getServer().getPlayerList().getPlayers()) {
                if (ownerUuid != null && ownerUuid.equals(sp.getUUID())) continue;
                CompoundTag p = new CompoundTag();
                p.putUUID("Uuid", sp.getUUID());
                p.putString("Name", sp.getGameProfile().getName());
                onlineList.add(p);
            }
        }
        tag.put("OnlinePlayers", onlineList);

        return tag;
    }

    // ==================== 强力胶式多盒「女仆工作区」管理 ====================

    public List<WorkspaceBox> getWorkspaceBoxes() {
        return Collections.unmodifiableList(workspaceBoxes);
    }

    public int getWorkspaceBoxCount() {
        return workspaceBoxes.size();
    }

    public long getWorkspaceUnionVolume() {
        return WorkspaceBox.computeUnionVolume(workspaceBoxes);
    }

    public boolean isInsideWorkspace(BlockPos pos) {
        return WorkspaceBox.containsAny(workspaceBoxes, pos);
    }

    public WorkspaceIndex getWorkspaceIndex() {
        return workspaceIndex;
    }

    public WorkspaceEditResult addWorkspaceBox(@Nullable ServerLevel level, BlockPos posA, BlockPos posB) {
        if (posA == null || posB == null) return WorkspaceEditResult.INVALID_BOX;
        return addWorkspaceBox(level, WorkspaceBox.of(posA, posB));
    }

    public WorkspaceEditResult addWorkspaceBox(@Nullable ServerLevel level, @Nullable WorkspaceBox box) {
        if (box == null) return WorkspaceEditResult.INVALID_BOX;
        if (workspaceBoxes.size() >= MAX_WORKSPACE_BOXES) {
            return WorkspaceEditResult.MAX_BOXES_EXCEEDED;
        }
        if (!box.isWithinDistanceOf(worldPosition, MAX_WORKSPACE_DISTANCE)) {
            return WorkspaceEditResult.TOO_FAR_FROM_STATION;
        }
        List<WorkspaceBox> candidate = new ArrayList<>(workspaceBoxes.size() + 1);
        candidate.addAll(workspaceBoxes);
        candidate.add(box);
        if (WorkspaceBox.computeUnionVolume(candidate) > MAX_WORKSPACE_VOLUME) {
            return WorkspaceEditResult.VOLUME_LIMIT_EXCEEDED;
        }

        workspaceBoxes.add(box);
        ServerLevel targetLevel = level != null ? level : (this.level instanceof ServerLevel sl ? sl : null);
        workspaceIndex.invalidateAndScheduleScan(targetLevel, worldPosition, workspaceBoxes);
        workspaceInitialScanPending = (targetLevel == null);
        setChanged();
        syncToClients();
        return WorkspaceEditResult.OK;
    }

    public boolean removeWorkspaceBox(@Nullable ServerLevel level, int index) {
        if (index < 0 || index >= workspaceBoxes.size()) return false;
        workspaceBoxes.remove(index);
        ServerLevel targetLevel = level != null ? level : (this.level instanceof ServerLevel sl ? sl : null);
        workspaceIndex.invalidateAndScheduleScan(targetLevel, worldPosition, workspaceBoxes);
        workspaceInitialScanPending = (targetLevel == null && !workspaceBoxes.isEmpty());
        setChanged();
        syncToClients();
        return true;
    }

    public boolean removeLastWorkspaceBox(@Nullable ServerLevel level) {
        if (workspaceBoxes.isEmpty()) return false;
        return removeWorkspaceBox(level, workspaceBoxes.size() - 1);
    }

    public boolean clearWorkspaceBoxes(@Nullable ServerLevel level) {
        if (workspaceBoxes.isEmpty()) return false;
        workspaceBoxes.clear();
        ServerLevel targetLevel = level != null ? level : (this.level instanceof ServerLevel sl ? sl : null);
        workspaceIndex.invalidateAndScheduleScan(targetLevel, worldPosition, workspaceBoxes);
        workspaceInitialScanPending = false;
        setChanged();
        syncToClients();
        return true;
    }

    // ==================== Getters ====================

    public String getStationName() { return stationName; }
    public AlertState getAlertState() { return alertState; }
    public String getAlertDetail() { return alertDetail; }
    public String getAlertDetailJson() { return alertDetailJson; }
    public DispatchPolicy getDispatchPolicy() { return dispatchPolicy; }
    public boolean isShearFoliage() { return shearFoliage; }
    public void setShearFoliage(boolean shear) {
        this.shearFoliage = shear;
        setChanged();
        syncToClients();
    }
    public int getQueueSize() { return taskQueue.size(); }
    public List<BlockPos> getConnectedSeats() { return Collections.unmodifiableList(connectedSeats); }
    public List<BoundMaidEntry> getBoundMaids() { return Collections.unmodifiableList(boundMaids); }
    public ItemStackHandler getWirelessIoSlots() { return wirelessIoSlots; }
    public ItemStackHandler getFilterSlots() { return filterSlots; }
    public ItemStackHandler getUpgradeSlots() { return upgradeSlots; }
    public ItemStackHandler getFactoryCardSlots() { return factoryCardSlots; }
    public CraftingPolicy getCraftingPolicy() { return craftingPolicy; }
    public void setCraftingPolicy(CraftingPolicy policy) {
        this.craftingPolicy = policy == null ? CraftingPolicy.OFF : policy;
        setChanged();
        syncToClients();
    }
    public boolean isCraftFallbackToHandcraft() { return craftFallbackToHandcraft; }
    public void setCraftFallbackToHandcraft(boolean fallback) {
        this.craftFallbackToHandcraft = fallback;
        setChanged();
        syncToClients();
    }
    public String getFactoryFrogAddress() { return factoryFrogAddress == null ? "" : factoryFrogAddress; }
    public void setFactoryFrogAddress(String addr) {
        String clean = addr == null ? "" : addr.trim();
        if (clean.length() > 32) clean = clean.substring(0, 32);
        this.factoryFrogAddress = clean;
        setChanged();
        syncToClients();
    }
    public void recordMissingMaterial(ItemStack stack, int count, long gameTime) {
        if (stack == null || stack.isEmpty()) return;
        var key = BuiltInRegistries.ITEM.getKey(stack.getItem());
        this.lastMissingItemId = key != null ? key.toString() : "";
        this.lastMissingCount = Math.max(0, count);
        this.lastMissingTick = gameTime;
    }
    public boolean isRecentlyMissingMaterials(long currentGameTime) {
        return !lastMissingItemId.isBlank() && lastMissingCount > 0 && (currentGameTime - lastMissingTick) <= 200L;
    }
    public String getLastMissingItemId() { return lastMissingItemId == null ? "" : lastMissingItemId; }
    public int getLastMissingCount() { return lastMissingCount; }
    public boolean hasWarpDispatchUpgrade() {
        ItemStack st = upgradeSlots.getStackInSlot(0);
        return !st.isEmpty() && st.getItem() instanceof WarpDispatchUpgradeItem;
    }
    public int getSupportCount() { return supportCount; }
    public void setSupportCount(int count) {
        this.supportCount = Math.max(1, Math.min(4, count));
        setChanged();
        syncToClients();
    }
    public String getSupportCombatMode() {
        if ("gun_attack".equals(supportCombatMode) && !CombatSupportService.isGunModeAvailable()) {
            return "attack";
        }
        return supportCombatMode;
    }
    public void cycleSupportCombatMode() {
        this.supportCombatMode = switch (this.supportCombatMode) {
            case "attack" -> "ranged_attack";
            case "ranged_attack" -> "crossbow_attack";
            case "crossbow_attack" -> "danmaku_attack";
            case "danmaku_attack" -> CombatSupportService.isGunModeAvailable() ? "gun_attack" : "attack";
            default -> "attack";
        };
        setChanged();
        syncToClients();
    }
    public String getArmoryIoTag() { return armoryIoTag == null ? "" : armoryIoTag; }
    public void setArmoryIoTag(String tag) {
        this.armoryIoTag = StandardIoTag.normalizeForStorage(tag);
        setChanged();
        syncToClients();
    }
    public boolean isSupportLowHpRetreat() { return supportLowHpRetreat; }
    public void setSupportLowHpRetreat(boolean retreat) {
        this.supportLowHpRetreat = retreat;
        setChanged();
        syncToClients();
    }
    private ItemStack[] getOrCreateArmoryTemplates(String mode) {
        String key = (mode == null || mode.isBlank()) ? "attack" : mode;
        return armoryTemplatesByMode.computeIfAbsent(key, k -> {
            ItemStack[] arr = new ItemStack[CombatSupportService.TEMPLATE_SLOT_COUNT];
            Arrays.fill(arr, ItemStack.EMPTY);
            return arr;
        });
    }

    public int getSupportAmmoCount(String mode) {
        String key = (mode == null || mode.isBlank()) ? "attack" : mode;
        if (!CombatSupportService.modeNeedsAmmo(key)) return 0;
        int val = supportAmmoCountByMode.getOrDefault(key, CombatSupportService.defaultAmmoCountForMode(key));
        return CombatSupportService.clampAmmoCount(key, val);
    }

    public void setSupportAmmoCount(String mode, int count) {
        String key = (mode == null || mode.isBlank()) ? "attack" : mode;
        if (!CombatSupportService.modeNeedsAmmo(key)) return;
        supportAmmoCountByMode.put(key, CombatSupportService.clampAmmoCount(key, count));
        setChanged();
        syncToClients();
    }

    public ItemStack getArmoryTemplate(int slot) {
        return getArmoryTemplate(getSupportCombatMode(), slot);
    }

    public ItemStack getArmoryTemplate(String mode, int slot) {
        if (slot < 0 || slot >= CombatSupportService.TEMPLATE_SLOT_COUNT) return ItemStack.EMPTY;
        ItemStack[] arr = getOrCreateArmoryTemplates(mode);
        return arr[slot] == null ? ItemStack.EMPTY : arr[slot];
    }

    public void setArmoryTemplate(int slot, ItemStack stack) {
        setArmoryTemplate(getSupportCombatMode(), slot, stack);
    }

    public void setArmoryTemplate(String mode, int slot, ItemStack stack) {
        if (slot < 0 || slot >= CombatSupportService.TEMPLATE_SLOT_COUNT) return;
        ItemStack[] arr = getOrCreateArmoryTemplates(mode);
        arr[slot] = (stack == null || stack.isEmpty()) ? ItemStack.EMPTY : stack.copyWithCount(1);
        setChanged();
        syncToClients();
    }
    public int getClientIdleCount() { return clientIdleCount; }
    public int getClientTotalCount() { return clientTotalCount; }
    public int getClientSeatCount() { return clientSeatCount; }
    public int getClientQueueSize() { return clientQueueSize; }
    public int getClientWorkspaceBoxCount() { return clientWorkspaceBoxCount; }
    public boolean getClientHasWarpUpgrade() { return clientHasWarpUpgrade; }

    // ==================== NBT 持久化与客户端渲染同步 ====================

    private void syncScreenSummaryIfChanged(ServerLevel level) {
        int idle = getIdleWorkingMaidCount(level);
        int total = boundMaids.size();
        int seats = connectedSeats.size();
        int q = taskQueue.size();
        if (idle != clientIdleCount || total != clientTotalCount || seats != clientSeatCount || q != clientQueueSize) {
            clientIdleCount = idle;
            clientTotalCount = total;
            clientSeatCount = seats;
            clientQueueSize = q;
            syncToClients();
        }
    }

    public void syncToClients() {
        if (level != null && !level.isClientSide) {
            level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), Block.UPDATE_ALL);
        }
    }

    @Override
    protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.saveAdditional(tag, registries);
        tag.putString("StationName", stationName);
        if (ownerUuid != null) tag.putUUID("OwnerUuid", ownerUuid);
        tag.putString("OwnerName", ownerName);
        tag.putBoolean("UseWhitelist", useWhitelist);
        tag.putString("DispatchPolicy", dispatchPolicy.getSerializedName());
        tag.putInt("RoundRobinCursor", roundRobinCursor);
        tag.putString("AlertState", alertState.getSerializedName());
        tag.putString("AlertDetail", alertDetail);
        if (!alertDetailJson.isEmpty()) {
            tag.putString("AlertDetailJson", alertDetailJson);
        }
        tag.putBoolean("FilterBlacklist", filterIsBlacklist);
        tag.putBoolean("FilterGhostMigrated", filterGhostMigrated);
        tag.putInt("FoodSlotIndex", foodSlotIndex);
        tag.putBoolean("ShearFoliage", shearFoliage);

        tag.put("WirelessIoSlots", wirelessIoSlots.serializeNBT(registries));
        tag.put("FilterSlots", filterSlots.serializeNBT(registries));
        tag.put("CanteenSlots", canteenSlots.serializeNBT(registries));
        tag.put("UpgradeSlots", upgradeSlots.serializeNBT(registries));
        tag.put("FactoryCardSlots", factoryCardSlots.serializeNBT(registries));
        tag.putString("CraftingPolicy", craftingPolicy.getSerializedName());
        tag.putBoolean("CraftFallbackToHandcraft", craftFallbackToHandcraft);
        tag.putString("FactoryFrogAddress", factoryFrogAddress == null ? "" : factoryFrogAddress);

        tag.putInt("SupportCount", supportCount);
        tag.putString("SupportCombatMode", supportCombatMode);
        tag.putString("ArmoryIoTag", armoryIoTag == null ? "" : armoryIoTag);
        tag.putBoolean("SupportLowHpRetreat", supportLowHpRetreat);

        CompoundTag perModeTag = new CompoundTag();
        for (String mode : CombatSupportService.ALL_COMBAT_MODES) {
            CompoundTag mTag = new CompoundTag();
            mTag.putInt("AmmoCount", getSupportAmmoCount(mode));
            ListTag tplList = new ListTag();
            ItemStack[] arr = getOrCreateArmoryTemplates(mode);
            for (int i = 0; i < CombatSupportService.TEMPLATE_SLOT_COUNT; i++) {
                ItemStack st = arr[i];
                if (st != null && !st.isEmpty()) {
                    var saved = st.copyWithCount(1).saveOptional(registries);
                    tplList.add(saved instanceof CompoundTag ct ? ct : new CompoundTag());
                } else {
                    tplList.add(new CompoundTag());
                }
            }
            mTag.put("Slots", tplList);
            perModeTag.put(mode, mTag);
        }
        tag.put("ArmoryLoadouts", perModeTag);

        ListTag ioTagList = new ListTag();
        for (int i = 0; i < IO_SLOT_COUNT; i++) ioTagList.add(StringTag.valueOf(getIoTag(i)));
        tag.put("IoTags", ioTagList);

        byte[] protBytes = new byte[PROTECTED_SLOT_COUNT];
        for (int i = 0; i < PROTECTED_SLOT_COUNT; i++) protBytes[i] = (byte) (protectedSlots[i] ? 1 : 0);
        tag.putByteArray("ProtectedSlots", protBytes);

        ListTag seatList = new ListTag();
        for (BlockPos p : connectedSeats) {
            CompoundTag ct = new CompoundTag();
            ct.putLong("Pos", p.asLong());
            seatList.add(ct);
        }
        tag.put("Seats", seatList);

        ListTag maidList = new ListTag();
        for (BoundMaidEntry e : boundMaids) {
            CompoundTag m = new CompoundTag();
            m.putUUID("Uuid", e.maidUuid);
            m.putLong("SeatPos", e.seatPos.asLong());
            m.putString("Name", e.cachedName);
            maidList.add(m);
        }
        tag.put("BoundMaids", maidList);

        ListTag qList = new ListTag();
        for (StationTaskOrder o : taskQueue) qList.add(o.save());
        tag.put("TaskQueue", qList);

        ListTag accessListTag = new ListTag();
        for (Map.Entry<UUID, String> e : accessList.entrySet()) {
            CompoundTag p = new CompoundTag();
            p.putUUID("Uuid", e.getKey());
            p.putString("Name", e.getValue());
            accessListTag.add(p);
        }
        tag.put("AccessList", accessListTag);

        ListTag workspaceListTag = new ListTag();
        for (WorkspaceBox box : workspaceBoxes) {
            workspaceListTag.add(box.toTag());
        }
        tag.put("WorkspaceBoxes", workspaceListTag);

        if (!pendingArmoryHealNotices.isEmpty()) {
            ListTag healList = new ListTag();
            for (PendingArmoryHealNotice notice : pendingArmoryHealNotices) {
                CompoundTag nt = new CompoundTag();
                nt.putUUID("MaidUuid", notice.maidUuid());
                nt.putString("MaidName", notice.maidName());
                nt.putInt("Recovered", notice.recoveredCount());
                ListTag lostList = new ListTag();
                for (String s : notice.lostDetails()) {
                    lostList.add(StringTag.valueOf(s));
                }
                nt.put("Lost", lostList);
                healList.add(nt);
            }
            tag.put("PendingArmoryHealNotices", healList);
        }
    }

    @Override
    protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.loadAdditional(tag, registries);
        if (tag.contains("StationName")) {
            String loaded = tag.getString("StationName");
            stationName = (loaded == null || loaded.isBlank()) ? StationNames.DEFAULT_STATION_NAME : loaded;
        }
        ownerUuid = tag.hasUUID("OwnerUuid") ? tag.getUUID("OwnerUuid") : null;
        ownerName = tag.getString("OwnerName");
        if (tag.contains("UseWhitelist")) useWhitelist = tag.getBoolean("UseWhitelist");
        if (tag.contains("DispatchPolicy")) dispatchPolicy = DispatchPolicy.byName(tag.getString("DispatchPolicy"));
        roundRobinCursor = tag.getInt("RoundRobinCursor");
        if (tag.contains("AlertState")) {
            String as = tag.getString("AlertState");
            for (AlertState a : AlertState.values()) {
                if (a.getSerializedName().equals(as)) alertState = a;
            }
        }
        alertDetail = tag.getString("AlertDetail");
        alertDetailJson = tag.getString("AlertDetailJson");
        if (tag.contains("FilterBlacklist")) filterIsBlacklist = tag.getBoolean("FilterBlacklist");
        filterGhostMigrated = tag.getBoolean("FilterGhostMigrated");
        if (tag.contains("FoodSlotIndex")) {
            int fsi = tag.getInt("FoodSlotIndex");
            foodSlotIndex = (fsi >= 0 && fsi < 36) ? fsi : -1;
        } else {
            foodSlotIndex = 0;
        }
        if (tag.contains("ShearFoliage")) shearFoliage = tag.getBoolean("ShearFoliage");

        if (tag.contains("WirelessIoSlots")) wirelessIoSlots.deserializeNBT(registries, tag.getCompound("WirelessIoSlots"));
        if (tag.contains("FilterSlots")) filterSlots.deserializeNBT(registries, tag.getCompound("FilterSlots"));
        if (tag.contains("CanteenSlots")) canteenSlots.deserializeNBT(registries, tag.getCompound("CanteenSlots"));
        if (tag.contains("UpgradeSlots")) upgradeSlots.deserializeNBT(registries, tag.getCompound("UpgradeSlots"));
        if (tag.contains("FactoryCardSlots")) factoryCardSlots.deserializeNBT(registries, tag.getCompound("FactoryCardSlots"));
        if (tag.contains("CraftingPolicy")) craftingPolicy = CraftingPolicy.byName(tag.getString("CraftingPolicy"));
        if (tag.contains("CraftFallbackToHandcraft")) craftFallbackToHandcraft = tag.getBoolean("CraftFallbackToHandcraft");
        if (tag.contains("FactoryFrogAddress")) factoryFrogAddress = tag.getString("FactoryFrogAddress");

        if (tag.contains("SupportCount")) supportCount = Math.max(1, Math.min(4, tag.getInt("SupportCount")));
        if (tag.contains("SupportCombatMode")) {
            String cm = tag.getString("SupportCombatMode");
            supportCombatMode = ("ranged_attack".equals(cm)
                || "crossbow_attack".equals(cm)
                || "danmaku_attack".equals(cm)
                || ("gun_attack".equals(cm) && CombatSupportService.isGunModeAvailable()))
                ? cm : "attack";
        }
        if (tag.contains("ArmoryIoTag")) armoryIoTag = tag.getString("ArmoryIoTag");
        if (tag.contains("SupportLowHpRetreat")) supportLowHpRetreat = tag.getBoolean("SupportLowHpRetreat");
        initDefaultArmoryLoadouts();
        if (tag.contains("ArmoryLoadouts", Tag.TAG_COMPOUND)) {
            CompoundTag perModeTag = tag.getCompound("ArmoryLoadouts");
            for (String mode : CombatSupportService.ALL_COMBAT_MODES) {
                if (!perModeTag.contains(mode, Tag.TAG_COMPOUND)) continue;
                CompoundTag mTag = perModeTag.getCompound(mode);
                if (mTag.contains("AmmoCount")) {
                    supportAmmoCountByMode.put(mode, CombatSupportService.clampOrDefaultAmmoCount(mode, mTag.getInt("AmmoCount")));
                }
                if (mTag.contains("Slots", Tag.TAG_LIST)) {
                    ListTag tplList = mTag.getList("Slots", Tag.TAG_COMPOUND);
                    ItemStack[] arr = getOrCreateArmoryTemplates(mode);
                    for (int i = 0; i < Math.min(CombatSupportService.TEMPLATE_SLOT_COUNT, tplList.size()); i++) {
                        CompoundTag ct = tplList.getCompound(i);
                        ItemStack parsed = ct.isEmpty() ? ItemStack.EMPTY : ItemStack.parseOptional(registries, ct);
                        arr[i] = (!parsed.isEmpty() && CombatSupportService.validateTemplateSlot(i, mode, parsed).valid())
                            ? parsed
                            : ItemStack.EMPTY;
                    }
                }
            }
        } else if (tag.contains("ArmoryTemplate", Tag.TAG_LIST)) {
            // 兼容旧存档单套配装：平滑迁移到当前选中的战斗模式，且按槽位校验过滤不合规旧物
            ListTag tplList = tag.getList("ArmoryTemplate", Tag.TAG_COMPOUND);
            ItemStack[] arr = getOrCreateArmoryTemplates(supportCombatMode);
            for (int i = 0; i < Math.min(CombatSupportService.TEMPLATE_SLOT_COUNT, tplList.size()); i++) {
                CompoundTag ct = tplList.getCompound(i);
                ItemStack parsed = ct.isEmpty() ? ItemStack.EMPTY : ItemStack.parseOptional(registries, ct);
                if (!parsed.isEmpty() && CombatSupportService.validateTemplateSlot(i, supportCombatMode, parsed).valid()) {
                    arr[i] = parsed;
                }
            }
        }

        ListTag ioTagList = tag.getList("IoTags", Tag.TAG_STRING);
        for (int i = 0; i < IO_SLOT_COUNT; i++) {
            ioTags[i] = i < ioTagList.size() ? ioTagList.getString(i) : "";
        }

        byte[] protBytes = tag.getByteArray("ProtectedSlots");
        if (protBytes.length == PROTECTED_SLOT_COUNT) {
            for (int i = 0; i < PROTECTED_SLOT_COUNT; i++) protectedSlots[i] = protBytes[i] != 0;
        }

        connectedSeats.clear();
        ListTag seatList = tag.getList("Seats", Tag.TAG_COMPOUND);
        for (int i = 0; i < seatList.size(); i++) {
            connectedSeats.add(BlockPos.of(seatList.getCompound(i).getLong("Pos")));
        }

        boundMaids.clear();
        ListTag maidList = tag.getList("BoundMaids", Tag.TAG_COMPOUND);
        for (int i = 0; i < maidList.size(); i++) {
            CompoundTag m = maidList.getCompound(i);
            if (m.hasUUID("Uuid")) {
                boundMaids.add(new BoundMaidEntry(m.getUUID("Uuid"), BlockPos.of(m.getLong("SeatPos")), m.getString("Name")));
            }
        }

        taskQueue.clear();
        ListTag qList = tag.getList("TaskQueue", Tag.TAG_COMPOUND);
        for (int i = 0; i < qList.size(); i++) {
            taskQueue.addLast(StationTaskOrder.load(qList.getCompound(i)));
        }

        accessList.clear();
        ListTag accessListTag = tag.getList("AccessList", Tag.TAG_COMPOUND);
        for (int i = 0; i < accessListTag.size(); i++) {
            CompoundTag p = accessListTag.getCompound(i);
            if (p.hasUUID("Uuid")) accessList.put(p.getUUID("Uuid"), p.getString("Name"));
        }

        if (tag.contains("WorkspaceBoxes", Tag.TAG_LIST)) {
            workspaceBoxes.clear();
            ListTag wsTag = tag.getList("WorkspaceBoxes", Tag.TAG_COMPOUND);
            for (int i = 0; i < wsTag.size() && workspaceBoxes.size() < MAX_WORKSPACE_BOXES; i++) {
                WorkspaceBox box = WorkspaceBox.fromTag(wsTag.getCompound(i));
                if (box != null && box.isWithinDistanceOf(worldPosition, MAX_WORKSPACE_DISTANCE)) {
                    List<WorkspaceBox> candidate = new ArrayList<>(workspaceBoxes.size() + 1);
                    candidate.addAll(workspaceBoxes);
                    candidate.add(box);
                    if (WorkspaceBox.computeUnionVolume(candidate) <= MAX_WORKSPACE_VOLUME) {
                        workspaceBoxes.add(box);
                    }
                }
            }
            workspaceIndex.clearAllCaches();
            workspaceInitialScanPending = !workspaceBoxes.isEmpty();
        }

        pendingArmoryHealNotices.clear();
        if (tag.contains("PendingArmoryHealNotices", Tag.TAG_LIST)) {
            ListTag healList = tag.getList("PendingArmoryHealNotices", Tag.TAG_COMPOUND);
            for (int i = 0; i < healList.size() && pendingArmoryHealNotices.size() < MAX_PENDING_ARMORY_HEAL_NOTICES; i++) {
                CompoundTag nt = healList.getCompound(i);
                UUID id = nt.hasUUID("MaidUuid") ? nt.getUUID("MaidUuid") : new UUID(0L, 0L);
                String name = nt.getString("MaidName");
                int rec = Math.max(0, nt.getInt("Recovered"));
                List<String> lostItems = new ArrayList<>();
                ListTag lostTag = nt.getList("Lost", Tag.TAG_STRING);
                for (int j = 0; j < lostTag.size(); j++) {
                    String s = lostTag.getString(j);
                    if (!s.isBlank()) lostItems.add(s);
                }
                if (rec > 0 || !lostItems.isEmpty()) {
                    pendingArmoryHealNotices.add(new PendingArmoryHealNotice(
                        id, name.isBlank() ? "女仆" : name, rec, List.copyOf(lostItems)
                    ));
                }
            }
        }

        // 客户端同步摘要字段
        if (tag.contains("ClientIdle")) clientIdleCount = tag.getInt("ClientIdle");
        if (tag.contains("ClientTotal")) clientTotalCount = tag.getInt("ClientTotal");
        if (tag.contains("ClientSeats")) clientSeatCount = tag.getInt("ClientSeats");
        if (tag.contains("ClientQueue")) clientQueueSize = tag.getInt("ClientQueue");
        if (tag.contains("ClientWorkspaceBoxes")) clientWorkspaceBoxCount = tag.getInt("ClientWorkspaceBoxes");
        if (tag.contains("ClientHasWarpUpgrade")) clientHasWarpUpgrade = tag.getBoolean("ClientHasWarpUpgrade");
    }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        CompoundTag tag = new CompoundTag();
        tag.putString("StationName", stationName);
        tag.putString("AlertState", alertState.getSerializedName());
        tag.putString("AlertDetail", alertDetail);
        if (!alertDetailJson.isEmpty()) {
            tag.putString("AlertDetailJson", alertDetailJson);
        }
        int idle = (level instanceof ServerLevel sl) ? getIdleWorkingMaidCount(sl) : clientIdleCount;
        tag.putInt("ClientIdle", idle);
        tag.putInt("ClientTotal", boundMaids.size());
        tag.putInt("ClientSeats", connectedSeats.size());
        tag.putInt("ClientQueue", taskQueue.size());
        tag.putInt("ClientWorkspaceBoxes", workspaceBoxes.size());
        tag.putBoolean("ClientHasWarpUpgrade", hasWarpDispatchUpgrade());
        return tag;
    }

    @Nullable
    @Override
    public Packet<ClientGamePacketListener> getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }
}
