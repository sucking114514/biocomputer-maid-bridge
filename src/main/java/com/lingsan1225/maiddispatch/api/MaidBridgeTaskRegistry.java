package com.lingsan1225.maiddispatch.api;

import com.github.tartaricacid.touhoulittlemaid.api.task.IMaidTask;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import com.github.tartaricacid.touhoulittlemaid.entity.task.TaskManager;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiPredicate;

/**
 * 面向第三方车万女仆附属模组（如砍树、挖矿等）的公开任务扩展注册表。
 *
 * 三层扩展能力：
 * 1. Java API：调用 {@link #registerTask(TaskSpec)} 注册任务类型、完工策略与可选自定义“仍有工作目标”回调；
 * 2. 数据包 JSON：在 {@code data/<namespace>/biocomputer_maid_bridge/tasks/*.json} 声明外部任务；
 * 3. 自动兜底：即便第三方模组未显式注册，只要已在车万女仆 {@link TaskManager} 中注册了 {@link IMaidTask}，
 *    也能通过其 ResourceLocation 直接调度执行。
 */
public final class MaidBridgeTaskRegistry {

    public enum CompletionKind {
        /** 有事可干型：连续 N 秒（默认 5 秒）附近找不到可处理目标则自动完工回座 */
        WORK_UNTIL_IDLE,
        /** 持续型：按持续秒数 / 工具损毁或无法继续 / 召回指令结束 */
        CONTINUOUS
    }

    public record TaskSpec(
        String alias,
        ResourceLocation maidTaskUid,
        CompletionKind completionKind,
        int idleTimeoutTicks,
        boolean requiresMainHandTool,
        @Nullable BiPredicate<EntityMaid, WorkArea> customHasWorkCheck
    ) {
        public TaskSpec(String alias, ResourceLocation maidTaskUid, CompletionKind completionKind) {
            this(alias, maidTaskUid, completionKind, 100, false, null);
        }
    }

    public record WorkArea(BlockPos center, int radius) {}

    private static final Map<String, TaskSpec> BUILTIN_BY_ALIAS = new LinkedHashMap<>();
    private static final Map<ResourceLocation, TaskSpec> BUILTIN_BY_UID = new LinkedHashMap<>();
    private static final Map<String, TaskSpec> DATAPACK_BY_ALIAS = new LinkedHashMap<>();
    private static final Map<ResourceLocation, TaskSpec> DATAPACK_BY_UID = new LinkedHashMap<>();

    static {
        // 车万女仆本体 + 整合包内置常用任务（全部对齐 Touhou Little Maid 1.5.4 / MaidUseHandCrank 真实 UID）
        registerBuiltin("farm", rl("touhou_little_maid", "farm"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("melon", rl("touhou_little_maid", "melon"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("sugar_cane", rl("touhou_little_maid", "sugar_cane"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("cocoa", rl("touhou_little_maid", "cocoa"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("grass", rl("touhou_little_maid", "grass"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("snow", rl("touhou_little_maid", "snow"), CompletionKind.WORK_UNTIL_IDLE, true);
        registerBuiltin("shears", rl("touhou_little_maid", "shears"), CompletionKind.WORK_UNTIL_IDLE, true);
        registerBuiltin("milk", rl("touhou_little_maid", "milk"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("feed_animal", rl("touhou_little_maid", "feed_animal"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("honey", rl("touhou_little_maid", "honey"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("torch", rl("touhou_little_maid", "torch"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("extinguishing", rl("touhou_little_maid", "extinguishing"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("cooking", rl("maidsoulkitchen", "cook"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("berries_farm", rl("maidsoulkitchen", "berries_farm"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("fruit_farm", rl("maidsoulkitchen", "fruit_farm"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("restaurant_chef", rl("maid_restaurant", "chef"), CompletionKind.WORK_UNTIL_IDLE, false);
        registerBuiltin("restaurant_waiter", rl("maid_restaurant", "waiter"), CompletionKind.WORK_UNTIL_IDLE, false);

        // 持续型任务（支持 N 秒结束 / 工具损毁结束 / 召回结束）
        registerBuiltin("hand_crank", rl("maidusehandcrank", "hand_crank_task"), CompletionKind.CONTINUOUS, false);
        registerBuiltin("fishing", rl("touhou_little_maid", "fishing"), CompletionKind.CONTINUOUS, true);
        registerBuiltin("attack", rl("touhou_little_maid", "attack"), CompletionKind.CONTINUOUS, false);
        registerBuiltin("ranged_attack", rl("touhou_little_maid", "ranged_attack"), CompletionKind.CONTINUOUS, false);
        registerBuiltin("crossbow_attack", rl("touhou_little_maid", "crossbow_attack"), CompletionKind.CONTINUOUS, false);
        registerBuiltin("danmaku_attack", rl("touhou_little_maid", "danmaku_attack"), CompletionKind.CONTINUOUS, false);
        registerBuiltin("gun_attack", rl("touhou_little_maid", "gun_attack"), CompletionKind.CONTINUOUS, false);
    }

    private MaidBridgeTaskRegistry() {}

    private static ResourceLocation rl(String ns, String path) {
        return ResourceLocation.fromNamespaceAndPath(ns, path);
    }

    private static void registerBuiltin(String alias, ResourceLocation uid, CompletionKind kind, boolean requiresTool) {
        TaskSpec spec = new TaskSpec(alias, uid, kind, 100, requiresTool, null);
        BUILTIN_BY_ALIAS.put(alias, spec);
        BUILTIN_BY_UID.put(uid, spec);
    }

    /**
     * 第三方模组 Java API：注册可由能工智人调度的车万女仆任务。
     */
    public static synchronized void registerTask(TaskSpec spec) {
        if (spec == null || spec.maidTaskUid() == null) return;
        if (spec.alias() != null && !spec.alias().isBlank()) {
            BUILTIN_BY_ALIAS.put(spec.alias(), spec);
        }
        BUILTIN_BY_UID.put(spec.maidTaskUid(), spec);
    }

    /**
     * 供数据包重载监听器刷新外部 JSON 定义的任务配置。
     */
    public static synchronized void replaceDatapackTasks(Collection<TaskSpec> specs) {
        DATAPACK_BY_ALIAS.clear();
        DATAPACK_BY_UID.clear();
        for (TaskSpec spec : specs) {
            if (spec.alias() != null && !spec.alias().isBlank()) {
                DATAPACK_BY_ALIAS.put(spec.alias(), spec);
            }
            DATAPACK_BY_UID.put(spec.maidTaskUid(), spec);
        }
    }

    /**
     * 解析模式别名或外部 Task UID，若仅存在于车万女仆 TaskManager 则自动生成兜底规格。
     */
    public static Optional<TaskSpec> resolve(@Nullable String alias, @Nullable ResourceLocation explicitUid) {
        if (explicitUid != null) {
            TaskSpec found = DATAPACK_BY_UID.getOrDefault(explicitUid, BUILTIN_BY_UID.get(explicitUid));
            if (found != null) return Optional.of(found);
            // 零配置兜底：只要车万女仆 TaskManager 注册了该任务即可调度
            if (TaskManager.findTask(explicitUid).isPresent()) {
                return Optional.of(new TaskSpec(explicitUid.toString(), explicitUid, CompletionKind.WORK_UNTIL_IDLE, 100, false, null));
            }
            return Optional.empty();
        }
        if (alias == null || alias.isBlank()) return Optional.empty();
        String trimmed = alias.trim();
        TaskSpec byAlias = DATAPACK_BY_ALIAS.getOrDefault(trimmed, BUILTIN_BY_ALIAS.get(trimmed));
        if (byAlias != null) return Optional.of(byAlias);

        // 也支持直接把 "modid:task_id" 填在 alias 里
        ResourceLocation parsed = ResourceLocation.tryParse(trimmed);
        if (parsed != null) {
            return resolve(null, parsed);
        }
        return Optional.empty();
    }

    /**
     * 查找实际已注册的车万女仆 IMaidTask（对未安装的附属返回 Optional.empty()）。
     */
    public static Optional<IMaidTask> resolveMaidTask(TaskSpec spec) {
        if (spec == null) return Optional.empty();
        Optional<IMaidTask> direct = TaskManager.findTask(spec.maidTaskUid());
        if (direct.isPresent()) return direct;
        // 兼容按路径后缀查找（例如不同附属的炒菜任务 UID 命名差异）
        for (Map.Entry<ResourceLocation, IMaidTask> e : TaskManager.getTaskMap().entrySet()) {
            if (e.getKey().getPath().equals(spec.maidTaskUid().getPath())) {
                return Optional.of(e.getValue());
            }
        }
        return Optional.empty();
    }

    public static Map<String, TaskSpec> getAllRegisteredSpecs() {
        Map<String, TaskSpec> all = new LinkedHashMap<>(BUILTIN_BY_ALIAS);
        all.putAll(DATAPACK_BY_ALIAS);
        return Collections.unmodifiableMap(all);
    }
}
