package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.config.AiClientConfig;
import com.lingsan1225.maiddispatch.maid.BackpackCourierBinding;
import com.lingsan1225.maiddispatch.maid.StandardIoTag;
import com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads;
import com.lingsan1225.maiddispatch.phone.PhoneWishData;
import com.lingsan1225.maiddispatch.phone.ProgravityPhoneItem;
import com.lingsan1225.maiddispatch.phone.ProgravityPhoneMenu;
import com.lingsan1225.maiddispatch.phone.StationNames;
import com.lingsan1225.maiddispatch.phone.SupplyKitData;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.renderer.Rect2i;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Progravity OS 4:3 大屏黄铜平板电脑界面（520×390）：
 * - 原生复用 Create: Biotech 黄铜九宫格 Sprites，与创造能工智人风格完全一致；
 * - 左侧（148px）：能工智人好友联系人列表 + 改名/删好友；
 * - 右上方支持双视图一键秒切：
 *   1. 【聊天视图】：宽敞聊天气泡 + 快捷愿望发射台；
 *   2. 【补给单 / 套组视图（Create 剪贴板纸页风格）】：左侧「我的套组库」（带 Create 剪贴板图标）+ 右侧「自由组合补给单 / 套组编辑器」，
 *      支持 套组+单件 / 单件+单件 / 套组+套组 任意组合，且全区支持从玩家物品栏和 JEI 直接拖拽物品！
 * - 左下（172×98）：蓝图/物品幽灵附件槽 + 数量步进 + Create 剪贴板补给单入口按钮；
 * - 右下（174×98）：真实 36 格玩家物品栏。
 */
public class ProgravityPhoneScreen extends AbstractContainerScreen<ProgravityPhoneMenu> {
    private static final int DEFAULT_ADD_COUNT = 16;

    // 精确 4:3 大屏平板（520×390）布局常量
    private static final int LEFT_COL_X = 8;
    private static final int LEFT_COL_W = 148;

    private static final int RIGHT_AREA_X = 162;
    private static final int RIGHT_AREA_Y = 28;
    private static final int RIGHT_AREA_W = 350;
    private static final int RIGHT_AREA_H = 252; // 覆盖聊天区 + 发射台（28..280）

    private static final int CHAT_X = 162;
    private static final int CHAT_Y = 28;
    private static final int CHAT_W = 350;
    private static final int CHAT_H = 196;

    private static final int BAR_X = 162;
    private static final int BAR_Y = 228;
    private static final int BAR_W = 350;
    private static final int BAR_H = 52;

    private static final int ATTACH_X = 162;
    private static final int ATTACH_Y = 284;
    private static final int ATTACH_W = 172;
    private static final int ATTACH_H = 98;

    private static final int INV_BOX_X = 338;
    private static final int INV_BOX_Y = 284;
    private static final int INV_BOX_W = 174;
    private static final int INV_BOX_H = 98;

    // 两个可视化幽灵附件槽坐标
    private static final int SCHEMATIC_SLOT_X = 196;
    private static final int SCHEMATIC_SLOT_Y = 301;
    private static final int ITEM_SLOT_X = 196;
    private static final int ITEM_SLOT_Y = 323;

    // 剪贴板视图内部双栏纸页常量（相对 leftPos / topPos）
    private static final int CLIP_LEFT_X = RIGHT_AREA_X + 7;
    private static final int CLIP_LEFT_Y = RIGHT_AREA_Y + 14;
    private static final int CLIP_LEFT_W = 148;
    private static final int CLIP_LEFT_H = RIGHT_AREA_H - 21;

    private static final int CLIP_RIGHT_X = CLIP_LEFT_X + CLIP_LEFT_W + 6;
    private static final int CLIP_RIGHT_Y = RIGHT_AREA_Y + 14;
    private static final int CLIP_RIGHT_W = RIGHT_AREA_W - CLIP_LEFT_W - 20;
    private static final int CLIP_RIGHT_H = RIGHT_AREA_H - 21;

    private static final int CLIP_DROP_H = 26;
    private static final int DRAWER_ROW_H = 20;
    private static final int DRAWER_BAR_H = 24;
    private static final int DRAWER_BAR_H_DOUBLE = 44;

    private enum StationDrawerTab {
        NONE,
        ENGINEERING,
        CRAFTING,
        LOGISTICS,
        TACTICS,
        WORKSPACE
    }

    private record QuickStationAction(
        Component label,
        @Nullable Component tooltip,
        @Nullable PhoneSyncPayloads.StationCommand command,
        boolean isAddWorkspace
    ) {}

    private static final class CartKitRow {
        final String kitId;
        int copies;

        CartKitRow(String kitId, int copies) {
            this.kitId = kitId;
            this.copies = copies;
        }
    }

    private static final class CartItemRow {
        final ItemStack stack;
        int count;

        CartItemRow(ItemStack stack, int count) {
            this.stack = stack.copyWithCount(1);
            this.count = Math.max(1, Math.min(999, count));
        }
    }

    private List<ProgravityPhoneItem.ContactEntry> contacts = List.of();
    private List<SupplyKitData.SupplyKit> supplyKits = List.of();
    private int selectedIdx = -1;
    private boolean hasCompleteSel = false;
    private BlockPos selPosA = null;
    private BlockPos selPosB = null;
    private int contactScroll = 0;
    private int chatScroll = 0;
    private int wishPage = 0;
    private StationDrawerTab activeStationDrawer = StationDrawerTab.NONE;

    // 两个幽灵附件槽状态
    private boolean attachUseSelection = true;
    private ItemStack attachedSchematic = ItemStack.EMPTY;
    private int attachedSchematicInvSlot = -1;
    private ItemStack attachedItem = ItemStack.EMPTY;

    // Create 剪贴板补给单 / 套组管理器状态（同会话持久化保留，关屏再开不丢购物车！）
    private static final List<CartKitRow> PERSISTENT_CART_KITS = new ArrayList<>();
    private static final List<CartItemRow> PERSISTENT_CART_ITEMS = new ArrayList<>();

    public static void clearClientSessionCache() {
        PERSISTENT_CART_KITS.clear();
        PERSISTENT_CART_ITEMS.clear();
    }

    private boolean clipboardOpen = false;
    private boolean editingKitMode = false;
    private String editingKitId = "";
    private final List<CartItemRow> editingKitItems = new ArrayList<>();
    private int kitListScroll = 0;
    private int rightListScroll = 0;

    private EditBox aliasInput;
    private Button renameBtn;
    private EditBox wishInput;
    private EditBox kitNameInput;
    private Button clipboardToggleBtn;
    private ItemStack clipboardIconCache = ItemStack.EMPTY;
    private int statusPollTicks = 0;
    private boolean lastSelectedOffline = false;

    // Phase 4：双模式 AI 助手与本机 AI 设置面板状态
    private static boolean persistentAiMode = false;
    private static final Map<String, String> LAST_SELECTED_BACKPACK_TAG = new HashMap<>();
    private boolean aiMode = persistentAiMode;
    private boolean aiSettingsOpen = false;
    private boolean aiHelpOpen = false;
    private boolean aiComposerOpen = false;
    private int pendingDeleteContactIdx = -1;
    private boolean aiKeyRevealed = false;
    private int aiDraftTimeout = 45;
    private int aiDraftRepairs = 2;
    private String aiSettingsFeedback = "";
    private String aiPromptDraft = "";
    @Nullable
    private AiAssistantClient.AiDraft aiRevisionBase = null;
    private record AiBubbleHit(int x, int y, int w, int h, int localIndex, String expectedText) {}
    private final List<AiBubbleHit> visiblePlayerAiBubbles = new ArrayList<>();
    private int recallPopupLocalIdx = -1;
    private String recallPopupContactKey = "";
    private String recallPopupExpectedText = "";
    private int recallPopupX = 0;
    private int recallPopupY = 0;
    private int recallPopupW = 74;
    private int lastChatVpBottom = 0;
    private static final int RECALL_POPUP_MIN_W = 74;
    private static final int RECALL_POPUP_H = 18;
    private EditBox aiBaseUrlInput;
    private EditBox aiModelInput;
    private EditBox aiApiKeyInput;
    private MultilinePromptBox aiPromptBox;
    private Button aiComposerClearBtn;
    private Button aiComposerSendBtn;
    private boolean lastRenderedAiBusy = false;
    private boolean lastRenderedAiDraftReady = false;
    private String lastRenderedAiDraftContact = "";

    private static String tr(String key, Object... args) {
        return Component.translatable(key, args).getString();
    }

    private static Component cmdFullName(PhoneSyncPayloads.StationCommand cmd) {
        return Component.translatable("gui.biocomputer_maid_bridge.station_cmd." + cmd.name().toLowerCase(Locale.ROOT));
    }

    private static Component cmdShortName(PhoneSyncPayloads.StationCommand cmd) {
        return Component.translatable("gui.biocomputer_maid_bridge.phone.cmd_short." + cmd.name().toLowerCase(Locale.ROOT));
    }

    private Component fitButtonLabel(Component raw, int btnWidth) {
        String s = raw.getString();
        int maxW = Math.max(12, btnWidth - 8);
        if (this.font.width(s) <= maxW) {
            return raw;
        }
        return Component.literal(this.font.plainSubstrByWidth(s, Math.max(8, maxW - 6)) + "…");
    }

    private int getRecallPopupWidth() {
        return Math.max(RECALL_POPUP_MIN_W, this.font.width(tr("gui.biocomputer_maid_bridge.phone.ai_recall_edit")) + 14);
    }

    private static String stripRevisionPrefix(String text) {
        if (text == null) return "";
        String localizedPrefix = tr("gui.biocomputer_maid_bridge.ai.revision_bubble", "");
        if (!localizedPrefix.isEmpty() && text.startsWith(localizedPrefix)) {
            return text.substring(localizedPrefix.length()).trim();
        }
        String cnPrefix = "\u3010\u4fee\u6539\u5efa\u8bae\u3011";
        if (text.startsWith(cnPrefix)) {
            return text.substring(cnPrefix.length()).trim();
        }
        if (text.startsWith("[Revision] ")) {
            return text.substring("[Revision] ".length()).trim();
        }
        return text;
    }

    public ProgravityPhoneScreen(ProgravityPhoneMenu menu, Inventory playerInventory, Component title) {
        super(menu, playerInventory, title);
        this.imageWidth = ProgravityPhoneMenu.GUI_WIDTH;
        this.imageHeight = ProgravityPhoneMenu.GUI_HEIGHT;
    }

    private ItemStack getClipboardIcon() {
        if (clipboardIconCache.isEmpty()) {
            clipboardIconCache = BuiltInRegistries.ITEM
                .getOptional(ResourceLocation.fromNamespaceAndPath("create", "clipboard"))
                .map(ItemStack::new)
                .orElseGet(() -> new ItemStack(Items.PAPER));
        }
        return clipboardIconCache;
    }

    @Override
    protected void init() {
        super.init();
        loadPhoneState();
        rebuildControls();
        scrollToBottom();
    }

    private ItemStack getHeldPhone() {
        Player p = Minecraft.getInstance().player;
        if (p == null) return ItemStack.EMPTY;
        ItemStack main = p.getItemInHand(InteractionHand.MAIN_HAND);
        if (main.getItem() instanceof ProgravityPhoneItem) return main;
        ItemStack off = p.getItemInHand(InteractionHand.OFF_HAND);
        if (off.getItem() instanceof ProgravityPhoneItem) return off;
        return ItemStack.EMPTY;
    }

    private void loadPhoneState() {
        this.supplyKits = PhoneClientHandlers.getSupplyKitCache();
        // 清理购物车中已被删除的套组引用
        PERSISTENT_CART_KITS.removeIf(r -> findKitById(r.kitId) == null);

        PhoneClientHandlers.PhoneMetaView meta = PhoneClientHandlers.getPhoneMetaCache();
        if (meta != null) {
            this.contacts = meta.contacts();
            this.hasCompleteSel = meta.hasSelection();
            this.selPosA = meta.selA();
            this.selPosB = meta.selB();
            if (this.contacts.isEmpty()) {
                this.selectedIdx = -1;
            } else {
                int stored = meta.activeIdx();
                if (this.selectedIdx < 0 || this.selectedIdx >= this.contacts.size()) {
                    this.selectedIdx = stored >= 0 && stored < this.contacts.size() ? stored : 0;
                }
                PhoneClientHandlers.clearUnread(this.contacts.get(this.selectedIdx).computerKey());
            }
        } else {
            ItemStack phone = getHeldPhone();
            this.contacts = phone.isEmpty() ? List.of() : ProgravityPhoneItem.getContacts(phone);
            this.hasCompleteSel = !phone.isEmpty() && ProgravityPhoneItem.hasCompleteSelection(phone);
            this.selPosA = this.hasCompleteSel ? ProgravityPhoneItem.getSelectionPosA(phone) : null;
            this.selPosB = this.hasCompleteSel ? ProgravityPhoneItem.getSelectionPosB(phone) : null;
            if (this.contacts.isEmpty()) {
                this.selectedIdx = -1;
            } else {
                int stored = ProgravityPhoneItem.getActiveContactIndex(phone);
                if (this.selectedIdx < 0 || this.selectedIdx >= this.contacts.size()) {
                    this.selectedIdx = stored >= 0 && stored < this.contacts.size() ? stored : 0;
                }
                PhoneClientHandlers.clearUnread(this.contacts.get(this.selectedIdx).computerKey());
            }
        }
    }

    private void rebuildControls() {
        if (!this.aiSettingsOpen) {
            this.aiKeyRevealed = false;
        }
        String prevWish = this.wishInput != null ? this.wishInput.getValue() : "";
        boolean wishFocused = this.wishInput != null && this.wishInput.isFocused();
        boolean aliasFocused = this.aliasInput != null && this.aliasInput.active && this.aliasInput.isFocused();
        String prevAlias = this.aliasInput != null ? this.aliasInput.getValue() : "";
        String prevKitName = this.kitNameInput != null ? this.kitNameInput.getValue() : "";
        boolean kitNameFocused = this.kitNameInput != null && this.kitNameInput.isFocused();
        String prevAiUrl = this.aiBaseUrlInput != null ? this.aiBaseUrlInput.getValue() : "";
        boolean aiUrlFocused = this.aiBaseUrlInput != null && this.aiBaseUrlInput.isFocused();
        String prevAiModel = this.aiModelInput != null ? this.aiModelInput.getValue() : "";
        boolean aiModelFocused = this.aiModelInput != null && this.aiModelInput.isFocused();
        String prevAiKey = this.aiApiKeyInput != null ? this.aiApiKeyInput.getValue() : "";
        boolean aiKeyFocused = this.aiApiKeyInput != null && this.aiApiKeyInput.isFocused();
        boolean aiPromptFocused = this.aiPromptBox != null && this.aiPromptBox.isFocused();
        if (this.aiPromptBox != null) {
            this.aiPromptDraft = this.aiPromptBox.getValue();
        }

        this.clearWidgets();
        this.renameBtn = null;
        this.wishInput = null;
        this.kitNameInput = null;
        this.aiBaseUrlInput = null;
        this.aiModelInput = null;
        this.aiApiKeyInput = null;
        this.aiPromptBox = null;
        this.aiComposerClearBtn = null;
        this.aiComposerSendBtn = null;

        int x = this.leftPos;
        int y = this.topPos;

        // 顶部黄铜标题栏按钮
        int topBtnY = y + 5;
        int rightEdge = x + this.imageWidth - 8;

        this.addRenderableWidget(Button.builder(Component.literal("×"), b -> onClose())
            .bounds(rightEdge - 18, topBtnY, 18, 16).build());
        rightEdge -= 22;

        this.addRenderableWidget(Button.builder(
            Component.translatable("gui.biocomputer_maid_bridge.phone_clear_sel"),
            b -> PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneContactActionPayload(
                PhoneSyncPayloads.ContactAction.CLEAR_SELECTION, 0, ""))
        ).bounds(rightEdge - 52, topBtnY, 52, 16).build());
        rightEdge -= 56;

        Component aiSettingsLabel = this.aiSettingsOpen
            ? Component.literal("§e").append(Component.translatable("gui.biocomputer_maid_bridge.ai_settings"))
            : Component.translatable("gui.biocomputer_maid_bridge.ai_settings");
        this.addRenderableWidget(Button.builder(
            aiSettingsLabel,
            b -> {
                this.aiSettingsOpen = !this.aiSettingsOpen;
                this.aiKeyRevealed = false;
                if (this.aiSettingsOpen) {
                    this.aiHelpOpen = false;
                    this.pendingDeleteContactIdx = -1;
                    this.clipboardOpen = false;
                    this.editingKitMode = false;
                    this.aiComposerOpen = false;
                    this.aiDraftTimeout = AiClientConfig.getTimeoutSeconds();
                    this.aiDraftRepairs = AiClientConfig.getMaxRepairRounds();
                    this.aiSettingsFeedback = "";
                }
                rebuildControls();
            }
        ).bounds(rightEdge - 66, topBtnY, 66, 16).build());
        rightEdge -= 70;

        this.addRenderableWidget(Button.builder(
            Component.translatable(this.aiMode ? "gui.biocomputer_maid_bridge.ai_mode_on" : "gui.biocomputer_maid_bridge.ai_mode_off"),
            b -> {
                this.aiMode = !this.aiMode;
                persistentAiMode = this.aiMode;
                this.aiHelpOpen = false;
                this.pendingDeleteContactIdx = -1;
                if (this.aiMode) {
                    this.aiSettingsOpen = false;
                    this.clipboardOpen = false;
                    this.activeStationDrawer = StationDrawerTab.NONE;
                } else {
                    this.aiComposerOpen = false;
                }
                rebuildControls();
                scrollToBottom();
            }
        ).bounds(rightEdge - 76, topBtnY, 76, 16).build());
        rightEdge -= 80;

        this.addRenderableWidget(Button.builder(
            Component.literal(this.aiHelpOpen ? "§e?" : "?"),
            b -> {
                this.aiHelpOpen = !this.aiHelpOpen;
                if (this.aiHelpOpen) {
                    this.aiSettingsOpen = false;
                    this.pendingDeleteContactIdx = -1;
                    this.clipboardOpen = false;
                    this.aiComposerOpen = false;
                }
                rebuildControls();
            }
        ).bounds(rightEdge - 16, topBtnY, 16, 16).build());

        // 左栏：可见联系人列表透明 Widget 壳（零视觉改动，供无障碍与自动化测试直接点击切换联系人）
        rebuildContactHitWidgets(x, y);

        // 左栏底部：改名 + 删好友
        int bottomLeftY = y + this.imageHeight - 30;
        int renameW = 34;
        int removeW = 24;
        int aliasW = LEFT_COL_W - 10 - renameW - removeW - 4;
        boolean hasContact = selectedIdx >= 0 && selectedIdx < contacts.size();
        boolean selectedIsStation = isSelectedStation();
        boolean canRenameContact = hasContact && !selectedIsStation;
        this.aliasInput = new EditBox(this.font, x + LEFT_COL_X + 5, bottomLeftY, aliasW, 16, Component.literal("Alias"));
        this.aliasInput.setMaxLength(ProgravityPhoneItem.MAX_CONTACT_ALIAS_LENGTH);
        if (canRenameContact && aliasFocused) {
            this.aliasInput.setValue(prevAlias);
            this.aliasInput.setFocused(true);
        } else if (hasContact) {
            this.aliasInput.setValue(displayName(contacts.get(selectedIdx)));
            if (!canRenameContact) {
                this.aliasInput.moveCursorToStart(false);
            }
            this.aliasInput.setFocused(false);
        }
        this.aliasInput.setEditable(canRenameContact);
        this.aliasInput.active = canRenameContact;
        this.addRenderableWidget(this.aliasInput);

        boolean lockedOffline = isSelectedContactUnavailable();
        this.lastSelectedOffline = lockedOffline;
        if (lockedOffline) {
            this.clipboardOpen = false;
            this.editingKitMode = false;
            this.aiComposerOpen = false;
        }
        if (!this.aiMode) {
            this.aiComposerOpen = false;
        }
        ProgravityPhoneItem.ContactEntry curContact = getSelectedContact();
        String curKey = curContact != null ? curContact.contactKey() : "";
        AiAssistantClient.AiDraft curDraft = curContact != null ? AiAssistantClient.getDraft(curKey) : null;
        this.lastRenderedAiBusy = AiAssistantClient.isBusy();
        this.lastRenderedAiDraftReady = curDraft != null && curDraft.readyToApply();
        this.lastRenderedAiDraftContact = curKey;
        boolean canOperateRight = hasContact && !lockedOffline;
        if (!selectedIsStation) {
            this.activeStationDrawer = StationDrawerTab.NONE;
        }
        this.renameBtn = this.addRenderableWidget(Button.builder(
            Component.translatable("gui.biocomputer_maid_bridge.phone_rename"),
            b -> {
                ProgravityPhoneItem.ContactEntry selected = getSelectedContact();
                if (selected != null && !selected.isStation()) {
                    String typed = aliasInput.getValue().trim();
                    if (typed.isEmpty()) return;
                    if (ProgravityPhoneItem.isDefaultAliasToken(selected.kind(), selected.alias())
                        && typed.equals(displayName(selected).trim())) {
                        return;
                    }
                    PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneContactActionPayload(
                        PhoneSyncPayloads.ContactAction.RENAME_CONTACT, selectedIdx, typed
                    ));
                }
            }
        ).bounds(x + LEFT_COL_X + 5 + aliasW + 2, bottomLeftY, renameW, 16).build());

        Button removeBtn = this.addRenderableWidget(Button.builder(
            Component.translatable("gui.biocomputer_maid_bridge.phone.delete_short"),
            b -> {
                if (selectedIdx >= 0 && selectedIdx < contacts.size()) {
                    this.pendingDeleteContactIdx = selectedIdx;
                    this.aiHelpOpen = false;
                    this.aiSettingsOpen = false;
                    this.aiComposerOpen = false;
                    this.clipboardOpen = false;
                    rebuildControls();
                }
            }
        ).bounds(x + LEFT_COL_X + 5 + aliasW + 2 + renameW + 2, bottomLeftY, removeW, 16)
            .tooltip(Tooltip.create(Component.translatable("gui.biocomputer_maid_bridge.phone.delete_contact_tip")))
            .build());
        this.renameBtn.active = canRenameContact;
        removeBtn.active = hasContact;

        if (pendingDeleteContactIdx >= contacts.size()) {
            pendingDeleteContactIdx = -1;
        }

        // ==================== 右上方多视图控件（删人确认 / AI示例帮助 / AI设置 / AI多行提示词编辑页 / 聊天视图 / 剪贴板） ====================
        if (pendingDeleteContactIdx >= 0 && pendingDeleteContactIdx < contacts.size()) {
            rebuildDeleteConfirmPanel(x, y);
        } else if (aiHelpOpen) {
            rebuildAiHelpPanel(x, y);
        } else if (aiSettingsOpen) {
            rebuildAiSettingsPanel(x, y, prevAiUrl, aiUrlFocused, prevAiModel, aiModelFocused, prevAiKey, aiKeyFocused);
        } else if (aiComposerOpen && aiMode && !clipboardOpen) {
            rebuildAiComposerPanel(x, y, canOperateRight, aiPromptFocused);
        } else if (!clipboardOpen) {
            // 【聊天视图】右中发射台（AI 模式 或 休息站 4 分类抽屉 / 能工智人愿望发射台）
            int bx = x + BAR_X + 6;
            int bw = BAR_W - 12;

            if (aiMode) {
                rebuildAiChatBar(x, y, bx, bw, canOperateRight);
            } else if (selectedIsStation) {
                rebuildStationControlBar(bx, y + BAR_Y, bw, canOperateRight);
                if (canOperateRight && this.activeStationDrawer != StationDrawerTab.NONE) {
                    int dh = getStationDrawerHeight();
                    rebuildStationDrawerRow(x + CHAT_X + 6, y + CHAT_Y + CHAT_H - dh - 2, CHAT_W - 12);
                }
            } else {
                rebuildQuickWishBar(bx, y + BAR_Y + 6, bw, canOperateRight);

                int posBtnW = 90;
                int sendW = 42;
                int inputW = bw - posBtnW - sendW - 8;

                this.wishInput = new EditBox(this.font, bx, y + BAR_Y + 28, inputW, 18, Component.literal("Wish"));
                this.wishInput.setMaxLength(48);
                this.wishInput.setHint(Component.translatable("gui.biocomputer_maid_bridge.phone_input_hint"));
                this.wishInput.setValue(prevWish);
                this.wishInput.setEditable(canOperateRight);
                this.wishInput.setFocused(canOperateRight && wishFocused);
                this.addRenderableWidget(this.wishInput);

                Button sendBtn = this.addRenderableWidget(Button.builder(
                    Component.translatable("gui.biocomputer_maid_bridge.phone_send"),
                    b -> sendWish(this.wishInput.getValue())
                ).bounds(bx + inputW + 4, y + BAR_Y + 28, sendW, 18).build());
                this.wishInput.active = canOperateRight;
                sendBtn.active = canOperateRight;

                Button posAttachBtn = this.addRenderableWidget(Button.builder(getPosAttachLabel(), b -> {
                    this.attachUseSelection = !this.attachUseSelection;
                    b.setMessage(getPosAttachLabel());
                }).bounds(bx + bw - posBtnW, y + BAR_Y + 28, posBtnW, 18).build());
                posAttachBtn.active = canOperateRight;
            }
        } else {
            // 【Create 剪贴板补给单 / 套组管理器视图】
            int lx = x + CLIP_LEFT_X;
            int ly = y + CLIP_LEFT_Y;
            this.addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_new_kit"), b -> startNewKitEdit())
                .bounds(lx + CLIP_LEFT_W - 42, ly + 4, 38, 15).build());

            int rx = x + CLIP_RIGHT_X;
            int ry = y + CLIP_RIGHT_Y;
            if (!editingKitMode) {
                int wBack = 34;
                int wClear = 36;
                int wSaveKit = 38;
                int rEdge = rx + CLIP_RIGHT_W - 4;
                this.addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.phone.back"), b -> {
                    this.clipboardOpen = false;
                    rebuildControls();
                }).bounds(rEdge - wBack, ry + 4, wBack, 15).build());
                rEdge -= wBack + 2;

                this.addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.phone.clear"), b -> {
                    PERSISTENT_CART_KITS.clear();
                    PERSISTENT_CART_ITEMS.clear();
                    rebuildControls();
                }).bounds(rEdge - wClear, ry + 4, wClear, 15).build());
                rEdge -= wClear + 2;

                Button saveAsKitBtn = this.addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_save_as_kit"), b -> saveCartAsNewKit())
                    .bounds(rEdge - wSaveKit, ry + 4, wSaveKit, 15)
                    .tooltip(Tooltip.create(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_save_as_kit_tip")))
                    .build());
                saveAsKitBtn.active = hasAnyCartEntries();
            } else {
                int wCancel = 42;
                int wSave = 34;
                this.kitNameInput = new EditBox(this.font, rx + 6, ry + 4, CLIP_RIGHT_W - wCancel - wSave - 14, 15, Component.literal("KitName"));
                this.kitNameInput.setMaxLength(20);
                this.kitNameInput.setHint(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_kit_name_hint"));
                if (kitNameFocused || !prevKitName.isEmpty()) {
                    this.kitNameInput.setValue(prevKitName);
                    this.kitNameInput.setFocused(kitNameFocused);
                }
                this.addRenderableWidget(this.kitNameInput);

                this.addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.save"), b -> commitEditingKit())
                    .bounds(rx + CLIP_RIGHT_W - wCancel - wSave - 6, ry + 4, wSave, 15).build());

                this.addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.cancel_task"), b -> {
                    this.editingKitMode = false;
                    this.rightListScroll = 0;
                    rebuildControls();
                }).bounds(rx + CLIP_RIGHT_W - wCancel - 4, ry + 4, wCancel, 15).build());
            }

            // 剪贴板视图内部套组行与清单行迷你按钮透明 Widget 壳
            rebuildClipboardHitWidgets(x, y, canOperateRight);
        }

        // ==================== 左下附件区常驻控件 ====================
        // 2 个幽灵附件槽透明 Widget 壳（仅覆盖 18×18 幽灵槽，绝不遮挡右下 36 格原版物品栏 Slot）
        rebuildGhostSlotHitWidgets(x, y, canOperateRight);

        // 物品槽右侧的「+加单」按钮：把当前单件物品一键追加到剪贴板补给单
        Button addSingleToCartBtn = this.addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.phone.attach_add_order"), b -> {
            if (!attachedItem.isEmpty()) {
                addItemToList(PERSISTENT_CART_ITEMS, attachedItem, DEFAULT_ADD_COUNT);
                attachedItem = ItemStack.EMPTY;
                rebuildControls();
            }
        }).bounds(x + ATTACH_X + ATTACH_W - 39, y + ITEM_SLOT_Y + 1, 34, 16)
            .tooltip(Tooltip.create(Component.translatable("gui.biocomputer_maid_bridge.phone.attach_add_order_tip")))
            .build());
        addSingleToCartBtn.active = canOperateRight && !attachedItem.isEmpty();

        // 底部整行：Create 剪贴板补给单 / 套组切换按钮（左侧预留空间渲染剪贴板图标）
        this.clipboardToggleBtn = this.addRenderableWidget(Button.builder(
            Component.literal("    " + getClipboardButtonLabel()),
            b -> {
                this.clipboardOpen = !this.clipboardOpen;
                this.editingKitMode = false;
                if (this.clipboardOpen) {
                    this.aiSettingsOpen = false;
                    this.aiComposerOpen = false;
                }
                rebuildControls();
            }
        ).bounds(x + ATTACH_X + 6, y + ATTACH_Y + 75, ATTACH_W - 12, 18).build());
        this.clipboardToggleBtn.active = canOperateRight;
    }

    @Nullable
    private ProgravityPhoneItem.ContactEntry getSelectedContact() {
        if (selectedIdx < 0 || selectedIdx >= contacts.size()) return null;
        return contacts.get(selectedIdx);
    }

    private boolean isSelectedStation() {
        ProgravityPhoneItem.ContactEntry c = getSelectedContact();
        return c != null && c.isStation();
    }

    private boolean isSelectedContactLoaded() {
        ProgravityPhoneItem.ContactEntry c = getSelectedContact();
        if (c == null) return false;
        return PhoneClientHandlers.getContactView(c.contactKey()).loaded();
    }

    private boolean isSelectedContactUnavailable() {
        if (this.aiSettingsOpen) return false;
        ProgravityPhoneItem.ContactEntry c = getSelectedContact();
        if (c == null) return false;
        PhoneClientHandlers.ContactRuntimeView view = PhoneClientHandlers.getContactView(c.contactKey());
        // AI 模式下，只要能工智人所在区块已加载（即使当前已关机或报错停机），也允许远程 AI 编程并「写入并启动」
        if (this.aiMode && !c.isStation() && view.loaded()) {
            return false;
        }
        return !view.online();
    }

    /** 兼容既有方法名 */
    private boolean isSelectedComputerOffline() {
        return isSelectedContactUnavailable();
    }

    /**
     * 休息站直连发射台（防臃肿 2 行布局）：
     * - 第 1 行：根据当前附件（蓝图 / 物品或补给单 / 选区 / 默认）动态上下文置顶 4 个高频快捷指令；
     * - 第 2 行：4 大一级分类抽屉按钮（工程 / 制造 / 后勤 / 战术）+ 工作区多盒编辑抽屉 + 位置切换按钮。
     */
    private void rebuildStationControlBar(int bx, int barY, int bw, boolean enabled) {
        // 第 1 行：附件上下文智能置顶高频固定位（4 格）
        List<QuickStationAction> quickActions = computeContextQuickActions();
        int gap = 4;
        int count = quickActions.size();
        int btnW = (bw - gap * (count - 1)) / Math.max(1, count);
        for (int i = 0; i < count; i++) {
            QuickStationAction act = quickActions.get(i);
            Button.Builder qbBuilder = Button.builder(fitButtonLabel(act.label(), btnW), b -> {
                if (act.isAddWorkspace()) {
                    sendWorkspaceAction(PhoneSyncPayloads.WorkspaceAction.ADD_SELECTION_BOX);
                } else if (act.command() != null) {
                    sendStationCommand(act.command());
                }
            }).bounds(bx + i * (btnW + gap), barY + 5, btnW, 18);
            if (act.tooltip() != null) {
                qbBuilder.tooltip(Tooltip.create(act.tooltip()));
            }
            Button qb = this.addRenderableWidget(qbBuilder.build());
            qb.active = enabled && (!act.isAddWorkspace() || hasCompleteSel);
        }

        // 第 2 行：4 大一级分类抽屉 + 工作区抽屉 + 位置附件按钮
        int row2Y = barY + 28;
        int posBtnW = 72;
        int drawerAreaW = bw - posBtnW - 4;
        int boxCount = 0;
        ProgravityPhoneItem.ContactEntry sel = getSelectedContact();
        if (sel != null) {
            boxCount = PhoneClientHandlers.getContactView(sel.contactKey()).workspaceBoxes().size();
        }

        StationDrawerTab[] tabs = {
            StationDrawerTab.ENGINEERING,
            StationDrawerTab.CRAFTING,
            StationDrawerTab.LOGISTICS,
            StationDrawerTab.TACTICS,
            StationDrawerTab.WORKSPACE
        };
        String[] labels = {
            drawerTabLabel(tr("gui.biocomputer_maid_bridge.phone.drawer.engineering"), StationDrawerTab.ENGINEERING),
            drawerTabLabel(tr("gui.biocomputer_maid_bridge.phone.drawer.crafting"), StationDrawerTab.CRAFTING),
            drawerTabLabel(tr("gui.biocomputer_maid_bridge.phone.drawer.logistics"), StationDrawerTab.LOGISTICS),
            drawerTabLabel(tr("gui.biocomputer_maid_bridge.phone.drawer.tactics"), StationDrawerTab.TACTICS),
            drawerTabLabel(
                boxCount > 0
                    ? tr("gui.biocomputer_maid_bridge.phone.drawer.workspace_count", boxCount)
                    : tr("gui.biocomputer_maid_bridge.phone.drawer.workspace"),
                StationDrawerTab.WORKSPACE
            )
        };
        Component[] tooltips = {
            Component.translatable("gui.biocomputer_maid_bridge.phone.drawer_tip.engineering"),
            Component.translatable("gui.biocomputer_maid_bridge.phone.drawer_tip.crafting"),
            Component.translatable("gui.biocomputer_maid_bridge.phone.drawer_tip.logistics"),
            Component.translatable("gui.biocomputer_maid_bridge.phone.drawer_tip.tactics"),
            Component.translatable("gui.biocomputer_maid_bridge.phone.drawer_tip.workspace")
        };
        int dGap = 3;
        int[] widths = { 48, 46, 48, 50, drawerAreaW - (48 + 46 + 48 + 50) - dGap * 4 };
        int curX = bx;
        for (int i = 0; i < tabs.length; i++) {
            StationDrawerTab tab = tabs[i];
            int w = widths[i];
            Button tb = this.addRenderableWidget(Button.builder(fitButtonLabel(Component.literal(labels[i]), w), b -> {
                this.activeStationDrawer = (this.activeStationDrawer == tab) ? StationDrawerTab.NONE : tab;
                rebuildControls();
            }).bounds(curX, row2Y, w, 18)
                .tooltip(Tooltip.create(tooltips[i]))
                .build());
            tb.active = enabled;
            curX += w + dGap;
        }

        Button posAttachBtn = this.addRenderableWidget(Button.builder(getPosAttachLabel(), b -> {
            this.attachUseSelection = !this.attachUseSelection;
            rebuildControls();
        }).bounds(bx + bw - posBtnW, row2Y, posBtnW, 18).build());
        posAttachBtn.active = enabled;
    }

    private String drawerTabLabel(String base, StationDrawerTab tab) {
        return this.activeStationDrawer == tab ? ("§e▾" + base) : base;
    }

    private QuickStationAction quickCmd(String prefix, PhoneSyncPayloads.StationCommand cmd) {
        Component shortLabel = prefix.isEmpty()
            ? cmdShortName(cmd)
            : Component.literal(prefix).append(cmdShortName(cmd));
        return new QuickStationAction(shortLabel, cmdFullName(cmd), cmd, false);
    }

    private List<QuickStationAction> computeContextQuickActions() {
        boolean hasSch = ModCompat.isCreateLoaded() && !attachedSchematic.isEmpty();
        boolean hasCartOrItem = hasAnyCartEntries() || !attachedItem.isEmpty();
        boolean hasSel = attachUseSelection && hasCompleteSel;

        ProgravityPhoneItem.ContactEntry sel = getSelectedContact();
        PhoneClientHandlers.ContactRuntimeView view = sel != null ? PhoneClientHandlers.getContactView(sel.contactKey()) : null;
        boolean hasWarp = view != null && view.hasWarpUpgrade();
        int activeSupport = view != null ? view.combatSupportActiveCount() : 0;

        QuickStationAction restock = quickCmd("", PhoneSyncPayloads.StationCommand.BACKPACK_RESTOCK);
        QuickStationAction collect = quickCmd("", PhoneSyncPayloads.StationCommand.BACKPACK_COLLECT);
        QuickStationAction recallAll = quickCmd("§c", PhoneSyncPayloads.StationCommand.RECALL_ALL);

        if (activeSupport > 0) {
            return List.of(
                new QuickStationAction(
                    Component.translatable("gui.biocomputer_maid_bridge.phone.quick_recall_support", activeSupport),
                    Component.translatable("gui.biocomputer_maid_bridge.phone.quick_recall_support_tip", activeSupport),
                    PhoneSyncPayloads.StationCommand.COMBAT_SUPPORT,
                    false
                ),
                restock,
                collect,
                recallAll
            );
        }

        if (hasSch) {
            return List.of(
                quickCmd("§b✦", PhoneSyncPayloads.StationCommand.BUILD_SCHEMATIC),
                quickCmd("", PhoneSyncPayloads.StationCommand.TERRAFORM_CLEAR),
                restock,
                recallAll
            );
        }
        if (hasCartOrItem) {
            ItemStack probe = !attachedItem.isEmpty() ? attachedItem : (buildMergedOrderEntries().isEmpty() ? ItemStack.EMPTY : buildMergedOrderEntries().getFirst().stack);
            if (!probe.isEmpty()) {
                ResourceLocation id = BuiltInRegistries.ITEM.getKey(probe.getItem());
                String path = id != null ? id.getPath() : "";
                if (probe.getItem() instanceof net.minecraft.world.item.PotionItem) {
                    return List.of(
                        quickCmd("§d✦", PhoneSyncPayloads.StationCommand.BREW_POTION),
                        restock,
                        collect,
                        recallAll
                    );
                }
                if (probe.isDamaged() || probe.isEnchanted()) {
                    return List.of(
                        quickCmd("§b✦", PhoneSyncPayloads.StationCommand.ANVIL_REPAIR),
                        quickCmd("§e✦", PhoneSyncPayloads.StationCommand.GRIND_DISENCHANT),
                        restock,
                        recallAll
                    );
                }
                if (path.contains("seeds") || path.contains("sapling") || path.equals("carrot") || path.equals("potato")) {
                    return List.of(
                        quickCmd("§a✦", PhoneSyncPayloads.StationCommand.FARM_SETUP),
                        quickCmd("§e✦", PhoneSyncPayloads.StationCommand.COMPOST),
                        restock,
                        recallAll
                    );
                }
                if (path.contains("raw_") || path.contains("_ore") || path.startsWith("beef") || path.startsWith("porkchop")
                    || path.startsWith("mutton") || path.startsWith("chicken") || path.equals("sand") || path.equals("cobblestone")) {
                    return List.of(
                        quickCmd("§6✦", PhoneSyncPayloads.StationCommand.SMART_SMELT),
                        quickCmd("§b✦", PhoneSyncPayloads.StationCommand.WORKBENCH_CRAFT),
                        restock,
                        recallAll
                    );
                }
                if (path.contains("stairs") || path.contains("slab") || path.contains("wall") || path.contains("chiseled")) {
                    return List.of(
                        quickCmd("§b✦", PhoneSyncPayloads.StationCommand.STONECUT),
                        quickCmd("§e✦", PhoneSyncPayloads.StationCommand.WORKBENCH_CRAFT),
                        restock,
                        recallAll
                    );
                }
            }
            return List.of(
                quickCmd("§e✦", PhoneSyncPayloads.StationCommand.WORKBENCH_CRAFT),
                quickCmd("§6✦", PhoneSyncPayloads.StationCommand.FACTORY_PRODUCE),
                quickCmd("§b✦", PhoneSyncPayloads.StationCommand.BACKPACK_RESTOCK),
                recallAll
            );
        }
        if (hasSel) {
            return List.of(
                quickCmd("§b✦", PhoneSyncPayloads.StationCommand.TERRAFORM_CLEAR),
                quickCmd("§6✦", PhoneSyncPayloads.StationCommand.CHUNK_MINING),
                new QuickStationAction(
                    Component.translatable("gui.biocomputer_maid_bridge.phone.quick_add_workspace"),
                    Component.translatable("gui.biocomputer_maid_bridge.phone.quick_add_workspace_tip"),
                    null,
                    true
                ),
                quickCmd("§e✦", PhoneSyncPayloads.StationCommand.LIGHT_AREA)
            );
        }
        if (hasWarp) {
            return List.of(
                quickCmd("§d⚔", PhoneSyncPayloads.StationCommand.COMBAT_SUPPORT),
                quickCmd("", PhoneSyncPayloads.StationCommand.LUMBERJACK),
                collect,
                recallAll
            );
        }
        return List.of(
            quickCmd("", PhoneSyncPayloads.StationCommand.FARM),
            quickCmd("", PhoneSyncPayloads.StationCommand.LUMBERJACK),
            collect,
            recallAll
        );
    }

    private List<PhoneSyncPayloads.StationCommand> getDrawerCommands(StationDrawerTab tab) {
        return switch (tab) {
            case ENGINEERING -> ModCompat.isCreateLoaded()
                ? List.of(
                    PhoneSyncPayloads.StationCommand.BUILD_SCHEMATIC,
                    PhoneSyncPayloads.StationCommand.TERRAFORM_CLEAR,
                    PhoneSyncPayloads.StationCommand.TERRAFORM_FILL,
                    PhoneSyncPayloads.StationCommand.LUMBERJACK,
                    PhoneSyncPayloads.StationCommand.CHUNK_MINING,
                    PhoneSyncPayloads.StationCommand.LIGHT_AREA,
                    PhoneSyncPayloads.StationCommand.FARM_SETUP
                )
                : List.of(
                    PhoneSyncPayloads.StationCommand.TERRAFORM_CLEAR,
                    PhoneSyncPayloads.StationCommand.TERRAFORM_FILL,
                    PhoneSyncPayloads.StationCommand.LUMBERJACK,
                    PhoneSyncPayloads.StationCommand.CHUNK_MINING,
                    PhoneSyncPayloads.StationCommand.LIGHT_AREA,
                    PhoneSyncPayloads.StationCommand.FARM_SETUP
                );
            case CRAFTING -> List.of(
                PhoneSyncPayloads.StationCommand.WORKBENCH_CRAFT,
                PhoneSyncPayloads.StationCommand.FACTORY_PRODUCE,
                PhoneSyncPayloads.StationCommand.SMART_SMELT,
                PhoneSyncPayloads.StationCommand.STONECUT,
                PhoneSyncPayloads.StationCommand.BREW_POTION,
                PhoneSyncPayloads.StationCommand.GRIND_DISENCHANT,
                PhoneSyncPayloads.StationCommand.ANVIL_REPAIR,
                PhoneSyncPayloads.StationCommand.COMPOST,
                PhoneSyncPayloads.StationCommand.FARM,
                PhoneSyncPayloads.StationCommand.RESTAURANT_CHEF,
                PhoneSyncPayloads.StationCommand.RESTAURANT_WAITER
            );
            case LOGISTICS -> List.of(
                PhoneSyncPayloads.StationCommand.BACKPACK_RESTOCK,
                PhoneSyncPayloads.StationCommand.BACKPACK_COLLECT,
                PhoneSyncPayloads.StationCommand.DEPOSIT,
                PhoneSyncPayloads.StationCommand.LOOT_SWEEP,
                PhoneSyncPayloads.StationCommand.CHEST_RELOCATE,
                PhoneSyncPayloads.StationCommand.MOVE_TO
            );
            case TACTICS -> List.of(
                PhoneSyncPayloads.StationCommand.COMBAT_SUPPORT,
                PhoneSyncPayloads.StationCommand.ATTACK,
                PhoneSyncPayloads.StationCommand.RANGED_ATTACK,
                PhoneSyncPayloads.StationCommand.DANMAKU_ATTACK,
                PhoneSyncPayloads.StationCommand.EXTINGUISHING,
                PhoneSyncPayloads.StationCommand.RECALL_ALL
            );
            default -> List.of();
        };
    }

    private int getStationDrawerHeight() {
        if (this.activeStationDrawer == StationDrawerTab.NONE) return 0;
        if (this.activeStationDrawer == StationDrawerTab.WORKSPACE) return DRAWER_BAR_H;
        int baseH = getDrawerCommands(this.activeStationDrawer).size() > 5 ? DRAWER_BAR_H_DOUBLE : DRAWER_BAR_H;
        if (this.activeStationDrawer == StationDrawerTab.LOGISTICS && !getSelectedStationBackpackLabels().isEmpty()) {
            return baseH + DRAWER_ROW_H;
        }
        return baseH;
    }

    private List<String> getSelectedStationBackpackLabels() {
        ProgravityPhoneItem.ContactEntry sel = getSelectedContact();
        if (sel == null || !sel.isStation()) return List.of();
        return PhoneClientHandlers.getContactView(sel.contactKey()).backpackLabels();
    }

    private String getActiveBackpackTargetTag(String stationKey, List<String> labels) {
        if (labels.isEmpty()) return "";
        if (labels.size() == 1) return labels.getFirst();
        String saved = LAST_SELECTED_BACKPACK_TAG.getOrDefault(stationKey, "");
        if (!saved.isEmpty() && !labels.contains(saved)) {
            saved = "";
            LAST_SELECTED_BACKPACK_TAG.put(stationKey, "");
        }
        return saved;
    }

    private void cycleBackpackTargetTag(String stationKey, List<String> labels) {
        if (labels.size() < 2) return;
        String cur = getActiveBackpackTargetTag(stationKey, labels);
        String next;
        if (cur.isEmpty()) {
            next = labels.getFirst();
        } else {
            int idx = labels.indexOf(cur);
            next = (idx >= 0 && idx + 1 < labels.size()) ? labels.get(idx + 1) : "";
        }
        LAST_SELECTED_BACKPACK_TAG.put(stationKey, next);
        rebuildControls();
    }

    /**
     * 渲染浮出式二级分类抽屉按钮条（支持 1~2 行自适应排布，不展开时完全零占用）。
     */
    private void rebuildStationDrawerRow(int dx, int dy, int dw) {
        int btnY = dy + 3;
        int btnH = 18;
        int gap = 3;

        if (this.activeStationDrawer == StationDrawerTab.WORKSPACE) {
            ProgravityPhoneItem.ContactEntry sel = getSelectedContact();
            int boxCount = sel != null ? PhoneClientHandlers.getContactView(sel.contactKey()).workspaceBoxes().size() : 0;
            int wAdd = 132;
            int wUndo = 104;
            int wClear = dw - wAdd - wUndo - gap * 2;

            Button addBtn = this.addRenderableWidget(Button.builder(
                fitButtonLabel(
                    Component.translatable(hasCompleteSel
                        ? "gui.biocomputer_maid_bridge.phone.ws_add_box"
                        : "gui.biocomputer_maid_bridge.phone.ws_need_sel"),
                    wAdd
                ),
                b -> sendWorkspaceAction(PhoneSyncPayloads.WorkspaceAction.ADD_SELECTION_BOX)
            ).bounds(dx, btnY, wAdd, btnH).build());
            addBtn.active = hasCompleteSel;

            Button undoBtn = this.addRenderableWidget(Button.builder(
                fitButtonLabel(Component.translatable("gui.biocomputer_maid_bridge.phone.ws_undo_box"), wUndo),
                b -> sendWorkspaceAction(PhoneSyncPayloads.WorkspaceAction.UNDO_LAST_BOX)
            ).bounds(dx + wAdd + gap, btnY, wUndo, btnH).build());
            undoBtn.active = boxCount > 0;

            Button clearBtn = this.addRenderableWidget(Button.builder(
                fitButtonLabel(Component.translatable("gui.biocomputer_maid_bridge.phone.ws_clear_all"), wClear),
                b -> sendWorkspaceAction(PhoneSyncPayloads.WorkspaceAction.CLEAR_ALL_BOXES)
            ).bounds(dx + wAdd + wUndo + gap * 2, btnY, wClear, btnH).build());
            clearBtn.active = boxCount > 0;
            return;
        }

        List<PhoneSyncPayloads.StationCommand> cmds = getDrawerCommands(this.activeStationDrawer);
        if (cmds.isEmpty()) return;

        ProgravityPhoneItem.ContactEntry sel = getSelectedContact();
        PhoneClientHandlers.ContactRuntimeView view = sel != null ? PhoneClientHandlers.getContactView(sel.contactKey()) : null;
        int activeSupport = view != null ? view.combatSupportActiveCount() : 0;

        // 后勤抽屉「目标隙间」选择器（只要休息站绑了 ≥1 个精妙背包隙间即常驻显示，支持多背包按隙间标签精准切换）
        int rowStartY = btnY;
        if (this.activeStationDrawer == StationDrawerTab.LOGISTICS && sel != null && view != null && !view.backpackLabels().isEmpty()) {
            List<String> bpLabels = view.backpackLabels();
            String activeTag = getActiveBackpackTargetTag(sel.contactKey(), bpLabels);
            Component targetText = activeTag.isEmpty()
                ? Component.translatable("gui.biocomputer_maid_bridge.bp_target_all")
                : Component.translatable("gui.biocomputer_maid_bridge.bp_target_one", BackpackCourierBinding.displayLabelComponent(activeTag));
            Button bpBtn = this.addRenderableWidget(Button.builder(
                Component.literal(bpLabels.size() >= 2 ? "§e⇄ " : "§b✦ ").append(targetText),
                b -> cycleBackpackTargetTag(sel.contactKey(), bpLabels)
            ).bounds(dx, rowStartY, dw, btnH).build());
            bpBtn.active = bpLabels.size() >= 2;
            rowStartY += DRAWER_ROW_H;
        }

        int n = cmds.size();
        int rows = n > 5 ? 2 : 1;
        int firstRowCount = rows == 2 ? (n + 1) / 2 : n;
        for (int r = 0; r < rows; r++) {
            int start = r == 0 ? 0 : firstRowCount;
            int end = r == 0 ? firstRowCount : n;
            int rowCnt = end - start;
            if (rowCnt <= 0) continue;
            int ry = rowStartY + r * DRAWER_ROW_H;
            int eachW = (dw - gap * (rowCnt - 1)) / rowCnt;
            for (int i = 0; i < rowCnt; i++) {
                PhoneSyncPayloads.StationCommand cmd = cmds.get(start + i);
                int w = (i == rowCnt - 1) ? (dw - i * (eachW + gap)) : eachW;
                Component rawLabel;
                Component tipComp = cmdFullName(cmd);
                if (cmd == PhoneSyncPayloads.StationCommand.COMBAT_SUPPORT) {
                    rawLabel = activeSupport > 0
                        ? Component.translatable("gui.biocomputer_maid_bridge.phone.drawer_recall_support", activeSupport)
                        : Component.literal("§d⚔").append(cmdShortName(cmd));
                    if (activeSupport > 0) {
                        tipComp = Component.translatable("gui.biocomputer_maid_bridge.phone.quick_recall_support_tip", activeSupport);
                    }
                } else {
                    rawLabel = cmdShortName(cmd);
                }
                this.addRenderableWidget(Button.builder(fitButtonLabel(rawLabel, w), b -> {
                    sendStationCommand(cmd);
                    this.activeStationDrawer = StationDrawerTab.NONE;
                    rebuildControls();
                }).bounds(dx + i * (eachW + gap), ry, w, btnH)
                    .tooltip(Tooltip.create(tipComp))
                    .build());
            }
        }
    }

    private void sendStationCommand(PhoneSyncPayloads.StationCommand command) {
        ProgravityPhoneItem.ContactEntry c = getSelectedContact();
        if (c == null || !c.isStation() || isSelectedContactUnavailable()) return;

        int schSlot = command == PhoneSyncPayloads.StationCommand.BUILD_SCHEMATIC ? resolveLiveSchematicSlot() : -1;
        String itemId = "";
        int itemCount = 0;
        CompoundTag itemStackTag = new CompoundTag();
        CompoundTag extraItemListTag = new CompoundTag();
        String listSummary = "";

        if (command.usesItemAttachment()) {
            HolderLookup.Provider reg = Minecraft.getInstance().level != null ? Minecraft.getInstance().level.registryAccess() : null;
            List<CartItemRow> merged = buildMergedOrderEntries();

            if (command.prefersSingleAttachedItem() && !attachedItem.isEmpty()) {
                ResourceLocation key = BuiltInRegistries.ITEM.getKey(attachedItem.getItem());
                if (key != null) {
                    itemId = key.toString();
                    itemCount = DEFAULT_ADD_COUNT;
                    if (reg != null) {
                        var saved = attachedItem.copyWithCount(1).saveOptional(reg);
                        if (saved instanceof CompoundTag ct) itemStackTag = ct;
                    }
                    listSummary = attachedItem.getHoverName().getString() + " ×" + itemCount;
                }
            } else if (hasAnyCartEntries() && !merged.isEmpty() && reg != null) {
                ListTag arr = new ListTag();
                int totalPieces = 0;
                for (CartItemRow row : merged) {
                    var saved = row.stack.copyWithCount(1).saveOptional(reg);
                    if (saved instanceof CompoundTag ct && !ct.isEmpty()) {
                        CompoundTag entry = new CompoundTag();
                        entry.put("Stack", ct);
                        entry.putInt("Count", row.count);
                        arr.add(entry);
                        totalPieces += row.count;
                    }
                }
                extraItemListTag.put("Items", arr);
                CartItemRow first = merged.getFirst();
                ResourceLocation key = BuiltInRegistries.ITEM.getKey(first.stack.getItem());
                if (key != null) itemId = key.toString();
                itemCount = totalPieces;
                var firstSaved = first.stack.copyWithCount(1).saveOptional(reg);
                if (firstSaved instanceof CompoundTag ct) itemStackTag = ct;
                listSummary = buildCartBubbleSummary(merged.size(), totalPieces);
            } else if (!attachedItem.isEmpty()) {
                ResourceLocation key = BuiltInRegistries.ITEM.getKey(attachedItem.getItem());
                if (key != null) {
                    itemId = key.toString();
                    itemCount = DEFAULT_ADD_COUNT;
                    if (reg != null) {
                        var saved = attachedItem.copyWithCount(1).saveOptional(reg);
                        if (saved instanceof CompoundTag ct) itemStackTag = ct;
                    }
                    listSummary = attachedItem.getHoverName().getString() + " ×" + itemCount;
                }
            }
        }

        String targetIoTag = "";
        if (command == PhoneSyncPayloads.StationCommand.BACKPACK_RESTOCK
            || command == PhoneSyncPayloads.StationCommand.BACKPACK_COLLECT) {
            targetIoTag = PhoneSyncPayloads.truncateForPacket(
                getActiveBackpackTargetTag(c.contactKey(), getSelectedStationBackpackLabels()), 64
            );
        }

        if (!PhoneSyncPayloads.isNbtWithinByteLimit(itemStackTag, PhoneSyncPayloads.MAX_SINGLE_STACK_NBT_BYTES)
            || !PhoneSyncPayloads.isNbtWithinByteLimit(extraItemListTag, PhoneSyncPayloads.MAX_ITEM_LIST_NBT_BYTES)) {
            notifyClientNbtTooLarge(tr("gui.biocomputer_maid_bridge.phone.err_item_nbt_too_large"));
            return;
        }

        PacketDistributor.sendToServer(new PhoneSyncPayloads.StationDirectCommandPayload(
            c.contactKey(),
            command,
            targetIoTag,
            attachUseSelection,
            schSlot,
            itemId,
            itemCount,
            itemStackTag,
            extraItemListTag,
            listSummary
        ));
        scrollToBottom();
    }

    private void sendWorkspaceAction(PhoneSyncPayloads.WorkspaceAction action) {
        ProgravityPhoneItem.ContactEntry c = getSelectedContact();
        if (c == null || !c.isStation() || isSelectedContactUnavailable()) return;
        PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneWorkspaceActionPayload(c.contactKey(), action));
        scrollToBottom();
    }

    private void rebuildDeleteConfirmPanel(int x, int y) {
        int px = x + RIGHT_AREA_X + 28;
        int pw = RIGHT_AREA_W - 56;
        int btnY = y + RIGHT_AREA_Y + 112;
        int halfW = (pw - 12) / 2;

        this.addRenderableWidget(Button.builder(
            Component.literal("§c").append(Component.translatable("gui.biocomputer_maid_bridge.delete_confirm_ok")),
            b -> {
                int delIdx = this.pendingDeleteContactIdx;
                this.pendingDeleteContactIdx = -1;
                if (delIdx >= 0 && delIdx < contacts.size()) {
                    PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneContactActionPayload(
                        PhoneSyncPayloads.ContactAction.REMOVE_CONTACT, delIdx, ""
                    ));
                }
                rebuildControls();
            }
        ).bounds(px, btnY, halfW, 20).build());

        this.addRenderableWidget(Button.builder(
            Component.translatable("gui.biocomputer_maid_bridge.delete_confirm_cancel"),
            b -> {
                this.pendingDeleteContactIdx = -1;
                rebuildControls();
            }
        ).bounds(px + halfW + 12, btnY, pw - halfW - 12, 20).build());
    }

    private void rebuildAiHelpPanel(int x, int y) {
        int px = x + RIGHT_AREA_X + 10;
        int py = y + RIGHT_AREA_Y + 8;
        int pw = RIGHT_AREA_W - 20;

        this.addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.phone.back"), b -> {
            this.aiHelpOpen = false;
            rebuildControls();
        }).bounds(px + pw - 42, py, 42, 16).build());

        List<String> examples = new ArrayList<>();
        examples.add(tr("gui.biocomputer_maid_bridge.phone.ai_help_sample1"));
        examples.add(tr("gui.biocomputer_maid_bridge.phone.ai_help_sample2"));
        if (ModCompat.isBiotechLoaded()) {
            examples.add(tr("gui.biocomputer_maid_bridge.phone.ai_help_sample3"));
        }
        int rowY = py + 48;
        for (int i = 0; i < examples.size(); i++) {
            final String sample = examples.get(i);
            String full = (i + 1) + ". " + sample;
            String shortLabel = this.font.width(full) > pw - 14
                ? (this.font.plainSubstrByWidth(full, pw - 20) + "…")
                : full;
            this.addRenderableWidget(Button.builder(Component.literal("§b" + shortLabel), b -> {
                this.aiHelpOpen = false;
                this.aiMode = true;
                persistentAiMode = true;
                this.aiPromptDraft = sample;
                this.aiComposerOpen = true;
                rebuildControls();
            }).bounds(px, rowY + i * 42, pw, 22)
                .tooltip(Tooltip.create(Component.literal(sample)))
                .build());
        }
    }

    // ==================== Phase 4：双模式 AI 助手控件与设置面板 ====================

    private void rebuildAiChatBar(int x, int y, int bx, int bw, boolean enabled) {
        ProgravityPhoneItem.ContactEntry sel = getSelectedContact();
        String key = sel != null ? sel.contactKey() : "";
        AiAssistantClient.AiDraft draft = sel != null ? AiAssistantClient.getDraft(key) : null;

        // 聊天区底部浮出式 AI 确认操作栏（有校验通过的草案时显示）
        if (enabled && draft != null && draft.readyToApply()) {
            int barX = x + CHAT_X + 6;
            int barY = y + CHAT_Y + CHAT_H - DRAWER_BAR_H - 2 + 3;
            int barW = CHAT_W - 12;
            int gap = 3;
            if (draft.isStation()) {
                int wCancel = 44;
                int wRevise = 56;
                int execW = barW - wRevise - wCancel - gap * 2;
                int stepCount = draft.stationActions().size();
                Component execLabel = (stepCount > 1 && draft.serialExecution())
                    ? Component.translatable("gui.biocomputer_maid_bridge.phone.ai_exec_serial", stepCount)
                    : Component.translatable("gui.biocomputer_maid_bridge.phone.ai_exec_plan");
                this.addRenderableWidget(Button.builder(fitButtonLabel(execLabel, execW), b -> {
                    executeAiStationDraft(draft);
                    AiAssistantClient.clearDraft(key);
                    this.aiRevisionBase = null;
                    rebuildControls();
                }).bounds(barX, barY, execW, 18).build());
                this.addRenderableWidget(Button.builder(fitButtonLabel(Component.translatable("gui.biocomputer_maid_bridge.phone.ai_revise_plan"), wRevise), b -> {
                    this.aiRevisionBase = draft;
                    this.aiPromptDraft = "";
                    this.aiComposerOpen = true;
                    this.aiSettingsOpen = false;
                    this.clipboardOpen = false;
                    this.recallPopupLocalIdx = -1;
                    rebuildControls();
                    if (this.aiPromptBox != null) {
                        this.setFocused(this.aiPromptBox);
                        this.aiPromptBox.setFocused(true);
                    }
                }).bounds(barX + execW + gap, barY, wRevise, 18).build());
                this.addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.cancel_task"), b -> {
                    AiAssistantClient.clearDraft(key);
                    this.aiRevisionBase = null;
                    rebuildControls();
                }).bounds(barX + execW + gap + wRevise + gap, barY, wCancel, 18).build());
            } else {
                boolean hasBk = AiAssistantClient.hasBackup(key);
                int wClose = 18;
                int wRevise = 42;
                int wRollback = hasBk ? 48 : 0;
                int fixed = wClose + wRevise + (hasBk ? (wRollback + gap) : 0) + gap * 4;
                int remain = Math.max(90, barW - fixed);
                int wRun = (int) (remain * 0.40);
                int wSave = (int) (remain * 0.30);
                int wPreset = remain - wRun - wSave;
                int cx = barX;

                this.addRenderableWidget(Button.builder(fitButtonLabel(Component.translatable("gui.biocomputer_maid_bridge.phone.ai_write_run"), wRun), b -> {
                    submitAiProgramApply(key, PhoneSyncPayloads.AiApplyMode.SAVE_AND_RUN, draft, false);
                }).bounds(cx, barY, wRun, 18)
                    .tooltip(Tooltip.create(Component.translatable("gui.biocomputer_maid_bridge.phone.ai_write_run_tip")))
                    .build());
                cx += wRun + gap;

                this.addRenderableWidget(Button.builder(fitButtonLabel(Component.translatable("gui.biocomputer_maid_bridge.phone.ai_write_only"), wSave), b -> {
                    submitAiProgramApply(key, PhoneSyncPayloads.AiApplyMode.SAVE_ONLY, draft, false);
                }).bounds(cx, barY, wSave, 18)
                    .tooltip(Tooltip.create(Component.translatable("gui.biocomputer_maid_bridge.phone.ai_write_only_tip")))
                    .build());
                cx += wSave + gap;

                this.addRenderableWidget(Button.builder(fitButtonLabel(Component.translatable("gui.biocomputer_maid_bridge.phone.ai_save_preset"), wPreset), b -> {
                    submitAiProgramApply(key, PhoneSyncPayloads.AiApplyMode.SAVE_AS_PRESET, draft, true);
                }).bounds(cx, barY, wPreset, 18)
                    .tooltip(Tooltip.create(Component.translatable("gui.biocomputer_maid_bridge.phone.ai_save_preset_tip")))
                    .build());
                cx += wPreset + gap;

                this.addRenderableWidget(Button.builder(fitButtonLabel(Component.translatable("gui.biocomputer_maid_bridge.phone.ai_revise_short"), wRevise), b -> {
                    this.aiRevisionBase = draft;
                    this.aiPromptDraft = "";
                    this.aiComposerOpen = true;
                    this.aiSettingsOpen = false;
                    this.clipboardOpen = false;
                    this.recallPopupLocalIdx = -1;
                    rebuildControls();
                    if (this.aiPromptBox != null) {
                        this.setFocused(this.aiPromptBox);
                        this.aiPromptBox.setFocused(true);
                    }
                }).bounds(cx, barY, wRevise, 18)
                    .tooltip(Tooltip.create(Component.translatable("gui.biocomputer_maid_bridge.phone.ai_revise_plan")))
                    .build());
                cx += wRevise + gap;

                if (hasBk) {
                    this.addRenderableWidget(Button.builder(fitButtonLabel(Component.translatable("gui.biocomputer_maid_bridge.phone.ai_rollback_short"), wRollback), b -> {
                        PacketDistributor.sendToServer(new PhoneSyncPayloads.AiApplyProgramPayload(
                            key, PhoneSyncPayloads.AiApplyMode.ROLLBACK, "", "", ""
                        ));
                    }).bounds(cx, barY, wRollback, 18)
                        .tooltip(Tooltip.create(Component.translatable("gui.biocomputer_maid_bridge.phone.ai_rollback_old")))
                        .build());
                    cx += wRollback + gap;
                }

                this.addRenderableWidget(Button.builder(Component.literal("×"), b -> {
                    AiAssistantClient.clearDraft(key);
                    this.aiRevisionBase = null;
                    rebuildControls();
                }).bounds(cx, barY, wClose, 18).build());
            }
        }

        // 发射台第 1 行：AI 状态条 + 可选「回滚旧程序」快捷按钮
        if (enabled && sel != null && !sel.isStation() && AiAssistantClient.hasBackup(key) && (draft == null || !draft.readyToApply())) {
            this.addRenderableWidget(Button.builder(fitButtonLabel(Component.translatable("gui.biocomputer_maid_bridge.phone.ai_rollback_old"), 78), b -> {
                PacketDistributor.sendToServer(new PhoneSyncPayloads.AiApplyProgramPayload(
                    key, PhoneSyncPayloads.AiApplyMode.ROLLBACK, "", "", ""
                ));
            }).bounds(bx + bw - 78, y + BAR_Y + 5, 78, 17).build());
        }

        // 发射台第 2 行：[点击编写 AI 提示词（展开大编辑页）] + 可选 [发送AI] + [位置附件]
        int posBtnW = 86;
        boolean busy = AiAssistantClient.isBusy();
        boolean hasDraftText = this.aiPromptDraft != null && !this.aiPromptDraft.isBlank();
        int sendW = hasDraftText ? 48 : 0;
        int composeW = bw - posBtnW - (hasDraftText ? (sendW + 8) : 4);

        Component composeLabel;
        if (busy) {
            composeLabel = Component.translatable("gui.biocomputer_maid_bridge.phone.ai_thinking");
        } else if (hasDraftText) {
            String oneLine = this.aiPromptDraft.replace('\n', ' ').trim();
            String prefix = tr("gui.biocomputer_maid_bridge.phone.ai_edit_draft_prefix");
            String preview = this.font.plainSubstrByWidth(oneLine, Math.max(30, composeW - this.font.width(prefix) - 12));
            composeLabel = Component.literal(prefix + preview);
        } else {
            composeLabel = fitButtonLabel(
                Component.literal("§b✎ ").append(Component.translatable("gui.biocomputer_maid_bridge.ai_input_hint")),
                composeW
            );
        }

        Button openComposerBtn = this.addRenderableWidget(Button.builder(composeLabel, b -> {
            this.aiComposerOpen = true;
            this.aiSettingsOpen = false;
            this.clipboardOpen = false;
            rebuildControls();
            if (this.aiPromptBox != null) {
                this.setFocused(this.aiPromptBox);
                this.aiPromptBox.setFocused(true);
            }
        }).bounds(bx, y + BAR_Y + 28, composeW, 18)
            .tooltip(Tooltip.create(Component.translatable("gui.biocomputer_maid_bridge.ai_input_hint")))
            .build());
        openComposerBtn.active = enabled && !busy;

        if (hasDraftText) {
            Button sendAiBtn = this.addRenderableWidget(Button.builder(
                Component.translatable(busy
                    ? "gui.biocomputer_maid_bridge.phone.ai_sending_short"
                    : "gui.biocomputer_maid_bridge.phone.ai_send_short"),
                b -> sendAiPrompt(this.aiPromptDraft)
            ).bounds(bx + composeW + 4, y + BAR_Y + 28, sendW, 18).build());
            sendAiBtn.active = enabled && !busy;
        }

        Button posAttachBtn = this.addRenderableWidget(Button.builder(getPosAttachLabel(), b -> {
            this.attachUseSelection = !this.attachUseSelection;
            b.setMessage(getPosAttachLabel());
        }).bounds(bx + bw - posBtnW, y + BAR_Y + 28, posBtnW, 18).build());
        posAttachBtn.active = enabled;
    }

    /**
     * 弹出式多行 AI 提示词编辑页（覆盖右侧主区域，与「补给单/套组」纸页同等尺寸）。
     */
    private void rebuildAiComposerPanel(int x, int y, boolean enabled, boolean promptFocused) {
        int px = x + RIGHT_AREA_X + 10;
        int py = y + RIGHT_AREA_Y + 8;
        int pw = RIGHT_AREA_W - 20;

        this.addRenderableWidget(Button.builder(fitButtonLabel(Component.translatable("gui.biocomputer_maid_bridge.phone.back_to_chat"), 56), b -> {
            if (this.aiPromptBox != null) {
                this.aiPromptDraft = this.aiPromptBox.getValue();
            }
            this.aiComposerOpen = false;
            this.aiRevisionBase = null;
            rebuildControls();
        }).bounds(px + pw - 56, py, 56, 16).build());

        // 大面积原版多行文本框（兼顾 EditBox 接口）
        Component hintText = this.aiRevisionBase != null
            ? Component.translatable("gui.biocomputer_maid_bridge.phone.ai_revision_hint")
            : Component.translatable("gui.biocomputer_maid_bridge.ai_composer_hint");
        this.aiPromptBox = new MultilinePromptBox(
            this.font,
            px,
            py + 24,
            pw,
            150,
            hintText,
            Component.literal("AiPrompt"),
            800
        );
        this.aiPromptBox.setValue(this.aiPromptDraft);
        this.aiPromptBox.setResponder(v -> {
            this.aiPromptDraft = v == null ? "" : v;
            refreshAiComposerSendState();
        });
        this.aiPromptBox.setEditable(enabled && !AiAssistantClient.isBusy());
        this.aiPromptBox.active = enabled;
        this.aiPromptBox.setFocused(enabled && (promptFocused || !AiAssistantClient.isBusy()));
        this.addRenderableWidget(this.aiPromptBox);
        if (this.aiPromptBox.isFocused()) {
            this.setFocused(this.aiPromptBox);
        }

        // 附件行右侧：快速切换「选区 / 脚下坐标」
        int posBtnW = 86;
        Button posAttachBtn = this.addRenderableWidget(Button.builder(getPosAttachLabel(), b -> {
            this.attachUseSelection = !this.attachUseSelection;
            rebuildControls();
        }).bounds(px + pw - posBtnW, py + 179, posBtnW, 18).build());
        posAttachBtn.active = enabled;

        // 底部主操作栏：[清空] + [✦ 发送给 AI]
        int bottomY = py + 202;
        int clearW = 54;
        this.aiComposerClearBtn = this.addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.phone.clear"), b -> {
            this.aiPromptDraft = "";
            if (this.aiPromptBox != null) {
                this.aiPromptBox.setValue("");
                this.setFocused(this.aiPromptBox);
                this.aiPromptBox.setFocused(true);
            }
            refreshAiComposerSendState();
        }).bounds(px, bottomY, clearW, 20).build());
        this.aiComposerClearBtn.active = enabled && !AiAssistantClient.isBusy();

        this.aiComposerSendBtn = this.addRenderableWidget(Button.builder(
            Component.translatable(AiAssistantClient.isBusy()
                ? "gui.biocomputer_maid_bridge.phone.ai_thinking_short"
                : (this.aiRevisionBase != null
                    ? "gui.biocomputer_maid_bridge.phone.ai_submit_revision"
                    : "gui.biocomputer_maid_bridge.phone.ai_send_btn")),
            b -> sendAiPrompt(this.aiPromptBox != null ? this.aiPromptBox.getValue() : this.aiPromptDraft)
        ).bounds(px + clearW + 6, bottomY, pw - clearW - 6, 20).build());
        refreshAiComposerSendState();
    }

    private boolean canSendAiComposerPrompt() {
        if (!this.aiComposerOpen || !this.aiMode || this.clipboardOpen) return false;
        if (getSelectedContact() == null || isSelectedContactUnavailable()) return false;
        if (AiAssistantClient.isBusy()) return false;
        String current = this.aiPromptBox != null ? this.aiPromptBox.getValue() : this.aiPromptDraft;
        return current != null && !current.isBlank();
    }

    private void refreshAiComposerSendState() {
        if (this.aiComposerSendBtn != null) {
            this.aiComposerSendBtn.active = canSendAiComposerPrompt();
        }
    }

    private void syncAiComposerRuntimeState() {
        if (!this.aiComposerOpen || !this.aiMode || this.aiSettingsOpen || this.clipboardOpen) return;
        boolean nowBusy = AiAssistantClient.isBusy();
        boolean canOperate = getSelectedContact() != null && !isSelectedContactUnavailable();
        if (nowBusy != this.lastRenderedAiBusy) {
            this.lastRenderedAiBusy = nowBusy;
            if (this.aiPromptBox != null) {
                this.aiPromptBox.setEditable(canOperate && !nowBusy);
            }
            if (this.aiComposerClearBtn != null) {
                this.aiComposerClearBtn.active = canOperate && !nowBusy;
            }
            if (this.aiComposerSendBtn != null) {
                this.aiComposerSendBtn.setMessage(Component.translatable(nowBusy
                    ? "gui.biocomputer_maid_bridge.phone.ai_thinking_short"
                    : (this.aiRevisionBase != null
                        ? "gui.biocomputer_maid_bridge.phone.ai_submit_revision"
                        : "gui.biocomputer_maid_bridge.phone.ai_send_btn")));
            }
        }
        refreshAiComposerSendState();
    }

    private void rebuildAiSettingsPanel(
        int x, int y,
        String prevUrl, boolean urlFocused,
        String prevModel, boolean modelFocused,
        String prevKey, boolean keyFocused
    ) {
        int px = x + RIGHT_AREA_X + 10;
        int py = y + RIGHT_AREA_Y + 8;
        int pw = RIGHT_AREA_W - 20;

        this.addRenderableWidget(Button.builder(Component.translatable("gui.biocomputer_maid_bridge.phone.back"), b -> {
            this.aiSettingsOpen = false;
            this.aiKeyRevealed = false;
            rebuildControls();
        }).bounds(px + pw - 40, py, 40, 16).build());

        int fieldX = px + 60;
        int fieldW = pw - 60;

        // 1. Base URL
        this.aiBaseUrlInput = new EditBox(this.font, fieldX, py + 26, fieldW, 18, Component.literal("BaseURL"));
        this.aiBaseUrlInput.setMaxLength(180);
        this.aiBaseUrlInput.setValue(!prevUrl.isEmpty() || urlFocused ? prevUrl : AiClientConfig.getBaseUrl());
        this.aiBaseUrlInput.setFocused(urlFocused);
        this.addRenderableWidget(this.aiBaseUrlInput);

        // 2. Model
        this.aiModelInput = new EditBox(this.font, fieldX, py + 52, fieldW, 18, Component.literal("Model"));
        this.aiModelInput.setMaxLength(96);
        this.aiModelInput.setValue(!prevModel.isEmpty() || modelFocused ? prevModel : AiClientConfig.getModel());
        this.aiModelInput.setFocused(modelFocused);
        this.addRenderableWidget(this.aiModelInput);

        // 3. API Key（未点显示时绝不将已存明文填入 EditBox，彻底防止无障碍/控件树读取；留空保存自动保留原密钥）
        int keyW = fieldW - 44;
        this.aiApiKeyInput = new EditBox(this.font, fieldX, py + 78, keyW, 18, Component.literal("ApiKey"));
        this.aiApiKeyInput.setMaxLength(160);
        if (this.aiKeyRevealed) {
            this.aiApiKeyInput.setValue(!prevKey.isEmpty() || keyFocused ? prevKey : AiClientConfig.getApiKey());
        } else {
            this.aiApiKeyInput.setValue(keyFocused ? prevKey : "");
            boolean hasExisting = !AiClientConfig.getApiKey().isEmpty();
            this.aiApiKeyInput.setHint(hasExisting
                ? Component.translatable("gui.biocomputer_maid_bridge.phone.ai_key_saved_hint", AiClientConfig.maskedApiKey())
                : Component.translatable("gui.biocomputer_maid_bridge.phone.ai_key_input_hint"));
            this.aiApiKeyInput.setFormatter((s, idx) -> FormattedCharSequence.forward("*".repeat(s.length()), Style.EMPTY));
        }
        this.aiApiKeyInput.setFocused(keyFocused);
        this.addRenderableWidget(this.aiApiKeyInput);

        this.addRenderableWidget(Button.builder(
            Component.translatable(this.aiKeyRevealed
                ? "gui.biocomputer_maid_bridge.phone.ai_key_hide"
                : "gui.biocomputer_maid_bridge.phone.ai_key_show"),
            b -> {
                this.aiKeyRevealed = !this.aiKeyRevealed;
                rebuildControls();
            }
        ).bounds(fieldX + keyW + 4, py + 78, 40, 18).build());

        // 4. 超时与自修复轮数切换
        int row4Y = py + 108;
        int halfW = (pw - 6) / 2;
        this.addRenderableWidget(Button.builder(
            Component.translatable("gui.biocomputer_maid_bridge.phone.ai_timeout_btn", aiDraftTimeout),
            b -> {
                int[] opts = { 15, 30, 45, 60, 90 };
                int next = opts[0];
                for (int i = 0; i < opts.length; i++) {
                    if (opts[i] == aiDraftTimeout) {
                        next = opts[(i + 1) % opts.length];
                        break;
                    }
                }
                aiDraftTimeout = next;
                rebuildControls();
            }
        ).bounds(px, row4Y, halfW, 18).build());

        this.addRenderableWidget(Button.builder(
            Component.translatable("gui.biocomputer_maid_bridge.phone.ai_repairs_btn", aiDraftRepairs),
            b -> {
                aiDraftRepairs = (aiDraftRepairs + 1) % 4;
                rebuildControls();
            }
        ).bounds(px + halfW + 6, row4Y, pw - halfW - 6, 18).build());

        // 5. 测试连通 + 保存设置（未展开明文且输入框留空时自动沿用已保存密钥）
        int row5Y = py + 134;
        this.addRenderableWidget(Button.builder(
            Component.translatable("gui.biocomputer_maid_bridge.phone.ai_test_btn"),
            b -> {
                String effectiveKey = (!this.aiKeyRevealed && aiApiKeyInput.getValue().isBlank())
                    ? AiClientConfig.getApiKey()
                    : aiApiKeyInput.getValue();
                AiAssistantClient.testConnection(
                    aiBaseUrlInput.getValue(),
                    effectiveKey,
                    aiModelInput.getValue(),
                    aiDraftTimeout
                );
            }
        ).bounds(px, row5Y, halfW, 20).build());

        this.addRenderableWidget(Button.builder(
            Component.translatable("gui.biocomputer_maid_bridge.phone.ai_save_btn"),
            b -> {
                String effectiveKey = (!this.aiKeyRevealed && aiApiKeyInput.getValue().isBlank())
                    ? AiClientConfig.getApiKey()
                    : aiApiKeyInput.getValue();
                AiClientConfig.saveSettings(
                    aiBaseUrlInput.getValue(),
                    effectiveKey,
                    aiModelInput.getValue(),
                    aiDraftTimeout,
                    aiDraftRepairs
                );
                this.aiSettingsFeedback = tr("gui.biocomputer_maid_bridge.phone.ai_settings_saved");
            }
        ).bounds(px + halfW + 6, row5Y, pw - halfW - 6, 20).build());
    }

    private void sendAiPrompt(String rawPrompt) {
        ProgravityPhoneItem.ContactEntry c = getSelectedContact();
        if (c == null || isSelectedContactUnavailable()) return;
        String prompt = rawPrompt == null ? "" : rawPrompt.trim();
        if (prompt.isBlank()) return;

        List<String> attachParts = new ArrayList<>();
        if (attachUseSelection && hasCompleteSel && selPosA != null && selPosB != null) {
            int sx = Math.abs(selPosB.getX() - selPosA.getX()) + 1;
            int sy = Math.abs(selPosB.getY() - selPosA.getY()) + 1;
            int sz = Math.abs(selPosB.getZ() - selPosA.getZ()) + 1;
            attachParts.add(tr("gui.biocomputer_maid_bridge.phone.ai_attach_sel", sx, sy, sz));
        }
        if (!attachedSchematic.isEmpty()) {
            attachParts.add(tr("gui.biocomputer_maid_bridge.phone.ai_attach_schematic", attachedSchematic.getHoverName().getString()));
        }
        if (!attachedItem.isEmpty()) {
            ResourceLocation id = BuiltInRegistries.ITEM.getKey(attachedItem.getItem());
            attachParts.add(tr("gui.biocomputer_maid_bridge.phone.ai_attach_item",
                attachedItem.getHoverName().getString() + (id != null ? "(" + id + ")" : "")));
        }
        if (this.aiRevisionBase != null && c.contactKey().equals(this.aiRevisionBase.contactKey())) {
            AiAssistantClient.submitRevisionPrompt(
                c.contactKey(), c.isStation(), this.aiRevisionBase, prompt, String.join(" · ", attachParts)
            );
        } else {
            AiAssistantClient.submitPrompt(c.contactKey(), c.isStation(), prompt, String.join(" · ", attachParts));
        }
        this.aiRevisionBase = null;
        this.recallPopupLocalIdx = -1;
        this.aiPromptDraft = "";
        this.aiComposerOpen = false;
        if (this.aiPromptBox != null) {
            this.aiPromptBox.setValue("");
        }
        if (this.wishInput != null) {
            this.wishInput.setValue("");
        }
        rebuildControls();
        scrollToBottom();
    }

    private void submitAiProgramApply(
        String key,
        PhoneSyncPayloads.AiApplyMode mode,
        AiAssistantClient.AiDraft draft,
        boolean includePresetDesc
    ) {
        String progJson = draft.programJson() == null ? "" : draft.programJson();
        if (progJson.length() > 65536
            || progJson.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65536) {
            AiAssistantClient.onApplyResult(
                key, false, Component.translatable("gui.biocomputer_maid_bridge.phone.err_program_too_large"),
                AiAssistantClient.hasBackup(key), false
            );
            return;
        }
        String safeName = PhoneSyncPayloads.truncateForPacket(draft.presetName(), 48);
        String safeDesc = includePresetDesc ? PhoneSyncPayloads.truncateForPacket(draft.summary(), 128) : "";
        PacketDistributor.sendToServer(new PhoneSyncPayloads.AiApplyProgramPayload(
            PhoneSyncPayloads.truncateForPacket(key, 128), mode, progJson, safeName, safeDesc
        ));
    }

    private void executeAiStationDraft(AiAssistantClient.AiDraft draft) {
        ProgravityPhoneItem.ContactEntry c = getSelectedContact();
        if (c == null || !c.isStation() || isSelectedContactUnavailable()) return;
        int schSlot = resolveLiveSchematicSlot();
        List<PhoneSyncPayloads.SerialStepSpec> steps = new ArrayList<>();
        for (AiAssistantClient.PlannedStationAction act : draft.stationActions()) {
            String itemId = act.itemId() == null ? "" : act.itemId().trim();
            int itemCount = act.itemCount();
            if (itemId.isBlank() && !attachedItem.isEmpty()) {
                ResourceLocation key = BuiltInRegistries.ITEM.getKey(attachedItem.getItem());
                if (key != null) {
                    itemId = key.toString();
                    itemCount = itemCount > 0 ? itemCount : DEFAULT_ADD_COUNT;
                }
            }
            steps.add(new PhoneSyncPayloads.SerialStepSpec(
                act.command(),
                PhoneSyncPayloads.truncateForPacket(act.ioTag(), 24),
                PhoneSyncPayloads.truncateForPacket(itemId, 128),
                itemCount,
                PhoneSyncPayloads.truncateForPacket(act.extraArg(), 64)
            ));
        }
        if (!steps.isEmpty()) {
            PacketDistributor.sendToServer(new PhoneSyncPayloads.StationSerialPlanPayload(
                PhoneSyncPayloads.truncateForPacket(c.contactKey(), 128),
                attachUseSelection,
                schSlot,
                draft.serialExecution(),
                steps
            ));
        }
        scrollToBottom();
    }

    private String getClipboardButtonLabel() {
        if (clipboardOpen) return tr("gui.biocomputer_maid_bridge.phone.back_to_chat");
        int totalKinds = buildMergedOrderEntries().size();
        if (totalKinds > 0) {
            return tr("gui.biocomputer_maid_bridge.phone.clip_btn_count", totalKinds);
        }
        return tr("gui.biocomputer_maid_bridge.phone.clip_btn_default");
    }

    private void rebuildQuickWishBar(int startX, int y, int totalW, boolean enabled) {
        if (selectedIdx < 0 || selectedIdx >= contacts.size()) return;
        String compKey = contacts.get(selectedIdx).computerKey();
        List<String> wishes = PhoneClientHandlers.getContactView(compKey).registeredWishes();
        if (wishes.isEmpty()) return;

        int perPage = 4;
        int maxPages = Math.max(1, (wishes.size() + perPage - 1) / perPage);
        if (wishPage >= maxPages) wishPage = 0;

        int usableW = maxPages > 1 ? totalW - 34 : totalW;
        int startIdx = wishPage * perPage;
        int count = Math.min(perPage, wishes.size() - startIdx);
        int gap = 4;
        int btnW = (usableW - gap * (count - 1)) / Math.max(1, count);

        for (int i = 0; i < count; i++) {
            String wishName = wishes.get(startIdx + i);
            String label = wishName.length() > 8 ? wishName.substring(0, 7) + "…" : wishName;
            Button wb = this.addRenderableWidget(Button.builder(Component.literal("✦ " + label), b -> sendWish(wishName))
                .bounds(startX + i * (btnW + gap), y, btnW, 18)
                .build());
            wb.active = enabled;
        }

        if (maxPages > 1) {
            Button prevBtn = this.addRenderableWidget(Button.builder(Component.literal("<"), b -> {
                wishPage = (wishPage - 1 + maxPages) % maxPages;
                rebuildControls();
            }).bounds(startX + usableW + 2, y, 14, 18).build());
            prevBtn.active = enabled;

            Button nextBtn = this.addRenderableWidget(Button.builder(Component.literal(">"), b -> {
                wishPage = (wishPage + 1) % maxPages;
                rebuildControls();
            }).bounds(startX + usableW + 18, y, 14, 18).build());
            nextBtn.active = enabled;
        }
    }

    private Component getPosAttachLabel() {
        if (attachUseSelection && hasCompleteSel && selPosA != null && selPosB != null) {
            int sx = Math.abs(selPosB.getX() - selPosA.getX()) + 1;
            int sy = Math.abs(selPosB.getY() - selPosA.getY()) + 1;
            int sz = Math.abs(selPosB.getZ() - selPosA.getZ()) + 1;
            return Component.literal("§b" + sx + "×" + sy + "×" + sz);
        }
        return Component.translatable("gui.biocomputer_maid_bridge.phone.pos_at_feet");
    }

    // ==================== 套组编辑 & 购物车组合逻辑 ====================

    @Nullable
    private SupplyKitData.SupplyKit findKitById(String kitId) {
        for (SupplyKitData.SupplyKit k : supplyKits) {
            if (k.id().equals(kitId)) return k;
        }
        return null;
    }

    private boolean hasAnyCartEntries() {
        return !PERSISTENT_CART_KITS.isEmpty() || !PERSISTENT_CART_ITEMS.isEmpty();
    }

    private void addKitCopyToCart(String kitId) {
        for (CartKitRow row : PERSISTENT_CART_KITS) {
            if (row.kitId.equals(kitId)) {
                row.copies = Math.min(16, row.copies + 1);
                return;
            }
        }
        PERSISTENT_CART_KITS.add(new CartKitRow(kitId, 1));
    }

    private static void addItemToList(List<CartItemRow> list, ItemStack stack, int addCount) {
        if (stack.isEmpty() || stack.getItem() instanceof ProgravityPhoneItem) return;
        for (CartItemRow row : list) {
            if (ItemStack.isSameItemSameComponents(row.stack, stack)) {
                row.count = Math.min(999, row.count + Math.max(1, addCount));
                return;
            }
        }
        if (list.size() < SupplyKitData.MAX_ITEMS_PER_KIT) {
            list.add(new CartItemRow(stack, Math.max(1, addCount)));
        }
    }

    private void startNewKitEdit() {
        this.editingKitMode = true;
        this.editingKitId = UUID.randomUUID().toString();
        this.editingKitItems.clear();
        this.rightListScroll = 0;
        rebuildControls();
        if (this.kitNameInput != null) {
            this.kitNameInput.setValue(tr("gui.biocomputer_maid_bridge.phone.default_custom_kit", supplyKits.size() + 1));
            this.kitNameInput.setFocused(true);
        }
    }

    private void startEditExistingKit(SupplyKitData.SupplyKit kit) {
        this.editingKitMode = true;
        this.editingKitId = kit.id();
        this.editingKitItems.clear();
        this.rightListScroll = 0;
        HolderLookup.Provider reg = Minecraft.getInstance().level != null ? Minecraft.getInstance().level.registryAccess() : null;
        if (reg != null) {
            for (SupplyKitData.KitItemEntry e : kit.items()) {
                ItemStack st = ItemStack.parseOptional(reg, e.stackTag());
                if (!st.isEmpty()) {
                    this.editingKitItems.add(new CartItemRow(st, e.count()));
                }
            }
        }
        rebuildControls();
        if (this.kitNameInput != null) {
            this.kitNameInput.setValue(SupplyKitData.displayNameString(kit));
        }
    }

    private void saveCartAsNewKit() {
        List<CartItemRow> merged = buildMergedCartOnlyEntries();
        if (merged.isEmpty()) return;
        this.editingKitMode = true;
        this.editingKitId = UUID.randomUUID().toString();
        this.editingKitItems.clear();
        for (int i = 0; i < merged.size() && i < SupplyKitData.MAX_ITEMS_PER_KIT; i++) {
            this.editingKitItems.add(new CartItemRow(merged.get(i).stack, merged.get(i).count));
        }
        this.rightListScroll = 0;
        rebuildControls();
        if (this.kitNameInput != null) {
            this.kitNameInput.setValue(tr("gui.biocomputer_maid_bridge.phone.default_combo_kit", supplyKits.size() + 1));
            this.kitNameInput.setFocused(true);
        }
    }

    private void commitEditingKit() {
        if (Minecraft.getInstance().level == null) return;
        String name = this.kitNameInput != null ? this.kitNameInput.getValue().trim() : "";
        if (name.isBlank()) name = tr("gui.biocomputer_maid_bridge.phone.unnamed_kit");
        SupplyKitData.SupplyKit existing = findKitById(editingKitId);
        if (existing != null && SupplyKitData.usesDefaultToken(existing)
            && name.equals(SupplyKitData.displayNameString(existing).trim())) {
            String canonicalToken = SupplyKitData.defaultTokenForId(existing.id());
            name = canonicalToken != null ? canonicalToken : existing.name();
        }
        HolderLookup.Provider reg = Minecraft.getInstance().level.registryAccess();
        List<SupplyKitData.KitItemEntry> entries = new ArrayList<>();
        for (CartItemRow row : editingKitItems) {
            var saved = row.stack.copyWithCount(1).saveOptional(reg);
            if (saved instanceof CompoundTag ct && !ct.isEmpty()) {
                entries.add(new SupplyKitData.KitItemEntry(ct, row.count));
            }
        }
        SupplyKitData.SupplyKit kit = new SupplyKitData.SupplyKit(editingKitId, name, entries);
        CompoundTag kitTag = kit.toTag();
        if (!PhoneSyncPayloads.isNbtWithinByteLimit(kitTag, PhoneSyncPayloads.MAX_KIT_TAG_NBT_BYTES)) {
            notifyClientNbtTooLarge(tr("gui.biocomputer_maid_bridge.phone.err_kit_nbt_too_large"));
            return;
        }
        PacketDistributor.sendToServer(new PhoneSyncPayloads.SupplyKitActionPayload(
            PhoneSyncPayloads.KitAction.SAVE_KIT, kit.id(), kitTag
        ));
        this.editingKitMode = false;
        this.rightListScroll = 0;
        rebuildControls();
    }

    /** 合并购物车中的全部套组 × 份数 + 购物车单件 */
    private List<CartItemRow> buildMergedCartOnlyEntries() {
        List<CartItemRow> merged = new ArrayList<>();
        HolderLookup.Provider reg = Minecraft.getInstance().level != null ? Minecraft.getInstance().level.registryAccess() : null;
        if (reg != null) {
            for (CartKitRow kr : PERSISTENT_CART_KITS) {
                SupplyKitData.SupplyKit kit = findKitById(kr.kitId);
                if (kit == null || kr.copies <= 0) continue;
                for (SupplyKitData.KitItemEntry e : kit.items()) {
                    ItemStack st = ItemStack.parseOptional(reg, e.stackTag());
                    if (!st.isEmpty()) {
                        addItemToList(merged, st, e.count() * kr.copies);
                    }
                }
            }
        }
        for (CartItemRow ir : PERSISTENT_CART_ITEMS) {
            addItemToList(merged, ir.stack, ir.count);
        }
        return merged;
    }

    /** 合并购物车 + 左下角单件槽（实现极简「套组 + 单件」零摩擦组合！） */
    private List<CartItemRow> buildMergedOrderEntries() {
        List<CartItemRow> merged = buildMergedCartOnlyEntries();
        if (!attachedItem.isEmpty()) {
            addItemToList(merged, attachedItem, DEFAULT_ADD_COUNT);
        }
        return merged;
    }

    private void sendWish(String rawName) {
        if (selectedIdx < 0 || selectedIdx >= contacts.size()) return;
        if (isSelectedComputerOffline()) return;
        String wishName = PhoneSyncPayloads.truncateForPacket(rawName == null ? "" : rawName.trim(), 64);
        if (wishName.isBlank()) return;

        String compKey = contacts.get(selectedIdx).computerKey();
        int schSlot = resolveLiveSchematicSlot();

        String itemId = "";
        int itemCount = 0;
        CompoundTag itemStackTag = new CompoundTag();
        CompoundTag extraItemListTag = new CompoundTag();
        String listSummary = "";

        HolderLookup.Provider reg = Minecraft.getInstance().level != null ? Minecraft.getInstance().level.registryAccess() : null;
        List<CartItemRow> merged = buildMergedOrderEntries();

        if (hasAnyCartEntries() && !merged.isEmpty() && reg != null) {
            // 多物品/套组组合模式：打包完整清单
            ListTag arr = new ListTag();
            int totalPieces = 0;
            for (CartItemRow row : merged) {
                var saved = row.stack.copyWithCount(1).saveOptional(reg);
                if (saved instanceof CompoundTag ct && !ct.isEmpty()) {
                    CompoundTag entry = new CompoundTag();
                    entry.put("Stack", ct);
                    entry.putInt("Count", row.count);
                    arr.add(entry);
                    totalPieces += row.count;
                }
            }
            extraItemListTag.put("Items", arr);
            // 同时填第一项兼容单物品传感积木
            CartItemRow first = merged.getFirst();
            ResourceLocation key = BuiltInRegistries.ITEM.getKey(first.stack.getItem());
            if (key != null) itemId = key.toString();
            itemCount = totalPieces;
            var firstSaved = first.stack.copyWithCount(1).saveOptional(reg);
            if (firstSaved instanceof CompoundTag ct) itemStackTag = ct;

            listSummary = buildCartBubbleSummary(merged.size(), totalPieces);
        } else if (!attachedItem.isEmpty()) {
            ResourceLocation key = BuiltInRegistries.ITEM.getKey(attachedItem.getItem());
            if (key != null) {
                itemId = key.toString();
                itemCount = DEFAULT_ADD_COUNT;
                if (reg != null) {
                    var saved = attachedItem.copyWithCount(1).saveOptional(reg);
                    if (saved instanceof CompoundTag ct) {
                        itemStackTag = ct;
                    }
                }
                listSummary = attachedItem.getHoverName().getString() + " ×" + itemCount;
            }
        }

        if (!PhoneSyncPayloads.isNbtWithinByteLimit(itemStackTag, PhoneSyncPayloads.MAX_SINGLE_STACK_NBT_BYTES)
            || !PhoneSyncPayloads.isNbtWithinByteLimit(extraItemListTag, PhoneSyncPayloads.MAX_ITEM_LIST_NBT_BYTES)) {
            notifyClientNbtTooLarge(tr("gui.biocomputer_maid_bridge.phone.err_item_nbt_too_large"));
            return;
        }

        PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneSendWishPayload(
            compKey,
            wishName,
            attachUseSelection,
            schSlot,
            itemId,
            itemCount,
            itemStackTag,
            extraItemListTag,
            listSummary
        ));
        if (this.wishInput != null) {
            this.wishInput.setValue("");
        }
        scrollToBottom();
    }

    private void notifyClientNbtTooLarge(String message) {
        if (Minecraft.getInstance().player != null) {
            Minecraft.getInstance().player.displayClientMessage(Component.literal("§c[Progravity OS] " + message), true);
            Minecraft.getInstance().player.playNotifySound(
                net.minecraft.sounds.SoundEvents.VILLAGER_NO,
                net.minecraft.sounds.SoundSource.PLAYERS, 0.7F, 1.0F
            );
        }
    }

    private String buildCartBubbleSummary(int kinds, int totalPieces) {
        List<String> tags = new ArrayList<>();
        for (CartKitRow kr : PERSISTENT_CART_KITS) {
            SupplyKitData.SupplyKit k = findKitById(kr.kitId);
            if (k != null) tags.add(SupplyKitData.displayNameString(k) + "×" + kr.copies);
        }
        if (!PERSISTENT_CART_ITEMS.isEmpty() || !attachedItem.isEmpty()) {
            int singleCount = PERSISTENT_CART_ITEMS.size() + (attachedItem.isEmpty() ? 0 : 1);
            tags.add(tr("gui.biocomputer_maid_bridge.phone.cart_single_kinds", singleCount));
        }
        String head = tags.isEmpty()
            ? tr("gui.biocomputer_maid_bridge.phone.cart_head_kinds", kinds)
            : String.join("+", tags);
        if (head.length() > 26) head = head.substring(0, 25) + "…";
        return tr("gui.biocomputer_maid_bridge.phone.cart_bubble_summary", head, totalPieces);
    }

    private int resolveLiveSchematicSlot() {
        if (attachedSchematic.isEmpty()) return -1;
        Player p = Minecraft.getInstance().player;
        if (p == null) return -1;
        Inventory inv = p.getInventory();
        if (attachedSchematicInvSlot >= 0 && attachedSchematicInvSlot < inv.getContainerSize()) {
            ItemStack st = inv.getItem(attachedSchematicInvSlot);
            if (!st.isEmpty() && ItemStack.isSameItemSameComponents(st, attachedSchematic)) {
                return attachedSchematicInvSlot;
            }
        }
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack st = inv.getItem(i);
            if (!st.isEmpty() && ItemStack.isSameItemSameComponents(st, attachedSchematic)) {
                attachedSchematicInvSlot = i;
                return i;
            }
        }
        return -1;
    }

    private static String displayName(@Nullable ProgravityPhoneItem.ContactEntry c, @Nullable PhoneClientHandlers.ContactRuntimeView v) {
        if (c == null) return "";
        if (c.isStation()) {
            String raw = (v != null && v.stationName() != null && !v.stationName().isBlank())
                ? v.stationName()
                : c.alias();
            return ProgravityPhoneItem.displayAliasString(ProgravityPhoneItem.ContactKind.STATION, raw);
        }
        return ProgravityPhoneItem.displayAliasString(ProgravityPhoneItem.ContactKind.BIOCOMPUTER, c.alias());
    }

    private String displayName(@Nullable ProgravityPhoneItem.ContactEntry c) {
        if (c == null) return "";
        return displayName(c, PhoneClientHandlers.getContactView(c.computerKey()));
    }

    public String getSelectedComputerKey() {
        if (selectedIdx >= 0 && selectedIdx < contacts.size()) {
            return contacts.get(selectedIdx).computerKey();
        }
        return "";
    }

    public void refreshFromCache() {
        loadPhoneState();
        boolean nowOffline = isSelectedComputerOffline();
        boolean offlineChanged = (nowOffline != this.lastSelectedOffline);
        // 输入框聚焦时不销毁重建控件，避免每 1 秒状态同步打断玩家打字；
        // 但若能工智人开机/关机状态发生切换，立即重建以实时锁定或解锁右侧区域（仅改名框不抢焦点）
        boolean aliasTyping = aliasInput != null && aliasInput.active && aliasInput.isFocused();
        boolean otherTyping = (wishInput != null && wishInput.isFocused())
            || (kitNameInput != null && kitNameInput.isFocused())
            || (aiPromptBox != null && aiPromptBox.isFocused())
            || (aiBaseUrlInput != null && aiBaseUrlInput.isFocused())
            || (aiModelInput != null && aiModelInput.isFocused())
            || (aiApiKeyInput != null && aiApiKeyInput.isFocused());
        if (offlineChanged ? !aliasTyping : (!aliasTyping && !otherTyping)) {
            rebuildControls();
        } else if (!aliasTyping && aliasInput != null && selectedIdx >= 0 && selectedIdx < contacts.size()) {
            boolean canRename = !isSelectedStation();
            aliasInput.setEditable(canRename);
            aliasInput.active = canRename;
            if (renameBtn != null) {
                renameBtn.active = canRename;
            }
            String resolved = displayName(contacts.get(selectedIdx));
            if (!resolved.equals(aliasInput.getValue())) {
                aliasInput.setValue(resolved);
                if (!canRename) {
                    aliasInput.moveCursorToStart(false);
                }
            }
        }
    }

    /**
     * AI 异步回调（提交请求 / 收到草案 / 写入回执 / 报错结束）专用刷新入口：
     * 只要当前在聊天视图且不在重命名联系人，立即无视输入框聚焦状态重建按钮树，彻底杜绝“只有蓝框没有三个确认按钮”的问题。
     */
    public void onAiStateChanged(boolean scrollBottom) {
        loadPhoneState();
        boolean aliasTyping = aliasInput != null && aliasInput.active && aliasInput.isFocused();
        if (!aliasTyping && !this.aiSettingsOpen && !this.clipboardOpen) {
            if (this.aiComposerOpen) {
                syncAiComposerRuntimeState();
            } else {
                rebuildControls();
            }
        }
        if (scrollBottom) {
            scrollToBottom();
        }
    }

    @Override
    protected void containerTick() {
        super.containerTick();
        // 双保险：检测 AI 忙碌态或草案就绪态是否在上一帧发生变动，自动刷新操作按钮
        if (this.aiMode && !this.aiSettingsOpen && !this.clipboardOpen) {
            if (this.aiComposerOpen) {
                syncAiComposerRuntimeState();
            } else {
                ProgravityPhoneItem.ContactEntry cur = getSelectedContact();
                String curKey = cur != null ? cur.contactKey() : "";
                AiAssistantClient.AiDraft curDraft = cur != null ? AiAssistantClient.getDraft(curKey) : null;
                boolean nowBusy = AiAssistantClient.isBusy();
                boolean nowDraftReady = curDraft != null && curDraft.readyToApply();
                boolean aliasTyping = aliasInput != null && aliasInput.active && aliasInput.isFocused();
                if (!aliasTyping && (nowBusy != this.lastRenderedAiBusy
                    || nowDraftReady != this.lastRenderedAiDraftReady
                    || !curKey.equals(this.lastRenderedAiDraftContact))) {
                    rebuildControls();
                }
            }
        }
        statusPollTicks++;
        if (statusPollTicks >= 20) {
            statusPollTicks = 0;
            PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneRequestSyncPayload(false));
        }
    }

    public void scrollToBottom() {
        this.chatScroll = Integer.MAX_VALUE;
    }

    // ==================== JEI 外部拖拽对接接口 ====================

    public boolean isClipboardOpen() {
        return this.clipboardOpen;
    }

    public Rect2i getItemGhostSlotArea() {
        return new Rect2i(this.leftPos + ITEM_SLOT_X, this.topPos + ITEM_SLOT_Y, 18, 18);
    }

    public Rect2i getSchematicGhostSlotArea() {
        return new Rect2i(this.leftPos + SCHEMATIC_SLOT_X, this.topPos + SCHEMATIC_SLOT_Y, 18, 18);
    }

    public Rect2i getClipboardDropArea() {
        return new Rect2i(this.leftPos + CLIP_RIGHT_X + 4, this.topPos + CLIP_RIGHT_Y + 22, CLIP_RIGHT_W - 8, CLIP_RIGHT_H - 26);
    }

    public void setAttachedItemFromExternal(ItemStack stack) {
        if (isSelectedComputerOffline()) return;
        if (stack == null || stack.isEmpty() || stack.getItem() instanceof ProgravityPhoneItem) return;
        this.attachedItem = stack.copyWithCount(1);
        rebuildControls();
    }

    public void addClipboardItemFromExternal(ItemStack stack) {
        if (isSelectedComputerOffline()) return;
        if (stack == null || stack.isEmpty() || stack.getItem() instanceof ProgravityPhoneItem) return;
        if (editingKitMode) {
            addItemToList(editingKitItems, stack, DEFAULT_ADD_COUNT);
            rebuildControls();
        } else {
            addItemToList(PERSISTENT_CART_ITEMS, stack, DEFAULT_ADD_COUNT);
            rebuildControls();
        }
    }

    // ==================== 透明 Widget 壳注册（零视觉改动，提升 children()/get_ui 可见性） ====================

    private void selectContactRow(int row) {
        if (row < 0 || row >= contacts.size()) return;
        this.selectedIdx = row;
        this.wishPage = 0;
        this.activeStationDrawer = StationDrawerTab.NONE;
        this.aiComposerOpen = false;
        this.aiRevisionBase = null;
        this.recallPopupLocalIdx = -1;
        this.recallPopupExpectedText = "";
        if (this.aliasInput != null) {
            this.aliasInput.setFocused(false);
        }
        PhoneClientHandlers.clearUnread(contacts.get(row).computerKey());
        PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneContactActionPayload(
            PhoneSyncPayloads.ContactAction.SELECT_CONTACT, row, ""
        ));
        rebuildControls();
        scrollToBottom();
    }

    private void rebuildContactHitWidgets(int x, int y) {
        if (contacts.isEmpty()) return;
        int listX = x + LEFT_COL_X + 5;
        int listY = y + 34;
        int listW = LEFT_COL_W - 10;
        int listH = this.imageHeight - 70;
        int rowH = 30;
        int visibleRows = Math.max(1, listH / rowH);
        int maxScroll = Math.max(0, contacts.size() - visibleRows);
        if (contactScroll > maxScroll) contactScroll = maxScroll;

        for (int i = 0; i < visibleRows && (i + contactScroll) < contacts.size(); i++) {
            final int idx = i + contactScroll;
            ProgravityPhoneItem.ContactEntry c = contacts.get(idx);
            int ry = listY + i * rowH;
            String kindTag = tr(c.isStation()
                ? "gui.biocomputer_maid_bridge.phone.widget_kind_station"
                : "gui.biocomputer_maid_bridge.phone.widget_kind_biocomputer");
            String suffix = idx == selectedIdx ? tr("gui.biocomputer_maid_bridge.phone.widget_selected_suffix") : "";
            Component label = Component.translatable("gui.biocomputer_maid_bridge.phone.widget_contact", kindTag, displayName(c), suffix);
            this.addRenderableWidget(new TransparentHitWidget(listX, ry, listW, rowH - 2, label, () -> selectContactRow(idx)));
        }
    }

    private void rebuildGhostSlotHitWidgets(int x, int y, boolean enabled) {
        if (ModCompat.isCreateLoaded()) {
            String schName = attachedSchematic.isEmpty()
                ? tr("gui.biocomputer_maid_bridge.filter_slot_empty")
                : attachedSchematic.getHoverName().getString();
            TransparentHitWidget schWidget = new TransparentHitWidget(
                x + SCHEMATIC_SLOT_X, y + SCHEMATIC_SLOT_Y, 18, 18,
                Component.translatable("gui.biocomputer_maid_bridge.phone.widget_schematic_slot", schName),
                this::handleSchematicSlotLeftClick
            );
            schWidget.active = enabled;
            this.addRenderableWidget(schWidget);
        }

        String itemName = attachedItem.isEmpty()
            ? tr("gui.biocomputer_maid_bridge.filter_slot_empty")
            : attachedItem.getHoverName().getString();
        TransparentHitWidget itemWidget = new TransparentHitWidget(
            x + ITEM_SLOT_X, y + ITEM_SLOT_Y, 18, 18,
            Component.translatable("gui.biocomputer_maid_bridge.phone.widget_item_slot", itemName),
            this::handleItemSlotLeftClick
        );
        itemWidget.active = enabled;
        this.addRenderableWidget(itemWidget);
    }

    private void handleSchematicSlotLeftClick() {
        ItemStack carried = this.menu.getCarried();
        if (!carried.isEmpty() && PhoneSyncPayloads.isCreateSchematic(carried)) {
            this.attachedSchematic = carried.copyWithCount(1);
            this.attachedSchematicInvSlot = -1;
            rebuildControls();
        } else if (carried.isEmpty() && !this.attachedSchematic.isEmpty()) {
            this.attachedSchematic = ItemStack.EMPTY;
            this.attachedSchematicInvSlot = -1;
            rebuildControls();
        }
    }

    private void handleItemSlotLeftClick() {
        ItemStack carried = this.menu.getCarried();
        if (!carried.isEmpty() && !(carried.getItem() instanceof ProgravityPhoneItem)) {
            this.attachedItem = carried.copyWithCount(1);
            rebuildControls();
        } else if (carried.isEmpty() && !this.attachedItem.isEmpty()) {
            this.attachedItem = ItemStack.EMPTY;
            rebuildControls();
        }
    }

    private void rebuildClipboardHitWidgets(int x, int y, boolean enabled) {
        if (!enabled) return;

        // 1. 左侧套组库可见行（套组主体 / + / 编 / ×）
        int lx = x + CLIP_LEFT_X + 5;
        int ly = y + CLIP_LEFT_Y + 24;
        int lw = CLIP_LEFT_W - 10;
        int lh = CLIP_LEFT_H - 28;
        int leftRowH = 26;
        int leftVisible = Math.max(1, lh / leftRowH);
        int maxKitScroll = Math.max(0, supplyKits.size() - leftVisible);
        if (kitListScroll > maxKitScroll) kitListScroll = maxKitScroll;
        int leftRowW = supplyKits.size() > leftVisible ? (lw - 5) : lw;

        for (int i = 0; i < leftVisible && (i + kitListScroll) < supplyKits.size(); i++) {
            final SupplyKitData.SupplyKit kit = supplyKits.get(i + kitListScroll);
            int ry = ly + i * leftRowH;
            int bxDel = lx + leftRowW - 15;
            int bxEdit = bxDel - 17;
            int bxAdd = bxEdit - 17;

            int bodyW = Math.max(16, bxAdd - lx);
            Component kitDisplayName = SupplyKitData.displayNameComponent(kit);
            this.addRenderableWidget(new TransparentHitWidget(
                lx, ry, bodyW, leftRowH - 2,
                Component.translatable("gui.biocomputer_maid_bridge.phone.widget_kit", kitDisplayName),
                () -> {
                    addKitCopyToCart(kit.id());
                    if (editingKitMode) editingKitMode = false;
                    rebuildControls();
                }
            ));
            this.addRenderableWidget(new TransparentHitWidget(
                bxAdd, ry + 5, 15, 15,
                Component.translatable("gui.biocomputer_maid_bridge.phone.widget_kit_add", kitDisplayName),
                () -> {
                    addKitCopyToCart(kit.id());
                    if (editingKitMode) editingKitMode = false;
                    rebuildControls();
                }
            ));
            this.addRenderableWidget(new TransparentHitWidget(
                bxEdit, ry + 5, 15, 15,
                Component.translatable("gui.biocomputer_maid_bridge.phone.widget_kit_edit", kitDisplayName),
                () -> startEditExistingKit(kit)
            ));
            this.addRenderableWidget(new TransparentHitWidget(
                bxDel, ry + 5, 14, 15,
                Component.translatable("gui.biocomputer_maid_bridge.phone.widget_kit_delete", kitDisplayName),
                () -> {
                    PacketDistributor.sendToServer(new PhoneSyncPayloads.SupplyKitActionPayload(
                        PhoneSyncPayloads.KitAction.DELETE_KIT, kit.id(), new CompoundTag()
                    ));
                    PERSISTENT_CART_KITS.removeIf(r -> r.kitId.equals(kit.id()));
                    if (editingKitMode && editingKitId.equals(kit.id())) {
                        editingKitMode = false;
                    }
                    rebuildControls();
                }
            ));
        }

        // 2. 右侧纸页可见行（- / + / × 迷你按钮）
        int rx = x + CLIP_RIGHT_X + 6;
        int rw = CLIP_RIGHT_W - 12;
        int listY = y + CLIP_RIGHT_Y + 24;
        int dropY = y + CLIP_RIGHT_Y + CLIP_RIGHT_H - CLIP_DROP_H - 4;
        int listH = dropY - listY - 4;
        int itemRowH = 22;
        int visibleRows = Math.max(1, listH / itemRowH);
        int totalRows = editingKitMode ? editingKitItems.size() : (PERSISTENT_CART_KITS.size() + PERSISTENT_CART_ITEMS.size());
        int maxRightScroll = Math.max(0, totalRows - visibleRows);
        if (rightListScroll > maxRightScroll) rightListScroll = maxRightScroll;
        int effectiveRw = totalRows > visibleRows ? (rw - 5) : rw;
        int bxDel = rx + effectiveRw - 15;
        int bxPlus = bxDel - 16;
        int bxMinus = bxPlus - 34;

        for (int i = 0; i < visibleRows && (i + rightListScroll) < totalRows; i++) {
            final int idx = i + rightListScroll;
            int ry = listY + i * itemRowH;
            if (editingKitMode) {
                CartItemRow row = editingKitItems.get(idx);
                String name = row.stack.getHoverName().getString();
                this.addRenderableWidget(new TransparentHitWidget(
                    bxMinus, ry + 3, 14, 15,
                    Component.translatable("gui.biocomputer_maid_bridge.phone.widget_dec", name),
                    () -> {
                        if (idx < editingKitItems.size()) {
                            int step = Screen.hasShiftDown() ? 16 : 1;
                            editingKitItems.get(idx).count = Math.max(1, editingKitItems.get(idx).count - step);
                            rebuildControls();
                        }
                    }
                ));
                this.addRenderableWidget(new TransparentHitWidget(
                    bxPlus, ry + 3, 14, 15,
                    Component.translatable("gui.biocomputer_maid_bridge.phone.widget_inc", name),
                    () -> {
                        if (idx < editingKitItems.size()) {
                            int step = Screen.hasShiftDown() ? 16 : 1;
                            editingKitItems.get(idx).count = Math.min(999, editingKitItems.get(idx).count + step);
                            rebuildControls();
                        }
                    }
                ));
                this.addRenderableWidget(new TransparentHitWidget(
                    bxDel, ry + 3, 14, 15,
                    Component.translatable("gui.biocomputer_maid_bridge.phone.widget_remove", name),
                    () -> {
                        if (idx < editingKitItems.size()) {
                            editingKitItems.remove(idx);
                            rebuildControls();
                        }
                    }
                ));
            } else {
                int kitCount = PERSISTENT_CART_KITS.size();
                if (idx < kitCount) {
                    CartKitRow kr = PERSISTENT_CART_KITS.get(idx);
                    SupplyKitData.SupplyKit kit = findKitById(kr.kitId);
                    String name = kit != null ? SupplyKitData.displayNameString(kit) : kr.kitId;
                    this.addRenderableWidget(new TransparentHitWidget(
                        bxMinus, ry + 3, 14, 15,
                        Component.translatable("gui.biocomputer_maid_bridge.phone.widget_dec", name),
                        () -> {
                            if (idx < PERSISTENT_CART_KITS.size()) {
                                CartKitRow cur = PERSISTENT_CART_KITS.get(idx);
                                if (cur.copies > 1) cur.copies--;
                                else PERSISTENT_CART_KITS.remove(idx);
                                rebuildControls();
                            }
                        }
                    ));
                    this.addRenderableWidget(new TransparentHitWidget(
                        bxPlus, ry + 3, 14, 15,
                        Component.translatable("gui.biocomputer_maid_bridge.phone.widget_inc", name),
                        () -> {
                            if (idx < PERSISTENT_CART_KITS.size()) {
                                PERSISTENT_CART_KITS.get(idx).copies = Math.min(16, PERSISTENT_CART_KITS.get(idx).copies + 1);
                                rebuildControls();
                            }
                        }
                    ));
                    this.addRenderableWidget(new TransparentHitWidget(
                        bxDel, ry + 3, 14, 15,
                        Component.translatable("gui.biocomputer_maid_bridge.phone.widget_remove", name),
                        () -> {
                            if (idx < PERSISTENT_CART_KITS.size()) {
                                PERSISTENT_CART_KITS.remove(idx);
                                rebuildControls();
                            }
                        }
                    ));
                } else {
                    final int itemIdx = idx - kitCount;
                    CartItemRow ir = PERSISTENT_CART_ITEMS.get(itemIdx);
                    String name = ir.stack.getHoverName().getString();
                    this.addRenderableWidget(new TransparentHitWidget(
                        bxMinus, ry + 3, 14, 15,
                        Component.translatable("gui.biocomputer_maid_bridge.phone.widget_dec", name),
                        () -> {
                            if (itemIdx < PERSISTENT_CART_ITEMS.size()) {
                                int step = Screen.hasShiftDown() ? 16 : 1;
                                PERSISTENT_CART_ITEMS.get(itemIdx).count = Math.max(1, PERSISTENT_CART_ITEMS.get(itemIdx).count - step);
                                rebuildControls();
                            }
                        }
                    ));
                    this.addRenderableWidget(new TransparentHitWidget(
                        bxPlus, ry + 3, 14, 15,
                        Component.translatable("gui.biocomputer_maid_bridge.phone.widget_inc", name),
                        () -> {
                            if (itemIdx < PERSISTENT_CART_ITEMS.size()) {
                                int step = Screen.hasShiftDown() ? 16 : 1;
                                PERSISTENT_CART_ITEMS.get(itemIdx).count = Math.min(999, PERSISTENT_CART_ITEMS.get(itemIdx).count + step);
                                rebuildControls();
                            }
                        }
                    ));
                    this.addRenderableWidget(new TransparentHitWidget(
                        bxDel, ry + 3, 14, 15,
                        Component.translatable("gui.biocomputer_maid_bridge.phone.widget_remove", name),
                        () -> {
                            if (itemIdx < PERSISTENT_CART_ITEMS.size()) {
                                PERSISTENT_CART_ITEMS.remove(itemIdx);
                                rebuildControls();
                            }
                        }
                    ));
                }
            }
        }
    }

    // ==================== 键盘 / 槽位 / 鼠标交互 ====================

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
        if (keyCode == 256) {
            if (this.pendingDeleteContactIdx >= 0) {
                this.pendingDeleteContactIdx = -1;
                rebuildControls();
                return true;
            }
            if (this.aiHelpOpen) {
                this.aiHelpOpen = false;
                rebuildControls();
                return true;
            }
        }
        if (this.aiComposerOpen && this.aiPromptBox != null && this.aiPromptBox.isFocused()) {
            // Ctrl + Enter 在多行编辑页直接发送提示词
            if (Screen.hasControlDown() && (keyCode == 257 || keyCode == 335)) {
                if (canSendAiComposerPrompt()) {
                    sendAiPrompt(this.aiPromptBox.getValue());
                }
                return true;
            }
            // ESC 先收起编辑页回到聊天视图（不误关整个手机，保留草稿）
            if (keyCode == 256) {
                this.aiPromptDraft = this.aiPromptBox.getValue();
                this.aiComposerOpen = false;
                rebuildControls();
                return true;
            }
            if (this.aiPromptBox.keyPressed(keyCode, scanCode, modifiers)) {
                return true;
            }
            if (this.minecraft != null && this.minecraft.options.keyInventory.matches(keyCode, scanCode)) {
                return true;
            }
            return super.keyPressed(keyCode, scanCode, modifiers);
        }
        if ((keyCode == 257 || keyCode == 335) && this.wishInput != null && this.wishInput.isFocused()) {
            if (!isSelectedComputerOffline()) {
                sendWish(this.wishInput.getValue());
            }
            return true;
        }
        if ((keyCode == 257 || keyCode == 335) && this.kitNameInput != null && this.kitNameInput.isFocused()) {
            commitEditingKit();
            return true;
        }
        boolean anyEditFocused = (this.wishInput != null && this.wishInput.isFocused())
            || (this.aliasInput != null && this.aliasInput.active && this.aliasInput.isFocused())
            || (this.kitNameInput != null && this.kitNameInput.isFocused())
            || (this.aiBaseUrlInput != null && this.aiBaseUrlInput.isFocused())
            || (this.aiModelInput != null && this.aiModelInput.isFocused())
            || (this.aiApiKeyInput != null && this.aiApiKeyInput.isFocused());
        if (anyEditFocused) {
            if (keyCode == 256) {
                return super.keyPressed(keyCode, scanCode, modifiers);
            }
            if (this.wishInput != null && this.wishInput.isFocused() && this.wishInput.keyPressed(keyCode, scanCode, modifiers)) {
                return true;
            }
            if (this.aliasInput != null && this.aliasInput.active && this.aliasInput.isFocused() && this.aliasInput.keyPressed(keyCode, scanCode, modifiers)) {
                return true;
            }
            if (this.kitNameInput != null && this.kitNameInput.isFocused() && this.kitNameInput.keyPressed(keyCode, scanCode, modifiers)) {
                return true;
            }
            if (this.aiBaseUrlInput != null && this.aiBaseUrlInput.isFocused() && this.aiBaseUrlInput.keyPressed(keyCode, scanCode, modifiers)) {
                return true;
            }
            if (this.aiModelInput != null && this.aiModelInput.isFocused() && this.aiModelInput.keyPressed(keyCode, scanCode, modifiers)) {
                return true;
            }
            if (this.aiApiKeyInput != null && this.aiApiKeyInput.isFocused() && this.aiApiKeyInput.keyPressed(keyCode, scanCode, modifiers)) {
                return true;
            }
            if (this.minecraft != null && this.minecraft.options.keyInventory.matches(keyCode, scanCode)) {
                return true;
            }
        }
        return super.keyPressed(keyCode, scanCode, modifiers);
    }

    @Override
    protected void slotClicked(Slot slot, int slotId, int mouseButton, ClickType type) {
        if (isSelectedComputerOffline()) {
            return;
        }
        if (type == ClickType.QUICK_MOVE && slot != null && slot.hasItem()) {
            ItemStack st = slot.getItem();
            if (clipboardOpen && !(st.getItem() instanceof ProgravityPhoneItem)) {
                addClipboardItemFromExternal(st);
                return;
            }
            if (ModCompat.isCreateLoaded() && PhoneSyncPayloads.isCreateSchematic(st)) {
                this.attachedSchematic = st.copyWithCount(1);
                this.attachedSchematicInvSlot = slot.getContainerSlot();
                if (isSelectedStation()) rebuildControls();
            } else if (!(st.getItem() instanceof ProgravityPhoneItem)) {
                this.attachedItem = st.copyWithCount(1);
                rebuildControls();
            }
            return;
        }
        super.slotClicked(slot, slotId, mouseButton, type);
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        int x = this.leftPos;
        int y = this.topPos;

        // 当选中的能工智人未开机时，完全封锁右侧主操作区（含聊天、发射台、幽灵槽、补给单与物品栏），
        // 仅保留左侧联系人列表/改名/删与顶部框选/清选区/关闭按钮可用。
        int rightTotalH = (ATTACH_Y + ATTACH_H) - RIGHT_AREA_Y;
        if (isSelectedComputerOffline() && isInRect(mouseX, mouseY, x + RIGHT_AREA_X, y + RIGHT_AREA_Y, RIGHT_AREA_W, rightTotalH)) {
            return true;
        }

        // 0. AI 聊天区弹出「撤回并编辑」浮窗优先响应左键点击
        if (this.aiMode && !this.clipboardOpen && !this.aiComposerOpen && !this.aiSettingsOpen && !this.aiHelpOpen
            && this.recallPopupLocalIdx >= 0) {
            if (button == 0 && isInRect(mouseX, mouseY, recallPopupX, recallPopupY, recallPopupW, RECALL_POPUP_H)) {
                String recalled = AiAssistantClient.recallPlayerMessage(recallPopupContactKey, recallPopupLocalIdx, recallPopupExpectedText);
                this.recallPopupLocalIdx = -1;
                this.recallPopupExpectedText = "";
                if (recalled != null) {
                    this.aiRevisionBase = null;
                    this.aiPromptDraft = stripRevisionPrefix(recalled);
                    this.aiComposerOpen = true;
                    this.aiSettingsOpen = false;
                    this.clipboardOpen = false;
                    rebuildControls();
                    if (this.aiPromptBox != null) {
                        this.setFocused(this.aiPromptBox);
                        this.aiPromptBox.setFocused(true);
                    }
                }
                return true;
            }
            this.recallPopupLocalIdx = -1;
            this.recallPopupExpectedText = "";
        }

        // 0.1 AI 聊天区左键点击自己发出的 AI 消息气泡 -> 弹出「撤回并编辑」选项（自动避开底部 AI 操作栏）
        if (button == 0 && this.aiMode && !this.clipboardOpen && !this.aiComposerOpen && !this.aiSettingsOpen && !this.aiHelpOpen) {
            ProgravityPhoneItem.ContactEntry cur = getSelectedContact();
            if (cur != null) {
                for (AiBubbleHit hit : visiblePlayerAiBubbles) {
                    if (isInRect(mouseX, mouseY, hit.x(), hit.y(), hit.w(), hit.h())) {
                        this.recallPopupLocalIdx = hit.localIndex();
                        this.recallPopupContactKey = cur.contactKey();
                        this.recallPopupExpectedText = hit.expectedText();
                        this.recallPopupW = getRecallPopupWidth();
                        int popX = Math.max(x + CHAT_X + 6, Math.min((int) mouseX - this.recallPopupW / 2, x + CHAT_X + CHAT_W - this.recallPopupW - 6));
                        int maxPopY = (this.lastChatVpBottom > y + CHAT_Y + 24 ? this.lastChatVpBottom : (y + CHAT_Y + CHAT_H - 4)) - RECALL_POPUP_H - 2;
                        int preferredY = hit.y() + hit.h() + 2;
                        if (preferredY > maxPopY) {
                            preferredY = hit.y() - RECALL_POPUP_H - 2;
                        }
                        int popY = Math.max(y + CHAT_Y + 18, Math.min(preferredY, maxPopY));
                        this.recallPopupX = popX;
                        this.recallPopupY = popY;
                        return true;
                    }
                }
            }
        }

        // 0.2 右键点击左下角剪贴板按钮 -> 快捷一键清空补给单
        if (button == 1 && clipboardToggleBtn != null && clipboardToggleBtn.isMouseOver(mouseX, mouseY)) {
            PERSISTENT_CART_KITS.clear();
            PERSISTENT_CART_ITEMS.clear();
            rebuildControls();
            return true;
        }

        // 1. 「蓝图」幽灵附件槽右键清空（仅安装机械动力时启用）
        if (ModCompat.isCreateLoaded() && button == 1 && isInRect(mouseX, mouseY, x + SCHEMATIC_SLOT_X, y + SCHEMATIC_SLOT_Y, 18, 18)) {
            this.attachedSchematic = ItemStack.EMPTY;
            this.attachedSchematicInvSlot = -1;
            rebuildControls();
            return true;
        }

        // 2. 「物品」幽灵附件槽右键清空（左键已交由 TransparentHitWidget 统一处理）
        if (button == 1 && isInRect(mouseX, mouseY, x + ITEM_SLOT_X, y + ITEM_SLOT_Y, 18, 18)) {
            this.attachedItem = ItemStack.EMPTY;
            rebuildControls();
            return true;
        }

        // 3. 剪贴板视图内部手抓拖放 / 右键快捷删除（常规左键迷你按钮已交由 TransparentHitWidget 统一处理）
        if (clipboardOpen && handleClipboardClick(x, y, mouseX, mouseY, button)) {
            return true;
        }

        // 4. 左侧联系人列表左键已交由 TransparentHitWidget 统一处理，交由 super.mouseClicked 分发
        return super.mouseClicked(mouseX, mouseY, button);
    }

    private boolean handleClipboardClick(int x, int y, double mouseX, double mouseY, int button) {
        // 右侧拖放区：手里抓着物品点击直接加入补给单 / 当前套组
        int rx = x + CLIP_RIGHT_X + 6;
        int rw = CLIP_RIGHT_W - 12;
        int dropY = y + CLIP_RIGHT_Y + CLIP_RIGHT_H - CLIP_DROP_H - 4;
        if (isInRect(mouseX, mouseY, rx, dropY, rw, CLIP_DROP_H)) {
            ItemStack carried = this.menu.getCarried();
            if (!carried.isEmpty() && !(carried.getItem() instanceof ProgravityPhoneItem)) {
                addClipboardItemFromExternal(carried);
            }
            return true;
        }

        // 右侧列表区域：手抓物品左键直接投放，或右键快捷移除该行（左键 - / + / × 交由 TransparentHitWidget）
        int listY = y + CLIP_RIGHT_Y + 24;
        int listH = dropY - listY - 4;
        if (isInRect(mouseX, mouseY, rx, listY, rw, listH)) {
            ItemStack carried = this.menu.getCarried();
            if (button == 0 && !carried.isEmpty() && !(carried.getItem() instanceof ProgravityPhoneItem)) {
                addClipboardItemFromExternal(carried);
                return true;
            }
            if (button == 1) {
                int rowH = 22;
                int idx = (int) ((mouseY - listY) / rowH) + rightListScroll;
                if (editingKitMode) {
                    if (idx >= 0 && idx < editingKitItems.size()) {
                        editingKitItems.remove(idx);
                        rebuildControls();
                        return true;
                    }
                } else {
                    int kitCount = PERSISTENT_CART_KITS.size();
                    if (idx >= 0 && idx < kitCount) {
                        PERSISTENT_CART_KITS.remove(idx);
                        rebuildControls();
                        return true;
                    }
                    int itemIdx = idx - kitCount;
                    if (itemIdx >= 0 && itemIdx < PERSISTENT_CART_ITEMS.size()) {
                        PERSISTENT_CART_ITEMS.remove(itemIdx);
                        rebuildControls();
                        return true;
                    }
                }
            }
        }
        return false;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        this.recallPopupLocalIdx = -1;
        this.recallPopupExpectedText = "";
        int x = this.leftPos;
        int y = this.topPos;
        int dir = (int) Math.signum(scrollY);
        if (mouseX < x + LEFT_COL_X + LEFT_COL_W) {
            int maxScroll = Math.max(0, contacts.size() - 9);
            int next = Math.max(0, Math.min(maxScroll, contactScroll - dir));
            if (next != contactScroll) {
                contactScroll = next;
                rebuildControls();
            }
            return true;
        }
        if (isSelectedComputerOffline()) {
            return true;
        }
        if (this.aiComposerOpen && this.aiPromptBox != null && this.aiPromptBox.isMouseOver(mouseX, mouseY)) {
            return this.aiPromptBox.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
        }
        if (clipboardOpen && mouseY >= y + RIGHT_AREA_Y && mouseY <= y + RIGHT_AREA_Y + RIGHT_AREA_H) {
            if (mouseX < x + CLIP_RIGHT_X) {
                int max = Math.max(0, supplyKits.size() - 7);
                int next = Math.max(0, Math.min(max, kitListScroll - dir));
                if (next != kitListScroll) {
                    kitListScroll = next;
                    rebuildControls();
                }
                return true;
            } else {
                // 悬停在右纸页某一行且按住 Shift 或悬停在数量区时，用滚轮直接丝滑调数量！
                int rx = x + CLIP_RIGHT_X + 6;
                int rw = CLIP_RIGHT_W - 12;
                int listY = y + CLIP_RIGHT_Y + 24;
                int dropY = y + CLIP_RIGHT_Y + CLIP_RIGHT_H - CLIP_DROP_H - 4;
                if (isInRect(mouseX, mouseY, rx + rw - 72, listY, 72, dropY - listY - 4)) {
                    int idx = (int) ((mouseY - listY) / 22) + rightListScroll;
                    int delta = (Screen.hasShiftDown() ? 16 : 1) * dir;
                    if (editingKitMode && idx >= 0 && idx < editingKitItems.size()) {
                        CartItemRow r = editingKitItems.get(idx);
                        r.count = Math.max(1, Math.min(999, r.count + delta));
                        return true;
                    } else if (!editingKitMode) {
                        int kc = PERSISTENT_CART_KITS.size();
                        if (idx >= 0 && idx < kc) {
                            CartKitRow kr = PERSISTENT_CART_KITS.get(idx);
                            kr.copies = Math.max(1, Math.min(16, kr.copies + dir));
                            rebuildControls();
                            return true;
                        } else if (idx - kc >= 0 && idx - kc < PERSISTENT_CART_ITEMS.size()) {
                            CartItemRow ir = PERSISTENT_CART_ITEMS.get(idx - kc);
                            ir.count = Math.max(1, Math.min(999, ir.count + delta));
                            rebuildControls();
                            return true;
                        }
                    }
                }
                int totalRows = editingKitMode ? editingKitItems.size() : (PERSISTENT_CART_KITS.size() + PERSISTENT_CART_ITEMS.size());
                int max = Math.max(0, totalRows - 7);
                int next = Math.max(0, Math.min(max, rightListScroll - dir));
                if (next != rightListScroll) {
                    rightListScroll = next;
                    rebuildControls();
                }
                return true;
            }
        }
        chatScroll = Math.max(0, chatScroll - (int) (scrollY * 18));
        return true;
    }

    // ==================== 渲染逻辑 ====================

    @Override
    protected void renderBg(GuiGraphics gg, float partialTick, int mouseX, int mouseY) {
        int x = this.leftPos;
        int y = this.topPos;

        // 1. 4:3 黄铜平板主框架（装 Create: Biotech 时复用原生黄铜九宫格，否则优雅本地绘制）
        BrassUiHelper.drawWorkspace(gg, x, y, this.imageWidth, this.imageHeight);

        // 顶部深棕标题栏
        gg.fill(x + 4, y + 4, x + this.imageWidth - 4, y + 24, 0xCC2A2018);
        gg.drawString(this.font, "◈ Progravity OS", x + 12, y + 10, 0xFFFFDF8E, true);

        // 2. 左侧联系人面板
        BrassUiHelper.drawPalette(gg, x + LEFT_COL_X, y + 28, LEFT_COL_W, this.imageHeight - 36);
        renderContactsPanel(gg, x, y, mouseX, mouseY);

        // 3. 右上方多视图（删人确认 / AI示例 / AI设置 / AI多行提示词编辑页 / 聊天视图 / Create 剪贴板补给单视图）
        if (pendingDeleteContactIdx >= 0 && pendingDeleteContactIdx < contacts.size()) {
            renderDeleteConfirmView(gg, x, y);
        } else if (aiHelpOpen) {
            renderAiHelpView(gg, x, y);
        } else if (aiSettingsOpen) {
            renderAiSettingsView(gg, x, y);
        } else if (aiComposerOpen && aiMode && !clipboardOpen) {
            renderAiComposerView(gg, x, y);
        } else if (!clipboardOpen) {
            BrassUiHelper.drawConsole(gg, x + CHAT_X, y + CHAT_Y, CHAT_W, CHAT_H);
            renderChatPanel(gg, x, y, mouseX, mouseY);
            BrassUiHelper.drawPalette(gg, x + BAR_X, y + BAR_Y, BAR_W, BAR_H);
            if (aiMode) {
                renderAiBarHeader(gg, x, y);
            }
        } else {
            renderClipboardView(gg, x, y, mouseX, mouseY);
        }

        // 4. 右下左：附件幽灵槽面板
        BrassUiHelper.drawPalette(gg, x + ATTACH_X, y + ATTACH_Y, ATTACH_W, ATTACH_H);
        renderAttachmentSlots(gg, x, y, mouseX, mouseY);

        // 5. 右下右：36 格真实玩家物品栏
        BrassUiHelper.drawPalette(gg, x + INV_BOX_X, y + INV_BOX_Y, INV_BOX_W, INV_BOX_H);
        gg.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.phone.inv_title"), x + INV_BOX_X + 6, y + INV_BOX_Y + 5, 0xFFFFDF8E, false);
        for (Slot s : this.menu.slots) {
            int sx = x + s.x - 1;
            int sy = y + s.y - 1;
            gg.fill(sx, sy, sx + 18, sy + 18, 0xAA211B16);
            gg.renderOutline(sx, sy, 18, 18, 0xAA8E6D3F);
        }
    }

    @Override
    protected void renderLabels(GuiGraphics gg, int mouseX, int mouseY) {
        // 已在 renderBg / render 中精确绘制
    }

    @Override
    public void render(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        super.render(gg, mouseX, mouseY, partialTick);

        // 在左下角剪贴板按钮上渲染真实的 Create 剪贴板图标（位于按钮文字上方）
        if (clipboardToggleBtn != null) {
            gg.renderItem(getClipboardIcon(), clipboardToggleBtn.getX() + 3, clipboardToggleBtn.getY() + 1);
            if (!clipboardOpen && hasAnyCartEntries()) {
                gg.renderOutline(
                    clipboardToggleBtn.getX() - 1,
                    clipboardToggleBtn.getY() - 1,
                    clipboardToggleBtn.getWidth() + 2,
                    clipboardToggleBtn.getHeight() + 2,
                    0xFFEBC467
                );
            }
        }

        // 渲染 AI 玩家消息气泡点击后弹出的「撤回并编辑」操作菜单（置于聊天区上层）
        if (this.aiMode && !this.clipboardOpen && !this.aiComposerOpen && !this.aiSettingsOpen && !this.aiHelpOpen
            && this.recallPopupLocalIdx >= 0) {
            int popW = Math.max(this.recallPopupW, getRecallPopupWidth());
            this.recallPopupW = popW;
            boolean popHover = isInRect(mouseX, mouseY, recallPopupX, recallPopupY, popW, RECALL_POPUP_H);
            gg.pose().pushPose();
            gg.pose().translate(0.0F, 0.0F, 240.0F);
            gg.fill(recallPopupX, recallPopupY, recallPopupX + popW, recallPopupY + RECALL_POPUP_H, popHover ? 0xF02B3A4E : 0xF01C2330);
            gg.renderOutline(recallPopupX, recallPopupY, popW, RECALL_POPUP_H, popHover ? 0xFFFFFFFF : 0xFF6AD4FF);
            gg.drawCenteredString(this.font, Component.translatable("gui.biocomputer_maid_bridge.phone.ai_recall_edit"), recallPopupX + popW / 2, recallPopupY + 5, 0xFFF5F7FB);
            gg.pose().popPose();
        }

        // 若选中的能工智人未开机，在右侧主操作区顶层叠加暗色锁定遮罩与居中提示牌
        boolean offlineLocked = isSelectedComputerOffline();
        if (offlineLocked) {
            renderOfflineLockOverlay(gg, this.leftPos, this.topPos);
        }

        boolean hoverLockedRight = offlineLocked && isInRect(
            mouseX, mouseY,
            this.leftPos + RIGHT_AREA_X,
            this.topPos + RIGHT_AREA_Y,
            RIGHT_AREA_W,
            (ATTACH_Y + ATTACH_H) - RIGHT_AREA_Y
        );
        if (!hoverLockedRight) {
            renderTooltip(gg, mouseX, mouseY);
            renderCustomTooltips(gg, mouseX, mouseY);
        }
    }

    /**
     * 当选中的能工智人未开机（已关机或出错停机）时，在右侧整个主操作区绘制半透明暗色遮罩与居中提示牌。
     */
    private void renderOfflineLockOverlay(GuiGraphics gg, int x, int y) {
        if (selectedIdx < 0 || selectedIdx >= contacts.size()) return;
        ProgravityPhoneItem.ContactEntry c = contacts.get(selectedIdx);
        PhoneClientHandlers.ContactRuntimeView view = PhoneClientHandlers.getContactView(c.computerKey());

        int ox = x + RIGHT_AREA_X;
        int oy = y + RIGHT_AREA_Y;
        int ow = RIGHT_AREA_W;
        int oh = (ATTACH_Y + ATTACH_H) - RIGHT_AREA_Y;

        boolean isErr = view.isError();
        String title;
        String sub;
        String contactDisplayName = displayName(c, view);
        if (c.isStation()) {
            title = tr("gui.biocomputer_maid_bridge.phone.offline_station_title", contactDisplayName);
            sub = tr("gui.biocomputer_maid_bridge.phone.offline_station_sub");
        } else {
            title = tr("gui.biocomputer_maid_bridge.phone.offline_biocomputer_title", contactDisplayName);
            if (isErr) {
                String detail = view.resolvedErrorDetail();
                sub = (detail == null || detail.isBlank())
                    ? tr("gui.biocomputer_maid_bridge.phone.offline_error_sub")
                    : tr("gui.biocomputer_maid_bridge.phone.offline_error_detail_sub", detail);
            } else {
                sub = tr("gui.biocomputer_maid_bridge.phone.offline_biocomputer_sub", tr("gui.biocomputer_maid_bridge.ai_mode_off"));
            }
        }

        int maxCardW = ow - 20;
        int cardW = Math.min(maxCardW, Math.max(204, Math.max(this.font.width(title), this.font.width(sub)) + 28));
        List<FormattedCharSequence> subLines = this.font.split(Component.literal(sub), cardW - 18);
        int cardH = 26 + Math.max(1, subLines.size()) * 10 + 8;
        int cx = ox + (ow - cardW) / 2;
        int cy = oy + (oh - cardH) / 2;

        gg.pose().pushPose();
        // 抬高 Z 轴，确保遮罩与提示牌稳稳盖在物品栏 3D 图标、按钮和幽灵槽上方
        gg.pose().translate(0.0F, 0.0F, 260.0F);
        gg.fill(ox, oy, ox + ow, oy + oh, 0xB810131A);
        gg.renderOutline(ox, oy, ow, oh, isErr ? 0xCC9E3B3B : 0xAA6A6052);

        gg.fill(cx, cy, cx + cardW, cy + cardH, 0xF21B1713);
        gg.renderOutline(cx, cy, cardW, cardH, isErr ? 0xFFE65C5C : 0xFFD4A64A);
        gg.drawCenteredString(this.font, this.font.plainSubstrByWidth(title, cardW - 16), cx + cardW / 2, cy + 10, isErr ? 0xFFFF8A8A : 0xFFFFDF8E);
        int sy = cy + 25;
        for (FormattedCharSequence line : subLines) {
            gg.drawCenteredString(this.font, line, cx + cardW / 2, sy, 0xFFB8B0A0);
            sy += 10;
        }
        gg.pose().popPose();
    }

    private void renderClipboardView(GuiGraphics gg, int x, int y, int mouseX, int mouseY) {
        int bx = x + RIGHT_AREA_X;
        int by = y + RIGHT_AREA_Y;
        int bw = RIGHT_AREA_W;
        int bh = RIGHT_AREA_H;

        // Create 剪贴板木质底板 + 金属夹子
        gg.fill(bx, by, bx + bw, by + bh, 0xFF6B4226);
        gg.fill(bx + 2, by + 2, bx + bw - 2, by + bh - 2, 0xFF8B5A33);
        gg.renderOutline(bx, by, bw, bh, 0xFF3E2412);

        // 顶部居中金属夹子
        int clipW = 92;
        int clipX = bx + (bw - clipW) / 2;
        gg.fill(clipX, by + 1, clipX + clipW, by + 12, 0xFF4B525A);
        gg.fill(clipX + 2, by + 2, clipX + clipW - 2, by + 10, 0xFFB8C1CA);
        gg.fill(clipX + 18, by + 4, clipX + clipW - 18, by + 7, 0xFFE3E9EE);

        // 左纸页：我的套组库
        drawPaperSheet(gg, x + CLIP_LEFT_X, y + CLIP_LEFT_Y, CLIP_LEFT_W, CLIP_LEFT_H);
        gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.clip_kit_lib_title"), CLIP_LEFT_W - 52), x + CLIP_LEFT_X + 7, y + CLIP_LEFT_Y + 8, 0xFF4A2E16, false);

        int lx = x + CLIP_LEFT_X + 5;
        int ly = y + CLIP_LEFT_Y + 24;
        int lw = CLIP_LEFT_W - 10;
        int lh = CLIP_LEFT_H - 28;
        int rowH = 26;
        int visibleKits = Math.max(1, lh / rowH);
        boolean leftHasScroll = supplyKits.size() > visibleKits;
        int leftRowW = leftHasScroll ? (lw - 5) : lw;
        int maxKitScroll = Math.max(0, supplyKits.size() - visibleKits);
        if (kitListScroll > maxKitScroll) kitListScroll = maxKitScroll;

        if (supplyKits.isEmpty()) {
            int ey = ly + 8;
            for (FormattedCharSequence line : this.font.split(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_kit_lib_empty"), lw - 4)) {
                gg.drawString(this.font, line, lx + 2, ey, 0xFF8C7355, false);
                ey += 11;
            }
        } else {
            String editBtnText = tr("gui.biocomputer_maid_bridge.phone.clip_mini_edit");
            for (int i = 0; i < visibleKits && (i + kitListScroll) < supplyKits.size(); i++) {
                SupplyKitData.SupplyKit kit = supplyKits.get(i + kitListScroll);
                int ry = ly + i * rowH;
                boolean editingThis = editingKitMode && kit.id().equals(editingKitId);
                boolean hover = isInRect(mouseX, mouseY, lx, ry, leftRowW, rowH - 2);
                int rowBg = editingThis ? 0xFFE6D09E : (hover ? 0xFFEAD9B3 : 0x88E2CFA6);
                gg.fill(lx, ry, lx + leftRowW, ry + rowH - 2, rowBg);
                gg.renderOutline(lx, ry, leftRowW, rowH - 2, editingThis ? 0xFF9E5A1E : 0x88B89E72);

                // 渲染 Create 剪贴板立体图标
                gg.renderItem(getClipboardIcon(), lx + 2, ry + 4);

                int bxDel = lx + leftRowW - 15;
                int bxEdit = bxDel - 17;
                int bxAdd = bxEdit - 17;
                int nameMaxW = bxAdd - (lx + 21);

                String kName = this.font.plainSubstrByWidth(SupplyKitData.displayNameString(kit), Math.max(20, nameMaxW));
                gg.drawString(this.font, kName, lx + 20, ry + 3, 0xFF3A2512, false);
                String kindSub = this.font.plainSubstrByWidth(
                    tr("gui.biocomputer_maid_bridge.phone.clip_kit_item_count", kit.items().size()),
                    Math.max(20, nameMaxW)
                );
                gg.drawString(this.font, kindSub, lx + 20, ry + 13, 0xFF7D6344, false);

                drawMiniPaperBtn(gg, bxAdd, ry + 5, 15, 15, "+", 0xFF2D7D5B, mouseX, mouseY);
                drawMiniPaperBtn(gg, bxEdit, ry + 5, 15, 15, editBtnText, 0xFF476A8A, mouseX, mouseY);
                drawMiniPaperBtn(gg, bxDel, ry + 5, 14, 15, "×", 0xFFA63E3E, mouseX, mouseY);
            }
            if (leftHasScroll) {
                drawPaperScrollbar(gg, lx + lw - 3, ly, 3, visibleKits * rowH - 2, supplyKits.size(), visibleKits, kitListScroll);
            }
        }

        // 右纸页：本次自由组合补给单 OR 编辑套组
        drawPaperSheet(gg, x + CLIP_RIGHT_X, y + CLIP_RIGHT_Y, CLIP_RIGHT_W, CLIP_RIGHT_H);
        int rx = x + CLIP_RIGHT_X + 6;
        int rw = CLIP_RIGHT_W - 12;
        int listY = y + CLIP_RIGHT_Y + 24;
        int dropY = y + CLIP_RIGHT_Y + CLIP_RIGHT_H - CLIP_DROP_H - 4;
        int listH = dropY - listY - 4;
        int itemRowH = 22;
        int visibleRows = Math.max(1, listH / itemRowH);

        if (!editingKitMode) {
            gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.clip_order_title"), CLIP_RIGHT_W - 122), rx, y + CLIP_RIGHT_Y + 8, 0xFF4A2E16, false);

            int totalRows = PERSISTENT_CART_KITS.size() + PERSISTENT_CART_ITEMS.size();
            boolean rightHasScroll = totalRows > visibleRows;
            int effectiveRw = rightHasScroll ? (rw - 5) : rw;
            int maxRightScroll = Math.max(0, totalRows - visibleRows);
            if (rightListScroll > maxRightScroll) rightListScroll = maxRightScroll;

            if (totalRows == 0) {
                int ty = listY + 10;
                for (FormattedCharSequence line : this.font.split(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_order_empty_main"), rw - 10)) {
                    gg.drawString(this.font, line, rx + 5, ty, 0xFF7C6649, false);
                    ty += 11;
                }
                ty += 4;
                for (FormattedCharSequence line : this.font.split(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_order_empty_sub"), rw - 10)) {
                    gg.drawString(this.font, line, rx + 5, ty, 0xFF9A7B52, false);
                    ty += 11;
                }
            } else {
                for (int i = 0; i < visibleRows && (i + rightListScroll) < totalRows; i++) {
                    int idx = i + rightListScroll;
                    int ry = listY + i * itemRowH;
                    int bxDel = rx + effectiveRw - 15;
                    int bxPlus = bxDel - 16;
                    int bxMinus = bxPlus - 34;

                    if (idx < PERSISTENT_CART_KITS.size()) {
                        CartKitRow kr = PERSISTENT_CART_KITS.get(idx);
                        SupplyKitData.SupplyKit kit = findKitById(kr.kitId);
                        if (kit == null) continue;
                        gg.fill(rx, ry, rx + effectiveRw, ry + itemRowH - 2, 0xCCE8D29F);
                        gg.renderOutline(rx, ry, effectiveRw, itemRowH - 2, 0xFFB0843F);
                        gg.renderItem(getClipboardIcon(), rx + 2, ry + 2);
                        String nm = this.font.plainSubstrByWidth(SupplyKitData.displayNameString(kit), Math.max(20, bxMinus - (rx + 22)));
                        gg.drawString(this.font, nm, rx + 20, ry + 6, 0xFF3E2410, false);

                        drawMiniPaperBtn(gg, bxMinus, ry + 3, 14, 15, "-", 0xFF6E573B, mouseX, mouseY);
                        String cStr = "×" + kr.copies;
                        gg.drawString(this.font, cStr, bxMinus + 15 + (18 - this.font.width(cStr)) / 2, ry + 6, 0xFF1F6A4A, false);
                        drawMiniPaperBtn(gg, bxPlus, ry + 3, 14, 15, "+", 0xFF2D7D5B, mouseX, mouseY);
                        drawMiniPaperBtn(gg, bxDel, ry + 3, 14, 15, "×", 0xFFA63E3E, mouseX, mouseY);
                    } else {
                        CartItemRow ir = PERSISTENT_CART_ITEMS.get(idx - PERSISTENT_CART_KITS.size());
                        renderPaperItemRow(gg, rx, ry, effectiveRw, itemRowH, ir, bxMinus, bxPlus, bxDel, mouseX, mouseY);
                    }
                }
                if (rightHasScroll) {
                    drawPaperScrollbar(gg, rx + rw - 3, listY, 3, visibleRows * itemRowH - 2, totalRows, visibleRows, rightListScroll);
                }
            }
            drawDropHint(gg, rx, dropY, rw, CLIP_DROP_H, tr("gui.biocomputer_maid_bridge.phone.clip_drop_order_hint"), mouseX, mouseY);
        } else {
            // 编辑套组内容
            int totalRows = editingKitItems.size();
            boolean rightHasScroll = totalRows > visibleRows;
            int effectiveRw = rightHasScroll ? (rw - 5) : rw;
            int maxRightScroll = Math.max(0, totalRows - visibleRows);
            if (rightListScroll > maxRightScroll) rightListScroll = maxRightScroll;

            if (editingKitItems.isEmpty()) {
                int ty = listY + 12;
                for (FormattedCharSequence line : this.font.split(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_edit_empty"), rw - 10)) {
                    gg.drawString(this.font, line, rx + 5, ty, 0xFF7C6649, false);
                    ty += 11;
                }
            } else {
                for (int i = 0; i < visibleRows && (i + rightListScroll) < editingKitItems.size(); i++) {
                    CartItemRow ir = editingKitItems.get(i + rightListScroll);
                    int ry = listY + i * itemRowH;
                    int bxDel = rx + effectiveRw - 15;
                    int bxPlus = bxDel - 16;
                    int bxMinus = bxPlus - 34;
                    renderPaperItemRow(gg, rx, ry, effectiveRw, itemRowH, ir, bxMinus, bxPlus, bxDel, mouseX, mouseY);
                }
                if (rightHasScroll) {
                    drawPaperScrollbar(gg, rx + rw - 3, listY, 3, visibleRows * itemRowH - 2, totalRows, visibleRows, rightListScroll);
                }
            }
            drawDropHint(gg, rx, dropY, rw, CLIP_DROP_H, tr("gui.biocomputer_maid_bridge.phone.clip_drop_kit_hint"), mouseX, mouseY);
        }
    }

    private void drawPaperSheet(GuiGraphics gg, int px, int py, int pw, int ph) {
        gg.fill(px, py, px + pw, py + ph, 0xFFF3E7C8);
        gg.renderOutline(px, py, pw, ph, 0xFFA88F63);
        // 标题横分割线与淡蓝稿纸横线
        gg.fill(px + 3, py + 21, px + pw - 3, py + 22, 0xFFC5A879);
        for (int lineY = py + 44; lineY < py + ph - 6; lineY += 22) {
            gg.fill(px + 4, lineY, px + pw - 4, lineY + 1, 0x55B8C6D6);
        }
        // 左侧红边线
        gg.fill(px + 3, py + 22, px + 4, py + ph - 3, 0x66D67C72);
    }

    private void renderPaperItemRow(
        GuiGraphics gg, int rx, int ry, int rw, int rowH, CartItemRow ir,
        int bxMinus, int bxPlus, int bxDel, int mouseX, int mouseY
    ) {
        gg.fill(rx, ry, rx + rw, ry + rowH - 2, 0xAAE8DCBC);
        gg.renderOutline(rx, ry, rw, rowH - 2, 0x88B8A27A);
        gg.renderItem(ir.stack, rx + 2, ry + 2);
        String nm = this.font.plainSubstrByWidth(ir.stack.getHoverName().getString(), Math.max(20, bxMinus - (rx + 22)));
        gg.drawString(this.font, nm, rx + 20, ry + 6, 0xFF332211, false);

        drawMiniPaperBtn(gg, bxMinus, ry + 3, 14, 15, "-", 0xFF6E573B, mouseX, mouseY);
        String cStr = String.valueOf(ir.count);
        gg.drawString(this.font, cStr, bxMinus + 14 + (20 - this.font.width(cStr)) / 2, ry + 6, 0xFF284B70, false);
        drawMiniPaperBtn(gg, bxPlus, ry + 3, 14, 15, "+", 0xFF2D7D5B, mouseX, mouseY);
        drawMiniPaperBtn(gg, bxDel, ry + 3, 14, 15, "×", 0xFFA63E3E, mouseX, mouseY);
    }

    private void drawMiniPaperBtn(GuiGraphics gg, int bx, int by, int bw, int bh, String text, int baseColor, int mouseX, int mouseY) {
        boolean hover = isInRect(mouseX, mouseY, bx, by, bw, bh);
        int bg = hover ? brighten(baseColor) : baseColor;
        gg.fill(bx, by, bx + bw, by + bh, bg);
        gg.renderOutline(bx, by, bw, bh, 0x66000000);
        int tw = this.font.width(text);
        gg.drawString(this.font, text, bx + (bw - tw) / 2, by + (bh - 8) / 2, 0xFFFFFFFF, false);
    }

    private void drawPaperScrollbar(GuiGraphics gg, int sx, int sy, int sw, int sh, int totalRows, int visibleRows, int scrollOffset) {
        if (totalRows <= visibleRows || sh <= 8) return;
        gg.fill(sx, sy, sx + sw, sy + sh, 0x448B7352);
        int maxScroll = Math.max(1, totalRows - visibleRows);
        int clamped = Math.max(0, Math.min(maxScroll, scrollOffset));
        int thumbH = Math.max(16, (sh * visibleRows) / totalRows);
        int trackSpan = Math.max(1, sh - thumbH);
        int thumbY = sy + (clamped * trackSpan) / maxScroll;
        gg.fill(sx, thumbY, sx + sw, thumbY + thumbH, 0xCC7A5632);
    }

    private void drawDropHint(GuiGraphics gg, int dx, int dy, int dw, int dh, String hint, int mouseX, int mouseY) {
        // 纯说明文本区域（无按钮底色与边框），仍保留整个右纸页 JEI 拖拽与手抓放入交互
        gg.fill(dx + 2, dy, dx + dw - 2, dy + 1, 0x55A88F63);
        boolean carrying = !this.menu.getCarried().isEmpty() && !(this.menu.getCarried().getItem() instanceof ProgravityPhoneItem);
        boolean hover = carrying && isInRect(mouseX, mouseY, dx, dy, dw, dh);
        int textColor = hover ? 0xFF1F6A4A : 0xFF7A6345;

        List<FormattedCharSequence> lines = new ArrayList<>();
        for (String rawLine : hint.split("\n")) {
            lines.addAll(this.font.split(Component.literal(rawLine), Math.max(40, dw - 4)));
        }
        int lineH = 10;
        int totalH = lines.size() * lineH;
        int startY = dy + 3 + Math.max(0, (dh - 4 - totalH) / 2);
        for (int i = 0; i < lines.size(); i++) {
            FormattedCharSequence line = lines.get(i);
            int tw = this.font.width(line);
            gg.drawString(this.font, line, dx + (dw - tw) / 2, startY + i * lineH, textColor, false);
        }
    }

    private static int brighten(int argb) {
        int a = (argb >>> 24) & 0xFF;
        int r = Math.min(255, ((argb >>> 16) & 0xFF) + 28);
        int g = Math.min(255, ((argb >>> 8) & 0xFF) + 28);
        int b = Math.min(255, (argb & 0xFF) + 28);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private void renderCustomTooltips(GuiGraphics gg, int mouseX, int mouseY) {
        int x = this.leftPos;
        int y = this.topPos;

        if (isSelectedStation()) {
            boolean hoverAlias = aliasInput != null
                && isInRect(mouseX, mouseY, aliasInput.getX(), aliasInput.getY(), aliasInput.getWidth(), aliasInput.getHeight());
            boolean hoverRename = renameBtn != null
                && isInRect(mouseX, mouseY, renameBtn.getX(), renameBtn.getY(), renameBtn.getWidth(), renameBtn.getHeight());
            if (hoverAlias || hoverRename) {
                gg.renderTooltip(
                    this.font,
                    Component.translatable("gui.biocomputer_maid_bridge.phone_station_rename_hint"),
                    mouseX,
                    mouseY
                );
                return;
            }
        }

        if (ModCompat.isCreateLoaded() && isInRect(mouseX, mouseY, x + SCHEMATIC_SLOT_X, y + SCHEMATIC_SLOT_Y, 18, 18)) {
            if (!attachedSchematic.isEmpty()) {
                gg.renderTooltip(this.font, attachedSchematic, mouseX, mouseY);
            } else {
                gg.renderTooltip(this.font, Component.translatable("gui.biocomputer_maid_bridge.slot_schematic_hint"), mouseX, mouseY);
            }
            return;
        }
        if (isInRect(mouseX, mouseY, x + ITEM_SLOT_X, y + ITEM_SLOT_Y, 18, 18)) {
            if (!attachedItem.isEmpty()) {
                gg.renderTooltip(this.font, attachedItem, mouseX, mouseY);
            } else {
                gg.renderTooltip(this.font, Component.translatable("gui.biocomputer_maid_bridge.slot_item_hint"), mouseX, mouseY);
            }
            return;
        }

        // 悬停右下角物品栏标题区 -> 复用完整物品栏操作提示
        if (isInRect(mouseX, mouseY, x + INV_BOX_X + 4, y + INV_BOX_Y + 2, INV_BOX_W - 8, 13)) {
            gg.renderTooltip(this.font, Component.translatable("gui.biocomputer_maid_bridge.phone_player_inv"), mouseX, mouseY);
            return;
        }

        // 悬停左下角剪贴板按钮 -> 展示当前组合好的完整发货清单预览
        if (clipboardToggleBtn != null && clipboardToggleBtn.isMouseOver(mouseX, mouseY)) {
            List<Component> tips = new ArrayList<>();
            tips.add(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_tip_title"));
            List<CartItemRow> merged = buildMergedOrderEntries();
            if (merged.isEmpty()) {
                tips.add(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_tip_empty1"));
                tips.add(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_tip_empty2"));
            } else {
                tips.add(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_tip_count", merged.size()));
                int shown = 0;
                for (CartItemRow row : merged) {
                    if (shown >= 8) {
                        tips.add(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_tip_more", merged.size() - shown));
                        break;
                    }
                    tips.add(Component.literal("§f • " + row.stack.getHoverName().getString() + " §b×" + row.count));
                    shown++;
                }
                tips.add(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_tip_actions"));
            }
            gg.renderComponentTooltip(this.font, tips, mouseX, mouseY);
            return;
        }

        // 剪贴板视图里悬停某个套组 -> 预览套组内部全部物品清单
        if (clipboardOpen) {
            int lx = x + CLIP_LEFT_X + 5;
            int ly = y + CLIP_LEFT_Y + 24;
            int lw = CLIP_LEFT_W - 10;
            int lh = CLIP_LEFT_H - 28;
            if (isInRect(mouseX, mouseY, lx, ly, lw, lh)) {
                int idx = (int) ((mouseY - ly) / 26) + kitListScroll;
                if (idx >= 0 && idx < supplyKits.size()) {
                    SupplyKitData.SupplyKit kit = supplyKits.get(idx);
                    List<Component> tips = new ArrayList<>();
                    tips.add(Component.literal("§e📋 ").append(SupplyKitData.displayNameComponent(kit)));
                    HolderLookup.Provider reg = Minecraft.getInstance().level != null ? Minecraft.getInstance().level.registryAccess() : null;
                    if (kit.items().isEmpty()) {
                        tips.add(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_kit_tip_empty"));
                    } else if (reg != null) {
                        for (SupplyKitData.KitItemEntry e : kit.items()) {
                            ItemStack st = ItemStack.parseOptional(reg, e.stackTag());
                            if (!st.isEmpty()) {
                                tips.add(Component.literal("§f • " + st.getHoverName().getString() + " §b×" + e.count()));
                            }
                        }
                    }
                    tips.add(Component.translatable("gui.biocomputer_maid_bridge.phone.clip_kit_tip_click"));
                    gg.renderComponentTooltip(this.font, tips, mouseX, mouseY);
                }
            }
        }
    }

    private void renderAttachmentSlots(GuiGraphics gg, int x, int y, int mouseX, int mouseY) {
        gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.attach_title"), ATTACH_W - 12), x + ATTACH_X + 6, y + ATTACH_Y + 5, 0xFFFFDF8E, false);

        int nameX = x + SCHEMATIC_SLOT_X + 22;
        int maxSchW = (x + ATTACH_X + ATTACH_W - 6) - nameX;
        int maxItemW = (x + ATTACH_X + ATTACH_W - 43) - nameX;

        // 蓝图槽（仅安装机械动力时显示）
        if (ModCompat.isCreateLoaded()) {
            gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.attach_schematic_label"), 26), x + ATTACH_X + 8, y + SCHEMATIC_SLOT_Y + 5, 0xFFEAD7B7, false);
            int sx = x + SCHEMATIC_SLOT_X;
            int sy = y + SCHEMATIC_SLOT_Y;
            gg.fill(sx, sy, sx + 18, sy + 18, 0xCC1E1813);
            gg.renderOutline(sx, sy, 18, 18, isInRect(mouseX, mouseY, sx, sy, 18, 18) ? 0xFFFFDF8E : 0xFFB88D3E);
            if (!attachedSchematic.isEmpty()) {
                gg.renderItem(attachedSchematic, sx + 1, sy + 1);
                String sName = this.font.plainSubstrByWidth(attachedSchematic.getHoverName().getString(), maxSchW);
                gg.drawString(this.font, sName, nameX, sy + 5, 0xFF9DF0FF, false);
            } else {
                gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.attach_schematic_empty"), maxSchW), nameX, sy + 5, 0xFF8C7E69, false);
            }
        } else {
            gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.attach_standalone_hint"), ATTACH_W - 14), x + ATTACH_X + 8, y + SCHEMATIC_SLOT_Y + 5, 0xFF9E8F78, false);
        }

        // 物品槽
        gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.attach_item_label"), 26), x + ATTACH_X + 8, y + ITEM_SLOT_Y + 5, 0xFFEAD7B7, false);
        int ix = x + ITEM_SLOT_X;
        int iy = y + ITEM_SLOT_Y;
        gg.fill(ix, iy, ix + 18, iy + 18, 0xCC1E1813);
        gg.renderOutline(ix, iy, 18, 18, isInRect(mouseX, mouseY, ix, iy, 18, 18) ? 0xFFFFDF8E : 0xFFB88D3E);
        if (!attachedItem.isEmpty()) {
            gg.renderItem(attachedItem, ix + 1, iy + 1);
            String iName = this.font.plainSubstrByWidth(attachedItem.getHoverName().getString(), Math.max(24, maxItemW));
            gg.drawString(this.font, iName, nameX, iy + 5, 0xFFFFE599, false);
        } else {
            gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.attach_item_empty"), Math.max(24, maxItemW)), nameX, iy + 5, 0xFF8C7E69, false);
        }

        // 第三行小字提示：展示当前已组合的补给单概况
        int totalMerged = buildMergedCartOnlyEntries().size();
        String hintLine = totalMerged > 0
            ? tr("gui.biocomputer_maid_bridge.phone.attach_order_ready", PERSISTENT_CART_KITS.size(), PERSISTENT_CART_ITEMS.size())
            : tr("gui.biocomputer_maid_bridge.phone.attach_order_hint");
        gg.drawString(this.font, this.font.plainSubstrByWidth(hintLine, ATTACH_W - 12), x + ATTACH_X + 6, y + ATTACH_Y + 62, 0xFFB5A68E, false);
    }

    private void renderContactsPanel(GuiGraphics gg, int x, int y, int mouseX, int mouseY) {
        int listX = x + LEFT_COL_X + 5;
        int listY = y + 34;
        int listW = LEFT_COL_W - 10;
        int listH = this.imageHeight - 70;

        if (contacts.isEmpty()) {
            List<FormattedCharSequence> lines = this.font.split(
                Component.translatable(ModCompat.isBiotechLoaded()
                    ? "gui.biocomputer_maid_bridge.phone_no_contacts"
                    : "gui.biocomputer_maid_bridge.phone_no_contacts_standalone"),
                listW - 4
            );
            int ty = listY + 12;
            for (FormattedCharSequence line : lines) {
                gg.drawString(this.font, line, listX + 2, ty, 0xFFC5B397, false);
                ty += 11;
            }
            return;
        }

        int rowH = 30;
        int visibleRows = Math.max(1, listH / rowH);
        for (int i = 0; i < visibleRows && (i + contactScroll) < contacts.size(); i++) {
            int idx = i + contactScroll;
            ProgravityPhoneItem.ContactEntry c = contacts.get(idx);
            PhoneClientHandlers.ContactRuntimeView view = PhoneClientHandlers.getContactView(c.computerKey());
            int unread = PhoneClientHandlers.getUnreadCount(c.computerKey());

            int ry = listY + i * rowH;
            boolean selected = idx == selectedIdx;
            boolean hover = isInRect(mouseX, mouseY, listX, ry, listW, rowH - 2);

            int bg = selected ? 0xCC4A3924 : (hover ? 0xAA382B1D : 0x88241C14);
            gg.fill(listX, ry, listX + listW, ry + rowH - 2, bg);
            int outlineCol = selected
                ? (c.isStation() ? 0xFF4BE6A4 : 0xFFEBC467)
                : (c.isStation() ? 0x883A8A68 : 0x887C5E35);
            gg.renderOutline(listX, ry, listW, rowH - 2, outlineCol);

            int dotColor;
            if (c.isStation()) {
                dotColor = !view.online() ? 0xFF8C8478 : (view.isError() ? 0xFFFFAA33 : 0xFF39E69B);
            } else {
                dotColor = view.online() ? 0xFF42E68F : (view.isError() ? 0xFFFF5555 : 0xFF8C8478);
            }
            gg.fill(listX + 5, ry + 8, listX + 9, ry + 12, dotColor);

            String prefix = c.isStation() ? "⌂ " : "";
            String alias = prefix + displayName(c, view);
            if (this.font.width(alias) > listW - 24) {
                alias = this.font.plainSubstrByWidth(alias, listW - 30) + "…";
            }
            gg.drawString(this.font, alias, listX + 13, ry + 5, selected ? 0xFFFFF4DC : (c.isStation() ? 0xFFD2F5E5 : 0xFFE3D3B8), false);

            String subText;
            if (c.isStation() && view.online()) {
                if (view.combatSupportActiveCount() > 0) {
                    subText = tr("gui.biocomputer_maid_bridge.phone.contact_sub_support", view.idleMaids(), view.totalMaids(), view.combatSupportActiveCount());
                } else if (view.hasWarpUpgrade()) {
                    subText = tr("gui.biocomputer_maid_bridge.phone.contact_sub_warp", view.idleMaids(), view.totalMaids());
                } else {
                    subText = tr("gui.biocomputer_maid_bridge.phone.contact_sub_ws", view.idleMaids(), view.totalMaids(), view.workspaceBoxes().size());
                }
            } else {
                subText = c.coordText();
            }
            if (this.font.width(subText) > listW - 18) {
                subText = this.font.plainSubstrByWidth(subText, listW - 20);
            }
            gg.drawString(this.font, subText, listX + 13, ry + 16, c.isStation() && view.online() ? 0xFF8CD6B4 : 0xFFA6967E, false);

            if (unread > 0) {
                String badge = unread > 9 ? "9+" : String.valueOf(unread);
                int bw = this.font.width(badge) + 5;
                gg.fill(listX + listW - bw - 2, ry + 5, listX + listW - 2, ry + 15, 0xFFD94A4A);
                gg.drawString(this.font, badge, listX + listW - bw, ry + 6, 0xFFFFFFFF, false);
            }
        }
    }

    private void renderChatPanel(GuiGraphics gg, int x, int y, int mouseX, int mouseY) {
        visiblePlayerAiBubbles.clear();
        int rx = x + CHAT_X + 5;
        int ry = y + CHAT_Y + 5;
        int rw = CHAT_W - 10;
        int rh = CHAT_H - 10;

        if (selectedIdx < 0 || selectedIdx >= contacts.size()) {
            gg.drawCenteredString(
                this.font,
                Component.translatable(ModCompat.isBiotechLoaded()
                    ? "gui.biocomputer_maid_bridge.phone_pick_contact"
                    : "gui.biocomputer_maid_bridge.phone_pick_contact_standalone"),
                rx + rw / 2,
                ry + rh / 2 - 4,
                0xFFB5A68E
            );
            return;
        }

        ProgravityPhoneItem.ContactEntry c = contacts.get(selectedIdx);
        PhoneClientHandlers.ContactRuntimeView view = PhoneClientHandlers.getContactView(c.computerKey());

        gg.fill(rx, ry, rx + rw, ry + 15, c.isStation() ? 0x88162C26 : 0x881A2230);
        String header;
        String contactDisplayName = displayName(c, view);
        if (c.isStation()) {
            String stateText;
            if (!view.online()) {
                stateText = tr("gui.biocomputer_maid_bridge.phone.hdr_unloaded");
            } else if (view.isError()) {
                stateText = tr("gui.biocomputer_maid_bridge.phone.hdr_alert");
            } else {
                stateText = tr("gui.biocomputer_maid_bridge.phone.hdr_idle", view.idleMaids(), view.totalMaids());
            }
            String warpTag = view.combatSupportActiveCount() > 0
                ? tr("gui.biocomputer_maid_bridge.phone.hdr_support", view.combatSupportActiveCount())
                : (view.hasWarpUpgrade() ? tr("gui.biocomputer_maid_bridge.phone.hdr_warp") : "");
            String extra = view.online()
                ? (warpTag + tr("gui.biocomputer_maid_bridge.phone.hdr_station_extra", view.queueSize(), view.workspaceBoxes().size(), view.workspaceUnionVolume()))
                : "";
            header = "⌂ " + contactDisplayName + stateText + extra;
            if (this.font.width(header) > rw - 8) {
                header = "⌂ " + contactDisplayName + stateText + warpTag + tr("gui.biocomputer_maid_bridge.phone.hdr_station_compact_ws", view.workspaceBoxes().size());
                if (this.font.width(header) > rw - 8) {
                    header = this.font.plainSubstrByWidth(header, rw - 14) + "…";
                }
            }
        } else {
            String stateText;
            if (view.online()) {
                stateText = tr("gui.biocomputer_maid_bridge.phone.hdr_running");
            } else if (view.isError()) {
                String detail = view.resolvedErrorDetail();
                stateText = (detail == null || detail.isBlank())
                    ? tr("gui.biocomputer_maid_bridge.phone.hdr_error")
                    : tr("gui.biocomputer_maid_bridge.phone.hdr_error_detail", detail);
            } else {
                stateText = tr("gui.biocomputer_maid_bridge.phone.hdr_powered_off");
            }
            header = contactDisplayName + stateText + tr("gui.biocomputer_maid_bridge.phone.hdr_wishes_count", view.registeredWishes().size());
            if (this.font.width(header) > rw - 8) {
                header = contactDisplayName + stateText;
                if (this.font.width(header) > rw - 8) {
                    header = this.font.plainSubstrByWidth(header, rw - 14) + "…";
                }
            }
        }
        gg.drawString(this.font, header, rx + 5, ry + 3, 0xFFF2E6CE, false);

        boolean drawerVisible = !this.aiMode && c.isStation() && view.online() && this.activeStationDrawer != StationDrawerTab.NONE;
        AiAssistantClient.AiDraft aiDraft = this.aiMode ? AiAssistantClient.getDraft(c.contactKey()) : null;
        boolean aiActionBarVisible = this.aiMode && aiDraft != null && aiDraft.readyToApply();
        int activeDrawerH = drawerVisible ? getStationDrawerHeight() : (aiActionBarVisible ? DRAWER_BAR_H : 0);
        int vpTop = ry + 16;
        int vpBottom = ry + rh - 1 - (activeDrawerH > 0 ? (activeDrawerH + 2) : 0);
        this.lastChatVpBottom = vpBottom;
        int vpH = Math.max(20, vpBottom - vpTop);
        int maxBubbleW = (int) (rw * 0.80);

        List<PhoneWishData.ChatMessage> serverMsgs = view.messages();
        List<PhoneWishData.ChatMessage> localAiMsgs = AiAssistantClient.getLocalAiMessages(c.contactKey());
        record ChatDisplayEntry(PhoneWishData.ChatMessage msg, int localAiIndex) {}
        List<ChatDisplayEntry> msgs = new ArrayList<>(serverMsgs.size() + localAiMsgs.size());
        for (PhoneWishData.ChatMessage sm : serverMsgs) {
            msgs.add(new ChatDisplayEntry(sm, -1));
        }
        for (int li = 0; li < localAiMsgs.size(); li++) {
            msgs.add(new ChatDisplayEntry(localAiMsgs.get(li), li));
        }
        msgs.sort(java.util.Comparator.comparingLong(e -> e.msg().gameTime()));
        if (msgs.isEmpty()) {
            Component emptyComp = this.aiMode
                ? Component.translatable(ModCompat.isBiotechLoaded()
                    ? "gui.biocomputer_maid_bridge.phone.empty_ai_biotech"
                    : "gui.biocomputer_maid_bridge.phone.empty_ai_standalone")
                : (c.isStation()
                    ? Component.translatable(ModCompat.isBiotechLoaded()
                        ? "gui.biocomputer_maid_bridge.phone.empty_station_biotech"
                        : "gui.biocomputer_maid_bridge.phone.empty_station_standalone")
                    : Component.translatable("gui.biocomputer_maid_bridge.phone_empty_chat"));
            List<FormattedCharSequence> emptyLines = this.font.split(emptyComp, rw - 12);
            int ty = vpTop + 8;
            for (FormattedCharSequence line : emptyLines) {
                gg.drawString(this.font, line, rx + 6, ty, 0xFF9EAAC0, false);
                ty += 11;
            }
            if (drawerVisible) {
                renderStationDrawerBackdrop(gg, x + CHAT_X + 4, y + CHAT_Y + CHAT_H - activeDrawerH - 2, CHAT_W - 8, activeDrawerH);
            } else if (aiActionBarVisible) {
                renderAiActionBarBackdrop(gg, x + CHAT_X + 4, y + CHAT_Y + CHAT_H - activeDrawerH - 2, CHAT_W - 8, activeDrawerH);
            }
            return;
        }

        List<Integer> heights = new ArrayList<>(msgs.size());
        List<List<FormattedCharSequence>> wrappedSenderAll = new ArrayList<>(msgs.size());
        List<List<FormattedCharSequence>> wrappedAll = new ArrayList<>(msgs.size());
        List<List<FormattedCharSequence>> wrappedAttachAll = new ArrayList<>(msgs.size());
        int totalH = 6;
        for (ChatDisplayEntry entry : msgs) {
            PhoneWishData.ChatMessage m = entry.msg();
            List<FormattedCharSequence> senderLines = m.fromPlayer()
                ? List.of()
                : this.font.split(m.resolvedSenderComponent(), maxBubbleW - 12);
            List<FormattedCharSequence> lines = this.font.split(m.resolvedTextComponent(), maxBubbleW - 12);
            List<FormattedCharSequence> attachLines = !m.hasAttachment()
                ? List.of()
                : this.font.split(m.resolvedAttachComponent(), maxBubbleW - 12);
            wrappedSenderAll.add(senderLines);
            wrappedAll.add(lines);
            wrappedAttachAll.add(attachLines);
            int bh = 8 + lines.size() * 10 + senderLines.size() * 10 + attachLines.size() * 10;
            heights.add(bh);
            totalH += bh + 4;
        }

        int maxScroll = Math.max(0, totalH - vpH);
        if (chatScroll > maxScroll) chatScroll = maxScroll;
        if (chatScroll < 0) chatScroll = 0;

        gg.enableScissor(rx, vpTop, rx + rw, vpBottom);
        int curY = vpTop + 3 - chatScroll;

        for (int i = 0; i < msgs.size(); i++) {
            ChatDisplayEntry entry = msgs.get(i);
            PhoneWishData.ChatMessage m = entry.msg();
            List<FormattedCharSequence> senderLines = wrappedSenderAll.get(i);
            List<FormattedCharSequence> lines = wrappedAll.get(i);
            List<FormattedCharSequence> attachLines = wrappedAttachAll.get(i);
            int bh = heights.get(i);

            int textW = 0;
            for (FormattedCharSequence sl : senderLines) textW = Math.max(textW, this.font.width(sl));
            for (FormattedCharSequence l : lines) textW = Math.max(textW, this.font.width(l));
            for (FormattedCharSequence al : attachLines) textW = Math.max(textW, this.font.width(al));

            int bw = Math.min(maxBubbleW, Math.max(52, textW + 14));
            int bx = m.fromPlayer() ? (rx + rw - bw - 4) : (rx + 4);

            if (curY + bh >= vpTop && curY <= vpBottom) {
                boolean clickablePlayerAi = this.aiMode && m.fromPlayer() && entry.localAiIndex() >= 0;
                int hitTop = Math.max(curY, vpTop);
                int hitBottom = Math.min(curY + bh, vpBottom);
                boolean hoveredBubble = clickablePlayerAi && hitBottom > hitTop
                    && isInRect(mouseX, mouseY, bx, hitTop, bw, hitBottom - hitTop);
                boolean selectedForRecall = clickablePlayerAi
                    && this.recallPopupLocalIdx == entry.localAiIndex()
                    && c.contactKey().equals(this.recallPopupContactKey);

                if (clickablePlayerAi && hitBottom > hitTop) {
                    visiblePlayerAiBubbles.add(new AiBubbleHit(bx, hitTop, bw, hitBottom - hitTop, entry.localAiIndex(), m.text()));
                }

                int fill = m.fromPlayer() ? 0xDD1C4E4C : (m.isError() ? 0xDD3D1E1E : 0xDD2E251B);
                int border = (hoveredBubble || selectedForRecall)
                    ? 0xFFFFFFFF
                    : (m.fromPlayer() ? 0xFF42C5B4 : (m.isError() ? 0xFFE65C5C : 0xFFD4A64A));
                gg.fill(bx, curY, bx + bw, curY + bh, fill);
                gg.renderOutline(bx, curY, bw, bh, border);

                int ty = curY + 4;
                for (FormattedCharSequence sl : senderLines) {
                    gg.drawString(this.font, sl, bx + 6, ty, m.isError() ? 0xFFFF8888 : 0xFFFFD878, false);
                    ty += 10;
                }
                for (FormattedCharSequence l : lines) {
                    gg.drawString(this.font, l, bx + 6, ty, m.isError() ? 0xFFFFE0E0 : 0xFFF5F7FB, false);
                    ty += 10;
                }
                for (FormattedCharSequence al : attachLines) {
                    gg.drawString(this.font, al, bx + 6, ty, 0xFFA5F0E3, false);
                    ty += 10;
                }
            }
            curY += bh + 4;
        }
        gg.disableScissor();

        if (drawerVisible) {
            renderStationDrawerBackdrop(gg, x + CHAT_X + 4, y + CHAT_Y + CHAT_H - activeDrawerH - 2, CHAT_W - 8, activeDrawerH);
        } else if (aiActionBarVisible) {
            renderAiActionBarBackdrop(gg, x + CHAT_X + 4, y + CHAT_Y + CHAT_H - activeDrawerH - 2, CHAT_W - 8, activeDrawerH);
        }
    }

    private void renderAiActionBarBackdrop(GuiGraphics gg, int dx, int dy, int dw, int dh) {
        gg.fill(dx, dy, dx + dw, dy + dh, 0xEE18283A);
        gg.renderOutline(dx, dy, dw, dh, 0xFF4AD0FF);
    }

    private void renderAiBarHeader(GuiGraphics gg, int x, int y) {
        int bx = x + BAR_X + 8;
        int by = y + BAR_Y + 9;
        String status;
        if (AiAssistantClient.isBusy()) {
            status = "§e⏳ " + AiAssistantClient.getBusyStatus();
        } else {
            ProgravityPhoneItem.ContactEntry sel = getSelectedContact();
            String target = tr((sel != null && sel.isStation())
                ? "gui.biocomputer_maid_bridge.phone.ai_target_station"
                : "gui.biocomputer_maid_bridge.phone.ai_target_biocomputer");
            status = tr("gui.biocomputer_maid_bridge.phone.ai_bar_status", target, AiClientConfig.getModel());
        }
        String clipped = this.font.plainSubstrByWidth(status, BAR_W - 94);
        gg.drawString(this.font, clipped, bx, by, 0xFFE6EEF8, false);
    }

    private void renderAiComposerView(GuiGraphics gg, int x, int y) {
        BrassUiHelper.drawConsole(gg, x + RIGHT_AREA_X, y + RIGHT_AREA_Y, RIGHT_AREA_W, RIGHT_AREA_H);
        int px = x + RIGHT_AREA_X + 10;
        int py = y + RIGHT_AREA_Y + 8;
        int pw = RIGHT_AREA_W - 20;

        ProgravityPhoneItem.ContactEntry sel = getSelectedContact();
        String target = tr((sel != null && sel.isStation())
            ? "gui.biocomputer_maid_bridge.phone.ai_target_station"
            : "gui.biocomputer_maid_bridge.phone.ai_target_biocomputer");
        String title = this.aiRevisionBase != null
            ? tr("gui.biocomputer_maid_bridge.phone.ai_composer_title_revise", target)
            : tr("gui.biocomputer_maid_bridge.phone.ai_composer_title_new", target);
        gg.drawString(this.font, this.font.plainSubstrByWidth(title, pw - 62), px, py + 4, 0xFFFFDF8E, false);
        gg.fill(px, py + 20, px + pw, py + 21, 0x664AD0FF);

        // 附件摘要提示行（位于多行编辑框下方、左侧）
        List<String> attachParts = new ArrayList<>();
        if (attachUseSelection && hasCompleteSel && selPosA != null && selPosB != null) {
            int sx = Math.abs(selPosB.getX() - selPosA.getX()) + 1;
            int sy = Math.abs(selPosB.getY() - selPosA.getY()) + 1;
            int sz = Math.abs(selPosB.getZ() - selPosA.getZ()) + 1;
            attachParts.add(tr("gui.biocomputer_maid_bridge.phone.ai_ctx_sel", sx, sy, sz));
        } else {
            attachParts.add(tr("gui.biocomputer_maid_bridge.phone.ai_ctx_feet"));
        }
        if (!attachedSchematic.isEmpty()) {
            attachParts.add(tr("gui.biocomputer_maid_bridge.phone.ai_ctx_schematic", attachedSchematic.getHoverName().getString()));
        }
        if (!attachedItem.isEmpty()) {
            attachParts.add(tr("gui.biocomputer_maid_bridge.phone.ai_ctx_item", attachedItem.getHoverName().getString()));
        }
        String attachLine = tr("gui.biocomputer_maid_bridge.phone.ai_ctx_line", String.join(" · ", attachParts));
        gg.drawString(this.font, this.font.plainSubstrByWidth(attachLine, pw - 92), px, py + 184, 0xFFB5C4D8, false);

        // 底部快捷键与字数提示
        int len = this.aiPromptBox != null ? this.aiPromptBox.getValue().length() : this.aiPromptDraft.length();
        String tip = tr("gui.biocomputer_maid_bridge.phone.ai_composer_footer", len);
        gg.drawString(this.font, this.font.plainSubstrByWidth(tip, pw), px, py + 226, 0xFF7D8A9E, false);
    }

    private void renderDeleteConfirmView(GuiGraphics gg, int x, int y) {
        BrassUiHelper.drawConsole(gg, x + RIGHT_AREA_X, y + RIGHT_AREA_Y, RIGHT_AREA_W, RIGHT_AREA_H);
        int cx = x + RIGHT_AREA_X + RIGHT_AREA_W / 2;
        int cy = y + RIGHT_AREA_Y + 52;
        String name = (pendingDeleteContactIdx >= 0 && pendingDeleteContactIdx < contacts.size())
            ? displayName(contacts.get(pendingDeleteContactIdx))
            : "";
        gg.drawCenteredString(this.font, Component.translatable("gui.biocomputer_maid_bridge.phone.delete_confirm_header"), cx, cy, 0xFFFF7A7A);
        gg.drawCenteredString(this.font, Component.translatable("gui.biocomputer_maid_bridge.delete_confirm_title", name), cx, cy + 20, 0xFFF2E6CE);
        int noteY = cy + 36;
        for (FormattedCharSequence line : this.font.split(Component.translatable("gui.biocomputer_maid_bridge.phone.delete_confirm_note"), RIGHT_AREA_W - 44)) {
            gg.drawCenteredString(this.font, line, cx, noteY, 0xFF9EAAC0);
            noteY += 10;
        }
    }

    private void renderAiHelpView(GuiGraphics gg, int x, int y) {
        BrassUiHelper.drawConsole(gg, x + RIGHT_AREA_X, y + RIGHT_AREA_Y, RIGHT_AREA_W, RIGHT_AREA_H);
        int px = x + RIGHT_AREA_X + 10;
        int py = y + RIGHT_AREA_Y + 8;
        int pw = RIGHT_AREA_W - 20;

        gg.drawString(this.font, this.font.plainSubstrByWidth("§b? " + tr("gui.biocomputer_maid_bridge.ai_help_title"), pw - 46), px, py + 4, 0xFF9EE8FF, false);
        gg.fill(px, py + 20, px + pw, py + 21, 0x664AA6D4);
        gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.ai_help_intro"), pw), px, py + 28, 0xFFD9C7A7, false);

        gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.ai_help_note1"), pw - 4), px + 2, py + 73, 0xFFA8B4C4, false);
        gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.ai_help_note2"), pw - 4), px + 2, py + 115, 0xFFA8B4C4, false);
        if (ModCompat.isBiotechLoaded()) {
            gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.ai_help_note3"), pw - 4), px + 2, py + 157, 0xFFA8B4C4, false);
        }
    }

    private void renderAiSettingsView(GuiGraphics gg, int x, int y) {
        BrassUiHelper.drawConsole(gg, x + RIGHT_AREA_X, y + RIGHT_AREA_Y, RIGHT_AREA_W, RIGHT_AREA_H);
        int px = x + RIGHT_AREA_X + 10;
        int py = y + RIGHT_AREA_Y + 8;
        int pw = RIGHT_AREA_W - 20;

        gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.ai_settings_title"), pw - 44), px, py + 4, 0xFFFFDF8E, false);
        gg.fill(px, py + 20, px + pw, py + 21, 0x66D4A64A);

        gg.drawString(this.font, "Base URL", px, py + 31, 0xFFD9C7A7, false);
        gg.drawString(this.font, "Model", px, py + 57, 0xFFD9C7A7, false);
        gg.drawString(this.font, "API Key", px, py + 83, 0xFFD9C7A7, false);

        int msgY = py + 162;
        if (!this.aiSettingsFeedback.isBlank()) {
            gg.drawString(this.font, this.font.plainSubstrByWidth(this.aiSettingsFeedback, pw), px, msgY, 0xFF8CFF9E, false);
            msgY += 13;
        }
        String testSt = AiAssistantClient.getLastTestStatus();
        if (!testSt.isBlank()) {
            gg.drawString(this.font, this.font.plainSubstrByWidth(testSt, pw), px, msgY, AiAssistantClient.isLastTestOk() ? 0xFF8CFF9E : 0xFFFF8A8A, false);
            msgY += 13;
        }
        String keySourceHint = AiClientConfig.isApiKeyFromEnv()
            ? tr("gui.biocomputer_maid_bridge.phone.ai_key_src_env", AiClientConfig.ENV_API_KEY)
            : tr("gui.biocomputer_maid_bridge.phone.ai_key_src_file", AiClientConfig.getSecretFileDisplayPath());
        gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.ai_key_current", AiClientConfig.maskedApiKey(), keySourceHint), pw), px, py + 204, 0xFF9EAAC0, false);
        gg.drawString(this.font, this.font.plainSubstrByWidth(tr("gui.biocomputer_maid_bridge.phone.ai_key_security_note"), pw), px, py + 218, 0xFF7D8A9E, false);
    }

    private void renderStationDrawerBackdrop(GuiGraphics gg, int dx, int dy, int dw, int dh) {
        int bg = this.activeStationDrawer == StationDrawerTab.WORKSPACE ? 0xEE183328 : 0xEE2B2219;
        int border = this.activeStationDrawer == StationDrawerTab.WORKSPACE ? 0xFF4BE6A4 : 0xFFEBC467;
        gg.fill(dx, dy, dx + dw, dy + dh, bg);
        gg.renderOutline(dx, dy, dw, dh, border);
    }

    private static boolean isInRect(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    @Override
    public void removed() {
        this.aiKeyRevealed = false;
        super.removed();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
