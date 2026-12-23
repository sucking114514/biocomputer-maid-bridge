package com.biofrontier.maidbridge.client;

import com.biofrontier.maidbridge.phone.PhoneSyncPayloads;
import com.biofrontier.maidbridge.phone.PhoneWishData;
import com.biofrontier.maidbridge.phone.ProgravityPhoneItem;
import com.biofrontier.maidbridge.phone.ProgravityPhoneMenu;
import com.biofrontier.maidbridge.phone.SupplyKitData;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.renderer.Rect2i;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.network.chat.Component;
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
import java.util.LinkedHashMap;
import java.util.List;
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
    private static final ResourceLocation SPRITE_WORKSPACE = ResourceLocation.fromNamespaceAndPath("create_biotech", "biocomputing/brass/workspace");
    private static final ResourceLocation SPRITE_PALETTE = ResourceLocation.fromNamespaceAndPath("create_biotech", "biocomputing/brass/palette");
    private static final ResourceLocation SPRITE_CONSOLE = ResourceLocation.fromNamespaceAndPath("create_biotech", "biocomputing/brass/console");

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
    private boolean selectModeOn = false;
    private boolean hasCompleteSel = false;
    private BlockPos selPosA = null;
    private BlockPos selPosB = null;
    private int contactScroll = 0;
    private int chatScroll = 0;
    private int wishPage = 0;

    // 两个幽灵附件槽状态
    private boolean attachUseSelection = true;
    private ItemStack attachedSchematic = ItemStack.EMPTY;
    private int attachedSchematicInvSlot = -1;
    private ItemStack attachedItem = ItemStack.EMPTY;

    // Create 剪贴板补给单 / 套组管理器状态（同会话持久化保留，关屏再开不丢购物车！）
    private static final List<CartKitRow> PERSISTENT_CART_KITS = new ArrayList<>();
    private static final List<CartItemRow> PERSISTENT_CART_ITEMS = new ArrayList<>();

    private boolean clipboardOpen = false;
    private boolean editingKitMode = false;
    private String editingKitId = "";
    private final List<CartItemRow> editingKitItems = new ArrayList<>();
    private int kitListScroll = 0;
    private int rightListScroll = 0;

    private EditBox aliasInput;
    private EditBox wishInput;
    private EditBox kitNameInput;
    private Button clipboardToggleBtn;
    private ItemStack clipboardIconCache = ItemStack.EMPTY;
    private int statusPollTicks = 0;
    private boolean lastSelectedOffline = false;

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
            this.selectModeOn = meta.selectMode();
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
            this.selectModeOn = !phone.isEmpty() && ProgravityPhoneItem.isSelectMode(phone);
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
        String prevWish = this.wishInput != null ? this.wishInput.getValue() : "";
        boolean wishFocused = this.wishInput != null && this.wishInput.isFocused();
        boolean aliasFocused = this.aliasInput != null && this.aliasInput.isFocused();
        String prevAlias = this.aliasInput != null ? this.aliasInput.getValue() : "";
        String prevKitName = this.kitNameInput != null ? this.kitNameInput.getValue() : "";
        boolean kitNameFocused = this.kitNameInput != null && this.kitNameInput.isFocused();

        this.clearWidgets();
        this.wishInput = null;
        this.kitNameInput = null;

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
        ).bounds(rightEdge - 48, topBtnY, 48, 16).build());
        rightEdge -= 52;

        this.addRenderableWidget(Button.builder(
            Component.translatable(selectModeOn ? "gui.biocomputer_maid_bridge.phone_sel_on" : "gui.biocomputer_maid_bridge.phone_sel_off"),
            b -> PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneContactActionPayload(
                PhoneSyncPayloads.ContactAction.TOGGLE_SELECT_MODE, 0, ""))
        ).bounds(rightEdge - 62, topBtnY, 62, 16).build());

        // 左栏底部：改名 + 删好友
        int bottomLeftY = y + this.imageHeight - 30;
        int aliasW = LEFT_COL_W - 60;
        this.aliasInput = new EditBox(this.font, x + LEFT_COL_X + 5, bottomLeftY, aliasW, 16, Component.literal("Alias"));
        this.aliasInput.setMaxLength(24);
        if (aliasFocused) {
            this.aliasInput.setValue(prevAlias);
            this.aliasInput.setFocused(true);
        } else if (selectedIdx >= 0 && selectedIdx < contacts.size()) {
            this.aliasInput.setValue(contacts.get(selectedIdx).alias());
        }
        this.addRenderableWidget(this.aliasInput);

        boolean hasContact = selectedIdx >= 0 && selectedIdx < contacts.size();
        boolean lockedOffline = isSelectedComputerOffline();
        this.lastSelectedOffline = lockedOffline;
        if (lockedOffline && this.clipboardOpen) {
            this.clipboardOpen = false;
            this.editingKitMode = false;
        }
        boolean canOperateRight = hasContact && !lockedOffline;
        Button renameBtn = this.addRenderableWidget(Button.builder(
            Component.translatable("gui.biocomputer_maid_bridge.phone_rename"),
            b -> {
                if (selectedIdx >= 0 && selectedIdx < contacts.size()) {
                    PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneContactActionPayload(
                        PhoneSyncPayloads.ContactAction.RENAME_CONTACT, selectedIdx, aliasInput.getValue()
                    ));
                }
            }
        ).bounds(x + LEFT_COL_X + 5 + aliasW + 3, bottomLeftY, 28, 16).build());

        Button removeBtn = this.addRenderableWidget(Button.builder(
            Component.literal("删"),
            b -> {
                if (selectedIdx >= 0 && selectedIdx < contacts.size()) {
                    PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneContactActionPayload(
                        PhoneSyncPayloads.ContactAction.REMOVE_CONTACT, selectedIdx, ""
                    ));
                }
            }
        ).bounds(x + LEFT_COL_X + 5 + aliasW + 33, bottomLeftY, 18, 16).build());
        this.aliasInput.active = hasContact;
        renameBtn.active = hasContact;
        removeBtn.active = hasContact;

        // ==================== 右上方双视图控件 ====================
        if (!clipboardOpen) {
            // 【聊天视图】右中愿望发射台
            int bx = x + BAR_X + 6;
            int bw = BAR_W - 12;

            rebuildQuickWishBar(bx, y + BAR_Y + 6, bw, canOperateRight);

            int posBtnW = 94;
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
        } else {
            // 【Create 剪贴板补给单 / 套组管理器视图】
            int lx = x + CLIP_LEFT_X;
            int ly = y + CLIP_LEFT_Y;
            this.addRenderableWidget(Button.builder(Component.literal("+新建"), b -> startNewKitEdit())
                .bounds(lx + CLIP_LEFT_W - 42, ly + 4, 38, 15).build());

            int rx = x + CLIP_RIGHT_X;
            int ry = y + CLIP_RIGHT_Y;
            if (!editingKitMode) {
                this.addRenderableWidget(Button.builder(Component.literal("返回"), b -> {
                    this.clipboardOpen = false;
                    rebuildControls();
                }).bounds(rx + CLIP_RIGHT_W - 34, ry + 4, 30, 15).build());

                this.addRenderableWidget(Button.builder(Component.literal("清空"), b -> {
                    PERSISTENT_CART_KITS.clear();
                    PERSISTENT_CART_ITEMS.clear();
                    rebuildControls();
                }).bounds(rx + CLIP_RIGHT_W - 68, ry + 4, 32, 15).build());

                Button saveAsKitBtn = this.addRenderableWidget(Button.builder(Component.literal("存套组"), b -> saveCartAsNewKit())
                    .bounds(rx + CLIP_RIGHT_W - 110, ry + 4, 40, 15).build());
                saveAsKitBtn.active = hasAnyCartEntries();
            } else {
                this.kitNameInput = new EditBox(this.font, rx + 6, ry + 4, CLIP_RIGHT_W - 84, 15, Component.literal("KitName"));
                this.kitNameInput.setMaxLength(20);
                this.kitNameInput.setHint(Component.literal("输入套组名称…"));
                if (kitNameFocused || !prevKitName.isEmpty()) {
                    this.kitNameInput.setValue(prevKitName);
                    this.kitNameInput.setFocused(kitNameFocused);
                }
                this.addRenderableWidget(this.kitNameInput);

                this.addRenderableWidget(Button.builder(Component.literal("保存"), b -> commitEditingKit())
                    .bounds(rx + CLIP_RIGHT_W - 74, ry + 4, 34, 15).build());

                this.addRenderableWidget(Button.builder(Component.literal("取消"), b -> {
                    this.editingKitMode = false;
                    this.rightListScroll = 0;
                    rebuildControls();
                }).bounds(rx + CLIP_RIGHT_W - 38, ry + 4, 34, 15).build());
            }
        }

        // ==================== 左下附件区常驻控件 ====================
        // 物品槽右侧的「+加单」按钮：把当前单件物品一键追加到剪贴板补给单
        Button addSingleToCartBtn = this.addRenderableWidget(Button.builder(Component.literal("+加单"), b -> {
            if (!attachedItem.isEmpty()) {
                addItemToList(PERSISTENT_CART_ITEMS, attachedItem, DEFAULT_ADD_COUNT);
                attachedItem = ItemStack.EMPTY;
                rebuildControls();
            }
        }).bounds(x + ATTACH_X + ATTACH_W - 36, y + ITEM_SLOT_Y + 1, 31, 16).build());
        addSingleToCartBtn.active = canOperateRight && !attachedItem.isEmpty();

        // 底部整行：Create 剪贴板补给单 / 套组切换按钮（左侧预留空间渲染剪贴板图标）
        this.clipboardToggleBtn = this.addRenderableWidget(Button.builder(
            Component.literal("    " + getClipboardButtonLabel()),
            b -> {
                this.clipboardOpen = !this.clipboardOpen;
                this.editingKitMode = false;
                rebuildControls();
            }
        ).bounds(x + ATTACH_X + 6, y + ATTACH_Y + 75, ATTACH_W - 12, 18).build());
        this.clipboardToggleBtn.active = canOperateRight;
    }

    private boolean isSelectedComputerOffline() {
        if (selectedIdx < 0 || selectedIdx >= contacts.size()) return false;
        ProgravityPhoneItem.ContactEntry c = contacts.get(selectedIdx);
        return !PhoneClientHandlers.getContactView(c.computerKey()).online();
    }

    private String getClipboardButtonLabel() {
        if (clipboardOpen) return "返回聊天";
        int totalKinds = buildMergedOrderEntries().size();
        if (totalKinds > 0) {
            return "补给单(" + totalKinds + "种)";
        }
        return "补给单/套组";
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
        return Component.literal("§7脚下坐标");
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
            this.kitNameInput.setValue("自定义套组 #" + (supplyKits.size() + 1));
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
            this.kitNameInput.setValue(kit.name());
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
            this.kitNameInput.setValue("组合套组 #" + (supplyKits.size() + 1));
            this.kitNameInput.setFocused(true);
        }
    }

    private void commitEditingKit() {
        if (Minecraft.getInstance().level == null) return;
        String name = this.kitNameInput != null ? this.kitNameInput.getValue().trim() : "";
        if (name.isBlank()) name = "未命名套组";
        HolderLookup.Provider reg = Minecraft.getInstance().level.registryAccess();
        List<SupplyKitData.KitItemEntry> entries = new ArrayList<>();
        for (CartItemRow row : editingKitItems) {
            var saved = row.stack.copyWithCount(1).saveOptional(reg);
            if (saved instanceof CompoundTag ct && !ct.isEmpty()) {
                entries.add(new SupplyKitData.KitItemEntry(ct, row.count));
            }
        }
        SupplyKitData.SupplyKit kit = new SupplyKitData.SupplyKit(editingKitId, name, entries);
        PacketDistributor.sendToServer(new PhoneSyncPayloads.SupplyKitActionPayload(
            PhoneSyncPayloads.KitAction.SAVE_KIT, kit.id(), kit.toTag()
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
        String wishName = rawName == null ? "" : rawName.trim();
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

    private String buildCartBubbleSummary(int kinds, int totalPieces) {
        List<String> tags = new ArrayList<>();
        for (CartKitRow kr : PERSISTENT_CART_KITS) {
            SupplyKitData.SupplyKit k = findKitById(kr.kitId);
            if (k != null) tags.add(k.name() + "×" + kr.copies);
        }
        if (!PERSISTENT_CART_ITEMS.isEmpty() || !attachedItem.isEmpty()) {
            int singleCount = PERSISTENT_CART_ITEMS.size() + (attachedItem.isEmpty() ? 0 : 1);
            tags.add(singleCount + "种单件");
        }
        String head = tags.isEmpty() ? ("补给单 " + kinds + "种") : String.join("+", tags);
        if (head.length() > 26) head = head.substring(0, 25) + "…";
        return "📋 " + head + " (共" + totalPieces + "件)";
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
        boolean aliasTyping = aliasInput != null && aliasInput.isFocused();
        boolean otherTyping = (wishInput != null && wishInput.isFocused())
            || (kitNameInput != null && kitNameInput.isFocused());
        if (offlineChanged ? !aliasTyping : (!aliasTyping && !otherTyping)) {
            rebuildControls();
        }
    }

    @Override
    protected void containerTick() {
        super.containerTick();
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
        } else {
            addItemToList(PERSISTENT_CART_ITEMS, stack, DEFAULT_ADD_COUNT);
            rebuildControls();
        }
    }

    // ==================== 键盘 / 槽位 / 鼠标交互 ====================

    @Override
    public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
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
            || (this.aliasInput != null && this.aliasInput.isFocused())
            || (this.kitNameInput != null && this.kitNameInput.isFocused());
        if (anyEditFocused) {
            if (keyCode == 256) {
                return super.keyPressed(keyCode, scanCode, modifiers);
            }
            if (this.wishInput != null && this.wishInput.isFocused() && this.wishInput.keyPressed(keyCode, scanCode, modifiers)) {
                return true;
            }
            if (this.aliasInput != null && this.aliasInput.isFocused() && this.aliasInput.keyPressed(keyCode, scanCode, modifiers)) {
                return true;
            }
            if (this.kitNameInput != null && this.kitNameInput.isFocused() && this.kitNameInput.keyPressed(keyCode, scanCode, modifiers)) {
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
            if (PhoneSyncPayloads.isCreateSchematic(st)) {
                this.attachedSchematic = st.copyWithCount(1);
                this.attachedSchematicInvSlot = slot.getContainerSlot();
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

        // 0. 右键点击左下角剪贴板按钮 -> 快捷一键清空补给单
        if (button == 1 && clipboardToggleBtn != null && clipboardToggleBtn.isMouseOver(mouseX, mouseY)) {
            PERSISTENT_CART_KITS.clear();
            PERSISTENT_CART_ITEMS.clear();
            rebuildControls();
            return true;
        }

        // 1. 「蓝图」幽灵附件槽点击
        if (isInRect(mouseX, mouseY, x + SCHEMATIC_SLOT_X, y + SCHEMATIC_SLOT_Y, 18, 18)) {
            if (button == 1) {
                this.attachedSchematic = ItemStack.EMPTY;
                this.attachedSchematicInvSlot = -1;
            } else if (button == 0) {
                ItemStack carried = this.menu.getCarried();
                if (!carried.isEmpty() && PhoneSyncPayloads.isCreateSchematic(carried)) {
                    this.attachedSchematic = carried.copyWithCount(1);
                    this.attachedSchematicInvSlot = -1;
                } else if (carried.isEmpty()) {
                    this.attachedSchematic = ItemStack.EMPTY;
                    this.attachedSchematicInvSlot = -1;
                }
            }
            return true;
        }

        // 2. 「物品」幽灵附件槽点击
        if (isInRect(mouseX, mouseY, x + ITEM_SLOT_X, y + ITEM_SLOT_Y, 18, 18)) {
            if (button == 1) {
                this.attachedItem = ItemStack.EMPTY;
                rebuildControls();
            } else if (button == 0) {
                ItemStack carried = this.menu.getCarried();
                if (!carried.isEmpty() && !(carried.getItem() instanceof ProgravityPhoneItem)) {
                    this.attachedItem = carried.copyWithCount(1);
                    rebuildControls();
                } else if (carried.isEmpty()) {
                    this.attachedItem = ItemStack.EMPTY;
                    rebuildControls();
                }
            }
            return true;
        }

        // 3. 剪贴板视图内部点击（套组库操作 / 清单增减 / 拖放区）
        if (clipboardOpen && handleClipboardClick(x, y, mouseX, mouseY, button)) {
            return true;
        }

        // 4. 左侧联系人列表点击
        if (button == 0) {
            int listX = x + LEFT_COL_X + 5;
            int listY = y + 34;
            int listW = LEFT_COL_W - 10;
            int listH = this.imageHeight - 70;
            if (isInRect(mouseX, mouseY, listX, listY, listW, listH)) {
                int rowH = 30;
                int row = (int) ((mouseY - listY) / rowH) + contactScroll;
                if (row >= 0 && row < contacts.size()) {
                    this.selectedIdx = row;
                    this.wishPage = 0;
                    PhoneClientHandlers.clearUnread(contacts.get(row).computerKey());
                    PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneContactActionPayload(
                        PhoneSyncPayloads.ContactAction.SELECT_CONTACT, row, ""
                    ));
                    rebuildControls();
                    scrollToBottom();
                    return true;
                }
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    private boolean handleClipboardClick(int x, int y, double mouseX, double mouseY, int button) {
        // 左侧套组列表（+ / 编 / ×）
        int lx = x + CLIP_LEFT_X + 5;
        int ly = y + CLIP_LEFT_Y + 24;
        int lw = CLIP_LEFT_W - 10;
        int lh = CLIP_LEFT_H - 28;
        int leftRowH = 26;
        int leftVisible = Math.max(1, lh / leftRowH);
        int leftRowW = supplyKits.size() > leftVisible ? (lw - 5) : lw;
        if (button == 0 && isInRect(mouseX, mouseY, lx, ly, lw, lh)) {
            int idx = (int) ((mouseY - ly) / leftRowH) + kitListScroll;
            if (idx >= 0 && idx < supplyKits.size()) {
                SupplyKitData.SupplyKit kit = supplyKits.get(idx);
                int ry = ly + (idx - kitListScroll) * leftRowH;
                int bxDel = lx + leftRowW - 15;
                int bxEdit = bxDel - 17;
                int bxAdd = bxEdit - 17;

                if (isInRect(mouseX, mouseY, bxDel, ry + 5, 14, 15)) {
                    PacketDistributor.sendToServer(new PhoneSyncPayloads.SupplyKitActionPayload(
                        PhoneSyncPayloads.KitAction.DELETE_KIT, kit.id(), new CompoundTag()
                    ));
                    PERSISTENT_CART_KITS.removeIf(r -> r.kitId.equals(kit.id()));
                    if (editingKitMode && editingKitId.equals(kit.id())) {
                        editingKitMode = false;
                    }
                    rebuildControls();
                    return true;
                }
                if (isInRect(mouseX, mouseY, bxEdit, ry + 5, 15, 15)) {
                    startEditExistingKit(kit);
                    return true;
                }
                if (isInRect(mouseX, mouseY, bxAdd, ry + 5, 15, 15) || mouseX < bxAdd) {
                    addKitCopyToCart(kit.id());
                    if (editingKitMode) editingKitMode = false;
                    rebuildControls();
                    return true;
                }
            }
            return true;
        }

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

        // 右侧列表区域（- / + / × 按钮 或 手抓物品直接放进列表）
        int listY = y + CLIP_RIGHT_Y + 24;
        int listH = dropY - listY - 4;
        if (isInRect(mouseX, mouseY, rx, listY, rw, listH)) {
            ItemStack carried = this.menu.getCarried();
            if (button == 0 && !carried.isEmpty() && !(carried.getItem() instanceof ProgravityPhoneItem)) {
                addClipboardItemFromExternal(carried);
                return true;
            }
            int rowH = 22;
            int visibleRows = Math.max(1, listH / rowH);
            int totalRows = editingKitMode ? editingKitItems.size() : (PERSISTENT_CART_KITS.size() + PERSISTENT_CART_ITEMS.size());
            int effectiveRw = totalRows > visibleRows ? (rw - 5) : rw;
            int idx = (int) ((mouseY - listY) / rowH) + rightListScroll;
            int step = Screen.hasShiftDown() ? 16 : 1;

            int bxDel = rx + effectiveRw - 15;
            int bxPlus = bxDel - 16;
            int bxMinus = bxPlus - 34;

            if (editingKitMode) {
                if (idx >= 0 && idx < editingKitItems.size()) {
                    CartItemRow row = editingKitItems.get(idx);
                    if (button == 1 || isInRect(mouseX, mouseY, bxDel, listY + (idx - rightListScroll) * rowH + 3, 14, 15)) {
                        editingKitItems.remove(idx);
                        return true;
                    }
                    if (isInRect(mouseX, mouseY, bxPlus, listY + (idx - rightListScroll) * rowH + 3, 14, 15)) {
                        row.count = Math.min(999, row.count + step);
                        return true;
                    }
                    if (isInRect(mouseX, mouseY, bxMinus, listY + (idx - rightListScroll) * rowH + 3, 14, 15)) {
                        row.count = Math.max(1, row.count - step);
                        return true;
                    }
                }
            } else {
                int kitCount = PERSISTENT_CART_KITS.size();
                if (idx >= 0 && idx < kitCount) {
                    CartKitRow kr = PERSISTENT_CART_KITS.get(idx);
                    if (button == 1 || isInRect(mouseX, mouseY, bxDel, listY + (idx - rightListScroll) * rowH + 3, 14, 15)) {
                        PERSISTENT_CART_KITS.remove(idx);
                        rebuildControls();
                        return true;
                    }
                    if (isInRect(mouseX, mouseY, bxPlus, listY + (idx - rightListScroll) * rowH + 3, 14, 15)) {
                        kr.copies = Math.min(16, kr.copies + 1);
                        rebuildControls();
                        return true;
                    }
                    if (isInRect(mouseX, mouseY, bxMinus, listY + (idx - rightListScroll) * rowH + 3, 14, 15)) {
                        if (kr.copies > 1) kr.copies--;
                        else PERSISTENT_CART_KITS.remove(idx);
                        rebuildControls();
                        return true;
                    }
                } else {
                    int itemIdx = idx - kitCount;
                    if (itemIdx >= 0 && itemIdx < PERSISTENT_CART_ITEMS.size()) {
                        CartItemRow ir = PERSISTENT_CART_ITEMS.get(itemIdx);
                        if (button == 1 || isInRect(mouseX, mouseY, bxDel, listY + (idx - rightListScroll) * rowH + 3, 14, 15)) {
                            PERSISTENT_CART_ITEMS.remove(itemIdx);
                            rebuildControls();
                            return true;
                        }
                        if (isInRect(mouseX, mouseY, bxPlus, listY + (idx - rightListScroll) * rowH + 3, 14, 15)) {
                            ir.count = Math.min(999, ir.count + step);
                            rebuildControls();
                            return true;
                        }
                        if (isInRect(mouseX, mouseY, bxMinus, listY + (idx - rightListScroll) * rowH + 3, 14, 15)) {
                            ir.count = Math.max(1, ir.count - step);
                            rebuildControls();
                            return true;
                        }
                    }
                }
            }
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        int x = this.leftPos;
        int y = this.topPos;
        int dir = (int) Math.signum(scrollY);
        if (mouseX < x + LEFT_COL_X + LEFT_COL_W) {
            int maxScroll = Math.max(0, contacts.size() - 9);
            contactScroll = Math.max(0, Math.min(maxScroll, contactScroll - dir));
            return true;
        }
        if (isSelectedComputerOffline()) {
            return true;
        }
        if (clipboardOpen && mouseY >= y + RIGHT_AREA_Y && mouseY <= y + RIGHT_AREA_Y + RIGHT_AREA_H) {
            if (mouseX < x + CLIP_RIGHT_X) {
                int max = Math.max(0, supplyKits.size() - 7);
                kitListScroll = Math.max(0, Math.min(max, kitListScroll - dir));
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
                rightListScroll = Math.max(0, Math.min(max, rightListScroll - dir));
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

        // 1. 4:3 黄铜平板主框架（原生复用 Create: Biotech 黄铜九宫格）
        gg.blitSprite(SPRITE_WORKSPACE, x, y, this.imageWidth, this.imageHeight);

        // 顶部深棕标题栏
        gg.fill(x + 4, y + 4, x + this.imageWidth - 4, y + 24, 0xCC2A2018);
        gg.drawString(this.font, "◈ Progravity OS", x + 12, y + 10, 0xFFFFDF8E, true);

        // 2. 左侧联系人面板
        gg.blitSprite(SPRITE_PALETTE, x + LEFT_COL_X, y + 28, LEFT_COL_W, this.imageHeight - 36);
        renderContactsPanel(gg, x, y, mouseX, mouseY);

        // 3. 右上方双视图（聊天视图 或 Create 剪贴板补给单视图）
        if (!clipboardOpen) {
            gg.blitSprite(SPRITE_CONSOLE, x + CHAT_X, y + CHAT_Y, CHAT_W, CHAT_H);
            renderChatPanel(gg, x, y);
            gg.blitSprite(SPRITE_PALETTE, x + BAR_X, y + BAR_Y, BAR_W, BAR_H);
        } else {
            renderClipboardView(gg, x, y, mouseX, mouseY);
        }

        // 4. 右下左：附件幽灵槽面板
        gg.blitSprite(SPRITE_PALETTE, x + ATTACH_X, y + ATTACH_Y, ATTACH_W, ATTACH_H);
        renderAttachmentSlots(gg, x, y, mouseX, mouseY);

        // 5. 右下右：36 格真实玩家物品栏
        gg.blitSprite(SPRITE_PALETTE, x + INV_BOX_X, y + INV_BOX_Y, INV_BOX_W, INV_BOX_H);
        gg.drawString(this.font, "物品栏", x + INV_BOX_X + 6, y + INV_BOX_Y + 5, 0xFFFFDF8E, false);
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
        String title = c.alias() + " 关机中";
        String sub;
        if (isErr) {
            String detail = view.errorDetail();
            sub = (detail == null || detail.isBlank())
                ? "程序运行出错已停机，请检查后重新开机"
                : ("出错停机：" + detail + "，请检查后重新开机");
        } else {
            sub = "请前往该能工智人处开启后继续操作";
        }

        int cardW = Math.min(ow - 24, Math.max(196, Math.max(this.font.width(title), this.font.width(sub)) + 28));
        int cardH = 44;
        int cx = ox + (ow - cardW) / 2;
        int cy = oy + (oh - cardH) / 2;

        gg.pose().pushPose();
        // 抬高 Z 轴，确保遮罩与提示牌稳稳盖在物品栏 3D 图标、按钮和幽灵槽上方
        gg.pose().translate(0.0F, 0.0F, 260.0F);
        gg.fill(ox, oy, ox + ow, oy + oh, 0xB810131A);
        gg.renderOutline(ox, oy, ow, oh, isErr ? 0xCC9E3B3B : 0xAA6A6052);

        gg.fill(cx, cy, cx + cardW, cy + cardH, 0xF21B1713);
        gg.renderOutline(cx, cy, cardW, cardH, isErr ? 0xFFE65C5C : 0xFFD4A64A);
        gg.drawCenteredString(this.font, title, cx + cardW / 2, cy + 10, isErr ? 0xFFFF8A8A : 0xFFFFDF8E);
        gg.drawCenteredString(this.font, sub, cx + cardW / 2, cy + 25, 0xFFB8B0A0);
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
        gg.drawString(this.font, "我的套组库", x + CLIP_LEFT_X + 7, y + CLIP_LEFT_Y + 8, 0xFF4A2E16, false);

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
            gg.drawString(this.font, "暂无套组，点右上+新建", lx + 2, ly + 8, 0xFF8C7355, false);
        } else {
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

                String kName = this.font.plainSubstrByWidth(kit.name(), Math.max(20, nameMaxW));
                gg.drawString(this.font, kName, lx + 20, ry + 3, 0xFF3A2512, false);
                gg.drawString(this.font, kit.items().size() + "种物品", lx + 20, ry + 13, 0xFF7D6344, false);

                drawMiniPaperBtn(gg, bxAdd, ry + 5, 15, 15, "+", 0xFF2D7D5B, mouseX, mouseY);
                drawMiniPaperBtn(gg, bxEdit, ry + 5, 15, 15, "编", 0xFF476A8A, mouseX, mouseY);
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
            gg.drawString(this.font, "本次补给单", rx, y + CLIP_RIGHT_Y + 8, 0xFF4A2E16, false);

            int totalRows = PERSISTENT_CART_KITS.size() + PERSISTENT_CART_ITEMS.size();
            boolean rightHasScroll = totalRows > visibleRows;
            int effectiveRw = rightHasScroll ? (rw - 5) : rw;
            int maxRightScroll = Math.max(0, totalRows - visibleRows);
            if (rightListScroll > maxRightScroll) rightListScroll = maxRightScroll;

            if (totalRows == 0) {
                gg.drawString(this.font, "左侧点「+」加套组，", rx + 6, listY + 12, 0xFF7C6649, false);
                gg.drawString(this.font, "或从背包/JEI拖物品加单件！", rx + 6, listY + 24, 0xFF7C6649, false);
                gg.drawString(this.font, "支持套组+单件/多套组自由组合", rx + 6, listY + 40, 0xFF9A7B52, false);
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
                        String nm = this.font.plainSubstrByWidth(kit.name(), Math.max(20, bxMinus - (rx + 22)));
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
            drawDropHint(gg, rx, dropY, rw, CLIP_DROP_H, "拖入 JEI / 背包物品追加单件\n数量区滚轮调数 · Shift±16", mouseX, mouseY);
        } else {
            // 编辑套组内容
            int totalRows = editingKitItems.size();
            boolean rightHasScroll = totalRows > visibleRows;
            int effectiveRw = rightHasScroll ? (rw - 5) : rw;
            int maxRightScroll = Math.max(0, totalRows - visibleRows);
            if (rightListScroll > maxRightScroll) rightListScroll = maxRightScroll;

            if (editingKitItems.isEmpty()) {
                gg.drawString(this.font, "套组为空！请从右下背包或", rx + 6, listY + 14, 0xFF7C6649, false);
                gg.drawString(this.font, "右侧 JEI 面板直接拖入物品", rx + 6, listY + 26, 0xFF7C6649, false);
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
            drawDropHint(gg, rx, dropY, rw, CLIP_DROP_H, "拖入 JEI / 背包物品加入套组\n数量区滚轮调数 · Shift±16", mouseX, mouseY);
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

        if (isInRect(mouseX, mouseY, x + SCHEMATIC_SLOT_X, y + SCHEMATIC_SLOT_Y, 18, 18)) {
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

        // 悬停左下角剪贴板按钮 -> 展示当前组合好的完整发货清单预览
        if (clipboardToggleBtn != null && clipboardToggleBtn.isMouseOver(mouseX, mouseY)) {
            List<Component> tips = new ArrayList<>();
            tips.add(Component.literal("§e◈ Create 剪贴板 · 补给单与套组"));
            List<CartItemRow> merged = buildMergedOrderEntries();
            if (merged.isEmpty()) {
                tips.add(Component.literal("§7点击打开套组库，自由组合套组+单件"));
                tips.add(Component.literal("§8支持从 JEI 直接拖入任意物品"));
            } else {
                tips.add(Component.literal("§a当前待发清单（共 " + merged.size() + " 种）："));
                int shown = 0;
                for (CartItemRow row : merged) {
                    if (shown >= 8) {
                        tips.add(Component.literal("§7… 等其余 " + (merged.size() - shown) + " 种"));
                        break;
                    }
                    tips.add(Component.literal("§f • " + row.stack.getHoverName().getString() + " §b×" + row.count));
                    shown++;
                }
                tips.add(Component.literal("§8左键：打开编辑  |  右键：一键清空补给单"));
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
                    tips.add(Component.literal("§e📋 " + kit.name()));
                    HolderLookup.Provider reg = Minecraft.getInstance().level != null ? Minecraft.getInstance().level.registryAccess() : null;
                    if (kit.items().isEmpty()) {
                        tips.add(Component.literal("§7（空套组，点「编」添加物品）"));
                    } else if (reg != null) {
                        for (SupplyKitData.KitItemEntry e : kit.items()) {
                            ItemStack st = ItemStack.parseOptional(reg, e.stackTag());
                            if (!st.isEmpty()) {
                                tips.add(Component.literal("§f • " + st.getHoverName().getString() + " §b×" + e.count()));
                            }
                        }
                    }
                    tips.add(Component.literal("§8点击加入 1 份到右侧补给单"));
                    gg.renderComponentTooltip(this.font, tips, mouseX, mouseY);
                }
            }
        }
    }

    private void renderAttachmentSlots(GuiGraphics gg, int x, int y, int mouseX, int mouseY) {
        gg.drawString(this.font, "附件幽灵槽（支持JEI拖拽）", x + ATTACH_X + 6, y + ATTACH_Y + 5, 0xFFFFDF8E, false);

        int nameX = x + SCHEMATIC_SLOT_X + 22;
        int maxSchW = (x + ATTACH_X + ATTACH_W - 6) - nameX;
        int maxItemW = (x + ATTACH_X + ATTACH_W - 40) - nameX;

        // 蓝图槽
        gg.drawString(this.font, "蓝图", x + ATTACH_X + 8, y + SCHEMATIC_SLOT_Y + 5, 0xFFEAD7B7, false);
        int sx = x + SCHEMATIC_SLOT_X;
        int sy = y + SCHEMATIC_SLOT_Y;
        gg.fill(sx, sy, sx + 18, sy + 18, 0xCC1E1813);
        gg.renderOutline(sx, sy, 18, 18, isInRect(mouseX, mouseY, sx, sy, 18, 18) ? 0xFFFFDF8E : 0xFFB88D3E);
        if (!attachedSchematic.isEmpty()) {
            gg.renderItem(attachedSchematic, sx + 1, sy + 1);
            String sName = this.font.plainSubstrByWidth(attachedSchematic.getHoverName().getString(), maxSchW);
            gg.drawString(this.font, sName, nameX, sy + 5, 0xFF9DF0FF, false);
        } else {
            gg.drawString(this.font, "拖入/Shift点选", nameX, sy + 5, 0xFF8C7E69, false);
        }

        // 物品槽
        gg.drawString(this.font, "物品", x + ATTACH_X + 8, y + ITEM_SLOT_Y + 5, 0xFFEAD7B7, false);
        int ix = x + ITEM_SLOT_X;
        int iy = y + ITEM_SLOT_Y;
        gg.fill(ix, iy, ix + 18, iy + 18, 0xCC1E1813);
        gg.renderOutline(ix, iy, 18, 18, isInRect(mouseX, mouseY, ix, iy, 18, 18) ? 0xFFFFDF8E : 0xFFB88D3E);
        if (!attachedItem.isEmpty()) {
            gg.renderItem(attachedItem, ix + 1, iy + 1);
            String iName = this.font.plainSubstrByWidth(attachedItem.getHoverName().getString(), Math.max(24, maxItemW));
            gg.drawString(this.font, iName, nameX, iy + 5, 0xFFFFE599, false);
        } else {
            gg.drawString(this.font, "JEI/背包拖入", nameX, iy + 5, 0xFF8C7E69, false);
        }

        // 第三行小字提示：展示当前已组合的补给单概况
        int totalMerged = buildMergedCartOnlyEntries().size();
        String hintLine = totalMerged > 0
            ? "§a已备补给单：" + PERSISTENT_CART_KITS.size() + "套+" + PERSISTENT_CART_ITEMS.size() + "单（右键清空）"
            : "§7提示：可从右侧套组自由组合补给单";
        gg.drawString(this.font, this.font.plainSubstrByWidth(hintLine, ATTACH_W - 12), x + ATTACH_X + 6, y + ATTACH_Y + 62, 0xFFB5A68E, false);
    }

    private void renderContactsPanel(GuiGraphics gg, int x, int y, int mouseX, int mouseY) {
        int listX = x + LEFT_COL_X + 5;
        int listY = y + 34;
        int listW = LEFT_COL_W - 10;
        int listH = this.imageHeight - 70;

        if (contacts.isEmpty()) {
            List<FormattedCharSequence> lines = this.font.split(
                Component.translatable("gui.biocomputer_maid_bridge.phone_no_contacts"),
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
            gg.renderOutline(listX, ry, listW, rowH - 2, selected ? 0xFFEBC467 : 0x887C5E35);

            int dotColor = view.online() ? 0xFF42E68F : (view.isError() ? 0xFFFF5555 : 0xFF8C8478);
            gg.fill(listX + 5, ry + 8, listX + 9, ry + 12, dotColor);

            String alias = c.alias();
            if (this.font.width(alias) > listW - 24) {
                alias = this.font.plainSubstrByWidth(alias, listW - 30) + "…";
            }
            gg.drawString(this.font, alias, listX + 13, ry + 5, selected ? 0xFFFFF4DC : 0xFFE3D3B8, false);
            gg.drawString(this.font, c.coordText(), listX + 13, ry + 16, 0xFFA6967E, false);

            if (unread > 0) {
                String badge = unread > 9 ? "9+" : String.valueOf(unread);
                int bw = this.font.width(badge) + 5;
                gg.fill(listX + listW - bw - 2, ry + 5, listX + listW - 2, ry + 15, 0xFFD94A4A);
                gg.drawString(this.font, badge, listX + listW - bw, ry + 6, 0xFFFFFFFF, false);
            }
        }
    }

    private void renderChatPanel(GuiGraphics gg, int x, int y) {
        int rx = x + CHAT_X + 5;
        int ry = y + CHAT_Y + 5;
        int rw = CHAT_W - 10;
        int rh = CHAT_H - 10;

        if (selectedIdx < 0 || selectedIdx >= contacts.size()) {
            gg.drawCenteredString(
                this.font,
                Component.translatable("gui.biocomputer_maid_bridge.phone_pick_contact"),
                rx + rw / 2,
                ry + rh / 2 - 4,
                0xFFB5A68E
            );
            return;
        }

        ProgravityPhoneItem.ContactEntry c = contacts.get(selectedIdx);
        PhoneClientHandlers.ContactRuntimeView view = PhoneClientHandlers.getContactView(c.computerKey());

        gg.fill(rx, ry, rx + rw, ry + 15, 0x881A2230);
        String stateText;
        if (view.online()) {
            stateText = " §a● 运行中";
        } else if (view.isError()) {
            String detail = view.errorDetail();
            stateText = (detail == null || detail.isBlank()) ? " §c✖ 出错了" : (" §c✖ 出错了:" + detail);
        } else {
            stateText = " §7○ 已关机";
        }
        String header = c.alias() + stateText + " §7(" + view.registeredWishes().size() + " 条愿望)";
        if (this.font.width(header) > rw - 8) {
            header = c.alias() + stateText;
        }
        gg.drawString(this.font, header, rx + 5, ry + 3, 0xFFF2E6CE, false);

        int vpTop = ry + 16;
        int vpBottom = ry + rh - 1;
        int vpH = Math.max(20, vpBottom - vpTop);
        int maxBubbleW = (int) (rw * 0.80);

        List<PhoneWishData.ChatMessage> msgs = view.messages();
        if (msgs.isEmpty()) {
            List<FormattedCharSequence> emptyLines = this.font.split(
                Component.translatable("gui.biocomputer_maid_bridge.phone_empty_chat"),
                rw - 12
            );
            int ty = vpTop + 8;
            for (FormattedCharSequence line : emptyLines) {
                gg.drawString(this.font, line, rx + 6, ty, 0xFF9EAAC0, false);
                ty += 11;
            }
            return;
        }

        List<Integer> heights = new ArrayList<>(msgs.size());
        List<List<FormattedCharSequence>> wrappedAll = new ArrayList<>(msgs.size());
        int totalH = 6;
        for (PhoneWishData.ChatMessage m : msgs) {
            List<FormattedCharSequence> lines = this.font.split(Component.literal(m.text()), maxBubbleW - 12);
            wrappedAll.add(lines);
            int bh = 8 + lines.size() * 10 + (m.fromPlayer() ? 0 : 10) + (m.attachmentSummary().isBlank() ? 0 : 10);
            heights.add(bh);
            totalH += bh + 4;
        }

        int maxScroll = Math.max(0, totalH - vpH);
        if (chatScroll > maxScroll) chatScroll = maxScroll;
        if (chatScroll < 0) chatScroll = 0;

        gg.enableScissor(rx, vpTop, rx + rw, vpBottom);
        int curY = vpTop + 3 - chatScroll;

        for (int i = 0; i < msgs.size(); i++) {
            PhoneWishData.ChatMessage m = msgs.get(i);
            List<FormattedCharSequence> lines = wrappedAll.get(i);
            int bh = heights.get(i);

            int textW = 0;
            for (FormattedCharSequence l : lines) textW = Math.max(textW, this.font.width(l));
            if (!m.fromPlayer()) textW = Math.max(textW, this.font.width(m.senderLabel()));
            if (!m.attachmentSummary().isBlank()) textW = Math.max(textW, this.font.width(m.attachmentSummary()));

            int bw = Math.min(maxBubbleW, Math.max(52, textW + 14));
            int bx = m.fromPlayer() ? (rx + rw - bw - 4) : (rx + 4);

            if (curY + bh >= vpTop && curY <= vpBottom) {
                int fill = m.fromPlayer() ? 0xDD1C4E4C : (m.isError() ? 0xDD3D1E1E : 0xDD2E251B);
                int border = m.fromPlayer() ? 0xFF42C5B4 : (m.isError() ? 0xFFE65C5C : 0xFFD4A64A);
                gg.fill(bx, curY, bx + bw, curY + bh, fill);
                gg.renderOutline(bx, curY, bw, bh, border);

                int ty = curY + 4;
                if (!m.fromPlayer()) {
                    gg.drawString(this.font, m.senderLabel(), bx + 6, ty, m.isError() ? 0xFFFF8888 : 0xFFFFD878, false);
                    ty += 10;
                }
                for (FormattedCharSequence l : lines) {
                    gg.drawString(this.font, l, bx + 6, ty, m.isError() ? 0xFFFFE0E0 : 0xFFF5F7FB, false);
                    ty += 10;
                }
                if (!m.attachmentSummary().isBlank()) {
                    gg.drawString(this.font, m.attachmentSummary(), bx + 6, ty, 0xFFA5F0E3, false);
                }
            }
            curY += bh + 4;
        }
        gg.disableScissor();
    }

    private static boolean isInRect(double mx, double my, int x, int y, int w, int h) {
        return mx >= x && mx < x + w && my >= y && my < y + h;
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
