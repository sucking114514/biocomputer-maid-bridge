package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.compat.ModCompat;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.resources.ResourceLocation;

/**
 * 黄铜工业风九宫格面板统一绘制助手：
 * <ul>
 *   <li>当安装 {@code create_biotech} 时，100% 复用其原生黄铜九宫格 Sprites；</li>
 *   <li>未安装 {@code create_biotech} 时，自动降级为风格一致的深棕黄铜多层描边面板绘制，绝不出现缺失紫黑贴图。</li>
 * </ul>
 */
public final class BrassUiHelper {
    private static final ResourceLocation SPRITE_WORKSPACE = ResourceLocation.fromNamespaceAndPath("create_biotech", "biocomputing/brass/workspace");
    private static final ResourceLocation SPRITE_PALETTE = ResourceLocation.fromNamespaceAndPath("create_biotech", "biocomputing/brass/palette");
    private static final ResourceLocation SPRITE_CONSOLE = ResourceLocation.fromNamespaceAndPath("create_biotech", "biocomputing/brass/console");

    private BrassUiHelper() {}

    public static void drawWorkspace(GuiGraphics g, int x, int y, int w, int h) {
        if (ModCompat.isBiotechLoaded()) {
            g.blitSprite(SPRITE_WORKSPACE, x, y, w, h);
            return;
        }
        drawBrassFrame(g, x, y, w, h, 0xFF33291F, 0xFF241C15, 0xFFC89B4B, 0xFF6B4C24);
    }

    public static void drawPalette(GuiGraphics g, int x, int y, int w, int h) {
        if (ModCompat.isBiotechLoaded()) {
            g.blitSprite(SPRITE_PALETTE, x, y, w, h);
            return;
        }
        drawBrassFrame(g, x, y, w, h, 0xFF2D231A, 0xFF211912, 0xFFA47E3E, 0xFF4F381B);
    }

    public static void drawConsole(GuiGraphics g, int x, int y, int w, int h) {
        if (ModCompat.isBiotechLoaded()) {
            g.blitSprite(SPRITE_CONSOLE, x, y, w, h);
            return;
        }
        drawBrassFrame(g, x, y, w, h, 0xFF171E29, 0xFF101620, 0xFF9C7B42, 0xFF3A2C19);
    }

    private static void drawBrassFrame(
        GuiGraphics g, int x, int y, int w, int h,
        int topFill, int bottomFill, int outerRim, int innerRim
    ) {
        g.fillGradient(x, y, x + w, y + h, topFill, bottomFill);
        g.renderOutline(x, y, w, h, outerRim);
        if (w > 4 && h > 4) {
            g.renderOutline(x + 1, y + 1, w - 2, h - 2, innerRim);
        }
        // 四角黄铜铆钉点缀
        if (w >= 12 && h >= 12) {
            int rivet = 0xFFE6BE6A;
            g.fill(x + 2, y + 2, x + 4, y + 4, rivet);
            g.fill(x + w - 4, y + 2, x + w - 2, y + 4, rivet);
            g.fill(x + 2, y + h - 4, x + 4, y + h - 2, rivet);
            g.fill(x + w - 4, y + h - 4, x + w - 2, y + h - 2, rivet);
        }
    }
}
