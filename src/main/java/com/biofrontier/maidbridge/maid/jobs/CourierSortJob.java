package com.biofrontier.maidbridge.maid.jobs;

import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
import com.biofrontier.maidbridge.compat.sophisticated.SophisticatedCompat;
import com.biofrontier.maidbridge.data.StationTaskOrder;
import com.biofrontier.maidbridge.maid.WirelessIORouter;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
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
 * 隐藏工种：通用配货/分拣工（COURIER_SORT）v2.1：
 * 1. 支持「整包清空（无物品清单）」、「单件指定」与「自由组合多物品清单（套组+单件 / 单件+单件 / 套组+套组）」；
 * 2. 自动多趟循环往返搬运（最高 64 趟安全熔断）：
 *    女仆背包满后先卸货，再自动回头继续抽，直到把玩家背包可卸战利品全部搬空、或整份补给清单全部送达；
 * 3. 安全退回机制：若女仆背包余量不足，绝不丢弃超抽物品，原样退回源容器/背包；
 * 4. 严格隔离：清单模式下只投递本次装车的指定物品，绝不夹带女仆自带食物或杂物；
 * 5. 精准单条汇总回执：全部趟次完成后，只向【下单的那台能工智人】推送 1 条清晰总回执（含缺货明细），彻底杜绝串台和刷屏。
 */
public final class CourierSortJob {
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

    private static final class ItemRequest {
        final Predicate<ItemStack> matcher;
        final String displayName;
        int remaining;
        int carriedThisTrip = 0;
        int deliveredTotal = 0;
        boolean sourceExhausted = false;

        ItemRequest(Predicate<ItemStack> matcher, String displayName, int count) {
            this.matcher = matcher;
            this.displayName = displayName;
            this.remaining = Math.max(1, count);
        }
    }

    private boolean initialized = false;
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
            this.requests = parseRequests(level, order);
            this.bulkMode = (this.requests == null || this.requests.isEmpty());
            this.phase = Phase.PICKUP;
            this.tripsCompleted = 0;
            this.grandTotalDelivered = 0;
        }

        if (phase == Phase.PICKUP) {
            return tickPickup(level, maid, station, order, nav);
        } else {
            return tickDeposit(level, maid, station, order, nav);
        }
    }

    private StepResult tickPickup(
        ServerLevel level,
        EntityMaid maid,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        LumberjackJob.Navigator nav
    ) {
        if (tripsCompleted >= MAX_TRIPS) {
            return finishWithSummary(level, station, order, true, "已达单次任务最大往返上限（" + MAX_TRIPS + " 趟），请再次发起继续搬运");
        }

        List<WirelessIORouter.MatchedIO> withdrawIos = resolvePullIos(station, order.ioTag());
        if (withdrawIos.isEmpty()) {
            HiddenJobSupport.notifyPhone(level, station, order, "配货失败：休息站未配置任何取货（箱子/背包→女仆）隙间！");
            return StepResult.FAILED;
        }
        String pullTag = !WirelessIORouter.resolveWirelessIOs(station, false, order.ioTag()).isEmpty() ? order.ioTag() : "";
        for (WirelessIORouter.MatchedIO io : withdrawIos) {
            if (io.isBackpackCourier()) {
                anyBackpackSource = true;
                lastBackpackIo = io;
            }
        }

        BlockPos srcPoint = withdrawIos.getFirst().navigationTarget(station.getBlockPos());
        if (!nav.walkTo(srcPoint, 4.0)) {
            return StepResult.CONTINUE;
        }

        int pickedThisTrip = 0;
        if (bulkMode) {
            // 整包清空模式：静默装满女仆背包（最多装满所有可用空槽），之后去卸货并循环再来！
            pickedThisTrip = WirelessIORouter.withdrawByStationIO(
                level, station, maid, pullTag, order.sourceComputerKey(), true
            );
        } else if (requests != null) {
            IItemHandler maidBp = maid.getAvailableBackpackInv();
            for (ItemRequest req : requests) {
                req.carriedThisTrip = 0;
            }

            boolean maidFullNow = false;
            for (ItemRequest req : requests) {
                if (maidFullNow) break;
                if (req.remaining <= 0 || req.sourceExhausted) continue;

                while (req.remaining > 0) {
                    int ask = Math.min(64, req.remaining);
                    ItemStack batch = HiddenJobSupport.pullFromStationWithdrawIO(
                        level, station, pullTag, req.matcher, ask, order.sourceComputerKey(), true
                    );
                    if (batch.isEmpty()) {
                        req.sourceExhausted = true;
                        break;
                    }
                    ItemStack leftover = WirelessIORouter.insertIntoMaidBackpackRespectingLocks(maidBp, batch, null, station);
                    int got = batch.getCount() - leftover.getCount();
                    if (!leftover.isEmpty()) {
                        // 女仆背包可用空间不足：将装不下的余量安全退回源容器，绝不丢物品！
                        HiddenJobSupport.putBackToStationWithdrawIO(level, station, pullTag, leftover);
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
            // 整包清空模式下，若女仆背包原本已残留/塞满可卸物品导致本趟抽不进新货，先去卸一次货腾空再回来继续抽！
            if (bulkMode && !triedPreFlushDeposit) {
                List<WirelessIORouter.MatchedIO> depIos = resolveDepositIos(station, order.ioTag());
                if (!depIos.isEmpty()) {
                    String depTag = !WirelessIORouter.resolveWirelessIOs(station, true, order.ioTag()).isEmpty() ? order.ioTag() : "";
                    if (WirelessIORouter.hasDepositableItem(level, station, maid, depTag)) {
                        triedPreFlushDeposit = true;
                        phase = Phase.DEPOSIT;
                        return StepResult.CONTINUE;
                    }
                }
            }
            // 如果之前几趟已经搬运过物品，说明现在已经搬空/配齐（或仅剩缺货项），正常结算！
            if (grandTotalDelivered > 0) {
                return finishWithSummary(level, station, order, true, null);
            }
            if (!bulkMode && requests != null) {
                String missing = formatMissingItems(requests);
                if (!missing.isBlank()) {
                    HiddenJobSupport.notifyPhone(level, station, order, "仓库缺货，以下物资未找到：" + missing);
                    return StepResult.FAILED;
                }
            }
            HiddenJobSupport.notifyPhone(level, station, order, "暂无可配货的匹配物品！");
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
        List<WirelessIORouter.MatchedIO> depositIos = resolveDepositIos(station, order.ioTag());
        if (depositIos.isEmpty()) {
            HiddenJobSupport.notifyPhone(level, station, order, "配货投递失败：未找到对应标签的卸货隙间！");
            return StepResult.FAILED;
        }
        String depositTag = !WirelessIORouter.resolveWirelessIOs(station, true, order.ioTag()).isEmpty() ? order.ioTag() : "";
        for (WirelessIORouter.MatchedIO io : depositIos) {
            if (io.isBackpackCourier()) {
                anyBackpackDest = true;
                lastBackpackIo = io;
            }
        }

        BlockPos dstPoint = depositIos.getFirst().navigationTarget(station.getBlockPos());
        if (!nav.walkTo(dstPoint, 4.0)) {
            return StepResult.CONTINUE;
        }

        int deliveredThisTrip = 0;
        if (bulkMode) {
            deliveredThisTrip = WirelessIORouter.depositByStationIO(
                level, station, maid, depositTag, order.sourceComputerKey(), null, 0, true
            );
        } else if (requests != null) {
            for (ItemRequest req : requests) {
                if (req.carriedThisTrip <= 0) continue;
                int d = WirelessIORouter.depositByStationIO(
                    level, station, maid, depositTag, order.sourceComputerKey(), req.matcher, req.carriedThisTrip, true
                );
                req.deliveredTotal += d;
                deliveredThisTrip += d;
                req.carriedThisTrip = Math.max(0, req.carriedThisTrip - d);
            }
        }

        if (deliveredThisTrip <= 0) {
            String note = grandTotalDelivered > 0
                ? "目标容器已满或被拦截！本次累计已搬运 " + grandTotalDelivered + " 件，剩余暂留女仆背包。"
                : "配货卸货未能放入目标容器（可能容器已满或被过滤规则拦截）！";
            HiddenJobSupport.notifyPhone(level, station, order, note);
            return StepResult.FAILED;
        }

        tripsCompleted++;
        grandTotalDelivered += deliveredThisTrip;

        // 判断是否需要继续往返下一趟：
        boolean needMoreTrips = false;
        if (bulkMode) {
            // 若刚卸完一趟后女仆背包里仍有符合规则却卸不出去的物品，说明目标容器已满，明确告知玩家而非误报“清包完成”
            if (WirelessIORouter.hasDepositableItem(level, station, maid, depositTag)) {
                HiddenJobSupport.notifyPhone(
                    level, station, order,
                    "目标容器空间不足！本次累计已搬运 " + grandTotalDelivered + " 件，剩余物品暂留女仆背包。"
                );
                return StepResult.FAILED;
            }
            // 女仆背包已顺利卸空可卸物品且还有可用空槽，回头继续检查源背包是否还有没清空的战利品！
            if (WirelessIORouter.hasFreeUsableMaidSlot(station, maid, null)) {
                needMoreTrips = true;
            }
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
            if (anyUndeliveredOnMaid) {
                return finishWithSummary(
                    level, station, order, true,
                    "目标容器空间不足，部分已取物资暂留女仆背包"
                );
            }
        }

        if (needMoreTrips && tripsCompleted < MAX_TRIPS) {
            phase = Phase.PICKUP;
            return StepResult.CONTINUE;
        }

        return finishWithSummary(level, station, order, true, null);
    }

    private StepResult finishWithSummary(
        ServerLevel level,
        MaidRestStationBlockEntity station,
        StationTaskOrder order,
        boolean success,
        @Nullable String extraNote
    ) {
        if (lastBackpackIo != null && lastBackpackIo.isBackpackCourier() && lastBackpackIo.backpackBinding() != null) {
            SophisticatedCompat.playCourierChimeToOwner(level, lastBackpackIo.backpackBinding(), anyBackpackDest);
        }

        StringBuilder msg = new StringBuilder();
        String tripPrefix = tripsCompleted > 1 ? "（共往返 " + tripsCompleted + " 趟）" : "";

        if (bulkMode) {
            if (anyBackpackSource && !anyBackpackDest) {
                msg.append("跨维度背包清包入库完成").append(tripPrefix).append("，共入库 ").append(grandTotalDelivered).append(" 件战利品！");
            } else if (anyBackpackDest) {
                msg.append("跨维度快递已送达背包").append(tripPrefix).append("，共 ").append(grandTotalDelivered).append(" 件！");
            } else {
                msg.append("配货分拣完成").append(tripPrefix).append("，共搬运 ").append(grandTotalDelivered).append(" 件物品！");
            }
        } else if (requests != null) {
            Map<String, Integer> deliveredMap = new LinkedHashMap<>();
            for (ItemRequest req : requests) {
                if (req.deliveredTotal > 0) {
                    deliveredMap.merge(req.displayName, req.deliveredTotal, Integer::sum);
                }
            }
            String deliveredText = formatItemMap(deliveredMap);
            if (anyBackpackDest) {
                msg.append("跨维度补给已送达").append(tripPrefix).append("：").append(deliveredText)
                    .append("（共 ").append(grandTotalDelivered).append(" 件）");
            } else if (anyBackpackSource) {
                msg.append("跨维度指定收件入库完成").append(tripPrefix).append("：").append(deliveredText)
                    .append("（共 ").append(grandTotalDelivered).append(" 件）");
            } else {
                msg.append("配货完成").append(tripPrefix).append("：").append(deliveredText)
                    .append("（共 ").append(grandTotalDelivered).append(" 件）");
            }

            String missingText = formatMissingItems(requests);
            if (!missingText.isBlank()) {
                msg.append("；仓库缺货未发：").append(missingText);
            }
        }

        if (extraNote != null && !extraNote.isBlank()) {
            msg.append("。").append(extraNote);
        }

        HiddenJobSupport.notifyPhone(level, station, order, msg.toString());
        return success ? StepResult.DONE : StepResult.FAILED;
    }

    private static List<WirelessIORouter.MatchedIO> resolvePullIos(MaidRestStationBlockEntity station, String tag) {
        List<WirelessIORouter.MatchedIO> ios = WirelessIORouter.resolveWirelessIOs(station, false, tag);
        if (ios.isEmpty()) ios = WirelessIORouter.resolveWirelessIOs(station, false, "");
        return ios;
    }

    private static List<WirelessIORouter.MatchedIO> resolveDepositIos(MaidRestStationBlockEntity station, String tag) {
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
                list.add(new ItemRequest(matcher, parsed.getHoverName().getString(), cnt));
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
                list.add(new ItemRequest(matcher, parsed.getHoverName().getString(), wantCount));
                return list;
            }
        }

        // 3. 兼容旧 ItemId 单件
        Item wanted = resolveItem(order.extraArg());
        if (wanted != null) {
            list.add(new ItemRequest(
                s -> !s.isEmpty() && s.is(wanted),
                new ItemStack(wanted).getHoverName().getString(),
                wantCount
            ));
            return list;
        }

        return null; // 整包清空模式
    }

    private static String formatItemMap(Map<String, Integer> map) {
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (Map.Entry<String, Integer> e : map.entrySet()) {
            if (shown >= 5) {
                sb.append(" 等");
                break;
            }
            if (shown > 0) sb.append("、");
            sb.append(e.getKey()).append("×").append(e.getValue());
            shown++;
        }
        return sb.toString();
    }

    private static String formatMissingItems(List<ItemRequest> reqs) {
        Map<String, Integer> miss = new LinkedHashMap<>();
        for (ItemRequest r : reqs) {
            if (r.remaining > 0) {
                miss.merge(r.displayName, r.remaining, Integer::sum);
            }
        }
        return formatItemMap(miss);
    }

    @Nullable
    private static Item resolveItem(String rawId) {
        if (rawId == null || rawId.isBlank()) return null;
        ResourceLocation rl = ResourceLocation.tryParse(rawId.trim());
        if (rl == null || !BuiltInRegistries.ITEM.containsKey(rl)) return null;
        return BuiltInRegistries.ITEM.get(rl);
    }
}
