package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem.ContractSpec;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem.PortBinding;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem.PortItemEntry;
import com.lingsan1225.maiddispatch.menu.StationSyncPayloads;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * 工厂标记卡世界渲染、强力胶式左键解绑与屏幕中心右侧 Jade 风格浮框（零 Mixin，仅 Dist.CLIENT）：
 * 1. 手持工厂标记卡时，以不同鲜明亮色立体框标记所有已绑定的输入口（A/B/C...）与输出口（X/Y/Z...）；
 * 2. 准星指向已绑定容器并按左键时，取消破坏方块并直接取消绑定该容器；
 * 3. 屏幕中心十字指向已绑定容器时，在屏幕中心右侧渲染 Jade 风格小框，提示该方块在产线配方中的代号与配置物品。
 */
@EventBusSubscriber(modid = BiocomputerMaidBridge.MOD_ID, value = Dist.CLIENT)
public final class FactoryCardWorldRenderer {
    private record MatchedPort(PortBinding binding, boolean isOutput, int colorRgb) {}

    private FactoryCardWorldRenderer() {}

    private static ItemStack getHeldCard(Player player) {
        ItemStack main = player.getItemInHand(InteractionHand.MAIN_HAND);
        if (main.getItem() instanceof FactoryContractCardItem) return main;
        ItemStack off = player.getItemInHand(InteractionHand.OFF_HAND);
        if (off.getItem() instanceof FactoryContractCardItem) return off;
        return ItemStack.EMPTY;
    }

    @Nullable
    private static BlockPos findAimedBoundPos(Minecraft mc, Player player, ContractSpec spec) {
        if (mc.level == null) return null;
        if (spec.dimension() != null && !spec.dimension().equals(mc.level.dimension().location())) return null;

        // 1. 优先直接命中准星所指实体方块
        if (mc.hitResult instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
            BlockPos hit = bhr.getBlockPos();
            if (hasPortAt(spec, hit)) return hit;
        }

        // 2. 兜底射线检测 18 格内已绑定容器盒（方便隔一段距离看 Jade 提示或左键解绑）
        Vec3 eye = player.getEyePosition(1.0F);
        Vec3 end = eye.add(player.getViewVector(1.0F).scale(18.0));
        BlockPos bestPos = null;
        double bestDist = Double.MAX_VALUE;

        for (PortBinding b : spec.inputPorts()) {
            double d = rayHitDistSqr(eye, end, b.pos());
            if (d < bestDist) {
                bestDist = d;
                bestPos = b.pos();
            }
        }
        for (PortBinding b : spec.outputPorts()) {
            double d = rayHitDistSqr(eye, end, b.pos());
            if (d < bestDist) {
                bestDist = d;
                bestPos = b.pos();
            }
        }
        return bestPos;
    }

    private static double rayHitDistSqr(Vec3 eye, Vec3 end, BlockPos pos) {
        AABB box = new AABB(pos).inflate(0.02);
        var hit = box.clip(eye, end);
        return hit.map(eye::distanceToSqr).orElse(Double.MAX_VALUE);
    }

    private static boolean hasPortAt(ContractSpec spec, BlockPos pos) {
        for (PortBinding b : spec.inputPorts()) {
            if (b.pos().equals(pos)) return true;
        }
        for (PortBinding b : spec.outputPorts()) {
            if (b.pos().equals(pos)) return true;
        }
        return false;
    }

    private static List<MatchedPort> collectPortsAt(ContractSpec spec, BlockPos pos) {
        List<MatchedPort> out = new ArrayList<>();
        for (PortBinding b : spec.inputPorts()) {
            if (b.pos().equals(pos)) {
                out.add(new MatchedPort(b, false, FactoryContractCardItem.portColorRgb(b.code(), false)));
            }
        }
        for (PortBinding b : spec.outputPorts()) {
            if (b.pos().equals(pos)) {
                out.add(new MatchedPort(b, true, FactoryContractCardItem.portColorRgb(b.code(), true)));
            }
        }
        return out;
    }

    /**
     * 拦截左键：手持工厂标记卡指向已绑定容器时，不破坏方块而是取消绑定该容器。
     */
    @SubscribeEvent
    public static void onInteractionKey(InputEvent.InteractionKeyMappingTriggered event) {
        if (!event.isAttack()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null || mc.player == null || mc.level == null) return;

        ItemStack card = getHeldCard(mc.player);
        if (card.isEmpty()) return;

        ContractSpec spec = FactoryContractCardItem.readSpec(card, mc.level.registryAccess());
        if (spec.inputPorts().isEmpty() && spec.outputPorts().isEmpty()) return;

        BlockPos hitPos = findAimedBoundPos(mc, mc.player, spec);
        if (hitPos == null) return;

        event.setCanceled(true);
        event.setSwingHand(true);
        PacketDistributor.sendToServer(new StationSyncPayloads.FactoryCardUnbindPosPayload(hitPos));
    }

    /**
     * 世界多色亮框渲染：用不同亮色框标记当前工厂标记卡绑定的所有输入/输出容器。
     */
    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) return;
        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        if (player == null || mc.level == null) return;

        ItemStack card = getHeldCard(player);
        if (card.isEmpty()) return;

        ContractSpec spec = FactoryContractCardItem.readSpec(card, mc.level.registryAccess());
        if (spec.dimension() != null && !spec.dimension().equals(mc.level.dimension().location())) return;
        if (spec.inputPorts().isEmpty() && spec.outputPorts().isEmpty()) return;

        BlockPos aimedPos = findAimedBoundPos(mc, player, spec);
        Vec3 cam = event.getCamera().getPosition();
        PoseStack poseStack = event.getPoseStack();
        MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();

        // 1. 半透明亮色填充
        VertexConsumer filled = buffers.getBuffer(RenderType.debugFilledBox());
        renderPortFills(poseStack, filled, cam, spec.inputPorts(), false, aimedPos);
        renderPortFills(poseStack, filled, cam, spec.outputPorts(), true, aimedPos);
        buffers.endBatch(RenderType.debugFilledBox());

        // 2. 鲜明亮色立体边框
        VertexConsumer lines = buffers.getBuffer(RenderType.lines());
        renderPortOutlines(poseStack, lines, cam, spec.inputPorts(), false, aimedPos);
        renderPortOutlines(poseStack, lines, cam, spec.outputPorts(), true, aimedPos);
        buffers.endBatch(RenderType.lines());
    }

    private static void renderPortFills(
        PoseStack poseStack,
        VertexConsumer filled,
        Vec3 cam,
        List<PortBinding> ports,
        boolean isOutput,
        @Nullable BlockPos aimedPos
    ) {
        for (PortBinding b : ports) {
            int rgb = FactoryContractCardItem.portColorRgb(b.code(), isOutput);
            float r = ((rgb >> 16) & 0xFF) / 255.0F;
            float g = ((rgb >> 8) & 0xFF) / 255.0F;
            float bl = (rgb & 0xFF) / 255.0F;
            boolean aimed = b.pos().equals(aimedPos);
            double pad = aimed ? 0.014 : 0.005;
            LevelRenderer.addChainedFilledBoxVertices(
                poseStack, filled,
                b.pos().getX() - cam.x - pad,
                b.pos().getY() - cam.y - pad,
                b.pos().getZ() - cam.z - pad,
                b.pos().getX() + 1.0 - cam.x + pad,
                b.pos().getY() + 1.0 - cam.y + pad,
                b.pos().getZ() + 1.0 - cam.z + pad,
                r, g, bl, aimed ? 0.24F : 0.14F
            );
        }
    }

    private static void renderPortOutlines(
        PoseStack poseStack,
        VertexConsumer lines,
        Vec3 cam,
        List<PortBinding> ports,
        boolean isOutput,
        @Nullable BlockPos aimedPos
    ) {
        for (PortBinding b : ports) {
            int rgb = FactoryContractCardItem.portColorRgb(b.code(), isOutput);
            float r = ((rgb >> 16) & 0xFF) / 255.0F;
            float g = ((rgb >> 8) & 0xFF) / 255.0F;
            float bl = (rgb & 0xFF) / 255.0F;
            boolean aimed = b.pos().equals(aimedPos);
            AABB box = new AABB(b.pos()).move(-cam.x, -cam.y, -cam.z).inflate(aimed ? 0.018 : 0.008);
            LevelRenderer.renderLineBox(poseStack, lines, box, r, g, bl, aimed ? 1.0F : 0.92F);
        }
    }

    /**
     * 屏幕中心右侧 Jade 风格小框：手持工厂标记卡且准星指向已绑定容器时显示代号、角色与物品配比。
     */
    @SubscribeEvent
    public static void onRenderGuiPost(RenderGuiEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null || mc.player == null || mc.level == null) return;
        if (mc.options.hideGui) return;

        ItemStack card = getHeldCard(mc.player);
        if (card.isEmpty()) return;

        ContractSpec spec = FactoryContractCardItem.readSpec(card, mc.level.registryAccess());
        BlockPos aimedPos = findAimedBoundPos(mc, mc.player, spec);
        if (aimedPos == null) return;

        List<MatchedPort> matched = collectPortsAt(spec, aimedPos);
        if (matched.isEmpty()) return;

        GuiGraphics g = event.getGuiGraphics();
        Font font = mc.font;
        String recipeTitle = spec.displayTitleComponent().getString();

        // 计算内容行与尺寸
        List<PortItemEntry> itemRows = new ArrayList<>();
        List<String> headerBadges = new ArrayList<>();
        int accentRgb = matched.getFirst().colorRgb();

        String roleOutput = Component.translatable("gui.biocomputer_maid_bridge.factory_hud.role_output").getString();
        String roleInput = Component.translatable("gui.biocomputer_maid_bridge.factory_hud.role_input").getString();
        String reusableQty = Component.translatable("gui.biocomputer_maid_bridge.factory_hud.qty_reusable").getString();
        String emptyItemsLine = Component.translatable("gui.biocomputer_maid_bridge.factory_hud.empty_items").getString();

        for (MatchedPort mp : matched) {
            String role = mp.isOutput() ? roleOutput : roleInput;
            headerBadges.add("[" + mp.binding().code() + "] " + role);
            for (PortItemEntry e : mp.binding().items()) {
                if (e.hasItem()) itemRows.add(e);
            }
        }

        String headerLine = String.join(" / ", headerBadges);
        String subLine = Component.translatable("gui.biocomputer_maid_bridge.factory_hud.recipe", recipeTitle).getString();
        String hintLine = Component.translatable("gui.biocomputer_maid_bridge.factory_hud.hint").getString();

        int maxW = Math.max(font.width(headerLine) + 12, Math.max(font.width(subLine), font.width(hintLine)));
        if (itemRows.isEmpty()) {
            maxW = Math.max(maxW, font.width(emptyItemsLine));
        } else {
            for (PortItemEntry e : itemRows) {
                String txt = e.stack().getHoverName().getString() + " " + (e.reusable() ? reusableQty : ("×" + e.count()));
                maxW = Math.max(maxW, 20 + font.width(txt));
            }
        }

        int boxW = Math.min(224, maxW + 16);
        int itemsH = itemRows.isEmpty() ? 13 : (Math.min(4, itemRows.size()) * 17);
        int boxH = 14 + 12 + itemsH + 14;

        int cx = mc.getWindow().getGuiScaledWidth() / 2;
        int cy = mc.getWindow().getGuiScaledHeight() / 2;
        int bx = Math.min(mc.getWindow().getGuiScaledWidth() - boxW - 6, cx + 14);
        int by = Math.max(6, cy - boxH / 2);

        // Jade 风格暗半透明卡片 + 左侧彩色高亮竖条 + 同色细边框
        int borderCol = 0xEE000000 | accentRgb;
        g.fill(bx, by, bx + boxW, by + boxH, 0xD814171D);
        g.fill(bx, by, bx + 3, by + boxH, borderCol);
        g.renderOutline(bx, by, boxW, boxH, (0xAA000000 | accentRgb));

        int maxInnerW = boxW - 14;
        // 标题行（容器代号与角色）
        String drawHeader = font.width(headerLine) > maxInnerW ? font.plainSubstrByWidth(headerLine, maxInnerW - 6) + "…" : headerLine;
        g.drawString(font, drawHeader, bx + 8, by + 5, 0xFF000000 | accentRgb, true);
        // 配方名
        String drawSub = font.width(subLine) > maxInnerW ? font.plainSubstrByWidth(subLine, maxInnerW - 6) + "…" : subLine;
        g.drawString(font, drawSub, bx + 8, by + 16, 0xFFE6DEC8, false);

        // 物品列表
        int curY = by + 28;
        if (itemRows.isEmpty()) {
            String drawEmpty = font.width(emptyItemsLine) > maxInnerW ? font.plainSubstrByWidth(emptyItemsLine, maxInnerW - 6) + "…" : emptyItemsLine;
            g.drawString(font, drawEmpty, bx + 8, curY + 1, 0xFFA5ADB8, false);
        } else {
            for (int i = 0; i < Math.min(4, itemRows.size()); i++) {
                PortItemEntry e = itemRows.get(i);
                g.renderItem(e.stack(), bx + 7, curY - 1);
                String name = e.stack().getHoverName().getString();
                String qty = e.reusable() ? reusableQty : ("×" + e.count());
                int qtyColor = e.reusable() ? 0xFF5CE6C8 : 0xFFFFE082;
                int maxNameW = Math.max(24, boxW - 34 - font.width(qty));
                if (font.width(name) > maxNameW) {
                    name = font.plainSubstrByWidth(name, Math.max(16, maxNameW - 6)) + "…";
                }
                g.drawString(font, name, bx + 26, curY + 3, 0xFFF2F2F2, false);
                g.drawString(font, qty, bx + 28 + font.width(name), curY + 3, qtyColor, false);
                curY += 17;
            }
        }

        // 底部提示
        String drawHint = font.width(hintLine) > maxInnerW ? font.plainSubstrByWidth(hintLine, maxInnerW - 6) + "…" : hintLine;
        g.drawString(font, drawHint, bx + 8, by + boxH - 11, 0xFF8C96A4, false);
    }
}
