package com.lingsan1225.maiddispatch.maid.jobs;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.data.MaidTerminalData;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem.ContractSpec;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem.PortBinding;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem.PortItemEntry;
import com.lingsan1225.maiddispatch.maid.MaidBridgeExtension;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.phone.StationMessages;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.BlockPos;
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
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemHandlerHelper;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 专属「工厂制造（FACTORY_PRODUCE）」长时守线执行器：
 * 1. 完整支持许愿终端「补给单」多产物与指定数量，按休息站「工厂」槽中的工厂标记卡自动匹配产线；
 * 2. 按各输入口（A/B/C...）配比精准投料：
 *    - 普通原料按所需批数分批投料（输入箱满自动暂缓续投，不塞爆、不丢料）；
 *    - 标为「可复用」的模具/催化剂/耐久工具只保底确保输入口已有 1 份，绝不随批数成倍消耗！
 * 3. 持续轮巡各输出口（X/Y/Z...）收走主产物及副产物并直接归入仓库，直到凑齐预定目标数量；
 * 4. 长时无进展看门狗：连续 5 分钟（6000 tick）既无投料又无任何产出才判产线卡死超时，
 *    只要产线持续有出货或投料进展即刻重置计时，绝不会在慢速产线中途误报超时归位！
 */
public final class FactoryProduceJob {
    public enum StepResult {
        CONTINUE,
        DONE,
        FAILED
    }

    /** 连续无任何投料或产出进展的超时上限：6000 ticks = 5 分钟 */
    private static final int NO_PROGRESS_TIMEOUT_TICKS = 6000;

    private static final class PendingFeedItem {
        final String portCode;
        final BlockPos portPos;
        final ItemStack template;
        final boolean reusable;
        int remainingToFeed;

        PendingFeedItem(String portCode, BlockPos portPos, ItemStack template, boolean reusable, int remainingToFeed) {
            this.portCode = portCode;
            this.portPos = portPos;
            this.template = template;
            this.reusable = reusable;
            this.remainingToFeed = remainingToFeed;
        }
    }

    private static final class ByproductEntry {
        final ItemStack sample;
        @Nullable
        final String legacyName;
        int count;

        ByproductEntry(ItemStack sample, @Nullable String legacyName, int count) {
            this.sample = sample;
            this.legacyName = legacyName;
            this.count = count;
        }

        Component displayName() {
            if (!sample.isEmpty()) return sample.getHoverName();
            return Component.literal(legacyName == null ? "" : legacyName);
        }
    }

    private static final class ActiveLineOrder {
        final ItemStack targetOutput;
        final int targetCount;
        final ContractSpec spec;
        final int batches;
        final List<PendingFeedItem> feedQueue = new ArrayList<>();
        int collectedTarget = 0;
        final Map<String, ByproductEntry> collectedByproducts = new LinkedHashMap<>();
        int outputPollCursor = 0;

        ActiveLineOrder(ItemStack targetOutput, int targetCount, ContractSpec spec, int batches) {
            this.targetOutput = targetOutput;
            this.targetCount = targetCount;
            this.spec = spec;
            this.batches = batches;
        }
    }

    private boolean initialized = false;
    private int cooldownTicks = 0;
    private int pollTickCounter = 0;
    private int noProgressTicks = 0;
    private final List<ActiveLineOrder> lineOrders = new ArrayList<>();
    private int currentLineIdx = 0;
    private final List<Component> doneSummaries = new ArrayList<>();
    private final List<Component> skippedSummaries = new ArrayList<>();

    public void reset() {
        initialized = false;
        cooldownTicks = 0;
        pollTickCounter = 0;
        noProgressTicks = 0;
        lineOrders.clear();
        currentLineIdx = 0;
        doneSummaries.clear();
        skippedSummaries.clear();
    }

    public StepResult tick(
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

        if (!initialized) {
            initialized = true;
            boolean restored = tryRestoreFactoryLedger(stationLevel, data, orderToken);
            if (!restored) {
                if (!initializeLineOrders(level, stationLevel, station, maid, order)) {
                    return StepResult.FAILED;
                }
                persistFactoryLedger(stationLevel, maid, data, orderToken);
            } else if (cooldownTicks > 0) {
                cooldownTicks--;
                return StepResult.CONTINUE;
            }
        }

        if (currentLineIdx >= lineOrders.size()) {
            reportAllDone(level, station, order, false);
            return StepResult.DONE;
        }

        ActiveLineOrder cur = lineOrders.get(currentLineIdx);

        // 1. 先检查输出口（若输出口已有积压成品，优先收货腾空间并累计进度）
        pollTickCounter++;
        boolean shouldPollOutputs = (pollTickCounter % 10 == 0) || !hasPendingFeed(cur);
        if (shouldPollOutputs && !cur.spec.outputPorts().isEmpty()) {
            StepResult collectStep = tryPollOneOutputPort(level, stationLevel, station, maid, data, orderToken, cur, nav);
            if (collectStep == StepResult.CONTINUE) {
                return StepResult.CONTINUE;
            }
            if (cur.collectedTarget >= cur.targetCount) {
                finishCurrentLine(cur);
                currentLineIdx++;
                noProgressTicks = 0;
                if (currentLineIdx >= lineOrders.size()) {
                    persistFactoryLedger(stationLevel, maid, data, orderToken);
                    reportAllDone(level, station, order, false);
                    return StepResult.DONE;
                }
                cooldownTicks = 4;
                persistFactoryLedger(stationLevel, maid, data, orderToken);
                return StepResult.CONTINUE;
            }
        }

        // 2. 向各输入口（A/B/C...）按配比投料（可复用件仅保底 1 份，普通原料按容器空间分批续投）
        boolean feedStateDirty = false;
        for (PendingFeedItem feed : cur.feedQueue) {
            if (feed.remainingToFeed <= 0) continue;
            if (!stationLevel.isLoaded(feed.portPos)) continue;
            IItemHandler inHandler = WirelessIORouter.getBlockItemHandler(stationLevel, feed.portPos);
            if (inHandler == null) continue;

            // 可复用物品（模具/催化剂/耐久工具）：若目标容器里已经有至少 1 份同类物品，则无需重复投料！
            if (feed.reusable) {
                int alreadyInPort = countMatchingInHandler(inHandler, feed.template);
                if (alreadyInPort >= feed.remainingToFeed) {
                    feed.remainingToFeed = 0;
                    feedStateDirty = true;
                    continue;
                }
                if (alreadyInPort > 0) {
                    feed.remainingToFeed -= alreadyInPort;
                    feedStateDirty = true;
                }
            }

            // 试算容器当前能否容纳至少 1 个，避免箱子暂满时死卡
            int tryAmount = Math.min(feed.remainingToFeed, feed.template.getMaxStackSize());
            ItemStack simRem = ItemHandlerHelper.insertItemStacked(inHandler, feed.template.copyWithCount(tryAmount), true);
            int canAccept = tryAmount - simRem.getCount();
            if (canAccept <= 0) {
                continue;
            }

            if (level == stationLevel && !nav.walkTo(feed.portPos, 3.8)) {
                if (feedStateDirty) {
                    persistFactoryLedger(stationLevel, maid, data, orderToken);
                }
                return StepResult.CONTINUE;
            }

            ItemStack pulled = CraftingBridgeService.extractMatchingStackFromAllSources(
                stationLevel, station, maid, order.ioTag(), feed.template, canAccept
            );
            if (pulled.isEmpty()) {
                // 仓库中该原料已经不够，标记跳过不再死等
                skippedSummaries.add(Component.translatable(
                    "message.biocomputer_maid_bridge.job.factory.feed_missing",
                    feed.portCode, feed.template.getHoverName(), feed.remainingToFeed
                ));
                feed.remainingToFeed = 0;
                feedStateDirty = true;
                continue;
            }

            ItemStack leftover = ItemHandlerHelper.insertItemStacked(inHandler, pulled, false);
            int actuallyFed = pulled.getCount() - leftover.getCount();
            if (!leftover.isEmpty()) {
                CraftingBridgeService.deliverWorkshopProduct(stationLevel, station, maid, leftover);
            }
            if (actuallyFed > 0) {
                feed.remainingToFeed = Math.max(0, feed.remainingToFeed - actuallyFed);
                noProgressTicks = 0; // 有投料进展，刷新看门狗！
                cooldownTicks = 4;
                persistFactoryLedger(stationLevel, maid, data, orderToken);
                maid.swing(InteractionHand.MAIN_HAND);
                stationLevel.playSound(null, feed.portPos, SoundEvents.ITEM_FRAME_ADD_ITEM, SoundSource.BLOCKS, 0.7f, 1.1f);
                return StepResult.CONTINUE;
            }
        }
        if (feedStateDirty) {
            persistFactoryLedger(stationLevel, maid, data, orderToken);
        }

        // 3. 看门狗递增（连续 5 分钟完全无投料且无任何收货才判超时）
        noProgressTicks++;
        if (noProgressTicks >= NO_PROGRESS_TIMEOUT_TICKS) {
            skippedSummaries.add(Component.translatable(
                "message.biocomputer_maid_bridge.job.factory.output_timeout",
                cur.targetOutput.getHoverName(), cur.collectedTarget, cur.targetCount
            ));
            currentLineIdx++;
            noProgressTicks = 0;
            persistFactoryLedger(stationLevel, maid, data, orderToken);
            if (currentLineIdx >= lineOrders.size()) {
                reportAllDone(level, station, order, true);
                return doneSummaries.isEmpty() && cur.collectedTarget <= 0 ? StepResult.FAILED : StepResult.DONE;
            }
        }
        return StepResult.CONTINUE;
    }

    /**
     * 轮流巡检一个输出口，返回 CONTINUE 表示正在走向该输出口或刚刚收了货，返回 DONE 表示本轮巡检完毕无需停顿。
     */
    private StepResult tryPollOneOutputPort(
        ServerLevel level,
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        @Nullable MaidTerminalData data,
        String orderToken,
        ActiveLineOrder cur,
        LumberjackJob.Navigator nav
    ) {
        List<PortBinding> outputs = cur.spec.outputPorts();
        if (outputs.isEmpty()) return StepResult.DONE;

        int n = outputs.size();
        boolean cursorDirty = false;
        for (int step = 0; step < n; step++) {
            int idx = (cur.outputPollCursor + step) % n;
            PortBinding port = outputs.get(idx);
            if (!stationLevel.isLoaded(port.pos())) continue;
            IItemHandler outHandler = WirelessIORouter.getBlockItemHandler(stationLevel, port.pos());
            if (outHandler == null) continue;

            if (!hasAnyExpectedOutput(outHandler, port, cur.targetOutput)) {
                continue;
            }

            if (level == stationLevel && !nav.walkTo(port.pos(), 3.8)) {
                if (cursorDirty) {
                    persistFactoryLedger(stationLevel, maid, data, orderToken);
                }
                return StepResult.CONTINUE;
            }

            boolean collectedAny = false;
            int needTarget = Math.max(0, cur.targetCount - cur.collectedTarget);

            for (int slot = 0; slot < outHandler.getSlots(); slot++) {
                ItemStack st = outHandler.getStackInSlot(slot);
                if (st.isEmpty()) continue;

                boolean isPrimaryTarget = ItemStack.isSameItem(st, cur.targetOutput);
                boolean isDeclaredProduct = isPrimaryTarget || isDeclaredInPort(st, port);
                if (!isDeclaredProduct) continue;

                int takeAmt = isPrimaryTarget
                    ? Math.min(st.getCount(), Math.max(1, needTarget))
                    : st.getCount();
                if (isPrimaryTarget && needTarget <= 0) continue;

                ItemStack extracted = outHandler.extractItem(slot, takeAmt, false);
                if (extracted.isEmpty()) continue;

                collectedAny = true;
                if (isPrimaryTarget) {
                    cur.collectedTarget += extracted.getCount();
                    needTarget = Math.max(0, cur.targetCount - cur.collectedTarget);
                } else {
                    String bpKey = byproductKey(extracted);
                    int gained = extracted.getCount();
                    ItemStack bpSample = extracted.copyWithCount(1);
                    cur.collectedByproducts.compute(bpKey, (k, existing) -> {
                        if (existing == null) return new ByproductEntry(bpSample, null, gained);
                        existing.count += gained;
                        return existing;
                    });
                }
                CraftingBridgeService.deliverWorkshopProduct(stationLevel, station, maid, extracted);
            }

            int nextCursor = (idx + 1) % n;
            if (cur.outputPollCursor != nextCursor) {
                cur.outputPollCursor = nextCursor;
                cursorDirty = true;
            }
            if (collectedAny) {
                noProgressTicks = 0; // 收到成品，立即刷新看门狗！
                cooldownTicks = 4;
                persistFactoryLedger(stationLevel, maid, data, orderToken);
                maid.swing(InteractionHand.MAIN_HAND);
                stationLevel.playSound(null, port.pos(), SoundEvents.ITEM_PICKUP, SoundSource.BLOCKS, 0.7f, 1.15f);
                return StepResult.CONTINUE;
            }
        }
        if (cursorDirty) {
            persistFactoryLedger(stationLevel, maid, data, orderToken);
        }
        return StepResult.DONE;
    }

    private void persistFactoryLedger(
        ServerLevel stationLevel,
        EntityMaid maid,
        @Nullable MaidTerminalData data,
        String orderToken
    ) {
        if (data == null || orderToken == null || orderToken.isEmpty()) return;
        CompoundTag root = new CompoundTag();
        var reg = stationLevel.registryAccess();

        root.putInt("CurrentLineIdx", currentLineIdx);
        root.putInt("PollTickCounter", pollTickCounter);
        root.putInt("NoProgressTicks", noProgressTicks);
        root.putInt("CooldownTicks", cooldownTicks);

        ListTag doneTag = new ListTag();
        for (Component c : doneSummaries) {
            if (c != null) {
                doneTag.add(StringTag.valueOf(Component.Serializer.toJson(c, reg)));
            }
        }
        root.put("DoneSummaryJsons", doneTag);

        ListTag skippedTag = new ListTag();
        for (Component c : skippedSummaries) {
            if (c != null) {
                skippedTag.add(StringTag.valueOf(Component.Serializer.toJson(c, reg)));
            }
        }
        root.put("SkippedSummaryJsons", skippedTag);

        ListTag linesTag = new ListTag();
        for (ActiveLineOrder line : lineOrders) {
            CompoundTag row = new CompoundTag();
            row.put("TargetOutput", line.targetOutput.copyWithCount(1).saveOptional(reg));
            row.putInt("TargetCount", line.targetCount);
            row.putInt("Batches", line.batches);
            row.putInt("CollectedTarget", line.collectedTarget);

            ListTag byproductsTag = new ListTag();
            for (ByproductEntry bp : line.collectedByproducts.values()) {
                if (bp == null || bp.count <= 0) continue;
                CompoundTag bpRow = new CompoundTag();
                if (!bp.sample.isEmpty()) {
                    bpRow.put("Stack", bp.sample.copyWithCount(1).saveOptional(reg));
                } else if (bp.legacyName != null) {
                    bpRow.putString("LegacyName", bp.legacyName);
                }
                bpRow.putInt("Count", bp.count);
                byproductsTag.add(bpRow);
            }
            row.put("CollectedByproductStacks", byproductsTag);

            row.putInt("OutputPollCursor", line.outputPollCursor);
            row.put("Spec", FactoryContractCardItem.toRootTag(line.spec, reg));

            ListTag feedsTag = new ListTag();
            for (PendingFeedItem feed : line.feedQueue) {
                CompoundTag fTag = new CompoundTag();
                fTag.putString("PortCode", feed.portCode == null ? "" : feed.portCode);
                fTag.putLong("PortPos", feed.portPos.asLong());
                fTag.put("Template", feed.template.copyWithCount(1).saveOptional(reg));
                fTag.putBoolean("Reusable", feed.reusable);
                fTag.putInt("Remaining", Math.max(0, feed.remainingToFeed));
                feedsTag.add(fTag);
            }
            row.put("Feeds", feedsTag);

            linesTag.add(row);
        }
        root.put("Lines", linesTag);

        data.saveFactoryLedger(orderToken, root);
        if (MaidBridgeExtension.TERMINAL_DATA_KEY != null) {
            maid.setAndSyncData(MaidBridgeExtension.TERMINAL_DATA_KEY, data);
        }
    }

    private boolean tryRestoreFactoryLedger(
        ServerLevel stationLevel,
        @Nullable MaidTerminalData data,
        String orderToken
    ) {
        if (data == null || orderToken == null || orderToken.isEmpty()) return false;
        if (!data.hasFactoryLedger() || !orderToken.equals(data.getFactoryLedgerToken())) return false;

        CompoundTag root = data.getFactoryLedgerTag();
        if (!root.contains("Lines", Tag.TAG_LIST)) return false;
        if (root.get("Lines") instanceof ListTag rawLines
            && !rawLines.isEmpty()
            && rawLines.getElementType() != Tag.TAG_COMPOUND) {
            return false;
        }

        var reg = stationLevel.registryAccess();
        ListTag linesTag = root.getList("Lines", Tag.TAG_COMPOUND);
        List<ActiveLineOrder> restoredLines = new ArrayList<>(linesTag.size());

        for (int i = 0; i < linesTag.size(); i++) {
            CompoundTag row = linesTag.getCompound(i);
            if (!row.contains("TargetOutput", Tag.TAG_COMPOUND) || !row.contains("Spec", Tag.TAG_COMPOUND)) {
                return false;
            }
            ItemStack targetOutput = ItemStack.parseOptional(reg, row.getCompound("TargetOutput"));
            if (targetOutput.isEmpty()) {
                return false;
            }
            int targetCount = row.getInt("TargetCount");
            if (targetCount <= 0) {
                return false;
            }
            int batches = Math.max(1, row.getInt("Batches"));
            ContractSpec spec = FactoryContractCardItem.readSpecFromRoot(row.getCompound("Spec"), reg);
            if (!spec.hasMultiPortContract()) {
                return false;
            }

            if (!row.contains("Feeds", Tag.TAG_LIST)) {
                return false;
            }
            if (row.get("Feeds") instanceof ListTag rawFeeds
                && !rawFeeds.isEmpty()
                && rawFeeds.getElementType() != Tag.TAG_COMPOUND) {
                return false;
            }

            ActiveLineOrder line = new ActiveLineOrder(targetOutput.copyWithCount(1), targetCount, spec, batches);
            line.collectedTarget = Math.max(0, row.getInt("CollectedTarget"));

            if (row.contains("CollectedByproductStacks", Tag.TAG_LIST)) {
                ListTag bpList = row.getList("CollectedByproductStacks", Tag.TAG_COMPOUND);
                for (int b = 0; b < bpList.size(); b++) {
                    CompoundTag bpRow = bpList.getCompound(b);
                    int cnt = bpRow.getInt("Count");
                    if (cnt <= 0) continue;
                    ItemStack sample = bpRow.contains("Stack", Tag.TAG_COMPOUND)
                        ? ItemStack.parseOptional(reg, bpRow.getCompound("Stack"))
                        : ItemStack.EMPTY;
                    if (!sample.isEmpty()) {
                        line.collectedByproducts.put(byproductKey(sample), new ByproductEntry(sample.copyWithCount(1), null, cnt));
                    } else {
                        String legacy = bpRow.getString("LegacyName");
                        if (!legacy.isEmpty()) {
                            line.collectedByproducts.put("legacy:" + legacy, new ByproductEntry(ItemStack.EMPTY, legacy, cnt));
                        }
                    }
                }
            } else if (row.contains("CollectedByproducts", Tag.TAG_COMPOUND)) {
                CompoundTag byproductsTag = row.getCompound("CollectedByproducts");
                for (String key : byproductsTag.getAllKeys()) {
                    int cnt = byproductsTag.getInt(key);
                    if (cnt > 0) {
                        line.collectedByproducts.put("legacy:" + key, new ByproductEntry(ItemStack.EMPTY, key, cnt));
                    }
                }
            }

            int outputPortCount = spec.outputPorts().size();
            int rawCursor = Math.max(0, row.getInt("OutputPollCursor"));
            line.outputPollCursor = outputPortCount > 0 ? (rawCursor % outputPortCount) : 0;

            ListTag feedsTag = row.getList("Feeds", Tag.TAG_COMPOUND);
            for (int f = 0; f < feedsTag.size(); f++) {
                CompoundTag fTag = feedsTag.getCompound(f);
                if (!fTag.contains("PortPos", Tag.TAG_LONG) || !fTag.contains("Template", Tag.TAG_COMPOUND)) {
                    return false;
                }
                ItemStack template = ItemStack.parseOptional(reg, fTag.getCompound("Template"));
                if (template.isEmpty()) {
                    return false;
                }
                String portCode = fTag.getString("PortCode");
                BlockPos portPos = BlockPos.of(fTag.getLong("PortPos")).immutable();
                boolean reusable = fTag.getBoolean("Reusable");
                int remaining = Math.max(0, fTag.getInt("Remaining"));
                line.feedQueue.add(new PendingFeedItem(portCode, portPos, template.copyWithCount(1), reusable, remaining));
            }
            restoredLines.add(line);
        }

        List<Component> restoredDone = new ArrayList<>();
        if (root.contains("DoneSummaryJsons", Tag.TAG_LIST)) {
            ListTag doneTag = root.getList("DoneSummaryJsons", Tag.TAG_STRING);
            for (int i = 0; i < doneTag.size(); i++) {
                restoredDone.add(parseLedgerComponent(doneTag.getString(i), reg));
            }
        } else if (root.contains("DoneSummaries", Tag.TAG_LIST)) {
            ListTag doneTag = root.getList("DoneSummaries", Tag.TAG_STRING);
            for (int i = 0; i < doneTag.size(); i++) {
                restoredDone.add(Component.literal(doneTag.getString(i)));
            }
        }

        List<Component> restoredSkipped = new ArrayList<>();
        if (root.contains("SkippedSummaryJsons", Tag.TAG_LIST)) {
            ListTag skippedTag = root.getList("SkippedSummaryJsons", Tag.TAG_STRING);
            for (int i = 0; i < skippedTag.size(); i++) {
                restoredSkipped.add(parseLedgerComponent(skippedTag.getString(i), reg));
            }
        } else if (root.contains("SkippedSummaries", Tag.TAG_LIST)) {
            ListTag skippedTag = root.getList("SkippedSummaries", Tag.TAG_STRING);
            for (int i = 0; i < skippedTag.size(); i++) {
                restoredSkipped.add(Component.literal(skippedTag.getString(i)));
            }
        }

        lineOrders.clear();
        lineOrders.addAll(restoredLines);
        doneSummaries.clear();
        doneSummaries.addAll(restoredDone);
        skippedSummaries.clear();
        skippedSummaries.addAll(restoredSkipped);

        currentLineIdx = Math.max(0, Math.min(lineOrders.size(), root.getInt("CurrentLineIdx")));
        pollTickCounter = Math.max(0, root.getInt("PollTickCounter"));
        noProgressTicks = Math.max(0, root.getInt("NoProgressTicks"));
        cooldownTicks = Math.max(0, root.getInt("CooldownTicks"));
        return true;
    }

    private boolean initializeLineOrders(
        ServerLevel level,
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        StationTaskOrder order
    ) {
        List<ItemStack> requestedStacks = new ArrayList<>();
        List<Integer> requestedCounts = new ArrayList<>();

        CompoundTag listTag = order.extraItemListTag();
        if (listTag != null && listTag.contains("Items", Tag.TAG_LIST)) {
            ListTag arr = listTag.getList("Items", Tag.TAG_COMPOUND);
            for (int i = 0; i < arr.size(); i++) {
                CompoundTag row = arr.getCompound(i);
                ItemStack st = ItemStack.parseOptional(stationLevel.registryAccess(), row.getCompound("Stack"));
                int cnt = Math.max(1, row.getInt("Count"));
                if (!st.isEmpty()) {
                    requestedStacks.add(st.copyWithCount(1));
                    requestedCounts.add(cnt);
                }
            }
        }
        if (requestedStacks.isEmpty()) {
            CompoundTag singleTag = order.extraStackTag();
            if (singleTag != null && !singleTag.isEmpty()) {
                ItemStack st = ItemStack.parseOptional(stationLevel.registryAccess(), singleTag);
                if (!st.isEmpty()) {
                    requestedStacks.add(st.copyWithCount(1));
                    requestedCounts.add(Math.max(1, order.extraCount() > 0 ? order.extraCount() : st.getCount()));
                }
            }
        }

        if (requestedStacks.isEmpty()) {
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable("message.biocomputer_maid_bridge.job.factory.need_item"),
                true
            );
            return false;
        }

        // 收集休息站全部已配置工厂标记卡
        List<ContractSpec> cards = collectStationCards(stationLevel, station);
        List<ItemStack> reservedTemplates = new ArrayList<>();
        List<Integer> reservedCounts = new ArrayList<>();

        for (int i = 0; i < requestedStacks.size(); i++) {
            ItemStack wanted = requestedStacks.get(i);
            int targetCount = requestedCounts.get(i);
            ContractSpec matched = findMatchingCard(cards, wanted);
            if (matched == null) {
                // 若未匹配到标记卡，尝试兜底派发 Create 6.0 工厂库存网订单
                CraftingBridgeService.CraftResult a1 = CraftingBridgeService.tryFactoryTracks(
                    stationLevel, station, maid, wanted, targetCount, order.ioTag()
                );
                if (a1.producedNow() || a1.orderedAsync()) {
                    doneSummaries.add(a1.detail());
                } else {
                    skippedSummaries.add(Component.translatable(
                        "message.biocomputer_maid_bridge.job.factory.no_card", wanted.getHoverName()
                    ));
                }
                continue;
            }

            int perBatch = Math.max(1, matched.outputPerBatchFor(wanted));
            int batches = Math.max(1, (targetCount + perBatch - 1) / perBatch);

            // 按完整组件语义预检消耗性原料库存（可复用件检查目标箱+仓库合计 ≥ count 即可）
            List<Component> missingNotes = new ArrayList<>();
            List<ItemStack> neededTemplates = new ArrayList<>();
            List<Integer> neededQtys = new ArrayList<>();
            for (PortBinding inPort : matched.inputPorts()) {
                for (PortItemEntry e : inPort.items()) {
                    if (!e.hasItem()) continue;
                    ItemStack tmpl = e.stack();
                    if (e.reusable()) {
                        int inPortHave = 0;
                        if (stationLevel.isLoaded(inPort.pos())) {
                            IItemHandler h = WirelessIORouter.getBlockItemHandler(stationLevel, inPort.pos());
                            if (h != null) inPortHave = countMatchingInHandler(h, tmpl);
                        }
                        int needMore = Math.max(0, e.count() - inPortHave);
                        int avail = getAvailableUnreserved(stationLevel, station, maid, order.ioTag(), tmpl, reservedTemplates, reservedCounts);
                        if (needMore > avail) {
                            missingNotes.add(Component.translatable(
                                "message.biocomputer_maid_bridge.job.factory.missing_reusable",
                                tmpl.getHoverName(), needMore
                            ));
                        }
                    } else {
                        mergeStackCount(neededTemplates, neededQtys, tmpl, e.count() * batches);
                    }
                }
            }
            for (int r = 0; r < neededTemplates.size(); r++) {
                ItemStack tmpl = neededTemplates.get(r);
                int reqQty = neededQtys.get(r);
                int have = getAvailableUnreserved(stationLevel, station, maid, order.ioTag(), tmpl, reservedTemplates, reservedCounts);
                if (have < reqQty) {
                    missingNotes.add(Component.translatable(
                        "message.biocomputer_maid_bridge.job.factory.missing_qty",
                        tmpl.getHoverName(), (reqQty - have)
                    ));
                }
            }
            if (!missingNotes.isEmpty()) {
                skippedSummaries.add(Component.translatable(
                    "message.biocomputer_maid_bridge.job.factory.insufficient_inputs",
                    wanted.getHoverName(), StationMessages.joinList(missingNotes)
                ));
                continue;
            }

            // 记入预扣池防多条目重复算账，并排入各口投料清单
            for (int r = 0; r < neededTemplates.size(); r++) {
                mergeStackCount(reservedTemplates, reservedCounts, neededTemplates.get(r), neededQtys.get(r));
            }
            ActiveLineOrder line = new ActiveLineOrder(wanted, targetCount, matched, batches);
            for (PortBinding inPort : matched.inputPorts()) {
                for (PortItemEntry e : inPort.items()) {
                    if (!e.hasItem()) continue;
                    int qty = e.reusable() ? e.count() : (e.count() * batches);
                    line.feedQueue.add(new PendingFeedItem(inPort.code(), inPort.pos(), e.stack(), e.reusable(), qty));
                }
            }
            lineOrders.add(line);
        }

        if (lineOrders.isEmpty()) {
            if (!doneSummaries.isEmpty()) {
                reportAllDone(level, station, order, !skippedSummaries.isEmpty());
                return true;
            }
            HiddenJobSupport.notifyPhone(
                level, station, order,
                Component.translatable(
                    "message.biocomputer_maid_bridge.job.factory.start_failed",
                    StationMessages.joinComponents(skippedSummaries, semicolonSep())
                ),
                true
            );
            return false;
        }

        List<Component> lineDescs = new ArrayList<>(lineOrders.size());
        for (ActiveLineOrder l : lineOrders) {
            lineDescs.add(Component.translatable(
                "message.biocomputer_maid_bridge.job.factory.line_entry",
                l.targetOutput.getHoverName(), l.targetCount, l.batches
            ));
        }
        HiddenJobSupport.notifyPhone(
            level, station, order,
            Component.translatable(
                "message.biocomputer_maid_bridge.job.factory.started",
                lineOrders.size(), StationMessages.joinList(lineDescs)
            ),
            false
        );
        return true;
    }

    private static int getAvailableUnreserved(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        String ioTag,
        ItemStack template,
        List<ItemStack> reservedTemplates,
        List<Integer> reservedCounts
    ) {
        int total = CraftingBridgeService.countMatchingStackFromAllSources(stationLevel, station, maid, ioTag, template);
        int reserved = 0;
        for (int i = 0; i < reservedTemplates.size(); i++) {
            if (ItemStack.isSameItemSameComponents(reservedTemplates.get(i), template)) {
                reserved += reservedCounts.get(i);
            }
        }
        return Math.max(0, total - reserved);
    }

    private static void mergeStackCount(List<ItemStack> templates, List<Integer> counts, ItemStack template, int add) {
        if (add <= 0 || template.isEmpty()) return;
        for (int i = 0; i < templates.size(); i++) {
            if (ItemStack.isSameItemSameComponents(templates.get(i), template)) {
                counts.set(i, counts.get(i) + add);
                return;
            }
        }
        templates.add(template.copyWithCount(1));
        counts.add(add);
    }

    private void finishCurrentLine(ActiveLineOrder cur) {
        if (!cur.collectedByproducts.isEmpty()) {
            List<Component> bys = new ArrayList<>();
            for (ByproductEntry bp : cur.collectedByproducts.values()) {
                if (bp.count > 0) {
                    bys.add(Component.translatable("message.biocomputer_maid_bridge.job.item_count", bp.displayName(), bp.count));
                }
            }
            if (!bys.isEmpty()) {
                doneSummaries.add(Component.translatable(
                    "message.biocomputer_maid_bridge.job.factory.done_line_byproducts",
                    cur.targetOutput.getHoverName(), cur.collectedTarget, StationMessages.joinList(bys)
                ));
                return;
            }
        }
        doneSummaries.add(Component.translatable(
            "message.biocomputer_maid_bridge.job.item_count",
            cur.targetOutput.getHoverName(), cur.collectedTarget
        ));
    }

    private void reportAllDone(ServerLevel level, MaidRestStationBlockEntity station, StationTaskOrder order, boolean warn) {
        Component msg;
        if (!doneSummaries.isEmpty() && !skippedSummaries.isEmpty()) {
            msg = Component.translatable(
                "message.biocomputer_maid_bridge.job.factory.report_done_and_tips",
                StationMessages.joinComponents(doneSummaries, semicolonSep()),
                StationMessages.joinComponents(skippedSummaries, semicolonSep())
            );
        } else if (!doneSummaries.isEmpty()) {
            msg = Component.translatable(
                "message.biocomputer_maid_bridge.job.factory.report_done",
                StationMessages.joinComponents(doneSummaries, semicolonSep())
            );
        } else {
            msg = Component.translatable(
                "message.biocomputer_maid_bridge.job.factory.report_tips",
                StationMessages.joinComponents(skippedSummaries, semicolonSep())
            );
        }
        HiddenJobSupport.notifyPhone(level, station, order, msg, warn || !skippedSummaries.isEmpty());
    }

    private static Component semicolonSep() {
        return Component.translatable("message.biocomputer_maid_bridge.job.semicolon_sep");
    }

    private static String byproductKey(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()) + "|" + stack.getComponentsPatch();
    }

    private static Component parseLedgerComponent(String json, net.minecraft.core.HolderLookup.Provider reg) {
        if (json == null || json.isBlank()) return Component.empty();
        try {
            Component parsed = Component.Serializer.fromJson(json, reg);
            if (parsed != null) return parsed;
        } catch (Exception ignored) {}
        return Component.literal(json);
    }

    private static boolean hasPendingFeed(ActiveLineOrder cur) {
        for (PendingFeedItem f : cur.feedQueue) {
            if (f.remainingToFeed > 0) return true;
        }
        return false;
    }

    private static List<ContractSpec> collectStationCards(ServerLevel stationLevel, MaidRestStationBlockEntity station) {
        List<ContractSpec> list = new ArrayList<>();
        ItemStackHandler slots = station.getFactoryCardSlots();
        ResourceLocation dim = stationLevel.dimension().location();
        for (int i = 0; i < slots.getSlots(); i++) {
            ItemStack card = slots.getStackInSlot(i);
            if (card.isEmpty() || !(card.getItem() instanceof FactoryContractCardItem)) continue;
            ContractSpec spec = FactoryContractCardItem.readSpec(card, stationLevel.registryAccess());
            if (!spec.hasMultiPortContract()) continue;
            if (spec.dimension() != null && !spec.dimension().equals(dim)) continue;
            boolean allPortsInRange = true;
            for (PortBinding p : spec.inputPorts()) {
                if (!FactoryContractCardItem.isPortWithinStationRange(station, p.pos())) {
                    allPortsInRange = false;
                    break;
                }
            }
            if (allPortsInRange) {
                for (PortBinding p : spec.outputPorts()) {
                    if (!FactoryContractCardItem.isPortWithinStationRange(station, p.pos())) {
                        allPortsInRange = false;
                        break;
                    }
                }
            }
            if (!allPortsInRange) continue;
            list.add(spec);
        }
        return list;
    }

    @Nullable
    private static ContractSpec findMatchingCard(List<ContractSpec> cards, ItemStack wanted) {
        for (ContractSpec c : cards) {
            if (c.outputPerBatchFor(wanted) > 0) return c;
        }
        return null;
    }

    private static int countMatchingInHandler(IItemHandler handler, ItemStack template) {
        int sum = 0;
        for (int i = 0; i < handler.getSlots(); i++) {
            ItemStack st = handler.getStackInSlot(i);
            if (!st.isEmpty() && ItemStack.isSameItem(st, template)) {
                sum += st.getCount();
            }
        }
        return sum;
    }

    private static boolean hasAnyExpectedOutput(IItemHandler handler, PortBinding port, ItemStack targetOutput) {
        for (int i = 0; i < handler.getSlots(); i++) {
            ItemStack st = handler.getStackInSlot(i);
            if (st.isEmpty()) continue;
            if (ItemStack.isSameItem(st, targetOutput) || isDeclaredInPort(st, port)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isDeclaredInPort(ItemStack st, PortBinding port) {
        for (PortItemEntry e : port.items()) {
            if (e.hasItem() && ItemStack.isSameItem(st, e.stack())) return true;
        }
        return false;
    }
}
