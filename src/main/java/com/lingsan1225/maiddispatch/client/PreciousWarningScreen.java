package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 选区包含贵重方块时的防误拆二次确认警告弹窗：
 * 玩家可选择「取消区域选择」或「无视警告强制执行」。
 */
public class PreciousWarningScreen extends Screen {
    private final BlockPos minPos;
    private final BlockPos maxPos;
    private final List<Map.Entry<String, Integer>> entries;

    private int boxLeft;
    private int boxTop;
    private int boxWidth;
    private int boxHeight;
    private int scroll = 0;

    public PreciousWarningScreen(BlockPos minPos, BlockPos maxPos, Map<String, Integer> foundBlocks) {
        super(Component.translatable("gui.biocomputer_maid_bridge.precious_title"));
        this.minPos = minPos;
        this.maxPos = maxPos;
        this.entries = new ArrayList<>(foundBlocks.entrySet());
    }

    @Override
    protected void init() {
        super.init();
        this.boxWidth = Math.min(310, this.width - 24);
        this.boxHeight = Math.min(200, this.height - 24);
        this.boxLeft = (this.width - this.boxWidth) / 2;
        this.boxTop = (this.height - this.boxHeight) / 2;

        int btnY = boxTop + boxHeight - 28;
        int halfW = (boxWidth - 26) / 2;

        // 默认安全选项：取消区域选择
        this.addRenderableWidget(Button.builder(
            Component.translatable("gui.biocomputer_maid_bridge.precious_cancel"),
            b -> {
                PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneContactActionPayload(
                    PhoneSyncPayloads.ContactAction.CANCEL_PRECIOUS_SELECTION, 0, ""
                ));
                onClose();
            }
        ).bounds(boxLeft + 10, btnY, halfW, 20).build());

        // 危险放行选项：无视警告强制执行
        this.addRenderableWidget(Button.builder(
            Component.translatable("gui.biocomputer_maid_bridge.precious_force"),
            b -> {
                PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneContactActionPayload(
                    PhoneSyncPayloads.ContactAction.CONFIRM_PRECIOUS_SELECTION, 0, ""
                ));
                onClose();
            }
        ).bounds(boxLeft + 16 + halfW, btnY, halfW, 20).build());
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        int maxScroll = Math.max(0, entries.size() - 6);
        scroll = Math.max(0, Math.min(maxScroll, scroll - (int) Math.signum(scrollY)));
        return true;
    }

    @Override
    public void renderBackground(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        super.renderBackground(gg, mouseX, mouseY, partialTick);

        gg.fill(boxLeft - 2, boxTop - 2, boxLeft + boxWidth + 2, boxTop + boxHeight + 2, 0xFFD94A38);
        gg.fill(boxLeft, boxTop, boxLeft + boxWidth, boxTop + boxHeight, 0xFF1D1719);

        // 红色告警顶栏
        gg.fill(boxLeft, boxTop, boxLeft + boxWidth, boxTop + 24, 0xFF5A1F1D);
        gg.drawCenteredString(this.font, "⚠ " + this.title.getString(), boxLeft + boxWidth / 2, boxTop + 8, 0xFFFFD670);

        String areaLine = Component.translatable(
            "gui.biocomputer_maid_bridge.precious_area_line",
            minPos.getX(), minPos.getY(), minPos.getZ(),
            maxPos.getX(), maxPos.getY(), maxPos.getZ()
        ).getString();
        int maxAreaW = boxWidth - 20;
        if (this.font.width(areaLine) > maxAreaW) {
            areaLine = this.font.plainSubstrByWidth(areaLine, maxAreaW - 6) + "…";
        }
        gg.drawString(this.font, areaLine, boxLeft + 10, boxTop + 31, 0xFFEAE0D5, false);

        int listTop = boxTop + 46;
        int listBottom = boxTop + boxHeight - 36;
        gg.fill(boxLeft + 10, listTop, boxLeft + boxWidth - 10, listBottom, 0xFF130F11);
        gg.renderOutline(boxLeft + 10, listTop, boxWidth - 20, listBottom - listTop, 0xFF6B322E);

        int rowH = 14;
        int visible = Math.max(1, (listBottom - listTop - 6) / rowH);
        for (int i = 0; i < visible && (i + scroll) < entries.size(); i++) {
            Map.Entry<String, Integer> e = entries.get(i + scroll);
            int ry = listTop + 4 + i * rowH;
            gg.drawString(this.font, "• " + e.getKey(), boxLeft + 16, ry, 0xFFFFB284, false);
            String countStr = "× " + e.getValue();
            gg.drawString(this.font, countStr, boxLeft + boxWidth - 18 - this.font.width(countStr), ry, 0xFFFF6E6E, false);
        }
    }

    @Override
    public void render(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        super.render(gg, mouseX, mouseY, partialTick);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
