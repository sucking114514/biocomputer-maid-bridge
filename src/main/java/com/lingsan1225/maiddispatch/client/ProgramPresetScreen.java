package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads;
import com.lingsan1225.maiddispatch.phone.ProgramPresetData;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgramMenu;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * 能工智人「程序预设库」管理界面：
 * - 从能工智人编程界面打开：支持保存当前拼图为命名预设、加载预设到当前能工智人、删除自建预设；
 * - 从 Progravity OS 手机打开：支持查看全部内置/自建预设、删除自建预设。
 */
public class ProgramPresetScreen extends Screen {
    private final Screen parent;
    @Nullable
    private final ComputerProgramMenu computerMenu;

    private int panelLeft;
    private int panelTop;
    private int panelWidth;
    private int panelHeight;
    private int scroll = 0;
    private Component feedback = Component.empty();

    private EditBox nameInput;
    private EditBox descInput;

    public ProgramPresetScreen(Screen parent, @Nullable ComputerProgramMenu computerMenu) {
        super(Component.translatable("gui.biocomputer_maid_bridge.preset_title"));
        this.parent = parent;
        this.computerMenu = computerMenu;
    }

    @Override
    protected void init() {
        super.init();
        this.panelWidth = Math.min(360, this.width - 24);
        this.panelHeight = Math.min(236, this.height - 24);
        this.panelLeft = (this.width - this.panelWidth) / 2;
        this.panelTop = (this.height - this.panelHeight) / 2;

        PacketDistributor.sendToServer(new PhoneSyncPayloads.PresetActionPayload(
            PhoneSyncPayloads.PresetAction.REQUEST_LIST, "", ""
        ));
        rebuildControls();
    }

    private void rebuildControls() {
        this.clearWidgets();

        // 返回按钮
        this.addRenderableWidget(Button.builder(
            Component.translatable("gui.biocomputer_maid_bridge.preset_back"),
            b -> Minecraft.getInstance().setScreen(parent)
        ).bounds(panelLeft + panelWidth - 44, panelTop + 5, 38, 15).build());

        int listTop = panelTop + 28;
        if (computerMenu != null) {
            // 保存当前拼图栏
            int wName = 104;
            int wBtn = 76;
            int wDesc = panelWidth - 16 - wName - wBtn - 8;

            this.nameInput = new EditBox(this.font, panelLeft + 8, listTop, wName, 16, Component.translatable("gui.biocomputer_maid_bridge.preset_name_label"));
            this.nameInput.setMaxLength(32);
            this.nameInput.setHint(Component.translatable("gui.biocomputer_maid_bridge.preset_name_hint"));
            this.addRenderableWidget(this.nameInput);

            this.descInput = new EditBox(this.font, panelLeft + 8 + wName + 4, listTop, Math.max(50, wDesc), 16, Component.translatable("gui.biocomputer_maid_bridge.preset_desc_label"));
            this.descInput.setMaxLength(64);
            this.descInput.setHint(Component.translatable("gui.biocomputer_maid_bridge.preset_desc_hint"));
            this.addRenderableWidget(this.descInput);

            this.addRenderableWidget(Button.builder(
                Component.translatable("gui.biocomputer_maid_bridge.preset_save"),
                b -> PacketDistributor.sendToServer(new PhoneSyncPayloads.PresetActionPayload(
                    PhoneSyncPayloads.PresetAction.SAVE_FROM_MENU,
                    nameInput.getValue(),
                    descInput.getValue()
                ))
            ).bounds(panelLeft + panelWidth - 8 - wBtn, listTop, wBtn, 16).build());

            listTop += 24;
        }

        // 预设列表按钮行
        List<PhoneClientHandlers.PresetMeta> list = PhoneClientHandlers.getPresetCache();
        int listBottom = panelTop + panelHeight - 24;
        int rowH = 28;
        int visible = Math.max(1, (listBottom - listTop) / rowH);
        int maxScroll = Math.max(0, list.size() - visible);
        if (scroll > maxScroll) scroll = maxScroll;

        for (int i = 0; i < visible && (i + scroll) < list.size(); i++) {
            PhoneClientHandlers.PresetMeta meta = list.get(i + scroll);
            int ry = listTop + i * rowH;
            int rx = panelLeft + panelWidth - 12;

            if (!meta.builtIn()) {
                this.addRenderableWidget(Button.builder(
                    Component.translatable("gui.biocomputer_maid_bridge.preset_delete"),
                    b -> PacketDistributor.sendToServer(new PhoneSyncPayloads.PresetActionPayload(
                        PhoneSyncPayloads.PresetAction.DELETE_PRESET, meta.name(), ""
                    ))
                ).bounds(rx - 26, ry + 5, 24, 16).build());
                rx -= 29;
            }

            if (computerMenu != null) {
                this.addRenderableWidget(Button.builder(
                    Component.translatable("gui.biocomputer_maid_bridge.preset_load"),
                    b -> PacketDistributor.sendToServer(new PhoneSyncPayloads.PresetActionPayload(
                        PhoneSyncPayloads.PresetAction.APPLY_TO_MENU, meta.name(), ""
                    ))
                ).bounds(rx - 40, ry + 5, 38, 16).build());
            }
        }
    }

    public void onServerUpdate(@Nullable Component feedback) {
        if (feedback != null && !feedback.getString().isBlank()) {
            this.feedback = feedback;
        }
        rebuildControls();
    }

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        int maxScroll = Math.max(0, PhoneClientHandlers.getPresetCache().size() - 4);
        scroll = Math.max(0, Math.min(maxScroll, scroll - (int) Math.signum(scrollY)));
        rebuildControls();
        return true;
    }

    @Override
    public void renderBackground(GuiGraphics gg, int mouseX, int mouseY, float partialTick) {
        super.renderBackground(gg, mouseX, mouseY, partialTick);

        gg.fill(panelLeft - 2, panelTop - 2, panelLeft + panelWidth + 2, panelTop + panelHeight + 2, 0xFF9C7A3C);
        gg.fill(panelLeft, panelTop, panelLeft + panelWidth, panelTop + panelHeight, 0xFF171C26);
        gg.fill(panelLeft, panelTop, panelLeft + panelWidth, panelTop + 24, 0xFF212938);
        gg.drawString(this.font, "❖ " + this.title.getString(), panelLeft + 8, panelTop + 8, 0xFF5CE1D2, true);

        int listTop = panelTop + (computerMenu != null ? 52 : 28);
        int listBottom = panelTop + panelHeight - 24;
        gg.fill(panelLeft + 8, listTop, panelLeft + panelWidth - 8, listBottom, 0xFF10141C);
        gg.renderOutline(panelLeft + 8, listTop, panelWidth - 16, listBottom - listTop, 0xFF2B3548);

        List<PhoneClientHandlers.PresetMeta> list = PhoneClientHandlers.getPresetCache();
        if (list.isEmpty()) {
            gg.drawCenteredString(
                this.font,
                Component.translatable("gui.biocomputer_maid_bridge.preset_empty"),
                panelLeft + panelWidth / 2,
                (listTop + listBottom) / 2 - 4,
                0xFF7D889B
            );
        } else {
            int rowH = 28;
            int visible = Math.max(1, (listBottom - listTop) / rowH);
            for (int i = 0; i < visible && (i + scroll) < list.size(); i++) {
                PhoneClientHandlers.PresetMeta meta = list.get(i + scroll);
                int ry = listTop + i * rowH;
                gg.fill(panelLeft + 10, ry + 2, panelLeft + panelWidth - 10, ry + rowH - 2, 0xFF1B2331);
                int buttonsW = (!meta.builtIn() ? 29 : 0) + (computerMenu != null ? 41 : 0);
                int maxRowTextW = Math.max(40, panelWidth - 28 - buttonsW);
                String tag = Component.translatable(meta.builtIn()
                    ? "gui.biocomputer_maid_bridge.preset_tag_builtin"
                    : "gui.biocomputer_maid_bridge.preset_tag_custom").getString();
                String displayName = ProgramPresetData.displayNameComponent(meta.name()).getString();
                String titleLine = tag + "§f" + displayName;
                if (this.font.width(titleLine) > maxRowTextW) {
                    titleLine = this.font.plainSubstrByWidth(titleLine, maxRowTextW - 6) + "…";
                }
                gg.drawString(this.font, titleLine, panelLeft + 14, ry + 5, 0xFFFFFFFF, false);
                String descText = ProgramPresetData.displayDescComponent(meta.description()).getString();
                String sub = descText.isBlank()
                    ? Component.translatable("gui.biocomputer_maid_bridge.preset_author", meta.author()).getString()
                    : descText;
                int maxSubW = Math.min(panelWidth - 114, maxRowTextW);
                if (this.font.width(sub) > maxSubW) {
                    sub = this.font.plainSubstrByWidth(sub, maxSubW - 8) + "…";
                }
                gg.drawString(this.font, sub, panelLeft + 14, ry + 16, 0xFF8B97AB, false);
            }
        }

        // 底部状态提示
        String feedbackText = feedback == null ? "" : feedback.getString();
        if (!feedbackText.isBlank()) {
            int maxFooterW = panelWidth - 20;
            if (this.font.width(feedbackText) > maxFooterW) {
                feedbackText = this.font.plainSubstrByWidth(feedbackText, maxFooterW - 6) + "…";
            }
            gg.drawString(this.font, feedbackText, panelLeft + 10, panelTop + panelHeight - 16, 0xFF7CE8A0, false);
        } else if (computerMenu == null) {
            String footer = Component.translatable("gui.biocomputer_maid_bridge.preset_footer_hint").getString();
            int maxFooterW = panelWidth - 20;
            if (this.font.width(footer) > maxFooterW) {
                footer = this.font.plainSubstrByWidth(footer, maxFooterW - 6) + "…";
            }
            gg.drawString(this.font, footer, panelLeft + 10, panelTop + panelHeight - 16, 0xFF8A96AA, false);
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
