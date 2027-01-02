package com.lingsan1225.maiddispatch.phone;

import com.lingsan1225.maiddispatch.util.BridgeSounds;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlock;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.compat.biotech.BiotechCompat;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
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
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 许愿终端（Progravity OS）：
 * - 普通右键空气或无功能方块（无 GUI 且无右键触发效果）：打开 Progravity OS 大屏界面；
 * - 普通右键有功能方块（箱子/熔炉/拉杆/门/休息站/能工智人等）：由原版交互优先触发方块功能或打开方块 GUI；
 * - 潜行右键女仆休息站（任意子格）或能工智人（或其上部腔体）：加为/切换好友联系人，播放村民“哼~”确认音；
 * - 潜行右键其他任意方块（无功能或除休息站/能工智人外的有功能方块）：两点框选区域并保存端点，不打开任何 GUI，
 *   选区闭合时自动执行贵重方块扫描，命中容器/机械/休息站/能工智人/床/随身工坊立即弹出警告弹窗。
 */
public class ProgravityPhoneItem extends Item {
    public static final int MAX_CONTACT_ALIAS_LENGTH = 32;
    /** 默认联系人别名 ASCII 规范前缀（展示层按客户端语言翻译） */
    public static final String DEFAULT_STATION_ALIAS_PREFIX = "station#";
    public static final String DEFAULT_BIOCOMPUTER_ALIAS_PREFIX = "biocomputer#";
    private static final Pattern DEFAULT_STATION_ALIAS_PATTERN = Pattern.compile("^station#(\\d+)$");
    private static final Pattern DEFAULT_BIOCOMPUTER_ALIAS_PATTERN = Pattern.compile("^biocomputer#(\\d+)$");

    private static final String TAG_ROOT = "ProgravityOS";
    private static final String TAG_CONTACTS = "Contacts";
    private static final String TAG_ACTIVE_IDX = "ActiveIdx";
    private static final String TAG_SELECT_MODE = "SelectMode";
    private static final String TAG_SEL_DIM = "SelDim";
    private static final String TAG_SEL_A = "SelA";
    private static final String TAG_SEL_B = "SelB";
    private static final String TAG_HAS_A = "HasA";
    private static final String TAG_HAS_B = "HasB";
    private static final String TAG_PRECIOUS_OK = "PreciousOk";

    public enum ContactKind {
        BIOCOMPUTER("biocomputer"),
        STATION("station");

        private final String serializedName;

        ContactKind(String serializedName) {
            this.serializedName = serializedName;
        }

        public String getSerializedName() {
            return serializedName;
        }

        public static ContactKind fromSerializedName(@Nullable String raw) {
            if (raw != null && "station".equalsIgnoreCase(raw.trim())) {
                return STATION;
            }
            return BIOCOMPUTER;
        }
    }

    public record ContactEntry(ResourceLocation dimension, BlockPos pos, String alias, ContactKind kind) {
        public ContactEntry {
            dimension = dimension == null ? Level.OVERWORLD.location() : dimension;
            pos = pos == null ? BlockPos.ZERO : pos.immutable();
            alias = alias == null ? "" : alias;
            kind = kind == null ? ContactKind.BIOCOMPUTER : kind;
        }

        /** 向后兼容旧 3 参数构造器，默认 BIOCOMPUTER。 */
        public ContactEntry(ResourceLocation dimension, BlockPos pos, String alias) {
            this(dimension, pos, alias, ContactKind.BIOCOMPUTER);
        }

        public boolean isStation() {
            return kind == ContactKind.STATION;
        }

        public boolean isBiocomputer() {
            return kind == ContactKind.BIOCOMPUTER;
        }

        /** 统一联系人键：休息站返回 station:<dim>@<posLong>，能工智人返回 <dim>@<posLong>。 */
        public String contactKey() {
            return PhoneWishData.contactKey(kind, dimension, pos);
        }

        /** 兼容既有调用方。 */
        public String computerKey() {
            return contactKey();
        }

        public String coordText() {
            return pos.getX() + ", " + pos.getY() + ", " + pos.getZ();
        }
    }

    public ProgravityPhoneItem(Properties properties) {
        super(properties.stacksTo(1));
    }

    // ==================== 交互逻辑 ====================

    @Override
    public InteractionResult useOn(UseOnContext ctx) {
        Level level = ctx.getLevel();
        Player player = ctx.getPlayer();
        if (player == null) return InteractionResult.PASS;

        ItemStack stack = ctx.getItemInHand();
        BlockPos clicked = ctx.getClickedPos();
        boolean sneaking = player.isSecondaryUseActive() || player.isShiftKeyDown();

        if (sneaking) {
            // 1. 潜行右键女仆休息站或能工智人 → 绑定/切换联系人，不进入框选、不打开 GUI
            if (isBindableTargetBlock(level, clicked)) {
                if (!level.isClientSide && player instanceof ServerPlayer sp && level instanceof ServerLevel sl) {
                    tryBindContactAt(sp, sl, stack, clicked);
                }
                return InteractionResult.sidedSuccess(level.isClientSide);
            }

            // 2. 潜行右键其他任意方块（无功能方块或除休息站/能工智人外的有功能方块）→ 标定选区点 A / B，不打开任何 GUI
            if (!level.isClientSide && player instanceof ServerPlayer sp && level instanceof ServerLevel sl) {
                handleSelectionClick(sp, sl, stack, clicked);
                PhoneSyncPayloads.sendFullPhoneSnapshot(sp, false);
            }
            return InteractionResult.sidedSuccess(level.isClientSide);
        }

        // 3. 非潜行普通右键走到 useOn，说明目标方块无 GUI 也无右键触发效果（原版已先尝试方块交互且返回 PASS）→ 打开许愿终端 GUI
        if (!level.isClientSide && player instanceof ServerPlayer sp) {
            openPhoneMenu(sp);
        }
        return InteractionResult.sidedSuccess(level.isClientSide);
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        // 潜行右键空气不误弹 GUI，避免框选时点偏打断操作
        if (player.isSecondaryUseActive() || player.isShiftKeyDown()) {
            return InteractionResultHolder.pass(stack);
        }
        if (!level.isClientSide && player instanceof ServerPlayer sp) {
            openPhoneMenu(sp);
        }
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide);
    }

    /**
     * 判断给定坐标是否为许愿终端支持潜行绑定的目标方块（女仆休息站任意子格，或能工智人本体/上部腔体）。
     */
    public static boolean isBindableTargetBlock(Level level, BlockPos clicked) {
        return findRestStationMasterPos(level, clicked) != null || findBiocomputerPos(level, clicked) != null;
    }

    /**
     * 服务端执行潜行绑定联系人逻辑；命中休息站或能工智人时完成绑定并返回 true。
     */
    public static boolean tryBindContactAt(ServerPlayer sp, ServerLevel sl, ItemStack stack, BlockPos clicked) {
        BlockPos stationMasterPos = findRestStationMasterPos(sl, clicked);
        if (stationMasterPos != null) {
            if (sl.getBlockEntity(stationMasterPos) instanceof MaidRestStationBlockEntity station) {
                if (!station.canOperatorAccess(sp.getUUID())) {
                    BridgeSounds.playFail(sp);
                    sp.displayClientMessage(Component.translatable("message.biocomputer_maid_bridge.no_permission"), true);
                    return true;
                }
                ResourceLocation dim = sl.dimension().location();
                boolean added = addOrSelectContact(stack, dim, stationMasterPos, ContactKind.STATION, station.getStationName());
                PhoneWishData.get(sl).registerOwner(PhoneWishData.stationKey(dim, stationMasterPos), sp.getUUID());
                BridgeSounds.playSuccess(sp);
                sp.displayClientMessage(Component.translatable(
                    added ? "message.biocomputer_maid_bridge.phone_station_added" : "message.biocomputer_maid_bridge.phone_station_selected",
                    StationNames.displayComponent(station.getStationName()),
                    stationMasterPos.getX() + "," + stationMasterPos.getY() + "," + stationMasterPos.getZ()
                ), true);
                PhoneSyncPayloads.sendFullPhoneSnapshot(sp, false);
            }
            return true;
        }

        BlockPos computerPos = findBiocomputerPos(sl, clicked);
        if (computerPos != null) {
            ResourceLocation dim = sl.dimension().location();
            boolean added = addOrSelectContact(stack, dim, computerPos, ContactKind.BIOCOMPUTER, null);
            PhoneWishData.get(sl).registerOwner(PhoneWishData.computerKey(dim, computerPos), sp.getUUID());
            BridgeSounds.playSuccess(sp);
            sp.displayClientMessage(Component.translatable(
                added ? "message.biocomputer_maid_bridge.phone_friend_added" : "message.biocomputer_maid_bridge.phone_friend_selected",
                computerPos.getX() + "," + computerPos.getY() + "," + computerPos.getZ()
            ), true);
            PhoneSyncPayloads.sendFullPhoneSnapshot(sp, false);
            return true;
        }
        return false;
    }

    public static void openPhoneMenu(ServerPlayer sp) {
        PhoneSyncPayloads.sendFullPhoneSnapshot(sp, false);
        sp.openMenu(
            new SimpleMenuProvider(
                (id, inv, p) -> new ProgravityPhoneMenu(id, inv),
                Component.translatable("gui.biocomputer_maid_bridge.phone_title")
            ),
            buf -> {}
        );
        PhoneSyncPayloads.sendFullPhoneSnapshot(sp, false);
    }

    @Nullable
    private static BlockPos findRestStationMasterPos(Level level, BlockPos clicked) {
        BlockState state = level.getBlockState(clicked);
        if (state.getBlock() instanceof MaidRestStationBlock) {
            return MaidRestStationBlock.getMasterPos(clicked, state);
        }
        return null;
    }

    @Nullable
    private static BlockPos findBiocomputerPos(Level level, BlockPos clicked) {
        return BiotechCompat.findBiocomputerPos(level, clicked);
    }

    public static void handleSelectionClick(ServerPlayer sp, ServerLevel sl, ItemStack phone, BlockPos clicked) {
        ResourceLocation curDim = sl.dimension().location();
        ResourceLocation oldDim = getSelectionDim(phone);
        boolean hasA = hasSelectionPosA(phone);
        boolean hasB = hasSelectionPosB(phone);

        if (!hasA || hasB || oldDim == null || !oldDim.equals(curDim)) {
            // 开始新选区，记录起点 A
            setSelectionPosA(phone, curDim, clicked);
            BridgeSounds.playPersonal(sp, SoundEvents.UI_BUTTON_CLICK, SoundSource.PLAYERS, 0.7F, 1.35F);
            sp.displayClientMessage(Component.translatable(
                "message.biocomputer_maid_bridge.sel_point_a",
                clicked.getX(), clicked.getY(), clicked.getZ()
            ), true);
            return;
        }

        // 已有点 A，检查体积上限后闭合选区
        BlockPos posA = getSelectionPosA(phone);
        if (posA == null) {
            setSelectionPosA(phone, curDim, clicked);
            return;
        }
        int sx = Math.abs(clicked.getX() - posA.getX()) + 1;
        int sy = Math.abs(clicked.getY() - posA.getY()) + 1;
        int sz = Math.abs(clicked.getZ() - posA.getZ()) + 1;
        long vol = (long) sx * sy * sz;
        if (sx > 32 || sy > 32 || sz > 32 || vol > PreciousBlockScanner.MAX_SCAN_VOLUME) {
            sp.displayClientMessage(Component.translatable("message.biocomputer_maid_bridge.sel_too_large"), true);
            BridgeSounds.playFail(sp);
            return;
        }

        setSelectionPosB(phone, clicked);

        BlockPos minPos = new BlockPos(Math.min(posA.getX(), clicked.getX()), Math.min(posA.getY(), clicked.getY()), Math.min(posA.getZ(), clicked.getZ()));
        BlockPos maxPos = new BlockPos(Math.max(posA.getX(), clicked.getX()), Math.max(posA.getY(), clicked.getY()), Math.max(posA.getZ(), clicked.getZ()));

        // 自动执行贵重方块扫描！
        Map<String, Integer> precious = PreciousBlockScanner.scan(sl, minPos, maxPos);
        if (!precious.isEmpty()) {
            setPreciousConfirmed(phone, false);
            BridgeSounds.playFail(sp);
            PacketDistributor.sendToPlayer(sp, new PhoneSyncPayloads.PreciousWarningPayload(
                minPos, maxPos, PhoneSyncPayloads.toSummaryTag(precious)
            ));
        } else {
            setPreciousConfirmed(phone, true);
            BridgeSounds.playPersonal(sp, SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.PLAYERS, 0.55F, 1.35F);
            sp.displayClientMessage(Component.translatable(
                "message.biocomputer_maid_bridge.sel_complete",
                sx, sy, sz, vol
            ), true);
        }
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        List<ContactEntry> contacts = getContacts(stack);
        boolean hasBiotech = ModCompat.isBiotechLoaded();
        tooltip.add(Component.translatable(hasBiotech
            ? "tooltip.biocomputer_maid_bridge.phone_os"
            : "tooltip.biocomputer_maid_bridge.phone_os_standalone").withStyle(ChatFormatting.AQUA));
        tooltip.add(Component.translatable("tooltip.biocomputer_maid_bridge.phone_friends", contacts.size()).withStyle(ChatFormatting.GRAY));
        if (hasCompleteSelection(stack)) {
            BlockPos a = getSelectionPosA(stack);
            BlockPos b = getSelectionPosB(stack);
            if (a != null && b != null) {
                int sx = Math.abs(b.getX() - a.getX()) + 1;
                int sy = Math.abs(b.getY() - a.getY()) + 1;
                int sz = Math.abs(b.getZ() - a.getZ()) + 1;
                tooltip.add(Component.translatable("tooltip.biocomputer_maid_bridge.phone_selection", sx, sy, sz)
                    .withStyle(isPreciousConfirmed(stack) ? ChatFormatting.GREEN : ChatFormatting.GOLD));
            }
        }
        tooltip.add(Component.translatable(hasBiotech
            ? "tooltip.biocomputer_maid_bridge.phone_hint_bind"
            : "tooltip.biocomputer_maid_bridge.phone_hint_bind_standalone").withStyle(ChatFormatting.DARK_GRAY));
        tooltip.add(Component.translatable("tooltip.biocomputer_maid_bridge.phone_hint_sel").withStyle(ChatFormatting.DARK_GRAY));
    }

    // ==================== CustomData NBT 读写工具 ====================

    private static CompoundTag readRoot(ItemStack stack) {
        CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
        if (cd == null) return new CompoundTag();
        CompoundTag full = cd.copyTag();
        return full.contains(TAG_ROOT, Tag.TAG_COMPOUND) ? full.getCompound(TAG_ROOT) : new CompoundTag();
    }

    private static void writeRoot(ItemStack stack, CompoundTag root) {
        CustomData.update(DataComponents.CUSTOM_DATA, stack, tag -> tag.put(TAG_ROOT, root));
    }

    public static List<ContactEntry> getContacts(ItemStack stack) {
        CompoundTag root = readRoot(stack);
        ListTag list = root.getList(TAG_CONTACTS, Tag.TAG_COMPOUND);
        List<ContactEntry> out = new ArrayList<>();
        int stationSeq = 0;
        int biocomputerSeq = 0;
        for (int i = 0; i < list.size(); i++) {
            CompoundTag ct = list.getCompound(i);
            ResourceLocation dim = ResourceLocation.tryParse(ct.getString("Dim"));
            if (dim == null) dim = Level.OVERWORLD.location();
            BlockPos pos = BlockPos.of(ct.getLong("Pos"));
            ContactKind kind = ct.contains("Kind", Tag.TAG_STRING)
                ? ContactKind.fromSerializedName(ct.getString("Kind"))
                : ContactKind.BIOCOMPUTER;
            if (kind == ContactKind.STATION) stationSeq++;
            else biocomputerSeq++;
            String alias = ct.getString("Alias");
            if (alias.isBlank()) {
                alias = (kind == ContactKind.STATION
                    ? (DEFAULT_STATION_ALIAS_PREFIX + stationSeq)
                    : (DEFAULT_BIOCOMPUTER_ALIAS_PREFIX + biocomputerSeq));
            }
            out.add(new ContactEntry(dim, pos, alias, kind));
        }
        return out;
    }

    public static int getActiveContactIndex(ItemStack stack) {
        CompoundTag root = readRoot(stack);
        List<ContactEntry> list = getContacts(stack);
        if (list.isEmpty()) return -1;
        int idx = root.getInt(TAG_ACTIVE_IDX);
        return Math.max(0, Math.min(idx, list.size() - 1));
    }

    public static void setActiveContactIndex(ItemStack stack, int idx) {
        CompoundTag root = readRoot(stack);
        root.putInt(TAG_ACTIVE_IDX, Math.max(0, idx));
        writeRoot(stack, root);
    }

    public static boolean addOrSelectContact(ItemStack stack, ResourceLocation dim, BlockPos pos) {
        return addOrSelectContact(stack, dim, pos, ContactKind.BIOCOMPUTER, null);
    }

    public static String sanitizeAlias(@Nullable String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (trimmed.length() > MAX_CONTACT_ALIAS_LENGTH) {
            trimmed = trimmed.substring(0, MAX_CONTACT_ALIAS_LENGTH);
        }
        return trimmed;
    }

    public static boolean isDefaultAliasToken(@Nullable ContactKind kind, @Nullable String rawAlias) {
        if (rawAlias == null || rawAlias.isBlank()) return false;
        String trimmed = rawAlias.trim();
        return kind == ContactKind.STATION
            ? DEFAULT_STATION_ALIAS_PATTERN.matcher(trimmed).matches()
            : DEFAULT_BIOCOMPUTER_ALIAS_PATTERN.matcher(trimmed).matches();
    }

    /**
     * 将存储的联系人别名转换为面向玩家的本地化组件：
     * - ASCII 规范 token（station#N / biocomputer#N）映射为对应翻译键；
     * - 休息站名称复用 {@link StationNames#displayComponent(String)} 处理规范默认站名；
     * - 历史自定义别名原样保留。
     */
    public static Component displayAliasComponent(@Nullable ContactKind kind, @Nullable String rawAlias) {
        if (rawAlias == null || rawAlias.isBlank()) {
            return Component.empty();
        }
        String trimmed = rawAlias.trim();
        if (kind == ContactKind.STATION) {
            Matcher m = DEFAULT_STATION_ALIAS_PATTERN.matcher(trimmed);
            if (m.matches()) {
                return Component.translatable("gui.biocomputer_maid_bridge.phone.default_alias.station", m.group(1));
            }
            return StationNames.displayComponent(trimmed);
        }
        Matcher m = DEFAULT_BIOCOMPUTER_ALIAS_PATTERN.matcher(trimmed);
        if (m.matches()) {
            return Component.translatable("gui.biocomputer_maid_bridge.phone.default_alias.biocomputer", m.group(1));
        }
        return Component.literal(trimmed);
    }

    public static String displayAliasString(@Nullable ContactKind kind, @Nullable String rawAlias) {
        return displayAliasComponent(kind, rawAlias).getString();
    }

    public static boolean addOrSelectContact(
        ItemStack stack,
        ResourceLocation dim,
        BlockPos pos,
        ContactKind kind,
        @Nullable String preferredAlias
    ) {
        CompoundTag root = readRoot(stack);
        ListTag list = root.getList(TAG_CONTACTS, Tag.TAG_COMPOUND);
        ContactKind resolvedKind = kind == null ? ContactKind.BIOCOMPUTER : kind;
        String dimStr = dim.toString();
        long posLong = pos.asLong();

        for (int i = 0; i < list.size(); i++) {
            CompoundTag ct = list.getCompound(i);
            ContactKind existingKind = ct.contains("Kind", Tag.TAG_STRING)
                ? ContactKind.fromSerializedName(ct.getString("Kind"))
                : ContactKind.BIOCOMPUTER;
            if (existingKind == resolvedKind && dimStr.equals(ct.getString("Dim")) && ct.getLong("Pos") == posLong) {
                if (resolvedKind == ContactKind.STATION) {
                    String refreshed = sanitizeAlias(preferredAlias);
                    if (!refreshed.isBlank()) {
                        ct.putString("Alias", refreshed);
                        root.put(TAG_CONTACTS, list);
                    }
                }
                root.putInt(TAG_ACTIVE_IDX, i);
                writeRoot(stack, root);
                return false;
            }
        }

        // 联系人总数硬上限（防恶意绑定超量联系人拖慢同步或膨胀包体）
        if (list.size() >= 64) {
            return false;
        }

        String alias = sanitizeAlias(preferredAlias);
        if (alias.isBlank()) {
            String prefix = resolvedKind == ContactKind.STATION
                ? DEFAULT_STATION_ALIAS_PREFIX
                : DEFAULT_BIOCOMPUTER_ALIAS_PREFIX;
            java.util.Set<String> usedAliases = new java.util.HashSet<>();
            for (int i = 0; i < list.size(); i++) {
                CompoundTag ct = list.getCompound(i);
                ContactKind existingKind = ct.contains("Kind", Tag.TAG_STRING)
                    ? ContactKind.fromSerializedName(ct.getString("Kind"))
                    : ContactKind.BIOCOMPUTER;
                if (existingKind == resolvedKind) {
                    usedAliases.add(ct.getString("Alias").trim());
                }
            }
            int nextNum = 1;
            while (usedAliases.contains(prefix + nextNum)) {
                nextNum++;
            }
            alias = prefix + nextNum;
        }

        CompoundTag added = new CompoundTag();
        added.putString("Dim", dimStr);
        added.putLong("Pos", posLong);
        added.putString("Kind", resolvedKind.getSerializedName());
        added.putString("Alias", alias);
        list.add(added);
        root.put(TAG_CONTACTS, list);
        root.putInt(TAG_ACTIVE_IDX, list.size() - 1);
        writeRoot(stack, root);
        return true;
    }

    public static void renameContact(ItemStack stack, int idx, String newAlias) {
        if (newAlias == null || newAlias.isBlank()) return;
        CompoundTag root = readRoot(stack);
        ListTag list = root.getList(TAG_CONTACTS, Tag.TAG_COMPOUND);
        if (idx < 0 || idx >= list.size()) return;
        String trimmed = sanitizeAlias(newAlias);
        if (trimmed.isBlank()) return;
        list.getCompound(idx).putString("Alias", trimmed);
        root.put(TAG_CONTACTS, list);
        writeRoot(stack, root);
    }

    /**
     * 强制覆盖指定联系人的别名（不区分是否曾被手动改名），仅在值确实发生变化时写回 NBT。
     */
    public static boolean forceSetContactAlias(ItemStack stack, int idx, @Nullable String newAlias) {
        if (stack == null || stack.isEmpty()) return false;
        String trimmed = sanitizeAlias(newAlias);
        if (trimmed.isBlank()) return false;
        CompoundTag root = readRoot(stack);
        ListTag list = root.getList(TAG_CONTACTS, Tag.TAG_COMPOUND);
        if (idx < 0 || idx >= list.size()) return false;
        CompoundTag ct = list.getCompound(idx);
        if (trimmed.equals(ct.getString("Alias"))) {
            return false;
        }
        ct.putString("Alias", trimmed);
        root.put(TAG_CONTACTS, list);
        writeRoot(stack, root);
        return true;
    }

    /**
     * 按维度与主方块坐标匹配手机内所有休息站联系人，并将其别名强制覆盖为最新站名。
     */
    public static boolean syncStationContactAlias(
        ItemStack stack,
        @Nullable ResourceLocation stationDim,
        @Nullable BlockPos stationPos,
        @Nullable String newName
    ) {
        if (stack == null || stack.isEmpty() || stationDim == null || stationPos == null) return false;
        String trimmed = sanitizeAlias(newName);
        if (trimmed.isBlank()) return false;
        CompoundTag root = readRoot(stack);
        ListTag list = root.getList(TAG_CONTACTS, Tag.TAG_COMPOUND);
        if (list.isEmpty()) return false;
        String dimStr = stationDim.toString();
        long posLong = stationPos.asLong();
        boolean changed = false;
        for (int i = 0; i < list.size(); i++) {
            CompoundTag ct = list.getCompound(i);
            ContactKind existingKind = ct.contains("Kind", Tag.TAG_STRING)
                ? ContactKind.fromSerializedName(ct.getString("Kind"))
                : ContactKind.BIOCOMPUTER;
            if (existingKind == ContactKind.STATION
                && dimStr.equals(ct.getString("Dim"))
                && ct.getLong("Pos") == posLong) {
                if (!trimmed.equals(ct.getString("Alias"))) {
                    ct.putString("Alias", trimmed);
                    changed = true;
                }
            }
        }
        if (changed) {
            root.put(TAG_CONTACTS, list);
            writeRoot(stack, root);
        }
        return changed;
    }

    public static boolean hasStationContact(
        ItemStack stack,
        @Nullable ResourceLocation stationDim,
        @Nullable BlockPos stationPos
    ) {
        if (stack == null || stack.isEmpty() || stationDim == null || stationPos == null) return false;
        CompoundTag root = readRoot(stack);
        ListTag list = root.getList(TAG_CONTACTS, Tag.TAG_COMPOUND);
        String dimStr = stationDim.toString();
        long posLong = stationPos.asLong();
        for (int i = 0; i < list.size(); i++) {
            CompoundTag ct = list.getCompound(i);
            ContactKind existingKind = ct.contains("Kind", Tag.TAG_STRING)
                ? ContactKind.fromSerializedName(ct.getString("Kind"))
                : ContactKind.BIOCOMPUTER;
            if (existingKind == ContactKind.STATION
                && dimStr.equals(ct.getString("Dim"))
                && ct.getLong("Pos") == posLong) {
                return true;
            }
        }
        return false;
    }

    public static void removeContact(ItemStack stack, int idx) {
        CompoundTag root = readRoot(stack);
        ListTag list = root.getList(TAG_CONTACTS, Tag.TAG_COMPOUND);
        if (idx < 0 || idx >= list.size()) return;
        list.remove(idx);
        root.put(TAG_CONTACTS, list);
        int cur = root.getInt(TAG_ACTIVE_IDX);
        if (cur >= list.size()) root.putInt(TAG_ACTIVE_IDX, Math.max(0, list.size() - 1));
        writeRoot(stack, root);
    }

    public static boolean isSelectMode(ItemStack stack) {
        return readRoot(stack).getBoolean(TAG_SELECT_MODE);
    }

    public static void setSelectMode(ItemStack stack, boolean on) {
        CompoundTag root = readRoot(stack);
        root.putBoolean(TAG_SELECT_MODE, on);
        writeRoot(stack, root);
    }

    public static boolean hasSelectionPosA(ItemStack stack) {
        return readRoot(stack).getBoolean(TAG_HAS_A);
    }

    public static boolean hasSelectionPosB(ItemStack stack) {
        return readRoot(stack).getBoolean(TAG_HAS_B);
    }

    public static boolean hasCompleteSelection(ItemStack stack) {
        CompoundTag root = readRoot(stack);
        return root.getBoolean(TAG_HAS_A) && root.getBoolean(TAG_HAS_B);
    }

    @Nullable
    public static ResourceLocation getSelectionDim(ItemStack stack) {
        String s = readRoot(stack).getString(TAG_SEL_DIM);
        return s.isBlank() ? null : ResourceLocation.tryParse(s);
    }

    @Nullable
    public static BlockPos getSelectionPosA(ItemStack stack) {
        CompoundTag root = readRoot(stack);
        return root.getBoolean(TAG_HAS_A) ? BlockPos.of(root.getLong(TAG_SEL_A)) : null;
    }

    @Nullable
    public static BlockPos getSelectionPosB(ItemStack stack) {
        CompoundTag root = readRoot(stack);
        return root.getBoolean(TAG_HAS_B) ? BlockPos.of(root.getLong(TAG_SEL_B)) : null;
    }

    public static void setSelectionPosA(ItemStack stack, ResourceLocation dim, BlockPos posA) {
        CompoundTag root = readRoot(stack);
        root.putString(TAG_SEL_DIM, dim.toString());
        root.putLong(TAG_SEL_A, posA.asLong());
        root.putBoolean(TAG_HAS_A, true);
        root.putBoolean(TAG_HAS_B, false);
        root.putBoolean(TAG_PRECIOUS_OK, false);
        writeRoot(stack, root);
    }

    public static void setSelectionPosB(ItemStack stack, BlockPos posB) {
        CompoundTag root = readRoot(stack);
        root.putLong(TAG_SEL_B, posB.asLong());
        root.putBoolean(TAG_HAS_B, true);
        writeRoot(stack, root);
    }

    public static void clearSelection(ItemStack stack) {
        CompoundTag root = readRoot(stack);
        root.putBoolean(TAG_HAS_A, false);
        root.putBoolean(TAG_HAS_B, false);
        root.putBoolean(TAG_PRECIOUS_OK, false);
        writeRoot(stack, root);
    }

    public static boolean isPreciousConfirmed(ItemStack stack) {
        return readRoot(stack).getBoolean(TAG_PRECIOUS_OK);
    }

    public static void setPreciousConfirmed(ItemStack stack, boolean ok) {
        CompoundTag root = readRoot(stack);
        root.putBoolean(TAG_PRECIOUS_OK, ok);
        writeRoot(stack, root);
    }
}
