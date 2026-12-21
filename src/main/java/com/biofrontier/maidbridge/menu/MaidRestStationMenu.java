package com.biofrontier.maidbridge.menu;

import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.biofrontier.maidbridge.registry.ModBlocks;
import com.biofrontier.maidbridge.registry.ModMenus;
import com.github.tartaricacid.touhoulittlemaid.item.ItemWirelessIO;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerLevelAccess;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;
import net.neoforged.neoforge.items.SlotItemHandler;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

import java.util.function.BooleanSupplier;

/**
 * 「女仆休息站」5 标签页管理容器：
 * - Tab 0：小队总览（无物品槽，隐藏玩家背包以腾出大视野）
 * - Tab 1：任务队列（实时查看/诊断/单条取消或清空排队任务）
 * - Tab 2：隙间配置（6 格隙间饰品槽 + 玩家背包）
 * - Tab 3：防误存过滤（38 格可视化红叉矩阵 + 9 格全局过滤槽 + 玩家背包）
 * - Tab 4：访问权限（在线玩家黑白名单勾选）
 */
public class MaidRestStationMenu extends AbstractContainerMenu {
    public static final int TAB_OVERVIEW = 0;
    public static final int TAB_QUEUE = 1;
    public static final int TAB_WIRELESS_IO = 2;
    public static final int TAB_FILTER = 3;
    public static final int TAB_ACCESS = 4;

    public static final int GUI_WIDTH = 296;
    public static final int GUI_HEIGHT = 262;

    private final BlockPos stationPos;
    @Nullable
    private final MaidRestStationBlockEntity blockEntity;
    private final ContainerLevelAccess access;
    private final Player viewer;
    private int liveSyncTick = 0;

    private int activeTab = TAB_OVERVIEW;
    private CompoundTag snapshot = new CompoundTag();
    @Nullable
    private Runnable snapshotListener;

    // 客户端构造（从 openMenu 额外缓冲区读取坐标和初始快照）
    public MaidRestStationMenu(int containerId, Inventory playerInv, FriendlyByteBuf extraData) {
        this(containerId, playerInv, extraData.readBlockPos(), extraData.readNbt());
    }

    private MaidRestStationMenu(int containerId, Inventory playerInv, BlockPos pos, @Nullable CompoundTag initialSnapshot) {
        super(ModMenus.MAID_REST_STATION.get(), containerId);
        this.stationPos = pos;
        this.viewer = playerInv.player;
        this.blockEntity = playerInv.player.level().getBlockEntity(pos) instanceof MaidRestStationBlockEntity be ? be : null;
        this.access = ContainerLevelAccess.create(playerInv.player.level(), pos);
        if (initialSnapshot != null) this.snapshot = initialSnapshot;
        initSlots(playerInv);
    }

    // 服务端构造
    public MaidRestStationMenu(int containerId, Inventory playerInv, MaidRestStationBlockEntity be) {
        super(ModMenus.MAID_REST_STATION.get(), containerId);
        this.stationPos = be.getBlockPos();
        this.viewer = playerInv.player;
        this.blockEntity = be;
        this.access = ContainerLevelAccess.create(be.getLevel(), be.getBlockPos());
        initSlots(playerInv);
    }

    private void initSlots(Inventory playerInv) {
        IItemHandler ioHandler = blockEntity != null ? blockEntity.getWirelessIoSlots() : new ItemStackHandler(MaidRestStationBlockEntity.IO_SLOT_COUNT);
        IItemHandler filterHandler = blockEntity != null ? blockEntity.getFilterSlots() : new ItemStackHandler(MaidRestStationBlockEntity.FILTER_SLOT_COUNT);

        // 0..5：6 个隙间槽（仅在 Tab 1 显示，两列三行配蛙港标签框，间距更宽敞）
        for (int i = 0; i < MaidRestStationBlockEntity.IO_SLOT_COUNT; i++) {
            int col = i / 3;
            int row = i % 3;
            int x = 20 + col * 136;
            int y = 56 + row * 30;
            addSlot(new ConditionalHandlerSlot(ioHandler, i, x, y, () -> activeTab == TAB_WIRELESS_IO, stack -> stack.getItem() instanceof ItemWirelessIO));
        }

        // 6..14：9 个防误存全局过滤槽（仅在 Tab 2 右侧显示，3x3 排布）
        for (int i = 0; i < MaidRestStationBlockEntity.FILTER_SLOT_COUNT; i++) {
            int col = i % 3;
            int row = i / 3;
            int x = 212 + col * 20;
            int y = 72 + row * 20;
            addSlot(new ConditionalHandlerSlot(filterHandler, i, x, y, () -> activeTab == TAB_FILTER, s -> true));
        }

        // 15..50：玩家背包（仅在 Tab 1 / Tab 2 显示，整体下移至 y=172 彻底告别挤压）
        int invStartX = 68;
        int invStartY = 172;
        for (int row = 0; row < 3; row++) {
            for (int col = 0; col < 9; col++) {
                addSlot(new ConditionalPlayerSlot(playerInv, col + row * 9 + 9, invStartX + col * 18, invStartY + row * 18, this::showsInventory));
            }
        }
        for (int col = 0; col < 9; col++) {
            addSlot(new ConditionalPlayerSlot(playerInv, col, invStartX + col * 18, invStartY + 58, this::showsInventory));
        }
    }

    public boolean showsInventory() {
        return activeTab == TAB_WIRELESS_IO || activeTab == TAB_FILTER;
    }

    public int getActiveTab() {
        return activeTab;
    }

    public void setActiveTab(int tab) {
        if (tab >= TAB_OVERVIEW && tab <= TAB_ACCESS) {
            this.activeTab = tab;
        }
    }

    public BlockPos getStationPos() {
        return stationPos;
    }

    public CompoundTag getSnapshot() {
        return snapshot;
    }

    public void applySnapshot(CompoundTag tag) {
        this.snapshot = tag;
        if (snapshotListener != null) {
            snapshotListener.run();
        }
    }

    public void setSnapshotListener(@Nullable Runnable listener) {
        this.snapshotListener = listener;
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        if (!showsInventory()) return ItemStack.EMPTY;
        Slot slot = this.slots.get(index);
        if (!slot.hasItem() || !slot.isActive()) return ItemStack.EMPTY;

        ItemStack raw = slot.getItem();
        ItemStack copy = raw.copy();

        int stationSlotCount = MaidRestStationBlockEntity.IO_SLOT_COUNT + MaidRestStationBlockEntity.FILTER_SLOT_COUNT; // 15
        if (index < stationSlotCount) {
            // 休息站槽 -> 玩家背包
            if (!moveItemStackTo(raw, stationSlotCount, this.slots.size(), true)) {
                return ItemStack.EMPTY;
            }
        } else {
            // 玩家背包 -> 当前激活标签页对应的槽位
            if (activeTab == TAB_WIRELESS_IO && raw.getItem() instanceof ItemWirelessIO) {
                if (!moveItemStackTo(raw, 0, MaidRestStationBlockEntity.IO_SLOT_COUNT, false)) {
                    return ItemStack.EMPTY;
                }
            } else if (activeTab == TAB_FILTER) {
                if (!moveItemStackTo(raw, MaidRestStationBlockEntity.IO_SLOT_COUNT, stationSlotCount, false)) {
                    return ItemStack.EMPTY;
                }
            } else {
                return ItemStack.EMPTY;
            }
        }

        if (raw.isEmpty()) {
            slot.set(ItemStack.EMPTY);
        } else {
            slot.setChanged();
        }
        return copy;
    }

    @Override
    public void broadcastChanges() {
        super.broadcastChanges();
        // 在「小队总览」与「任务队列」页签下每秒自动推送最新快照，实现真正的实时监控
        if (blockEntity != null && viewer instanceof ServerPlayer sp && sp.level() instanceof ServerLevel sl) {
            if (activeTab == TAB_OVERVIEW || activeTab == TAB_QUEUE) {
                liveSyncTick++;
                if (liveSyncTick >= 20) {
                    liveSyncTick = 0;
                    PacketDistributor.sendToPlayer(sp, new StationSyncPayloads.StationSnapshotPayload(stationPos, blockEntity.buildGuiSnapshot(sl)));
                }
            } else {
                liveSyncTick = 0;
            }
        }
    }

    @Override
    public boolean stillValid(Player player) {
        return stillValid(access, player, ModBlocks.MAID_REST_STATION.get());
    }

    private static final class ConditionalHandlerSlot extends SlotItemHandler {
        private final BooleanSupplier activeCheck;
        private final java.util.function.Predicate<ItemStack> validator;

        ConditionalHandlerSlot(IItemHandler itemHandler, int index, int x, int y, BooleanSupplier activeCheck, java.util.function.Predicate<ItemStack> validator) {
            super(itemHandler, index, x, y);
            this.activeCheck = activeCheck;
            this.validator = validator;
        }

        @Override
        public boolean isActive() {
            return activeCheck.getAsBoolean();
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return isActive() && validator.test(stack);
        }
    }

    private static final class ConditionalPlayerSlot extends Slot {
        private final BooleanSupplier activeCheck;

        ConditionalPlayerSlot(Inventory inv, int index, int x, int y, BooleanSupplier activeCheck) {
            super(inv, index, x, y);
            this.activeCheck = activeCheck;
        }

        @Override
        public boolean isActive() {
            return activeCheck.getAsBoolean();
        }
    }
}
