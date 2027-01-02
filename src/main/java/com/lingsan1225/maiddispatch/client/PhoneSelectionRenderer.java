package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads;
import com.lingsan1225.maiddispatch.phone.ProgravityPhoneItem;
import com.lingsan1225.maiddispatch.workspace.WorkspaceBox;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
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
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.List;

/**
 * 仿 Create「蓝图与笔（Schematic and Quill）」的 Progravity OS 世界选区交互与渲染器：
 * 1. 按住 Ctrl：可直接选中空气方块（无需实心方块），实时渲染青色瞄准框与动态预览选区；
 * 2. 按住 Ctrl + 右键：直接将当前瞄准的空气/实体方块标定为点 A 或闭合选区点 B（不误打开手机 GUI）；
 * 3. 按住 Ctrl + 鼠标滚轮：
 *    - 若选区已闭合：沿当前准星/视线面向的 6 方向面推拉缩放选区大小（上限 32×32×32）；
 *    - 若选区未闭合：动态调节空气瞄准距离（2 ~ 12 格）。
 */
@EventBusSubscriber(modid = BiocomputerMaidBridge.MOD_ID, value = Dist.CLIENT)
public final class PhoneSelectionRenderer {
    private static double airSelectDistance = 5.0;
    private static long lastAutoSyncGameTime = Long.MIN_VALUE;
    private static long lastWorkspaceRemoveHintTick = Long.MIN_VALUE;
    private static boolean wasHoldingPhone = false;
    private static String lastHeldActiveStationKey = "";

    private PhoneSelectionRenderer() {}

    public static void resetClientState() {
        lastAutoSyncGameTime = Long.MIN_VALUE;
        lastWorkspaceRemoveHintTick = Long.MIN_VALUE;
        wasHoldingPhone = false;
        lastHeldActiveStationKey = "";
    }

    private static String getHeldActiveStationKey(ItemStack phone) {
        List<ProgravityPhoneItem.ContactEntry> contacts = ProgravityPhoneItem.getContacts(phone);
        int idx = ProgravityPhoneItem.getActiveContactIndex(phone);
        if (idx < 0 || idx >= contacts.size()) return "";
        ProgravityPhoneItem.ContactEntry active = contacts.get(idx);
        return active.isStation() ? active.contactKey() : "";
    }

    /**
     * 射线检测当前准星指向的翡翠绿工作区盒子索引（仿 Create 强力胶）：
     * 优先命中距离视线最近的盒面；若玩家站在盒子内部，也视作命中（多盒嵌套时优先取体积最小的盒）。
     */
    private static int findAimedWorkspaceBoxIndex(Player player, List<WorkspaceBox> boxes) {
        if (boxes == null || boxes.isEmpty()) return -1;
        Vec3 eye = player.getEyePosition(1.0F);
        Vec3 end = eye.add(player.getViewVector(1.0F).scale(32.0));

        int bestIdx = -1;
        double bestDistSqr = Double.MAX_VALUE;
        long bestVol = Long.MAX_VALUE;

        for (int i = 0; i < boxes.size(); i++) {
            WorkspaceBox wb = boxes.get(i);
            AABB aabb = new AABB(
                wb.min().getX(), wb.min().getY(), wb.min().getZ(),
                wb.max().getX() + 1.0, wb.max().getY() + 1.0, wb.max().getZ() + 1.0
            ).inflate(0.01);

            if (aabb.contains(eye)) {
                long vol = wb.volume();
                // 玩家在盒内时，若没有更近的外盒交点或体积更小，优先选中最小内盒
                if (bestDistSqr > 0.01 || vol < bestVol) {
                    bestDistSqr = 0.005;
                    bestVol = vol;
                    bestIdx = i;
                }
                continue;
            }
            var hit = aabb.clip(eye, end);
            if (hit.isPresent()) {
                double d = eye.distanceToSqr(hit.get());
                if (d < bestDistSqr) {
                    bestDistSqr = d;
                    bestVol = wb.volume();
                    bestIdx = i;
                }
            }
        }
        return bestIdx;
    }

    private static ItemStack getHeldPhone(Player player) {
        ItemStack main = player.getItemInHand(InteractionHand.MAIN_HAND);
        if (main.getItem() instanceof ProgravityPhoneItem) return main;
        ItemStack off = player.getItemInHand(InteractionHand.OFF_HAND);
        if (off.getItem() instanceof ProgravityPhoneItem) return off;
        return ItemStack.EMPTY;
    }

    /**
     * 计算当前瞄准方块：按住 Ctrl 时优先选空气（视线前方 airSelectDistance 格，或未超过该距离的实体方块）。
     */
    private static BlockPos getAimedTargetPos(Minecraft mc, Player player, boolean allowAir) {
        if (!allowAir && mc.hitResult instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
            return bhr.getBlockPos();
        }
        if (allowAir) {
            Vec3 eye = player.getEyePosition(1.0F);
            Vec3 look = player.getViewVector(1.0F);
            if (mc.hitResult instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
                double hitDist = eye.distanceTo(bhr.getLocation());
                if (hitDist < airSelectDistance) {
                    return bhr.getBlockPos();
                }
            }
            Vec3 airPoint = eye.add(look.scale(airSelectDistance));
            return BlockPos.containing(airPoint);
        }
        return null;
    }

    /**
     * 拦截交互按键：
     * 1. 手持许愿终端左键命中当前休息站的绿色工作区框 → 仿 Create 强力胶直接移除该工作区盒（不破坏方块）；
     * 2. 按住 Ctrl + 右键 → 直接标定空气或普通方块为选区端点（不误打开手机聊天窗）。
     */
    @SubscribeEvent
    public static void onInteractionKey(InputEvent.InteractionKeyMappingTriggered event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null || mc.player == null || mc.level == null) return;

        ItemStack phone = getHeldPhone(mc.player);
        if (phone.isEmpty()) return;

        // 1. 左键命中绿色工作区框：移除该工作区盒，禁止破坏方块
        if (event.isAttack()) {
            PhoneClientHandlers.ActiveStationWorkspace activeWorkspace =
                PhoneClientHandlers.getActiveStationWorkspace(mc.level.dimension().location());
            if (activeWorkspace != null && !activeWorkspace.boxes().isEmpty()) {
                int hitIdx = findAimedWorkspaceBoxIndex(mc.player, activeWorkspace.boxes());
                if (hitIdx >= 0) {
                    event.setCanceled(true);
                    event.setSwingHand(true);
                    PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneWorkspaceRemoveBoxPayload(
                        activeWorkspace.stationKey(), hitIdx
                    ));
                    return;
                }
            }
            return;
        }

        if (!event.isUseItem()) return;
        if (!Screen.hasControlDown()) return;

        if (mc.hitResult instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK) {
            BlockPos hitPos = bhr.getBlockPos();
            if (ProgravityPhoneItem.isBindableTargetBlock(mc.level, hitPos)) {
                return;
            }
            if (mc.player.isShiftKeyDown() || mc.options.keyShift.isDown()) {
                return;
            }
        }

        BlockPos aimed = getAimedTargetPos(mc, mc.player, true);
        if (aimed == null) return;

        event.setCanceled(true);
        event.setSwingHand(true);
        PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneMarkPointPayload(aimed));
    }

    /**
     * 拦截按住 Ctrl + 鼠标滚轮：
     * - 选区已闭合：推拉当前面向的选区面（类似 Create 蓝图与笔 Ctrl+滚轮缩放）；
     * - 选区未闭合：调节空中选点距离（2~12 格）。
     */
    @SubscribeEvent
    public static void onMouseScroll(InputEvent.MouseScrollingEvent event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen != null || mc.player == null || mc.level == null) return;
        if (!Screen.hasControlDown()) return;

        ItemStack phone = getHeldPhone(mc.player);
        if (phone.isEmpty()) return;

        double delta = event.getScrollDeltaY();
        if (delta == 0.0) return;

        int step = delta > 0 ? 1 : -1;
        event.setCanceled(true);

        // 判断是否已有同维度闭合选区
        ResourceLocation selDim = ProgravityPhoneItem.getSelectionDim(phone);
        if (ProgravityPhoneItem.hasCompleteSelection(phone)
            && selDim != null
            && selDim.equals(mc.level.dimension().location())) {
            BlockPos a = ProgravityPhoneItem.getSelectionPosA(phone);
            BlockPos b = ProgravityPhoneItem.getSelectionPosB(phone);
            if (a != null && b != null) {
                int minX = Math.min(a.getX(), b.getX());
                int minY = Math.min(a.getY(), b.getY());
                int minZ = Math.min(a.getZ(), b.getZ());
                int maxX = Math.max(a.getX(), b.getX());
                int maxY = Math.max(a.getY(), b.getY());
                int maxZ = Math.max(a.getZ(), b.getZ());

                Direction face = pickResizeFace(mc.player, minX, minY, minZ, maxX, maxY, maxZ);
                switch (face) {
                    case EAST -> maxX = clampExpand(maxX, minX, step, true);
                    case WEST -> minX = clampExpand(minX, maxX, step, false);
                    case UP -> maxY = clampExpand(maxY, minY, step, true);
                    case DOWN -> minY = clampExpand(minY, maxY, step, false);
                    case SOUTH -> maxZ = clampExpand(maxZ, minZ, step, true);
                    case NORTH -> minZ = clampExpand(minZ, maxZ, step, false);
                }

                BlockPos newMin = new BlockPos(minX, minY, minZ);
                BlockPos newMax = new BlockPos(maxX, maxY, maxZ);
                mc.player.playNotifySound(SoundEvents.UI_BUTTON_CLICK.value(), SoundSource.PLAYERS, 0.45F, step > 0 ? 1.35F : 1.05F);
                PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneResizeBoxPayload(newMin, newMax));
                return;
            }
        }

        // 未闭合选区时：调节按住 Ctrl 选中空气的距离
        airSelectDistance = Math.max(2.0, Math.min(12.0, airSelectDistance + step));
        mc.player.displayClientMessage(
            Component.translatable("message.biocomputer_maid_bridge.air_distance", (int) Math.round(airSelectDistance)),
            true
        );
    }

    private static int clampExpand(int movingBound, int fixedBound, int step, boolean isMaxSide) {
        if (isMaxSide) {
            int next = movingBound + step;
            return Math.max(fixedBound, Math.min(fixedBound + 31, next));
        } else {
            int next = movingBound - step;
            return Math.min(fixedBound, Math.max(fixedBound - 31, next));
        }
    }

    /**
     * 选择要推拉的面：若玩家视线直接交于选区外盒某面则优先取该面，否则取玩家当前主朝向（上下东西南北）。
     */
    private static Direction pickResizeFace(Player player, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        Vec3 eye = player.getEyePosition(1.0F);
        Vec3 end = eye.add(player.getViewVector(1.0F).scale(48.0));
        AABB box = new AABB(minX, minY, minZ, maxX + 1.0, maxY + 1.0, maxZ + 1.0);
        BlockHitResult clip = AABB.clip(java.util.List.of(box), eye, end, BlockPos.ZERO);
        if (clip != null) {
            return clip.getDirection();
        }
        Direction[] ordered = Direction.orderedByNearest(player);
        return ordered.length > 0 ? ordered[0] : player.getDirection();
    }

    @SubscribeEvent
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_TRANSLUCENT_BLOCKS) return;

        Minecraft mc = Minecraft.getInstance();
        Player player = mc.player;
        if (player == null || mc.level == null) return;

        ItemStack phone = getHeldPhone(player);
        if (phone.isEmpty()) {
            wasHoldingPhone = false;
            lastHeldActiveStationKey = "";
            return;
        }

        // 1) 首次掏出手机且尚未同步过元数据时，自动静默拉取一次快照；
        // 2) 玩家切出绑定了休息站的手机（或切换至绑定不同休息站的手机）时，补一次轻量兜底同步，确保联机工作区绿框立即可见
        String activeStationKey = getHeldActiveStationKey(phone);
        boolean switchedToStationPhone = (!wasHoldingPhone || !activeStationKey.equals(lastHeldActiveStationKey))
            && !activeStationKey.isEmpty();
        boolean missingMeta = PhoneClientHandlers.getPhoneMetaCache() == null;
        wasHoldingPhone = true;
        lastHeldActiveStationKey = activeStationKey;

        long syncGt = mc.level.getGameTime();
        if (switchedToStationPhone) {
            if (lastAutoSyncGameTime == Long.MIN_VALUE || Math.abs(syncGt - lastAutoSyncGameTime) >= 10L) {
                lastAutoSyncGameTime = syncGt;
                PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneRequestSyncPayload(false));
            }
        } else if (missingMeta) {
            if (lastAutoSyncGameTime == Long.MIN_VALUE || Math.abs(syncGt - lastAutoSyncGameTime) >= 40L) {
                lastAutoSyncGameTime = syncGt;
                PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneRequestSyncPayload(false));
            }
        }

        boolean ctrlDown = Screen.hasControlDown();
        boolean hasA = ProgravityPhoneItem.hasSelectionPosA(phone);
        boolean hasB = ProgravityPhoneItem.hasSelectionPosB(phone);
        ResourceLocation selDim = ProgravityPhoneItem.getSelectionDim(phone);
        boolean sameDim = selDim != null && selDim.equals(mc.level.dimension().location());

        PhoneClientHandlers.ActiveStationWorkspace activeWorkspace =
            PhoneClientHandlers.getActiveStationWorkspace(mc.level.dimension().location());
        boolean hasWorkspaceBoxes = activeWorkspace != null && !activeWorkspace.boxes().isEmpty();

        if (!ctrlDown && !(hasA && sameDim) && !hasWorkspaceBoxes) return;

        Vec3 cam = event.getCamera().getPosition();
        PoseStack poseStack = event.getPoseStack();
        MultiBufferSource.BufferSource buffers = mc.renderBuffers().bufferSource();

        int aimedWorkspaceIdx = hasWorkspaceBoxes ? findAimedWorkspaceBoxIndex(player, activeWorkspace.boxes()) : -1;
        if (aimedWorkspaceIdx >= 0 && !ctrlDown) {
            long gt = mc.level.getGameTime();
            if (lastWorkspaceRemoveHintTick == Long.MIN_VALUE || Math.abs(gt - lastWorkspaceRemoveHintTick) >= 15L) {
                lastWorkspaceRemoveHintTick = gt;
                WorkspaceBox hb = activeWorkspace.boxes().get(aimedWorkspaceIdx);
                player.displayClientMessage(Component.translatable(
                    "message.biocomputer_maid_bridge.workspace_box_aim_hint",
                    aimedWorkspaceIdx + 1, hb.sizeX(), hb.sizeY(), hb.sizeZ()
                ), true);
            }
        }

        // 0. 渲染当前选中休息站的强力胶式多盒「女仆工作区」（半透明翡翠绿填充 + 柔和边框；准星命中盒橙红高亮提示可左键移除）
        if (hasWorkspaceBoxes) {
            List<WorkspaceBox> wsBoxes = activeWorkspace.boxes();
            VertexConsumer filled = buffers.getBuffer(RenderType.debugFilledBox());
            for (int i = 0; i < wsBoxes.size(); i++) {
                WorkspaceBox wb = wsBoxes.get(i);
                double minX = wb.min().getX() - cam.x - 0.002;
                double minY = wb.min().getY() - cam.y - 0.002;
                double minZ = wb.min().getZ() - cam.z - 0.002;
                double maxX = wb.max().getX() + 1.0 - cam.x + 0.002;
                double maxY = wb.max().getY() + 1.0 - cam.y + 0.002;
                double maxZ = wb.max().getZ() + 1.0 - cam.z + 0.002;
                boolean isAimed = (i == aimedWorkspaceIdx);
                boolean isLast = (i == wsBoxes.size() - 1);
                LevelRenderer.addChainedFilledBoxVertices(
                    poseStack, filled,
                    minX, minY, minZ, maxX, maxY, maxZ,
                    isAimed ? 1.00F : (isLast ? 0.24F : 0.14F),
                    isAimed ? 0.36F : (isLast ? 0.96F : 0.84F),
                    isAimed ? 0.22F : (isLast ? 0.58F : 0.46F),
                    isAimed ? 0.14F : (isLast ? 0.11F : 0.075F)
                );
            }
            buffers.endBatch(RenderType.debugFilledBox());
        }

        VertexConsumer lines = buffers.getBuffer(RenderType.lines());

        if (hasWorkspaceBoxes) {
            List<WorkspaceBox> wsBoxes = activeWorkspace.boxes();
            for (int i = 0; i < wsBoxes.size(); i++) {
                WorkspaceBox wb = wsBoxes.get(i);
                boolean isAimed = (i == aimedWorkspaceIdx);
                boolean isLast = (i == wsBoxes.size() - 1);
                AABB wbBox = new AABB(
                    wb.min().getX(), wb.min().getY(), wb.min().getZ(),
                    wb.max().getX() + 1.0, wb.max().getY() + 1.0, wb.max().getZ() + 1.0
                ).move(-cam.x, -cam.y, -cam.z).inflate(isAimed ? 0.006 : 0.002);
                LevelRenderer.renderLineBox(
                    poseStack, lines, wbBox,
                    isAimed ? 1.00F : (isLast ? 0.38F : 0.18F),
                    isAimed ? 0.38F : (isLast ? 1.00F : 0.88F),
                    isAimed ? 0.22F : (isLast ? 0.66F : 0.52F),
                    isAimed ? 1.00F : (isLast ? 0.95F : 0.78F)
                );
            }
            // 为归属休息站主格画一个柔和金色定位小框，方便一眼辨认当前工作区所属站点
            BlockPos stPos = activeWorkspace.stationPos();
            AABB anchorBox = new AABB(stPos).move(-cam.x, -cam.y, -cam.z).inflate(0.012);
            LevelRenderer.renderLineBox(poseStack, lines, anchorBox, 0.96F, 0.82F, 0.34F, 0.72F);
        }

        // 1. 渲染已存选区（若仅点了 A 且按住 Ctrl，实时把 A~当前空气瞄准点连成预览大框！）
        if (hasA && sameDim) {
            BlockPos posA = ProgravityPhoneItem.getSelectionPosA(phone);
            BlockPos posB = hasB ? ProgravityPhoneItem.getSelectionPosB(phone)
                : (ctrlDown ? getAimedTargetPos(mc, player, true) : posA);
            if (posA != null) {
                if (posB == null) posB = posA;
                double minX = Math.min(posA.getX(), posB.getX());
                double minY = Math.min(posA.getY(), posB.getY());
                double minZ = Math.min(posA.getZ(), posB.getZ());
                double maxX = Math.max(posA.getX(), posB.getX()) + 1.0;
                double maxY = Math.max(posA.getY(), posB.getY()) + 1.0;
                double maxZ = Math.max(posA.getZ(), posB.getZ()) + 1.0;

                AABB box = new AABB(minX, minY, minZ, maxX, maxY, maxZ).move(-cam.x, -cam.y, -cam.z).inflate(0.004);
                boolean safe = !hasB || ProgravityPhoneItem.isPreciousConfirmed(phone);

                float r = safe ? 0.20F : 1.00F;
                float g = safe ? 0.90F : 0.42F;
                float b = safe ? 0.82F : 0.18F;
                LevelRenderer.renderLineBox(poseStack, lines, box, r, g, b, 0.95F);

                // 按住 Ctrl 且选区已闭合时，额外高亮当前将要被滚轮推拉的那一面！
                if (ctrlDown && hasB) {
                    Direction face = pickResizeFace(player, (int) minX, (int) minY, (int) minZ, (int) maxX - 1, (int) maxY - 1, (int) maxZ - 1);
                    AABB faceBox = buildFaceHighlight(minX, minY, minZ, maxX, maxY, maxZ, face)
                        .move(-cam.x, -cam.y, -cam.z).inflate(0.008);
                    LevelRenderer.renderLineBox(poseStack, lines, faceBox, 1.0F, 0.88F, 0.30F, 1.0F);
                }
            }
        }

        // 2. 按住 Ctrl 时，渲染当前瞄准的空气/实体单格光标框（亮金青色）
        if (ctrlDown && (!hasA || !hasB || !sameDim)) {
            BlockPos aimed = getAimedTargetPos(mc, player, true);
            if (aimed != null) {
                AABB cursorBox = new AABB(aimed).move(-cam.x, -cam.y, -cam.z).inflate(0.01);
                LevelRenderer.renderLineBox(poseStack, lines, cursorBox, 1.0F, 0.92F, 0.42F, 1.0F);
            }
        }

        buffers.endBatch(RenderType.lines());
    }

    private static AABB buildFaceHighlight(double minX, double minY, double minZ, double maxX, double maxY, double maxZ, Direction face) {
        double eps = 0.02;
        return switch (face) {
            case EAST -> new AABB(maxX - eps, minY, minZ, maxX + eps, maxY, maxZ);
            case WEST -> new AABB(minX - eps, minY, minZ, minX + eps, maxY, maxZ);
            case UP -> new AABB(minX, maxY - eps, minZ, maxX, maxY + eps, maxZ);
            case DOWN -> new AABB(minX, minY - eps, minZ, maxX, minY + eps, maxZ);
            case SOUTH -> new AABB(minX, minY, maxZ - eps, maxX, maxY, maxZ + eps);
            case NORTH -> new AABB(minX, minY, minZ - eps, maxX, maxY, minZ + eps);
        };
    }
}
