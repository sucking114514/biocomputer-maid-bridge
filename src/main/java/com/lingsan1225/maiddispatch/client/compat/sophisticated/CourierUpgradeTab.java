package com.lingsan1225.maiddispatch.client.compat.sophisticated;

import com.lingsan1225.maiddispatch.compat.sophisticated.CourierUpgradeContainer;
import com.lingsan1225.maiddispatch.maid.BackpackCourierBinding;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.p3pp3rf1y.sophisticatedcore.client.gui.StorageScreenBase;
import net.p3pp3rf1y.sophisticatedcore.client.gui.UpgradeSettingsTab;
import net.p3pp3rf1y.sophisticatedcore.client.gui.controls.WidgetBase;
import net.p3pp3rf1y.sophisticatedcore.client.gui.utils.Dimension;
import net.p3pp3rf1y.sophisticatedcore.client.gui.utils.GuiHelper;
import net.p3pp3rf1y.sophisticatedcore.client.gui.utils.Position;

import java.lang.reflect.Field;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * 精妙背包侧边「快递升级」标签页（仅客户端）：
 * - 左侧 1 格标准物品槽：放入车万女仆「隙间（WirelessIO）」；
 * - 右侧「绑定此包 / 解绑」按钮：将本背包的全局 UUID 写入隙间；
 * - 下方加宽双行自动换行状态说明框，清晰完整展示绑定状态与提示。
 */
public class CourierUpgradeTab extends UpgradeSettingsTab<CourierUpgradeContainer> {
    private static final int SLOT_REL_X = 4;
    private static final int SLOT_REL_Y = 24;
    private static final Field SLOT_X_FIELD = findSlotField("x");
    private static final Field SLOT_Y_FIELD = findSlotField("y");

    private static Field findSlotField(String name) {
        try {
            Field f = Slot.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    public CourierUpgradeTab(CourierUpgradeContainer upgradeContainer, Position position, StorageScreenBase<?> screen) {
        super(
            upgradeContainer,
            position,
            screen,
            Component.translatable("gui.biocomputer_maid_bridge.courier_upgrade.title"),
            Component.translatable("gui.biocomputer_maid_bridge.courier_upgrade.tooltip")
        );

        // 主按钮：绑定到此背包（已绑定时显示绿色 ✓ 已绑定）
        addHideableChild(new CourierActionButton(
            new Position(x + 25, y + 24),
            new Dimension(68, 18),
            () -> {
                if (!getContainer().hasIoInSlot()) {
                    return Component.translatable("gui.biocomputer_maid_bridge.courier_upgrade.btn_bind");
                }
                return getContainer().isBoundToThisBackpack()
                    ? Component.translatable("gui.biocomputer_maid_bridge.courier_upgrade.btn_bound")
                    : Component.translatable("gui.biocomputer_maid_bridge.courier_upgrade.btn_bind");
            },
            () -> getContainer().hasIoInSlot(),
            () -> getContainer().isBoundToThisBackpack(),
            () -> {
                if (getContainer().hasIoInSlot()) {
                    getContainer().requestBind();
                }
            },
            () -> List.of(Component.translatable("gui.biocomputer_maid_bridge.courier_upgrade.btn_bind_tip"))
        ));

        // 副按钮：解除绑定
        addHideableChild(new CourierActionButton(
            new Position(x + 96, y + 24),
            new Dimension(38, 18),
            () -> Component.translatable("gui.biocomputer_maid_bridge.courier_upgrade.btn_unbind"),
            () -> getContainer().isBoundToAnyBackpack(),
            () -> false,
            () -> {
                if (getContainer().isBoundToAnyBackpack()) {
                    getContainer().requestUnbind();
                }
            },
            () -> List.of(Component.translatable("gui.biocomputer_maid_bridge.courier_upgrade.btn_unbind_tip"))
        ));

        // 底部加宽状态说明框（130×26，自动换行完整显示，绝不截断）
        addHideableChild(new StatusBarWidget(new Position(x + 4, y + 46), new Dimension(130, 26)));
    }

    @Override
    protected void renderBg(GuiGraphics guiGraphics, Minecraft minecraft, int mouseX, int mouseY) {
        super.renderBg(guiGraphics, minecraft, mouseX, mouseY);
        if (getContainer().isOpen()) {
            GuiHelper.renderSlotsBackground(guiGraphics, x + SLOT_REL_X, y + SLOT_REL_Y, 1, 1, 0);
        }
    }

    @Override
    protected void moveSlotsToTab() {
        List<Slot> slots = getContainer().getSlots();
        if (slots.isEmpty()) return;
        Slot slot = slots.getFirst();
        int targetX = x - screen.getGuiLeft() + SLOT_REL_X + 1;
        int targetY = y - screen.getGuiTop() + SLOT_REL_Y + 1;
        try {
            if (SLOT_X_FIELD != null) SLOT_X_FIELD.setInt(slot, targetX);
            if (SLOT_Y_FIELD != null) SLOT_Y_FIELD.setInt(slot, targetY);
        } catch (IllegalAccessException ignored) {
        }
    }

    private final class CourierActionButton extends WidgetBase {
        private final Supplier<Component> labelSupplier;
        private final BooleanSupplier enabledSupplier;
        private final BooleanSupplier activeGreenSupplier;
        private final Runnable onPress;
        private final Supplier<List<Component>> tooltipSupplier;

        private CourierActionButton(
            Position position,
            Dimension dimension,
            Supplier<Component> labelSupplier,
            BooleanSupplier enabledSupplier,
            BooleanSupplier activeGreenSupplier,
            Runnable onPress,
            Supplier<List<Component>> tooltipSupplier
        ) {
            super(position, dimension);
            this.labelSupplier = labelSupplier;
            this.enabledSupplier = enabledSupplier;
            this.activeGreenSupplier = activeGreenSupplier;
            this.onPress = onPress;
            this.tooltipSupplier = tooltipSupplier;
        }

        @Override
        protected void renderBg(GuiGraphics guiGraphics, Minecraft minecraft, int mouseX, int mouseY) {
            boolean enabled = enabledSupplier.getAsBoolean();
            boolean green = activeGreenSupplier.getAsBoolean();
            boolean hovered = enabled && isMouseOver(mouseX, mouseY);

            int bg;
            int border;
            if (!enabled) {
                bg = 0xFF6B6B6B;
                border = 0xFF474747;
            } else if (green) {
                bg = hovered ? 0xFF2D7D5B : 0xFF23664A;
                border = 0xFF56D49F;
            } else {
                bg = hovered ? 0xFF4A6B82 : 0xFF395467;
                border = hovered ? 0xFF9CD4F2 : 0xFF253744;
            }

            guiGraphics.fill(x, y, x + getWidth(), y + getHeight(), border);
            guiGraphics.fill(x + 1, y + 1, x + getWidth() - 1, y + getHeight() - 1, bg);
        }

        @Override
        protected void renderWidget(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTicks) {
            boolean enabled = enabledSupplier.getAsBoolean();
            Component label = labelSupplier.get();
            int color = enabled ? 0xFFFFFFFF : 0xFFB0B0B0;
            int textW = font.width(label);
            int tx = x + Math.max(2, (getWidth() - textW) / 2);
            int ty = y + (getHeight() - 8) / 2;
            guiGraphics.drawString(font, label, tx, ty, color, true);
        }

        @Override
        public boolean mouseClicked(double mouseX, double mouseY, int button) {
            if (button == 0 && visible && enabledSupplier.getAsBoolean() && isMouseOver(mouseX, mouseY)) {
                minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
                onPress.run();
                return true;
            }
            return false;
        }

        @Override
        public void renderTooltip(Screen screen, GuiGraphics guiGraphics, int mouseX, int mouseY) {
            if (visible && isMouseOver(mouseX, mouseY)) {
                GuiHelper.renderTooltip(screen, guiGraphics, tooltipSupplier.get(), mouseX, mouseY);
            }
        }

        @Override
        public void updateNarration(NarrationElementOutput narrationElementOutput) {
            // no-op
        }
    }

    private final class StatusBarWidget extends WidgetBase {
        private StatusBarWidget(Position position, Dimension dimension) {
            super(position, dimension);
        }

        @Override
        protected void renderBg(GuiGraphics guiGraphics, Minecraft minecraft, int mouseX, int mouseY) {
            guiGraphics.fill(x, y, x + getWidth(), y + getHeight(), 0x66222222);
            guiGraphics.renderOutline(x, y, getWidth(), getHeight(), 0x55444444);
        }

        @Override
        protected void renderWidget(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTicks) {
            ItemStack io = getContainer().getIoStack();
            Component text;
            int color;
            if (io.isEmpty()) {
                text = Component.translatable("gui.biocomputer_maid_bridge.courier_upgrade.status_empty");
                color = 0xFFE5E5E5;
            } else if (getContainer().isBoundToThisBackpack()) {
                text = Component.translatable("gui.biocomputer_maid_bridge.courier_upgrade.status_bound_here");
                color = 0xFF7CF5B8;
            } else {
                BackpackCourierBinding b = BackpackCourierBinding.get(io);
                if (b != null) {
                    text = Component.translatable("gui.biocomputer_maid_bridge.courier_upgrade.status_bound_other");
                    color = 0xFFFFD479;
                } else {
                    text = Component.translatable("gui.biocomputer_maid_bridge.courier_upgrade.status_ready");
                    color = 0xFF8BE2FF;
                }
            }
            List<FormattedCharSequence> lines = font.split(text, getWidth() - 8);
            int totalTextH = Math.min(2, lines.size()) * 10;
            int startY = y + Math.max(3, (getHeight() - totalTextH) / 2);
            for (int i = 0; i < Math.min(2, lines.size()); i++) {
                guiGraphics.drawString(font, lines.get(i), x + 4, startY + i * 10, color, true);
            }
        }

        @Override
        public void updateNarration(NarrationElementOutput narrationElementOutput) {
            // no-op
        }
    }
}
