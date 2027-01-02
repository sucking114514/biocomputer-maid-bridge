package com.lingsan1225.maiddispatch.maid.jobs;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.phone.StationNames;
import com.lingsan1225.maiddispatch.workspace.WorkspaceBox;
import com.simibubi.create.content.logistics.BigItemStack;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBehaviour;
import com.simibubi.create.content.logistics.factoryBoard.FactoryPanelBlockEntity;
import com.simibubi.create.content.logistics.packagerLink.LogisticallyLinkedBehaviour;
import com.simibubi.create.content.logistics.packagerLink.LogisticsManager;
import com.simibubi.create.content.logistics.packagerLink.PackagerLinkBlockEntity;
import com.simibubi.create.content.logistics.stockTicker.PackageOrder;
import com.simibubi.create.content.logistics.stockTicker.PackageOrderWithCrafts;
import com.simibubi.create.content.logistics.stockTicker.StockCheckingBlockEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.neoforge.items.ItemStackHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 机械动力 6.0 库存网 & 工厂仪表公开 API 桥接（零 Mixin，对应 Phase 2 轨道 A1）：
 * 1. 自动从工厂标记卡、工作区及取货隙间邻格发现关联的 Create 6.0 LogisticsNetwork UUID；
 * 2. 查询网络库存，若有现货直接发包至休息站蛙港收货地址；
 * 3. 若无现货则查找同网已加载的 {@link FactoryPanelBlockEntity} 配方仪表，按其 {@code activeCraftingArrangement}
 *    构造 {@link PackageOrderWithCrafts} 并调用 {@link LogisticsManager#broadcastPackageRequest} 触发机械动力工厂生产。
 */
public final class CreateFactoryBridge {
    private CreateFactoryBridge() {}

    public enum OrderStatus {
        ORDERED_FROM_STOCK,
        ORDERED_FROM_FACTORY,
        NO_NETWORK,
        NO_RECIPE_OR_STOCK,
        REQUEST_REJECTED
    }

    public record OrderResult(OrderStatus status, Component detail) {
        public boolean ordered() {
            return status == OrderStatus.ORDERED_FROM_STOCK || status == OrderStatus.ORDERED_FROM_FACTORY;
        }
    }

    @Nullable
    public static UUID extractNetworkUuidAt(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return null;
        BlockEntity be = level.getBlockEntity(pos);
        return extractNetworkUuidFromBe(be);
    }

    @Nullable
    private static UUID extractNetworkUuidFromBe(@Nullable BlockEntity be) {
        if (be == null || be.isRemoved()) return null;
        try {
            if (be instanceof PackagerLinkBlockEntity link && link.behaviour != null) {
                return link.behaviour.freqId;
            }
            if (be instanceof StockCheckingBlockEntity checker && checker.behaviour != null) {
                return checker.behaviour.freqId;
            }
            if (be instanceof FactoryPanelBlockEntity panelBe && panelBe.panels != null) {
                for (FactoryPanelBehaviour panel : panelBe.panels.values()) {
                    if (panel != null && panel.isActive() && panel.network != null) {
                        return panel.network;
                    }
                }
            }
        } catch (Throwable t) {
            BiocomputerMaidBridge.LOGGER.debug("CreateFactoryBridge extractNetworkUuid error: {}", t.getMessage());
        }
        return null;
    }

    public static String extractFrogAddressAt(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return "";
        BlockEntity be = level.getBlockEntity(pos);
        if (be instanceof FactoryPanelBlockEntity panelBe && panelBe.panels != null) {
            for (FactoryPanelBehaviour panel : panelBe.panels.values()) {
                if (panel != null && panel.isActive()) {
                    String addr = panel.getFrogAddress();
                    if (addr != null && !addr.isBlank()) return addr;
                }
            }
        }
        return "";
    }

    public static ItemStack extractPanelFilterAt(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return ItemStack.EMPTY;
        BlockEntity be = level.getBlockEntity(pos);
        if (be instanceof FactoryPanelBlockEntity panelBe && panelBe.panels != null) {
            for (FactoryPanelBehaviour panel : panelBe.panels.values()) {
                if (panel != null && panel.isActive()) {
                    ItemStack f = panel.getFilter();
                    if (f != null && !f.isEmpty()) return f.copy();
                }
            }
        }
        return ItemStack.EMPTY;
    }

    public static int extractPanelRecipeOutputAt(ServerLevel level, BlockPos pos) {
        if (!level.isLoaded(pos)) return 1;
        BlockEntity be = level.getBlockEntity(pos);
        if (be instanceof FactoryPanelBlockEntity panelBe && panelBe.panels != null) {
            for (FactoryPanelBehaviour panel : panelBe.panels.values()) {
                if (panel != null && panel.isActive() && !panel.getFilter().isEmpty()) {
                    return Math.max(1, panel.recipeOutput);
                }
            }
        }
        return 1;
    }

    /**
     * 发现与休息站关联的 Create 6.0 库存网 UUID 列表：
     * 1) 休息站「工厂卡槽」中绑定了库存网的标记卡；
     * 2) 女仆工作区覆盖区块内的工厂仪表 / 库存链接 / 仓储员；
     * 3) 休息站任意取货/存货隙间所指容器的紧邻 6 格（检测贴箱安装的库存链接/打包机链接）。
     */
    public static Set<UUID> discoverStationNetworks(ServerLevel stationLevel, MaidRestStationBlockEntity station) {
        Set<UUID> networks = new LinkedHashSet<>();

        // 1) 工厂标记卡显式绑定（仅采信与休息站同维度的合法卡片）
        ItemStackHandler cards = station.getFactoryCardSlots();
        net.minecraft.resources.ResourceLocation stationDim = stationLevel.dimension().location();
        for (int i = 0; i < cards.getSlots(); i++) {
            ItemStack card = cards.getStackInSlot(i);
            if (card.isEmpty() || !(card.getItem() instanceof FactoryContractCardItem)) continue;
            FactoryContractCardItem.ContractSpec spec = FactoryContractCardItem.readSpec(card, stationLevel.registryAccess());
            if (spec.dimension() != null && !spec.dimension().equals(stationDim)) continue;
            if (spec.networkId() != null) {
                networks.add(spec.networkId());
            }
        }

        // 2) 工作区覆盖区块内的物流 BE
        List<WorkspaceBox> boxes = station.getWorkspaceBoxes();
        if (!boxes.isEmpty()) {
            for (ChunkPos cp : WorkspaceBox.collectCoveredChunks(boxes)) {
                if (!stationLevel.hasChunk(cp.x, cp.z)) continue;
                LevelChunk chunk = stationLevel.getChunk(cp.x, cp.z);
                for (Map.Entry<BlockPos, BlockEntity> entry : chunk.getBlockEntities().entrySet()) {
                    if (!WorkspaceBox.containsAny(boxes, entry.getKey())) continue;
                    UUID net = extractNetworkUuidFromBe(entry.getValue());
                    if (net != null) networks.add(net);
                }
            }
        }

        // 3) 隙间容器邻格检测（兼容贴箱子的 Packager + PackagerLink）
        List<WirelessIORouter.MatchedIO> allIos = new ArrayList<>();
        allIos.addAll(WirelessIORouter.resolveWirelessIOs(station, false, ""));
        allIos.addAll(WirelessIORouter.resolveWirelessIOs(station, true, ""));
        for (WirelessIORouter.MatchedIO io : allIos) {
            BlockPos chestPos = io.chestPos();
            if (chestPos == null || !stationLevel.isLoaded(chestPos)) continue;
            for (Direction dir : Direction.values()) {
                BlockPos nb = chestPos.relative(dir);
                UUID net = extractNetworkUuidAt(stationLevel, nb);
                if (net != null) networks.add(net);
                // Packager 旁边一格可能贴着 PackagerLink
                for (Direction dir2 : Direction.values()) {
                    BlockPos nb2 = nb.relative(dir2);
                    UUID net2 = extractNetworkUuidAt(stationLevel, nb2);
                    if (net2 != null) networks.add(net2);
                }
            }
        }

        return networks;
    }

    /**
     * 尝试通过 Create 6.0 库存网或工厂仪表下单生产/调拨指定物品。
     */
    public static OrderResult tryOrderFromCreateNetwork(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        ItemStack wanted,
        int neededCount
    ) {
        if (wanted.isEmpty() || neededCount <= 0) {
            return new OrderResult(OrderStatus.NO_RECIPE_OR_STOCK,
                Component.translatable("message.biocomputer_maid_bridge.job.craft.invalid_request"));
        }
        Set<UUID> networks = discoverStationNetworks(stationLevel, station);
        if (networks.isEmpty()) {
            return new OrderResult(OrderStatus.NO_NETWORK,
                Component.translatable("message.biocomputer_maid_bridge.job.craft.no_create_network"));
        }

        boolean usingStationName = station.getFactoryFrogAddress().isBlank();
        String defaultAddress = usingStationName
            ? station.getStationName()
            : station.getFactoryFrogAddress();
        Component defaultAddressDisplay = usingStationName
            ? StationNames.displayComponent(station.getStationName())
            : Component.literal(defaultAddress);

        for (UUID netId : networks) {
            try {
                // 1) 库存网已有现成库存：直接下发物流包裹至休息站收货地址
                int stock = LogisticsManager.getStockOf(netId, wanted, null);
                if (stock >= neededCount) {
                    PackageOrderWithCrafts simpleOrder = PackageOrderWithCrafts.simple(
                        List.of(new BigItemStack(wanted.copyWithCount(1), neededCount))
                    );
                    boolean ok = LogisticsManager.broadcastPackageRequest(
                        netId,
                        LogisticallyLinkedBehaviour.RequestType.PLAYER,
                        simpleOrder,
                        null,
                        defaultAddress
                    );
                    if (ok) {
                        return new OrderResult(OrderStatus.ORDERED_FROM_STOCK,
                            Component.translatable("message.biocomputer_maid_bridge.job.craft.create_stock_ordered",
                                wanted.getHoverName(), neededCount, defaultAddressDisplay));
                    }
                }

                // 2) 查找同网已加载的工厂仪表（FactoryPanelBehaviour）触发定向生产
                FactoryPanelBehaviour matchedPanel = findMatchingFactoryPanel(stationLevel, station, netId, wanted);
                if (matchedPanel != null) {
                    int perCraft = Math.max(1, matchedPanel.recipeOutput);
                    int batches = (neededCount + perCraft - 1) / perCraft;
                    boolean customAddr = matchedPanel.recipeAddress != null && !matchedPanel.recipeAddress.isBlank();
                    String targetAddr = customAddr ? matchedPanel.recipeAddress : defaultAddress;
                    Component targetAddrDisplay = customAddr ? Component.literal(targetAddr) : defaultAddressDisplay;

                    PackageOrderWithCrafts craftOrder = buildPanelCraftOrder(matchedPanel, batches);
                    if (craftOrder != null && !craftOrder.isEmpty()) {
                        boolean ok = LogisticsManager.broadcastPackageRequest(
                            netId,
                            LogisticallyLinkedBehaviour.RequestType.PLAYER,
                            craftOrder,
                            null,
                            targetAddr
                        );
                        if (ok) {
                            return new OrderResult(OrderStatus.ORDERED_FROM_FACTORY,
                                Component.translatable("message.biocomputer_maid_bridge.job.craft.create_factory_ordered",
                                    wanted.getHoverName(), batches * perCraft, targetAddrDisplay));
                        }
                        return new OrderResult(OrderStatus.REQUEST_REJECTED,
                            Component.translatable("message.biocomputer_maid_bridge.job.craft.create_request_rejected"));
                    }
                }
            } catch (Throwable t) {
                BiocomputerMaidBridge.LOGGER.warn("Create 6.0 factory order failed for {}: {}", wanted.getItem(), t.getMessage());
            }
        }
        return new OrderResult(OrderStatus.NO_RECIPE_OR_STOCK,
            Component.translatable("message.biocomputer_maid_bridge.job.craft.create_no_recipe_or_stock"));
    }

    @Nullable
    private static FactoryPanelBehaviour findMatchingFactoryPanel(
        ServerLevel stationLevel,
        MaidRestStationBlockEntity station,
        UUID netId,
        ItemStack wanted
    ) {
        Set<ChunkPos> scanChunks = new LinkedHashSet<>();
        // 扫描工作区区块 + 休息站周围 3×3 区块内的已加载工厂仪表
        scanChunks.addAll(WorkspaceBox.collectCoveredChunks(station.getWorkspaceBoxes()));
        ChunkPos center = new ChunkPos(station.getBlockPos());
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                scanChunks.add(new ChunkPos(center.x + dx, center.z + dz));
            }
        }

        for (ChunkPos cp : scanChunks) {
            if (!stationLevel.hasChunk(cp.x, cp.z)) continue;
            LevelChunk chunk = stationLevel.getChunk(cp.x, cp.z);
            for (BlockEntity be : chunk.getBlockEntities().values()) {
                if (!(be instanceof FactoryPanelBlockEntity panelBe) || panelBe.panels == null) continue;
                for (FactoryPanelBehaviour panel : panelBe.panels.values()) {
                    if (panel == null || !panel.isActive()) continue;
                    if (!netId.equals(panel.network)) continue;
                    ItemStack filter = panel.getFilter();
                    if (filter != null && !filter.isEmpty() && ItemStack.isSameItem(filter, wanted)) {
                        return panel;
                    }
                }
            }
        }
        return null;
    }

    @Nullable
    private static PackageOrderWithCrafts buildPanelCraftOrder(FactoryPanelBehaviour panel, int batches) {
        if (batches <= 0) return null;
        List<ItemStack> arrangement = panel.activeCraftingArrangement;
        if (arrangement != null && !arrangement.isEmpty()) {
            // 动力合成器有序 3x3 排版：同时填充 orderedStacks（合并原料总数）与 orderedCrafts（供打包机附带合成排版）
            List<BigItemStack> patternStacks = new ArrayList<>(arrangement.size());
            Map<String, BigItemStack> totals = new LinkedHashMap<>();
            for (ItemStack slotStack : arrangement) {
                if (slotStack == null || slotStack.isEmpty()) {
                    patternStacks.add(new BigItemStack(ItemStack.EMPTY, 0));
                } else {
                    patternStacks.add(new BigItemStack(slotStack.copyWithCount(1), 1));
                    String key = slotStack.getItem().toString();
                    BigItemStack agg = totals.get(key);
                    if (agg == null) {
                        totals.put(key, new BigItemStack(slotStack.copyWithCount(1), batches));
                    } else {
                        agg.count += batches;
                    }
                }
            }
            if (totals.isEmpty()) return null;
            PackageOrder totalOrder = new PackageOrder(new ArrayList<>(totals.values()));
            PackageOrderWithCrafts.CraftingEntry craftEntry = new PackageOrderWithCrafts.CraftingEntry(
                new PackageOrder(patternStacks),
                batches
            );
            return new PackageOrderWithCrafts(totalOrder, List.of(craftEntry));
        }

        // 若仪表是通过上游连接（非动力合成器排版，如冲压/搅拌/辊压产线）：汇总上游连接所需原料发往 recipeAddress
        if (panel.targetedBy != null && !panel.targetedBy.isEmpty()) {
            List<BigItemStack> reqStacks = new ArrayList<>();
            for (var entry : panel.targetedBy.entrySet()) {
                FactoryPanelBehaviour src = FactoryPanelBehaviour.at(panel.getWorld(), entry.getKey());
                if (src == null || src.getFilter().isEmpty()) continue;
                int amt = Math.max(1, entry.getValue().amount) * batches;
                reqStacks.add(new BigItemStack(src.getFilter().copyWithCount(1), amt));
            }
            if (!reqStacks.isEmpty()) {
                return PackageOrderWithCrafts.simple(reqStacks);
            }
        }
        return null;
    }
}
