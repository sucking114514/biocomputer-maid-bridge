package com.lingsan1225.maiddispatch.maid.jobs;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.data.MaidTerminalData;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.maid.MaidBridgeExtension;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.phone.StationMessages;
import com.lingsan1225.maiddispatch.workspace.WorkspaceIndex;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.tags.EnchantmentTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionBrewing;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.item.crafting.StonecutterRecipe;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.GrindstoneBlock;
import net.minecraft.world.level.block.StonecutterBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlastFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.entity.SmokerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Phase 6 功能性方块家族即时工种执行器（每女仆独立实例，v2.1 多条目全量版）：
 * 1. WORKBENCH_CRAFT：工作台现场手搓（完整支持补给单多条目、超 256 批循环、成品直出入库）；
 * 2. SMART_SMELT：智能批量烧炼（支持补给单多种原料按炉种并发投料、多轮续投、无进展看门狗、全数入库）；
 * 3. STONECUT：切石机 1:1 / 1:2 省料批量切石（支持补给单多条目与全量切完、直出入库）；
 * 4. BREW_POTION：酿造台多步多轮自动酿造（支持 >3 瓶多轮循环与多药水补给单、无进展看门狗、直出入库）；
 * 5. GRIND_REPAIR：砂轮祛魔回收经验 / 铁砧按材料修补（支持补给单过滤）；
 * 6. COMPOST：堆肥桶批量堆肥产骨粉（支持补给单多条目与直出入库）。
 */
public final class FunctionalStationJobs {
    public enum StepResult {
        CONTINUE,
        DONE,
        FAILED
    }

    private static final int SMELT_IDLE_TIMEOUT_TICKS = 2400; // 连续 120 秒既无燃烧又无收货才判超时
    private static final int BREW_IDLE_TIMEOUT_TICKS = 2400;  // 连续 120 秒无酿造进展才判超时

    private record RequestedEntry(ItemStack sample, int count) {}

    private static final class SmeltTask {
        final ItemStack sample;
        final String displayName;
        final ItemStack expectedOutput;
        final String expectedOutputName;
        final int expectedOutputPerInput;
        final int requestedTotal;
        int remainingToLoad;
        int loadedTotal;
        int producedTotal;
        final List<BlockPos> preferredFurnaces;

        SmeltTask(
            ItemStack sample,
            String displayName,
            ItemStack expectedOutput,
            String expectedOutputName,
            int expectedOutputPerInput,
            int requestedTotal,
            int loadedTotal,
            int producedTotal,
            List<BlockPos> preferredFurnaces
        ) {
            this.sample = sample;
            this.displayName = displayName;
            this.expectedOutput = expectedOutput;
            this.expectedOutputName = expectedOutputName;
            this.expectedOutputPerInput = Math.max(1, expectedOutputPerInput);
            this.requestedTotal = Math.max(0, requestedTotal);
            this.loadedTotal = Math.max(0, Math.min(this.requestedTotal, loadedTotal));
            this.remainingToLoad = Math.max(0, this.requestedTotal - this.loadedTotal);
            this.producedTotal = Math.max(0, Math.min(maxProducedTotal(), producedTotal));
            this.preferredFurnaces = preferredFurnaces;
        }

        int remainingBudget() {
            return Math.max(0, requestedTotal - loadedTotal);
        }

        int maxProducedTotal() {
            return requestedTotal * expectedOutputPerInput;
        }

        int remainingProduceCap() {
            return Math.max(0, maxProducedTotal() - producedTotal);
        }
    }

    private static final class SmeltFurnaceState {
        final BlockPos pos;
        int taskIndex;
        ItemStack outputBaseline;
        int loadedIntoThisFurnace;
        int producedFromThisFurnace;
        boolean tracked;

        SmeltFurnaceState(
            BlockPos pos,
            int taskIndex,
            ItemStack outputBaseline,
            int loadedIntoThisFurnace,
            int producedFromThisFurnace,
            boolean tracked
        ) {
            this.pos = pos.immutable();
            this.taskIndex = taskIndex;
            this.outputBaseline = outputBaseline == null ? ItemStack.EMPTY : outputBaseline.copy();
            this.loadedIntoThisFurnace = Math.max(0, loadedIntoThisFurnace);
            this.producedFromThisFurnace = Math.max(0, producedFromThisFurnace);
            this.tracked = tracked;
        }
    }

    private static final class BrewTask {
        final ItemStack targetSample;
        final int requestedTotal;
        int remainingToBrew;
        int collectedTotal;
        final List<Item> recipeChain;

        BrewTask(ItemStack targetSample, int requestedTotal, List<Item> recipeChain) {
            this.targetSample = targetSample;
            this.requestedTotal = requestedTotal;
            this.remainingToBrew = requestedTotal;
            this.recipeChain = recipeChain;
        }
    }

    private static final List<Item> COMMON_BREW_REAGENTS = List.of(
        Items.NETHER_WART,
        Items.SUGAR,
        Items.RABBIT_FOOT,
        Items.BLAZE_POWDER,
        Items.GLISTERING_MELON_SLICE,
        Items.SPIDER_EYE,
        Items.GHAST_TEAR,
        Items.MAGMA_CREAM,
        Items.PUFFERFISH,
        Items.GOLDEN_CARROT,
        Items.TURTLE_HELMET,
        Items.PHANTOM_MEMBRANE,
        Items.BREEZE_ROD,
        Items.SLIME_BLOCK,
        Items.STONE,
        Items.COBWEB,
        Items.FERMENTED_SPIDER_EYE,
        Items.REDSTONE,
        Items.GLOWSTONE_DUST,
        Items.GUNPOWDER,
        Items.DRAGON_BREATH
    );

    private static final Set<Item> DEFAULT_COMPOST_SEEDS = Set.of(
        Items.WHEAT_SEEDS,
        Items.BEETROOT_SEEDS,
        Items.PUMPKIN_SEEDS,
        Items.MELON_SEEDS,
        Items.TORCHFLOWER_SEEDS,
        Items.PITCHER_POD,
        Items.OAK_SAPLING,
        Items.SPRUCE_SAPLING,
        Items.BIRCH_SAPLING,
        Items.JUNGLE_SAPLING,
        Items.ACACIA_SAPLING,
        Items.DARK_OAK_SAPLING,
        Items.CHERRY_SAPLING,
        Items.MANGROVE_PROPAGULE
    );

    // 通用冷却与运行态
    private int cooldownTicks = 0;

    // 烧炼状态机（多原料并发 + 多轮续投 + 无进展看门狗 + 持久化账本与炉内基线守卫）
    private boolean smeltInitialized = false;
    private final List<SmeltTask> smeltTasks = new ArrayList<>();
    private final Set<BlockPos> trackedFurnaces = new LinkedHashSet<>();
    private final Map<BlockPos, SmeltFurnaceState> smeltFurnaceStates = new LinkedHashMap<>();
    private final Map<String, Integer> smeltCollectedByName = new LinkedHashMap<>();
    private final List<Component> smeltSkippedNotes = new ArrayList<>();
    private int smeltCollectedTotal = 0;
    private int smeltIdleTicks = 0;
    private int smeltPollTicks = 0;

    // 酿造状态机（多条目 + >3 瓶多轮循环 + 无进展看门狗）
    private boolean brewInitialized = false;
    @Nullable
    private BlockPos brewStandPos = null;
    private final List<BrewTask> brewTasks = new ArrayList<>();
    private int brewTaskIndex = 0;
    private final Deque<Item> currentBrewSteps = new ArrayDeque<>();
    private boolean brewLoadedBottles = false;
    private int brewCurrentRoundBottles = 0;
    private int brewIdleTicks = 0;
    private final List<Component> brewSummaryParts = new ArrayList<>();

    public void reset() {
        cooldownTicks = 0;

        smeltInitialized = false;
        smeltTasks.clear();
        trackedFurnaces.clear();
        smeltFurnaceStates.clear();
        smeltCollectedByName.clear();
        smeltSkippedNotes.clear();
        smeltCollectedTotal = 0;
        smeltIdleTicks = 0;
        smeltPollTicks = 0;

        brewInitialized = false;
        brewStandPos = null;
        brewTasks.clear();
        brewTaskIndex = 0;
        currentBrewSteps.clear();
        brewLoadedBottles = false;
        brewCurrentRoundBottles = 0;
        brewIdleTicks = 0;
        brewSummaryParts.clear();
    }

    // ==================== 1. 现场手搓（WORKBENCH_CRAFT） ====================

    public StepResult tickWorkbenchCraft(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (cooldownTicks > 0) {
            cooldownTicks--;
            return StepResult.CONTINUE;
        }
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
        List<RequestedEntry> requests = resolveRequestedEntries(stationLevel, order, 1);
        if (requests.isEmpty()) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.workbench.need_item"),
                true
            );
            return StepResult.FAILED;
        }

        BlockPos tablePos = CraftingBridgeService.findAvailableCraftingTable(stationLevel, station, maid.blockPosition());
        if (tablePos == null) {
            if (station.getCraftingPolicy() != com.lingsan1225.maiddispatch.block.CraftingPolicy.OFF) {
                List<Component> factoryNotes = new ArrayList<>();
                boolean anyOk = false;
                for (RequestedEntry req : requests) {
                    CraftingBridgeService.CraftResult fRes = CraftingBridgeService.tryFactoryTracks(
                        stationLevel, station, maid, req.sample(), req.count(), order.ioTag()
                    );
                    if (fRes.producedNow() || fRes.orderedAsync()) {
                        anyOk = true;
                        factoryNotes.add(fRes.detail());
                    }
                }
                if (anyOk) {
                    HiddenJobSupport.notifyPhone(
                        level, station, order,
                        StationMessages.joinComponents(factoryNotes, semicolonSep()),
                        false
                    );
                    return StepResult.DONE;
                }
            }
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.workbench.no_table"),
                true
            );
            return StepResult.FAILED;
        }

        if (level == stationLevel && !nav.walkTo(tablePos, 3.6)) {
            return StepResult.CONTINUE;
        }

        List<Component> doneParts = new ArrayList<>();
        List<Component> shortfallParts = new ArrayList<>();
        int totalProduced = 0;

        for (RequestedEntry req : requests) {
            int remaining = req.count();
            int gotForThis = 0;
            @Nullable Component failDetail = null;
            // 循环分批直至满足全部目标数量或原料耗尽（取消 256 单次硬截断）
            int safetyRounds = 0;
            while (remaining > 0 && safetyRounds < 64) {
                safetyRounds++;
                CraftingBridgeService.CraftResult res = CraftingBridgeService.tryHandcraftAtTable(
                    stationLevel, station, maid, req.sample(), remaining, order.ioTag(), tablePos, true
                );
                if (res.producedNow() && res.producedCount() > 0) {
                    gotForThis += res.producedCount();
                    remaining = Math.max(0, req.count() - gotForThis);
                    continue;
                }
                failDetail = res.detail();
                break;
            }

            if (gotForThis < req.count() && station.getCraftingPolicy() != com.lingsan1225.maiddispatch.block.CraftingPolicy.OFF) {
                CraftingBridgeService.CraftResult fRes = CraftingBridgeService.tryFactoryTracks(
                    stationLevel, station, maid, req.sample(), req.count() - gotForThis, order.ioTag()
                );
                if (fRes.producedNow()) {
                    gotForThis += fRes.producedCount();
                } else if (fRes.orderedAsync()) {
                    doneParts.add(fRes.detail());
                }
            }

            Component nameComp = req.sample().getHoverName();
            totalProduced += gotForThis;
            if (gotForThis >= req.count()) {
                doneParts.add(Component.translatable("message.biocomputer_maid_bridge.job.item_count", nameComp, gotForThis));
            } else if (gotForThis > 0) {
                shortfallParts.add(Component.translatable(
                    "message.biocomputer_maid_bridge.job.workbench.partial_shortfall",
                    nameComp, gotForThis, req.count()
                ));
            } else {
                Component reasonComp = failDetail != null
                    ? failDetail
                    : Component.translatable("message.biocomputer_maid_bridge.job.workbench.default_fail_detail");
                shortfallParts.add(Component.translatable(
                    "message.biocomputer_maid_bridge.job.workbench.failed_entry",
                    nameComp, reasonComp
                ));
            }
        }

        if (totalProduced <= 0 && !shortfallParts.isEmpty()) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable(
                    "message.biocomputer_maid_bridge.job.workbench.all_failed",
                    StationMessages.joinComponents(shortfallParts, semicolonSep())
                ),
                true
            );
            return StepResult.FAILED;
        }
        Component msg;
        if (!doneParts.isEmpty() && !shortfallParts.isEmpty()) {
            msg = Component.translatable(
                "message.biocomputer_maid_bridge.job.workbench.done_with_shortfall",
                StationMessages.joinList(doneParts),
                StationMessages.joinComponents(shortfallParts, semicolonSep())
            );
        } else if (!doneParts.isEmpty()) {
            msg = Component.translatable(
                "message.biocomputer_maid_bridge.job.workbench.done",
                StationMessages.joinList(doneParts)
            );
        } else {
            msg = Component.translatable(
                "message.biocomputer_maid_bridge.job.workbench.shortfall_only",
                StationMessages.joinComponents(shortfallParts, semicolonSep())
            );
        }
        HiddenJobSupport.notifyPhone(level, station, order, msg, !shortfallParts.isEmpty());
        return StepResult.DONE;
    }

    // ==================== 2. 智能批量烧炼（SMART_SMELT） ====================

    public StepResult tickSmartSmelt(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        @Nullable MaidTerminalData data,
        StationTaskOrder order,
        String orderToken,
        LumberjackJob.Navigator nav
    ) {
        if (cooldownTicks > 0) {
            cooldownTicks--;
            return StepResult.CONTINUE;
        }
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
        net.minecraft.server.level.ServerPlayer actor = HiddenJobSupport.resolveOnlineOrderActor(stationLevel, maid);
        if (actor == null) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.smelt.operator_offline"),
                true
            );
            return StepResult.FAILED;
        }

        if (!smeltInitialized) {
            smeltInitialized = true;
            boolean restored = tryRestoreSmeltLedger(stationLevel, station, actor, data, orderToken);
            if (!restored) {
                List<RequestedEntry> requests = resolveRequestedEntries(stationLevel, order, 0);
                if (requests.isEmpty()) {
                    ItemStack autoFound = findAnySmeltableInStorage(stationLevel, station, maid, order.ioTag());
                    if (!autoFound.isEmpty()) {
                        int avail = countAvailableExactItem(stationLevel, station, maid, order.ioTag(), autoFound.getItem());
                        if (avail > 0) {
                            requests = List.of(new RequestedEntry(autoFound.copyWithCount(1), Math.min(64, avail)));
                        }
                    }
                }
                if (requests.isEmpty()) {
                    HiddenJobSupport.notifyPhone(
                        level, station, order,
                        Component.translatable("message.biocomputer_maid_bridge.job.smelt.no_target"),
                        true
                    );
                    return StepResult.FAILED;
                }

                for (RequestedEntry req : requests) {
                    ItemStack sample = req.sample().copyWithCount(1);
                    String name = sample.getHoverName().getString();
                    Component nameComp = sample.getHoverName();
                    int avail = countAvailableExactItem(stationLevel, station, maid, order.ioTag(), sample.getItem());
                    int want = req.count() > 0 ? Math.min(avail, req.count()) : Math.min(64, avail);
                    if (want <= 0) {
                        smeltSkippedNotes.add(Component.translatable("message.biocomputer_maid_bridge.job.smelt.skip_out_of_stock", nameComp));
                        continue;
                    }
                    ItemStack expectedOut = resolveExpectedSmeltOutput(stationLevel, sample);
                    if (expectedOut.isEmpty()) {
                        smeltSkippedNotes.add(Component.translatable("message.biocomputer_maid_bridge.job.smelt.skip_no_recipe", nameComp));
                        continue;
                    }
                    List<BlockPos> furnaces = pickPreferredFurnaces(stationLevel, station, sample, actor);
                    if (furnaces.isEmpty()) {
                        smeltSkippedNotes.add(Component.translatable("message.biocomputer_maid_bridge.job.smelt.skip_no_furnace", nameComp));
                        continue;
                    }

                    // 拍摄候选炉输出槽已有物品基线快照，且仅承认输入槽为空的可用炉子（已有原料的炉子不抢占、不计账）
                    boolean hasEmptyInputFurnace = false;
                    for (BlockPos fp : furnaces) {
                        if (!stationLevel.isLoaded(fp) || !stationLevel.mayInteract(actor, fp)) continue;
                        BlockEntity be = stationLevel.getBlockEntity(fp);
                        if (!(be instanceof AbstractFurnaceBlockEntity furnace)) continue;
                        smeltFurnaceStates.computeIfAbsent(
                            fp.immutable(),
                            pos -> new SmeltFurnaceState(pos, -1, furnace.getItem(2).copy(), 0, 0, false)
                        );
                        if (furnace.getItem(0).isEmpty() && canOutputSlotAccept(furnace.getItem(2), expectedOut)) {
                            hasEmptyInputFurnace = true;
                        }
                    }
                    if (!hasEmptyInputFurnace) {
                        smeltSkippedNotes.add(Component.translatable("message.biocomputer_maid_bridge.job.smelt.skip_no_empty_furnace", nameComp));
                        continue;
                    }

                    smeltTasks.add(new SmeltTask(
                        sample,
                        name,
                        expectedOut.copyWithCount(1),
                        expectedOut.getHoverName().getString(),
                        Math.max(1, expectedOut.getCount()),
                        want,
                        0,
                        0,
                        furnaces
                    ));
                }

                if (smeltTasks.isEmpty()) {
                    HiddenJobSupport.notifyPhone(
                        level, station, order,
                        Component.translatable(
                            "message.biocomputer_maid_bridge.job.smelt.start_failed",
                            StationMessages.joinComponents(smeltSkippedNotes, semicolonSep())
                        ),
                        true
                    );
                    return StepResult.FAILED;
                }
                persistSmeltLedger(stationLevel, maid, data, orderToken);
            }
        }

        // 阶段 A：尝试向输入槽为空的优先炉子投料（优先全空炉，其次输出兼容空输入炉；不抢占已有原料炉）
        for (int taskIdx = 0; taskIdx < smeltTasks.size(); taskIdx++) {
            SmeltTask task = smeltTasks.get(taskIdx);
            int remainingBudget = task.remainingBudget();
            if (task.remainingToLoad <= 0 || remainingBudget <= 0) {
                task.remainingToLoad = 0;
                continue;
            }
            BlockPos targetFurnace = pickLoadableFurnace(stationLevel, task, actor);
            if (targetFurnace == null) continue;

            if (level == stationLevel && !nav.walkTo(targetFurnace, 3.8)) {
                return StepResult.CONTINUE;
            }
            if (!stationLevel.mayInteract(actor, targetFurnace)) continue;
            BlockEntity be = stationLevel.getBlockEntity(targetFurnace);
            if (!(be instanceof AbstractFurnaceBlockEntity furnace)) continue;

            // 二次守卫：仅允许向输入槽为空的炉子投料，防止走近期间炉子被外部塞入原料
            if (!furnace.getItem(0).isEmpty()) continue;

            BlockPos immutablePos = targetFurnace.immutable();
            SmeltFurnaceState fState = smeltFurnaceStates.get(immutablePos);
            boolean stateChanged = false;
            if (fState != null && fState.tracked) {
                if (fState.taskIndex >= 0 && fState.taskIndex < smeltTasks.size()) {
                    // 先把本单此前在该炉子烧出的新增产物按原归属任务收清（严守基线与封顶）
                    if (collectFurnaceOutput(stationLevel, station, maid, furnace, fState) > 0) {
                        stateChanged = true;
                    }
                }
                if (fState.taskIndex != taskIdx) {
                    // 炉子切换给本单另一条目复用：验证输出槽兼容并刷新新基线
                    if (!canOutputSlotAccept(furnace.getItem(2), task.expectedOutput)) {
                        if (stateChanged) persistSmeltLedger(stationLevel, maid, data, orderToken);
                        continue;
                    }
                    fState.taskIndex = taskIdx;
                    fState.loadedIntoThisFurnace = 0;
                    fState.producedFromThisFurnace = 0;
                    fState.outputBaseline = furnace.getItem(2).copy();
                } else if (!canOutputSlotAccept(furnace.getItem(2), task.expectedOutput)) {
                    if (stateChanged) persistSmeltLedger(stationLevel, maid, data, orderToken);
                    continue;
                }
            } else {
                // 首次占用该空炉：不收走炉内预存成品，以当前输出槽建立本单基线
                if (!canOutputSlotAccept(furnace.getItem(2), task.expectedOutput)) continue;
                fState = new SmeltFurnaceState(immutablePos, taskIdx, furnace.getItem(2).copy(), 0, 0, false);
                smeltFurnaceStates.put(immutablePos, fState);
            }

            int freshBudget = task.remainingBudget();
            int maxToPut = Math.min(Math.min(task.remainingToLoad, freshBudget), task.sample.getMaxStackSize());
            int loaded = loadSingleFurnace(stationLevel, station, maid, order.ioTag(), furnace, task.sample.getItem(), maxToPut, freshBudget);
            if (loaded > 0) {
                task.loadedTotal = Math.min(task.requestedTotal, task.loadedTotal + loaded);
                task.remainingToLoad = Math.max(0, task.requestedTotal - task.loadedTotal);
                fState.loadedIntoThisFurnace += loaded;
                fState.tracked = true;
                trackedFurnaces.add(immutablePos);
                smeltIdleTicks = 0;
                persistSmeltLedger(stationLevel, maid, data, orderToken);
                maid.swing(InteractionHand.MAIN_HAND);
                stationLevel.playSound(null, targetFurnace, SoundEvents.FURNACE_FIRE_CRACKLE, SoundSource.BLOCKS, 0.7f, 1.0f);
                cooldownTicks = 4;
                return StepResult.CONTINUE;
            } else {
                if (stateChanged) {
                    persistSmeltLedger(stationLevel, maid, data, orderToken);
                }
                // 仓库已无更多该种原料，停止无限空试
                int remainStock = countAvailableExactItem(stationLevel, station, maid, order.ioTag(), task.sample.getItem());
                if (remainStock <= 0) {
                    task.remainingToLoad = 0;
                    persistSmeltLedger(stationLevel, maid, data, orderToken);
                }
            }
        }

        // 阶段 B：每 10 tick 巡检所有追踪中的炉子：按基线与封顶收成品、续燃料、并检测是否仍有本单待烧
        smeltPollTicks++;
        smeltIdleTicks++;
        if (smeltPollTicks % 10 != 0) {
            return StepResult.CONTINUE;
        }

        boolean anyFurnaceBusy = false;
        boolean anyProgress = false;
        boolean ledgerDirty = false;
        for (BlockPos fp : trackedFurnaces) {
            if (!stationLevel.isLoaded(fp) || !stationLevel.mayInteract(actor, fp)) continue;
            BlockEntity be = stationLevel.getBlockEntity(fp);
            if (!(be instanceof AbstractFurnaceBlockEntity furnace)) continue;

            SmeltFurnaceState fState = smeltFurnaceStates.get(fp);
            if (fState == null || !fState.tracked || fState.taskIndex < 0 || fState.taskIndex >= smeltTasks.size()) continue;
            SmeltTask task = smeltTasks.get(fState.taskIndex);

            ItemStack out = furnace.getItem(2);
            if (syncBaselineDownwardIfTaken(out, fState)) {
                ledgerDirty = true;
            }
            int collectable = previewCollectableDelta(out, fState, task);
            if (collectable > 0) {
                if (level == stationLevel && !nav.walkTo(fp, 4.2)) {
                    if (ledgerDirty) persistSmeltLedger(stationLevel, maid, data, orderToken);
                    return StepResult.CONTINUE;
                }
                if (collectFurnaceOutput(stationLevel, station, maid, furnace, fState) > 0) {
                    anyProgress = true;
                    ledgerDirty = true;
                    maid.swing(InteractionHand.MAIN_HAND);
                    stationLevel.playSound(null, fp, SoundEvents.ITEM_PICKUP, SoundSource.BLOCKS, 0.6f, 1.1f);
                }
            }

            boolean quotaStillOpen = (fState.loadedIntoThisFurnace * task.expectedOutputPerInput) > fState.producedFromThisFurnace
                && task.remainingProduceCap() > 0;
            if (!quotaStillOpen) {
                // 本单在这台炉子的目标产出已满额交付，多余原料/产出留炉且不再阻塞完工
                continue;
            }

            ItemStack inSlot = furnace.getItem(0);
            if (!inSlot.isEmpty() && inSlot.getItem() == task.sample.getItem()) {
                anyFurnaceBusy = true;
                if (furnace.getItem(1).isEmpty()) {
                    refillFurnaceFuel(stationLevel, station, maid, order.ioTag(), furnace, inSlot.getCount());
                }
                // 若炉子有火或有燃料，说明正在正常烧炼中，重置无进展计时
                if (furnace.getBlockState().hasProperty(net.minecraft.world.level.block.AbstractFurnaceBlock.LIT)
                    && furnace.getBlockState().getValue(net.minecraft.world.level.block.AbstractFurnaceBlock.LIT)
                    || !furnace.getItem(1).isEmpty()) {
                    anyProgress = true;
                }
            }
        }

        if (ledgerDirty) {
            persistSmeltLedger(stationLevel, maid, data, orderToken);
        }

        if (anyProgress) {
            smeltIdleTicks = 0;
        }

        boolean anyPendingLoad = false;
        for (SmeltTask task : smeltTasks) {
            if (task.remainingToLoad > 0 && task.remainingBudget() > 0) {
                anyPendingLoad = true;
                break;
            }
        }

        // 若所有条目均已投料完毕、且本单追踪炉都已交付/清空 → 按封顶账本口径完工汇报
        if ((!anyFurnaceBusy && !anyPendingLoad) || smeltIdleTicks >= SMELT_IDLE_TIMEOUT_TICKS) {
            rebuildCappedCollectedSummary();
            List<Component> parts = buildSmeltReportParts();
            Component summaryBody = parts.isEmpty()
                ? Component.translatable("message.biocomputer_maid_bridge.job.smelt.report_count_only", smeltCollectedTotal)
                : StationMessages.joinList(parts);
            boolean timedOut = smeltIdleTicks >= SMELT_IDLE_TIMEOUT_TICKS;
            Component msg;
            if (!smeltSkippedNotes.isEmpty()) {
                Component skipped = StationMessages.joinComponents(smeltSkippedNotes, semicolonSep());
                msg = Component.translatable(
                    timedOut
                        ? "message.biocomputer_maid_bridge.job.smelt.timeout_done_skipped"
                        : "message.biocomputer_maid_bridge.job.smelt.all_done_skipped",
                    summaryBody, skipped
                );
            } else {
                msg = Component.translatable(
                    timedOut
                        ? "message.biocomputer_maid_bridge.job.smelt.timeout_done"
                        : "message.biocomputer_maid_bridge.job.smelt.all_done",
                    summaryBody
                );
            }
            HiddenJobSupport.notifyPhone(level, station, order, msg, timedOut || !smeltSkippedNotes.isEmpty());
            return StepResult.DONE;
        }
        return StepResult.CONTINUE;
    }

    @Nullable
    private BlockPos pickLoadableFurnace(ServerLevel level, SmeltTask task, net.minecraft.server.level.ServerPlayer actor) {
        // 严格只选输入槽为空的炉子（跳过已有同种或其他原料的炉子）；
        // 优先选输入/输出均空的炉子，其次选输入空且输出槽兼容本条目预期产物且未满栈的炉子。
        BlockPos nonEmptyOutputFallback = null;
        for (BlockPos fp : task.preferredFurnaces) {
            if (!level.isLoaded(fp) || !level.mayInteract(actor, fp)) continue;
            BlockEntity be = level.getBlockEntity(fp);
            if (!(be instanceof AbstractFurnaceBlockEntity furnace)) continue;
            if (!furnace.getItem(0).isEmpty()) continue;
            ItemStack out = furnace.getItem(2);
            if (out.isEmpty()) {
                return fp;
            }
            if (nonEmptyOutputFallback == null && canOutputSlotAccept(out, task.expectedOutput)) {
                nonEmptyOutputFallback = fp;
            }
        }
        return nonEmptyOutputFallback;
    }

    private static boolean canOutputSlotAccept(ItemStack out, ItemStack expectedOutput) {
        if (out.isEmpty()) return true;
        if (expectedOutput.isEmpty()) return false;
        return ItemStack.isSameItemSameComponents(out, expectedOutput) && out.getCount() < out.getMaxStackSize();
    }

    private static boolean matchesExpectedOutput(ItemStack out, SmeltTask task) {
        if (out.isEmpty() || task.expectedOutput.isEmpty()) return false;
        return ItemStack.isSameItemSameComponents(out, task.expectedOutput);
    }

    /**
     * 若炉内输出槽物品被外部拿走导致低于基线，或已清空/替换为其他物品，则同步下调基线。
     */
    private static boolean syncBaselineDownwardIfTaken(ItemStack out, SmeltFurnaceState fState) {
        if (fState.outputBaseline.isEmpty()) return false;
        if (out.isEmpty()) {
            fState.outputBaseline = ItemStack.EMPTY;
            return true;
        }
        if (ItemStack.isSameItemSameComponents(out, fState.outputBaseline)) {
            if (out.getCount() < fState.outputBaseline.getCount()) {
                fState.outputBaseline = out.copy();
                return true;
            }
            return false;
        }
        return false;
    }

    /**
     * 预算当前炉子输出槽中属于本单且可安全收取的新增产出数量（不修改炉子状态）。
     */
    private static int previewCollectableDelta(ItemStack out, SmeltFurnaceState fState, SmeltTask task) {
        if (!matchesExpectedOutput(out, task)) return 0;
        int delta;
        if (fState.outputBaseline.isEmpty()) {
            delta = out.getCount();
        } else if (ItemStack.isSameItemSameComponents(out, fState.outputBaseline)) {
            delta = Math.max(0, out.getCount() - fState.outputBaseline.getCount());
        } else {
            // 原预存物品已不在槽中，当前槽内均为符合本单预期的新增产物
            delta = out.getCount();
        }
        if (delta <= 0) return 0;
        int furnaceCap = Math.max(0, fState.loadedIntoThisFurnace * task.expectedOutputPerInput - fState.producedFromThisFurnace);
        int taskCap = task.remainingProduceCap();
        return Math.min(delta, Math.min(furnaceCap, taskCap));
    }

    private int collectFurnaceOutput(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        AbstractFurnaceBlockEntity furnace,
        SmeltFurnaceState fState
    ) {
        if (fState.taskIndex < 0 || fState.taskIndex >= smeltTasks.size()) return 0;
        SmeltTask task = smeltTasks.get(fState.taskIndex);
        ItemStack out = furnace.getItem(2);
        syncBaselineDownwardIfTaken(out, fState);
        if (!matchesExpectedOutput(out, task)) return 0;

        // 若原有预存物已不在输出槽中，清空失效基线
        if (!fState.outputBaseline.isEmpty() && !ItemStack.isSameItemSameComponents(out, fState.outputBaseline)) {
            fState.outputBaseline = ItemStack.EMPTY;
        }

        int creditCount = previewCollectableDelta(out, fState, task);
        if (creditCount <= 0) {
            // 超出订单/炉子配额或未超过预存基线的产物留炉，不计入本单战果
            return 0;
        }

        ItemStack taken = furnace.removeItem(2, creditCount);
        furnace.setChanged();
        if (taken.isEmpty()) return 0;

        int cnt = Math.min(taken.getCount(), creditCount);
        task.producedTotal = Math.min(task.maxProducedTotal(), task.producedTotal + cnt);
        fState.producedFromThisFurnace += cnt;
        smeltCollectedTotal += cnt;
        smeltCollectedByName.merge(taken.getHoverName().getString(), cnt, Integer::sum);
        CraftingBridgeService.deliverWorkshopProduct(stationLevel, station, maid, taken);
        return cnt;
    }

    private void rebuildCappedCollectedSummary() {
        smeltCollectedByName.clear();
        int total = 0;
        for (SmeltTask task : smeltTasks) {
            int capped = Math.max(0, Math.min(task.maxProducedTotal(), task.producedTotal));
            task.producedTotal = capped;
            if (capped > 0) {
                smeltCollectedByName.merge(task.expectedOutputName, capped, Integer::sum);
            }
            total += capped;
        }
        smeltCollectedTotal = total;
    }

    private List<Component> buildSmeltReportParts() {
        record AggKey(Item item, net.minecraft.core.component.DataComponentPatch patch) {}
        final class AggEntry {
            final Component name;
            int capped;
            int target;

            AggEntry(Component name) {
                this.name = name;
            }
        }
        Map<AggKey, AggEntry> agg = new LinkedHashMap<>();
        for (SmeltTask task : smeltTasks) {
            int capped = Math.max(0, Math.min(task.maxProducedTotal(), task.producedTotal));
            int target = task.maxProducedTotal();
            ItemStack outRef = !task.expectedOutput.isEmpty() ? task.expectedOutput : task.sample;
            AggKey key = new AggKey(outRef.getItem(), outRef.getComponentsPatch());
            AggEntry entry = agg.computeIfAbsent(key, k -> new AggEntry(outRef.getHoverName()));
            entry.capped += capped;
            entry.target += target;
        }
        List<Component> parts = new ArrayList<>(agg.size());
        for (AggEntry entry : agg.values()) {
            parts.add(Component.translatable(
                "message.biocomputer_maid_bridge.job.smelt.report_entry",
                entry.name, entry.capped, entry.target
            ));
        }
        return parts;
    }

    private void persistSmeltLedger(
        ServerLevel stationLevel,
        EntityMaid maid,
        @Nullable MaidTerminalData data,
        String orderToken
    ) {
        if (data == null || orderToken == null || orderToken.isEmpty()) return;
        CompoundTag root = new CompoundTag();
        var reg = stationLevel.registryAccess();

        ListTag tasksTag = new ListTag();
        for (SmeltTask t : smeltTasks) {
            CompoundTag row = new CompoundTag();
            row.put("Sample", t.sample.saveOptional(reg));
            row.putString("DisplayName", t.displayName);
            row.put("ExpectedOutput", t.expectedOutput.saveOptional(reg));
            row.putString("ExpectedOutputName", t.expectedOutputName);
            row.putInt("ExpectedOutputPerInput", t.expectedOutputPerInput);
            row.putInt("RequestedTotal", t.requestedTotal);
            row.putInt("LoadedTotal", t.loadedTotal);
            row.putInt("ProducedTotal", t.producedTotal);
            tasksTag.add(row);
        }
        root.put("Tasks", tasksTag);

        ListTag furnacesTag = new ListTag();
        for (SmeltFurnaceState fs : smeltFurnaceStates.values()) {
            CompoundTag row = new CompoundTag();
            row.putLong("Pos", fs.pos.asLong());
            row.putInt("TaskIndex", fs.taskIndex);
            row.put("OutputBaseline", fs.outputBaseline.saveOptional(reg));
            row.putInt("LoadedIntoThisFurnace", fs.loadedIntoThisFurnace);
            row.putInt("ProducedFromThisFurnace", fs.producedFromThisFurnace);
            row.putBoolean("Tracked", fs.tracked);
            furnacesTag.add(row);
        }
        root.put("Furnaces", furnacesTag);

        ListTag skippedTag = new ListTag();
        for (Component note : smeltSkippedNotes) {
            if (note != null) {
                skippedTag.add(StringTag.valueOf(Component.Serializer.toJson(note, reg)));
            }
        }
        root.put("SkippedNoteJsons", skippedTag);

        rebuildCappedCollectedSummary();
        root.putInt("CollectedTotal", smeltCollectedTotal);
        CompoundTag collectedMap = new CompoundTag();
        smeltCollectedByName.forEach(collectedMap::putInt);
        root.put("CollectedByName", collectedMap);

        data.saveSmeltLedger(orderToken, root);
        if (MaidBridgeExtension.TERMINAL_DATA_KEY != null) {
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        }
    }

    private boolean tryRestoreSmeltLedger(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        net.minecraft.server.level.ServerPlayer actor,
        @Nullable MaidTerminalData data,
        String orderToken
    ) {
        if (data == null || orderToken == null || orderToken.isEmpty()) return false;
        if (!data.hasSmeltLedger() || !orderToken.equals(data.getSmeltLedgerToken())) return false;

        CompoundTag root = data.getSmeltLedgerTag();
        if (!root.contains("Tasks", Tag.TAG_LIST)) return false;

        var reg = stationLevel.registryAccess();
        ListTag tasksTag = root.getList("Tasks", Tag.TAG_COMPOUND);
        if (tasksTag.isEmpty()) return false;

        smeltTasks.clear();
        trackedFurnaces.clear();
        smeltFurnaceStates.clear();
        smeltSkippedNotes.clear();
        smeltCollectedByName.clear();
        smeltCollectedTotal = 0;

        for (int i = 0; i < tasksTag.size(); i++) {
            CompoundTag row = tasksTag.getCompound(i);
            ItemStack sample = ItemStack.parseOptional(reg, row.getCompound("Sample"));
            if (sample.isEmpty()) continue;
            ItemStack expectedOut = ItemStack.parseOptional(reg, row.getCompound("ExpectedOutput"));
            if (expectedOut.isEmpty()) {
                expectedOut = resolveExpectedSmeltOutput(stationLevel, sample);
            }
            String displayName = row.contains("DisplayName", Tag.TAG_STRING)
                ? row.getString("DisplayName") : sample.getHoverName().getString();
            String expectedOutName = row.contains("ExpectedOutputName", Tag.TAG_STRING)
                ? row.getString("ExpectedOutputName")
                : (expectedOut.isEmpty() ? displayName : expectedOut.getHoverName().getString());
            int outPerInput = Math.max(1, row.getInt("ExpectedOutputPerInput"));
            int requestedTotal = Math.max(0, row.getInt("RequestedTotal"));
            int loadedTotal = Math.max(0, Math.min(requestedTotal, row.getInt("LoadedTotal")));
            int producedTotal = Math.max(0, row.getInt("ProducedTotal"));
            List<BlockPos> preferred = pickPreferredFurnaces(stationLevel, station, sample, actor);
            smeltTasks.add(new SmeltTask(
                sample.copyWithCount(1),
                displayName,
                expectedOut.isEmpty() ? ItemStack.EMPTY : expectedOut.copyWithCount(1),
                expectedOutName,
                outPerInput,
                requestedTotal,
                loadedTotal,
                producedTotal,
                preferred
            ));
        }

        if (smeltTasks.isEmpty()) {
            return false;
        }

        if (root.contains("Furnaces", Tag.TAG_LIST)) {
            ListTag furnacesTag = root.getList("Furnaces", Tag.TAG_COMPOUND);
            for (int i = 0; i < furnacesTag.size(); i++) {
                CompoundTag row = furnacesTag.getCompound(i);
                BlockPos pos = BlockPos.of(row.getLong("Pos")).immutable();
                int taskIdx = row.getInt("TaskIndex");
                ItemStack baseline = ItemStack.parseOptional(reg, row.getCompound("OutputBaseline"));
                int loadedInF = Math.max(0, row.getInt("LoadedIntoThisFurnace"));
                int producedInF = Math.max(0, row.getInt("ProducedFromThisFurnace"));
                boolean tracked = row.getBoolean("Tracked");
                SmeltFurnaceState fs = new SmeltFurnaceState(pos, taskIdx, baseline, loadedInF, producedInF, tracked);
                smeltFurnaceStates.put(pos, fs);
                if (tracked && taskIdx >= 0 && taskIdx < smeltTasks.size()) {
                    trackedFurnaces.add(pos);
                    SmeltTask ownerTask = smeltTasks.get(taskIdx);
                    if (!ownerTask.preferredFurnaces.contains(pos)) {
                        ownerTask.preferredFurnaces.add(pos);
                    }
                }
            }
        }

        if (root.contains("SkippedNoteJsons", Tag.TAG_LIST)) {
            ListTag skippedTag = root.getList("SkippedNoteJsons", Tag.TAG_STRING);
            for (int i = 0; i < skippedTag.size(); i++) {
                smeltSkippedNotes.add(parseLedgerComponent(skippedTag.getString(i), reg));
            }
        } else if (root.contains("SkippedNotes", Tag.TAG_LIST)) {
            ListTag skippedTag = root.getList("SkippedNotes", Tag.TAG_STRING);
            for (int i = 0; i < skippedTag.size(); i++) {
                smeltSkippedNotes.add(Component.literal(skippedTag.getString(i)));
            }
        }

        rebuildCappedCollectedSummary();
        return true;
    }

    private static ItemStack resolveExpectedSmeltOutput(ServerLevel level, ItemStack inputSample) {
        SingleRecipeInput single = new SingleRecipeInput(inputSample);
        var rm = level.getRecipeManager();
        var reg = level.registryAccess();
        var blast = rm.getRecipeFor(RecipeType.BLASTING, single, level);
        if (blast.isPresent()) {
            ItemStack res = blast.get().value().getResultItem(reg);
            if (!res.isEmpty()) return res.copy();
        }
        var smoke = rm.getRecipeFor(RecipeType.SMOKING, single, level);
        if (smoke.isPresent()) {
            ItemStack res = smoke.get().value().getResultItem(reg);
            if (!res.isEmpty()) return res.copy();
        }
        var smelt = rm.getRecipeFor(RecipeType.SMELTING, single, level);
        if (smelt.isPresent()) {
            ItemStack res = smelt.get().value().getResultItem(reg);
            if (!res.isEmpty()) return res.copy();
        }
        return ItemStack.EMPTY;
    }

    // ==================== 3. 批量切石（STONECUT） ====================

    public StepResult tickStonecut(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (cooldownTicks > 0) {
            cooldownTicks--;
            return StepResult.CONTINUE;
        }
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
        List<RequestedEntry> requests = resolveRequestedEntries(stationLevel, order, 16);
        if (requests.isEmpty()) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.stonecut.need_item"),
                true
            );
            return StepResult.FAILED;
        }

        BlockPos cutterPos = findNearestFunctionalOrNearby(
            stationLevel, station, maid.blockPosition(),
            WorkspaceIndex.FunctionalBlockKind.STONECUTTER,
            st -> st.getBlock() instanceof StonecutterBlock,
            8
        );
        if (cutterPos == null) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.stonecut.no_cutter"),
                true
            );
            return StepResult.FAILED;
        }

        if (level == stationLevel && !nav.walkTo(cutterPos, 3.6)) {
            return StepResult.CONTINUE;
        }

        List<RecipeHolder<StonecutterRecipe>> allCut = stationLevel.getRecipeManager().getAllRecipesFor(RecipeType.STONECUTTING);
        List<Component> doneParts = new ArrayList<>();
        List<Component> failParts = new ArrayList<>();
        int totalProduced = 0;

        for (RequestedEntry req : requests) {
            ItemStack wanted = req.sample();
            int wantedCount = Math.max(1, req.count());
            int producedForThis = 0;

            // 支持消耗多种同配方原料直到凑齐 wantedCount
            while (producedForThis < wantedCount) {
                Map<Item, Integer> available = CraftingBridgeService.snapshotAvailableCounts(stationLevel, station, maid, order.ioTag());
                Item bestInput = null;
                int bestStock = 0;
                ItemStack bestOutput = ItemStack.EMPTY;

                for (RecipeHolder<StonecutterRecipe> holder : allCut) {
                    StonecutterRecipe r = holder.value();
                    ItemStack res = r.getResultItem(stationLevel.registryAccess());
                    if (res.isEmpty() || !ItemStack.isSameItem(res, wanted)) continue;
                    if (r.getIngredients().isEmpty()) continue;
                    for (ItemStack opt : r.getIngredients().get(0).getItems()) {
                        if (opt.isEmpty()) continue;
                        int have = available.getOrDefault(opt.getItem(), 0);
                        if (have > bestStock) {
                            bestStock = have;
                            bestInput = opt.getItem();
                            bestOutput = res.copy();
                        }
                    }
                }
                if (bestInput == null || bestStock <= 0 || bestOutput.isEmpty()) break;

                int perCut = Math.max(1, bestOutput.getCount());
                int remain = wantedCount - producedForThis;
                int cutsNeeded = Math.min(bestStock, (remain + perCut - 1) / perCut);
                ItemStack pulled = CraftingBridgeService.extractItemFromAllSources(stationLevel, station, maid, order.ioTag(), bestInput, cutsNeeded);
                if (pulled.isEmpty()) break;

                int outAmt = pulled.getCount() * perCut;
                producedForThis += outAmt;
                CraftingBridgeService.deliverWorkshopProduct(stationLevel, station, maid, new ItemStack(bestOutput.getItem(), outAmt));
            }

            totalProduced += producedForThis;
            Component nameComp = wanted.getHoverName();
            if (producedForThis >= wantedCount) {
                doneParts.add(Component.translatable("message.biocomputer_maid_bridge.job.item_count", nameComp, producedForThis));
            } else if (producedForThis > 0) {
                failParts.add(Component.translatable(
                    "message.biocomputer_maid_bridge.job.stonecut.partial",
                    nameComp, producedForThis, wantedCount
                ));
            } else {
                failParts.add(Component.translatable(
                    "message.biocomputer_maid_bridge.job.stonecut.no_input_or_recipe",
                    nameComp
                ));
            }
        }

        if (totalProduced <= 0) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable(
                    "message.biocomputer_maid_bridge.job.stonecut.all_failed",
                    StationMessages.joinComponents(failParts, semicolonSep())
                ),
                true
            );
            return StepResult.FAILED;
        }

        maid.swing(InteractionHand.MAIN_HAND);
        stationLevel.playSound(null, cutterPos, SoundEvents.UI_STONECUTTER_TAKE_RESULT, SoundSource.BLOCKS, 0.85f, 1.05f);
        stationLevel.sendParticles(
            ParticleTypes.CRIT,
            cutterPos.getX() + 0.5, cutterPos.getY() + 0.9, cutterPos.getZ() + 0.5,
            8, 0.25, 0.15, 0.25, 0.05
        );
        Component msg;
        if (!doneParts.isEmpty() && !failParts.isEmpty()) {
            msg = Component.translatable(
                "message.biocomputer_maid_bridge.job.stonecut.done_with_partial",
                StationMessages.joinList(doneParts),
                StationMessages.joinComponents(failParts, semicolonSep())
            );
        } else if (!doneParts.isEmpty()) {
            msg = Component.translatable(
                "message.biocomputer_maid_bridge.job.stonecut.done",
                StationMessages.joinList(doneParts)
            );
        } else {
            msg = Component.translatable(
                "message.biocomputer_maid_bridge.job.stonecut.partial_only",
                StationMessages.joinComponents(failParts, semicolonSep())
            );
        }
        HiddenJobSupport.notifyPhone(level, station, order, msg, !failParts.isEmpty());
        return StepResult.DONE;
    }

    // ==================== 4. 批量酿造（BREW_POTION，支持 >3 瓶多轮循环与多药水补给单） ====================

    public StepResult tickBrewPotion(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (cooldownTicks > 0) {
            cooldownTicks--;
            return StepResult.CONTINUE;
        }
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
        net.minecraft.server.level.ServerPlayer actor = HiddenJobSupport.resolveOnlineOrderActor(stationLevel, maid);
        if (actor == null) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.brew.operator_offline"),
                true
            );
            return StepResult.FAILED;
        }

        if (!brewInitialized) {
            brewInitialized = true;
            List<RequestedEntry> requests = resolveRequestedEntries(stationLevel, order, 3);
            if (requests.isEmpty()) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable("message.biocomputer_maid_bridge.job.brew.need_item"),
                    true
                );
                return StepResult.FAILED;
            }

            brewStandPos = findPermittedBrewingStand(stationLevel, station, maid.blockPosition(), actor);
            if (brewStandPos == null) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable("message.biocomputer_maid_bridge.job.brew.no_stand"),
                    true
                );
                return StepResult.FAILED;
            }

            List<Component> invalidNotes = new ArrayList<>();
            for (RequestedEntry req : requests) {
                List<Item> plan = planBrewingChain(stationLevel.potionBrewing(), req.sample());
                if (plan == null || plan.isEmpty()) {
                    invalidNotes.add(Component.translatable(
                        "message.biocomputer_maid_bridge.job.brew.invalid_chain",
                        req.sample().getHoverName()
                    ));
                    continue;
                }
                brewTasks.add(new BrewTask(req.sample().copyWithCount(1), Math.max(1, req.count()), plan));
            }
            if (brewTasks.isEmpty()) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable(
                        "message.biocomputer_maid_bridge.job.brew.all_failed",
                        StationMessages.joinComponents(invalidNotes, semicolonSep())
                    ),
                    true
                );
                return StepResult.FAILED;
            }
            brewTaskIndex = 0;
            brewLoadedBottles = false;
            currentBrewSteps.clear();
        }

        if (brewStandPos == null || !stationLevel.isLoaded(brewStandPos)) {
            return StepResult.FAILED;
        }
        if (!stationLevel.mayInteract(actor, brewStandPos)) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.brew.no_permission"),
                true
            );
            return StepResult.FAILED;
        }
        if (level == stationLevel && !nav.walkTo(brewStandPos, 3.6)) {
            return StepResult.CONTINUE;
        }

        BlockEntity be = stationLevel.getBlockEntity(brewStandPos);
        if (!(be instanceof BrewingStandBlockEntity stand)) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.brew.stand_removed"),
                true
            );
            return StepResult.FAILED;
        }

        if (brewTaskIndex >= brewTasks.size()) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable(
                    "message.biocomputer_maid_bridge.job.brew.all_done",
                    StationMessages.joinList(brewSummaryParts)
                ),
                false
            );
            return StepResult.DONE;
        }

        BrewTask curTask = brewTasks.get(brewTaskIndex);

        // 1) 自动补烈焰粉（槽 4）
        if (stand.getItem(4).isEmpty()) {
            ItemStack blaze = CraftingBridgeService.extractItemFromAllSources(stationLevel, station, maid, order.ioTag(), Items.BLAZE_POWDER, 2);
            if (!blaze.isEmpty()) {
                stand.setItem(4, blaze);
                stand.setChanged();
            }
        }

        // 2) 开启新一轮（每轮最多 3 瓶，若目标 6 瓶自动循环 2 轮！）
        if (!brewLoadedBottles) {
            int roundWant = Math.min(3, curTask.remainingToBrew);

            // 预检本轮所需主材是否齐全，缺料直接终止当前条目并明确汇报
            Map<Item, Integer> avail = CraftingBridgeService.snapshotAvailableCounts(stationLevel, station, maid, order.ioTag());
            for (Item stepReagent : curTask.recipeChain) {
                if (avail.getOrDefault(stepReagent, 0) < 1) {
                    brewSummaryParts.add(Component.translatable(
                        "message.biocomputer_maid_bridge.job.brew.shortage_reagent_entry",
                        curTask.targetSample.getHoverName(),
                        curTask.collectedTotal,
                        curTask.requestedTotal,
                        stepReagent.getDescription()
                    ));
                    brewTaskIndex++;
                    if (brewTaskIndex >= brewTasks.size()) {
                        HiddenJobSupport.notifyPhone(
                            level, station, order,
                            Component.translatable(
                                "message.biocomputer_maid_bridge.job.brew.partial_shortage",
                                StationMessages.joinComponents(brewSummaryParts, semicolonSep())
                            ),
                            true
                        );
                        return curTask.collectedTotal > 0 ? StepResult.DONE : StepResult.FAILED;
                    }
                    return StepResult.CONTINUE;
                }
            }

            int loaded = 0;
            for (int slot = 0; slot < 3 && loaded < roundWant; slot++) {
                ItemStack existing = stand.getItem(slot);
                if (!existing.isEmpty()) {
                    if (isWaterBottle(existing)) {
                        loaded++;
                    }
                    continue;
                }
                ItemStack bottle = pullWaterBottle(stationLevel, station, maid, order.ioTag());
                if (bottle.isEmpty()) break;
                stand.setItem(slot, bottle.copyWithCount(1));
                loaded++;
            }
            stand.setChanged();

            if (loaded <= 0) {
                brewSummaryParts.add(Component.translatable(
                    "message.biocomputer_maid_bridge.job.brew.shortage_bottle_entry",
                    curTask.targetSample.getHoverName(),
                    curTask.collectedTotal,
                    curTask.requestedTotal
                ));
                brewTaskIndex++;
                if (brewTaskIndex >= brewTasks.size()) {
                    HiddenJobSupport.notifyPhone(
                        level, station, order,
                        Component.translatable(
                            "message.biocomputer_maid_bridge.job.brew.missing_bottles",
                            StationMessages.joinComponents(brewSummaryParts, semicolonSep())
                        ),
                        true
                    );
                    return curTask.collectedTotal > 0 ? StepResult.DONE : StepResult.FAILED;
                }
                return StepResult.CONTINUE;
            }

            currentBrewSteps.clear();
            currentBrewSteps.addAll(curTask.recipeChain);
            brewLoadedBottles = true;
            brewCurrentRoundBottles = loaded;
            brewIdleTicks = 0;
            if (curTask.collectedTotal == 0) {
                int totalRounds = (curTask.requestedTotal + 2) / 3;
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable(
                        "message.biocomputer_maid_bridge.job.brew.started",
                        curTask.targetSample.getHoverName(),
                        curTask.requestedTotal,
                        totalRounds,
                        curTask.recipeChain.size()
                    ),
                    false
                );
            }
        }

        // 3) 若槽 3 正在酿造，等待本步结束
        brewIdleTicks++;
        if (!stand.getItem(3).isEmpty()) {
            cooldownTicks = 10;
            if (brewIdleTicks >= BREW_IDLE_TIMEOUT_TICKS) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable(
                        "message.biocomputer_maid_bridge.job.brew.timeout",
                        curTask.collectedTotal, curTask.requestedTotal
                    ),
                    true
                );
                return StepResult.FAILED;
            }
            return StepResult.CONTINUE;
        }

        // 4) 推入本轮下一步主材
        if (!currentBrewSteps.isEmpty()) {
            Item nextReagent = currentBrewSteps.pollFirst();
            ItemStack reagent = CraftingBridgeService.extractItemFromAllSources(stationLevel, station, maid, order.ioTag(), nextReagent, 1);
            if (reagent.isEmpty()) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable(
                        "message.biocomputer_maid_bridge.job.brew.mid_missing_reagent",
                        nextReagent.getDescription()
                    ),
                    true
                );
                return StepResult.FAILED;
            }
            stand.setItem(3, reagent.copyWithCount(1));
            stand.setChanged();
            brewIdleTicks = 0;
            maid.swing(InteractionHand.MAIN_HAND);
            stationLevel.playSound(null, brewStandPos, SoundEvents.BREWING_STAND_BREW, SoundSource.BLOCKS, 0.7f, 1.15f);
            cooldownTicks = 15;
            return StepResult.CONTINUE;
        }

        // 5) 本轮全部主材已消耗完毕，收取成品药水直接入库
        int collected = 0;
        for (int slot = 0; slot < 3; slot++) {
            ItemStack potion = stand.getItem(slot);
            if (!potion.isEmpty()) {
                stand.setItem(slot, ItemStack.EMPTY);
                CraftingBridgeService.deliverWorkshopProduct(stationLevel, station, maid, potion);
                collected++;
            }
        }
        stand.setChanged();
        maid.swing(InteractionHand.MAIN_HAND);
        stationLevel.playSound(null, brewStandPos, SoundEvents.BOTTLE_FILL, SoundSource.BLOCKS, 0.8f, 1.1f);

        int delta = Math.max(collected, brewCurrentRoundBottles);
        curTask.collectedTotal += collected;
        curTask.remainingToBrew = Math.max(0, curTask.remainingToBrew - delta);
        brewLoadedBottles = false;
        brewCurrentRoundBottles = 0;
        brewIdleTicks = 0;

        if (curTask.remainingToBrew <= 0) {
            brewSummaryParts.add(Component.translatable(
                "message.biocomputer_maid_bridge.job.item_count",
                curTask.targetSample.getHoverName(), curTask.collectedTotal
            ));
            brewTaskIndex++;
            if (brewTaskIndex >= brewTasks.size()) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable(
                        "message.biocomputer_maid_bridge.job.brew.all_done",
                        StationMessages.joinList(brewSummaryParts)
                    ),
                    false
                );
                return StepResult.DONE;
            }
        }
        cooldownTicks = 5;
        return StepResult.CONTINUE;
    }

    // ==================== 5. 砂轮祛魔 & 铁砧修补（GRIND_REPAIR） ====================

    public StepResult tickGrindOrRepair(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        boolean isAnvil = "anvil".equalsIgnoreCase(order.extraArg());
        return isAnvil
            ? tickAnvilRepair(level, maid, station, order, nav)
            : tickGrindDisenchant(level, maid, station, order, nav);
    }

    private StepResult tickGrindDisenchant(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
        BlockPos grindPos = findNearestFunctionalOrNearby(
            stationLevel, station, maid.blockPosition(),
            WorkspaceIndex.FunctionalBlockKind.GRINDSTONE,
            st -> st.getBlock() instanceof GrindstoneBlock,
            8
        );
        if (grindPos == null) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.grind.no_grindstone"),
                true
            );
            return StepResult.FAILED;
        }
        if (level == stationLevel && !nav.walkTo(grindPos, 3.6)) {
            return StepResult.CONTINUE;
        }

        List<RequestedEntry> filters = resolveRequestedEntries(stationLevel, order, 16);
        int limit = filters.isEmpty()
            ? Math.max(1, order.extraCount() > 0 ? order.extraCount() : 32)
            : filters.stream().mapToInt(RequestedEntry::count).sum();
        int processed = 0;
        int totalXp = 0;

        List<IItemHandler> sources = collectStationEditableHandlers(stationLevel, station, maid, order.ioTag());
        for (int srcIdx = 0; srcIdx < sources.size(); srcIdx++) {
            IItemHandler h = sources.get(srcIdx);
            boolean isMaidBackpack = (srcIdx == 0);
            for (int slot = 0; slot < h.getSlots() && processed < limit; slot++) {
                if (isMaidBackpack && station.isSlotProtected(slot)) continue;
                ItemStack st = h.getStackInSlot(slot);
                if (st.isEmpty()) continue;
                if (!matchesAnyFilter(st, filters)) continue;
                if (!hasRemovableNonCurseEnchant(st)) continue;

                ItemStack pulled = h.extractItem(slot, 1, false);
                if (pulled.isEmpty()) continue;

                int xp = stripNonCurseEnchantments(pulled);
                totalXp += xp;
                processed++;
                ItemStack rem = h.insertItem(slot, pulled, false);
                if (!rem.isEmpty()) {
                    CraftingBridgeService.deliverWorkshopProduct(stationLevel, station, maid, rem);
                }
            }
        }

        if (processed == 0) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.grind.no_gear"),
                true
            );
            return StepResult.FAILED;
        }

        maid.swing(InteractionHand.MAIN_HAND);
        stationLevel.playSound(null, grindPos, SoundEvents.GRINDSTONE_USE, SoundSource.BLOCKS, 0.9f, 1.0f);
        if (totalXp > 0) {
            ExperienceOrb.award(stationLevel, grindPos.getCenter().add(0, 0.6, 0), totalXp);
        }
        HiddenJobSupport.notifyPhone(
            level, station, order,
            Component.translatable("message.biocomputer_maid_bridge.job.grind.done", processed, totalXp),
            false
        );
        return StepResult.DONE;
    }

    private StepResult tickAnvilRepair(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
        BlockPos anvilPos = findNearestFunctionalOrNearby(
            stationLevel, station, maid.blockPosition(),
            WorkspaceIndex.FunctionalBlockKind.ANVIL,
            st -> st.getBlock() instanceof AnvilBlock,
            8
        );
        if (anvilPos == null) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.anvil.no_anvil"),
                true
            );
            return StepResult.FAILED;
        }
        if (level == stationLevel && !nav.walkTo(anvilPos, 3.6)) {
            return StepResult.CONTINUE;
        }

        List<RequestedEntry> filters = resolveRequestedEntries(stationLevel, order, 8);
        int limit = filters.isEmpty()
            ? Math.max(1, order.extraCount() > 0 ? order.extraCount() : 16)
            : filters.stream().mapToInt(RequestedEntry::count).sum();
        int repairedCount = 0;
        int materialsUsed = 0;

        List<IItemHandler> sources = collectStationEditableHandlers(stationLevel, station, maid, order.ioTag());
        for (int srcIdx = 0; srcIdx < sources.size(); srcIdx++) {
            IItemHandler h = sources.get(srcIdx);
            boolean isMaidBackpack = (srcIdx == 0);
            for (int slot = 0; slot < h.getSlots() && repairedCount < limit; slot++) {
                if (isMaidBackpack && station.isSlotProtected(slot)) continue;
                ItemStack st = h.getStackInSlot(slot);
                if (st.isEmpty() || !st.isDamageableItem() || !st.isDamaged()) continue;
                if (!matchesAnyFilter(st, filters)) continue;

                ItemStack pulled = h.extractItem(slot, 1, false);
                if (pulled.isEmpty()) continue;

                int perUnitRepair = Math.max(1, pulled.getMaxDamage() / 4);
                int usedForThis = 0;
                while (pulled.isDamaged() && usedForThis < 4) {
                    final ItemStack gearRef = pulled;
                    ItemStack mat = pullMatchingRepairMaterial(stationLevel, station, maid, order.ioTag(), gearRef);
                    if (mat.isEmpty()) break;
                    pulled.setDamageValue(Math.max(0, pulled.getDamageValue() - perUnitRepair));
                    usedForThis++;
                    materialsUsed++;
                }

                ItemStack rem = h.insertItem(slot, pulled, false);
                if (!rem.isEmpty()) {
                    CraftingBridgeService.deliverWorkshopProduct(stationLevel, station, maid, rem);
                }
                if (usedForThis > 0) {
                    repairedCount++;
                }
            }
        }

        if (repairedCount == 0) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.anvil.no_gear_or_mat"),
                true
            );
            return StepResult.FAILED;
        }

        maid.swing(InteractionHand.MAIN_HAND);
        stationLevel.playSound(null, anvilPos, SoundEvents.ANVIL_USE, SoundSource.BLOCKS, 0.85f, 1.05f);
        stationLevel.sendParticles(
            ParticleTypes.HAPPY_VILLAGER,
            anvilPos.getX() + 0.5, anvilPos.getY() + 1.0, anvilPos.getZ() + 0.5,
            8, 0.25, 0.2, 0.25, 0.02
        );
        HiddenJobSupport.notifyPhone(
            level, station, order,
            Component.translatable("message.biocomputer_maid_bridge.job.anvil.done", repairedCount, materialsUsed),
            false
        );
        return StepResult.DONE;
    }

    // ==================== 6. 种子堆肥（COMPOST） ====================

    public StepResult tickCompost(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        ServerLevel stationLevel = WirelessIORouter.resolveStationLevel(level, station);
        BlockPos composterPos = findNearestFunctionalOrNearby(
            stationLevel, station, maid.blockPosition(),
            WorkspaceIndex.FunctionalBlockKind.COMPOSTER,
            st -> st.getBlock() instanceof ComposterBlock,
            8
        );
        if (composterPos == null) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.compost.no_composter"),
                true
            );
            return StepResult.FAILED;
        }
        if (level == stationLevel && !nav.walkTo(composterPos, 3.6)) {
            return StepResult.CONTINUE;
        }

        net.minecraft.server.level.ServerPlayer actor = HiddenJobSupport.resolveOnlineOrderActor(stationLevel, maid);
        if (actor == null || !stationLevel.mayInteract(actor, composterPos)) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.compost.no_permission"),
                true
            );
            return StepResult.FAILED;
        }

        BlockState compState = stationLevel.getBlockState(composterPos);
        if (!(compState.getBlock() instanceof ComposterBlock) || !compState.hasProperty(ComposterBlock.LEVEL)) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.compost.state_changed"),
                true
            );
            return StepResult.FAILED;
        }

        List<RequestedEntry> requests = resolveRequestedEntries(stationLevel, order, 64);
        Map<Item, Integer> available = CraftingBridgeService.snapshotAvailableCounts(stationLevel, station, maid, order.ioTag());
        Map<Item, Integer> itemLimits = new LinkedHashMap<>();

        if (!requests.isEmpty()) {
            for (RequestedEntry req : requests) {
                if (ComposterBlock.COMPOSTABLES.containsKey(req.sample().getItem())) {
                    itemLimits.merge(req.sample().getItem(), Math.max(1, req.count()), Integer::sum);
                }
            }
            if (itemLimits.isEmpty()) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable("message.biocomputer_maid_bridge.job.compost.not_compostable"),
                    true
                );
                return StepResult.FAILED;
            }
        } else {
            int maxConsume = Math.max(1, order.extraCount() > 0 ? order.extraCount() : 64);
            for (Item seed : DEFAULT_COMPOST_SEEDS) {
                if (available.getOrDefault(seed, 0) > 0 && ComposterBlock.COMPOSTABLES.containsKey(seed)) {
                    itemLimits.put(seed, maxConsume);
                }
            }
        }

        if (itemLimits.isEmpty()) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.compost.no_seeds"),
                true
            );
            return StepResult.FAILED;
        }

        int currentLevel = compState.getValue(ComposterBlock.LEVEL);
        int consumed = 0;
        int boneMealProduced = 0;
        List<ItemStack> pulledStacks = new ArrayList<>();

        for (Map.Entry<Item, Integer> entry : itemLimits.entrySet()) {
            Item item = entry.getKey();
            int stock = available.getOrDefault(item, 0);
            int take = Math.min(stock, entry.getValue());
            if (take <= 0) continue;

            ItemStack pulled = CraftingBridgeService.extractItemFromAllSources(stationLevel, station, maid, order.ioTag(), item, take);
            if (pulled.isEmpty()) continue;
            pulledStacks.add(pulled);

            float chance = ComposterBlock.COMPOSTABLES.getFloat(item);
            for (int i = 0; i < pulled.getCount(); i++) {
                consumed++;
                if (currentLevel >= 7 || stationLevel.random.nextFloat() < chance) {
                    currentLevel++;
                    if (currentLevel >= 7) {
                        boneMealProduced++;
                        currentLevel = 0;
                    }
                }
            }
        }

        if (consumed == 0) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.compost.none_extracted"),
                true
            );
            return StepResult.FAILED;
        }

        BlockState latestState = stationLevel.getBlockState(composterPos);
        boolean stillValid = latestState.getBlock() instanceof ComposterBlock
            && latestState.hasProperty(ComposterBlock.LEVEL)
            && stationLevel.mayInteract(actor, composterPos);
        BlockState targetState = stillValid ? latestState.setValue(ComposterBlock.LEVEL, Math.min(7, currentLevel)) : null;
        boolean committed = stillValid && (targetState.equals(latestState)
            || stationLevel.setBlock(composterPos, targetState, Block.UPDATE_ALL));
        if (!committed) {
            for (ItemStack stack : pulledStacks) {
                HiddenJobSupport.refundItemSafely(stationLevel, station, maid, order.ioTag(), stack);
            }
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.compost.write_failed"),
                true
            );
            return StepResult.FAILED;
        }
        if (boneMealProduced > 0) {
            CraftingBridgeService.deliverWorkshopProduct(stationLevel, station, maid, new ItemStack(Items.BONE_MEAL, boneMealProduced));
        }
        maid.swing(InteractionHand.MAIN_HAND);
        stationLevel.playSound(null, composterPos, SoundEvents.COMPOSTER_FILL_SUCCESS, SoundSource.BLOCKS, 0.8f, 1.0f);
        if (boneMealProduced > 0) {
            stationLevel.playSound(null, composterPos, SoundEvents.COMPOSTER_EMPTY, SoundSource.BLOCKS, 0.8f, 1.1f);
        }
        stationLevel.sendParticles(
            ParticleTypes.HAPPY_VILLAGER,
            composterPos.getX() + 0.5, composterPos.getY() + 0.9, composterPos.getZ() + 0.5,
            8, 0.25, 0.2, 0.25, 0.02
        );
        HiddenJobSupport.notifyPhone(
            level, station, order,
            Component.translatable("message.biocomputer_maid_bridge.job.compost.done", consumed, boneMealProduced),
            false
        );
        return StepResult.DONE;
    }

    private static Component semicolonSep() {
        return Component.translatable("message.biocomputer_maid_bridge.job.semicolon_sep");
    }

    private static Component parseLedgerComponent(String json, net.minecraft.core.HolderLookup.Provider reg) {
        if (json == null || json.isBlank()) return Component.empty();
        try {
            Component parsed = Component.Serializer.fromJson(json, reg);
            if (parsed != null) return parsed;
        } catch (Exception ignored) {}
        return Component.literal(json);
    }

    // ==================== 内部工具方法 ====================

    /**
     * 统一解析工坊请求条目：优先完整读取补给单多条目（extraItemListTag.Items），为空时回退至单物品槽。
     */
    private static List<RequestedEntry> resolveRequestedEntries(ServerLevel level, StationTaskOrder order, int defaultCount) {
        List<RequestedEntry> out = new ArrayList<>();
        CompoundTag listTag = order.extraItemListTag();
        if (listTag != null && listTag.contains("Items", Tag.TAG_LIST)) {
            ListTag arr = listTag.getList("Items", Tag.TAG_COMPOUND);
            for (int i = 0; i < arr.size(); i++) {
                CompoundTag row = arr.getCompound(i);
                ItemStack st = ItemStack.parseOptional(level.registryAccess(), row.getCompound("Stack"));
                int cnt = row.getInt("Count");
                if (!st.isEmpty()) {
                    int resolvedCnt = cnt > 0 ? cnt : (defaultCount > 0 ? defaultCount : Math.max(1, st.getCount()));
                    out.add(new RequestedEntry(st.copyWithCount(1), resolvedCnt));
                }
            }
        }
        if (!out.isEmpty()) return out;

        ItemStack single = resolveTargetStack(level, order);
        if (!single.isEmpty()) {
            int cnt = order.extraCount() > 0 ? order.extraCount() : (defaultCount > 0 ? defaultCount : Math.max(1, single.getCount()));
            out.add(new RequestedEntry(single.copyWithCount(1), cnt));
        }
        return out;
    }

    private static boolean matchesAnyFilter(ItemStack st, List<RequestedEntry> filters) {
        if (filters.isEmpty()) return true;
        for (RequestedEntry req : filters) {
            if (ItemStack.isSameItem(st, req.sample())) return true;
        }
        return false;
    }

    private static ItemStack resolveTargetStack(ServerLevel level, StationTaskOrder order) {
        CompoundTag tag = order.extraStackTag();
        if (tag != null && !tag.isEmpty()) {
            ItemStack parsed = ItemStack.parseOptional(level.registryAccess(), tag);
            if (!parsed.isEmpty()) return parsed;
        }
        String arg = order.extraArg();
        if (arg != null && !arg.isBlank() && arg.contains(":")) {
            ResourceLocation rl = ResourceLocation.tryParse(arg.trim());
            if (rl != null && BuiltInRegistries.ITEM.containsKey(rl)) {
                return new ItemStack(BuiltInRegistries.ITEM.get(rl), Math.max(1, order.extraCount()));
            }
        }
        return ItemStack.EMPTY;
    }

    @Nullable
    private static BlockPos findNearestFunctionalOrNearby(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        BlockPos refPos,
        WorkspaceIndex.FunctionalBlockKind kind,
        java.util.function.Predicate<BlockState> fallbackMatcher,
        int radius
    ) {
        BlockPos fromWs = station.getWorkspaceIndex().findNearestFunctionalBlock(
            level, station.getWorkspaceBoxes(), station.getBlockPos(), refPos, kind
        );
        if (fromWs != null) return fromWs;

        BlockPos center = station.getBlockPos();
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -3; dy <= 4; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    if (!level.isLoaded(p)) continue;
                    if (fallbackMatcher.test(level.getBlockState(p))) {
                        double d = p.distSqr(refPos);
                        if (d < bestDist) {
                            bestDist = d;
                            best = p.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    @Nullable
    private static BlockPos findNearbyBlockEntity(ServerLevel level, BlockPos center, int radius, Class<? extends BlockEntity> beClass) {
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -3; dy <= 4; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    if (!level.isLoaded(p)) continue;
                    BlockEntity be = level.getBlockEntity(p);
                    if (beClass.isInstance(be)) {
                        double d = p.distSqr(center);
                        if (d < bestDist) {
                            bestDist = d;
                            best = p.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    @Nullable
    private static BlockPos findPermittedBrewingStand(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        BlockPos refPos,
        net.minecraft.server.level.ServerPlayer actor
    ) {
        List<BlockPos> fromWs = station.getWorkspaceIndex().getValidatedFunctionalBlocks(
            level, station.getWorkspaceBoxes(), station.getBlockPos(), WorkspaceIndex.FunctionalBlockKind.BREWING_STAND
        );
        BlockPos best = null;
        double bestDist = Double.MAX_VALUE;
        for (BlockPos p : fromWs) {
            if (!level.isLoaded(p) || !level.mayInteract(actor, p)) continue;
            if (!(level.getBlockEntity(p) instanceof BrewingStandBlockEntity)) continue;
            double d = p.distSqr(refPos);
            if (d < bestDist) {
                bestDist = d;
                best = p.immutable();
            }
        }
        if (best != null) return best;

        BlockPos center = station.getBlockPos();
        for (int dx = -12; dx <= 12; dx++) {
            for (int dy = -3; dy <= 4; dy++) {
                for (int dz = -12; dz <= 12; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    if (!level.isLoaded(p) || !level.mayInteract(actor, p)) continue;
                    if (level.getBlockEntity(p) instanceof BrewingStandBlockEntity) {
                        double d = p.distSqr(refPos);
                        if (d < bestDist) {
                            bestDist = d;
                            best = p.immutable();
                        }
                    }
                }
            }
        }
        return best;
    }

    private static List<BlockPos> pickPreferredFurnaces(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        ItemStack inputSample,
        net.minecraft.server.level.ServerPlayer actor
    ) {
        SingleRecipeInput single = new SingleRecipeInput(inputSample);
        boolean canBlast = level.getRecipeManager().getRecipeFor(RecipeType.BLASTING, single, level).isPresent();
        boolean canSmoke = level.getRecipeManager().getRecipeFor(RecipeType.SMOKING, single, level).isPresent();
        boolean canSmelt = level.getRecipeManager().getRecipeFor(RecipeType.SMELTING, single, level).isPresent();
        if (!canBlast && !canSmoke && !canSmelt) return List.of();

        List<BlockPos> blasts = collectFurnacesByKind(level, station, WorkspaceIndex.FunctionalBlockKind.BLAST_FURNACE, BlastFurnaceBlockEntity.class, actor);
        List<BlockPos> smokers = collectFurnacesByKind(level, station, WorkspaceIndex.FunctionalBlockKind.SMOKER, SmokerBlockEntity.class, actor);
        List<BlockPos> regulars = collectFurnacesByKind(level, station, WorkspaceIndex.FunctionalBlockKind.FURNACE, FurnaceBlockEntity.class, actor);

        Set<BlockPos> ordered = new LinkedHashSet<>();
        if (canBlast && !blasts.isEmpty()) ordered.addAll(blasts);
        if (canSmoke && !smokers.isEmpty()) ordered.addAll(smokers);
        if (ordered.isEmpty() && canSmelt) ordered.addAll(regulars);
        else if (canSmelt && ordered.size() < 4) ordered.addAll(regulars);
        return new ArrayList<>(ordered);
    }

    private static List<BlockPos> collectFurnacesByKind(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        WorkspaceIndex.FunctionalBlockKind kind,
        Class<? extends AbstractFurnaceBlockEntity> cls,
        net.minecraft.server.level.ServerPlayer actor
    ) {
        List<BlockPos> fromWs = station.getWorkspaceIndex().getValidatedFunctionalBlocks(
            level, station.getWorkspaceBoxes(), station.getBlockPos(), kind
        );
        if (!fromWs.isEmpty()) {
            List<BlockPos> permitted = new ArrayList<>();
            for (BlockPos p : fromWs) {
                if (level.isLoaded(p) && level.mayInteract(actor, p)) {
                    permitted.add(p);
                }
            }
            if (!permitted.isEmpty()) return permitted;
        }
        List<BlockPos> near = new ArrayList<>();
        BlockPos center = station.getBlockPos();
        for (int dx = -12; dx <= 12; dx++) {
            for (int dy = -3; dy <= 4; dy++) {
                for (int dz = -12; dz <= 12; dz++) {
                    BlockPos p = center.offset(dx, dy, dz);
                    if (!level.isLoaded(p) || !level.mayInteract(actor, p)) continue;
                    BlockEntity be = level.getBlockEntity(p);
                    if (cls.isInstance(be)) near.add(p.immutable());
                }
            }
        }
        near.sort(Comparator.comparingDouble(p -> p.distSqr(center)));
        return near;
    }

    private static ItemStack findAnySmeltableInStorage(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, String ioTag) {
        Map<Item, Integer> counts = CraftingBridgeService.snapshotAvailableCounts(level, station, maid, ioTag);
        for (Item item : counts.keySet()) {
            ItemStack probe = new ItemStack(item);
            SingleRecipeInput input = new SingleRecipeInput(probe);
            if (level.getRecipeManager().getRecipeFor(RecipeType.BLASTING, input, level).isPresent()
                || level.getRecipeManager().getRecipeFor(RecipeType.SMOKING, input, level).isPresent()
                || level.getRecipeManager().getRecipeFor(RecipeType.SMELTING, input, level).isPresent()) {
                return probe;
            }
        }
        return ItemStack.EMPTY;
    }

    private static int countAvailableExactItem(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, String ioTag, Item item) {
        return CraftingBridgeService.snapshotAvailableCounts(level, station, maid, ioTag).getOrDefault(item, 0);
    }

    private static int loadSingleFurnace(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        AbstractFurnaceBlockEntity furnace,
        Item inputItem,
        int desiredCount,
        int remainingBudget
    ) {
        // 严格只向输入槽为空的炉子投料，不抢占已有原料的炉子
        ItemStack existingIn = furnace.getItem(0);
        if (!existingIn.isEmpty()) return 0;
        int space = inputItem.getDefaultMaxStackSize();
        int toPull = Math.min(Math.min(desiredCount, remainingBudget), space);
        if (toPull <= 0) return 0;

        ItemStack pulled = CraftingBridgeService.extractItemFromAllSources(level, station, maid, ioTag, inputItem, toPull);
        if (pulled.isEmpty()) return 0;

        if (pulled.getCount() > toPull) {
            ItemStack overflow = pulled.split(pulled.getCount() - toPull);
            HiddenJobSupport.refundItemSafely(level, station, maid, ioTag, overflow);
        }
        furnace.setItem(0, pulled.copy());
        refillFurnaceFuel(level, station, maid, ioTag, furnace, pulled.getCount());
        furnace.setChanged();
        return pulled.getCount();
    }

    private static void refillFurnaceFuel(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        AbstractFurnaceBlockEntity furnace,
        int itemCount
    ) {
        ItemStack curFuel = furnace.getItem(1);
        if (!curFuel.isEmpty() && curFuel.getCount() >= 4) return;
        int wantCoal = Math.max(1, (itemCount + 7) / 8);

        List<Item> preferredFuels = List.of(Items.COAL, Items.CHARCOAL, Items.BLAZE_ROD, Items.COAL_BLOCK, Items.DRIED_KELP_BLOCK);
        for (Item fuelItem : preferredFuels) {
            if (!curFuel.isEmpty() && (!CraftingBridgeService.isPlainIngredientStack(curFuel) || curFuel.getItem() != fuelItem)) continue;
            ItemStack pulled = CraftingBridgeService.extractItemFromAllSources(level, station, maid, ioTag, fuelItem, wantCoal);
            if (!pulled.isEmpty()) {
                if (curFuel.isEmpty()) furnace.setItem(1, pulled);
                else if (ItemStack.isSameItemSameComponents(curFuel, pulled)) {
                    curFuel.grow(pulled.getCount());
                    furnace.setItem(1, curFuel);
                } else {
                    HiddenJobSupport.refundItemSafely(level, station, maid, ioTag, pulled);
                    continue;
                }
                furnace.setChanged();
                return;
            }
        }

        ItemStack anyFuel = WirelessIORouter.pullFromStationWithdrawStorage(
            level, station, ioTag,
            st -> AbstractFurnaceBlockEntity.isFuel(st)
                && CraftingBridgeService.isPlainIngredientStack(st)
                && !st.isDamageableItem()
                && !st.hasCraftingRemainingItem()
                && (curFuel.isEmpty() || ItemStack.isSameItemSameComponents(curFuel, st)),
            wantCoal, null, true
        );
        if (!anyFuel.isEmpty()) {
            if (curFuel.isEmpty()) furnace.setItem(1, anyFuel);
            else if (ItemStack.isSameItemSameComponents(curFuel, anyFuel)) {
                curFuel.grow(anyFuel.getCount());
                furnace.setItem(1, curFuel);
            } else {
                HiddenJobSupport.refundItemSafely(level, station, maid, ioTag, anyFuel);
                return;
            }
            furnace.setChanged();
        }
    }

    @Nullable
    private static List<Item> planBrewingChain(PotionBrewing brewing, ItemStack targetPotion) {
        ItemStack water = PotionContents.createItemStack(Items.POTION, Potions.WATER);
        if (matchesPotionTarget(water, targetPotion)) return List.of();

        record Node(ItemStack bottle, List<Item> steps) {}
        Deque<Node> q = new ArrayDeque<>();
        Set<String> visited = new HashSet<>();
        q.add(new Node(water, List.of()));
        visited.add(potionKey(water));

        while (!q.isEmpty()) {
            Node cur = q.poll();
            if (cur.steps().size() >= 4) continue;
            for (Item reagent : COMMON_BREW_REAGENTS) {
                ItemStack reagentStack = new ItemStack(reagent);
                if (!brewing.hasMix(cur.bottle(), reagentStack)) continue;
                ItemStack nextBottle = brewing.mix(reagentStack, cur.bottle());
                if (nextBottle.isEmpty()) continue;
                String key = potionKey(nextBottle);
                if (!visited.add(key)) continue;

                List<Item> nextSteps = new ArrayList<>(cur.steps());
                nextSteps.add(reagent);
                if (matchesPotionTarget(nextBottle, targetPotion)) {
                    return nextSteps;
                }
                q.add(new Node(nextBottle, nextSteps));
            }
        }
        return null;
    }

    private static boolean matchesPotionTarget(ItemStack candidate, ItemStack target) {
        if (candidate.getItem() != target.getItem()) return false;
        PotionContents c1 = candidate.get(DataComponents.POTION_CONTENTS);
        PotionContents c2 = target.get(DataComponents.POTION_CONTENTS);
        if (c1 == null && c2 == null) return true;
        if (c1 == null || c2 == null) return false;
        return c1.potion().equals(c2.potion());
    }

    private static String potionKey(ItemStack st) {
        PotionContents pc = st.get(DataComponents.POTION_CONTENTS);
        String pName = (pc != null && pc.potion().isPresent()) ? pc.potion().get().getRegisteredName() : "none";
        return BuiltInRegistries.ITEM.getKey(st.getItem()) + "#" + pName;
    }

    private static boolean isWaterBottle(ItemStack st) {
        if (!st.is(Items.POTION)) return false;
        PotionContents pc = st.get(DataComponents.POTION_CONTENTS);
        return pc != null && pc.is(Potions.WATER);
    }

    private static ItemStack pullWaterBottle(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, String ioTag) {
        IItemHandler bp = maid.getAvailableBackpackInv();
        int slots = Math.min(36, bp.getSlots());
        for (int i = 0; i < slots; i++) {
            if (station.isSlotProtected(i)) continue;
            if (isWaterBottle(bp.getStackInSlot(i))) {
                return bp.extractItem(i, 1, false);
            }
        }
        return WirelessIORouter.pullFromStationWithdrawStorage(level, station, ioTag, FunctionalStationJobs::isWaterBottle, 1, null, true);
    }

    private static boolean hasRemovableNonCurseEnchant(ItemStack st) {
        ItemEnchantments ench = EnchantmentHelper.getEnchantmentsForCrafting(st);
        if (ench.isEmpty()) return false;
        for (Object2IntMap.Entry<Holder<Enchantment>> e : ench.entrySet()) {
            if (!e.getKey().is(EnchantmentTags.CURSE)) return true;
        }
        return false;
    }

    private static int stripNonCurseEnchantments(ItemStack st) {
        ItemEnchantments current = EnchantmentHelper.getEnchantmentsForCrafting(st);
        ItemEnchantments.Mutable kept = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
        int minCostSum = 0;
        for (Object2IntMap.Entry<Holder<Enchantment>> e : current.entrySet()) {
            if (e.getKey().is(EnchantmentTags.CURSE)) {
                kept.set(e.getKey(), e.getIntValue());
            } else {
                minCostSum += e.getKey().value().getMinCost(e.getIntValue());
            }
        }
        EnchantmentHelper.setEnchantments(st, kept.toImmutable());
        st.remove(DataComponents.REPAIR_COST);
        return minCostSum > 0 ? Math.max(1, (minCostSum + 1) / 2) : 0;
    }

    private static ItemStack pullMatchingRepairMaterial(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        ItemStack gear
    ) {
        IItemHandler bp = maid.getAvailableBackpackInv();
        int slots = Math.min(36, bp.getSlots());
        for (int i = 0; i < slots; i++) {
            if (station.isSlotProtected(i)) continue;
            ItemStack st = bp.getStackInSlot(i);
            if (!st.isEmpty() && gear.getItem().isValidRepairItem(gear, st)) {
                return bp.extractItem(i, 1, false);
            }
        }
        return WirelessIORouter.pullFromStationWithdrawStorage(
            level, station, ioTag,
            st -> !st.isEmpty() && gear.getItem().isValidRepairItem(gear, st),
            1, null, true
        );
    }

    private static List<IItemHandler> collectStationEditableHandlers(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag
    ) {
        List<IItemHandler> list = new ArrayList<>();
        list.add(maid.getAvailableBackpackInv());
        Set<BlockPos> seen = new HashSet<>();
        for (WirelessIORouter.MatchedIO io : WirelessIORouter.resolveWirelessIOs(station, false, ioTag)) {
            BlockPos pos = io.chestPos();
            if (pos == null || !seen.add(pos.immutable())) continue;
            BlockPos half = WirelessIORouter.getConnectedChestHalf(level, pos);
            if (half != null) seen.add(half);
            IItemHandler h = WirelessIORouter.getBlockItemHandler(level, pos);
            if (h != null) list.add(h);
        }
        if (ioTag == null || ioTag.isBlank()) {
            for (BlockPos pos : WirelessIORouter.resolveFreeWorkspaceStorageContainers(level, station)) {
                if (!seen.add(pos.immutable())) continue;
                IItemHandler h = WirelessIORouter.getBlockItemHandler(level, pos);
                if (h != null) list.add(h);
            }
        }
        return list;
    }
}
