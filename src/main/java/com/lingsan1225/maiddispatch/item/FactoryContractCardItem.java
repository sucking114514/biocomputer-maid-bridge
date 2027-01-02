package com.lingsan1225.maiddispatch.item;

import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.compat.create.CreateCompat;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.menu.FactoryCardMenu;
import com.lingsan1225.maiddispatch.util.BridgeSounds;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.InteractionResultHolder;
import net.minecraft.world.SimpleMenuProvider;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Rarity;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.items.IItemHandler;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 多方块「工厂标记卡（Factory Contract Card）」（v2.1 剪贴板多输入/多输出重构版）：
 * - 1 张卡 = 1 条完整产线，支持多个原料输入口（优先靠前字母 A, B, C...）与多个产物输出口（优先靠后字母 X, Y, Z, W...）；
 * - 普通右键容器：登记为原料输入口（分配 A/B/C...），箱内若有示范料自动快照，空箱留占位行待 GUI 拖拽；
 * - 潜行右键容器：登记为产物输出口（分配 X/Y/Z...），优先读副手或箱内样品，空箱留占位行；
 * - 左键已绑定容器：像 Create 强力胶一样直接取消绑定该容器（不破坏方块）；
 * - 右键空气（或潜行右键空气）：打开 Create 像素风「剪贴板工艺单」GUI，支持滚轮调数量、「可复用」标记与 JEI 配方导入拖拽；
 * - 兼容旧版单输入/单输出 NBT 与机械动力 6.0 库存网 UUID 绑定。
 */
public class FactoryContractCardItem extends Item {
    public static final String TAG_ROOT = "FactoryContract";
    public static final String TAG_DIM = "Dim";
    public static final String TAG_LABEL = "Label";
    public static final String TAG_INPUT_PORTS = "InputPorts";
    public static final String TAG_OUTPUT_PORTS = "OutputPorts";
    public static final String TAG_FORMULA_IN = "FormulaInputs";
    public static final String TAG_FORMULA_OUT = "FormulaOutputs";

    // 旧版兼容字段 & Create 库存网字段
    public static final String TAG_INPUT_POS = "InputPos";
    public static final String TAG_OUTPUT_POS = "OutputPos";
    public static final String TAG_OUTPUT_ITEM = "OutputItem";
    public static final String TAG_OUTPUT_COUNT = "OutputCount";
    public static final String TAG_INPUT_ITEMS = "InputItems";
    public static final String TAG_NETWORK_ID = "NetworkId";
    public static final String TAG_FROG_ADDRESS = "FrogAddress";

    private static final String[] INPUT_CODE_ORDER = {
        "A", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K", "L", "M",
        "N", "O", "P", "Q", "R", "S", "T", "U", "V", "W", "X", "Y", "Z"
    };
    private static final String[] OUTPUT_CODE_ORDER = {
        "X", "Y", "Z", "W", "V", "U", "T", "S", "R", "Q", "P", "O", "N",
        "M", "L", "K", "J", "I", "H", "G", "F", "E", "D", "C", "B", "A"
    };

    private static final int[] INPUT_PALETTE = {
        0x36E2D5, // A 亮青
        0x4CE67C, // B 翠绿
        0x52B2FF, // C 天蓝
        0xB67BFF, // D 紫罗兰
        0x26D0CE, // E 蓝绿
        0x8CE95C, // F 嫩绿
        0x7986FF, // G 靛蓝
        0xE078FF  // H 浅紫
    };
    private static final int[] OUTPUT_PALETTE = {
        0xFFD54F, // X 明黄
        0xFF9442, // Y 亮橙
        0xFF6B8B, // Z 珊瑚粉
        0xFF5252, // W 朱红
        0xFFE57F, // V 浅金
        0xFFAB6B, // U 杏橙
        0xFF80AB, // T 亮粉
        0xFFD180  // S 琥珀
    };

    /** 单个容器口下的某一条物品配比（reusable=true 表示可复用：不消耗的模具/催化剂或有耐久工具） */
    public record PortItemEntry(ItemStack stack, int count, boolean reusable) {
        public PortItemEntry {
            stack = stack == null ? ItemStack.EMPTY : stack.copyWithCount(1);
            count = Math.max(1, Math.min(999, count));
        }

        public boolean hasItem() {
            return !stack.isEmpty();
        }
    }

    /** 绑定到某个世界容器的输入口或输出口（拥有字母代号与 1~N 条物品配比） */
    public record PortBinding(String code, BlockPos pos, List<PortItemEntry> items) {
        public PortBinding {
            code = (code == null || code.isBlank()) ? "A" : code.trim().toUpperCase(java.util.Locale.ROOT);
            pos = pos == null ? BlockPos.ZERO : pos.immutable();
            items = items == null ? List.of() : List.copyOf(items);
        }

        public boolean hasAnyConfiguredItem() {
            for (PortItemEntry e : items) {
                if (e.hasItem()) return true;
            }
            return false;
        }
    }

    /** 底栏「合成配方」中的原料/产物条目（支持 JEI 导入后拖拽到上方 A-Z 口位） */
    public record FormulaEntry(ItemStack stack, int count) {
        public FormulaEntry {
            stack = stack == null ? ItemStack.EMPTY : stack.copyWithCount(1);
            count = Math.max(1, Math.min(999, count));
        }
    }

    /** 完整产线契约规格（兼容既有单口 API + 完整多口/可复用/合成配方草稿） */
    public record ContractSpec(
        @Nullable ResourceLocation dimension,
        List<PortBinding> inputPorts,
        List<PortBinding> outputPorts,
        List<FormulaEntry> formulaInputs,
        List<FormulaEntry> formulaOutputs,
        @Nullable UUID networkId,
        String frogAddress,
        String label
    ) {
        public boolean hasMultiPortContract() {
            if (outputPorts.isEmpty()) return false;
            boolean hasAnyOutItem = false;
            for (PortBinding ob : outputPorts) {
                if (ob.hasAnyConfiguredItem()) {
                    hasAnyOutItem = true;
                    break;
                }
            }
            return hasAnyOutItem;
        }

        public boolean hasIoContract() {
            return hasMultiPortContract() && !inputPorts.isEmpty();
        }

        public boolean hasNetworkBinding() {
            return networkId != null;
        }

        public boolean hasAnyBindings() {
            return !inputPorts.isEmpty() || !outputPorts.isEmpty() || networkId != null;
        }

        /** 查询该产线针对某目标物品的单批产出数量（0 表示不产出此物品） */
        public int outputPerBatchFor(ItemStack wanted) {
            if (wanted.isEmpty()) return 0;
            int sum = 0;
            for (PortBinding ob : outputPorts) {
                for (PortItemEntry e : ob.items()) {
                    if (e.hasItem() && ItemStack.isSameItem(e.stack(), wanted)) {
                        sum += e.count();
                    }
                }
            }
            return sum;
        }

        /** 友好产线显示名组件：优先自定义标签，否则取第一个已配产物名（端侧隔离安全） */
        public Component displayTitleComponent() {
            if (label != null && !label.isBlank()) return Component.literal(label);
            ItemStack primary = outputItem();
            if (!primary.isEmpty()) {
                return Component.translatable("tooltip.biocomputer_maid_bridge.factory_card.line_named", primary.getHoverName());
            }
            return Component.translatable("tooltip.biocomputer_maid_bridge.factory_card.line_unnamed");
        }

        /** 友好产线显示名：优先自定义标签，否则取第一个已配产物名 */
        public String displayTitle() {
            return displayTitleComponent().getString();
        }

        // ---- 向下兼容旧版单口访问器 ----

        @Nullable
        public BlockPos inputPos() {
            return inputPorts.isEmpty() ? null : inputPorts.getFirst().pos();
        }

        @Nullable
        public BlockPos outputPos() {
            return outputPorts.isEmpty() ? null : outputPorts.getFirst().pos();
        }

        public ItemStack outputItem() {
            for (PortBinding ob : outputPorts) {
                for (PortItemEntry e : ob.items()) {
                    if (e.hasItem()) return e.stack().copyWithCount(1);
                }
            }
            return ItemStack.EMPTY;
        }

        public int outputCount() {
            for (PortBinding ob : outputPorts) {
                for (PortItemEntry e : ob.items()) {
                    if (e.hasItem()) return e.count();
                }
            }
            return 1;
        }

        public List<ItemStack> inputItems() {
            List<ItemStack> out = new ArrayList<>();
            for (PortBinding ib : inputPorts) {
                for (PortItemEntry e : ib.items()) {
                    if (e.hasItem()) {
                        out.add(e.stack().copyWithCount(e.count()));
                    }
                }
            }
            return out;
        }
    }

    public record UnbindResult(boolean removed, String code, boolean wasOutput) {}

    public FactoryContractCardItem(Properties properties) {
        super(properties.stacksTo(1).rarity(Rarity.UNCOMMON));
    }

    public static int portColorRgb(String code, boolean isOutput) {
        int idx = 0;
        if (code != null && !code.isEmpty()) {
            char c = Character.toUpperCase(code.charAt(0));
            if (isOutput) {
                idx = switch (c) {
                    case 'X' -> 0;
                    case 'Y' -> 1;
                    case 'Z' -> 2;
                    default -> Math.abs('Z' - c) + 2;
                };
            } else {
                idx = Math.max(0, c - 'A');
            }
        }
        int[] pal = isOutput ? OUTPUT_PALETTE : INPUT_PALETTE;
        return pal[idx % pal.length];
    }

    @Override
    public boolean isFoil(ItemStack stack) {
        CompoundTag root = readRoot(stack);
        if (root.hasUUID(TAG_NETWORK_ID)) return true;
        if (root.contains(TAG_INPUT_PORTS, Tag.TAG_LIST) && !root.getList(TAG_INPUT_PORTS, Tag.TAG_COMPOUND).isEmpty()) return true;
        if (root.contains(TAG_OUTPUT_PORTS, Tag.TAG_LIST) && !root.getList(TAG_OUTPUT_PORTS, Tag.TAG_COMPOUND).isEmpty()) return true;
        return root.contains(TAG_INPUT_POS) && root.contains(TAG_OUTPUT_POS);
    }

    /**
     * 使用 NeoForge {@code onItemUseFirst} 在箱子/机器打开 GUI 之前截获右键，
     * 使「普通右键登记原料输入口」与「潜行右键登记产物输出口」对所有含物品槽容器 100% 生效。
     */
    @Override
    public InteractionResult onItemUseFirst(ItemStack card, UseOnContext ctx) {
        return handleBlockBind(card, ctx);
    }

    @Override
    public InteractionResult useOn(UseOnContext ctx) {
        return InteractionResult.PASS;
    }

    private InteractionResult handleBlockBind(ItemStack card, UseOnContext ctx) {
        Level level = ctx.getLevel();
        Player player = ctx.getPlayer();
        if (player == null) return InteractionResult.PASS;
        BlockPos pos = ctx.getClickedPos().immutable();

        if (level.isClientSide) {
            return InteractionResult.SUCCESS;
        }
        if (!(level instanceof ServerLevel sl)) return InteractionResult.PASS;

        // 1. 若装有机械动力且右键的是 Create 6.0 库存链接 / 工厂仪表 / 仓储台，保留快捷绑定库存网 UUID
        UUID createNet = CreateCompat.extractNetworkUuidAt(sl, pos);
        if (createNet != null) {
            ContractSpec cur = readSpec(card, sl.registryAccess());
            String frog = CreateCompat.extractFrogAddressAt(sl, pos);
            if (frog.isBlank()) frog = cur.frogAddress();
            ContractSpec updated = new ContractSpec(
                sl.dimension().location(),
                cur.inputPorts(),
                cur.outputPorts(),
                cur.formulaInputs(),
                cur.formulaOutputs(),
                createNet,
                frog,
                cur.label()
            );
            saveSpec(card, sl.registryAccess(), updated);
            if (player instanceof ServerPlayer sp) {
                BridgeSounds.playSuccess(sp);
            }
            player.displayClientMessage(Component.translatable(
                "message.biocomputer_maid_bridge.factory_card.bound_create_net",
                createNet.toString().substring(0, 8)
            ), true);
            return InteractionResult.SUCCESS;
        }

        // 2. 校验目标方块是否支持物品输入/输出
        IItemHandler handler = WirelessIORouter.getBlockItemHandler(sl, pos);
        if (handler == null) {
            player.displayClientMessage(Component.translatable(ModCompat.isCreateLoaded()
                ? "message.biocomputer_maid_bridge.factory_card.no_item_handler_create"
                : "message.biocomputer_maid_bridge.factory_card.no_item_handler"), true);
            if (player instanceof ServerPlayer sp) {
                BridgeSounds.playFail(sp);
            }
            return InteractionResult.FAIL;
        }

        ContractSpec cur = readSpec(card, sl.registryAccess());
        ResourceLocation dim = sl.dimension().location();
        List<PortBinding> inputs = new ArrayList<>(cur.inputPorts());
        List<PortBinding> outputs = new ArrayList<>(cur.outputPorts());
        // 跨维度绑定时自动切到新维度并清空旧维度坐标
        if (cur.dimension() != null && !cur.dimension().equals(dim)) {
            inputs.clear();
            outputs.clear();
        }

        ItemStack offhand = player.getOffhandItem();
        boolean isOutput = player.isShiftKeyDown();

        if (isOutput) {
            // 潜行右键：登记或更新产物输出口（优先分配 X, Y, Z, W...）
            int existingIdx = findPortIndexByPos(outputs, pos);
            List<PortItemEntry> newEntries = buildOutputSnapshotEntries(offhand, handler);
            String code;
            if (existingIdx >= 0) {
                PortBinding old = outputs.get(existingIdx);
                code = old.code();
                List<PortItemEntry> merged = newEntries.isEmpty() ? ensureNonEmptyPlaceholder(old.items()) : newEntries;
                outputs.set(existingIdx, new PortBinding(code, pos, merged));
            } else {
                code = allocateNextCode(inputs, outputs, true);
                outputs.add(new PortBinding(code, pos, ensureNonEmptyPlaceholder(newEntries)));
            }
            saveSpec(card, sl.registryAccess(), new ContractSpec(
                dim, inputs, outputs, cur.formulaInputs(), cur.formulaOutputs(), cur.networkId(), cur.frogAddress(), cur.label()
            ));
            if (player instanceof ServerPlayer sp) {
                BridgeSounds.playPersonal(sp, SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.PLAYERS, 0.8f, 1.32f);
            }
            if (newEntries.isEmpty()) {
                player.displayClientMessage(Component.translatable(
                    "message.biocomputer_maid_bridge.factory_card.bound_output_empty",
                    code, pos.toShortString()
                ), true);
            } else {
                player.displayClientMessage(Component.translatable(
                    "message.biocomputer_maid_bridge.factory_card.bound_output",
                    code, pos.toShortString(), summarizeEntries(newEntries)
                ), true);
            }
            return InteractionResult.SUCCESS;
        } else {
            // 普通右键：登记或更新原料输入口（优先分配 A, B, C...）
            int existingIdx = findPortIndexByPos(inputs, pos);
            List<PortItemEntry> snapEntries = buildInputSnapshotEntries(handler);
            String code;
            if (existingIdx >= 0) {
                PortBinding old = inputs.get(existingIdx);
                code = old.code();
                List<PortItemEntry> merged = snapEntries.isEmpty() ? ensureNonEmptyPlaceholder(old.items()) : snapEntries;
                inputs.set(existingIdx, new PortBinding(code, pos, merged));
            } else {
                code = allocateNextCode(inputs, outputs, false);
                inputs.add(new PortBinding(code, pos, ensureNonEmptyPlaceholder(snapEntries)));
            }
            saveSpec(card, sl.registryAccess(), new ContractSpec(
                dim, inputs, outputs, cur.formulaInputs(), cur.formulaOutputs(), cur.networkId(), cur.frogAddress(), cur.label()
            ));
            if (player instanceof ServerPlayer sp) {
                BridgeSounds.playPersonal(sp, SoundEvents.AMETHYST_BLOCK_CHIME, SoundSource.PLAYERS, 0.8f, 0.96f);
            }
            if (snapEntries.isEmpty()) {
                player.displayClientMessage(Component.translatable(
                    "message.biocomputer_maid_bridge.factory_card.bound_input_empty",
                    code, pos.toShortString()
                ), true);
            } else {
                player.displayClientMessage(Component.translatable(
                    "message.biocomputer_maid_bridge.factory_card.bound_input",
                    code, pos.toShortString(), summarizeEntries(snapEntries)
                ), true);
            }
            return InteractionResult.SUCCESS;
        }
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack card = player.getItemInHand(hand);
        if (!level.isClientSide && player instanceof ServerPlayer sp) {
            sp.openMenu(
                new SimpleMenuProvider(
                    (id, inv, p) -> new FactoryCardMenu(id, inv, hand),
                    Component.translatable("gui.biocomputer_maid_bridge.factory_card_title")
                ),
                buf -> buf.writeEnum(hand)
            );
        }
        return InteractionResultHolder.sidedSuccess(card, level.isClientSide);
    }

    /**
     * 按坐标解除绑定（供手持工厂标记卡左键已绑定容器时调用，不破坏方块）。
     */
    public static UnbindResult unbindContainerPos(ItemStack card, HolderLookup.Provider registries, BlockPos pos) {
        if (card.isEmpty() || !(card.getItem() instanceof FactoryContractCardItem) || pos == null) {
            return new UnbindResult(false, "", false);
        }
        ContractSpec cur = readSpec(card, registries);
        List<PortBinding> inputs = new ArrayList<>(cur.inputPorts());
        List<PortBinding> outputs = new ArrayList<>(cur.outputPorts());

        String removedCode = "";
        boolean removedOut = false;
        boolean removedAny = false;

        for (int i = outputs.size() - 1; i >= 0; i--) {
            if (outputs.get(i).pos().equals(pos)) {
                removedCode = outputs.get(i).code();
                removedOut = true;
                outputs.remove(i);
                removedAny = true;
            }
        }
        for (int i = inputs.size() - 1; i >= 0; i--) {
            if (inputs.get(i).pos().equals(pos)) {
                if (removedCode.isEmpty()) removedCode = inputs.get(i).code();
                inputs.remove(i);
                removedAny = true;
            }
        }

        if (removedAny) {
            saveSpec(card, registries, new ContractSpec(
                cur.dimension(), inputs, outputs, cur.formulaInputs(), cur.formulaOutputs(), cur.networkId(), cur.frogAddress(), cur.label()
            ));
        }
        return new UnbindResult(removedAny, removedCode, removedOut);
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        tooltip.add(Component.translatable("tooltip.biocomputer_maid_bridge.factory_card.usage1").withStyle(ChatFormatting.GRAY));
        tooltip.add(Component.translatable(ModCompat.isCreateLoaded()
            ? "tooltip.biocomputer_maid_bridge.factory_card.usage2"
            : "tooltip.biocomputer_maid_bridge.factory_card.usage2_standalone").withStyle(ChatFormatting.GRAY));
        HolderLookup.Provider registries = context.registries();
        if (registries == null) return;
        ContractSpec spec = readSpec(stack, registries);
        if (!spec.label().isBlank()) {
            tooltip.add(Component.translatable("tooltip.biocomputer_maid_bridge.factory_card.line_label", spec.label()).withStyle(ChatFormatting.GOLD));
        }
        if (!spec.inputPorts().isEmpty()) {
            tooltip.add(Component.translatable(
                "tooltip.biocomputer_maid_bridge.factory_card.inputs",
                spec.inputPorts().size(),
                buildPortsTooltipSummary(spec.inputPorts())
            ).withStyle(ChatFormatting.AQUA));
        }
        if (!spec.outputPorts().isEmpty()) {
            tooltip.add(Component.translatable(
                "tooltip.biocomputer_maid_bridge.factory_card.outputs",
                spec.outputPorts().size(),
                buildPortsTooltipSummary(spec.outputPorts())
            ).withStyle(ChatFormatting.YELLOW));
        }
        if (ModCompat.isCreateLoaded() && spec.networkId() != null) {
            tooltip.add(Component.translatable(
                "tooltip.biocomputer_maid_bridge.factory_card.create_network",
                spec.networkId().toString().substring(0, 8)
            ).withStyle(ChatFormatting.LIGHT_PURPLE));
        }
    }

    private static Component buildPortsTooltipSummary(List<PortBinding> ports) {
        MutableComponent joined = Component.empty();
        int lim = Math.min(3, ports.size());
        for (int i = 0; i < lim; i++) {
            PortBinding b = ports.get(i);
            if (i > 0) joined.append(Component.translatable("tooltip.biocomputer_maid_bridge.factory_card.list_sep"));
            joined.append(Component.literal(b.code() + ":")).append(summarizeEntriesShort(b.items()));
        }
        if (ports.size() > 3) joined.append(Component.literal("…"));
        return joined;
    }

    // ==================== 序列化 / 反序列化（向下兼容旧卡） ====================

    public static final int MAX_PORTS_PER_SIDE = 16;
    public static final int MAX_ITEMS_PER_PORT = 8;
    public static final int MAX_FORMULA_ENTRIES = 16;
    public static final int MAX_STRING_LEN = 64;
    public static final int MAX_CODE_LEN = 8;
    public static final int MAX_ITEM_COUNT = 1024;
    public static final double MAX_PORT_DISTANCE_SQR = 64.0 * 64.0;

    public static ContractSpec readSpec(ItemStack stack, HolderLookup.Provider registries) {
        CompoundTag root = readRoot(stack);
        return readSpecFromRoot(root, registries);
    }

    public static ContractSpec readSpecFromRoot(CompoundTag root, HolderLookup.Provider registries) {
        ResourceLocation dim = root.contains(TAG_DIM, Tag.TAG_STRING) ? ResourceLocation.tryParse(root.getString(TAG_DIM)) : null;
        UUID netId = root.hasUUID(TAG_NETWORK_ID) ? root.getUUID(TAG_NETWORK_ID) : null;
        String frog = clampString(root.getString(TAG_FROG_ADDRESS), MAX_STRING_LEN);
        String label = clampString(root.getString(TAG_LABEL), MAX_STRING_LEN);

        List<PortBinding> inputs = new ArrayList<>();
        List<PortBinding> outputs = new ArrayList<>();

        if (root.contains(TAG_INPUT_PORTS, Tag.TAG_LIST) || root.contains(TAG_OUTPUT_PORTS, Tag.TAG_LIST)) {
            ListTag inArr = root.getList(TAG_INPUT_PORTS, Tag.TAG_COMPOUND);
            int inLim = Math.min(inArr.size(), MAX_PORTS_PER_SIDE);
            for (int i = 0; i < inLim; i++) {
                PortBinding b = readPortBinding(inArr.getCompound(i), registries, "A");
                if (b != null) inputs.add(b);
            }
            ListTag outArr = root.getList(TAG_OUTPUT_PORTS, Tag.TAG_COMPOUND);
            int outLim = Math.min(outArr.size(), MAX_PORTS_PER_SIDE);
            for (int i = 0; i < outLim; i++) {
                PortBinding b = readPortBinding(outArr.getCompound(i), registries, "X");
                if (b != null) outputs.add(b);
            }
        } else {
            // 兼容旧版单输入/单输出卡片
            if (root.contains(TAG_INPUT_POS, Tag.TAG_LONG)) {
                BlockPos inPos = BlockPos.of(root.getLong(TAG_INPUT_POS));
                List<PortItemEntry> legacyIn = new ArrayList<>();
                ListTag inList = root.getList(TAG_INPUT_ITEMS, Tag.TAG_COMPOUND);
                int lim = Math.min(inList.size(), MAX_ITEMS_PER_PORT);
                for (int i = 0; i < lim; i++) {
                    ItemStack st = ItemStack.parseOptional(registries, inList.getCompound(i));
                    if (!st.isEmpty()) legacyIn.add(new PortItemEntry(st, clampCount(st.getCount()), false));
                }
                inputs.add(new PortBinding("A", inPos, ensureNonEmptyPlaceholder(legacyIn)));
            }
            if (root.contains(TAG_OUTPUT_POS, Tag.TAG_LONG)) {
                BlockPos outPos = BlockPos.of(root.getLong(TAG_OUTPUT_POS));
                List<PortItemEntry> legacyOut = new ArrayList<>();
                if (root.contains(TAG_OUTPUT_ITEM, Tag.TAG_COMPOUND)) {
                    ItemStack outItem = ItemStack.parseOptional(registries, root.getCompound(TAG_OUTPUT_ITEM));
                    int outCnt = clampCount(root.getInt(TAG_OUTPUT_COUNT));
                    if (!outItem.isEmpty()) legacyOut.add(new PortItemEntry(outItem, outCnt, false));
                }
                outputs.add(new PortBinding("X", outPos, ensureNonEmptyPlaceholder(legacyOut)));
            }
        }

        List<FormulaEntry> fIn = readFormulaList(root.getList(TAG_FORMULA_IN, Tag.TAG_COMPOUND), registries);
        List<FormulaEntry> fOut = readFormulaList(root.getList(TAG_FORMULA_OUT, Tag.TAG_COMPOUND), registries);

        return new ContractSpec(dim, inputs, outputs, fIn, fOut, netId, frog, label);
    }

    /**
     * 服务端防篡改合并：
     * - 强制保留服务端原已物理绑定的 dimension、networkId 与端口坐标集合；
     * - 仅允许客户端在已存在端口上编辑代号/物品配比/可复用标记，或删除端口，严禁 C2S 新增或改写端口 BlockPos 与 Create NetworkId。
     */
    public static ContractSpec mergeClientEditedSpec(ContractSpec existing, ContractSpec incoming) {
        List<PortBinding> mergedInputs = mergeClientPorts(existing.inputPorts(), incoming.inputPorts(), "A");
        List<PortBinding> mergedOutputs = mergeClientPorts(existing.outputPorts(), incoming.outputPorts(), "X");
        String label = clampString(incoming.label(), MAX_STRING_LEN);
        String frog = clampString(incoming.frogAddress(), MAX_STRING_LEN);
        return new ContractSpec(
            existing.dimension(),
            mergedInputs,
            mergedOutputs,
            incoming.formulaInputs(),
            incoming.formulaOutputs(),
            existing.networkId(),
            frog,
            label
        );
    }

    private static List<PortBinding> mergeClientPorts(List<PortBinding> existingPorts, List<PortBinding> incomingPorts, String fallbackCode) {
        if (existingPorts.isEmpty()) return List.of();
        Set<BlockPos> allowedPos = new HashSet<>();
        for (PortBinding b : existingPorts) {
            allowedPos.add(b.pos().immutable());
        }
        Set<BlockPos> seen = new HashSet<>();
        List<PortBinding> out = new ArrayList<>();
        for (PortBinding b : incomingPorts) {
            BlockPos p = b.pos().immutable();
            if (!allowedPos.contains(p) || !seen.add(p)) continue;
            String code = clampString(b.code(), MAX_CODE_LEN);
            if (code.isBlank()) code = fallbackCode;
            List<PortItemEntry> cleanItems = new ArrayList<>();
            int lim = Math.min(b.items().size(), MAX_ITEMS_PER_PORT);
            for (int i = 0; i < lim; i++) {
                PortItemEntry e = b.items().get(i);
                cleanItems.add(new PortItemEntry(e.stack(), clampCount(e.count()), e.reusable()));
            }
            out.add(new PortBinding(code, p, ensureNonEmptyPlaceholder(cleanItems)));
            if (out.size() >= MAX_PORTS_PER_SIDE) break;
        }
        return out;
    }

    /**
     * 校验端口坐标是否在休息站合法作用范围内（落在工作区内，或同维度距休息站 ≤ 64 格）。
     */
    public static boolean isPortWithinStationRange(
        com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity station,
        @Nullable BlockPos portPos
    ) {
        if (station == null || portPos == null) return false;
        if (com.lingsan1225.maiddispatch.workspace.WorkspaceBox.containsAny(station.getWorkspaceBoxes(), portPos)) {
            return true;
        }
        return portPos.distSqr(station.getBlockPos()) <= MAX_PORT_DISTANCE_SQR;
    }

    private static String clampString(@Nullable String s, int maxLen) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static int clampCount(int count) {
        return Math.max(1, Math.min(MAX_ITEM_COUNT, count));
    }

    public static void saveSpec(ItemStack card, HolderLookup.Provider registries, ContractSpec spec) {
        CompoundTag root = toRootTag(spec, registries);
        writeRoot(card, root);
    }

    public static CompoundTag toRootTag(ContractSpec spec, HolderLookup.Provider registries) {
        CompoundTag root = new CompoundTag();
        if (spec.dimension() != null) root.putString(TAG_DIM, spec.dimension().toString());
        if (spec.label() != null && !spec.label().isBlank()) root.putString(TAG_LABEL, spec.label().trim());
        if (spec.networkId() != null) root.putUUID(TAG_NETWORK_ID, spec.networkId());
        if (spec.frogAddress() != null && !spec.frogAddress().isBlank()) root.putString(TAG_FROG_ADDRESS, spec.frogAddress().trim());

        ListTag inArr = new ListTag();
        for (PortBinding b : spec.inputPorts()) {
            inArr.add(writePortBinding(b, registries));
        }
        root.put(TAG_INPUT_PORTS, inArr);

        ListTag outArr = new ListTag();
        for (PortBinding b : spec.outputPorts()) {
            outArr.add(writePortBinding(b, registries));
        }
        root.put(TAG_OUTPUT_PORTS, outArr);

        root.put(TAG_FORMULA_IN, writeFormulaList(spec.formulaInputs(), registries));
        root.put(TAG_FORMULA_OUT, writeFormulaList(spec.formulaOutputs(), registries));
        return root;
    }

    /** 供服务端直接接收剪贴板编辑同步后的根 NBT */
    public static void writeRawRootTag(ItemStack card, CompoundTag root) {
        writeRoot(card, root.copy());
    }

    /** 兼容既有测试工具签名 */
    public static void writeContract(
        ItemStack card,
        HolderLookup.Provider registries,
        ResourceLocation dim,
        @Nullable BlockPos inputPos,
        @Nullable BlockPos outputPos,
        ItemStack outputItem,
        int outputCount,
        List<ItemStack> inputItems,
        @Nullable UUID networkId,
        String frogAddress
    ) {
        List<PortBinding> inputs = new ArrayList<>();
        if (inputPos != null) {
            List<PortItemEntry> entries = new ArrayList<>();
            if (inputItems != null) {
                for (ItemStack st : inputItems) {
                    if (!st.isEmpty()) entries.add(new PortItemEntry(st, st.getCount(), false));
                }
            }
            inputs.add(new PortBinding("A", inputPos, ensureNonEmptyPlaceholder(entries)));
        }
        List<PortBinding> outputs = new ArrayList<>();
        if (outputPos != null) {
            List<PortItemEntry> entries = new ArrayList<>();
            if (!outputItem.isEmpty()) {
                entries.add(new PortItemEntry(outputItem, Math.max(1, outputCount), false));
            }
            outputs.add(new PortBinding("X", outputPos, ensureNonEmptyPlaceholder(entries)));
        }
        saveSpec(card, registries, new ContractSpec(dim, inputs, outputs, List.of(), List.of(), networkId, frogAddress, ""));
    }

    // ==================== 内部辅助 ====================

    private static String allocateNextCode(List<PortBinding> inputs, List<PortBinding> outputs, boolean isOutput) {
        Set<String> used = new HashSet<>();
        for (PortBinding b : inputs) used.add(b.code());
        for (PortBinding b : outputs) used.add(b.code());
        String[] order = isOutput ? OUTPUT_CODE_ORDER : INPUT_CODE_ORDER;
        for (String c : order) {
            if (!used.contains(c)) return c;
        }
        int n = 1;
        while (true) {
            String cand = (isOutput ? "O" : "I") + n;
            if (!used.contains(cand)) return cand;
            n++;
        }
    }

    private static int findPortIndexByPos(List<PortBinding> list, BlockPos pos) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).pos().equals(pos)) return i;
        }
        return -1;
    }

    private static List<PortItemEntry> ensureNonEmptyPlaceholder(List<PortItemEntry> list) {
        if (list == null || list.isEmpty()) {
            return List.of(new PortItemEntry(ItemStack.EMPTY, 1, false));
        }
        return list;
    }

    private static List<PortItemEntry> buildInputSnapshotEntries(IItemHandler handler) {
        List<PortItemEntry> out = new ArrayList<>();
        for (ItemStack st : snapshotMergedItems(handler)) {
            if (!st.isEmpty()) {
                out.add(new PortItemEntry(st, st.getCount(), false));
            }
        }
        return out;
    }

    private static List<PortItemEntry> buildOutputSnapshotEntries(ItemStack offhand, IItemHandler handler) {
        List<PortItemEntry> out = new ArrayList<>();
        if (!offhand.isEmpty() && !(offhand.getItem() instanceof FactoryContractCardItem)) {
            out.add(new PortItemEntry(offhand, offhand.getCount(), false));
            return out;
        }
        for (ItemStack st : snapshotMergedItems(handler)) {
            if (!st.isEmpty()) {
                out.add(new PortItemEntry(st, st.getCount(), false));
            }
        }
        return out;
    }

    private static Component summarizeEntries(List<PortItemEntry> entries) {
        MutableComponent joined = Component.empty();
        int added = 0;
        for (PortItemEntry e : entries) {
            if (!e.hasItem()) continue;
            if (added > 0) {
                joined.append(Component.translatable("tooltip.biocomputer_maid_bridge.factory_card.list_sep"));
            }
            joined.append(e.reusable()
                ? Component.translatable("message.biocomputer_maid_bridge.factory_card.entry_reusable", e.stack().getHoverName())
                : Component.translatable("message.biocomputer_maid_bridge.factory_card.entry_count", e.stack().getHoverName(), e.count()));
            added++;
        }
        return added == 0
            ? Component.translatable("message.biocomputer_maid_bridge.factory_card.no_items")
            : joined;
    }

    private static Component summarizeEntriesShort(List<PortItemEntry> entries) {
        for (PortItemEntry e : entries) {
            if (e.hasItem()) {
                boolean more = entries.size() > 1;
                if (e.reusable()) {
                    return Component.translatable(more
                        ? "tooltip.biocomputer_maid_bridge.factory_card.entry_reusable_more"
                        : "tooltip.biocomputer_maid_bridge.factory_card.entry_reusable", e.stack().getHoverName());
                }
                return Component.translatable(more
                    ? "tooltip.biocomputer_maid_bridge.factory_card.entry_count_more"
                    : "tooltip.biocomputer_maid_bridge.factory_card.entry_count", e.stack().getHoverName(), e.count());
            }
        }
        return Component.translatable("tooltip.biocomputer_maid_bridge.factory_card.port_empty");
    }

    @Nullable
    private static PortBinding readPortBinding(CompoundTag ct, HolderLookup.Provider registries, String fallbackCode) {
        if (!ct.contains("Pos", Tag.TAG_LONG)) return null;
        String code = clampString(ct.getString("Code"), MAX_CODE_LEN);
        if (code.isBlank()) code = fallbackCode;
        BlockPos pos = BlockPos.of(ct.getLong("Pos"));
        List<PortItemEntry> items = new ArrayList<>();
        ListTag arr = ct.getList("Items", Tag.TAG_COMPOUND);
        int lim = Math.min(arr.size(), MAX_ITEMS_PER_PORT);
        for (int i = 0; i < lim; i++) {
            CompoundTag it = arr.getCompound(i);
            ItemStack st = it.contains("Stack", Tag.TAG_COMPOUND)
                ? ItemStack.parseOptional(registries, it.getCompound("Stack"))
                : ItemStack.EMPTY;
            int cnt = clampCount(it.getInt("Count"));
            boolean reusable = it.getBoolean("Reusable");
            items.add(new PortItemEntry(st, cnt, reusable));
        }
        return new PortBinding(code, pos, ensureNonEmptyPlaceholder(items));
    }

    private static CompoundTag writePortBinding(PortBinding b, HolderLookup.Provider registries) {
        CompoundTag ct = new CompoundTag();
        ct.putString("Code", b.code());
        ct.putLong("Pos", b.pos().asLong());
        ListTag arr = new ListTag();
        for (PortItemEntry e : ensureNonEmptyPlaceholder(b.items())) {
            CompoundTag it = new CompoundTag();
            if (e.hasItem()) {
                Tag saved = e.stack().copyWithCount(1).saveOptional(registries);
                if (saved instanceof CompoundTag stTag) it.put("Stack", stTag);
            }
            it.putInt("Count", e.count());
            if (e.reusable()) it.putBoolean("Reusable", true);
            arr.add(it);
        }
        ct.put("Items", arr);
        return ct;
    }

    private static List<FormulaEntry> readFormulaList(ListTag arr, HolderLookup.Provider registries) {
        List<FormulaEntry> out = new ArrayList<>();
        int lim = Math.min(arr.size(), MAX_FORMULA_ENTRIES);
        for (int i = 0; i < lim; i++) {
            CompoundTag ct = arr.getCompound(i);
            ItemStack st = ct.contains("Stack", Tag.TAG_COMPOUND)
                ? ItemStack.parseOptional(registries, ct.getCompound("Stack"))
                : ItemStack.EMPTY;
            int cnt = clampCount(ct.getInt("Count"));
            if (!st.isEmpty()) out.add(new FormulaEntry(st, cnt));
        }
        return out;
    }

    private static ListTag writeFormulaList(List<FormulaEntry> list, HolderLookup.Provider registries) {
        ListTag arr = new ListTag();
        if (list == null) return arr;
        for (FormulaEntry e : list) {
            if (e.stack().isEmpty()) continue;
            CompoundTag ct = new CompoundTag();
            Tag saved = e.stack().copyWithCount(1).saveOptional(registries);
            if (saved instanceof CompoundTag stTag) {
                ct.put("Stack", stTag);
                ct.putInt("Count", e.count());
                arr.add(ct);
            }
        }
        return arr;
    }

    public static CompoundTag readRoot(ItemStack stack) {
        CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
        if (cd == null) return new CompoundTag();
        CompoundTag full = cd.copyTag();
        return full.contains(TAG_ROOT, Tag.TAG_COMPOUND) ? full.getCompound(TAG_ROOT).copy() : new CompoundTag();
    }

    private static void writeRoot(ItemStack stack, CompoundTag root) {
        CustomData.update(DataComponents.CUSTOM_DATA, stack, tag -> tag.put(TAG_ROOT, root));
    }

    private static List<ItemStack> snapshotMergedItems(IItemHandler handler) {
        Map<String, ItemStack> merged = new LinkedHashMap<>();
        for (int i = 0; i < handler.getSlots(); i++) {
            ItemStack st = handler.getStackInSlot(i);
            if (st.isEmpty()) continue;
            String key = st.getItem().toString();
            ItemStack existing = merged.get(key);
            if (existing == null) {
                merged.put(key, st.copy());
            } else if (ItemStack.isSameItemSameComponents(existing, st)) {
                existing.grow(st.getCount());
            } else {
                merged.put(key + "#" + i, st.copy());
            }
        }
        return new ArrayList<>(merged.values());
    }
}
