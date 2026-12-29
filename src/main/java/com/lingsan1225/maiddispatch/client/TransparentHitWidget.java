package com.lingsan1225.maiddispatch.client;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.network.chat.Component;
import org.jetbrains.annotations.Nullable;

/**
 * 零视觉侵入的透明交互热区控件（AbstractWidget）：
 * - 自身不绘制任何像素，完整保留原有 GuiGraphics 自绘视觉与交互手感；
 * - 注册到 Screen.children() 后，可供无障碍阅读器与自动化测试（如 MCPFabric 的 get_ui / click_widget）
 *   精确识别边界坐标、可读名称并触发左键/右键点击回调。
 */
public class TransparentHitWidget extends AbstractWidget {
    private final Runnable onPress;
    @Nullable
    private final Runnable onRightClick;

    public TransparentHitWidget(int x, int y, int width, int height, Component message, Runnable onPress) {
        this(x, y, width, height, message, onPress, null);
    }

    public TransparentHitWidget(
        int x,
        int y,
        int width,
        int height,
        Component message,
        Runnable onPress,
        @Nullable Runnable onRightClick
    ) {
        super(x, y, width, height, message);
        this.onPress = onPress;
        this.onRightClick = onRightClick;
    }

    @Override
    protected void renderWidget(GuiGraphics guiGraphics, int mouseX, int mouseY, float partialTick) {
        // 保持 100% 透明，由外层 Screen 的自定义 GuiGraphics 代码负责渲染
    }

    @Override
    public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (this.active && this.visible && this.isMouseOver(mouseX, mouseY)) {
            if (button == 1 && this.onRightClick != null) {
                this.onRightClick.run();
                return true;
            }
        }
        return super.mouseClicked(mouseX, mouseY, button);
    }

    @Override
    public void onClick(double mouseX, double mouseY) {
        if (this.active && this.visible && this.onPress != null) {
            this.onPress.run();
        }
    }

    @Override
    public void playDownSound(SoundManager handler) {
        // 保持原有自绘热区静默手感，避免多余点击音
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput narrationElementOutput) {
        narrationElementOutput.add(NarratedElementType.TITLE, this.getMessage());
    }
}
