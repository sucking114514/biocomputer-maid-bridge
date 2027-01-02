package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.block.AlertState;
import com.lingsan1225.maiddispatch.block.CraftingPolicy;
import com.lingsan1225.maiddispatch.block.DispatchPolicy;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.maid.CombatSupportService;
import com.lingsan1225.maiddispatch.maid.StandardIoTag;
import com.lingsan1225.maiddispatch.menu.MaidRestStationMenu;
import com.lingsan1225.maiddispatch.menu.StationSyncPayloads;
import com.lingsan1225.maiddispatch.menu.StationSyncPayloads.Action;
import com.lingsan1225.maiddispatch.menu.StationSyncPayloads.StationActionPayload;
import com.lingsan1225.maiddispatch.menu.StationSyncPayloads.StationArmoryTemplatePayload;
import com.lingsan1225.maiddispatch.menu.StationSyncPayloads.StationFilterTemplatePayload;
import com.lingsan1225.maiddispatch.phone.StationNames;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.ChatFormatting;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.renderer.Rect2i;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 「女仆休息站」5 标签页管理界面：
 * 100% 原生复用 Create: Biotech 的黄铜工业风九宫格 Sprites，与能工智人 GUI 视觉完全一致。
 *
 * - Tab 0 小队总览：连通坐垫数、调度策略、全队召回、女仆头像/名字/状态/任务简称/背包格数/调序/单人召回/打开背包
 * - Tab 1 任务队列：实时查看排队任务、目标坐标与等待原因，支持单条取消与一键清空队列
 * - Tab 2 隙间配置：6 个隙间饰品槽 + 每槽独立蛙港式标签框
 * - Tab 3 防误存过滤：38 格可视化红叉禁止卸货矩阵（6x6 背包 + 2 格主副手）+ 9 格全局过滤槽 + 黑白名单
 * - Tab 4 访问权限：每站独立，管理员可勾选当前在线玩家进白/黑名单
 */
public class MaidRestStationScreen extends AbstractContainerScreen<MaidRestStationMenu> {
    private static final List<String> IO_TAG_PRESETS = StandardIoTag.PRESETS;

    private ScrollingEditBox stationNameBox;
    private ScrollingEditBox armoryTagBox;
    private ScrollingEditBox factoryFrogBox;
    private final ScrollingEditBox[] ioTagBoxes = new ScrollingEditBox[MaidRestStationBlockEntity.IO_SLOT_COUNT];
    private final String[] customIoTagMemory = new String[MaidRestStationBlockEntity.IO_SLOT_COUNT];
    private long tabOpenedMs = Util.getMillis();
    private long stationNameScrollStartMs = Util.getMillis();
    private String lastStationNameForScroll = "";
    private int maidScrollOffset = 0;
    private int queueScrollOffset = 0;
    private int accessScrollOffset = 0;

    // Tab 3 的 38 格可视化矩阵点击区域参数（相对于 leftPos, topPos，配合两行顶栏统一下移 18px）
    private static final int MATRIX_X = 18;
    private static final int MATRIX_Y = 70;
    private static final int CELL_SIZE = 15;
    private static final int HANDS_X = 122;
    private static final int HANDS_Y = 70;

    // Tab 3 的 9 格防误存幽灵过滤槽坐标（3×3，相对于 leftPos, topPos）
    private static final int FILTER_GHOST_X = 245;
    private static final int FILTER_GHOST_Y = 89;
    private static final int FILTER_GHOST_STEP = 20;

    // Tab 5「跃迁支援」的 6+1 格装备幽灵模板槽与控件坐标（相对于 leftPos, topPos）
    private static final int ARMORY_TPL_START_X = 29;
    private static final int ARMORY_TPL_Y = 140;
    private static final int ARMORY_TPL_STEP_X = 44;
    private static final int SUPPORT_COUNT_MINUS_X = 152;
    private static final int SUPPORT_COUNT_PLUS_X = 198;
    private static final int SUPPORT_RIGHT_BTN_X = 220;
    private static final int SUPPORT_RIGHT_BTN_W = 104;
    private static final int WARP_STATUS_MAX_W = SUPPORT_COUNT_MINUS_X - 42 - 4;
    private static final int LOST_ARMORY_BADGE_X = 258;
    private static final int LOST_ARMORY_BADGE_Y = 123;
    private static final int LOST_ARMORY_BADGE_W = 66;
    private static final int LOST_ARMORY_BADGE_H = 12;

    // Tab 2「隙间」与 Tab 4「工厂」宽版两列共享参数（相对于 leftPos, topPos）
    private static final int IO_TAG_BOX_WIDTH = 106;
    private static final int IO_HELP_ICON_X = 307;
    private static final int IO_HELP_ICON_Y = 163;
    private static final int IO_HELP_ICON_SIZE = 16;
    private static final int FACTORY_SUMMARY_MAX_W = 128;

    // Tab 6「权限」模式按钮与管理员名可用宽度（相对于 leftPos, topPos）
    private static final int ACCESS_MODE_BTN_X = 214;
    private static final int ACCESS_MODE_BTN_W = 112;
    private static final int ACCESS_ADMIN_MAX_W = ACCESS_MODE_BTN_X - 16 - 8;

    public MaidRestStationScreen(MaidRestStationMenu menu, Inventory playerInventory, Component title) {
        super(menu, playerInventory, title);
        this.imageWidth = MaidRestStationMenu.GUI_WIDTH;
        this.imageHeight = MaidRestStationMenu.GUI_HEIGHT;
    }

    @Override
    protected void init() {
        super.init();
        this.tabOpenedMs = Util.getMillis();
        this.stationNameScrollStartMs = this.tabOpenedMs;
        this.menu.setSnapshotListener(this::onSnapshotUpdated);
        rebuildDynamicWidgets();
    }

    private boolean hasFocusedEditBox() {
        if (stationNameBox != null && stationNameBox.isFocused()) return true;
        if (menu.getActiveTab() == MaidRestStationMenu.TAB_WIRELESS_IO) {
            for (EditBox b : ioTagBoxes) {
                if (b != null && b.isFocused()) return true;
            }
        }
        if (menu.getActiveTab() == MaidRestStationMenu.TAB_WARP_SUPPORT && armoryTagBox != null && armoryTagBox.isFocused()) {
            return true;
        }
        if (menu.getActiveTab() == MaidRestStationMenu.TAB_FACTORY && factoryFrogBox != null && factoryFrogBox.isFocused()) {
            return true;
        }
        return false;
    }

    private void syncUnfocusedEditBoxesFromSnapshot() {
        CompoundTag snap = menu.getSnapshot();
        if (stationNameBox != null && !stationNameBox.isFocused()) {
            String curName = StationNames.displayString(snap.getString("StationName"));
            if (!curName.equals(stationNameBox.getValue())) {
                lastStationNameForScroll = curName;
                stationNameScrollStartMs = Util.getMillis();
                stationNameBox.setValue(curName);
                stationNameBox.setScrollStartMs(stationNameScrollStartMs);
            }
        }
        int tab = menu.getActiveTab();
        if (tab == MaidRestStationMenu.TAB_WIRELESS_IO) {
            ListTag tags = snap.getList("IoTags", Tag.TAG_STRING);
            for (int i = 0; i < ioTagBoxes.length; i++) {
                EditBox b = ioTagBoxes[i];
                if (b != null && !b.isFocused()) {
                    String next = StandardIoTag.displayLabel(i < tags.size() ? tags.getString(i) : "");
                    if (!next.equals(b.getValue())) {
                        b.setValue(next);
                    }
                }
            }
        } else if (tab == MaidRestStationMenu.TAB_WARP_SUPPORT && armoryTagBox != null && !armoryTagBox.isFocused()) {
            String armoryTag = snap.contains("ArmoryIoTag") ? snap.getString("ArmoryIoTag") : StandardIoTag.ARMORY;
            String armoryDisplay = StandardIoTag.displayLabel(armoryTag);
            if (!armoryDisplay.equals(armoryTagBox.getValue())) {
                armoryTagBox.setValue(armoryDisplay);
            }
        } else if (tab == MaidRestStationMenu.TAB_FACTORY && factoryFrogBox != null && !factoryFrogBox.isFocused()) {
            String frogAddr = snap.getString("FactoryFrogAddress");
            if (!frogAddr.equals(factoryFrogBox.getValue())) {
                factoryFrogBox.setValue(frogAddr);
            }
        }
    }

    private void onSnapshotUpdated() {
        // 如果玩家正在输入站名或标签，不重绘全页控件以免丢失输入焦点与文字，
        // 但原地同步刷新所有未聚焦的 EditBox，确保联机他人修改可零打断、实时可见
        if (hasFocusedEditBox()) {
            syncUnfocusedEditBoxesFromSnapshot();
            return;
        }
        rebuildDynamicWidgets();
    }

    @Override
    public void removed() {
        this.menu.setSnapshotListener(null);
        super.removed();
    }

    private void rebuildDynamicWidgets() {
        clearWidgets();
        Arrays.fill(ioTagBoxes, null);
        armoryTagBox = null;
        factoryFrogBox = null;
        CompoundTag snap = menu.getSnapshot();
        int tab = menu.getActiveTab();
        int x = this.leftPos;
        int y = this.topPos;

        // 顶部站名框 + 保存钮
        String curName = StationNames.displayString(snap.getString("StationName"));
        if (!curName.equals(lastStationNameForScroll)) {
            lastStationNameForScroll = curName;
            stationNameScrollStartMs = Util.getMillis();
        }
        stationNameBox = new ScrollingEditBox(this.font, x + 12, y + 9, 154, 14, Component.translatable("gui.biocomputer_maid_bridge.station_name"));
        stationNameBox.setMaxLength(32);
        stationNameBox.setValue(curName);
        stationNameBox.setScrollStartMs(stationNameScrollStartMs);
        addRenderableWidget(stationNameBox);

        addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.save"), b ->
            sendAction(Action.SET_NAME, 0, StationNames.toCanonicalInput(stationNameBox.getValue()), "")
        ).bounds(x + 170, y + 8, 40, 16).build());

        // 告警清除按钮（仅告警时显示，悬停展示告警详情含军械遗失/未还明细）
        AlertState alert = parseAlert(snap.getString("AlertState"));
        if (alert.isAlerting()) {
            Button clearAlertBtn = Button.builder(Component.translatable("gui.biocomputer_maid_bridge.clear_alert"), b ->
                sendAction(Action.CLEAR_ALERT, 0, "", "")
            ).bounds(x + 216, y + 8, 112, 16).build();
            HolderLookup.Provider registries = resolveClientRegistries();
            Component alertDetailComp = parseComponentJson(snap.getString("AlertDetailJson"), registries);
            if (alertDetailComp == null) {
                String legacyDetail = snap.getString("AlertDetail");
                if (!legacyDetail.isBlank()) {
                    alertDetailComp = Component.literal(legacyDetail);
                }
            }
            Component alertTypeName = Component.translatable("gui.biocomputer_maid_bridge.alert_type." + alert.getSerializedName());
            Component tip = (alertDetailComp == null || alertDetailComp.getString().isBlank())
                ? Component.translatable("gui.biocomputer_maid_bridge.clear_alert_tip_simple", alertTypeName)
                : Component.translatable("gui.biocomputer_maid_bridge.clear_alert_tip_detail", alertTypeName, alertDetailComp);
            clearAlertBtn.setTooltip(Tooltip.create(tip));
            addRenderableWidget(clearAlertBtn);
        }

        // 8 个一级标签页排成 2 行 × 4 列（第 1 行：小队 / 队列 / 食物 / 隙间；第 2 行：防误存 / 工厂 / 支援 / 权限）
        int queueCount = snap.getInt("QueueSize");
        int[] tabIds = {
            MaidRestStationMenu.TAB_OVERVIEW,
            MaidRestStationMenu.TAB_QUEUE,
            MaidRestStationMenu.TAB_CANTEEN,
            MaidRestStationMenu.TAB_WIRELESS_IO,
            MaidRestStationMenu.TAB_FILTER,
            MaidRestStationMenu.TAB_FACTORY,
            MaidRestStationMenu.TAB_WARP_SUPPORT,
            MaidRestStationMenu.TAB_ACCESS
        };
        Component[] tabLabels = {
            Component.translatable("gui.biocomputer_maid_bridge.tab.overview"),
            queueCount > 0
                ? Component.translatable("gui.biocomputer_maid_bridge.tab.queue_count", queueCount)
                : Component.translatable("gui.biocomputer_maid_bridge.tab.queue"),
            Component.translatable("gui.biocomputer_maid_bridge.tab.canteen"),
            Component.translatable("gui.biocomputer_maid_bridge.tab.wireless_io"),
            Component.translatable("gui.biocomputer_maid_bridge.tab.filter"),
            Component.translatable("gui.biocomputer_maid_bridge.tab.factory"),
            Component.translatable("gui.biocomputer_maid_bridge.tab.warp_support"),
            Component.translatable("gui.biocomputer_maid_bridge.tab.access")
        };
        for (int i = 0; i < tabIds.length; i++) {
            final int tabIdx = tabIds[i];
            int row = i / 4;
            int col = i % 4;
            int btnW = 79;
            int bx = x + 9 + col * (btnW + 2);
            int by = y + 27 + row * 17;
            Button tb = Button.builder(tabLabels[i], b -> switchTab(tabIdx))
                .bounds(bx, by, btnW, 15)
                .build();
            tb.active = (tab != tabIdx);
            addRenderableWidget(tb);
        }

        // 各标签页专属控件
        switch (tab) {
            case MaidRestStationMenu.TAB_OVERVIEW -> buildOverviewWidgets(x, y, snap);
            case MaidRestStationMenu.TAB_QUEUE -> buildQueueWidgets(x, y, snap);
            case MaidRestStationMenu.TAB_WIRELESS_IO -> buildWirelessIoWidgets(x, y, snap);
            case MaidRestStationMenu.TAB_FILTER -> buildFilterWidgets(x, y, snap);
            case MaidRestStationMenu.TAB_FACTORY -> buildFactoryWidgets(x, y, snap);
            case MaidRestStationMenu.TAB_WARP_SUPPORT -> buildWarpSupportWidgets(x, y, snap);
            case MaidRestStationMenu.TAB_ACCESS -> buildAccessWidgets(x, y, snap);
            case MaidRestStationMenu.TAB_CANTEEN -> buildCanteenWidgets(x, y, snap);
        }
    }

    private void buildQueueWidgets(int x, int y, CompoundTag snap) {
        ListTag queue = snap.getList("TaskQueue", Tag.TAG_COMPOUND);

        Button clearBtn = Button.builder(Component.translatable("gui.biocomputer_maid_bridge.clear_queue"), b ->
            sendAction(Action.CLEAR_QUEUE, 0, "", "")
        ).bounds(x + 246, y + 68, 80, 16).build();
        clearBtn.active = !queue.isEmpty();
        addRenderableWidget(clearBtn);

        int visibleRows = 5;
        int maxOffset = Math.max(0, queue.size() - visibleRows);
        queueScrollOffset = Math.min(queueScrollOffset, maxOffset);

        if (queue.size() > visibleRows) {
            addRenderableWidget(Button.builder(Component.literal("▲"), b -> {
                if (queueScrollOffset > 0) { queueScrollOffset--; rebuildDynamicWidgets(); }
            }).bounds(x + 312, y + 90, 16, 16).build());
            addRenderableWidget(Button.builder(Component.literal("▼"), b -> {
                if (queueScrollOffset < maxOffset) { queueScrollOffset++; rebuildDynamicWidgets(); }
            }).bounds(x + 312, y + 244, 16, 16).build());
        }

        for (int row = 0; row < visibleRows; row++) {
            int idx = queueScrollOffset + row;
            if (idx >= queue.size()) break;
            CompoundTag q = queue.getCompound(idx);
            final int queueIdx = q.getInt("Index");
            int ry = y + 92 + row * 34;

            addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.cancel_task"), b ->
                sendAction(Action.CANCEL_QUEUE_ITEM, queueIdx, "", "")
            ).bounds(x + 260, ry + 7, 46, 16).build());
        }
    }

    private void buildOverviewWidgets(int x, int y, CompoundTag snap) {
        DispatchPolicy policy = DispatchPolicy.byName(snap.getString("DispatchPolicy"));
        Component policyText = Component.translatable("gui.biocomputer_maid_bridge.policy." + policy.getSerializedName());
        addRenderableWidget(Button.builder(policyText, b ->
            sendAction(Action.CYCLE_POLICY, 0, "", "")
        ).bounds(x + 12, y + 68, 50, 16).build());

        addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.recall_all"), b ->
            sendAction(Action.RECALL_ALL, 0, "", "")
        ).bounds(x + 66, y + 68, 62, 16).build());

        boolean shearOn = snap.getBoolean("ShearFoliage");
        addRenderableWidget(Button.builder(
            Component.translatable(shearOn ? "gui.biocomputer_maid_bridge.shear_foliage_on" : "gui.biocomputer_maid_bridge.shear_foliage_off"),
            b -> sendAction(Action.TOGGLE_SHEAR_FOLIAGE, 0, "", "")
        ).bounds(x + 132, y + 68, 64, 16).build());

        ListTag maids = snap.getList("Maids", Tag.TAG_COMPOUND);
        int visibleRows = 5;
        int maxOffset = Math.max(0, maids.size() - visibleRows);
        maidScrollOffset = Math.min(maidScrollOffset, maxOffset);

        if (maids.size() > visibleRows) {
            addRenderableWidget(Button.builder(Component.literal("▲"), b -> {
                if (maidScrollOffset > 0) { maidScrollOffset--; rebuildDynamicWidgets(); }
            }).bounds(x + 312, y + 90, 16, 16).build());
            addRenderableWidget(Button.builder(Component.literal("▼"), b -> {
                if (maidScrollOffset < maxOffset) { maidScrollOffset++; rebuildDynamicWidgets(); }
            }).bounds(x + 312, y + 244, 16, 16).build());
        }

        for (int row = 0; row < visibleRows; row++) {
            int idx = maidScrollOffset + row;
            if (idx >= maids.size()) break;
            CompoundTag m = maids.getCompound(idx);
            String uuidStr = m.hasUUID("Uuid") ? m.getUUID("Uuid").toString() : "";
            boolean loaded = m.getBoolean("Loaded");
            int ry = y + 92 + row * 34;

            addRenderableWidget(Button.builder(Component.literal("↑"), b ->
                sendAction(Action.MOVE_MAID_UP, 0, "", uuidStr)
            ).bounds(x + 192, ry + 8, 16, 16).build());

            addRenderableWidget(Button.builder(Component.literal("↓"), b ->
                sendAction(Action.MOVE_MAID_DOWN, 0, "", uuidStr)
            ).bounds(x + 210, ry + 8, 16, 16).build());

            addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.recall_one"), b ->
                sendAction(Action.RECALL_MAID, 0, "", uuidStr)
            ).bounds(x + 228, ry + 8, 42, 16).build());

            Button invBtn = Button.builder(Component.translatable("gui.biocomputer_maid_bridge.open_inv"), b -> {
                ClientSetup.markPendingStationReturn(menu.getStationPos());
                sendAction(Action.OPEN_MAID_INV, 0, "", uuidStr);
            }).bounds(x + 272, ry + 8, 34, 16).build();
            invBtn.active = loaded;
            addRenderableWidget(invBtn);
        }
    }

    private void buildWirelessIoWidgets(int x, int y, CompoundTag snap) {
        ListTag tags = snap.getList("IoTags", Tag.TAG_STRING);
        for (int i = 0; i < MaidRestStationBlockEntity.IO_SLOT_COUNT; i++) {
            final int slotIdx = i;
            int col = i / 3;
            int row = i % 3;
            int bx = x + MaidRestStationMenu.TWO_COL_SLOT_X + 22 + col * MaidRestStationMenu.TWO_COL_STEP_X;
            int by = y + 75 + row * 30;

            Component hintComp = Component.translatable(col == 0
                ? "gui.biocomputer_maid_bridge.io_tag_hint_left"
                : "gui.biocomputer_maid_bridge.io_tag_hint_right");
            ScrollingEditBox box = new ScrollingEditBox(this.font, bx, by, IO_TAG_BOX_WIDTH, 14, hintComp);
            box.setMaxLength(StandardIoTag.MAX_TAG_LENGTH);
            box.setHint(hintComp);
            box.setValue(StandardIoTag.displayLabel(i < tags.size() ? tags.getString(i) : ""));
            box.setScrollStartMs(tabOpenedMs);
            ioTagBoxes[i] = box;
            addRenderableWidget(box);

            addRenderableWidget(Button.builder(Component.literal("✓"), b ->
                sendAction(Action.SET_IO_TAG, slotIdx, StandardIoTag.normalizeForStorage(ioTagBoxes[slotIdx].getValue()), "")
            ).bounds(bx + IO_TAG_BOX_WIDTH + 2, by - 1, 18, 16).build());
        }
    }

    private void buildCanteenWidgets(int x, int y, CompoundTag snap) {
        // 食物页已提升为顶栏一级标签，无需单独返回按钮
    }

    private void buildFilterWidgets(int x, int y, CompoundTag snap) {
        boolean isBlack = snap.getBoolean("FilterBlacklist");
        Component modeLabel = Component.translatable(isBlack
            ? "gui.biocomputer_maid_bridge.filter_blacklist"
            : "gui.biocomputer_maid_bridge.filter_whitelist");
        addRenderableWidget(Button.builder(modeLabel, b ->
            sendAction(Action.TOGGLE_FILTER_BLACKLIST, 0, "", "")
        ).bounds(x + 226, y + 68, 96, 16).build());

        byte[] prot = snap.getByteArray("ProtectedSlots");
        int foodSlot = snap.contains("FoodSlotIndex") ? snap.getInt("FoodSlotIndex") : 0;
        for (int i = 0; i < 36; i++) {
            final int slotIdx = i;
            int cx = x + MATRIX_X + (i % 6) * CELL_SIZE;
            int cy = y + MATRIX_Y + (i / 6) * CELL_SIZE;
            boolean isFood = (foodSlot == i);
            boolean blocked = i < prot.length && prot[i] != 0;
            Component stateTag = Component.translatable(isFood
                ? "gui.biocomputer_maid_bridge.matrix_state.food"
                : (blocked ? "gui.biocomputer_maid_bridge.matrix_state.locked" : "gui.biocomputer_maid_bridge.matrix_state.open"));
            Component label = Component.translatable("gui.biocomputer_maid_bridge.matrix_slot_label", i + 1, stateTag);
            addRenderableWidget(new TransparentHitWidget(
                cx, cy, CELL_SIZE - 1, CELL_SIZE - 1, label,
                () -> sendAction(Action.TOGGLE_PROTECTED_SLOT, slotIdx, "", ""),
                () -> sendAction(Action.TOGGLE_FOOD_SLOT, slotIdx, "", "")
            ));
        }
        for (int h = 0; h < 2; h++) {
            final int slotIdx = 36 + h;
            int cx = x + HANDS_X;
            int cy = y + HANDS_Y + h * CELL_SIZE;
            boolean blocked = slotIdx < prot.length && prot[slotIdx] != 0;
            Component handName = Component.translatable(h == 0
                ? "gui.biocomputer_maid_bridge.mainhand"
                : "gui.biocomputer_maid_bridge.offhand");
            Component stateTag = Component.translatable(blocked
                ? "gui.biocomputer_maid_bridge.matrix_state.locked"
                : "gui.biocomputer_maid_bridge.matrix_state.open");
            Component label = Component.translatable("gui.biocomputer_maid_bridge.matrix_hand_label", handName, stateTag);
            addRenderableWidget(new TransparentHitWidget(cx, cy, CELL_SIZE - 1, CELL_SIZE - 1, label, () ->
                sendAction(Action.TOGGLE_PROTECTED_SLOT, slotIdx, "", "")
            ));
        }

        List<ItemStack> filterTpls = parseFilterTemplates(snap);
        for (int i = 0; i < MaidRestStationBlockEntity.FILTER_SLOT_COUNT; i++) {
            final int slotIdx = i;
            int col = i % 3;
            int row = i / 3;
            int sx = x + FILTER_GHOST_X + col * FILTER_GHOST_STEP;
            int sy = y + FILTER_GHOST_Y + row * FILTER_GHOST_STEP;
            ItemStack st = i < filterTpls.size() ? filterTpls.get(i) : ItemStack.EMPTY;
            Component itemDesc = st.isEmpty()
                ? Component.translatable("gui.biocomputer_maid_bridge.filter_slot_empty")
                : st.getHoverName();
            Component label = Component.translatable("gui.biocomputer_maid_bridge.filter_slot_label", i + 1, itemDesc);
            addRenderableWidget(new TransparentHitWidget(
                sx, sy, 18, 18, label,
                () -> onFilterTemplateLeftClick(slotIdx),
                () -> sendAction(Action.CLEAR_FILTER_TEMPLATE, slotIdx, "", "")
            ));
        }
    }

    private void onFilterTemplateLeftClick(int slotIdx) {
        ItemStack carried = this.menu.getCarried();
        if (!carried.isEmpty()) {
            setFilterTemplateFromExternal(slotIdx, carried);
        } else {
            sendAction(Action.CLEAR_FILTER_TEMPLATE, slotIdx, "", "");
        }
    }

    public boolean isFilterTabActive() {
        return menu.getActiveTab() == MaidRestStationMenu.TAB_FILTER;
    }

    public Rect2i getFilterTemplateArea(int slotIdx) {
        int col = slotIdx % 3;
        int row = slotIdx / 3;
        int sx = this.leftPos + FILTER_GHOST_X + col * FILTER_GHOST_STEP;
        int sy = this.topPos + FILTER_GHOST_Y + row * FILTER_GHOST_STEP;
        return new Rect2i(sx, sy, 18, 18);
    }

    public void setFilterTemplateFromExternal(int slotIdx, ItemStack stack) {
        if (slotIdx < 0 || slotIdx >= MaidRestStationBlockEntity.FILTER_SLOT_COUNT) return;
        if (Minecraft.getInstance().level == null) return;
        CompoundTag tag = new CompoundTag();
        if (stack != null && !stack.isEmpty()) {
            var saved = stack.copyWithCount(1).saveOptional(Minecraft.getInstance().level.registryAccess());
            if (saved instanceof CompoundTag ct) tag = ct;
        }
        if (!tag.isEmpty() && !StationSyncPayloads.isNbtWithinByteLimit(tag, StationSyncPayloads.MAX_TEMPLATE_NBT_BYTES)) {
            if (Minecraft.getInstance().player != null) {
                Minecraft.getInstance().player.displayClientMessage(
                    Component.translatable("gui.biocomputer_maid_bridge.filter_nbt_too_large"), true
                );
                Minecraft.getInstance().player.playNotifySound(
                    net.minecraft.sounds.SoundEvents.VILLAGER_NO,
                    net.minecraft.sounds.SoundSource.PLAYERS, 0.7F, 1.0F
                );
            }
            return;
        }
        PacketDistributor.sendToServer(new StationFilterTemplatePayload(menu.getStationPos(), slotIdx, tag));
    }

    private List<ItemStack> parseFilterTemplates(CompoundTag snap) {
        List<ItemStack> out = new ArrayList<>(MaidRestStationBlockEntity.FILTER_SLOT_COUNT);
        var level = Minecraft.getInstance().level;
        ListTag list = snap.getList("FilterTemplates", Tag.TAG_COMPOUND);
        for (int i = 0; i < MaidRestStationBlockEntity.FILTER_SLOT_COUNT; i++) {
            if (level != null && i < list.size()) {
                CompoundTag ct = list.getCompound(i);
                out.add(ct.isEmpty() ? ItemStack.EMPTY : ItemStack.parseOptional(level.registryAccess(), ct));
            } else {
                out.add(ItemStack.EMPTY);
            }
        }
        return out;
    }

    private void buildFactoryWidgets(int x, int y, CompoundTag snap) {
        CraftingPolicy policy = CraftingPolicy.byName(snap.getString("CraftingPolicy"));
        Component policyText = Component.translatable("gui.biocomputer_maid_bridge.craft_policy." + policy.getSerializedName());
        addRenderableWidget(Button.builder(policyText, b ->
            sendAction(Action.CYCLE_CRAFTING_POLICY, 0, "", "")
        ).bounds(x + 14, y + 70, 154, 16).build());

        boolean fallback = !snap.contains("CraftFallbackToHandcraft") || snap.getBoolean("CraftFallbackToHandcraft");
        Component fbText = Component.translatable(fallback
            ? "gui.biocomputer_maid_bridge.craft_fallback_on"
            : "gui.biocomputer_maid_bridge.craft_fallback_off");
        addRenderableWidget(Button.builder(fbText, b ->
            sendAction(Action.TOGGLE_CRAFT_FALLBACK, 0, "", "")
        ).bounds(x + 174, y + 70, 152, 16).build());

        if (ModCompat.isCreateLoaded()) {
            Component frogLabel = Component.translatable("gui.biocomputer_maid_bridge.factory_frog_label");
            int saveBtnX = x + this.imageWidth - 16 - 18;
            int boxX = Math.max(x + 98, x + 16 + this.font.width(frogLabel) + 6);
            int boxW = Math.max(60, saveBtnX - 4 - boxX);
            String frogAddr = snap.getString("FactoryFrogAddress");
            factoryFrogBox = new ScrollingEditBox(this.font, boxX, y + 93, boxW, 14, Component.translatable("gui.biocomputer_maid_bridge.factory_frog_hint"));
            factoryFrogBox.setMaxLength(32);
            factoryFrogBox.setHint(Component.translatable("gui.biocomputer_maid_bridge.factory_frog_hint"));
            factoryFrogBox.setValue(frogAddr);
            factoryFrogBox.setScrollStartMs(tabOpenedMs);
            addRenderableWidget(factoryFrogBox);

            addRenderableWidget(Button.builder(Component.literal("✓"), b ->
                sendAction(Action.SET_FACTORY_FROG_ADDRESS, 0, factoryFrogBox.getValue(), "")
            ).bounds(saveBtnX, y + 92, 18, 16).build());
        } else {
            factoryFrogBox = null;
        }
    }

    private void buildWarpSupportWidgets(int x, int y, CompoundTag snap) {
        int count = Math.max(1, Math.min(4, snap.getInt("SupportCount")));
        String mode = snap.getString("SupportCombatMode");
        if (mode.isBlank()) mode = "attack";
        boolean lowHpRetreat = !snap.contains("SupportLowHpRetreat") || snap.getBoolean("SupportLowHpRetreat");
        String armoryTag = snap.contains("ArmoryIoTag") ? snap.getString("ArmoryIoTag") : StandardIoTag.ARMORY;

        // 支援人数 [-][N名][+]
        Button minusBtn = Button.builder(Component.literal("-"), b ->
            sendAction(Action.SET_SUPPORT_COUNT, Math.max(1, count - 1), "", "")
        ).bounds(x + SUPPORT_COUNT_MINUS_X, y + 72, 16, 16).build();
        minusBtn.active = count > 1;
        addRenderableWidget(minusBtn);

        Button plusBtn = Button.builder(Component.literal("+"), b ->
            sendAction(Action.SET_SUPPORT_COUNT, Math.min(4, count + 1), "", "")
        ).bounds(x + SUPPORT_COUNT_PLUS_X, y + 72, 16, 16).build();
        plusBtn.active = count < 4;
        addRenderableWidget(plusBtn);

        // 战斗模式切换
        Component modeComp = Component.translatable("gui.biocomputer_maid_bridge.support_mode." + mode);
        addRenderableWidget(Button.builder(modeComp, b ->
            sendAction(Action.CYCLE_SUPPORT_MODE, 0, "", "")
        ).bounds(x + SUPPORT_RIGHT_BTN_X, y + 72, SUPPORT_RIGHT_BTN_W, 16).build());

        // 军械库隙间标签框 + 保存按钮（按标签实际像素宽度动态让位，避免中英文重叠）
        Component armoryLabel = Component.translatable("gui.biocomputer_maid_bridge.armory_tag_label");
        int armorySaveX = x + SUPPORT_RIGHT_BTN_X - 6 - 18;
        int armoryBoxX = Math.max(x + 74, x + 16 + this.font.width(armoryLabel) + 6);
        int armoryBoxW = Math.max(56, armorySaveX - 2 - armoryBoxX);
        armoryTagBox = new ScrollingEditBox(this.font, armoryBoxX, y + 100, armoryBoxW, 14, Component.translatable("gui.biocomputer_maid_bridge.armory_tag_hint"));
        armoryTagBox.setMaxLength(StandardIoTag.MAX_TAG_LENGTH);
        armoryTagBox.setHint(Component.translatable("gui.biocomputer_maid_bridge.armory_tag_hint"));
        armoryTagBox.setValue(StandardIoTag.displayLabel(armoryTag));
        armoryTagBox.setScrollStartMs(tabOpenedMs);
        addRenderableWidget(armoryTagBox);

        addRenderableWidget(Button.builder(Component.literal("✓"), b ->
            sendAction(Action.SET_ARMORY_TAG, 0, StandardIoTag.normalizeForStorage(armoryTagBox.getValue()), "")
        ).bounds(armorySaveX, y + 99, 18, 16).build());

        // 残血应急撤回开关
        Component retreatLabel = Component.translatable(lowHpRetreat
            ? "gui.biocomputer_maid_bridge.support_retreat_on"
            : "gui.biocomputer_maid_bridge.support_retreat_off");
        addRenderableWidget(Button.builder(retreatLabel, b ->
            sendAction(Action.TOGGLE_SUPPORT_RETREAT, 0, "", "")
        ).bounds(x + SUPPORT_RIGHT_BTN_X, y + 99, SUPPORT_RIGHT_BTN_W, 16).build());

        // 6+1 装备幽灵模板槽透明 Widget 壳（左键放入鼠标物品不消耗，右键清空，支持 JEI 拖入与 MCPFabric 点击；禁用弹药槽不注册热区）
        List<ItemStack> templates = parseArmoryTemplates(snap);
        boolean needsAmmo = CombatSupportService.modeNeedsAmmo(mode);
        for (int i = 0; i < CombatSupportService.TEMPLATE_SLOT_COUNT; i++) {
            if (i == CombatSupportService.SLOT_AMMO && !needsAmmo) continue;
            final int slotIdx = i;
            int sx = x + ARMORY_TPL_START_X + i * ARMORY_TPL_STEP_X;
            int sy = y + ARMORY_TPL_Y;
            ItemStack st = i < templates.size() ? templates.get(i) : ItemStack.EMPTY;
            Component itemDesc = st.isEmpty()
                ? Component.translatable("gui.biocomputer_maid_bridge.armory_auto_fallback")
                : st.getHoverName();
            Component label = Component.translatable("gui.biocomputer_maid_bridge.armory_tpl_widget_label", armorySlotLabel(i), itemDesc);
            addRenderableWidget(new TransparentHitWidget(
                sx, sy, 18, 18, label,
                () -> onArmoryTemplateLeftClick(slotIdx),
                () -> sendAction(Action.CLEAR_ARMORY_TEMPLATE, slotIdx, "", "")
            ));
        }
    }

    private void onArmoryTemplateLeftClick(int slotIdx) {
        ItemStack carried = this.menu.getCarried();
        if (!carried.isEmpty()) {
            setArmoryTemplateFromExternal(slotIdx, carried);
        } else {
            // 空手左键清空该幽灵槽，方便快速重置为「方案 1 自动兜底」
            sendAction(Action.CLEAR_ARMORY_TEMPLATE, slotIdx, "", "");
        }
    }

    public boolean isWarpSupportTabActive() {
        return menu.getActiveTab() == MaidRestStationMenu.TAB_WARP_SUPPORT;
    }

    public String getCurrentSupportMode() {
        String mode = menu.getSnapshot().getString("SupportCombatMode");
        return mode.isBlank() ? "attack" : mode;
    }

    public Rect2i getArmoryTemplateArea(int slotIdx) {
        int sx = this.leftPos + ARMORY_TPL_START_X + slotIdx * ARMORY_TPL_STEP_X;
        int sy = this.topPos + ARMORY_TPL_Y;
        return new Rect2i(sx, sy, 18, 18);
    }

    public void setArmoryTemplateFromExternal(int slotIdx, ItemStack stack) {
        if (slotIdx < 0 || slotIdx >= CombatSupportService.TEMPLATE_SLOT_COUNT) return;
        if (Minecraft.getInstance().level == null) return;
        if (stack != null && !stack.isEmpty()) {
            var check = CombatSupportService.validateTemplateSlot(slotIdx, getCurrentSupportMode(), stack);
            if (!check.valid()) {
                if (Minecraft.getInstance().player != null) {
                    Minecraft.getInstance().player.displayClientMessage(
                        Component.translatable("gui.biocomputer_maid_bridge.armory_reject", check.rejectReason()), true
                    );
                    Minecraft.getInstance().player.playNotifySound(
                        net.minecraft.sounds.SoundEvents.VILLAGER_NO,
                        net.minecraft.sounds.SoundSource.PLAYERS, 0.7F, 1.0F
                    );
                }
                return;
            }
        }
        CompoundTag tag = new CompoundTag();
        if (stack != null && !stack.isEmpty()) {
            var saved = stack.copyWithCount(1).saveOptional(Minecraft.getInstance().level.registryAccess());
            if (saved instanceof CompoundTag ct) tag = ct;
        }
        if (!tag.isEmpty() && !StationSyncPayloads.isNbtWithinByteLimit(tag, StationSyncPayloads.MAX_TEMPLATE_NBT_BYTES)) {
            if (Minecraft.getInstance().player != null) {
                Minecraft.getInstance().player.displayClientMessage(
                    Component.translatable("gui.biocomputer_maid_bridge.armory_nbt_too_large"), true
                );
                Minecraft.getInstance().player.playNotifySound(
                    net.minecraft.sounds.SoundEvents.VILLAGER_NO,
                    net.minecraft.sounds.SoundSource.PLAYERS, 0.7F, 1.0F
                );
            }
            return;
        }
        PacketDistributor.sendToServer(new StationArmoryTemplatePayload(menu.getStationPos(), slotIdx, tag));
    }

    private List<ItemStack> parseArmoryTemplates(CompoundTag snap) {
        List<ItemStack> out = new ArrayList<>(CombatSupportService.TEMPLATE_SLOT_COUNT);
        var level = Minecraft.getInstance().level;
        ListTag list = snap.getList("ArmoryTemplate", Tag.TAG_COMPOUND);
        for (int i = 0; i < CombatSupportService.TEMPLATE_SLOT_COUNT; i++) {
            if (level != null && i < list.size()) {
                CompoundTag ct = list.getCompound(i);
                out.add(ct.isEmpty() ? ItemStack.EMPTY : ItemStack.parseOptional(level.registryAccess(), ct));
            } else {
                out.add(ItemStack.EMPTY);
            }
        }
        return out;
    }

    private void buildAccessWidgets(int x, int y, CompoundTag snap) {
        boolean isAdmin = isClientAdmin(snap);
        boolean useWhitelist = snap.getBoolean("UseWhitelist");
        Component modeText = Component.translatable(useWhitelist
            ? "gui.biocomputer_maid_bridge.access_whitelist"
            : "gui.biocomputer_maid_bridge.access_blacklist");

        Button modeBtn = Button.builder(modeText, b ->
            sendAction(Action.TOGGLE_USE_WHITELIST, 0, "", "")
        ).bounds(x + ACCESS_MODE_BTN_X, y + 68, ACCESS_MODE_BTN_W, 16).build();
        modeBtn.active = isAdmin;
        addRenderableWidget(modeBtn);

        // 合并名单内玩家 + 当前在线玩家，去重展示一键勾选按钮
        List<PlayerEntry> merged = collectAccessCandidates(snap);
        int visible = 5;
        int maxOff = Math.max(0, merged.size() - visible);
        accessScrollOffset = Math.min(accessScrollOffset, maxOff);

        if (merged.size() > visible) {
            addRenderableWidget(Button.builder(Component.literal("▲"), b -> {
                if (accessScrollOffset > 0) { accessScrollOffset--; rebuildDynamicWidgets(); }
            }).bounds(x + 310, y + 94, 16, 16).build());
            addRenderableWidget(Button.builder(Component.literal("▼"), b -> {
                if (accessScrollOffset < maxOff) { accessScrollOffset++; rebuildDynamicWidgets(); }
            }).bounds(x + 310, y + 208, 16, 16).build());
        }

        int btnW = 288;
        int maxLabelW = btnW - 12;
        for (int r = 0; r < visible; r++) {
            int idx = accessScrollOffset + r;
            if (idx >= merged.size()) break;
            PlayerEntry pe = merged.get(idx);
            int ry = y + 94 + r * 24;
            String prefix = pe.listed ? "☑ " : "☐ ";
            Component suffix = Component.translatable(pe.online
                ? "gui.biocomputer_maid_bridge.access_online"
                : "gui.biocomputer_maid_bridge.access_offline");
            Component fullLabel = Component.literal(prefix + pe.name).append(suffix);
            Component displayLabel = fullLabel;
            boolean truncated = false;
            if (this.font.width(fullLabel) > maxLabelW) {
                int fixedW = this.font.width(prefix) + this.font.width("…") + this.font.width(suffix);
                int nameBudget = Math.max(16, maxLabelW - fixedW);
                String trimmedName = this.font.plainSubstrByWidth(pe.name, nameBudget) + "…";
                displayLabel = Component.literal(prefix + trimmedName).append(suffix);
                truncated = true;
            }
            Button toggle = Button.builder(displayLabel, b ->
                sendAction(Action.TOGGLE_ACCESS_PLAYER, 0, pe.name, pe.uuid.toString())
            ).bounds(x + 16, ry, btnW, 20).build();
            toggle.active = isAdmin;
            if (truncated) {
                toggle.setTooltip(Tooltip.create(fullLabel));
            }
            addRenderableWidget(toggle);
        }
    }

    private void switchTab(int newTab) {
        this.tabOpenedMs = Util.getMillis();
        menu.setActiveTab(newTab);
        sendAction(Action.SET_ACTIVE_TAB, newTab, "", "");
        rebuildDynamicWidgets();
    }

    private void sendAction(Action action, int intArg, String strArg, String uuidStr) {
        PacketDistributor.sendToServer(new StationActionPayload(menu.getStationPos(), action, intArg, strArg, uuidStr));
    }

    // ==================== 渲染逻辑（黄铜能工智人风格） ====================

    @Override
    protected void renderBg(GuiGraphics g, float partialTick, int mouseX, int mouseY) {
        int x = this.leftPos;
        int y = this.topPos;
        int tab = menu.getActiveTab();
        CompoundTag snap = menu.getSnapshot();

        // 外框与顶栏：装有 Create: Biotech 时复用原生黄铜九宫格，否则使用本地黄铜绘制
        BrassUiHelper.drawWorkspace(g, x, y, this.imageWidth, this.imageHeight);
        BrassUiHelper.drawConsole(g, x + 6, y + 4, this.imageWidth - 12, 60);
        BrassUiHelper.drawPalette(g, x + 6, y + 64, this.imageWidth - 12, this.imageHeight - 70);

        // 渲染玩家背包底框与激活槽位边框
        if (menu.showsInventory()) {
            BrassUiHelper.drawConsole(g, x + MaidRestStationMenu.INV_START_X - 6, y + MaidRestStationMenu.INV_START_Y - 5, 174, 84);
        }
        for (Slot slot : menu.slots) {
            if (slot.isActive()) {
                int sx = x + slot.x - 1;
                int sy = y + slot.y - 1;
                g.fill(sx, sy, sx + 18, sy + 18, 0xCC1E1A16);
                g.renderOutline(sx, sy, 18, 18, 0xFF9E7A47);
            }
        }

        if (tab == MaidRestStationMenu.TAB_OVERVIEW) {
            renderOverviewContent(g, x, y, snap);
        } else if (tab == MaidRestStationMenu.TAB_QUEUE) {
            renderQueueContent(g, x, y, snap);
        } else if (tab == MaidRestStationMenu.TAB_WIRELESS_IO) {
            int hintMaxW = IO_HELP_ICON_X - 16 - 6;
            ScrollingText.draw(g, this.font, Component.translatable("gui.biocomputer_maid_bridge.io_hint"), x + 16, y + 167, hintMaxW, 0xD8C39A, false, tabOpenedMs);
            renderIoHelpCircle(g, x + IO_HELP_ICON_X, y + IO_HELP_ICON_Y, mouseX, mouseY);
        } else if (tab == MaidRestStationMenu.TAB_FILTER) {
            renderFilterMatrix(g, x, y, snap, mouseX, mouseY);
        } else if (tab == MaidRestStationMenu.TAB_FACTORY) {
            renderFactoryContent(g, x, y, snap);
        } else if (tab == MaidRestStationMenu.TAB_WARP_SUPPORT) {
            renderWarpSupportContent(g, x, y, snap, mouseX, mouseY);
        } else if (tab == MaidRestStationMenu.TAB_ACCESS) {
            String admin = snap.getString("OwnerName");
            Component fullAdmin = Component.translatable("gui.biocomputer_maid_bridge.admin_label", admin.isEmpty() ? "-" : admin);
            String fullStr = fullAdmin.getString();
            if (this.font.width(fullStr) > ACCESS_ADMIN_MAX_W) {
                String trimmed = this.font.plainSubstrByWidth(fullStr, Math.max(16, ACCESS_ADMIN_MAX_W - this.font.width("…"))) + "…";
                g.drawString(this.font, trimmed, x + 16, y + 72, 0xF0D8A8, false);
            } else {
                g.drawString(this.font, fullAdmin, x + 16, y + 72, 0xF0D8A8, false);
            }
        } else if (tab == MaidRestStationMenu.TAB_CANTEEN) {
            renderCanteenContent(g, x, y, snap);
        }
    }

    private void renderCanteenContent(GuiGraphics g, int x, int y, CompoundTag snap) {
        int maxW = this.imageWidth - 32;
        int titleBottom = ScrollingText.drawWrapped(
            g, this.font,
            Component.translatable("gui.biocomputer_maid_bridge.canteen_title"),
            x + 16, y + 71, maxW, 0xFFE4A0, false
        );
        int foodSlot = snap.contains("FoodSlotIndex") ? snap.getInt("FoodSlotIndex") : 0;
        Component foodSlotDesc = (foodSlot >= 0 && foodSlot < 36)
            ? Component.translatable("gui.biocomputer_maid_bridge.food_slot_label", foodSlot + 1)
            : Component.translatable("gui.biocomputer_maid_bridge.food_slot_none");
        ScrollingText.drawWrapped(
            g, this.font,
            foodSlotDesc,
            x + 16, Math.max(y + 90, titleBottom + 3), maxW, 0xFFCC66, false
        );

        int hintBottom = ScrollingText.drawWrapped(
            g, this.font,
            Component.translatable("gui.biocomputer_maid_bridge.canteen_hint"),
            x + 16, y + 138, maxW, 0xC8B898, false
        );
        ScrollingText.drawWrapped(
            g, this.font,
            Component.translatable("gui.biocomputer_maid_bridge.canteen_quota_hint", MaidRestStationBlockEntity.CANTEEN_TARGET_PER_MAID),
            x + 16, hintBottom + 4, maxW, 0xA8C89E, false
        );
    }

    private void renderQueueContent(GuiGraphics g, int x, int y, CompoundTag snap) {
        ListTag queue = snap.getList("TaskQueue", Tag.TAG_COMPOUND);
        ScrollingText.draw(g, this.font, Component.translatable("gui.biocomputer_maid_bridge.queue_header", queue.size()), x + 14, y + 72, 226, 0xE8D8B0, false, tabOpenedMs);

        if (queue.isEmpty()) {
            ScrollingText.drawCenteredWrapped(g, this.font, Component.translatable("gui.biocomputer_maid_bridge.no_queue"), x + imageWidth / 2, y + 162, this.imageWidth - 36, 0xB8A688);
            return;
        }

        int visibleRows = 5;
        for (int row = 0; row < visibleRows; row++) {
            int idx = queueScrollOffset + row;
            if (idx >= queue.size()) break;
            CompoundTag q = queue.getCompound(idx);
            int ry = y + 90 + row * 34;

            g.fill(x + 12, ry, x + 310, ry + 31, 0x88241E18);
            g.renderOutline(x + 12, ry, 298, 31, 0xAA8E6D3F);

            String kind = q.getString("Kind");
            String modeKey = q.getString("ModeKey");
            String extId = q.getString("ExternalTaskId");
            String ioTag = q.getString("IoTag");
            String waitReason = q.getString("WaitReason");

            String title = "#" + (idx + 1) + " " + resolveTaskTitle(kind, modeKey, extId);
            if (!ioTag.isEmpty()) {
                title += " [" + StandardIoTag.displayLabel(ioTag) + "]";
            }
            ScrollingText.draw(g, this.font, title, x + 18, ry + 5, 238, 0xFFF2D8, false, tabOpenedMs);

            // 第二行：目标坐标/半径 + 等待原因标签
            String posInfo = ("DEPOSIT".equals(kind) || "WITHDRAW".equals(kind))
                ? Component.translatable("gui.biocomputer_maid_bridge.queue_io_chest").getString()
                : String.format("(%d,%d,%d) R%d", q.getInt("PosX"), q.getInt("PosY"), q.getInt("PosZ"), q.getInt("Radius"));

            int reasonColor = switch (waitReason) {
                case "ready" -> 0x6BFFB3;
                case "busy" -> 0x66CCFF;
                case "waiting_dep" -> 0xD4A8FF;
                case "no_tool" -> 0xFFAA44;
                case "off_duty" -> 0xE6C86E;
                default -> 0xAAAAAA;
            };
            Component reasonComp = Component.translatable("gui.biocomputer_maid_bridge.queue_wait." + waitReason);
            int rWidth = this.font.width(reasonComp);
            int reasonX = Math.max(x + 142, x + 256 - rWidth);
            int posMaxW = Math.max(60, reasonX - (x + 18) - 6);
            ScrollingText.draw(g, this.font, posInfo, x + 18, ry + 18, posMaxW, 0xB8B0A0, false, tabOpenedMs);
            ScrollingText.draw(g, this.font, reasonComp, reasonX, ry + 18, Math.max(40, (x + 256) - reasonX), reasonColor, false, tabOpenedMs);
        }
    }

    private static String resolveTaskTitle(String kind, String modeKey, String extId) {
        if ("DEPOSIT".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.deposit").getString();
        if ("WITHDRAW".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.withdraw").getString();
        if ("MOVE_TO".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.move_to").getString();
        if ("BUILD_SCHEMATIC".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.build_schematic").getString();
        if ("LUMBERJACK".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.lumberjack").getString();
        if ("TERRAFORM_CLEAR".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.terraform_clear").getString();
        if ("TERRAFORM_FILL".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.terraform_fill").getString();
        if ("BLOCK_INTERACT".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.block_interact").getString();
        if ("COURIER_SORT".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.courier_sort").getString();
        if ("COMBAT_SUPPORT".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.combat_support").getString();
        if ("WORKBENCH_CRAFT".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.workbench_craft").getString();
        if ("FACTORY_PRODUCE".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.factory_produce").getString();
        if ("SMART_SMELT".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.smart_smelt").getString();
        if ("STONECUT".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.stonecut").getString();
        if ("BREW_POTION".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.brew_potion").getString();
        if ("GRIND_REPAIR".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.grind_repair").getString();
        if ("COMPOST".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.compost").getString();
        if ("LIGHT_AREA".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.light_area").getString();
        if ("LOOT_SWEEP".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.loot_sweep").getString();
        if ("CHEST_RELOCATE".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.chest_relocate").getString();
        if ("FARM_SETUP".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.farm_setup").getString();
        if ("CHUNK_MINING".equals(kind)) return Component.translatable("gui.biocomputer_maid_bridge.order_kind.chunk_mining").getString();
        String key = "biocomputer_maid_bridge.biocomputing.mode." + modeKey;
        if (!modeKey.isEmpty() && I18n.exists(key)) {
            return Component.translatable(key).getString();
        }
        return !extId.isEmpty() ? extId : (modeKey.isEmpty() ? "Task" : modeKey);
    }

    private void renderOverviewContent(GuiGraphics g, int x, int y, CompoundTag snap) {
        int seats = snap.getInt("SeatCount");
        int queue = snap.getInt("QueueSize");
        Component seatQueueText = Component.translatable("gui.biocomputer_maid_bridge.seat_queue", seats, MaidRestStationBlockEntity.MAX_SEATS, queue);
        int sqX = Math.max(x + 202, x + this.imageWidth - 14 - this.font.width(seatQueueText));
        g.drawString(this.font, seatQueueText, sqX, y + 72, 0xE8D8B0, false);

        ListTag maids = snap.getList("Maids", Tag.TAG_COMPOUND);
        if (maids.isEmpty()) {
            ScrollingText.drawCenteredWrapped(g, this.font, Component.translatable(ModCompat.isCreateLoaded()
                ? "gui.biocomputer_maid_bridge.no_maids"
                : "gui.biocomputer_maid_bridge.no_maids_standalone"), x + imageWidth / 2, y + 156, this.imageWidth - 36, 0xB8A688);
            return;
        }

        int visibleRows = 5;
        for (int row = 0; row < visibleRows; row++) {
            int idx = maidScrollOffset + row;
            if (idx >= maids.size()) break;
            CompoundTag m = maids.getCompound(idx);
            int ry = y + 90 + row * 34;

            // 单条女仆卡片（暗底 + 黄铜细边，适配 340 宽度拉大到 298）
            g.fill(x + 12, ry, x + 310, ry + 31, 0x88241E18);
            g.renderOutline(x + 12, ry, 298, 31, 0xAA8E6D3F);

            // 女仆小头像渲染框（加 Scissor 裁切防模型溢出边框）
            g.fill(x + 16, ry + 3, x + 40, ry + 27, 0xAA14110E);
            g.renderOutline(x + 16, ry + 3, 24, 24, 0xFF7A5E36);
            int entityId = m.getInt("EntityId");
            g.enableScissor(x + 17, ry + 4, x + 39, ry + 26);
            renderMaidAvatar(g, x + 28, ry + 25, entityId);
            g.disableScissor();

            // 女仆名、状态胶囊、背包占用
            String name = m.getString("Name");
            ScrollingText.draw(g, this.font, name, x + 45, ry + 5, 143, 0xFFF2D8, false, tabOpenedMs);

            String status = m.getString("Status");
            int stColor = switch (status) {
                case "idle" -> 0x6BFFB3;
                case "working" -> 0x66CCFF;
                case "off_duty" -> 0xD8B468;
                default -> 0x999999;
            };
            String stLabel = Component.translatable("gui.biocomputer_maid_bridge.status." + status).getString();
            if ("working".equals(status) && m.contains("ActiveKind")) {
                String sub;
                if (m.getBoolean("ActiveTempDep")) {
                    sub = Component.translatable("gui.biocomputer_maid_bridge.order_kind.temp_deposit").getString();
                } else if (m.getBoolean("ActivePostDep")) {
                    sub = Component.translatable("gui.biocomputer_maid_bridge.order_kind.post_deposit").getString();
                } else {
                    sub = resolveTaskTitle(m.getString("ActiveKind"), m.getString("ActiveMode"), m.getString("ActiveExt"));
                }
                stLabel = stLabel + "·" + sub;
            }

            int used = m.getInt("InvUsed");
            int total = m.getInt("InvTotal");
            int statusMaxW = 143;
            if (total > 0) {
                String invStr = used + "/" + total;
                int invW = this.font.width(invStr);
                int invColor = (used >= total) ? 0xFF6666 : 0xC8D6C8;
                g.drawString(this.font, invStr, x + 188 - invW, ry + 18, invColor, false);
                statusMaxW = Math.max(48, 188 - invW - 4 - 45);
            }
            ScrollingText.draw(g, this.font, stLabel, x + 45, ry + 18, statusMaxW, stColor, false, tabOpenedMs);
        }
    }

    private void renderMaidAvatar(GuiGraphics g, int cx, int bottomY, int entityId) {
        if (entityId < 0 || Minecraft.getInstance().level == null) {
            g.drawCenteredString(this.font, "♀", cx, bottomY - 16, 0xC9A875);
            return;
        }
        Entity e = Minecraft.getInstance().level.getEntity(entityId);
        if (e instanceof EntityMaid maid) {
            Quaternionf pose = new Quaternionf().rotateZ((float) Math.PI);
            Quaternionf cam = new Quaternionf().rotateY((float) Math.toRadians(15));
            InventoryScreen.renderEntityInInventory(g, cx, bottomY, 12, new Vector3f(0, 0, 0), pose, cam, maid);
        } else {
            g.drawCenteredString(this.font, "♀", cx, bottomY - 16, 0xC9A875);
        }
    }

    /**
     * 复刻用户截图中的 38 格红叉保护矩阵（6×6 女仆背包 + 右侧 2 格主副手）
     */
    private void renderFilterMatrix(GuiGraphics g, int x, int y, CompoundTag snap, int mouseX, int mouseY) {
        byte[] prot = snap.getByteArray("ProtectedSlots");
        int foodSlot = snap.contains("FoodSlotIndex") ? snap.getInt("FoodSlotIndex") : 0;
        ScrollingText.draw(g, this.font, Component.translatable("gui.biocomputer_maid_bridge.matrix_title"), x + 16, y + 163, this.imageWidth - 32, 0xE8D2A4, false, tabOpenedMs);

        // 左侧 6×6 = 36 格背包
        for (int i = 0; i < 36; i++) {
            int col = i % 6;
            int row = i / 6;
            int cx = x + MATRIX_X + col * CELL_SIZE;
            int cy = y + MATRIX_Y + row * CELL_SIZE;
            boolean isFood = (foodSlot == i);
            boolean blocked = i < prot.length && prot[i] != 0;
            drawProtectCell(g, cx, cy, blocked, isFood, mouseX, mouseY);
        }

        // 右侧 2 格：主手(36) / 副手(37)
        for (int h = 0; h < 2; h++) {
            int idx = 36 + h;
            int cx = x + HANDS_X;
            int cy = y + HANDS_Y + h * CELL_SIZE;
            boolean blocked = idx < prot.length && prot[idx] != 0;
            drawProtectCell(g, cx, cy, blocked, false, mouseX, mouseY);
            g.drawString(this.font, Component.translatable(h == 0 ? "gui.biocomputer_maid_bridge.mainhand" : "gui.biocomputer_maid_bridge.offhand"), cx + 18, cy + 3, 0xD8C39A, false);
        }

        // 右侧 3×3 幽灵过滤槽渲染
        List<ItemStack> filterTpls = parseFilterTemplates(snap);
        for (int i = 0; i < MaidRestStationBlockEntity.FILTER_SLOT_COUNT; i++) {
            int col = i % 3;
            int row = i / 3;
            int sx = x + FILTER_GHOST_X + col * FILTER_GHOST_STEP;
            int sy = y + FILTER_GHOST_Y + row * FILTER_GHOST_STEP;
            boolean hover = mouseX >= sx && mouseX < sx + 18 && mouseY >= sy && mouseY < sy + 18;
            ItemStack st = i < filterTpls.size() ? filterTpls.get(i) : ItemStack.EMPTY;
            g.fill(sx, sy, sx + 18, sy + 18, st.isEmpty() ? 0xAA1A1612 : 0xCC261F30);
            g.renderOutline(sx, sy, 18, 18, hover ? 0xFFFFE082 : (st.isEmpty() ? 0xFF7D6442 : 0xFFC07BFF));
            if (!st.isEmpty()) {
                g.renderItem(st, sx + 1, sy + 1);
            } else {
                g.drawCenteredString(this.font, "·", sx + 9, sy + 5, 0x779E8866);
            }
        }
        ScrollingText.draw(g, this.font, Component.translatable("gui.biocomputer_maid_bridge.filter_ghost_hint"), x + 16, y + 174, this.imageWidth - 32, 0xB8A688, false, tabOpenedMs);
    }

    private void drawProtectCell(GuiGraphics g, int cx, int cy, boolean blocked, boolean isFood, int mouseX, int mouseY) {
        boolean hover = mouseX >= cx && mouseX < cx + CELL_SIZE - 1 && mouseY >= cy && mouseY < cy + CELL_SIZE - 1;
        int bg = isFood ? 0xCC4A3414 : (blocked ? 0xCC4A1E1E : 0xCC221E1A);
        int border = hover ? 0xFFFFE082 : (isFood ? 0xFFFFB74D : (blocked ? 0xFFE53935 : 0xFF8B6E43));
        g.fill(cx, cy, cx + CELL_SIZE - 1, cy + CELL_SIZE - 1, bg);
        g.renderOutline(cx, cy, CELL_SIZE - 1, CELL_SIZE - 1, border);
        if (isFood) {
            g.drawCenteredString(this.font, Component.translatable("gui.biocomputer_maid_bridge.matrix_food_badge"), cx + (CELL_SIZE - 1) / 2, cy + 3, 0xFFFFCC66);
        } else if (blocked) {
            g.drawCenteredString(this.font, "Ø", cx + (CELL_SIZE - 1) / 2, cy + 3, 0xFFFF5252);
        }
    }

    private record FactoryCardEntry(
        String kind,
        ItemStack outputStack,
        int outputCount,
        int inputPortCount,
        int outputPortCount,
        String networkId
    ) {
        boolean isEmpty() {
            return "empty".equals(kind);
        }
    }

    private List<FactoryCardEntry> parseFactoryCardEntries(CompoundTag snap) {
        List<FactoryCardEntry> out = new ArrayList<>(MaidRestStationBlockEntity.FACTORY_CARD_SLOT_COUNT);
        var level = Minecraft.getInstance().level;
        ListTag list = snap.getList("FactoryCardEntries", Tag.TAG_COMPOUND);
        for (int i = 0; i < MaidRestStationBlockEntity.FACTORY_CARD_SLOT_COUNT; i++) {
            if (i < list.size()) {
                CompoundTag ct = list.getCompound(i);
                String kind = ct.getString("Kind");
                if ("output".equals(kind)) {
                    ItemStack stack = ItemStack.EMPTY;
                    if (level != null && ct.contains("OutputStack", Tag.TAG_COMPOUND)) {
                        stack = ItemStack.parseOptional(level.registryAccess(), ct.getCompound("OutputStack"));
                    }
                    if (!stack.isEmpty()) {
                        out.add(new FactoryCardEntry(
                            "output",
                            stack,
                            Math.max(1, ct.getInt("OutputCount")),
                            Math.max(0, ct.getInt("InputPortCount")),
                            Math.max(0, ct.getInt("OutputPortCount")),
                            ""
                        ));
                        continue;
                    }
                    out.add(new FactoryCardEntry("unbound", ItemStack.EMPTY, 0, 0, 0, ""));
                    continue;
                }
                if ("network".equals(kind)) {
                    out.add(new FactoryCardEntry("network", ItemStack.EMPTY, 0, 0, 0, ct.getString("NetworkId")));
                    continue;
                }
                if ("unbound".equals(kind)) {
                    out.add(new FactoryCardEntry("unbound", ItemStack.EMPTY, 0, 0, 0, ""));
                    continue;
                }
            }
            out.add(new FactoryCardEntry("empty", ItemStack.EMPTY, 0, 0, 0, ""));
        }
        return out;
    }

    private static Component buildFactoryCardSummaryComponent(int slotIndex, FactoryCardEntry entry) {
        return switch (entry.kind()) {
            case "output" -> Component.translatable(
                "gui.biocomputer_maid_bridge.factory_card.summary.output",
                entry.outputStack().getHoverName(),
                entry.outputCount(),
                entry.inputPortCount(),
                entry.outputPortCount()
            );
            case "network" -> {
                String netId = entry.networkId() == null ? "" : entry.networkId();
                String shortId = netId.length() > 6 ? netId.substring(0, 6) : netId;
                yield Component.translatable("gui.biocomputer_maid_bridge.factory_card.summary.network", shortId);
            }
            case "unbound" -> Component.translatable("gui.biocomputer_maid_bridge.factory_card.summary.unbound");
            default -> Component.translatable("gui.biocomputer_maid_bridge.factory_card_empty", slotIndex + 1);
        };
    }

    private void renderFactoryContent(GuiGraphics g, int x, int y, CompoundTag snap) {
        if (ModCompat.isCreateLoaded()) {
            g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.factory_frog_label"), x + 16, y + 96, 0xE8D2A4, false);
        } else {
            ScrollingText.draw(g, this.font, Component.translatable("gui.biocomputer_maid_bridge.factory_standalone_hint"), x + 16, y + 96, this.imageWidth - 32, 0xB8A688, false, tabOpenedMs);
        }
        List<FactoryCardEntry> entries = parseFactoryCardEntries(snap);
        for (int i = 0; i < MaidRestStationBlockEntity.FACTORY_CARD_SLOT_COUNT; i++) {
            int col = i / 3;
            int row = i % 3;
            int sx = x + MaidRestStationMenu.TWO_COL_SLOT_X + 22 + col * MaidRestStationMenu.TWO_COL_STEP_X;
            int sy = y + 120 + row * 22;
            FactoryCardEntry entry = entries.get(i);
            Component summary = buildFactoryCardSummaryComponent(i, entry);
            int color = entry.isEmpty() ? 0x8F836D : 0x99F3BD;
            ScrollingText.draw(g, this.font, summary, sx, sy, FACTORY_SUMMARY_MAX_W, color, false, tabOpenedMs);
        }
    }

    private void renderIoHelpCircle(GuiGraphics g, int ix, int iy, int mouseX, int mouseY) {
        boolean hover = isMouseOverIoHelpIcon(mouseX, mouseY);
        int bg = hover ? 0xFF7D828A : 0xFF5D626A;
        int rim = hover ? 0xFFFFFFFF : 0xFF9EA4AE;
        // 像素风圆形（灰底 + 浅灰/白圈边 + 居中白色问号）
        g.fill(ix + 4, iy, ix + 12, iy + 1, rim);
        g.fill(ix + 2, iy + 1, ix + 14, iy + 2, rim);
        g.fill(ix + 1, iy + 2, ix + 15, iy + 4, rim);
        g.fill(ix, iy + 4, ix + 16, iy + 12, rim);
        g.fill(ix + 1, iy + 12, ix + 15, iy + 14, rim);
        g.fill(ix + 2, iy + 14, ix + 14, iy + 15, rim);
        g.fill(ix + 4, iy + 15, ix + 12, iy + 16, rim);

        g.fill(ix + 4, iy + 1, ix + 12, iy + 15, bg);
        g.fill(ix + 2, iy + 2, ix + 14, iy + 14, bg);
        g.fill(ix + 1, iy + 4, ix + 15, iy + 12, bg);

        g.drawCenteredString(this.font, "?", ix + 8, iy + 4, 0xFFFFFFFF);
    }

    private boolean isMouseOverIoHelpIcon(int mouseX, int mouseY) {
        int ix = this.leftPos + IO_HELP_ICON_X;
        int iy = this.topPos + IO_HELP_ICON_Y;
        return mouseX >= ix && mouseX < ix + IO_HELP_ICON_SIZE
            && mouseY >= iy && mouseY < iy + IO_HELP_ICON_SIZE;
    }

    private void renderWarpSupportContent(GuiGraphics g, int x, int y, CompoundTag snap, int mouseX, int mouseY) {
        boolean hasWarp = snap.getBoolean("HasWarpUpgrade");
        int count = Math.max(1, Math.min(4, snap.getInt("SupportCount")));
        String mode = getCurrentSupportMode();
        boolean needsAmmo = CombatSupportService.modeNeedsAmmo(mode);
        int ammoCount = needsAmmo
            ? CombatSupportService.clampOrDefaultAmmoCount(mode, snap.contains("SupportAmmoCount")
                ? snap.getInt("SupportAmmoCount")
                : CombatSupportService.defaultAmmoCountForMode(mode))
            : 0;

        // 左侧跃迁升级状态提示（按 - 按钮左缘约束宽度，避免与右侧人数控件重叠）
        ScrollingText.draw(g, this.font, Component.translatable("gui.biocomputer_maid_bridge.warp_slot_label"), x + 42, y + 72, WARP_STATUS_MAX_W, 0xF0D8A8, false, tabOpenedMs);
        Component statusText = Component.translatable(hasWarp
            ? "gui.biocomputer_maid_bridge.warp_status_ready"
            : "gui.biocomputer_maid_bridge.warp_status_missing");
        ScrollingText.draw(g, this.font, statusText, x + 42, y + 84, WARP_STATUS_MAX_W, hasWarp ? 0x6BFFB3 : 0xB8A688, false, tabOpenedMs);

        // 支援人数显示
        int countCenterX = x + (SUPPORT_COUNT_MINUS_X + 16 + SUPPORT_COUNT_PLUS_X) / 2;
        g.drawCenteredString(this.font, Component.translatable("gui.biocomputer_maid_bridge.support_count", count), countCenterX, y + 76, 0xFFF2D8);

        // 军械库标签说明
        g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.armory_tag_label"), x + 16, y + 103, 0xE8D2A4, false);

        // 6+1 装备幽灵模板槽说明与渲染（按当前战斗模式独立配装）
        Component modeComp = Component.translatable("gui.biocomputer_maid_bridge.support_mode." + mode);
        Component tplTitle = Component.translatable("gui.biocomputer_maid_bridge.armory_tpl_title_mode", modeComp.getString());
        int lostArmoryCount = snap.getInt("LostArmoryCount");
        int maxTitleW = (lostArmoryCount > 0 ? (LOST_ARMORY_BADGE_X - 4) : (this.imageWidth - 16)) - 16;
        ScrollingText.draw(g, this.font, tplTitle, x + 16, y + 125, maxTitleW, 0xE8D2A4, false, tabOpenedMs);

        if (lostArmoryCount > 0) {
            int bx = x + LOST_ARMORY_BADGE_X;
            int by = y + LOST_ARMORY_BADGE_Y;
            boolean hoverBadge = mouseX >= bx && mouseX < bx + LOST_ARMORY_BADGE_W
                && mouseY >= by && mouseY < by + LOST_ARMORY_BADGE_H;
            g.fill(bx, by, bx + LOST_ARMORY_BADGE_W, by + LOST_ARMORY_BADGE_H, hoverBadge ? 0xDD5A2B18 : 0xCC3F2014);
            g.renderOutline(bx, by, LOST_ARMORY_BADGE_W, LOST_ARMORY_BADGE_H, hoverBadge ? 0xFFFFD54F : 0xFFFF9800);
            g.drawCenteredString(
                this.font,
                Component.translatable("gui.biocomputer_maid_bridge.lost_armory_badge", lostArmoryCount),
                bx + LOST_ARMORY_BADGE_W / 2,
                by + 2,
                0xFFFFCC66
            );
        }
        List<ItemStack> templates = parseArmoryTemplates(snap);
        for (int i = 0; i < CombatSupportService.TEMPLATE_SLOT_COUNT; i++) {
            int sx = x + ARMORY_TPL_START_X + i * ARMORY_TPL_STEP_X;
            int sy = y + ARMORY_TPL_Y;
            boolean isAmmoSlot = (i == CombatSupportService.SLOT_AMMO);
            boolean disabledAmmo = isAmmoSlot && !needsAmmo;
            boolean hover = mouseX >= sx && mouseX < sx + 18 && mouseY >= sy && mouseY < sy + 18;
            ItemStack st = i < templates.size() ? templates.get(i) : ItemStack.EMPTY;

            int bg = disabledAmmo ? 0x88141210 : (st.isEmpty() ? 0xAA1A1612 : 0xCC261F30);
            int outline = disabledAmmo ? 0xFF4A4238 : (hover ? 0xFFFFE082 : (st.isEmpty() ? 0xFF7D6442 : 0xFFC07BFF));
            g.fill(sx, sy, sx + 18, sy + 18, bg);
            g.renderOutline(sx, sy, 18, 18, outline);

            if (!disabledAmmo && !st.isEmpty()) {
                g.renderItem(st, sx + 1, sy + 1);
            } else if (disabledAmmo) {
                g.drawCenteredString(this.font, "—", sx + 9, sy + 5, 0x66787066);
            } else {
                g.drawCenteredString(this.font, "·", sx + 9, sy + 5, 0x779E8866);
            }

            if (isAmmoSlot && needsAmmo) {
                // 在弹药槽右下角绘制醒目的携带数量角标（支持悬停滚轮调节）
                String cntStr = String.valueOf(ammoCount);
                g.pose().pushPose();
                g.pose().translate(0.0F, 0.0F, 220.0F);
                int cw = this.font.width(cntStr);
                g.drawString(this.font, cntStr, sx + 18 - cw, sy + 10, 0xFFFFE066, true);
                g.pose().popPose();
            }

            Component slotLabel = disabledAmmo
                ? Component.translatable("gui.biocomputer_maid_bridge.armory_slot_unused")
                : armorySlotLabel(i);
            g.drawCenteredString(this.font, slotLabel, sx + 9, sy + 21, disabledAmmo ? 0x887A7064 : 0xD8C39A);
        }
        ScrollingText.draw(g, this.font, Component.translatable(needsAmmo
            ? "gui.biocomputer_maid_bridge.armory_tpl_hint_ammo"
            : "gui.biocomputer_maid_bridge.armory_tpl_hint"), x + 16, y + 172, this.imageWidth - 32, 0xA89878, false, tabOpenedMs);
    }

    @Override
    protected void renderLabels(GuiGraphics g, int mouseX, int mouseY) {
        // 不绘制原版灰字标题，全部由自定义黄铜风格内容渲染
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);
        this.renderTooltip(g, mouseX, mouseY);
        if (menu.getActiveTab() == MaidRestStationMenu.TAB_WIRELESS_IO && isMouseOverIoHelpIcon(mouseX, mouseY)) {
            String armoryLabel = StandardIoTag.displayLabel(StandardIoTag.ARMORY);
            String toolboxLabel = StandardIoTag.displayLabel(StandardIoTag.TOOLBOX);
            String backpackLabel = StandardIoTag.displayLabel(StandardIoTag.PLAYER_BACKPACK);
            List<Component> lines = List.of(
                Component.translatable("gui.biocomputer_maid_bridge.io_help.title"),
                Component.translatable("gui.biocomputer_maid_bridge.io_help.armory", armoryLabel),
                Component.translatable("gui.biocomputer_maid_bridge.io_help.toolbox", toolboxLabel),
                Component.translatable("gui.biocomputer_maid_bridge.io_help.player_backpack", backpackLabel),
                Component.translatable("gui.biocomputer_maid_bridge.io_help.scroll"),
                Component.translatable("gui.biocomputer_maid_bridge.io_help.phone")
            );
            g.renderTooltip(this.font, lines, java.util.Optional.empty(), mouseX, mouseY);
        } else if (menu.getActiveTab() == MaidRestStationMenu.TAB_WIRELESS_IO) {
            for (int i = 0; i < ioTagBoxes.length; i++) {
                EditBox box = ioTagBoxes[i];
                if (box != null && !box.isFocused() && box.isMouseOver(mouseX, mouseY)) {
                    List<Component> tips = List.of(
                        Component.translatable("gui.biocomputer_maid_bridge.io_tag_tip.title", i + 1),
                        Component.translatable(
                            "gui.biocomputer_maid_bridge.io_tag_tip.scroll",
                            StandardIoTag.displayLabel(StandardIoTag.ARMORY),
                            StandardIoTag.displayLabel(StandardIoTag.TOOLBOX),
                            StandardIoTag.displayLabel(StandardIoTag.PLAYER_BACKPACK)
                        ),
                        Component.translatable("gui.biocomputer_maid_bridge.io_tag_tip.manual")
                    );
                    g.renderTooltip(this.font, tips, java.util.Optional.empty(), mouseX, mouseY);
                    break;
                }
            }
        } else if (menu.getActiveTab() == MaidRestStationMenu.TAB_WARP_SUPPORT) {
            CompoundTag snap = menu.getSnapshot();
            int lostArmoryCount = snap.getInt("LostArmoryCount");
            boolean renderedLostTip = false;
            if (lostArmoryCount > 0) {
                int bx = this.leftPos + LOST_ARMORY_BADGE_X;
                int by = this.topPos + LOST_ARMORY_BADGE_Y;
                if (mouseX >= bx && mouseX < bx + LOST_ARMORY_BADGE_W
                    && mouseY >= by && mouseY < by + LOST_ARMORY_BADGE_H) {
                    List<Component> tips = new ArrayList<>();
                    tips.add(Component.translatable("gui.biocomputer_maid_bridge.lost_armory_tip.title", lostArmoryCount));
                    HolderLookup.Provider registries = resolveClientRegistries();
                    ListTag summaryJson = snap.getList("LostArmorySummaryJson", Tag.TAG_STRING);
                    if (!summaryJson.isEmpty()) {
                        for (int i = 0; i < summaryJson.size(); i++) {
                            Component entry = parseComponentJson(summaryJson.getString(i), registries);
                            if (entry != null) {
                                tips.add(Component.literal("· ").withStyle(ChatFormatting.GRAY)
                                    .append(entry.copy().withStyle(ChatFormatting.WHITE)));
                            }
                        }
                    } else {
                        ListTag summary = snap.getList("LostArmorySummary", Tag.TAG_STRING);
                        for (int i = 0; i < summary.size(); i++) {
                            tips.add(Component.literal("§7· §f" + summary.getString(i)));
                        }
                    }
                    tips.add(Component.translatable("gui.biocomputer_maid_bridge.lost_armory_tip.note"));
                    g.renderTooltip(this.font, tips, java.util.Optional.empty(), mouseX, mouseY);
                    renderedLostTip = true;
                }
            }
            if (!renderedLostTip) {
                List<ItemStack> templates = parseArmoryTemplates(snap);
                String mode = getCurrentSupportMode();
                boolean needsAmmo = CombatSupportService.modeNeedsAmmo(mode);
                int ammoCount = needsAmmo
                    ? CombatSupportService.clampOrDefaultAmmoCount(mode, snap.contains("SupportAmmoCount")
                        ? snap.getInt("SupportAmmoCount")
                        : CombatSupportService.defaultAmmoCountForMode(mode))
                    : 0;
                for (int i = 0; i < CombatSupportService.TEMPLATE_SLOT_COUNT; i++) {
                    Rect2i area = getArmoryTemplateArea(i);
                    if (mouseX >= area.getX() && mouseX < area.getX() + area.getWidth()
                        && mouseY >= area.getY() && mouseY < area.getY() + area.getHeight()) {
                        ItemStack st = i < templates.size() ? templates.get(i) : ItemStack.EMPTY;
                        List<Component> tips = new ArrayList<>();
                        if (i == CombatSupportService.SLOT_AMMO && !needsAmmo) {
                            tips.add(Component.translatable("gui.biocomputer_maid_bridge.armory_tip.ammo_unused"));
                        } else {
                            if (!st.isEmpty()) {
                                tips.add(Component.translatable("gui.biocomputer_maid_bridge.armory_tip.slot_item", armorySlotLabel(i), st.getHoverName()));
                            } else {
                                tips.add(Component.translatable("gui.biocomputer_maid_bridge.armory_tip.slot_auto", armorySlotLabel(i)));
                            }
                            if (i == CombatSupportService.SLOT_AMMO) {
                                tips.add(Component.translatable("gui.biocomputer_maid_bridge.armory_tip.ammo_count", ammoCount));
                                tips.add(Component.translatable("gui.biocomputer_maid_bridge.armory_tip.ammo_scroll"));
                            } else {
                                tips.add(Component.translatable("gui.biocomputer_maid_bridge.armory_tip.slot_usage"));
                            }
                        }
                        g.renderTooltip(this.font, tips, java.util.Optional.empty(), mouseX, mouseY);
                        break;
                    }
                }
            }
        } else if (menu.getActiveTab() == MaidRestStationMenu.TAB_FILTER) {
            boolean renderedTip = false;
            List<ItemStack> filterTpls = parseFilterTemplates(menu.getSnapshot());
            for (int i = 0; i < MaidRestStationBlockEntity.FILTER_SLOT_COUNT; i++) {
                Rect2i area = getFilterTemplateArea(i);
                if (mouseX >= area.getX() && mouseX < area.getX() + area.getWidth()
                    && mouseY >= area.getY() && mouseY < area.getY() + area.getHeight()) {
                    ItemStack st = i < filterTpls.size() ? filterTpls.get(i) : ItemStack.EMPTY;
                    if (!st.isEmpty()) {
                        g.renderTooltip(this.font, st, mouseX, mouseY);
                        renderedTip = true;
                    }
                    break;
                }
            }
            if (!renderedTip) {
                CompoundTag snap = menu.getSnapshot();
                int foodSlot = snap.contains("FoodSlotIndex") ? snap.getInt("FoodSlotIndex") : 0;
                if (foodSlot >= 0 && foodSlot < 36) {
                    int fx = this.leftPos + MATRIX_X + (foodSlot % 6) * CELL_SIZE;
                    int fy = this.topPos + MATRIX_Y + (foodSlot / 6) * CELL_SIZE;
                    if (mouseX >= fx && mouseX < fx + CELL_SIZE - 1 && mouseY >= fy && mouseY < fy + CELL_SIZE - 1) {
                        List<Component> tips = List.of(
                            Component.translatable("gui.biocomputer_maid_bridge.food_slot_tip.title", foodSlot + 1),
                            Component.translatable("gui.biocomputer_maid_bridge.food_slot_tip.quota", MaidRestStationBlockEntity.CANTEEN_TARGET_PER_MAID),
                            Component.translatable("gui.biocomputer_maid_bridge.food_slot_tip.reclaim")
                        );
                        g.renderTooltip(this.font, tips, java.util.Optional.empty(), mouseX, mouseY);
                    }
                }
            }
        } else if (menu.getActiveTab() == MaidRestStationMenu.TAB_FACTORY && this.menu.getCarried().isEmpty()) {
            List<FactoryCardEntry> entries = parseFactoryCardEntries(menu.getSnapshot());
            for (int i = 0; i < MaidRestStationBlockEntity.FACTORY_CARD_SLOT_COUNT; i++) {
                int col = i / 3;
                int row = i % 3;
                int sx = this.leftPos + MaidRestStationMenu.TWO_COL_SLOT_X + 22 + col * MaidRestStationMenu.TWO_COL_STEP_X;
                int sy = this.topPos + 120 + row * 22;
                if (mouseX >= sx && mouseX < sx + FACTORY_SUMMARY_MAX_W && mouseY >= sy - 2 && mouseY < sy + 11) {
                    FactoryCardEntry entry = entries.get(i);
                    if (!entry.isEmpty()) {
                        Component summary = buildFactoryCardSummaryComponent(i, entry);
                        if (this.font.width(summary) > FACTORY_SUMMARY_MAX_W) {
                            g.renderTooltip(this.font, summary, mouseX, mouseY);
                        }
                    }
                    break;
                }
            }
        } else if (menu.getActiveTab() == MaidRestStationMenu.TAB_ACCESS && this.menu.getCarried().isEmpty()) {
            String admin = menu.getSnapshot().getString("OwnerName");
            Component fullAdmin = Component.translatable("gui.biocomputer_maid_bridge.admin_label", admin.isEmpty() ? "-" : admin);
            if (this.font.width(fullAdmin) > ACCESS_ADMIN_MAX_W
                && mouseX >= this.leftPos + 16 && mouseX < this.leftPos + 16 + ACCESS_ADMIN_MAX_W
                && mouseY >= this.topPos + 70 && mouseY < this.topPos + 83) {
                g.renderTooltip(this.font, fullAdmin, mouseX, mouseY);
            }
        }
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (menu.getActiveTab() == MaidRestStationMenu.TAB_WIRELESS_IO && scrollY != 0.0) {
            for (int i = 0; i < ioTagBoxes.length; i++) {
                EditBox box = ioTagBoxes[i];
                if (box == null) continue;
                int col = i / 3;
                int row = i % 3;
                int rowX = this.leftPos + MaidRestStationMenu.TWO_COL_SLOT_X - 2 + col * MaidRestStationMenu.TWO_COL_STEP_X;
                int rowY = this.topPos + 72 + row * 30;
                boolean overRow = mouseX >= rowX && mouseX < rowX + 152 && mouseY >= rowY && mouseY < rowY + 20;
                if (box.isMouseOver(mouseX, mouseY) || overRow) {
                    String currentCanonical = StandardIoTag.normalizeForStorage(box.getValue());
                    if (!currentCanonical.isEmpty() && !IO_TAG_PRESETS.contains(currentCanonical)) {
                        customIoTagMemory[i] = currentCanonical;
                    }
                    List<String> cycle = new ArrayList<>(IO_TAG_PRESETS);
                    String remembered = StandardIoTag.normalizeForStorage(customIoTagMemory[i]);
                    if (!remembered.isEmpty() && !cycle.contains(remembered)) {
                        cycle.add(remembered);
                    }
                    int curIdx = cycle.indexOf(currentCanonical);
                    int dir = scrollY > 0 ? -1 : 1;
                    int nextIdx = curIdx < 0 ? 0 : Math.floorMod(curIdx + dir, cycle.size());
                    String nextCanonical = cycle.get(nextIdx);

                    box.setValue(StandardIoTag.displayLabel(nextCanonical));
                    box.moveCursorToEnd(false);
                    sendAction(Action.SET_IO_TAG, i, nextCanonical, "");
                    if (Minecraft.getInstance().player != null) {
                        Minecraft.getInstance().player.playNotifySound(
                            net.minecraft.sounds.SoundEvents.UI_BUTTON_CLICK.value(),
                            net.minecraft.sounds.SoundSource.PLAYERS,
                            0.35F,
                            scrollY > 0 ? 1.25F : 1.05F
                        );
                    }
                    return true;
                }
            }
        }
        if (menu.getActiveTab() == MaidRestStationMenu.TAB_WARP_SUPPORT && scrollY != 0.0) {
            String mode = getCurrentSupportMode();
            if (CombatSupportService.modeNeedsAmmo(mode)) {
                Rect2i ammoArea = getArmoryTemplateArea(CombatSupportService.SLOT_AMMO);
                if (mouseX >= ammoArea.getX() && mouseX < ammoArea.getX() + ammoArea.getWidth()
                    && mouseY >= ammoArea.getY() && mouseY < ammoArea.getY() + ammoArea.getHeight()) {
                    int cur = CombatSupportService.clampOrDefaultAmmoCount(mode, menu.getSnapshot().contains("SupportAmmoCount")
                        ? menu.getSnapshot().getInt("SupportAmmoCount")
                        : CombatSupportService.defaultAmmoCountForMode(mode));
                    int step = hasShiftDown() ? 64 : 16;
                    int next = CombatSupportService.clampAmmoCount(mode, cur + (scrollY > 0 ? step : -step));
                    if (next != cur) {
                        sendAction(Action.SET_SUPPORT_AMMO_COUNT, next, "", "");
                    }
                    return true;
                }
            }
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        // Tab 3 的 38 格保护矩阵已注册为 TransparentHitWidget，交由 super.mouseClicked 统一分发避免双次触发
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        // 输入框聚焦时，屏蔽 E 键关闭背包，允许正常输入字母 e
        if (stationNameBox != null && stationNameBox.isFocused()) {
            if (keyCode == 256) { // ESC
                stationNameBox.setFocused(false);
                return true;
            }
            return stationNameBox.keyPressed(keyCode, scanCode, modifiers) || true;
        }
        if (menu.getActiveTab() == MaidRestStationMenu.TAB_WIRELESS_IO) {
            for (EditBox b : ioTagBoxes) {
                if (b != null && b.isFocused()) {
                    if (keyCode == 256) {
                        b.setFocused(false);
                        return true;
                    }
                    return b.keyPressed(keyCode, scanCode, modifiers) || true;
                }
            }
        }
        if (menu.getActiveTab() == MaidRestStationMenu.TAB_WARP_SUPPORT && armoryTagBox != null && armoryTagBox.isFocused()) {
            if (keyCode == 256) {
                armoryTagBox.setFocused(false);
                return true;
            }
            return armoryTagBox.keyPressed(keyCode, scanCode, modifiers) || true;
        }
        if (menu.getActiveTab() == MaidRestStationMenu.TAB_FACTORY && factoryFrogBox != null && factoryFrogBox.isFocused()) {
            if (keyCode == 256) {
                factoryFrogBox.setFocused(false);
                return true;
            }
            return factoryFrogBox.keyPressed(keyCode, scanCode, modifiers) || true;
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    private static Component armorySlotLabel(int slotIdx) {
        return switch (slotIdx) {
            case CombatSupportService.SLOT_HEAD -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.head");
            case CombatSupportService.SLOT_CHEST -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.chest");
            case CombatSupportService.SLOT_LEGS -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.legs");
            case CombatSupportService.SLOT_FEET -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.feet");
            case CombatSupportService.SLOT_MAINHAND -> Component.translatable("gui.biocomputer_maid_bridge.mainhand");
            case CombatSupportService.SLOT_OFFHAND -> Component.translatable("gui.biocomputer_maid_bridge.offhand");
            case CombatSupportService.SLOT_AMMO -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.ammo");
            default -> Component.translatable("gui.biocomputer_maid_bridge.armory_slot.fallback");
        };
    }

    private boolean isClientAdmin(CompoundTag snap) {
        if (!snap.hasUUID("OwnerUuid")) return true;
        if (Minecraft.getInstance().player == null) return false;
        return snap.getUUID("OwnerUuid").equals(Minecraft.getInstance().player.getUUID());
    }

    private static HolderLookup.Provider resolveClientRegistries() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != null) {
            return mc.level.registryAccess();
        }
        if (mc.getConnection() != null) {
            return mc.getConnection().registryAccess();
        }
        return RegistryAccess.EMPTY;
    }

    @Nullable
    private static Component parseComponentJson(@Nullable String json, HolderLookup.Provider registries) {
        if (json == null || json.isBlank()) return null;
        try {
            return Component.Serializer.fromJson(json, registries);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static AlertState parseAlert(String raw) {
        for (AlertState s : AlertState.values()) {
            if (s.getSerializedName().equals(raw)) return s;
        }
        return AlertState.NONE;
    }

    private record PlayerEntry(UUID uuid, String name, boolean listed, boolean online) {}

    private List<PlayerEntry> collectAccessCandidates(CompoundTag snap) {
        List<PlayerEntry> out = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        Set<UUID> onlineSet = new HashSet<>();

        ListTag onlineTag = snap.getList("OnlinePlayers", Tag.TAG_COMPOUND);
        for (int i = 0; i < onlineTag.size(); i++) {
            CompoundTag p = onlineTag.getCompound(i);
            if (p.hasUUID("Uuid")) onlineSet.add(p.getUUID("Uuid"));
        }

        ListTag accessTag = snap.getList("AccessList", Tag.TAG_COMPOUND);
        for (int i = 0; i < accessTag.size(); i++) {
            CompoundTag p = accessTag.getCompound(i);
            if (p.hasUUID("Uuid")) {
                UUID id = p.getUUID("Uuid");
                seen.add(id);
                out.add(new PlayerEntry(id, p.getString("Name"), true, onlineSet.contains(id)));
            }
        }

        for (int i = 0; i < onlineTag.size(); i++) {
            CompoundTag p = onlineTag.getCompound(i);
            if (p.hasUUID("Uuid")) {
                UUID id = p.getUUID("Uuid");
                if (seen.add(id)) {
                    out.add(new PlayerEntry(id, p.getString("Name"), false, true));
                }
            }
        }
        return out;
    }
}
