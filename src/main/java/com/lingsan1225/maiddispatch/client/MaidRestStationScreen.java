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
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.renderer.Rect2i;
import net.minecraft.client.resources.language.I18n;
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

    private EditBox stationNameBox;
    private EditBox armoryTagBox;
    private EditBox factoryFrogBox;
    private final EditBox[] ioTagBoxes = new EditBox[MaidRestStationBlockEntity.IO_SLOT_COUNT];
    private final String[] customIoTagMemory = new String[MaidRestStationBlockEntity.IO_SLOT_COUNT];
    private int maidScrollOffset = 0;
    private int queueScrollOffset = 0;
    private int accessScrollOffset = 0;

    // Tab 3 的 38 格可视化矩阵点击区域参数（相对于 leftPos, topPos，配合两行顶栏统一下移 18px）
    private static final int MATRIX_X = 18;
    private static final int MATRIX_Y = 70;
    private static final int CELL_SIZE = 15;
    private static final int HANDS_X = 118;
    private static final int HANDS_Y = 70;

    // Tab 3 的 9 格防误存幽灵过滤槽坐标（3×3，相对于 leftPos, topPos）
    private static final int FILTER_GHOST_X = 211;
    private static final int FILTER_GHOST_Y = 89;
    private static final int FILTER_GHOST_STEP = 20;

    // Tab 5「跃迁支援」的 6+1 格装备幽灵模板槽坐标（相对于 leftPos, topPos）
    private static final int ARMORY_TPL_START_X = 20;
    private static final int ARMORY_TPL_Y = 140;
    private static final int ARMORY_TPL_STEP_X = 38;
    private static final int LOST_ARMORY_BADGE_X = 220;
    private static final int LOST_ARMORY_BADGE_Y = 123;
    private static final int LOST_ARMORY_BADGE_W = 62;
    private static final int LOST_ARMORY_BADGE_H = 12;
    private static final int IO_HELP_ICON_X = 252;
    private static final int IO_HELP_ICON_Y = 163;
    private static final int IO_HELP_ICON_SIZE = 16;

    public MaidRestStationScreen(MaidRestStationMenu menu, Inventory playerInventory, Component title) {
        super(menu, playerInventory, title);
        this.imageWidth = MaidRestStationMenu.GUI_WIDTH;
        this.imageHeight = MaidRestStationMenu.GUI_HEIGHT;
    }

    @Override
    protected void init() {
        super.init();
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
            String curName = snap.getString("StationName");
            if (!curName.equals(stationNameBox.getValue())) {
                stationNameBox.setValue(curName);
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
        String curName = snap.getString("StationName");
        stationNameBox = new EditBox(this.font, x + 12, y + 9, 122, 14, Component.translatable("gui.biocomputer_maid_bridge.station_name"));
        stationNameBox.setMaxLength(32);
        stationNameBox.setValue(curName);
        addRenderableWidget(stationNameBox);

        addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.save"), b ->
            sendAction(Action.SET_NAME, 0, stationNameBox.getValue(), "")
        ).bounds(x + 138, y + 8, 36, 16).build());

        // 告警清除按钮（仅告警时显示，悬停展示告警详情含军械遗失/未还明细）
        AlertState alert = parseAlert(snap.getString("AlertState"));
        if (alert.isAlerting()) {
            Button clearAlertBtn = Button.builder(Component.translatable("gui.biocomputer_maid_bridge.clear_alert"), b ->
                sendAction(Action.CLEAR_ALERT, 0, "", "")
            ).bounds(x + 180, y + 8, 102, 16).build();
            String alertDetail = snap.getString("AlertDetail");
            Component alertTypeName = Component.translatable("gui.biocomputer_maid_bridge.alert_type." + alert.getSerializedName());
            Component tip = alertDetail.isBlank()
                ? Component.translatable("gui.biocomputer_maid_bridge.clear_alert_tip_simple", alertTypeName)
                : Component.translatable("gui.biocomputer_maid_bridge.clear_alert_tip_detail", alertTypeName, alertDetail);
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
            int btnW = 69;
            int bx = x + 6 + col * (btnW + 2);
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
        ).bounds(x + 206, y + 68, 76, 16).build();
        clearBtn.active = !queue.isEmpty();
        addRenderableWidget(clearBtn);

        int visibleRows = 5;
        int maxOffset = Math.max(0, queue.size() - visibleRows);
        queueScrollOffset = Math.min(queueScrollOffset, maxOffset);

        if (queue.size() > visibleRows) {
            addRenderableWidget(Button.builder(Component.literal("▲"), b -> {
                if (queueScrollOffset > 0) { queueScrollOffset--; rebuildDynamicWidgets(); }
            }).bounds(x + 268, y + 90, 16, 16).build());
            addRenderableWidget(Button.builder(Component.literal("▼"), b -> {
                if (queueScrollOffset < maxOffset) { queueScrollOffset++; rebuildDynamicWidgets(); }
            }).bounds(x + 268, y + 244, 16, 16).build());
        }

        for (int row = 0; row < visibleRows; row++) {
            int idx = queueScrollOffset + row;
            if (idx >= queue.size()) break;
            CompoundTag q = queue.getCompound(idx);
            final int queueIdx = q.getInt("Index");
            int ry = y + 92 + row * 34;

            addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.cancel_task"), b ->
                sendAction(Action.CANCEL_QUEUE_ITEM, queueIdx, "", "")
            ).bounds(x + 224, ry + 7, 38, 16).build());
        }
    }

    private void buildOverviewWidgets(int x, int y, CompoundTag snap) {
        DispatchPolicy policy = DispatchPolicy.byName(snap.getString("DispatchPolicy"));
        Component policyText = Component.translatable("gui.biocomputer_maid_bridge.policy." + policy.getSerializedName());
        addRenderableWidget(Button.builder(policyText, b ->
            sendAction(Action.CYCLE_POLICY, 0, "", "")
        ).bounds(x + 12, y + 68, 44, 16).build());

        addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.recall_all"), b ->
            sendAction(Action.RECALL_ALL, 0, "", "")
        ).bounds(x + 60, y + 68, 56, 16).build());

        boolean shearOn = snap.getBoolean("ShearFoliage");
        addRenderableWidget(Button.builder(
            Component.translatable(shearOn ? "gui.biocomputer_maid_bridge.shear_foliage_on" : "gui.biocomputer_maid_bridge.shear_foliage_off"),
            b -> sendAction(Action.TOGGLE_SHEAR_FOLIAGE, 0, "", "")
        ).bounds(x + 120, y + 68, 56, 16).build());

        ListTag maids = snap.getList("Maids", Tag.TAG_COMPOUND);
        int visibleRows = 5;
        int maxOffset = Math.max(0, maids.size() - visibleRows);
        maidScrollOffset = Math.min(maidScrollOffset, maxOffset);

        if (maids.size() > visibleRows) {
            addRenderableWidget(Button.builder(Component.literal("▲"), b -> {
                if (maidScrollOffset > 0) { maidScrollOffset--; rebuildDynamicWidgets(); }
            }).bounds(x + 268, y + 90, 16, 16).build());
            addRenderableWidget(Button.builder(Component.literal("▼"), b -> {
                if (maidScrollOffset < maxOffset) { maidScrollOffset++; rebuildDynamicWidgets(); }
            }).bounds(x + 268, y + 244, 16, 16).build());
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
            ).bounds(x + 162, ry + 8, 16, 16).build());

            addRenderableWidget(Button.builder(Component.literal("↓"), b ->
                sendAction(Action.MOVE_MAID_DOWN, 0, "", uuidStr)
            ).bounds(x + 180, ry + 8, 16, 16).build());

            addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.recall_one"), b ->
                sendAction(Action.RECALL_MAID, 0, "", uuidStr)
            ).bounds(x + 198, ry + 8, 32, 16).build());

            Button invBtn = Button.builder(Component.translatable("gui.biocomputer_maid_bridge.open_inv"), b -> {
                ClientSetup.markPendingStationReturn(menu.getStationPos());
                sendAction(Action.OPEN_MAID_INV, 0, "", uuidStr);
            }).bounds(x + 232, ry + 8, 32, 16).build();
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
            int bx = x + 42 + col * 136;
            int by = y + 75 + row * 30;

            Component hintComp = Component.translatable(col == 0
                ? "gui.biocomputer_maid_bridge.io_tag_hint_left"
                : "gui.biocomputer_maid_bridge.io_tag_hint_right");
            EditBox box = new EditBox(this.font, bx, by, 76, 14, hintComp);
            box.setMaxLength(StandardIoTag.MAX_TAG_LENGTH);
            box.setHint(hintComp);
            box.setValue(StandardIoTag.displayLabel(i < tags.size() ? tags.getString(i) : ""));
            ioTagBoxes[i] = box;
            addRenderableWidget(box);

            addRenderableWidget(Button.builder(Component.literal("✓"), b ->
                sendAction(Action.SET_IO_TAG, slotIdx, StandardIoTag.normalizeForStorage(ioTagBoxes[slotIdx].getValue()), "")
            ).bounds(bx + 78, by - 1, 18, 16).build());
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
        ).bounds(x + 202, y + 68, 78, 16).build());

        byte[] prot = snap.getByteArray("ProtectedSlots");
        int foodSlot = snap.contains("FoodSlotIndex") ? snap.getInt("FoodSlotIndex") : 0;
        for (int i = 0; i < 36; i++) {
            final int slotIdx = i;
            int cx = x + MATRIX_X + (i % 6) * CELL_SIZE;
            int cy = y + MATRIX_Y + (i / 6) * CELL_SIZE;
            boolean isFood = (foodSlot == i);
            boolean blocked = i < prot.length && prot[i] != 0;
            String stateTag = isFood ? "[食物专槽]" : (blocked ? "[已锁]" : "[可卸]");
            Component label = Component.literal("保护槽#" + (i + 1) + stateTag);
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
            String handName = h == 0 ? "主手" : "副手";
            Component label = Component.literal("保护槽:" + handName + (blocked ? "[已锁]" : "[可卸]"));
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
            String itemDesc = st.isEmpty() ? "空" : st.getHoverName().getString();
            Component label = Component.literal("过滤槽#" + (i + 1) + "[" + itemDesc + "]");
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
                    Component.literal("§c[防误存过滤] 该物品附加数据过大（超过 16KB 上限），无法设为模板！"), true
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
        ).bounds(x + 14, y + 70, 134, 16).build());

        boolean fallback = !snap.contains("CraftFallbackToHandcraft") || snap.getBoolean("CraftFallbackToHandcraft");
        Component fbText = Component.translatable(fallback
            ? "gui.biocomputer_maid_bridge.craft_fallback_on"
            : "gui.biocomputer_maid_bridge.craft_fallback_off");
        addRenderableWidget(Button.builder(fbText, b ->
            sendAction(Action.TOGGLE_CRAFT_FALLBACK, 0, "", "")
        ).bounds(x + 154, y + 70, 128, 16).build());

        if (ModCompat.isCreateLoaded()) {
            String frogAddr = snap.getString("FactoryFrogAddress");
            factoryFrogBox = new EditBox(this.font, x + 98, y + 93, 162, 14, Component.translatable("gui.biocomputer_maid_bridge.factory_frog_hint"));
            factoryFrogBox.setMaxLength(32);
            factoryFrogBox.setHint(Component.translatable("gui.biocomputer_maid_bridge.factory_frog_hint"));
            factoryFrogBox.setValue(frogAddr);
            addRenderableWidget(factoryFrogBox);

            addRenderableWidget(Button.builder(Component.literal("✓"), b ->
                sendAction(Action.SET_FACTORY_FROG_ADDRESS, 0, factoryFrogBox.getValue(), "")
            ).bounds(x + 264, y + 92, 18, 16).build());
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
        ).bounds(x + 122, y + 72, 16, 16).build();
        minusBtn.active = count > 1;
        addRenderableWidget(minusBtn);

        Button plusBtn = Button.builder(Component.literal("+"), b ->
            sendAction(Action.SET_SUPPORT_COUNT, Math.min(4, count + 1), "", "")
        ).bounds(x + 168, y + 72, 16, 16).build();
        plusBtn.active = count < 4;
        addRenderableWidget(plusBtn);

        // 战斗模式切换
        Component modeComp = Component.translatable("gui.biocomputer_maid_bridge.support_mode." + mode);
        addRenderableWidget(Button.builder(modeComp, b ->
            sendAction(Action.CYCLE_SUPPORT_MODE, 0, "", "")
        ).bounds(x + 190, y + 72, 92, 16).build());

        // 军械库隙间标签框 + 保存按钮
        armoryTagBox = new EditBox(this.font, x + 78, y + 100, 86, 14, Component.translatable("gui.biocomputer_maid_bridge.armory_tag_hint"));
        armoryTagBox.setMaxLength(StandardIoTag.MAX_TAG_LENGTH);
        armoryTagBox.setHint(Component.translatable("gui.biocomputer_maid_bridge.armory_tag_hint"));
        armoryTagBox.setValue(StandardIoTag.displayLabel(armoryTag));
        addRenderableWidget(armoryTagBox);

        addRenderableWidget(Button.builder(Component.literal("✓"), b ->
            sendAction(Action.SET_ARMORY_TAG, 0, StandardIoTag.normalizeForStorage(armoryTagBox.getValue()), "")
        ).bounds(x + 166, y + 99, 18, 16).build());

        // 残血应急撤回开关
        Component retreatLabel = Component.translatable(lowHpRetreat
            ? "gui.biocomputer_maid_bridge.support_retreat_on"
            : "gui.biocomputer_maid_bridge.support_retreat_off");
        addRenderableWidget(Button.builder(retreatLabel, b ->
            sendAction(Action.TOGGLE_SUPPORT_RETREAT, 0, "", "")
        ).bounds(x + 190, y + 99, 92, 16).build());

        // 6+1 装备幽灵模板槽透明 Widget 壳（左键放入鼠标物品不消耗，右键清空，支持 JEI 拖入与 MCPFabric 点击；禁用弹药槽不注册热区）
        List<ItemStack> templates = parseArmoryTemplates(snap);
        boolean needsAmmo = CombatSupportService.modeNeedsAmmo(mode);
        for (int i = 0; i < CombatSupportService.TEMPLATE_SLOT_COUNT; i++) {
            if (i == CombatSupportService.SLOT_AMMO && !needsAmmo) continue;
            final int slotIdx = i;
            int sx = x + ARMORY_TPL_START_X + i * ARMORY_TPL_STEP_X;
            int sy = y + ARMORY_TPL_Y;
            ItemStack st = i < templates.size() ? templates.get(i) : ItemStack.EMPTY;
            String itemDesc = st.isEmpty() ? "自动兜底" : st.getHoverName().getString();
            Component label = Component.literal("支援模板:" + CombatSupportService.slotDisplayName(i) + "[" + itemDesc + "]");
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
                        Component.literal("§c[武装配装] " + check.rejectReason()), true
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
                    Component.literal("§c[武装配装] 该装备附加数据过大（超过 16KB 上限），无法设为模板！"), true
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
        ).bounds(x + 148, y + 68, 114, 16).build();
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
            }).bounds(x + 248, y + 94, 16, 16).build());
            addRenderableWidget(Button.builder(Component.literal("▼"), b -> {
                if (accessScrollOffset < maxOff) { accessScrollOffset++; rebuildDynamicWidgets(); }
            }).bounds(x + 248, y + 208, 16, 16).build());
        }

        for (int r = 0; r < visible; r++) {
            int idx = accessScrollOffset + r;
            if (idx >= merged.size()) break;
            PlayerEntry pe = merged.get(idx);
            int ry = y + 94 + r * 24;
            String prefix = pe.listed ? "☑ " : "☐ ";
            String suffix = pe.online ? " (在线)" : " (离线)";
            Button toggle = Button.builder(Component.literal(prefix + pe.name + suffix), b ->
                sendAction(Action.TOGGLE_ACCESS_PLAYER, 0, pe.name, pe.uuid.toString())
            ).bounds(x + 16, ry, 224, 20).build();
            toggle.active = isAdmin;
            addRenderableWidget(toggle);
        }
    }

    private void switchTab(int newTab) {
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
            BrassUiHelper.drawConsole(g, x + 62, y + 185, 174, 84);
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
            g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.io_hint"), x + 16, y + 167, 0xD8C39A, false);
            renderIoHelpCircle(g, x + IO_HELP_ICON_X, y + IO_HELP_ICON_Y, mouseX, mouseY);
        } else if (tab == MaidRestStationMenu.TAB_FILTER) {
            renderFilterMatrix(g, x, y, snap, mouseX, mouseY);
        } else if (tab == MaidRestStationMenu.TAB_FACTORY) {
            renderFactoryContent(g, x, y, snap);
        } else if (tab == MaidRestStationMenu.TAB_WARP_SUPPORT) {
            renderWarpSupportContent(g, x, y, snap, mouseX, mouseY);
        } else if (tab == MaidRestStationMenu.TAB_ACCESS) {
            String admin = snap.getString("OwnerName");
            g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.admin_label", admin.isEmpty() ? "-" : admin), x + 16, y + 72, 0xF0D8A8, false);
        } else if (tab == MaidRestStationMenu.TAB_CANTEEN) {
            renderCanteenContent(g, x, y, snap);
        }
    }

    private void renderCanteenContent(GuiGraphics g, int x, int y, CompoundTag snap) {
        g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.canteen_title"), x + 16, y + 74, 0xFFE4A0, false);
        int foodSlot = snap.contains("FoodSlotIndex") ? snap.getInt("FoodSlotIndex") : 0;
        Component foodSlotDesc = (foodSlot >= 0 && foodSlot < 36)
            ? Component.translatable("gui.biocomputer_maid_bridge.food_slot_label", foodSlot + 1)
            : Component.translatable("gui.biocomputer_maid_bridge.food_slot_none");
        g.drawString(this.font, foodSlotDesc, x + 16, y + 92, 0xFFCC66, false);
        g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.canteen_hint"), x + 16, y + 148, 0xC8B898, false);
        g.drawWordWrap(
            this.font,
            Component.translatable("gui.biocomputer_maid_bridge.canteen_quota_hint", MaidRestStationBlockEntity.CANTEEN_TARGET_PER_MAID),
            x + 16,
            y + 161,
            264,
            0xA8C89E
        );
    }

    private void renderQueueContent(GuiGraphics g, int x, int y, CompoundTag snap) {
        ListTag queue = snap.getList("TaskQueue", Tag.TAG_COMPOUND);
        g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.queue_header", queue.size()), x + 14, y + 72, 0xE8D8B0, false);

        if (queue.isEmpty()) {
            g.drawCenteredString(this.font, Component.translatable("gui.biocomputer_maid_bridge.no_queue"), x + imageWidth / 2, y + 162, 0xB8A688);
            return;
        }

        int visibleRows = 5;
        for (int row = 0; row < visibleRows; row++) {
            int idx = queueScrollOffset + row;
            if (idx >= queue.size()) break;
            CompoundTag q = queue.getCompound(idx);
            int ry = y + 90 + row * 34;

            g.fill(x + 12, ry, x + 266, ry + 31, 0x88241E18);
            g.renderOutline(x + 12, ry, 254, 31, 0xAA8E6D3F);

            String kind = q.getString("Kind");
            String modeKey = q.getString("ModeKey");
            String extId = q.getString("ExternalTaskId");
            String ioTag = q.getString("IoTag");
            String waitReason = q.getString("WaitReason");

            String title = "#" + (idx + 1) + " " + resolveTaskTitle(kind, modeKey, extId);
            if (!ioTag.isEmpty()) {
                title += " [" + StandardIoTag.displayLabel(ioTag) + "]";
            }
            if (title.length() > 22) title = title.substring(0, 21) + "..";
            g.drawString(this.font, title, x + 18, ry + 5, 0xFFF2D8, false);

            // 第二行：目标坐标/半径 + 等待原因标签
            String posInfo = ("DEPOSIT".equals(kind) || "WITHDRAW".equals(kind))
                ? Component.translatable("gui.biocomputer_maid_bridge.queue_io_chest").getString()
                : String.format("(%d,%d,%d) R%d", q.getInt("PosX"), q.getInt("PosY"), q.getInt("PosZ"), q.getInt("Radius"));
            g.drawString(this.font, posInfo, x + 18, ry + 18, 0xB8B0A0, false);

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
            g.drawString(this.font, reasonComp, Math.max(x + 126, x + 218 - rWidth), ry + 18, reasonColor, false);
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
        int sqX = Math.max(x + 186, x + 282 - this.font.width(seatQueueText));
        g.drawString(this.font, seatQueueText, sqX, y + 72, 0xE8D8B0, false);

        ListTag maids = snap.getList("Maids", Tag.TAG_COMPOUND);
        if (maids.isEmpty()) {
            g.drawCenteredString(this.font, Component.translatable(ModCompat.isCreateLoaded()
                ? "gui.biocomputer_maid_bridge.no_maids"
                : "gui.biocomputer_maid_bridge.no_maids_standalone"), x + imageWidth / 2, y + 162, 0xB8A688);
            return;
        }

        int visibleRows = 5;
        for (int row = 0; row < visibleRows; row++) {
            int idx = maidScrollOffset + row;
            if (idx >= maids.size()) break;
            CompoundTag m = maids.getCompound(idx);
            int ry = y + 90 + row * 34;

            // 单条女仆卡片（暗底 + 黄铜细边，宽度拉大到 254）
            g.fill(x + 12, ry, x + 266, ry + 31, 0x88241E18);
            g.renderOutline(x + 12, ry, 254, 31, 0xAA8E6D3F);

            // 女仆小头像渲染框（加 Scissor 裁切防模型溢出边框）
            g.fill(x + 16, ry + 3, x + 40, ry + 27, 0xAA14110E);
            g.renderOutline(x + 16, ry + 3, 24, 24, 0xFF7A5E36);
            int entityId = m.getInt("EntityId");
            g.enableScissor(x + 17, ry + 4, x + 39, ry + 26);
            renderMaidAvatar(g, x + 28, ry + 25, entityId);
            g.disableScissor();

            // 女仆名、状态胶囊、背包占用
            String name = m.getString("Name");
            if (name.length() > 12) name = name.substring(0, 11) + "..";
            g.drawString(this.font, name, x + 45, ry + 5, 0xFFF2D8, false);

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
                if (sub.length() > 4) sub = sub.substring(0, 4);
                stLabel = stLabel + "·" + sub;
            }
            g.drawString(this.font, stLabel, x + 45, ry + 18, stColor, false);

            int used = m.getInt("InvUsed");
            int total = m.getInt("InvTotal");
            if (total > 0) {
                String invStr = used + "/" + total;
                int invColor = (used >= total) ? 0xFF6666 : 0xC8D6C8;
                g.drawString(this.font, invStr, x + 126, ry + 18, invColor, false);
            }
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
        g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.matrix_title"), x + 14, y + 165, 0xE8D2A4, false);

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
        g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.filter_ghost_hint"), x + 14, y + 175, 0xB8A688, false);
    }

    private void drawProtectCell(GuiGraphics g, int cx, int cy, boolean blocked, boolean isFood, int mouseX, int mouseY) {
        boolean hover = mouseX >= cx && mouseX < cx + CELL_SIZE - 1 && mouseY >= cy && mouseY < cy + CELL_SIZE - 1;
        int bg = isFood ? 0xCC4A3414 : (blocked ? 0xCC4A1E1E : 0xCC221E1A);
        int border = hover ? 0xFFFFE082 : (isFood ? 0xFFFFB74D : (blocked ? 0xFFE53935 : 0xFF8B6E43));
        g.fill(cx, cy, cx + CELL_SIZE - 1, cy + CELL_SIZE - 1, bg);
        g.renderOutline(cx, cy, CELL_SIZE - 1, CELL_SIZE - 1, border);
        if (isFood) {
            g.drawCenteredString(this.font, "食", cx + (CELL_SIZE - 1) / 2, cy + 3, 0xFFFFCC66);
        } else if (blocked) {
            g.drawCenteredString(this.font, "Ø", cx + (CELL_SIZE - 1) / 2, cy + 3, 0xFFFF5252);
        }
    }

    private void renderFactoryContent(GuiGraphics g, int x, int y, CompoundTag snap) {
        if (ModCompat.isCreateLoaded()) {
            g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.factory_frog_label"), x + 16, y + 96, 0xE8D2A4, false);
        } else {
            g.drawString(this.font, "§7放入已绑定输入/输出容器的工厂标记卡，即可执行工厂制造", x + 16, y + 96, 0xB8A688, false);
        }
        ListTag summaries = snap.getList("FactoryCardSummaries", Tag.TAG_STRING);
        for (int i = 0; i < MaidRestStationBlockEntity.FACTORY_CARD_SLOT_COUNT; i++) {
            int col = i / 3;
            int row = i % 3;
            int sx = x + 42 + col * 136;
            int sy = y + 120 + row * 22;
            String desc = i < summaries.size() ? summaries.getString(i) : "";
            if (desc.isEmpty()) {
                g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.factory_card_empty", i + 1), sx, sy, 0x8F836D, false);
            } else {
                String trimmed = desc.length() > 14 ? desc.substring(0, 13) + "…" : desc;
                g.drawString(this.font, trimmed, sx, sy, 0x99F3BD, false);
            }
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

        // 左侧跃迁升级状态提示
        g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.warp_slot_label"), x + 42, y + 72, 0xF0D8A8, false);
        Component statusText = Component.translatable(hasWarp
            ? "gui.biocomputer_maid_bridge.warp_status_ready"
            : "gui.biocomputer_maid_bridge.warp_status_missing");
        g.drawString(this.font, statusText, x + 42, y + 84, hasWarp ? 0x6BFFB3 : 0xB8A688, false);

        // 支援人数显示
        g.drawCenteredString(this.font, count + "名", x + 153, y + 76, 0xFFF2D8);

        // 军械库标签说明
        g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.armory_tag_label"), x + 16, y + 103, 0xE8D2A4, false);

        // 6+1 装备幽灵模板槽说明与渲染（按当前战斗模式独立配装）
        Component modeComp = Component.translatable("gui.biocomputer_maid_bridge.support_mode." + mode);
        String tplTitle = Component.translatable("gui.biocomputer_maid_bridge.armory_tpl_title_mode", modeComp.getString()).getString();
        int lostArmoryCount = snap.getInt("LostArmoryCount");
        if (lostArmoryCount > 0) {
            int maxTitleW = (LOST_ARMORY_BADGE_X - 4) - 16;
            if (this.font.width(tplTitle) > maxTitleW) {
                tplTitle = this.font.plainSubstrByWidth(tplTitle, Math.max(20, maxTitleW - 6)) + "…";
            }
        }
        g.drawString(this.font, tplTitle, x + 16, y + 125, 0xE8D2A4, false);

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

            String slotLabel = disabledAmmo ? "无需" : CombatSupportService.slotDisplayName(i);
            g.drawCenteredString(this.font, slotLabel, sx + 9, sy + 21, disabledAmmo ? 0x887A7064 : 0xD8C39A);
        }
        g.drawString(this.font, Component.translatable(needsAmmo
            ? "gui.biocomputer_maid_bridge.armory_tpl_hint_ammo"
            : "gui.biocomputer_maid_bridge.armory_tpl_hint"), x + 16, y + 171, 0xA89878, false);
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
                    ListTag summary = snap.getList("LostArmorySummary", Tag.TAG_STRING);
                    for (int i = 0; i < summary.size(); i++) {
                        tips.add(Component.literal("§7· §f" + summary.getString(i)));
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
                            tips.add(Component.literal("§7当前攻击模式无需配置弹药"));
                        } else {
                            if (!st.isEmpty()) {
                                tips.add(Component.literal("§e" + CombatSupportService.slotDisplayName(i) + "：§f" + st.getHoverName().getString()));
                            } else {
                                tips.add(Component.literal("§e" + CombatSupportService.slotDisplayName(i) + "：§7自动从军械库匹配"));
                            }
                            if (i == CombatSupportService.SLOT_AMMO) {
                                tips.add(Component.literal("§a每人携带数量：" + ammoCount + " 发"));
                                tips.add(Component.literal("§7滚轮调整 ±16（Shift 滚轮 ±64，库存不足时自动均分）"));
                            } else {
                                tips.add(Component.literal("§7左键/JEI拖入指定 · 右键清空恢复自动兜底"));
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
                int rowX = this.leftPos + 18 + col * 136;
                int rowY = this.topPos + 72 + row * 30;
                boolean overRow = mouseX >= rowX && mouseX < rowX + 122 && mouseY >= rowY && mouseY < rowY + 20;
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

    private boolean isClientAdmin(CompoundTag snap) {
        if (!snap.hasUUID("OwnerUuid")) return true;
        if (Minecraft.getInstance().player == null) return false;
        return snap.getUUID("OwnerUuid").equals(Minecraft.getInstance().player.getUUID());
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
