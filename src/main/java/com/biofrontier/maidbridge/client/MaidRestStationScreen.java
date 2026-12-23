package com.biofrontier.maidbridge.client;

import com.biofrontier.maidbridge.block.AlertState;
import com.biofrontier.maidbridge.block.DispatchPolicy;
import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.biofrontier.maidbridge.menu.MaidRestStationMenu;
import com.biofrontier.maidbridge.menu.StationSyncPayloads;
import com.biofrontier.maidbridge.menu.StationSyncPayloads.Action;
import com.biofrontier.maidbridge.menu.StationSyncPayloads.StationActionPayload;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.Slot;
import net.neoforged.neoforge.network.PacketDistributor;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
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
    // 直接复用 Create: Biotech 能工智人的黄铜九宫格 Sprites
    private static final ResourceLocation SPRITE_WORKSPACE = ResourceLocation.fromNamespaceAndPath("create_biotech", "biocomputing/brass/workspace");
    private static final ResourceLocation SPRITE_PALETTE = ResourceLocation.fromNamespaceAndPath("create_biotech", "biocomputing/brass/palette");
    private static final ResourceLocation SPRITE_CONSOLE = ResourceLocation.fromNamespaceAndPath("create_biotech", "biocomputing/brass/console");
    private static final ResourceLocation SPRITE_TAB = ResourceLocation.fromNamespaceAndPath("create_biotech", "biocomputing/brass/console_tab");

    private EditBox stationNameBox;
    private final EditBox[] ioTagBoxes = new EditBox[MaidRestStationBlockEntity.IO_SLOT_COUNT];
    private int maidScrollOffset = 0;
    private int queueScrollOffset = 0;
    private int accessScrollOffset = 0;

    // Tab 2 的 38 格可视化矩阵点击区域参数（相对于 leftPos, topPos，配合放大后的 296x262 窗口彻底舒展）
    private static final int MATRIX_X = 18;
    private static final int MATRIX_Y = 52;
    private static final int CELL_SIZE = 15;
    private static final int HANDS_X = 118;
    private static final int HANDS_Y = 52;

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

    private void onSnapshotUpdated() {
        // 如果玩家正在输入站名或隙间标签，不重绘控件以免丢失输入焦点与文字（renderBg 会自动渲染最新快照数据）
        if (stationNameBox != null && stationNameBox.isFocused()) return;
        if (menu.getActiveTab() == MaidRestStationMenu.TAB_WIRELESS_IO) {
            for (EditBox b : ioTagBoxes) {
                if (b != null && b.isFocused()) return;
            }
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

        // 告警清除按钮（仅告警时显示）
        AlertState alert = parseAlert(snap.getString("AlertState"));
        if (alert.isAlerting()) {
            addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.clear_alert"), b ->
                sendAction(Action.CLEAR_ALERT, 0, "", "")
            ).bounds(x + 180, y + 8, 102, 16).build());
        }

        // 5 个标签页切换按钮（宽 54，平铺 296 宽度：小队总览 / 任务队列 / 隙间配置 / 防误存 / 访问权限）
        int queueCount = snap.getInt("QueueSize");
        Component[] tabLabels = {
            Component.translatable("gui.biocomputer_maid_bridge.tab.overview"),
            queueCount > 0
                ? Component.translatable("gui.biocomputer_maid_bridge.tab.queue_count", queueCount)
                : Component.translatable("gui.biocomputer_maid_bridge.tab.queue"),
            Component.translatable("gui.biocomputer_maid_bridge.tab.wireless_io"),
            Component.translatable("gui.biocomputer_maid_bridge.tab.filter"),
            Component.translatable("gui.biocomputer_maid_bridge.tab.access")
        };
        for (int i = 0; i < 5; i++) {
            final int tabIdx = i;
            Button tb = Button.builder(tabLabels[i], b -> switchTab(tabIdx))
                .bounds(x + 10 + i * 55, y + 28, 54, 16)
                .build();
            tb.active = (tab != i);
            addRenderableWidget(tb);
        }

        // 各标签页专属控件
        switch (tab) {
            case MaidRestStationMenu.TAB_OVERVIEW -> buildOverviewWidgets(x, y, snap);
            case MaidRestStationMenu.TAB_QUEUE -> buildQueueWidgets(x, y, snap);
            case MaidRestStationMenu.TAB_WIRELESS_IO -> buildWirelessIoWidgets(x, y, snap);
            case MaidRestStationMenu.TAB_FILTER -> buildFilterWidgets(x, y, snap);
            case MaidRestStationMenu.TAB_ACCESS -> buildAccessWidgets(x, y, snap);
        }
    }

    private void buildQueueWidgets(int x, int y, CompoundTag snap) {
        ListTag queue = snap.getList("TaskQueue", Tag.TAG_COMPOUND);

        Button clearBtn = Button.builder(Component.translatable("gui.biocomputer_maid_bridge.clear_queue"), b ->
            sendAction(Action.CLEAR_QUEUE, 0, "", "")
        ).bounds(x + 206, y + 50, 76, 16).build();
        clearBtn.active = !queue.isEmpty();
        addRenderableWidget(clearBtn);

        int visibleRows = 5;
        int maxOffset = Math.max(0, queue.size() - visibleRows);
        queueScrollOffset = Math.min(queueScrollOffset, maxOffset);

        if (queue.size() > visibleRows) {
            addRenderableWidget(Button.builder(Component.literal("▲"), b -> {
                if (queueScrollOffset > 0) { queueScrollOffset--; rebuildDynamicWidgets(); }
            }).bounds(x + 268, y + 72, 16, 16).build());
            addRenderableWidget(Button.builder(Component.literal("▼"), b -> {
                if (queueScrollOffset < maxOffset) { queueScrollOffset++; rebuildDynamicWidgets(); }
            }).bounds(x + 268, y + 226, 16, 16).build());
        }

        for (int row = 0; row < visibleRows; row++) {
            int idx = queueScrollOffset + row;
            if (idx >= queue.size()) break;
            CompoundTag q = queue.getCompound(idx);
            final int queueIdx = q.getInt("Index");
            int ry = y + 74 + row * 34;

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
        ).bounds(x + 12, y + 50, 82, 16).build());

        addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.recall_all"), b ->
            sendAction(Action.RECALL_ALL, 0, "", "")
        ).bounds(x + 97, y + 50, 48, 16).build());

        boolean shearOn = snap.getBoolean("ShearFoliage");
        addRenderableWidget(Button.builder(
            Component.translatable(shearOn ? "gui.biocomputer_maid_bridge.shear_foliage_on" : "gui.biocomputer_maid_bridge.shear_foliage_off"),
            b -> sendAction(Action.TOGGLE_SHEAR_FOLIAGE, 0, "", "")
        ).bounds(x + 148, y + 50, 52, 16).build());

        ListTag maids = snap.getList("Maids", Tag.TAG_COMPOUND);
        int visibleRows = 5;
        int maxOffset = Math.max(0, maids.size() - visibleRows);
        maidScrollOffset = Math.min(maidScrollOffset, maxOffset);

        if (maids.size() > visibleRows) {
            addRenderableWidget(Button.builder(Component.literal("▲"), b -> {
                if (maidScrollOffset > 0) { maidScrollOffset--; rebuildDynamicWidgets(); }
            }).bounds(x + 268, y + 72, 16, 16).build());
            addRenderableWidget(Button.builder(Component.literal("▼"), b -> {
                if (maidScrollOffset < maxOffset) { maidScrollOffset++; rebuildDynamicWidgets(); }
            }).bounds(x + 268, y + 226, 16, 16).build());
        }

        for (int row = 0; row < visibleRows; row++) {
            int idx = maidScrollOffset + row;
            if (idx >= maids.size()) break;
            CompoundTag m = maids.getCompound(idx);
            String uuidStr = m.hasUUID("Uuid") ? m.getUUID("Uuid").toString() : "";
            boolean loaded = m.getBoolean("Loaded");
            int ry = y + 74 + row * 34;

            addRenderableWidget(Button.builder(Component.literal("↑"), b ->
                sendAction(Action.MOVE_MAID_UP, 0, "", uuidStr)
            ).bounds(x + 162, ry + 8, 16, 16).build());

            addRenderableWidget(Button.builder(Component.literal("↓"), b ->
                sendAction(Action.MOVE_MAID_DOWN, 0, "", uuidStr)
            ).bounds(x + 180, ry + 8, 16, 16).build());

            addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.recall_one"), b ->
                sendAction(Action.RECALL_MAID, 0, "", uuidStr)
            ).bounds(x + 198, ry + 8, 32, 16).build());

            Button invBtn = Button.builder(Component.translatable("gui.biocomputer_maid_bridge.open_inv"), b ->
                sendAction(Action.OPEN_MAID_INV, 0, "", uuidStr)
            ).bounds(x + 232, ry + 8, 32, 16).build();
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
            int by = y + 57 + row * 30;

            EditBox box = new EditBox(this.font, bx, by, 76, 14, Component.translatable("gui.biocomputer_maid_bridge.io_tag_hint"));
            box.setMaxLength(24);
            box.setHint(Component.translatable("gui.biocomputer_maid_bridge.io_tag_hint"));
            box.setValue(i < tags.size() ? tags.getString(i) : "");
            ioTagBoxes[i] = box;
            addRenderableWidget(box);

            addRenderableWidget(Button.builder(Component.literal("✓"), b ->
                sendAction(Action.SET_IO_TAG, slotIdx, ioTagBoxes[slotIdx].getValue(), "")
            ).bounds(bx + 78, by - 1, 18, 16).build());
        }
    }

    private void buildFilterWidgets(int x, int y, CompoundTag snap) {
        boolean isBlack = snap.getBoolean("FilterBlacklist");
        Component modeLabel = Component.translatable(isBlack
            ? "gui.biocomputer_maid_bridge.filter_blacklist"
            : "gui.biocomputer_maid_bridge.filter_whitelist");
        addRenderableWidget(Button.builder(modeLabel, b ->
            sendAction(Action.TOGGLE_FILTER_BLACKLIST, 0, "", "")
        ).bounds(x + 202, y + 50, 78, 16).build());
    }

    private void buildAccessWidgets(int x, int y, CompoundTag snap) {
        boolean isAdmin = isClientAdmin(snap);
        boolean useWhitelist = snap.getBoolean("UseWhitelist");
        Component modeText = Component.translatable(useWhitelist
            ? "gui.biocomputer_maid_bridge.access_whitelist"
            : "gui.biocomputer_maid_bridge.access_blacklist");

        Button modeBtn = Button.builder(modeText, b ->
            sendAction(Action.TOGGLE_USE_WHITELIST, 0, "", "")
        ).bounds(x + 148, y + 50, 114, 16).build();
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
            }).bounds(x + 248, y + 76, 16, 16).build());
            addRenderableWidget(Button.builder(Component.literal("▼"), b -> {
                if (accessScrollOffset < maxOff) { accessScrollOffset++; rebuildDynamicWidgets(); }
            }).bounds(x + 248, y + 190, 16, 16).build());
        }

        for (int r = 0; r < visible; r++) {
            int idx = accessScrollOffset + r;
            if (idx >= merged.size()) break;
            PlayerEntry pe = merged.get(idx);
            int ry = y + 76 + r * 24;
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

        // 外框与顶栏：直接调用 Create: Biotech 的黄铜九宫格 Sprites
        g.blitSprite(SPRITE_WORKSPACE, x, y, this.imageWidth, this.imageHeight);
        g.blitSprite(SPRITE_CONSOLE, x + 6, y + 4, this.imageWidth - 12, 42);
        g.blitSprite(SPRITE_PALETTE, x + 6, y + 46, this.imageWidth - 12, this.imageHeight - 52);

        // 渲染玩家背包底框与激活槽位边框
        if (menu.showsInventory()) {
            g.blitSprite(SPRITE_CONSOLE, x + 62, y + 167, 174, 84);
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
            g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.io_hint"), x + 16, y + 150, 0xD8C39A, false);
        } else if (tab == MaidRestStationMenu.TAB_FILTER) {
            renderFilterMatrix(g, x, y, snap, mouseX, mouseY);
        } else if (tab == MaidRestStationMenu.TAB_ACCESS) {
            String admin = snap.getString("OwnerName");
            g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.admin_label", admin.isEmpty() ? "-" : admin), x + 16, y + 54, 0xF0D8A8, false);
        }
    }

    private void renderQueueContent(GuiGraphics g, int x, int y, CompoundTag snap) {
        ListTag queue = snap.getList("TaskQueue", Tag.TAG_COMPOUND);
        g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.queue_header", queue.size()), x + 14, y + 54, 0xE8D8B0, false);

        if (queue.isEmpty()) {
            g.drawCenteredString(this.font, Component.translatable("gui.biocomputer_maid_bridge.no_queue"), x + imageWidth / 2, y + 144, 0xB8A688);
            return;
        }

        int visibleRows = 5;
        for (int row = 0; row < visibleRows; row++) {
            int idx = queueScrollOffset + row;
            if (idx >= queue.size()) break;
            CompoundTag q = queue.getCompound(idx);
            int ry = y + 72 + row * 34;

            g.fill(x + 12, ry, x + 266, ry + 31, 0x88241E18);
            g.renderOutline(x + 12, ry, 254, 31, 0xAA8E6D3F);

            String kind = q.getString("Kind");
            String modeKey = q.getString("ModeKey");
            String extId = q.getString("ExternalTaskId");
            String ioTag = q.getString("IoTag");
            String waitReason = q.getString("WaitReason");

            String title = "#" + (idx + 1) + " " + resolveTaskTitle(kind, modeKey, extId);
            if (!ioTag.isEmpty()) {
                title += " [" + ioTag + "]";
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
        int sqX = Math.max(x + 204, x + 282 - this.font.width(seatQueueText));
        g.drawString(this.font, seatQueueText, sqX, y + 54, 0xE8D8B0, false);

        ListTag maids = snap.getList("Maids", Tag.TAG_COMPOUND);
        if (maids.isEmpty()) {
            g.drawCenteredString(this.font, Component.translatable("gui.biocomputer_maid_bridge.no_maids"), x + imageWidth / 2, y + 144, 0xB8A688);
            return;
        }

        int visibleRows = 5;
        for (int row = 0; row < visibleRows; row++) {
            int idx = maidScrollOffset + row;
            if (idx >= maids.size()) break;
            CompoundTag m = maids.getCompound(idx);
            int ry = y + 72 + row * 34;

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
        g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.matrix_title"), x + 18, y + 150, 0xE8D2A4, false);

        // 左侧 6×6 = 36 格背包
        for (int i = 0; i < 36; i++) {
            int col = i % 6;
            int row = i / 6;
            int cx = x + MATRIX_X + col * CELL_SIZE;
            int cy = y + MATRIX_Y + row * CELL_SIZE;
            boolean blocked = i < prot.length && prot[i] != 0;
            drawProtectCell(g, cx, cy, blocked, mouseX, mouseY);
        }

        // 右侧 2 格：主手(36) / 副手(37)
        for (int h = 0; h < 2; h++) {
            int idx = 36 + h;
            int cx = x + HANDS_X;
            int cy = y + HANDS_Y + h * CELL_SIZE;
            boolean blocked = idx < prot.length && prot[idx] != 0;
            drawProtectCell(g, cx, cy, blocked, mouseX, mouseY);
            g.drawString(this.font, Component.translatable(h == 0 ? "gui.biocomputer_maid_bridge.mainhand" : "gui.biocomputer_maid_bridge.offhand"), cx + 18, cy + 3, 0xD8C39A, false);
        }
    }

    private void drawProtectCell(GuiGraphics g, int cx, int cy, boolean blocked, int mouseX, int mouseY) {
        boolean hover = mouseX >= cx && mouseX < cx + CELL_SIZE - 1 && mouseY >= cy && mouseY < cy + CELL_SIZE - 1;
        int bg = blocked ? 0xCC4A1E1E : 0xCC221E1A;
        int border = hover ? 0xFFFFE082 : (blocked ? 0xFFE53935 : 0xFF8B6E43);
        g.fill(cx, cy, cx + CELL_SIZE - 1, cy + CELL_SIZE - 1, bg);
        g.renderOutline(cx, cy, CELL_SIZE - 1, CELL_SIZE - 1, border);
        if (blocked) {
            g.drawCenteredString(this.font, "Ø", cx + (CELL_SIZE - 1) / 2, cy + 3, 0xFFFF5252);
        }
    }

    @Override
    protected void renderLabels(GuiGraphics g, int mouseX, int mouseY) {
        // 不绘制原版灰字标题，全部由自定义黄铜风格内容渲染
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);
        this.renderTooltip(g, mouseX, mouseY);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        // 处理 Tab 2 的 38 格可视化矩阵点击切换红叉
        if (button == 0 && menu.getActiveTab() == MaidRestStationMenu.TAB_FILTER) {
            int mx = (int) mouseX - this.leftPos;
            int my = (int) mouseY - this.topPos;
            for (int i = 0; i < 36; i++) {
                int cx = MATRIX_X + (i % 6) * CELL_SIZE;
                int cy = MATRIX_Y + (i / 6) * CELL_SIZE;
                if (mx >= cx && mx < cx + CELL_SIZE - 1 && my >= cy && my < cy + CELL_SIZE - 1) {
                    sendAction(Action.TOGGLE_PROTECTED_SLOT, i, "", "");
                    return true;
                }
            }
            for (int h = 0; h < 2; h++) {
                int cx = HANDS_X;
                int cy = HANDS_Y + h * CELL_SIZE;
                if (mx >= cx && mx < cx + CELL_SIZE - 1 && my >= cy && my < cy + CELL_SIZE - 1) {
                    sendAction(Action.TOGGLE_PROTECTED_SLOT, 36 + h, "", "");
                    return true;
                }
            }
        }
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
