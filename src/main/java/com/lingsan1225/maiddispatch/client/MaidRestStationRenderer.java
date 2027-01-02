package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.AlertState;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlock;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.phone.StationNames;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;

/**
 * 女仆休息站 BlockEntityRenderer：
 * 1. 右上角轻薄黄铜电子显示屏：实时文字显示休息站名称、待命/总人数、队列数与告警提示；
 * 2. 左上角复古黄铜双铃座钟：随游戏内正常世界时间实时旋转的 3D 立体时针、分针与黄铜轴钉。
 */
public class MaidRestStationRenderer implements BlockEntityRenderer<MaidRestStationBlockEntity> {
    private static final ResourceLocation WHITE_TEX = ResourceLocation.fromNamespaceAndPath(
        BiocomputerMaidBridge.MOD_ID, "textures/misc/white.png"
    );
    private static final int LED_TITLE_MAX_WIDTH = 68;

    private final Font font;

    public MaidRestStationRenderer(BlockEntityRendererProvider.Context ctx) {
        this.font = ctx.getFont();
    }

    @Override
    public AABB getRenderBoundingBox(MaidRestStationBlockEntity be) {
        BlockPos p = be.getBlockPos();
        return new AABB(p.getX() - 1.5, p.getY(), p.getZ() - 1.5, p.getX() + 2.5, p.getY() + 2.5, p.getZ() + 2.5);
    }

    @Override
    public void render(MaidRestStationBlockEntity be, float partialTick, PoseStack poseStack, MultiBufferSource bufferSource, int packedLight, int packedOverlay) {
        BlockState state = be.getBlockState();
        if (!(state.getBlock() instanceof MaidRestStationBlock)) return;
        Direction facing = state.getValue(MaidRestStationBlock.FACING);
        Direction right = MaidRestStationBlock.getRightDirection(facing);

        float yRot = switch (facing) {
            case SOUTH -> 0f;
            case WEST -> -90f;
            case NORTH -> 180f;
            case EAST -> 90f;
            default -> 0f;
        };

        // 1. 渲染右上角电子显示屏
        renderStatusDisplay(be, poseStack, bufferSource, right, yRot);

        // 2. 渲染左上角动态拟真座钟指针
        renderClockHands(be, partialTick, poseStack, bufferSource, yRot, packedLight);
    }

    private void renderStatusDisplay(MaidRestStationBlockEntity be, PoseStack poseStack, MultiBufferSource bufferSource, Direction right, float yRot) {
        poseStack.pushPose();
        poseStack.translate(right.getStepX() + 0.5, 1.5, right.getStepZ() + 0.5);
        poseStack.mulPose(Axis.YP.rotationDegrees(yRot));

        // 屏幕正表面在 Z = +2.56/16（薄屏总厚 5px，居中在 5.5..10.5）
        poseStack.translate(0.0, 0.02, 2.56 / 16.0);
        float scale = 0.0095f;
        poseStack.scale(scale, -scale, scale);

        AlertState alert = be.getAlertState();
        int mainColor = switch (alert) {
            case FULL -> 0xFFCC33;
            case MISSING_SUPPLY -> 0xFF8833;
            case UNREACHABLE -> 0xFF5555;
            case NONE -> 0x6BFFCC;
        };
        int subColor = switch (alert) {
            case FULL -> 0xFFE688;
            case MISSING_SUPPLY -> 0xFFBB77;
            case UNREACHABLE -> 0xFF9999;
            case NONE -> 0xB8F5DF;
        };

        String title = StationNames.displayString(be.getStationName());
        if (font.width(title) > LED_TITLE_MAX_WIDTH) {
            int ellipsisW = font.width("..");
            title = font.plainSubstrByWidth(title, Math.max(0, LED_TITLE_MAX_WIDTH - ellipsisW)).trim() + "..";
        }

        String line2 = switch (alert) {
            case FULL -> Component.translatable("screen.biocomputer_maid_bridge.led_full").getString();
            case MISSING_SUPPLY -> Component.translatable("screen.biocomputer_maid_bridge.led_missing_supply").getString();
            case UNREACHABLE -> Component.translatable("screen.biocomputer_maid_bridge.led_unreachable").getString();
            case NONE -> Component.translatable("screen.biocomputer_maid_bridge.led_ready", be.getClientIdleCount(), be.getClientTotalCount()).getString();
        };

        String line3 = Component.translatable("screen.biocomputer_maid_bridge.led_sub", be.getClientSeatCount(), be.getClientQueueSize()).getString();

        drawCentered(poseStack, bufferSource, title, 0, -18, mainColor);
        drawCentered(poseStack, bufferSource, line2, 0, -4, mainColor);
        drawCentered(poseStack, bufferSource, line3, 0, 10, subColor);

        poseStack.popPose();
    }

    private void renderClockHands(
        MaidRestStationBlockEntity be,
        float partialTick,
        PoseStack poseStack,
        MultiBufferSource bufferSource,
        float yRot,
        int packedLight
    ) {
        Level level = be.getLevel();
        if (level == null) return;

        // 按正常世界时间连续插值换算 12 小时制时针/分针（原版 dayTime=0 为 06:00，6000 为 12:00）
        double dayTicks = ((level.getDayTime() + 6000L) % 24000L) + partialTick;
        double hours = dayTicks / 1000.0;
        float hourAngleDeg = (float) ((hours % 12.0) * 30.0);
        float minuteAngleDeg = (float) ((hours % 1.0) * 360.0);

        // 从主格（BOTTOM_LEFT）平移到左上钟表格（TOP_LEFT）表盘中心
        // 模型中 clock_body_main 为 [3.0, 2.3, 4.4]..[13.0, 11.7, 11.2]，正面中心在 (8.0, 7.0, 11.2)
        poseStack.pushPose();
        poseStack.translate(0.5, 1.0 + 7.0 / 16.0, 0.5);
        poseStack.mulPose(Axis.YP.rotationDegrees(yRot));
        poseStack.translate(0.0, 0.0, (11.2 - 8.0) / 16.0);

        VertexConsumer vc = bufferSource.getBuffer(RenderType.entitySolid(WHITE_TEX));
        int light = Math.max(packedLight, LightTexture.pack(12, 12));

        // 1. 时针（深墨色粗短针，靠近表盘 Z = 0.08/16 .. 0.30/16）
        poseStack.pushPose();
        poseStack.mulPose(Axis.ZN.rotationDegrees(hourAngleDeg));
        renderHandBox(poseStack, vc, -0.32f / 16f, -0.45f / 16f, 0.06f / 16f, 0.32f / 16f, 2.15f / 16f, 0.28f / 16f, 44, 34, 28, light);
        poseStack.popPose();

        // 2. 分针（深蓝铁细长针，位于时针前侧 Z = 0.30/16 .. 0.50/16）
        poseStack.pushPose();
        poseStack.mulPose(Axis.ZN.rotationDegrees(minuteAngleDeg));
        renderHandBox(poseStack, vc, -0.22f / 16f, -0.55f / 16f, 0.30f / 16f, 0.22f / 16f, 3.35f / 16f, 0.50f / 16f, 58, 66, 78, light);
        poseStack.popPose();

        // 3. 中心黄铜轴钉（Z = 0.04/16 .. 0.64/16）
        renderHandBox(poseStack, vc, -0.45f / 16f, -0.45f / 16f, 0.04f / 16f, 0.45f / 16f, 0.45f / 16f, 0.64f / 16f, 224, 182, 92, light);

        poseStack.popPose();
    }

    private static void renderHandBox(
        PoseStack poseStack,
        VertexConsumer vc,
        float x0, float y0, float z0,
        float x1, float y1, float z1,
        int r, int g, int b,
        int light
    ) {
        PoseStack.Pose pose = poseStack.last();
        Matrix4f m = pose.pose();
        int rSide = (int) (r * 0.78f);
        int gSide = (int) (g * 0.78f);
        int bSide = (int) (b * 0.78f);

        // Front (+Z)
        quad(vc, m, pose, x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1, r, g, b, 0, 0, 1, light);
        // Top (+Y)
        quad(vc, m, pose, x0, y1, z1, x1, y1, z1, x1, y1, z0, x0, y1, z0, rSide, gSide, bSide, 0, 1, 0, light);
        // Bottom (-Y)
        quad(vc, m, pose, x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1, rSide, gSide, bSide, 0, -1, 0, light);
        // Right (+X)
        quad(vc, m, pose, x1, y0, z1, x1, y0, z0, x1, y1, z0, x1, y1, z1, rSide, gSide, bSide, 1, 0, 0, light);
        // Left (-X)
        quad(vc, m, pose, x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0, rSide, gSide, bSide, -1, 0, 0, light);
    }

    private static void quad(
        VertexConsumer vc,
        Matrix4f m,
        PoseStack.Pose pose,
        float x0, float y0, float z0,
        float x1, float y1, float z1,
        float x2, float y2, float z2,
        float x3, float y3, float z3,
        int r, int g, int b,
        float nx, float ny, float nz,
        int light
    ) {
        vc.addVertex(m, x0, y0, z0).setColor(r, g, b, 255).setUv(0, 0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, nx, ny, nz);
        vc.addVertex(m, x1, y1, z1).setColor(r, g, b, 255).setUv(1, 0).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, nx, ny, nz);
        vc.addVertex(m, x2, y2, z2).setColor(r, g, b, 255).setUv(1, 1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, nx, ny, nz);
        vc.addVertex(m, x3, y3, z3).setColor(r, g, b, 255).setUv(0, 1).setOverlay(OverlayTexture.NO_OVERLAY).setLight(light).setNormal(pose, nx, ny, nz);
    }

    private void drawCentered(PoseStack poseStack, MultiBufferSource bufferSource, String text, int cx, int y, int color) {
        int w = font.width(text);
        font.drawInBatch(text, cx - w / 2f, y, color, false, poseStack.last().pose(), bufferSource, Font.DisplayMode.NORMAL, 0, LightTexture.FULL_BRIGHT);
    }
}
