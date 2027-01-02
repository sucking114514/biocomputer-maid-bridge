package com.lingsan1225.maiddispatch.maid.jobs;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.ItemInteractionResult;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * 隐藏工种：通用方块交互工（模拟玩家右键 / 潜行右键目标方块或选区内非空气方块）。
 * 典型玩法：给去皮原木批量贴安山/黄铜机壳、给烈焰人燃烧室喂蛋糕、拉拉杆/按按钮/给机器添料等。
 */
public final class BlockInteractJob {
    public enum StepResult {
        CONTINUE,
        DONE,
        FAILED
    }

    private final Deque<BlockPos> targets = new ArrayDeque<>();
    private boolean scanned = false;
    private int cooldownTicks = 0;

    public void reset() {
        targets.clear();
        scanned = false;
        cooldownTicks = 0;
    }

    public StepResult tick(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (!scanned) {
            scanTargets(level, order);
            scanned = true;
        }
        if (cooldownTicks > 0) {
            cooldownTicks--;
            return StepResult.CONTINUE;
        }

        boolean sneak = "block_sneak_interact".equalsIgnoreCase(order.modeKey());
        Item targetItem = resolveItem(level, order);
        java.util.UUID opId = HiddenJobSupport.resolveOperatorId(maid, order);

        while (!targets.isEmpty()) {
            BlockPos pos = targets.peekFirst();
            if (!level.isLoaded(pos) || level.getBlockState(pos).isAir()) {
                targets.pollFirst();
                continue;
            }

            if (targetItem != null) {
                if (!HiddenJobSupport.ensureItemInMainHand(
                    level, station, maid, order.ioTag(), s -> s.is(targetItem), new ItemStack(targetItem, 1), opId
                )) {
                    Component itemComp = targetItem.getDescription();
                    HiddenJobSupport.triggerShortageAbort(
                        level, station, maid, order, itemComp,
                        Component.translatable("message.biocomputer_maid_bridge.job.block_interact.missing_item", itemComp)
                    );
                    return StepResult.FAILED;
                }
            }

            if (!nav.walkTo(pos, 4.5)) {
                return StepResult.CONTINUE;
            }

            performFakePlayerClick(level, maid, pos, sneak);
            targets.pollFirst();
            cooldownTicks = 5;
            return StepResult.CONTINUE;
        }
        return StepResult.DONE;
    }

    private void scanTargets(ServerLevel level, StationTaskOrder order) {
        if (order.boxMin() != null && order.boxMax() != null) {
            BlockPos min = order.effectiveMin();
            BlockPos max = order.effectiveMax();
            for (int y = min.getY(); y <= max.getY(); y++) {
                for (int x = min.getX(); x <= max.getX(); x++) {
                    for (int z = min.getZ(); z <= max.getZ(); z++) {
                        BlockPos p = new BlockPos(x, y, z);
                        if (level.isLoaded(p) && !level.getBlockState(p).isAir()) {
                            targets.addLast(p);
                            if (targets.size() >= 1024) return;
                        }
                    }
                }
            }
        } else {
            // 单点模式只精确交互 targetPos 本身
            targets.addLast(order.targetPos());
        }
    }

    private static void performFakePlayerClick(ServerLevel level, EntityMaid maid, BlockPos pos, boolean sneak) {
        if (!level.isLoaded(pos)) return;
        net.minecraft.server.level.ServerPlayer actor = HiddenJobSupport.resolveOnlineOrderActor(level, maid);
        if (actor == null || !level.mayInteract(actor, pos)) {
            return;
        }
        FakePlayer fake = FakePlayerFactory.getMinecraft(level);
        fake.setPos(maid.getX(), maid.getY(), maid.getZ());
        fake.setShiftKeyDown(sneak);

        ItemStack held = maid.getMainHandItem().copy();
        fake.setItemInHand(InteractionHand.MAIN_HAND, held);

        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
        BlockState state = level.getBlockState(pos);

        ItemInteractionResult itemRes = state.useItemOn(fake.getMainHandItem(), level, fake, InteractionHand.MAIN_HAND, hit);
        if (itemRes == ItemInteractionResult.PASS_TO_DEFAULT_BLOCK_INTERACTION) {
            InteractionResult res = InteractionResult.PASS;
            if (!fake.getMainHandItem().isEmpty()) {
                res = fake.getMainHandItem().useOn(new UseOnContext(fake, InteractionHand.MAIN_HAND, hit));
            }
            if (!res.consumesAction()) {
                state.useWithoutItem(level, fake, hit);
            }
        }

        // 把交互后消耗/变化的主手物品同步回女仆手中
        maid.setItemInHand(InteractionHand.MAIN_HAND, fake.getMainHandItem().copy());
        fake.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        fake.setShiftKeyDown(false);
        maid.swing(InteractionHand.MAIN_HAND);
    }

    private static Item resolveItem(ServerLevel level, StationTaskOrder order) {
        net.minecraft.nbt.CompoundTag tag = order.extraStackTag();
        if (tag != null && !tag.isEmpty()) {
            ItemStack parsed = ItemStack.parseOptional(level.registryAccess(), tag);
            if (!parsed.isEmpty()) return parsed.getItem();
        }
        String rawId = order.extraArg();
        if (rawId == null || rawId.isBlank()) return null;
        ResourceLocation rl = ResourceLocation.tryParse(rawId.trim());
        if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) return null;
        return BuiltInRegistries.ITEM.get(rl);
    }
}
