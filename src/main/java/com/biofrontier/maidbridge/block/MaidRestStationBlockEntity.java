package com.biofrontier.maidbridge.block;

import com.biofrontier.maidbridge.api.MaidBridgeTaskRegistry;
import com.biofrontier.maidbridge.data.MaidTerminalData;
import com.biofrontier.maidbridge.data.OrderTracker;
import com.biofrontier.maidbridge.data.StationRegistryData;
import com.biofrontier.maidbridge.data.StationTaskOrder;
import com.biofrontier.maidbridge.maid.jobs.SchematicBuildManager;
import com.biofrontier.maidbridge.maid.MaidBridgeExtension;
import com.biofrontier.maidbridge.maid.TerminalBehavior;
import com.biofrontier.maidbridge.maid.WirelessIORouter;
import com.biofrontier.maidbridge.menu.MaidRestStationMenu;
import com.biofrontier.maidbridge.registry.ModBlockEntities;
import com.github.tartaricacid.touhoulittlemaid.api.task.IMaidTask;
import com.github.tartaricacid.touhoulittlemaid.entity.chatbubble.implement.TextChatBubbleData;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.entity.task.TaskManager;
import com.github.tartaricacid.touhoulittlemaid.item.ItemWirelessIO;
import com.simibubi.create.content.contraptions.actors.seat.SeatBlock;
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
    public static final int PROTECTED_SLOT_COUNT = 38;
    public static final int MAX_QUEUE_SIZE = 32;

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

    private String stationName = "默认休息站";
    @Nullable
    private UUID ownerUuid;
    private String ownerName = "";
    private boolean useWhitelist = true;
    private final Map<UUID, String> accessList = new LinkedHashMap<>();

    private DispatchPolicy dispatchPolicy = DispatchPolicy.ROUND_ROBIN;
    private int roundRobinCursor = 0;

    private AlertState alertState = AlertState.NONE;
    private String alertDetail = "";
    private int cuckooTimerTicks = 0;
    private int cuckooSecondChimeDelay = -1;

    private final List<BlockPos> connectedSeats = new ArrayList<>();
    private final List<BoundMaidEntry> boundMaids = new ArrayList<>();
    private final Deque<StationTaskOrder> taskQueue = new ArrayDeque<>();

    private final String[] ioTags = new String[IO_SLOT_COUNT];
    private final boolean[] protectedSlots = new boolean[PROTECTED_SLOT_COUNT];
    private boolean filterIsBlacklist = true;
    private boolean shearFoliage = false;

    private boolean seatRescanPending = false;
    private int tickCounter = 0;

    // 客户端屏面显示缓存（从 updateTag 同步）
    private int clientIdleCount = 0;
    private int clientTotalCount = 0;
    private int clientSeatCount = 0;
    private int clientQueueSize = 0;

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

    public MaidRestStationBlockEntity(BlockPos pos, BlockState state) {
        super(ModBlockEntities.MAID_REST_STATION.get(), pos, state);
        Arrays.fill(ioTags, "");
        // 默认仅保护主手(36)与副手(37)，避免把无扩展背包女仆的全部 6 格基础背包锁死导致无法卸货
        protectedSlots[36] = true;
        protectedSlots[37] = true;
    }

    // ==================== 生命周期与 Ticker ====================

    public void onStationInitialized(ServerLevel level) {
        StationRegistryData.get(level).registerOrUpdate(worldPosition, stationName);
        rescanSeats(level);
        syncToClients();
    }

    public void onStationBroken(ServerLevel level) {
        StationRegistryData.get(level).remove(worldPosition);
        // 解除所有女仆绑定并切为休闲模式（保持 Home）
        for (BoundMaidEntry entry : new ArrayList<>(boundMaids)) {
            Entity entity = level.getEntity(entry.maidUuid);
            if (entity instanceof EntityMaid maid) {
                detachMaidToIdle(maid, Component.translatable("bubble.biocomputer_maid_bridge.station_broken"));
            }
        }
        boundMaids.clear();
        taskQueue.clear();

        // 掉落饰品栏与过滤槽内的真实物品
        for (int i = 0; i < wirelessIoSlots.getSlots(); i++) {
            ItemStack st = wirelessIoSlots.getStackInSlot(i);
            if (!st.isEmpty()) Containers.dropItemStack(level, worldPosition.getX() + 0.5, worldPosition.getY() + 0.5, worldPosition.getZ() + 0.5, st);
        }
        for (int i = 0; i < filterSlots.getSlots(); i++) {
            ItemStack st = filterSlots.getStackInSlot(i);
            if (!st.isEmpty()) Containers.dropItemStack(level, worldPosition.getX() + 0.5, worldPosition.getY() + 0.5, worldPosition.getZ() + 0.5, st);
        }
    }

    public static void serverTick(Level level, BlockPos pos, BlockState state, MaidRestStationBlockEntity be) {
        if (!(level instanceof ServerLevel sl)) return;
        be.tickCounter++;

        // 1. 坐垫重扫描（邻格变化触发或每 40 tick 定期核验坐垫是否被破坏）
        if (be.seatRescanPending || be.tickCounter % 40 == 0) {
            be.seatRescanPending = false;
            be.rescanSeats(sl);
        }

        // 2. 告警布谷鸟时钟音效 & 满包自动解除检测
        if (be.alertState.isAlerting()) {
            be.tickCuckooAlert(sl);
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

        // 4. 每 40 tick 刷新一次客户端屏面数字缓存
        if (be.tickCounter % 40 == 0) {
            be.syncScreenSummaryIfChanged(sl);
        }
    }

    private void tickCuckooAlert(ServerLevel level) {
        // 第二声叮咚（仿 Create CuckooClockBlockEntity 的 0.5f -> 0.793701f 双音报时）
        if (cuckooSecondChimeDelay >= 0) {
            cuckooSecondChimeDelay--;
            if (cuckooSecondChimeDelay == 0) {
                playCuckooSound(level, false);
                cuckooSecondChimeDelay = -1;
            }
        }
        if (cuckooTimerTicks <= 0) {
            playCuckooSound(level, true);
            cuckooSecondChimeDelay = 16;
            cuckooTimerTicks = 200; // 每 10 秒循环一次布谷鸟提示音
        } else {
            cuckooTimerTicks--;
        }
    }

    private void playCuckooSound(ServerLevel level, boolean firstChime) {
        double x = worldPosition.getX() + 0.5;
        double y = worldPosition.getY() + 1.5;
        double z = worldPosition.getZ() + 0.5;
        if (firstChime) {
            level.playSound(null, x, y, z, SoundEvents.NOTE_BLOCK_CHIME.value(), SoundSource.BLOCKS, 1.5f, 0.5f);
            level.playSound(null, x, y, z, SoundEvents.CHEST_OPEN, SoundSource.BLOCKS, 0.2f, 2.0f);
        } else {
            level.playSound(null, x, y, z, SoundEvents.NOTE_BLOCK_CHIME.value(), SoundSource.BLOCKS, 1.5f, 0.793701f);
            level.playSound(null, x, y, z, SoundEvents.CHEST_CLOSE, SoundSource.BLOCKS, 0.2f, 2.0f);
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
                }
            }
        }
        if (!anyStillFull) {
            setAlertState(level, AlertState.NONE, "");
        }
    }

    // ==================== 坐垫 BFS 扩容与女仆绑定 ====================

    public void scheduleSeatRescan(ServerLevel level) {
        this.seatRescanPending = true;
    }

    /**
     * 以底层两格（BOTTOM_LEFT + BOTTOM_RIGHT）的外围同一高度水平四向为起点执行 BFS，
     * 仅识别机械动力原版 16 色坐垫（SeatBlock），单站上限 8 座。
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
            Entity entity = level.getEntity(entry.maidUuid);
            if (!seatSet.contains(entry.seatPos)) {
                if (entity instanceof EntityMaid maid) {
                    detachMaidToIdle(maid, Component.translatable("bubble.biocomputer_maid_bridge.seat_removed"));
                }
                it.remove();
                listChanged = true;
                continue;
            }
            if (entity instanceof EntityMaid maid) {
                if (!maid.isAlive()) {
                    it.remove();
                    listChanged = true;
                } else {
                    entry.cachedName = maid.getDisplayName().getString();
                    // 若女仆被外部切换到了其他模式，自动从本站注销
                    if (!MaidBridgeExtension.TERMINAL_TASK_UID.equals(maid.getTask().getUid())) {
                        MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
                        if (data.isBound() && worldPosition.equals(data.getStationPos())) {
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
     * 严格仅限机械动力原版 16 色坐垫（排除 Create: Interiors 等子类椅子）。
     */
    public static boolean isCreateOriginalSeat(Level level, BlockPos pos) {
        if (!level.isLoaded(pos)) return false;
        Block b = level.getBlockState(pos).getBlock();
        return b instanceof SeatBlock && "create".equals(BuiltInRegistries.BLOCK.getKey(b).getNamespace());
    }

    public static void detachMaidToIdle(EntityMaid maid, @Nullable Component bubbleMsg) {
        MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
        BlockPos oldSeat = data.getSeatPos();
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
        data.bind(worldPosition, freeSeat);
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

    public boolean enqueueOrder(ServerLevel level, StationTaskOrder order) {
        // 0. 主动卸货智能防堵：若当前既无女仆在外出作业，也无任何女仆带有可卸货物品，直接忽略这条空包卸货单，避免堵死队列
        if (order.kind() == StationTaskOrder.OrderKind.DEPOSIT
            && !hasAnyBusyMaid(level)
            && !anyBoundMaidHasDepositableItem(level, order.ioTag())) {
            return true;
        }
        // 1. 队内去重：队列里已有完全等价的任务就不重复入队
        for (StationTaskOrder existing : taskQueue) {
            if (order.isEquivalentTo(existing)) {
                return true;
            }
        }
        // 2. 在途去重：小队里已有女仆正在执行完全等价的任务，不重复派出第二只女仆抢同一块地
        for (BoundMaidEntry entry : boundMaids) {
            Entity e = level.getEntity(entry.maidUuid);
            if (e instanceof EntityMaid maid) {
                MaidTerminalData td = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
                if (td.hasActiveOrder() && order.isEquivalentTo(td.getActiveOrder())) {
                    return true;
                }
            }
        }
        if (taskQueue.size() >= MAX_QUEUE_SIZE) {
            return false;
        }
        taskQueue.addLast(order);
        setChanged();
        tryDispatchQueuedOrder(level);
        syncToClients();
        return true;
    }

    /**
     * 蓝图多女仆协建派单：
     * 自动征召当前空闲女仆人数的一半（最低 1 名）共同承建同一张蓝图，共享同一个 batchId 与 jobId。
     */
    public int enqueueCollaborativeSchematicBuild(ServerLevel level, StationTaskOrder baseOrder, UUID jobId) {
        int idleCount = collectIdleWorkingMaids(level).size();
        int recruitCount = Math.max(1, idleCount / 2);
        UUID batchId = OrderTracker.startBatch(baseOrder.sourceComputerKey(), recruitCount);
        for (int i = 0; i < recruitCount; i++) {
            if (taskQueue.size() >= MAX_QUEUE_SIZE) {
                OrderTracker.markWorkerDone(batchId, OrderTracker.STATUS_RECALLED);
                continue;
            }
            taskQueue.addLast(baseOrder.withBatchAndJob(batchId, jobId));
        }
        setChanged();
        tryDispatchQueuedOrder(level);
        syncToClients();
        return recruitCount;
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
        boolean hasTool = !chosen.getMainHandItem().isEmpty();
        data.startOrder(order, level.getGameTime(), hasTool);
        chosen.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        TerminalBehavior.dismountFromSeat(level, chosen, data.getSeatPos(), order.targetPos());
        // 出发瞬间把 SchedulePos.workPos 移到女仆脚下，防止 SchedulePos.tick(每40刻) 把她用紫粒子拉回坐垫
        chosen.getSchedulePos().setWorkPos(chosen.blockPosition());
        chosen.restrictTo(chosen.blockPosition(), 32);
        chosen.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
            Component.translatable("bubble.biocomputer_maid_bridge.order_accepted")
        ));

        // 若此前是无法到达告警，成功派单时自动解除
        if (alertState == AlertState.UNREACHABLE) {
            setAlertState(level, AlertState.NONE, "");
        }
    }

    private boolean hasAnyBusyMaid(ServerLevel level) {
        for (BoundMaidEntry entry : boundMaids) {
            Entity e = level.getEntity(entry.maidUuid);
            if (e instanceof EntityMaid maid && maid.isAlive()) {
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

    public void cancelQueuedOrder(int index) {
        if (index < 0 || index >= taskQueue.size()) return;
        int cur = 0;
        var it = taskQueue.iterator();
        while (it.hasNext()) {
            StationTaskOrder ord = it.next();
            if (cur == index) {
                OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_RECALLED);
                it.remove();
                setChanged();
                syncToClients();
                return;
            }
            cur++;
        }
    }

    public void clearTaskQueue() {
        if (!taskQueue.isEmpty()) {
            for (StationTaskOrder ord : taskQueue) {
                OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_RECALLED);
            }
            taskQueue.clear();
            setChanged();
            syncToClients();
        }
    }

    private String computeOrderWaitReason(ServerLevel level, StationTaskOrder order, List<EntityMaid> allIdle, boolean anyBusy) {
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
        List<EntityMaid> list = new ArrayList<>();
        for (BoundMaidEntry entry : boundMaids) {
            Entity e = level.getEntity(entry.maidUuid);
            if (!(e instanceof EntityMaid maid) || !maid.isAlive()) continue;
            if (!MaidBridgeExtension.TERMINAL_TASK_UID.equals(maid.getTask().getUid())) continue;
            if (!maid.isHomeModeEnable()) continue;
            // 严格遵守女仆日程表：仅工作时间（Activity.WORK）接受派单
            if (maid.getScheduleDetail() != Activity.WORK) continue;

            MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
            if (!data.hasActiveOrder() && !data.isAwaitingFullClear()) {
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
            for (StationTaskOrder ord : taskQueue) {
                OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_RECALLED);
                if (ord.jobId() != null) SchematicBuildManager.cleanupSession(level, ord.jobId());
            }
            taskQueue.clear();
        } else {
            taskQueue.removeIf(o -> {
                boolean match = filter.equalsIgnoreCase(o.modeKey())
                    || (o.externalTaskId() != null && filter.equalsIgnoreCase(o.externalTaskId().toString()));
                if (match) {
                    OrderTracker.markWorkerDone(o.batchId(), OrderTracker.STATUS_RECALLED);
                    if (o.jobId() != null) SchematicBuildManager.cleanupSession(level, o.jobId());
                }
                return match;
            });
        }

        for (BoundMaidEntry entry : boundMaids) {
            Entity e = level.getEntity(entry.maidUuid);
            if (!(e instanceof EntityMaid maid)) continue;
            MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
            if (!data.hasActiveOrder()) continue;
            StationTaskOrder ord = data.getActiveOrder();
            if (!filter.isEmpty()) {
                boolean match = filter.equalsIgnoreCase(ord.modeKey())
                    || (ord.externalTaskId() != null && filter.equalsIgnoreCase(ord.externalTaskId().toString()));
                if (!match) continue;
            }
            if (ord != null) {
                OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_RECALLED);
                if (ord.jobId() != null) {
                    SchematicBuildManager.cleanupSession(level, ord.jobId());
                }
            }
            data.clearOrder();
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
            maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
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
        Entity e = level.getEntity(maidUuid);
        if (e instanceof EntityMaid maid) {
            MaidTerminalData data = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
            if (data.hasActiveOrder()) {
                StationTaskOrder ord = data.getActiveOrder();
                if (ord != null) {
                    OrderTracker.markWorkerDone(ord.batchId(), OrderTracker.STATUS_RECALLED);
                    SchematicBuildManager.releaseMaidClaims(ord.jobId(), maid.getUUID());
                }
                data.clearOrder();
                maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
                maid.getChatBubbleManager().addChatBubble(TextChatBubbleData.type2(
                    Component.translatable("bubble.biocomputer_maid_bridge.recalled")
                ));
            }
        }
        setChanged();
        syncToClients();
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
        boolean changed = this.alertState != newState || !this.alertDetail.equals(detail);
        this.alertState = newState;
        this.alertDetail = detail == null ? "" : detail;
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
        if (operatorId == null) return true; // 无人名签名的能工智人允许访问
        if (ownerUuid.equals(operatorId)) return true; // 管理员始终拥有最高权限
        boolean listed = accessList.containsKey(operatorId);
        return useWhitelist ? listed : !listed;
    }

    public boolean isAdmin(@Nullable UUID playerId) {
        return ownerUuid == null || (playerId != null && ownerUuid.equals(playerId));
    }

    public void setOwner(UUID uuid, String name) {
        this.ownerUuid = uuid;
        this.ownerName = name == null ? "" : name;
        setChanged();
    }

    public void setStationName(ServerLevel level, String newName) {
        String clean = newName == null ? "" : newName.trim();
        if (clean.length() > 32) clean = clean.substring(0, 32);
        if (clean.isEmpty()) clean = "默认休息站";
        this.stationName = clean;
        StationRegistryData.get(level).registerOrUpdate(worldPosition, clean);
        setChanged();
        syncToClients();
    }

    public void setDispatchPolicy(DispatchPolicy policy) {
        this.dispatchPolicy = policy == null ? DispatchPolicy.ROUND_ROBIN : policy;
        setChanged();
        syncToClients();
    }

    public void setIoTag(int slot, String tag) {
        if (slot < 0 || slot >= IO_SLOT_COUNT) return;
        String clean = tag == null ? "" : tag.trim();
        if (clean.length() > 24) clean = clean.substring(0, 24);
        ioTags[slot] = clean;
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
        return protectedSlots[index];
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
        tag.putInt("SeatCount", connectedSeats.size());
        tag.putInt("QueueSize", taskQueue.size());
        tag.putBoolean("FilterBlacklist", filterIsBlacklist);
        tag.putBoolean("ShearFoliage", shearFoliage);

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

        // 女仆列表实时状态
        ListTag maidList = new ListTag();
        for (BoundMaidEntry entry : boundMaids) {
            CompoundTag mTag = new CompoundTag();
            mTag.putUUID("Uuid", entry.maidUuid);
            mTag.putString("Name", entry.cachedName);
            mTag.putLong("SeatPos", entry.seatPos.asLong());

            Entity e = level.getEntity(entry.maidUuid);
            if (e instanceof EntityMaid maid) {
                mTag.putInt("EntityId", maid.getId());
                mTag.putString("Name", maid.getDisplayName().getString());
                MaidTerminalData td = maid.getOrCreateData(MaidBridgeExtension.TERMINAL_DATA_KEY, new MaidTerminalData());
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
                mTag.putBoolean("Loaded", true);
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

    // ==================== Getters ====================

    public String getStationName() { return stationName; }
    public AlertState getAlertState() { return alertState; }
    public String getAlertDetail() { return alertDetail; }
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
    public int getClientIdleCount() { return clientIdleCount; }
    public int getClientTotalCount() { return clientTotalCount; }
    public int getClientSeatCount() { return clientSeatCount; }
    public int getClientQueueSize() { return clientQueueSize; }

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
        tag.putBoolean("FilterBlacklist", filterIsBlacklist);
        tag.putBoolean("ShearFoliage", shearFoliage);

        tag.put("WirelessIoSlots", wirelessIoSlots.serializeNBT(registries));
        tag.put("FilterSlots", filterSlots.serializeNBT(registries));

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
    }

    @Override
    protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        super.loadAdditional(tag, registries);
        if (tag.contains("StationName")) stationName = tag.getString("StationName");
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
        if (tag.contains("FilterBlacklist")) filterIsBlacklist = tag.getBoolean("FilterBlacklist");
        if (tag.contains("ShearFoliage")) shearFoliage = tag.getBoolean("ShearFoliage");

        if (tag.contains("WirelessIoSlots")) wirelessIoSlots.deserializeNBT(registries, tag.getCompound("WirelessIoSlots"));
        if (tag.contains("FilterSlots")) filterSlots.deserializeNBT(registries, tag.getCompound("FilterSlots"));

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

        // 客户端同步摘要字段
        if (tag.contains("ClientIdle")) clientIdleCount = tag.getInt("ClientIdle");
        if (tag.contains("ClientTotal")) clientTotalCount = tag.getInt("ClientTotal");
        if (tag.contains("ClientSeats")) clientSeatCount = tag.getInt("ClientSeats");
        if (tag.contains("ClientQueue")) clientQueueSize = tag.getInt("ClientQueue");
    }

    @Override
    public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
        CompoundTag tag = new CompoundTag();
        tag.putString("StationName", stationName);
        tag.putString("AlertState", alertState.getSerializedName());
        tag.putString("AlertDetail", alertDetail);
        int idle = (level instanceof ServerLevel sl) ? getIdleWorkingMaidCount(sl) : clientIdleCount;
        tag.putInt("ClientIdle", idle);
        tag.putInt("ClientTotal", boundMaids.size());
        tag.putInt("ClientSeats", connectedSeats.size());
        tag.putInt("ClientQueue", taskQueue.size());
        return tag;
    }

    @Nullable
    @Override
    public Packet<ClientGamePacketListener> getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }
}
