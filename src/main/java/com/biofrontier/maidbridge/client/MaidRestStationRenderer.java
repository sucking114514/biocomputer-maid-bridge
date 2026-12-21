package com.biofrontier.maidbridge.client;

import com.biofrontier.maidbridge.block.AlertState;
import com.biofrontier.maidbridge.block.MaidRestStationBlock;
import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRendererProvider;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

/**
 * 右上角轻薄黄铜电子显示屏的实时文字渲染器：
 * 在屏面上动态显示休息站名称、待命/总人数、队列数，并在告警时变色提示“需要卸货”或“无法到达”。
 */
public class MaidRestStationRenderer implements BlockEntityRenderer<MaidRestStationBlockEntity> {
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

        poseStack.pushPose();
        // 从主格（BOTTOM_LEFT）平移到右上显示屏格（TOP_RIGHT）中心
        poseStack.translate(right.getStepX() + 0.5, 1.5, right.getStepZ() + 0.5);

        // 按正面朝向旋转到面向观察者
        float yRot = switch (facing) {
            case SOUTH -> 0f;
            case WEST -> -90f;
            case NORTH -> 180f;
            case EAST -> 90f;
            default -> 0f;
        };
        poseStack.mulPose(Axis.YP.rotationDegrees(yRot));

        // 屏幕正表面在 Z = +2.55/16（薄屏总厚 5px，居中在 5.5..10.5）
        poseStack.translate(0.0, 0.02, 2.56 / 16.0);
        float scale = 0.0095f;
        poseStack.scale(scale, -scale, scale);

        AlertState alert = be.getAlertState();
        int mainColor = switch (alert) {
            case FULL -> 0xFFCC33;
            case UNREACHABLE -> 0xFF5555;
            case NONE -> 0x6BFFCC;
        };
        int subColor = switch (alert) {
            case FULL -> 0xFFE688;
            case UNREACHABLE -> 0xFF9999;
            case NONE -> 0xB8F5DF;
        };

        String title = be.getStationName();
        if (title.length() > 10) title = title.substring(0, 9) + "..";

        String line2 = switch (alert) {
            case FULL -> Component.translatable("screen.biocomputer_maid_bridge.led_full").getString();
            case UNREACHABLE -> Component.translatable("screen.biocomputer_maid_bridge.led_unreachable").getString();
            case NONE -> Component.translatable("screen.biocomputer_maid_bridge.led_ready", be.getClientIdleCount(), be.getClientTotalCount()).getString();
        };

        String line3 = Component.translatable("screen.biocomputer_maid_bridge.led_sub", be.getClientSeatCount(), be.getClientQueueSize()).getString();

        drawCentered(poseStack, bufferSource, title, 0, -18, mainColor);
        drawCentered(poseStack, bufferSource, line2, 0, -4, mainColor);
        drawCentered(poseStack, bufferSource, line3, 0, 10, subColor);

        poseStack.popPose();
    }

    private void drawCentered(PoseStack poseStack, MultiBufferSource bufferSource, String text, int cx, int y, int color) {
        int w = font.width(text);
        font.drawInBatch(text, cx - w / 2f, y, color, false, poseStack.last().pose(), bufferSource, Font.DisplayMode.NORMAL, 0, LightTexture.FULL_BRIGHT);
    }
}
