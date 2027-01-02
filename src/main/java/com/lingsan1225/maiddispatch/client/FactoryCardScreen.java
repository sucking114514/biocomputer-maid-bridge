package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem.ContractSpec;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem.FormulaEntry;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem.PortBinding;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem.PortItemEntry;
import com.lingsan1225.maiddispatch.menu.FactoryCardMenu;
import com.lingsan1225.maiddispatch.menu.StationSyncPayloads;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.renderer.Rect2i;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * 「工厂标记卡」Create 像素风剪贴板工艺单界面：
 * - 纸面分左右两栏：「原料」（A/B/C...）与「产物」（X/Y/Z...），各带 3 行视口与独立滚动；
 * - 悬停数字滚轮调数量（Shift ±10），原料数量为 1 时再向下滚切换为青绿徽章「可复用」；
 * - 底部「合成配方」区支持从 JEI 点击「+」一键导入完整配方（未导入时浅色提示「请从JEI导入配方」），
 *   并可直接鼠标按住底栏物品拖拽到上方对应 A~Z 槽位，连同数量一步写入！
 */
public class FactoryCardScreen extends AbstractContainerScreen<FactoryCardMenu> {
    private static final ResourceLocation CLIPBOARD_TEX = ResourceLocation.fromNamespaceAndPath(
        BiocomputerMaidBridge.MOD_ID, "textures/gui/factory_card_clipboard.png"
    );

    public static final int GUI_W = 256;
    public static final int GUI_H = 232;

    // 纸面布局坐标（与 factory_card_clipboard.png 严格 1:1 像素对齐）
    private static final int ROW_START_Y = 50;
    private static final int ROW_H = 34;
    private static final int VISIBLE_ROWS = 3;

    private static final int LEFT_SLOT_X = 42;
    private static final int RIGHT_SLOT_X = 152;
    private static final int LEFT_QTY_X0 = 66;
    private static final int LEFT_QTY_X1 = 114;
    private static final int RIGHT_QTY_X0 = 176;
    private static final int RIGHT_QTY_X1 = 224;

    private static final int FORMULA_TRAY_X = 24;
    private static final int FORMULA_TRAY_Y = 164;
    private static final int FORMULA_TRAY_W = 206;
    private static final int FORMULA_TRAY_H = 45;
    private static final int FORMULA_PLUS_X = 29;
    private static final int FORMULA_PLUS_Y = 177;

    private record FlatRow(int portIndex, int itemIndex, boolean isOutput, String code, BlockPos pos, PortItemEntry entry, boolean isLastOfPort) {}
    private record FormulaHitBox(int x, int y, boolean isOutput, FormulaEntry entry) {}
    private record DraggingFormula(ItemStack stack, int count, boolean fromOutput) {}

    private ContractSpec spec;
    private int leftScroll = 0;
    private int rightScroll = 0;
    @Nullable
    private DraggingFormula dragging = null;

    private List<FlatRow> cachedLeftRows = List.of();
    private List<FlatRow> cachedRightRows = List.of();
    private final List<FormulaHitBox> formulaHitBoxes = new ArrayList<>();

    public FactoryCardScreen(FactoryCardMenu menu, Inventory playerInventory, Component title) {
        super(menu, playerInventory, title);
        this.imageWidth = GUI_W;
        this.imageHeight = GUI_H;
        this.spec = readCurrentSpec();
        rebuildFlatRows();
    }

    @Override
    protected void init() {
        super.init();
        // 从 JEI 配方页点「+」切回剪贴板时会触发 init()，立即重读卡片最新合成配方
        reloadFromCard();
    }

    public void reloadFromCard() {
        this.spec = readCurrentSpec();
        rebuildFlatRows();
    }

    private ContractSpec readCurrentSpec() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return new ContractSpec(null, List.of(), List.of(), List.of(), List.of(), null, "", "");
        }
        ItemStack card = menu.getCardStack(mc.player);
        return card.isEmpty()
            ? new ContractSpec(null, List.of(), List.of(), List.of(), List.of(), null, "", "")
            : FactoryContractCardItem.readSpec(card, mc.level.registryAccess());
    }

    private void rebuildFlatRows() {
        List<FlatRow> left = new ArrayList<>();
        for (int p = 0; p < spec.inputPorts().size(); p++) {
            PortBinding b = spec.inputPorts().get(p);
            List<PortItemEntry> items = b.items().isEmpty()
                ? List.of(new PortItemEntry(ItemStack.EMPTY, 1, false))
                : b.items();
            for (int k = 0; k < items.size(); k++) {
                left.add(new FlatRow(p, k, false, b.code(), b.pos(), items.get(k), k == items.size() - 1));
            }
        }
        List<FlatRow> right = new ArrayList<>();
        for (int p = 0; p < spec.outputPorts().size(); p++) {
            PortBinding b = spec.outputPorts().get(p);
            List<PortItemEntry> items = b.items().isEmpty()
                ? List.of(new PortItemEntry(ItemStack.EMPTY, 1, false))
                : b.items();
            for (int k = 0; k < items.size(); k++) {
                right.add(new FlatRow(p, k, true, b.code(), b.pos(), items.get(k), k == items.size() - 1));
            }
        }
        cachedLeftRows = left;
        cachedRightRows = right;
        leftScroll = Math.max(0, Math.min(leftScroll, Math.max(0, cachedLeftRows.size() - VISIBLE_ROWS)));
        rightScroll = Math.max(0, Math.min(rightScroll, Math.max(0, cachedRightRows.size() - VISIBLE_ROWS)));
    }

    private void commitSpec(ContractSpec updated) {
        this.spec = updated;
        rebuildFlatRows();
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) return;
        CompoundTag root = FactoryContractCardItem.toRootTag(updated, mc.level.registryAccess());
        // 同步更新本地手持卡片 NBT，防止下帧渲染闪烁
        ItemStack localCard = menu.getCardStack(mc.player);
        if (!localCard.isEmpty()) {
            FactoryContractCardItem.writeRawRootTag(localCard, root);
        }
        PacketDistributor.sendToServer(new StationSyncPayloads.FactoryCardUpdateSpecPayload(
            menu.getHand() == net.minecraft.world.InteractionHand.OFF_HAND ? 1 : 0,
            root
        ));
    }

    /**
     * 供 JEI IUniversalRecipeTransferHandler 调用：一键导入当前 JEI 配方到底部「合成配方」栏。
     */
    public void applyJeiFormula(List<FormulaEntry> inputs, List<FormulaEntry> outputs) {
        ContractSpec updated = new ContractSpec(
            spec.dimension(),
            spec.inputPorts(),
            spec.outputPorts(),
            inputs == null ? List.of() : List.copyOf(inputs),
            outputs == null ? List.of() : List.copyOf(outputs),
            spec.networkId(),
            spec.frogAddress(),
            spec.label()
        );
        commitSpec(updated);
        playClick(1.25F);
    }

    /**
     * 供 JEI IGhostIngredientHandler 查询上方可见的原料/产物槽位区域，允许直接从 JEI 右侧拖物品入槽。
     */
    public List<GhostSlotTarget> getVisibleGhostSlots() {
        List<GhostSlotTarget> out = new ArrayList<>();
        for (int vis = 0; vis < VISIBLE_ROWS; vis++) {
            int li = leftScroll + vis;
            if (li < cachedLeftRows.size()) {
                FlatRow r = cachedLeftRows.get(li);
                int sy = this.topPos + ROW_START_Y + vis * ROW_H + 6;
                out.add(new GhostSlotTarget(
                    new Rect2i(this.leftPos + LEFT_SLOT_X, sy, 18, 18),
                    false, r.portIndex(), r.itemIndex()
                ));
            }
            int ri = rightScroll + vis;
            if (ri < cachedRightRows.size()) {
                FlatRow r = cachedRightRows.get(ri);
                int sy = this.topPos + ROW_START_Y + vis * ROW_H + 6;
                out.add(new GhostSlotTarget(
                    new Rect2i(this.leftPos + RIGHT_SLOT_X, sy, 18, 18),
                    true, r.portIndex(), r.itemIndex()
                ));
            }
        }
        return out;
    }

    public record GhostSlotTarget(Rect2i area, boolean isOutput, int portIndex, int itemIndex) {}

    public void setSlotFromExternal(boolean isOutput, int portIndex, int itemIndex, ItemStack dropped, int count) {
        if (dropped == null || dropped.isEmpty()) return;
        int safeCount = Math.max(1, Math.min(999, count));
        updatePortItem(isOutput, portIndex, itemIndex, new PortItemEntry(dropped.copyWithCount(1), safeCount, false));
        playClick(1.2F);
    }

    // ==================== 渲染逻辑 ====================

    @Override
    protected void renderBg(GuiGraphics g, float partialTick, int mouseX, int mouseY) {
        int x = this.leftPos;
        int y = this.topPos;

        // 1. 像素级 Create 剪贴板底图
        g.blit(CLIPBOARD_TEX, x, y, 0, 0, GUI_W, GUI_H, GUI_W, GUI_H);

        // 2. 顶部双栏墨字标题（无阴影，避免浅色纸面发虚重影）
        drawCenteredNoShadow(g, Component.translatable("gui.biocomputer_maid_bridge.factory_card.col_inputs").getString(), x + 73, y + 36, 0xFF3B2E26);
        drawCenteredNoShadow(g, Component.translatable("gui.biocomputer_maid_bridge.factory_card.col_outputs").getString(), x + 183, y + 36, 0xFF3B2E26);

        // 3. 左栏（原料口 A/B/C...）与右栏（产物口 X/Y/Z...）
        renderColumn(g, x, y, cachedLeftRows, leftScroll, false, mouseX, mouseY);
        renderColumn(g, x, y, cachedRightRows, rightScroll, true, mouseX, mouseY);

        // 4. 底部「合成配方」托盘
        renderFormulaBar(g, x, y, mouseX, mouseY);
    }

    private void renderColumn(
        GuiGraphics g,
        int x,
        int y,
        List<FlatRow> rows,
        int scroll,
        boolean isOutput,
        int mouseX,
        int mouseY
    ) {
        int colLeft = isOutput ? (x + 132) : (x + 22);
        int slotX = x + (isOutput ? RIGHT_SLOT_X : LEFT_SLOT_X);
        int qtyX0 = x + (isOutput ? RIGHT_QTY_X0 : LEFT_QTY_X0);
        int qtyX1 = x + (isOutput ? RIGHT_QTY_X1 : LEFT_QTY_X1);
        int qtyCenter = (qtyX0 + qtyX1) / 2;

        if (rows.isEmpty()) {
            String emptyTip = Component.translatable(isOutput
                ? "gui.biocomputer_maid_bridge.factory_card.empty_outputs"
                : "gui.biocomputer_maid_bridge.factory_card.empty_inputs").getString();
            drawCenteredNoShadow(g, emptyTip, colLeft + 48, y + 96, 0xFF8D7A67);
            return;
        }

        for (int vis = 0; vis < VISIBLE_ROWS; vis++) {
            int idx = scroll + vis;
            if (idx >= rows.size()) break;
            FlatRow r = rows.get(idx);
            int rowY = y + ROW_START_Y + vis * ROW_H;
            int slotY = rowY + 6;

            // 字母代号（带该容器专属亮色小标记）
            int accentRgb = FactoryContractCardItem.portColorRgb(r.code(), isOutput);
            g.fill(colLeft, slotY + 3, colLeft + 2, slotY + 15, 0xFF000000 | accentRgb);
            g.drawString(this.font, r.code() + ":", colLeft + 4, slotY + 5, 0xFF3B2E26, false);

            // 物品幽灵槽（若正在拖拽配方且此列是合法落点，高亮边框引导！）
            boolean isDragCandidate = dragging != null && (dragging.fromOutput() == isOutput);
            boolean slotHover = mouseX >= slotX && mouseX < slotX + 18 && mouseY >= slotY && mouseY < slotY + 18;
            int slotBorder = slotHover ? 0xFFCC7A1A : (isDragCandidate ? 0xFF2E8B7A : 0xFFB5A382);
            g.fill(slotX, slotY, slotX + 18, slotY + 18, isDragCandidate && slotHover ? 0xFFF3E2B8 : 0xFFE4D8BE);
            g.renderOutline(slotX, slotY, 18, 18, slotBorder);

            if (r.entry().hasItem()) {
                g.renderItem(r.entry().stack(), slotX + 1, slotY + 1);
            }

            // "×" 与数量微调（滚轮 / 上下三角；原料 1 再下滚切「可复用」）
            g.drawString(this.font, "×", slotX + 20, slotY + 5, 0xFF6A5848, false);

            boolean qtyHover = mouseX >= qtyX0 && mouseX <= qtyX1 && mouseY >= rowY + 2 && mouseY <= rowY + ROW_H - 2;
            int arrowCol = qtyHover ? 0xFF221A14 : 0xFF7A6856;
            // 上/下微调箭头（无阴影）
            drawCenteredNoShadow(g, "▲", qtyCenter, rowY + 1, arrowCol);
            drawCenteredNoShadow(g, "▼", qtyCenter, rowY + 22, arrowCol);

            if (!isOutput && r.entry().reusable()) {
                int bx0 = qtyCenter - 19;
                int by0 = rowY + 10;
                g.fill(bx0, by0, bx0 + 38, by0 + 12, 0xFF2E7D6F);
                g.renderOutline(bx0, by0, 38, 12, 0xFF1C4E45);
                drawCenteredNoShadow(g, Component.translatable("gui.biocomputer_maid_bridge.factory_card.reusable_badge").getString(), qtyCenter, by0 + 2, 0xFFE8FFF8);
            } else {
                String numStr = String.valueOf(r.entry().count());
                drawCenteredNoShadow(g, numStr, qtyCenter, rowY + 12, r.entry().hasItem() ? 0xFF3B2E26 : 0xFF9A8870);
            }

            // 同容器口末行提供一个极小巧的 "+"（用于同一容器口添加第 2 种物品）
            if (r.isLastOfPort()) {
                int addX = colLeft + 3;
                int addY = slotY + 18;
                boolean addHover = mouseX >= addX && mouseX < addX + 10 && mouseY >= addY && mouseY < addY + 9;
                g.drawString(this.font, "+", addX + 1, addY, addHover ? 0xFF2E7D6F : 0xFF9A8870, false);
            }
        }

        // 动态滚动条滑块覆盖
        if (rows.size() > VISIBLE_ROWS) {
            int trackX = x + (isOutput ? 229 : 120);
            int trackY = y + 56;
            int trackH = 88;
            int thumbH = Math.max(16, trackH * VISIBLE_ROWS / rows.size());
            int maxScroll = rows.size() - VISIBLE_ROWS;
            int thumbY = trackY + (maxScroll > 0 ? (trackH - thumbH) * scroll / maxScroll : 0);
            g.fill(trackX, trackY, trackX + 4, trackY + trackH, 0xFFEFE4CC);
            g.fill(trackX, thumbY, trackX + 4, thumbY + thumbH, 0xFF9C7E4B);
            g.fill(trackX, thumbY, trackX + 3, thumbY + 2, 0xFFD6B672);
        }
    }

    private void renderFormulaBar(GuiGraphics g, int x, int y, int mouseX, int mouseY) {
        formulaHitBoxes.clear();
        int tx = x + FORMULA_TRAY_X;
        int ty = y + FORMULA_TRAY_Y;

        // 标题严格按要求为「合成配方」
        g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.factory_card.formula_title"), tx + 6, ty + 3, 0xFF6A5848, false);

        // 左侧 [+] 按钮高亮反馈
        int px = x + FORMULA_PLUS_X;
        int py = y + FORMULA_PLUS_Y;
        boolean plusHover = mouseX >= px && mouseX < px + 18 && mouseY >= py && mouseY < py + 18;
        if (plusHover) {
            g.renderOutline(px - 1, py - 1, 20, 20, 0xFFFFE082);
        }

        List<FormulaEntry> fIn = spec.formulaInputs();
        List<FormulaEntry> fOut = spec.formulaOutputs();
        if (fIn.isEmpty() && fOut.isEmpty()) {
            // 未导入合成配方时，用浅色字提示从 JEI 导入
            g.drawString(this.font, Component.translatable("gui.biocomputer_maid_bridge.factory_card.formula_empty"), px + 26, py + 5, 0xFF9B8A74, false);
            return;
        }

        // 横向渲染方程式：2[甲] + 4[乙] → 10[丁] + 2[戊]（按总条目数自适应紧凑间距防溢出）
        int curX = px + 23;
        int slotY = py;
        int maxRight = tx + FORMULA_TRAY_W - 4;
        int totalItems = fIn.size() + fOut.size();
        int stepGap = totalItems <= 5 ? 9 : 4;

        for (int i = 0; i < fIn.size(); i++) {
            if (curX + 18 > maxRight) break;
            if (i > 0) {
                drawCenteredNoShadow(g, "+", curX - stepGap / 2, slotY + 5, 0xFF6A5848);
            }
            FormulaEntry fe = fIn.get(i);
            drawFormulaSlot(g, curX, slotY, fe, false, mouseX, mouseY);
            formulaHitBoxes.add(new FormulaHitBox(curX, slotY, false, fe));
            curX += 18 + stepGap;
        }

        if (curX + 12 <= maxRight) {
            drawCenteredNoShadow(g, "→", curX - stepGap / 2 + 4, slotY + 5, 0xFF3B2E26);
            curX += 11;
        }

        for (int i = 0; i < fOut.size(); i++) {
            if (curX + 18 > maxRight) break;
            if (i > 0) {
                drawCenteredNoShadow(g, "+", curX - stepGap / 2, slotY + 5, 0xFF6A5848);
            }
            FormulaEntry fe = fOut.get(i);
            drawFormulaSlot(g, curX, slotY, fe, true, mouseX, mouseY);
            formulaHitBoxes.add(new FormulaHitBox(curX, slotY, true, fe));
            curX += 18 + stepGap;
        }
    }

    private void drawFormulaSlot(GuiGraphics g, int sx, int sy, FormulaEntry fe, boolean isOutput, int mouseX, int mouseY) {
        boolean hover = mouseX >= sx && mouseX < sx + 18 && mouseY >= sy && mouseY < sy + 18;
        g.fill(sx, sy, sx + 18, sy + 18, hover ? 0xFFF7E9C4 : 0xFFE4D8BE);
        g.renderOutline(sx, sy, 18, 18, hover ? (isOutput ? 0xFFD48A1E : 0xFF2E8B7A) : 0xFFB5A382);
        g.renderItem(fe.stack(), sx + 1, sy + 1);
        if (fe.count() > 1) {
            String cnt = String.valueOf(fe.count());
            g.pose().pushPose();
            g.pose().translate(0, 0, 200);
            g.drawString(this.font, cnt, sx + 18 - this.font.width(cnt), sy + 10, 0xFF2B1D14, false);
            g.pose().popPose();
        }
    }

    @Override
    protected void renderLabels(GuiGraphics g, int mouseX, int mouseY) {
        // 全部标题由剪贴板纸面自定义渲染
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partialTick) {
        super.render(g, mouseX, mouseY, partialTick);

        // 正在从底栏「合成配方」拖拽物品时，在鼠标光标旁跟随绘制该物品与数量
        if (dragging != null) {
            g.pose().pushPose();
            g.pose().translate(0, 0, 300);
            g.renderItem(dragging.stack(), mouseX - 8, mouseY - 8);
            if (dragging.count() > 1) {
                g.drawString(this.font, "×" + dragging.count(), mouseX + 6, mouseY + 3, 0xFFFFE082, true);
            }
            g.pose().popPose();
            return;
        }

        renderCustomTooltips(g, mouseX, mouseY);
    }

    private void renderCustomTooltips(GuiGraphics g, int mouseX, int mouseY) {
        int x = this.leftPos;
        int y = this.topPos;

        // 1. 底部 [+] 按钮提示
        int px = x + FORMULA_PLUS_X;
        int py = y + FORMULA_PLUS_Y;
        if (mouseX >= px && mouseX < px + 18 && mouseY >= py && mouseY < py + 18) {
            List<Component> tips = List.of(
                Component.translatable("gui.biocomputer_maid_bridge.factory_card.tip_jei_title"),
                Component.translatable("gui.biocomputer_maid_bridge.factory_card.tip_jei_line1"),
                Component.translatable("gui.biocomputer_maid_bridge.factory_card.tip_jei_line2"),
                Component.translatable("gui.biocomputer_maid_bridge.factory_card.tip_jei_clear")
            );
            g.renderComponentTooltip(this.font, tips, mouseX, mouseY);
            return;
        }

        // 2. 底部合成配方槽提示
        for (FormulaHitBox hb : formulaHitBoxes) {
            if (mouseX >= hb.x() && mouseX < hb.x() + 18 && mouseY >= hb.y() && mouseY < hb.y() + 18) {
                List<Component> tips = new ArrayList<>();
                tips.add(hb.entry().stack().getHoverName().copy().append(Component.literal(" §e×" + hb.entry().count())));
                tips.add(Component.translatable(hb.isOutput()
                    ? "gui.biocomputer_maid_bridge.factory_card.tip_drag_output"
                    : "gui.biocomputer_maid_bridge.factory_card.tip_drag_input"));
                g.renderComponentTooltip(this.font, tips, mouseX, mouseY);
                return;
            }
        }

        // 3. 左右栏槽位 / 字母 / 数量提示
        if (renderColumnTooltip(g, x, y, cachedLeftRows, leftScroll, false, mouseX, mouseY)) return;
        renderColumnTooltip(g, x, y, cachedRightRows, rightScroll, true, mouseX, mouseY);
    }

    private boolean renderColumnTooltip(
        GuiGraphics g,
        int x,
        int y,
        List<FlatRow> rows,
        int scroll,
        boolean isOutput,
        int mouseX,
        int mouseY
    ) {
        int colLeft = isOutput ? (x + 132) : (x + 22);
        int slotX = x + (isOutput ? RIGHT_SLOT_X : LEFT_SLOT_X);
        int qtyX0 = x + (isOutput ? RIGHT_QTY_X0 : LEFT_QTY_X0);
        int qtyX1 = x + (isOutput ? RIGHT_QTY_X1 : LEFT_QTY_X1);

        for (int vis = 0; vis < VISIBLE_ROWS; vis++) {
            int idx = scroll + vis;
            if (idx >= rows.size()) break;
            FlatRow r = rows.get(idx);
            int rowY = y + ROW_START_Y + vis * ROW_H;
            int slotY = rowY + 6;

            // 字母坐标提示
            if (mouseX >= colLeft && mouseX < slotX - 2 && mouseY >= slotY && mouseY < slotY + 18) {
                g.renderComponentTooltip(this.font, List.of(
                    Component.translatable(isOutput
                        ? "gui.biocomputer_maid_bridge.factory_card.tip_port_output"
                        : "gui.biocomputer_maid_bridge.factory_card.tip_port_input", r.code()),
                    Component.translatable("gui.biocomputer_maid_bridge.factory_card.tip_port_pos", r.pos().toShortString())
                ), mouseX, mouseY);
                return true;
            }
            // 同口 "+" 提示
            if (r.isLastOfPort() && mouseX >= colLeft + 2 && mouseX < colLeft + 14 && mouseY >= slotY + 18 && mouseY < slotY + 27) {
                g.renderComponentTooltip(this.font, List.of(
                    Component.translatable("gui.biocomputer_maid_bridge.factory_card.tip_port_add_item", r.code())
                ), mouseX, mouseY);
                return true;
            }
            // 物品槽提示
            if (mouseX >= slotX && mouseX < slotX + 18 && mouseY >= slotY && mouseY < slotY + 18) {
                if (r.entry().hasItem()) {
                    List<Component> tips = new ArrayList<>();
                    tips.add(r.entry().stack().getHoverName());
                    tips.add(Component.translatable("gui.biocomputer_maid_bridge.factory_card.tip_slot_filled"));
                    g.renderComponentTooltip(this.font, tips, mouseX, mouseY);
                } else {
                    g.renderComponentTooltip(this.font, List.of(
                        Component.translatable("gui.biocomputer_maid_bridge.factory_card.tip_slot_empty1"),
                        Component.translatable("gui.biocomputer_maid_bridge.factory_card.tip_slot_empty2")
                    ), mouseX, mouseY);
                }
                return true;
            }
            // 数量滚轮区提示
            if (mouseX >= qtyX0 && mouseX <= qtyX1 && mouseY >= rowY + 2 && mouseY <= rowY + ROW_H - 2) {
                List<Component> tips = new ArrayList<>();
                tips.add(Component.translatable("gui.biocomputer_maid_bridge.factory_card.tip_qty_scroll"));
                if (!isOutput) {
                    tips.add(Component.translatable("gui.biocomputer_maid_bridge.factory_card.tip_qty_reusable1"));
                    tips.add(Component.translatable("gui.biocomputer_maid_bridge.factory_card.tip_qty_reusable2"));
                }
                g.renderComponentTooltip(this.font, tips, mouseX, mouseY);
                return true;
            }
        }
        return false;
    }

    // ==================== 鼠标点击 / 拖拽 / 滚轮交互 ====================

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        int mx = (int) mouseX;
        int my = (int) mouseY;
        int x = this.leftPos;
        int y = this.topPos;

        // 1. 左键点击底部 [+] 按钮：清空当前导入的合成配方草稿
        int px = x + FORMULA_PLUS_X;
        int py = y + FORMULA_PLUS_Y;
        if (button == 0 && mx >= px && mx < px + 18 && my >= py && my < py + 18) {
            if (!spec.formulaInputs().isEmpty() || !spec.formulaOutputs().isEmpty()) {
                applyJeiFormula(List.of(), List.of());
            } else {
                playClick(1.0F);
            }
            return true;
        }

        // 2. 左键按下底部「合成配方」中的某物品 → 启动拖拽
        if (button == 0) {
            for (FormulaHitBox hb : formulaHitBoxes) {
                if (mx >= hb.x() && mx < hb.x() + 18 && my >= hb.y() && my < hb.y() + 18) {
                    dragging = new DraggingFormula(hb.entry().stack().copyWithCount(1), hb.entry().count(), hb.isOutput());
                    playClick(1.15F);
                    return true;
                }
            }
        }

        // 3. 处理左栏 & 右栏点击（▲/▼ 调数、+ 同口加行、右键清空/删行）
        if (handleColumnClick(x, y, cachedLeftRows, leftScroll, false, mx, my, button)) return true;
        if (handleColumnClick(x, y, cachedRightRows, rightScroll, true, mx, my, button)) return true;

        return super.mouseClicked(mouseX, mouseY, button);
    }

    private boolean handleColumnClick(
        int x,
        int y,
        List<FlatRow> rows,
        int scroll,
        boolean isOutput,
        int mx,
        int my,
        int button
    ) {
        int colLeft = isOutput ? (x + 132) : (x + 22);
        int slotX = x + (isOutput ? RIGHT_SLOT_X : LEFT_SLOT_X);
        int qtyX0 = x + (isOutput ? RIGHT_QTY_X0 : LEFT_QTY_X0);
        int qtyX1 = x + (isOutput ? RIGHT_QTY_X1 : LEFT_QTY_X1);

        for (int vis = 0; vis < VISIBLE_ROWS; vis++) {
            int idx = scroll + vis;
            if (idx >= rows.size()) break;
            FlatRow r = rows.get(idx);
            int rowY = y + ROW_START_Y + vis * ROW_H;
            int slotY = rowY + 6;

            // 同口 "+" 新增一行子物品
            if (button == 0 && r.isLastOfPort() && mx >= colLeft + 2 && mx < colLeft + 14 && my >= slotY + 18 && my < slotY + 27) {
                addSubItemRow(isOutput, r.portIndex());
                playClick(1.2F);
                return true;
            }

            // 右键点击物品槽：有物则清空物品，空槽且同口多行则删除该多余子行
            if (button == 1 && mx >= slotX && mx < slotX + 18 && my >= slotY && my < slotY + 18) {
                if (r.entry().hasItem()) {
                    updatePortItem(isOutput, r.portIndex(), r.itemIndex(), new PortItemEntry(ItemStack.EMPTY, 1, false));
                } else {
                    removeSubItemRowIfMultiple(isOutput, r.portIndex(), r.itemIndex());
                }
                playClick(0.85F);
                return true;
            }

            // 左键点击上/下箭头微调数量
            if (button == 0 && mx >= qtyX0 && mx <= qtyX1) {
                int step = Screen.hasShiftDown() ? 10 : 1;
                if (my >= rowY && my <= rowY + 11) {
                    adjustRowQuantity(r, +step);
                    return true;
                }
                if (my >= rowY + 21 && my <= rowY + ROW_H) {
                    adjustRowQuantity(r, -step);
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public boolean mouseReleased(double mouseX, double mouseY, int button) {
        if (dragging != null && button == 0) {
            DraggingFormula dropped = dragging;
            dragging = null;
            if (tryDropFormulaOntoColumn((int) mouseX, (int) mouseY, dropped)) {
                playClick(1.3F);
                return true;
            }
            return true;
        }
        return super.mouseReleased(mouseX, mouseY, button);
    }

    private boolean tryDropFormulaOntoColumn(int mx, int my, DraggingFormula dropped) {
        int x = this.leftPos;
        int y = this.topPos;
        boolean targetOut = dropped.fromOutput();
        List<FlatRow> rows = targetOut ? cachedRightRows : cachedLeftRows;
        int scroll = targetOut ? rightScroll : leftScroll;
        int areaX0 = x + (targetOut ? 130 : 20);
        int areaX1 = x + (targetOut ? 228 : 118);

        for (int vis = 0; vis < VISIBLE_ROWS; vis++) {
            int idx = scroll + vis;
            if (idx >= rows.size()) break;
            int rowY = y + ROW_START_Y + vis * ROW_H;
            if (mx >= areaX0 && mx <= areaX1 && my >= rowY && my < rowY + ROW_H) {
                FlatRow r = rows.get(idx);
                updatePortItem(targetOut, r.portIndex(), r.itemIndex(),
                    new PortItemEntry(dropped.stack().copyWithCount(1), dropped.count(), false));
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY == 0) return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
        int mx = (int) mouseX;
        int my = (int) mouseY;
        int x = this.leftPos;
        int y = this.topPos;
        int dir = scrollY > 0 ? 1 : -1;

        // 1. 优先检测是否悬停在某行的数量微调区 → 滚轮调数量 / 1 下滚切「可复用」
        if (tryScrollQuantity(x, y, cachedLeftRows, leftScroll, false, mx, my, dir)) return true;
        if (tryScrollQuantity(x, y, cachedRightRows, rightScroll, true, mx, my, dir)) return true;

        // 2. 否则滚轮滚动对应左栏或右栏列表
        if (my >= y + ROW_START_Y && my < y + ROW_START_Y + VISIBLE_ROWS * ROW_H) {
            if (mx >= x + 18 && mx < x + 128 && cachedLeftRows.size() > VISIBLE_ROWS) {
                leftScroll = Math.max(0, Math.min(cachedLeftRows.size() - VISIBLE_ROWS, leftScroll - dir));
                return true;
            }
            if (mx >= x + 128 && mx < x + 238 && cachedRightRows.size() > VISIBLE_ROWS) {
                rightScroll = Math.max(0, Math.min(cachedRightRows.size() - VISIBLE_ROWS, rightScroll - dir));
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    private boolean tryScrollQuantity(
        int x,
        int y,
        List<FlatRow> rows,
        int scroll,
        boolean isOutput,
        int mx,
        int my,
        int dir
    ) {
        int qtyX0 = x + (isOutput ? RIGHT_QTY_X0 : LEFT_QTY_X0);
        int qtyX1 = x + (isOutput ? RIGHT_QTY_X1 : LEFT_QTY_X1);
        if (mx < qtyX0 || mx > qtyX1) return false;

        for (int vis = 0; vis < VISIBLE_ROWS; vis++) {
            int idx = scroll + vis;
            if (idx >= rows.size()) break;
            int rowY = y + ROW_START_Y + vis * ROW_H;
            if (my >= rowY && my < rowY + ROW_H) {
                int step = Screen.hasShiftDown() ? 10 : 1;
                adjustRowQuantity(rows.get(idx), dir * step);
                return true;
            }
        }
        return false;
    }

    private void adjustRowQuantity(FlatRow r, int delta) {
        PortItemEntry old = r.entry();
        if (!r.isOutput()) {
            // 原料口：数量为 1 时再向下滚 → 切换为「可复用」；在「可复用」态向上滚 → 回到 1
            if (old.reusable()) {
                if (delta > 0) {
                    updatePortItem(false, r.portIndex(), r.itemIndex(), new PortItemEntry(old.stack(), Math.max(1, delta), false));
                    playClick(1.15F);
                }
                return;
            }
            if (delta < 0 && old.count() <= 1) {
                updatePortItem(false, r.portIndex(), r.itemIndex(), new PortItemEntry(old.stack(), 1, true));
                playClick(0.95F);
                return;
            }
            int next = Math.max(1, Math.min(999, old.count() + delta));
            updatePortItem(false, r.portIndex(), r.itemIndex(), new PortItemEntry(old.stack(), next, false));
            playClick(delta > 0 ? 1.15F : 0.95F);
        } else {
            int next = Math.max(1, Math.min(999, old.count() + delta));
            updatePortItem(true, r.portIndex(), r.itemIndex(), new PortItemEntry(old.stack(), next, false));
            playClick(delta > 0 ? 1.15F : 0.95F);
        }
    }

    // ==================== 数据更新辅助 ====================

    private void updatePortItem(boolean isOutput, int portIndex, int itemIndex, PortItemEntry replacement) {
        List<PortBinding> inputs = new ArrayList<>(spec.inputPorts());
        List<PortBinding> outputs = new ArrayList<>(spec.outputPorts());
        List<PortBinding> target = isOutput ? outputs : inputs;
        if (portIndex < 0 || portIndex >= target.size()) return;

        PortBinding oldPort = target.get(portIndex);
        List<PortItemEntry> items = new ArrayList<>(oldPort.items());
        if (items.isEmpty()) items.add(new PortItemEntry(ItemStack.EMPTY, 1, false));
        if (itemIndex < 0 || itemIndex >= items.size()) return;
        items.set(itemIndex, replacement);
        target.set(portIndex, new PortBinding(oldPort.code(), oldPort.pos(), items));

        commitSpec(new ContractSpec(
            spec.dimension(), inputs, outputs, spec.formulaInputs(), spec.formulaOutputs(),
            spec.networkId(), spec.frogAddress(), spec.label()
        ));
    }

    private void addSubItemRow(boolean isOutput, int portIndex) {
        List<PortBinding> inputs = new ArrayList<>(spec.inputPorts());
        List<PortBinding> outputs = new ArrayList<>(spec.outputPorts());
        List<PortBinding> target = isOutput ? outputs : inputs;
        if (portIndex < 0 || portIndex >= target.size()) return;

        PortBinding oldPort = target.get(portIndex);
        List<PortItemEntry> items = new ArrayList<>(oldPort.items());
        if (items.size() >= 8) return;
        items.add(new PortItemEntry(ItemStack.EMPTY, 1, false));
        target.set(portIndex, new PortBinding(oldPort.code(), oldPort.pos(), items));

        commitSpec(new ContractSpec(
            spec.dimension(), inputs, outputs, spec.formulaInputs(), spec.formulaOutputs(),
            spec.networkId(), spec.frogAddress(), spec.label()
        ));
    }

    private void removeSubItemRowIfMultiple(boolean isOutput, int portIndex, int itemIndex) {
        List<PortBinding> inputs = new ArrayList<>(spec.inputPorts());
        List<PortBinding> outputs = new ArrayList<>(spec.outputPorts());
        List<PortBinding> target = isOutput ? outputs : inputs;
        if (portIndex < 0 || portIndex >= target.size()) return;

        PortBinding oldPort = target.get(portIndex);
        List<PortItemEntry> items = new ArrayList<>(oldPort.items());
        if (items.size() <= 1 || itemIndex < 0 || itemIndex >= items.size()) return;
        items.remove(itemIndex);
        target.set(portIndex, new PortBinding(oldPort.code(), oldPort.pos(), items));

        commitSpec(new ContractSpec(
            spec.dimension(), inputs, outputs, spec.formulaInputs(), spec.formulaOutputs(),
            spec.networkId(), spec.frogAddress(), spec.label()
        ));
    }

    private void drawCenteredNoShadow(GuiGraphics g, String text, int cx, int y, int color) {
        g.drawString(this.font, text, cx - this.font.width(text) / 2, y, color, false);
    }

    private void playClick(float pitch) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            mc.player.playNotifySound(SoundEvents.UI_BUTTON_CLICK.value(), SoundSource.PLAYERS, 0.45F, pitch);
        }
    }
}
