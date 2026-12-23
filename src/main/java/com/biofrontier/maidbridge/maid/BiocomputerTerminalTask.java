package com.biofrontier.maidbridge.maid;

import com.biofrontier.maidbridge.registry.ModItems;
import com.github.tartaricacid.touhoulittlemaid.api.task.IMaidTask;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.init.InitSounds;
import com.github.tartaricacid.touhoulittlemaid.util.SoundUtil;
import com.mojang.datafixers.util.Pair;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * 车万女仆「能工智人终端」任务模式：
 * - 必须先开启小家（Home）模式才允许切入；
 * - 地面与骑乘（坐在坐垫上）均挂载 TerminalBehavior，工作时间待命/执行调度指令，
 *   非工作时间完全释放由原版女仆日程自由游玩、休息、睡觉。
 */
public class BiocomputerTerminalTask implements IMaidTask {

    @Override
    public ResourceLocation getUid() {
        return MaidBridgeExtension.TERMINAL_TASK_UID;
    }

    @Override
    public ItemStack getIcon() {
        return new ItemStack(ModItems.MAID_REST_STATION.get());
    }

    @Nullable
    @Override
    public SoundEvent getAmbientSound(EntityMaid maid) {
        return SoundUtil.environmentSound(maid, InitSounds.MAID_IDLE.get(), 0.35f);
    }

    @Override
    public boolean isEnable(EntityMaid maid) {
        // 硬性前置：必须先处于 Home（小家）模式才允许切换到能工智人终端模式
        return maid.isHomeModeEnable();
    }

    @Override
    public List<Pair<String, Predicate<EntityMaid>>> getEnableConditionDesc(EntityMaid maid) {
        List<Pair<String, Predicate<EntityMaid>>> list = new ArrayList<>();
        list.add(Pair.of("need_home_mode", EntityMaid::isHomeModeEnable));
        return list;
    }

    @Override
    public List<Pair<Integer, BehaviorControl<? super EntityMaid>>> createBrainTasks(EntityMaid maid) {
        List<Pair<Integer, BehaviorControl<? super EntityMaid>>> tasks = new ArrayList<>();
        tasks.add(Pair.of(5, new TerminalBehavior(false)));
        return tasks;
    }

    @Override
    public List<Pair<Integer, BehaviorControl<? super EntityMaid>>> createRideBrainTasks(EntityMaid maid) {
        List<Pair<Integer, BehaviorControl<? super EntityMaid>>> tasks = new ArrayList<>();
        tasks.add(Pair.of(5, new TerminalBehavior(true)));
        return tasks;
    }

    @Override
    public boolean enableLookAndRandomWalk(EntityMaid maid) {
        return false;
    }

    @Override
    public String getMaidActionSummary() {
        return "Wait at a connected Maid Rest Station seat during work hours and execute Biocomputer dispatched tasks.";
    }
}
