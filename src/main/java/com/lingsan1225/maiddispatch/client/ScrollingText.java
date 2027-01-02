package com.lingsan1225.maiddispatch.client;

import net.minecraft.Util;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.List;

/**
 * 客户端文本排版与慢速往复「跑屏」渲染工具（零服务端依赖）：
 * <ul>
 *   <li>文本未超出可用宽度时按常规静态绘制，零额外开销；</li>
 *   <li>超出可用宽度时在指定像素区域内启用 Scissor 裁切，以约 24px/s 慢速往复滚动，并在两端各停顿约 1 秒；</li>
 *   <li>提供自动换行绘制辅助方法，返回末行底部的 Y 坐标，方便下方元素动态紧跟排版。</li>
 * </ul>
 */
public final class ScrollingText {
    private static final double SCROLL_SPEED_PX_PER_SEC = 24.0;
    private static final long END_PAUSE_MS = 1000L;

    private ScrollingText() {}

    /**
     * 计算往复跑屏的水平像素偏移量（0 .. overflow）。
     */
    public static float computePingPongOffset(int textWidth, int maxWidth, long elapsedMs) {
        int overflow = textWidth - maxWidth;
        if (overflow <= 0 || maxWidth <= 0) {
            return 0.0F;
        }
        long travelMs = Math.max(400L, Math.round((overflow * 1000.0) / SCROLL_SPEED_PX_PER_SEC));
        long halfCycleMs = END_PAUSE_MS + travelMs;
        long fullCycleMs = halfCycleMs * 2L;
        long t = Math.floorMod(Math.max(0L, elapsedMs), fullCycleMs);
        if (t < END_PAUSE_MS) {
            return 0.0F;
        }
        if (t < halfCycleMs) {
            double progress = (double) (t - END_PAUSE_MS) / (double) travelMs;
            return (float) (overflow * progress);
        }
        long backT = t - halfCycleMs;
        if (backT < END_PAUSE_MS) {
            return (float) overflow;
        }
        double progress = (double) (backT - END_PAUSE_MS) / (double) travelMs;
        return (float) (overflow * (1.0 - progress));
    }

    public static void draw(
        GuiGraphics g,
        Font font,
        Component text,
        int x,
        int y,
        int maxWidth,
        int color
    ) {
        draw(g, font, text, x, y, maxWidth, color, false, 0L);
    }

    public static void draw(
        GuiGraphics g,
        Font font,
        Component text,
        int x,
        int y,
        int maxWidth,
        int color,
        boolean dropShadow,
        long startTimeMs
    ) {
        if (maxWidth <= 0) return;
        int textWidth = font.width(text);
        if (textWidth <= maxWidth) {
            g.drawString(font, text, x, y, color, dropShadow);
            return;
        }
        long elapsed = Util.getMillis() - startTimeMs;
        float offset = computePingPongOffset(textWidth, maxWidth, elapsed);
        g.enableScissor(x, y - 1, x + maxWidth, y + font.lineHeight + 1);
        g.pose().pushPose();
        g.pose().translate(-offset, 0.0F, 0.0F);
        g.drawString(font, text, x, y, color, dropShadow);
        g.pose().popPose();
        g.disableScissor();
    }

    public static void draw(
        GuiGraphics g,
        Font font,
        String text,
        int x,
        int y,
        int maxWidth,
        int color
    ) {
        draw(g, font, text, x, y, maxWidth, color, false, 0L);
    }

    public static void draw(
        GuiGraphics g,
        Font font,
        String text,
        int x,
        int y,
        int maxWidth,
        int color,
        boolean dropShadow,
        long startTimeMs
    ) {
        if (text == null || text.isEmpty() || maxWidth <= 0) return;
        int textWidth = font.width(text);
        if (textWidth <= maxWidth) {
            g.drawString(font, text, x, y, color, dropShadow);
            return;
        }
        long elapsed = Util.getMillis() - startTimeMs;
        float offset = computePingPongOffset(textWidth, maxWidth, elapsed);
        g.enableScissor(x, y - 1, x + maxWidth, y + font.lineHeight + 1);
        g.pose().pushPose();
        g.pose().translate(-offset, 0.0F, 0.0F);
        g.drawString(font, text, x, y, color, dropShadow);
        g.pose().popPose();
        g.disableScissor();
    }

    /**
     * 左对齐自动换行绘制，返回末行结束后的底部 Y 坐标。
     */
    public static int drawWrapped(
        GuiGraphics g,
        Font font,
        Component text,
        int x,
        int y,
        int maxWidth,
        int color,
        boolean dropShadow
    ) {
        if (maxWidth <= 0) return y;
        List<FormattedCharSequence> lines = font.split(text, maxWidth);
        int curY = y;
        for (FormattedCharSequence line : lines) {
            g.drawString(font, line, x, curY, color, dropShadow);
            curY += font.lineHeight;
        }
        return curY;
    }

    /**
     * 居中自动换行绘制，返回末行结束后的底部 Y 坐标。
     */
    public static int drawCenteredWrapped(
        GuiGraphics g,
        Font font,
        Component text,
        int centerX,
        int y,
        int maxWidth,
        int color
    ) {
        if (maxWidth <= 0) return y;
        List<FormattedCharSequence> lines = font.split(text, maxWidth);
        int curY = y;
        for (FormattedCharSequence line : lines) {
            int lineW = font.width(line);
            g.drawString(font, line, centerX - lineW / 2, curY, color, true);
            curY += font.lineHeight;
        }
        return curY;
    }
}
