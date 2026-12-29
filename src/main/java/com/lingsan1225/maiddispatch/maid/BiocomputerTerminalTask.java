package com.lingsan1225.maiddispatch.maid;

import com.lingsan1225.maiddispatch.api.MaidBridgeTaskRegistry;
import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.data.MaidTerminalData;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.registry.ModItems;
import com.github.tartaricacid.touhoulittlemaid.api.task.FunctionCallSwitchResult;
import com.github.tartaricacid.touhoulittlemaid.api.task.IAttackTask;
import com.github.tartaricacid.touhoulittlemaid.api.task.IMaidTask;
import com.github.tartaricacid.touhoulittlemaid.api.task.IRangedAttackTask;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.init.InitSounds;
import com.github.tartaricacid.touhoulittlemaid.util.SoundUtil;
import com.mojang.datafixers.util.Pair;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * 车万女仆「能工智人终端」任务模式：
 * - 实现 {@link IRangedAttackTask}（继承自 {@link IAttackTask}），接管 {@link EntityMaid#canAttack(LivingEntity)}、
 *   {@link EntityMaid#canSee(LivingEntity)}、{@link EntityMaid#searchDimension()}、{@link EntityMaid#searchRadius()}
 *   与 {@link EntityMaid#performRangedAttack(LivingEntity, float)}，在武装支援或远程委派任务（枪械/弓/弩/弹幕）时
 *   直接委托给底层 TLM 远程任务，彻底摆脱 16 格原版视距、Y ±4 格检索限制与夜间缩圈问题；
 * - 必须先开启小家（Home）模式才允许切入；
 * - 地面与骑乘（坐在坐垫上）均挂载 TerminalBehavior，工作时间待命/执行调度指令，
 *   非工作时间完全释放由原版女仆日程自由游玩、休息、睡觉。
 */
public class BiocomputerTerminalTask implements IRangedAttackTask {

    @Override
    public ResourceLocation getUid() {
        return MaidBridgeExtension.TERMINAL_TASK_UID;
    }

    @Override
    public MutableComponent getName() {
        return Component.translatable(ModCompat.isBiotechLoaded()
            ? "task.biocomputer_maid_bridge.biocomputer_terminal"
            : "task.biocomputer_maid_bridge.station_terminal");
    }

    @Override
    public List<String> getDescription(EntityMaid maid) {
        if (ModCompat.isBiotechLoaded()) {
            return List.of("task.biocomputer_maid_bridge.biocomputer_terminal.desc");
        }
        return List.of(ModCompat.isCreateLoaded()
            ? "task.biocomputer_maid_bridge.station_terminal.desc_create"
            : "task.biocomputer_maid_bridge.station_terminal.desc_standalone");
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
    public boolean enablePanic(EntityMaid maid) {
        return !isExecutingCombatOrder(maid) && !isChunkMiningOrder(maid);
    }

    @Override
    public boolean canAttack(EntityMaid maid, LivingEntity target) {
        if (target == null || !target.isAlive() || target == maid) return false;
        // 绝对禁止攻击任何女仆、玩家与已驯服友军生物
        if (target instanceof EntityMaid || target instanceof Player) return false;
        if (target instanceof TamableAnimal tame && tame.getOwnerUUID() != null) return false;
        if (isChunkMiningSelfDefenseTarget(maid, target)) {
            return IRangedAttackTask.super.canAttack(maid, target);
        }
        if (!isExecutingCombatOrder(maid)) return false;
        // 复用车万女仆官方 IAttackTask 敌对生物判定（含 MaidNoAttack、忽略配置、自定义攻击列表与 DefaultMonsterType）
        return IRangedAttackTask.super.canAttack(maid, target);
    }

    @Override
    public boolean canSee(EntityMaid maid, LivingEntity target) {
        IMaidTask delegate = resolveActiveDelegateTask(maid);
        if (delegate instanceof IRangedAttackTask ranged) {
            return ranged.canSee(maid, target);
        }
        return IRangedAttackTask.super.canSee(maid, target);
    }

    @Override
    public AABB searchDimension(EntityMaid maid) {
        IMaidTask delegate = resolveActiveDelegateTask(maid);
        if (delegate != null) {
            return delegate.searchDimension(maid);
        }
        return IRangedAttackTask.super.searchDimension(maid);
    }

    @Override
    public float searchRadius(EntityMaid maid) {
        IMaidTask delegate = resolveActiveDelegateTask(maid);
        if (delegate != null) {
            return delegate.searchRadius(maid);
        }
        return IRangedAttackTask.super.searchRadius(maid);
    }

    @Override
    public void performRangedAttack(EntityMaid maid, LivingEntity target, float distanceFactor) {
        IMaidTask delegate = resolveActiveDelegateTask(maid);
        if (delegate instanceof IRangedAttackTask ranged) {
            ranged.performRangedAttack(maid, target, distanceFactor);
        }
    }

    @Override
    public boolean isWeapon(EntityMaid maid, ItemStack stack) {
        IMaidTask delegate = resolveActiveDelegateTask(maid);
        if (delegate instanceof IAttackTask attack) {
            return attack.isWeapon(maid, stack);
        }
        return IRangedAttackTask.super.isWeapon(maid, stack);
    }

    @Override
    public boolean hasExtraAttack(EntityMaid maid, Entity target) {
        IMaidTask delegate = resolveActiveDelegateTask(maid);
        if (delegate instanceof IAttackTask attack) {
            return attack.hasExtraAttack(maid, target);
        }
        return IRangedAttackTask.super.hasExtraAttack(maid, target);
    }

    @Override
    public boolean doExtraAttack(EntityMaid maid, Entity target) {
        IMaidTask delegate = resolveActiveDelegateTask(maid);
        if (delegate instanceof IAttackTask attack) {
            return attack.doExtraAttack(maid, target);
        }
        return IRangedAttackTask.super.doExtraAttack(maid, target);
    }

    @Nullable
    private IMaidTask resolveActiveDelegateTask(EntityMaid maid) {
        if (MaidBridgeExtension.TERMINAL_DATA_KEY == null) return null;
        MaidTerminalData data = maid.getData(MaidBridgeExtension.TERMINAL_DATA_KEY);
        if (data == null || !data.hasActiveOrder()) return null;
        StationTaskOrder order = data.getActiveOrder();
        if (order == null) return null;

        IMaidTask resolved = null;
        if (order.kind() == StationTaskOrder.OrderKind.COMBAT_SUPPORT) {
            String mode = (order.modeKey() == null || order.modeKey().isBlank()) ? "attack" : order.modeKey();
            resolved = MaidBridgeTaskRegistry.resolve(mode, order.externalTaskId())
                .flatMap(MaidBridgeTaskRegistry::resolveMaidTask)
                .orElse(null);
        } else if (order.kind() == StationTaskOrder.OrderKind.MAID_TASK) {
            resolved = MaidBridgeTaskRegistry.resolve(order.modeKey(), order.externalTaskId())
                .flatMap(MaidBridgeTaskRegistry::resolveMaidTask)
                .orElse(null);
        }
        return resolved == this ? null : resolved;
    }

    private static boolean isChunkMiningSelfDefenseTarget(EntityMaid maid, LivingEntity target) {
        if (MaidBridgeExtension.TERMINAL_DATA_KEY == null) return false;
        MaidTerminalData data = maid.getData(MaidBridgeExtension.TERMINAL_DATA_KEY);
        if (data == null || !data.hasActiveOrder()) return false;
        StationTaskOrder order = data.getActiveOrder();
        if (order == null || order.kind() != StationTaskOrder.OrderKind.CHUNK_MINING) return false;
        if (target == maid.getLastHurtByMob()) return true;
        if (target instanceof Mob m && m.getTarget() == maid) return true;
        return target.getClass().getSimpleName().contains("Fairy");
    }

    @Override
    public FunctionCallSwitchResult onFunctionCallSwitch(EntityMaid maid) {
        return FunctionCallSwitchResult.NO_CHANGE;
    }

    private static boolean isExecutingCombatOrder(EntityMaid maid) {
        if (MaidBridgeExtension.TERMINAL_DATA_KEY == null) return false;
        MaidTerminalData data = maid.getData(MaidBridgeExtension.TERMINAL_DATA_KEY);
        if (data == null || !data.hasActiveOrder()) return false;
        if (data.isInCombatSupport()) return true;
        StationTaskOrder order = data.getActiveOrder();
        if (order == null) return false;
        if (order.kind() == StationTaskOrder.OrderKind.COMBAT_SUPPORT) return true;
        if (order.kind() == StationTaskOrder.OrderKind.MAID_TASK) {
            return MaidBridgeTaskRegistry.resolve(order.modeKey(), order.externalTaskId())
                .flatMap(MaidBridgeTaskRegistry::resolveMaidTask)
                .map(t -> t instanceof IAttackTask)
                .orElse(false);
        }
        return false;
    }

    private static boolean isChunkMiningOrder(EntityMaid maid) {
        if (MaidBridgeExtension.TERMINAL_DATA_KEY == null) return false;
        MaidTerminalData data = maid.getData(MaidBridgeExtension.TERMINAL_DATA_KEY);
        if (data == null || !data.hasActiveOrder()) return false;
        StationTaskOrder order = data.getActiveOrder();
        return order != null && order.kind() == StationTaskOrder.OrderKind.CHUNK_MINING;
    }

    @Override
    public String getMaidActionSummary() {
        return "Wait at a connected Maid Rest Station seat during work hours and execute Biocomputer dispatched tasks.";
    }
}
