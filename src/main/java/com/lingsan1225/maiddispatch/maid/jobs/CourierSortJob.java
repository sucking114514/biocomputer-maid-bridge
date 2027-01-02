package com.lingsan1225.maiddispatch.maid.jobs;

import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.compat.sophisticated.SophisticatedCompat;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.phone.StationMessages;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 隐藏工种：通用配货/分拣工与玩家精妙背包跨维后勤（COURIER_SORT）v2.1：
 * 1. 支持三种清晰模式：
 *    - {@code backpack_restock}（背包补货）：从基地取货隙间/工作区公用箱按补给清单精准取料 → 跨维投递至下单玩家绑定的精妙背包；
 *    - {@code backpack_collect}（背包回收）：从下单玩家绑定的精妙背包整包清空（或按清单指定收取）→ 入库基地存货隙间/工作区公用箱；
 *    - {@code courier_sort}（通用配货，兼容能工智人积木）：按隙间标签双向分拣，无标签时同样支持工作区公用箱回退；
 * 2. 自动多趟循环往返搬运（最高 64 趟安全熔断），背包装不下时原样退回源容器绝不丢物品；
 * 3. 清单模式下严格只投递指定物品，绝不夹带女仆自带食物或杂物；
 * 4. 全部趟次结束后仅向原下单终端推送 1 条清晰汇总回执（含缺货明细）。
 */
public final class CourierSortJob {
    public static final String MODE_GENERAL = "courier_sort";
    public static final String MODE_BACKPACK_RESTOCK = "backpack_restock";
    public static final String MODE_BACKPACK_COLLECT = "backpack_collect";

    private static final int MAX_TRIPS = 64;

    public enum StepResult {
        CONTINUE,
        DONE,
        FAILED
    }

    private enum Phase {
        PICKUP,
        DEPOSIT
    }

    private enum SortMode {
        GENERAL,
        BACKPACK_RESTOCK,
        BACKPACK_COLLECT
    }

    private static final class ItemRequest {
        final Predicate<ItemStack> matcher;
        final String mergeKey;
        final Component displayName;
        int remaining;
        int carriedThisTrip = 0;
        int deliveredTotal = 0;
        boolean sourceExhausted = false;
        boolean pendingDirectTransfer = false;

        ItemRequest(Predicate<ItemStack> matcher, String mergeKey, Component displayName, int count) {
            this.matcher = matcher;
            this.mergeKey = mergeKey;
            this.displayName = displayName;
            this.remaining = Math.max(1, count);
        }
    }

    private static final class CountedComponent {
        final Component label;
        int count;

        CountedComponent(Component label, int count) {
            this.label = label;
            this.count = count;
        }
    }

    private boolean initialized = false;
    private SortMode sortMode = SortMode.GENERAL;
    private Phase phase = Phase.PICKUP;
    private int tripsCompleted = 0;
    private int grandTotalDelivered = 0;
    private boolean bulkMode = false;
    @Nullable
    private List<ItemRequest> requests = null;
    private boolean anyBackpackSource = false;
    private boolean anyBackpackDest = false;
    private boolean triedPreFlushDeposit = false;
    @Nullable
    private WirelessIORouter.MatchedIO lastBackpackIo = null;

    public void reset() {
        initialized = false;
        sortMode = SortMode.GENERAL;
        phase = Phase.PICKUP;
        tripsCompleted = 0;
        grandTotalDelivered = 0;
        bulkMode = false;
        requests = null;
        anyBackpackSource = false;
        anyBackpackDest = false;
        triedPreFlushDeposit = false;
        lastBackpackIo = null;
    }

    public StepResult tick(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (!initialized) {
            initialized = true;
            this.sortMode = resolveSortMode(order.modeKey());
            this.requests = parseRequests(level, order);
            this.bulkMode = (this.requests == null || this.requests.isEmpty());
            this.phase = Phase.PICKUP;
            this.tripsCompleted = 0;
            this.grandTotalDelivered = 0;

            if (this.sortMode == SortMode.BACKPACK_RESTOCK && this.bulkMode) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable("message.biocomputer_maid_bridge.job.courier.restock_need_items"),
                    true
                );
                return StepResult.FAILED;
            }
        }

        if (phase == Phase.PICKUP) {
            return tickPickup(level, maid, station, order, nav);
        } else {
            return tickDeposit(level, maid, station, order, nav);
        }
    }

    private static SortMode resolveSortMode(@Nullable String modeKey) {
        if (MODE_BACKPACK_RESTOCK.equalsIgnoreCase(modeKey)) return SortMode.BACKPACK_RESTOCK;
        if (MODE_BACKPACK_COLLECT.equalsIgnoreCase(modeKey)) return SortMode.BACKPACK_COLLECT;
        return SortMode.GENERAL;
    }

    private StepResult tickPickup(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (tripsCompleted >= MAX_TRIPS) {
            return finishWithSummary(
                level, station, order, true,
                Component.translatable("message.biocomputer_maid_bridge.job.courier.max_trips", MAX_TRIPS)
            );
        }

        List<WirelessIORouter.MatchedIO> withdrawIos;
        boolean allowWorkspacePull;

        if (sortMode == SortMode.BACKPACK_COLLECT) {
            withdrawIos = WirelessIORouter.findPlayerBackpackIOs(station, order.operatorId(), order.ioTag());
            allowWorkspacePull = false;
            if (withdrawIos.isEmpty()) {
                boolean hasTag = order.ioTag() != null && !order.ioTag().isBlank();
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    hasTag
                        ? Component.translatable("message.biocomputer_maid_bridge.job.courier.collect_missing_io_tag", order.ioTag())
                        : Component.translatable("message.biocomputer_maid_bridge.job.courier.collect_missing_io"),
                    true
                );
                return StepResult.FAILED;
            }
        } else if (sortMode == SortMode.BACKPACK_RESTOCK) {
            // 补货时 order.ioTag() 用于指定目标精妙背包标签，仓库取料统一走基地无标签取货隙间/工作区公用箱
            withdrawIos = WirelessIORouter.resolveNonBackpackStorageIOs(station, false, "", order.operatorId());
            allowWorkspacePull = !WirelessIORouter.resolveFreeWorkspaceStorageContainers(level, station, order.operatorId()).isEmpty();
            if (withdrawIos.isEmpty() && !allowWorkspacePull) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable("message.biocomputer_maid_bridge.job.courier.restock_no_source"),
                    true
                );
                return StepResult.FAILED;
            }
        } else {
            withdrawIos = resolveGeneralPullIos(station, order.ioTag());
            allowWorkspacePull = (order.ioTag() == null || order.ioTag().isBlank())
                && !WirelessIORouter.resolveFreeWorkspaceStorageContainers(level, station, order.operatorId()).isEmpty();
            if (withdrawIos.isEmpty() && !allowWorkspacePull) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable("message.biocomputer_maid_bridge.job.courier.general_no_source"),
                    true
                );
                return StepResult.FAILED;
            }
        }

        for (WirelessIORouter.MatchedIO io : withdrawIos) {
            if (io.isBackpackCourier()) {
                anyBackpackSource = true;
                lastBackpackIo = io;
            }
        }

        BlockPos srcPoint = !withdrawIos.isEmpty()
            ? withdrawIos.getFirst().navigationTarget(station.getBlockPos())
            : station.getBlockPos();
        if (!nav.walkTo(srcPoint, 4.0)) {
            return StepResult.CONTINUE;
        }

        int pickedThisTrip = 0;
        boolean hasDirectBackpackRequests = false;
        if (bulkMode) {
            pickedThisTrip = WirelessIORouter.withdrawFromSpecificIOs(
                level, station, maid, withdrawIos, order.sourceComputerKey(), true
            );
            if (pickedThisTrip == 0 && allowWorkspacePull) {
                pickedThisTrip = WirelessIORouter.withdrawByStationIO(
                    level, station, maid, "", order.sourceComputerKey(), true
                );
            }
        } else if (requests != null) {
            IItemHandler maidBp = maid.getAvailableBackpackInv();
            for (ItemRequest req : requests) {
                req.carriedThisTrip = 0;
                req.pendingDirectTransfer = false;
            }

            boolean maidFullNow = false;
            for (ItemRequest req : requests) {
                if (maidFullNow) break;
                if (req.remaining <= 0 || req.sourceExhausted) continue;

                while (req.remaining > 0) {
                    int ask = Math.min(64, req.remaining);
                    ItemStack batch = WirelessIORouter.pullFromSpecificIOs(
                        level, station, withdrawIos, allowWorkspacePull, req.matcher, ask, order.sourceComputerKey(), true
                    );
                    if (batch.isEmpty()) {
                        req.sourceExhausted = true;
                        break;
                    }
                    ItemStack leftover = WirelessIORouter.insertIntoMaidBackpackRespectingLocks(maidBp, batch, null, station);
                    int got = batch.getCount() - leftover.getCount();
                    if (!leftover.isEmpty()) {
                        WirelessIORouter.putBackToSpecificIOs(level, station, withdrawIos, allowWorkspacePull, leftover);
                        // 从精妙背包按清单回收不可嵌套物品（如潜影盒）时，女仆背包会拒收：
                        // 标记为到基地后直转入库，绝不误判女仆满包而阻断其余物品搬运
                        if (got == 0 && sortMode == SortMode.BACKPACK_COLLECT
                            && (WirelessIORouter.isItemNonNestable(batch) || WirelessIORouter.hasFreeUsableMaidSlot(station, maid, null))) {
                            req.pendingDirectTransfer = true;
                            hasDirectBackpackRequests = true;
                            break;
                        }
                        maidFullNow = true;
                    }
                    if (got > 0) {
                        req.remaining -= got;
                        req.carriedThisTrip += got;
                        pickedThisTrip += got;
                    }
                    if (maidFullNow || got <= 0) {
                        break;
                    }
                }
            }
        }

        if (pickedThisTrip <= 0) {
            // 整包回收模式下，若精妙背包中还有潜影盒等不可嵌套物品无法塞入女仆背包，直接前往基地存货点走直转通道
            if (bulkMode && sortMode == SortMode.BACKPACK_COLLECT
                && hasPendingNonNestableInBackpacks(level, station, maid, withdrawIos, null)) {
                triedPreFlushDeposit = false;
                phase = Phase.DEPOSIT;
                return StepResult.CONTINUE;
            }
            if (!bulkMode && hasDirectBackpackRequests) {
                triedPreFlushDeposit = false;
                phase = Phase.DEPOSIT;
                return StepResult.CONTINUE;
            }
            // 整包清空模式下，若女仆背包原本已残留/塞满可卸物品导致本趟抽不进新货，先去卸一次货腾空再回来继续抽！
            if (bulkMode && !triedPreFlushDeposit && canFlushDepositNow(level, station, maid, order)) {
                triedPreFlushDeposit = true;
                phase = Phase.DEPOSIT;
                return StepResult.CONTINUE;
            }
            if (grandTotalDelivered > 0) {
                return finishWithSummary(level, station, order, true, null);
            }
            if (!bulkMode && requests != null) {
                Component missing = formatMissingItems(requests);
                if (missing != null) {
                    HiddenJobSupport.notifyPhone(
                        level, station, order,
                        sortMode == SortMode.BACKPACK_COLLECT
                            ? Component.translatable("message.biocomputer_maid_bridge.job.courier.collect_missing_items", missing)
                            : Component.translatable("message.biocomputer_maid_bridge.job.courier.general_missing_items", missing),
                        true
                    );
                    return StepResult.FAILED;
                }
            }
            HiddenJobSupport.notifyPhone(
                level, station, order,
                sortMode == SortMode.BACKPACK_COLLECT
                    ? Component.translatable("message.biocomputer_maid_bridge.job.courier.collect_empty")
                    : Component.translatable("message.biocomputer_maid_bridge.job.courier.general_empty"),
                false
            );
            return StepResult.FAILED;
        }

        triedPreFlushDeposit = false;
        phase = Phase.DEPOSIT;
        return StepResult.CONTINUE;
    }

    private StepResult tickDeposit(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        List<WirelessIORouter.MatchedIO> depositIos;
        boolean allowWorkspaceDeposit;

        if (sortMode == SortMode.BACKPACK_RESTOCK) {
            depositIos = WirelessIORouter.findPlayerBackpackIOs(station, order.operatorId(), order.ioTag());
            allowWorkspaceDeposit = false;
            if (depositIos.isEmpty()) {
                boolean hasTag = order.ioTag() != null && !order.ioTag().isBlank();
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    hasTag
                        ? Component.translatable("message.biocomputer_maid_bridge.job.courier.restock_missing_io_tag", order.ioTag())
                        : Component.translatable("message.biocomputer_maid_bridge.job.courier.restock_missing_io"),
                    true
                );
                return StepResult.FAILED;
            }
        } else if (sortMode == SortMode.BACKPACK_COLLECT) {
            // 从背包卸货时 order.ioTag() 用于指定来源精妙背包标签，回库统一走基地存货隙间/工作区公用箱
            depositIos = WirelessIORouter.resolveNonBackpackStorageIOs(station, true, "", order.operatorId());
            allowWorkspaceDeposit = !WirelessIORouter.resolveFreeWorkspaceStorageContainers(level, station, order.operatorId()).isEmpty();
            if (depositIos.isEmpty() && !allowWorkspaceDeposit) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable("message.biocomputer_maid_bridge.job.courier.collect_no_dest"),
                    true
                );
                return StepResult.FAILED;
            }
        } else {
            depositIos = resolveGeneralDepositIos(station, order.ioTag());
            allowWorkspaceDeposit = (order.ioTag() == null || order.ioTag().isBlank())
                && !WirelessIORouter.resolveFreeWorkspaceStorageContainers(level, station, order.operatorId()).isEmpty();
            if (depositIos.isEmpty() && !allowWorkspaceDeposit) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable("message.biocomputer_maid_bridge.job.courier.general_no_dest"),
                    true
                );
                return StepResult.FAILED;
            }
        }

        for (WirelessIORouter.MatchedIO io : depositIos) {
            if (io.isBackpackCourier()) {
                anyBackpackDest = true;
                lastBackpackIo = io;
            }
        }

        BlockPos dstPoint = !depositIos.isEmpty()
            ? depositIos.getFirst().navigationTarget(station.getBlockPos())
            : station.getBlockPos();
        if (!nav.walkTo(dstPoint, 4.0)) {
            return StepResult.CONTINUE;
        }

        int deliveredThisTrip = 0;
        boolean anyDirectBlockedByFullDest = false;
        List<WirelessIORouter.MatchedIO> sourceBackpackIos = sortMode == SortMode.BACKPACK_COLLECT
            ? WirelessIORouter.findPlayerBackpackIOs(station, order.operatorId(), order.ioTag())
            : List.of();

        if (bulkMode) {
            deliveredThisTrip += WirelessIORouter.depositToSpecificIOs(
                level, station, maid, depositIos, order.sourceComputerKey(), null, 0, true
            );
            if (allowWorkspaceDeposit) {
                deliveredThisTrip += WirelessIORouter.depositIntoWorkspacePublicStorage(level, station, maid, null, 0);
            }
            // 到达基地存货点后，将精妙背包中潜影盒等不可嵌套物品经直转通道安全存入基地非潜影盒仓库
            if (sortMode == SortMode.BACKPACK_COLLECT && !sourceBackpackIos.isEmpty()) {
                for (WirelessIORouter.MatchedIO srcIo : sourceBackpackIos) {
                    if (!srcIo.isBackpackCourier() || srcIo.backpackBinding() == null) continue;
                    SophisticatedCompat.DirectTransferResult res = SophisticatedCompat.transferNonNestableFromBackpackToTargets(
                        level, station, maid, srcIo.ioStack(), srcIo.backpackBinding(),
                        depositIos, allowWorkspaceDeposit, order.operatorId(), order.sourceComputerKey(),
                        null, 0, true
                    );
                    deliveredThisTrip += res.movedCount();
                    if (res.blockedByFullDest()) {
                        anyDirectBlockedByFullDest = true;
                    }
                }
            }
        } else if (requests != null) {
            for (ItemRequest req : requests) {
                if (req.carriedThisTrip > 0) {
                    List<WirelessIORouter.MatchedIO> orderedDest = prioritizeMemoryBackpacks(level, depositIos, req.matcher);
                    int d = WirelessIORouter.depositToSpecificIOs(
                        level, station, maid, orderedDest, order.sourceComputerKey(), req.matcher, req.carriedThisTrip, true
                    );
                    if (allowWorkspaceDeposit && d < req.carriedThisTrip) {
                        d += WirelessIORouter.depositIntoWorkspacePublicStorage(
                            level, station, maid, req.matcher, req.carriedThisTrip - d
                        );
                    }
                    req.deliveredTotal += d;
                    deliveredThisTrip += d;
                    req.carriedThisTrip = Math.max(0, req.carriedThisTrip - d);
                }

                if (sortMode == SortMode.BACKPACK_COLLECT && req.pendingDirectTransfer && req.remaining > 0) {
                    int directMovedForReq = 0;
                    boolean destFullForReq = false;
                    for (WirelessIORouter.MatchedIO srcIo : sourceBackpackIos) {
                        if (req.remaining <= 0) break;
                        if (!srcIo.isBackpackCourier() || srcIo.backpackBinding() == null) continue;
                        SophisticatedCompat.DirectTransferResult res = SophisticatedCompat.transferNonNestableFromBackpackToTargets(
                            level, station, maid, srcIo.ioStack(), srcIo.backpackBinding(),
                            depositIos, allowWorkspaceDeposit, order.operatorId(), order.sourceComputerKey(),
                            req.matcher, req.remaining, true
                        );
                        if (res.movedCount() > 0) {
                            directMovedForReq += res.movedCount();
                            req.remaining = Math.max(0, req.remaining - res.movedCount());
                        }
                        if (res.blockedByFullDest()) {
                            destFullForReq = true;
                        }
                    }
                    req.deliveredTotal += directMovedForReq;
                    deliveredThisTrip += directMovedForReq;
                    req.pendingDirectTransfer = false;
                    if (destFullForReq && req.remaining > 0) {
                        anyDirectBlockedByFullDest = true;
                    } else if (req.remaining > 0) {
                        req.sourceExhausted = true;
                    }
                }
            }
        }

        if (deliveredThisTrip <= 0) {
            Component note;
            if (anyDirectBlockedByFullDest) {
                note = grandTotalDelivered > 0
                    ? Component.translatable("message.biocomputer_maid_bridge.job.courier.dest_non_shulker_full_partial", grandTotalDelivered)
                    : Component.translatable("message.biocomputer_maid_bridge.job.courier.dest_non_shulker_full");
            } else {
                note = grandTotalDelivered > 0
                    ? Component.translatable("message.biocomputer_maid_bridge.job.courier.dest_full_partial", grandTotalDelivered)
                    : Component.translatable("message.biocomputer_maid_bridge.job.courier.dest_full");
            }
            HiddenJobSupport.notifyPhone(level, station, order, note, true);
            return StepResult.FAILED;
        }

        tripsCompleted++;
        grandTotalDelivered += deliveredThisTrip;

        boolean needMoreTrips = false;
        if (bulkMode) {
            // 刚卸完一趟后若女仆背包依然无可用空槽（容器已满卸不空），明确报错而不是误报完成
            if (!WirelessIORouter.hasFreeUsableMaidSlot(station, maid, null)) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    Component.translatable("message.biocomputer_maid_bridge.job.courier.dest_full_bulk_partial", grandTotalDelivered),
                    true
                );
                return StepResult.FAILED;
            }
            needMoreTrips = true;
        } else if (requests != null) {
            boolean anyUndeliveredOnMaid = false;
            for (ItemRequest req : requests) {
                if (req.carriedThisTrip > 0) {
                    anyUndeliveredOnMaid = true;
                }
                if (req.remaining > 0 && !req.sourceExhausted) {
                    needMoreTrips = true;
                }
            }
            if (anyUndeliveredOnMaid || anyDirectBlockedByFullDest) {
                return finishWithSummary(
                    level, station, order, true,
                    Component.translatable(
                        anyDirectBlockedByFullDest
                            ? "message.biocomputer_maid_bridge.job.courier.note_non_shulker_full"
                            : "message.biocomputer_maid_bridge.job.courier.note_dest_full"
                    )
                );
            }
        }

        if (needMoreTrips && tripsCompleted < MAX_TRIPS) {
            phase = Phase.PICKUP;
            return StepResult.CONTINUE;
        }

        return finishWithSummary(level, station, order, true, null);
    }

    private static boolean hasPendingNonNestableInBackpacks(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        EntityMaid maid,
        List<WirelessIORouter.MatchedIO> backpackIos,
        @Nullable Predicate<ItemStack> extraItemFilter
    ) {
        if (!SophisticatedCompat.isLoaded() || backpackIos == null || backpackIos.isEmpty()) return false;
        for (WirelessIORouter.MatchedIO io : backpackIos) {
            if (!io.isBackpackCourier() || io.backpackBinding() == null) continue;
            if (SophisticatedCompat.hasNonNestableTransferableInBackpack(
                level, station, maid, io.ioStack(), io.backpackBinding(), extraItemFilter
            )) {
                return true;
            }
        }
        return false;
    }

    private static List<WirelessIORouter.MatchedIO> prioritizeMemoryBackpacks(
        ServerLevel level,
        List<WirelessIORouter.MatchedIO> candidates,
        Predicate<ItemStack> matcher
    ) {
        if (candidates.size() <= 1 || !SophisticatedCompat.isLoaded()) return candidates;
        List<WirelessIORouter.MatchedIO> preferred = new ArrayList<>(candidates.size());
        List<WirelessIORouter.MatchedIO> others = new ArrayList<>(candidates.size());
        for (WirelessIORouter.MatchedIO io : candidates) {
            if (io.isBackpackCourier() && io.backpackBinding() != null
                && SophisticatedCompat.hasMemorySlotFor(level, io.backpackBinding(), matcher)) {
                preferred.add(io);
            } else {
                others.add(io);
            }
        }
        if (preferred.isEmpty()) return candidates;
        preferred.addAll(others);
        return preferred;
    }

    private boolean canFlushDepositNow(ServerLevel level, MaidRestStationBlockEntity station, EntityMaid maid, StationTaskOrder order) {
        if (sortMode == SortMode.BACKPACK_RESTOCK) return false;
        if (sortMode == SortMode.BACKPACK_COLLECT) {
            if (!WirelessIORouter.resolveNonBackpackStorageIOs(station, true, "").isEmpty()) {
                return WirelessIORouter.hasDepositableItem(level, station, maid, "");
            }
            return !WirelessIORouter.resolveFreeWorkspaceStorageContainers(level, station).isEmpty()
                && WirelessIORouter.hasDepositableItem(level, station, maid, "");
        }
        String depTag = !WirelessIORouter.resolveWirelessIOs(station, true, order.ioTag()).isEmpty() ? order.ioTag() : "";
        return WirelessIORouter.hasDepositableItem(level, station, maid, depTag);
    }

    private StepResult finishWithSummary(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        boolean success,
        @Nullable Component extraNote
    ) {
        if (lastBackpackIo != null && lastBackpackIo.isBackpackCourier() && lastBackpackIo.backpackBinding() != null) {
            SophisticatedCompat.playCourierChimeToOwner(level, lastBackpackIo.backpackBinding(), anyBackpackDest);
        }

        boolean multiTrip = tripsCompleted > 1;
        MutableComponent msg = Component.empty();
        boolean hasMissing = false;

        if (bulkMode) {
            if (anyBackpackSource && !anyBackpackDest) {
                msg = multiTrip
                    ? Component.translatable("message.biocomputer_maid_bridge.job.courier.done_bulk_collect_trips", tripsCompleted, grandTotalDelivered)
                    : Component.translatable("message.biocomputer_maid_bridge.job.courier.done_bulk_collect", grandTotalDelivered);
            } else if (anyBackpackDest) {
                msg = multiTrip
                    ? Component.translatable("message.biocomputer_maid_bridge.job.courier.done_bulk_restock_trips", tripsCompleted, grandTotalDelivered)
                    : Component.translatable("message.biocomputer_maid_bridge.job.courier.done_bulk_restock", grandTotalDelivered);
            } else {
                msg = multiTrip
                    ? Component.translatable("message.biocomputer_maid_bridge.job.courier.done_bulk_general_trips", tripsCompleted, grandTotalDelivered)
                    : Component.translatable("message.biocomputer_maid_bridge.job.courier.done_bulk_general", grandTotalDelivered);
            }
        } else if (requests != null) {
            Map<String, CountedComponent> deliveredMap = new LinkedHashMap<>();
            for (ItemRequest req : requests) {
                if (req.deliveredTotal > 0) {
                    deliveredMap.compute(req.mergeKey, (k, existing) -> {
                        if (existing == null) return new CountedComponent(req.displayName, req.deliveredTotal);
                        existing.count += req.deliveredTotal;
                        return existing;
                    });
                }
            }
            Component deliveredText = formatItemMap(deliveredMap);
            if (anyBackpackDest) {
                msg = multiTrip
                    ? Component.translatable("message.biocomputer_maid_bridge.job.courier.done_list_restock_trips", tripsCompleted, deliveredText, grandTotalDelivered)
                    : Component.translatable("message.biocomputer_maid_bridge.job.courier.done_list_restock", deliveredText, grandTotalDelivered);
            } else if (anyBackpackSource) {
                msg = multiTrip
                    ? Component.translatable("message.biocomputer_maid_bridge.job.courier.done_list_collect_trips", tripsCompleted, deliveredText, grandTotalDelivered)
                    : Component.translatable("message.biocomputer_maid_bridge.job.courier.done_list_collect", deliveredText, grandTotalDelivered);
            } else {
                msg = multiTrip
                    ? Component.translatable("message.biocomputer_maid_bridge.job.courier.done_list_general_trips", tripsCompleted, deliveredText, grandTotalDelivered)
                    : Component.translatable("message.biocomputer_maid_bridge.job.courier.done_list_general", deliveredText, grandTotalDelivered);
            }

            Component missingText = formatMissingItems(requests);
            if (missingText != null) {
                hasMissing = true;
                msg.append(Component.translatable(
                    sortMode == SortMode.BACKPACK_COLLECT
                        ? "message.biocomputer_maid_bridge.job.courier.missing_collect_tail"
                        : "message.biocomputer_maid_bridge.job.courier.missing_restock_tail",
                    missingText
                ));
            }
        }

        if (extraNote != null) {
            msg = Component.translatable("message.biocomputer_maid_bridge.job.courier.summary_with_note", msg, extraNote);
        }

        boolean isError = !success || extraNote != null || hasMissing;
        HiddenJobSupport.notifyPhone(level, station, order, msg, isError);
        return success ? StepResult.DONE : StepResult.FAILED;
    }

    private static List<WirelessIORouter.MatchedIO> resolveGeneralPullIos(MaidRestStationBlockEntity station, String tag) {
        List<WirelessIORouter.MatchedIO> ios = WirelessIORouter.resolveWirelessIOs(station, false, tag);
        if (ios.isEmpty()) ios = WirelessIORouter.resolveWirelessIOs(station, false, "");
        return ios;
    }

    private static List<WirelessIORouter.MatchedIO> resolveGeneralDepositIos(MaidRestStationBlockEntity station, String tag) {
        List<WirelessIORouter.MatchedIO> ios = WirelessIORouter.resolveWirelessIOs(station, true, tag);
        if (ios.isEmpty()) ios = WirelessIORouter.resolveWirelessIOs(station, true, "");
        return ios;
    }

    @Nullable
    private static List<ItemRequest> parseRequests(ServerLevel level, StationTaskOrder order) {
        List<ItemRequest> list = new ArrayList<>();

        // 1. 优先解析多物品自由组合补给单（套组+单件 / 单件+单件 / 套组+套组）
        if (order.extraItemListTag() != null && order.extraItemListTag().contains("Items", Tag.TAG_LIST)) {
            ListTag arr = order.extraItemListTag().getList("Items", Tag.TAG_COMPOUND);
            for (int i = 0; i < arr.size(); i++) {
                CompoundTag entry = arr.getCompound(i);
                int cnt = entry.getInt("Count");
                if (cnt <= 0) continue;
                CompoundTag stTag = entry.getCompound("Stack");
                if (stTag.isEmpty()) continue;
                ItemStack parsed = ItemStack.parseOptional(level.registryAccess(), stTag);
                if (parsed.isEmpty()) continue;
                Predicate<ItemStack> matcher = !parsed.getComponentsPatch().isEmpty()
                    ? s -> !s.isEmpty() && ItemStack.isSameItemSameComponents(s, parsed)
                    : s -> !s.isEmpty() && ItemStack.isSameItem(s, parsed);
                list.add(new ItemRequest(matcher, stackMergeKey(parsed), parsed.getHoverName(), cnt));
            }
            if (!list.isEmpty()) return list;
        }

        // 2. 兼容单件完整组件附件
        int wantCount = order.extraCount() > 0 ? order.extraCount() : 64;
        if (order.extraStackTag() != null && !order.extraStackTag().isEmpty()) {
            ItemStack parsed = ItemStack.parseOptional(level.registryAccess(), order.extraStackTag());
            if (!parsed.isEmpty()) {
                Predicate<ItemStack> matcher = !parsed.getComponentsPatch().isEmpty()
                    ? s -> !s.isEmpty() && ItemStack.isSameItemSameComponents(s, parsed)
                    : s -> !s.isEmpty() && ItemStack.isSameItem(s, parsed);
                list.add(new ItemRequest(matcher, stackMergeKey(parsed), parsed.getHoverName(), wantCount));
                return list;
            }
        }

        // 3. 兼容旧 ItemId 单件
        Item wanted = resolveItem(order.extraArg());
        if (wanted != null) {
            ItemStack sample = new ItemStack(wanted);
            list.add(new ItemRequest(
                s -> !s.isEmpty() && s.is(wanted),
                stackMergeKey(sample),
                sample.getHoverName(),
                wantCount
            ));
            return list;
        }

        return null; // 整包清空模式
    }

    private static String stackMergeKey(ItemStack stack) {
        return BuiltInRegistries.ITEM.getKey(stack.getItem()) + "|" + stack.getComponentsPatch();
    }

    private static Component formatItemMap(Map<String, CountedComponent> map) {
        List<Component> shown = new ArrayList<>();
        boolean truncated = false;
        for (CountedComponent entry : map.values()) {
            if (shown.size() >= 5) {
                truncated = true;
                break;
            }
            shown.add(Component.translatable("message.biocomputer_maid_bridge.job.item_count", entry.label, entry.count));
        }
        MutableComponent joined = StationMessages.joinList(shown);
        return truncated
            ? Component.translatable("message.biocomputer_maid_bridge.job.list_etc", joined)
            : joined;
    }

    @Nullable
    private static Component formatMissingItems(List<ItemRequest> reqs) {
        Map<String, CountedComponent> miss = new LinkedHashMap<>();
        for (ItemRequest r : reqs) {
            if (r.remaining > 0) {
                miss.compute(r.mergeKey, (k, existing) -> {
                    if (existing == null) return new CountedComponent(r.displayName, r.remaining);
                    existing.count += r.remaining;
                    return existing;
                });
            }
        }
        return miss.isEmpty() ? null : formatItemMap(miss);
    }

    @Nullable
    private static Item resolveItem(String rawId) {
        if (rawId == null || rawId.isBlank()) return null;
        ResourceLocation rl = ResourceLocation.tryParse(rawId.trim());
        if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) return null;
        return BuiltInRegistries.ITEM.get(rl);
    }
}
