package com.biofrontier.maidbridge.phone;

import com.nobodiiiii.createbiotech.content.biocomputing.ComputerBlockEntity;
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
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 许愿终端（Progravity OS）：
 * - 潜行右键能工智人（或其上部腔体）：加为好友联系人，播放村民“哼~”确认音；
 * - 框选模式下右键方块（或潜行右键普通方块）：像强力胶/空白蓝图一样两点框选区域，
 *   选区闭合时自动执行贵重方块扫描，命中容器/机械/休息站/能工智人/床/随身工坊立即弹出警告弹窗；
 * - 右键空气（或非框选模式右键）：打开 Progravity OS 大屏聊天界面。
 */
public class ProgravityPhoneItem extends Item {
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

    public record ContactEntry(ResourceLocation dimension, BlockPos pos, String alias) {
        public String computerKey() {
            return PhoneWishData.computerKey(dimension, pos);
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

        // 1. 潜行右键能工智人 → 添加好友
        if (player.isShiftKeyDown()) {
            BlockPos computerPos = findBiocomputerPos(level, clicked);
            if (computerPos != null) {
                if (!level.isClientSide && player instanceof ServerPlayer sp && level instanceof ServerLevel sl) {
                    ResourceLocation dim = sl.dimension().location();
                    boolean added = addOrSelectContact(stack, dim, computerPos);
                    PhoneWishData.get(sl).registerOwner(PhoneWishData.computerKey(dim, computerPos), sp.getUUID());
                    sl.playSound(null, computerPos, SoundEvents.VILLAGER_YES, SoundSource.PLAYERS, 0.9F, 1.05F);
                    sp.displayClientMessage(Component.translatable(
                        added ? "message.biocomputer_maid_bridge.phone_friend_added" : "message.biocomputer_maid_bridge.phone_friend_selected",
                        computerPos.getX() + "," + computerPos.getY() + "," + computerPos.getZ()
                    ), true);
                    PhoneSyncPayloads.sendFullPhoneSnapshot(sp, false);
                }
                return InteractionResult.sidedSuccess(level.isClientSide);
            }
        }

        // 2. 框选模式右键方块，或潜行右键非能工智人方块 → 标定点 A / 点 B
        if (isSelectMode(stack) || player.isShiftKeyDown()) {
            if (!level.isClientSide && player instanceof ServerPlayer sp && level instanceof ServerLevel sl) {
                handleSelectionClick(sp, sl, stack, clicked);
            }
            return InteractionResult.sidedSuccess(level.isClientSide);
        }

        // 3. 普通状态下直接打开 Progravity OS 带背包大屏菜单
        if (!level.isClientSide && player instanceof ServerPlayer sp) {
            openPhoneMenu(sp);
        }
        return InteractionResult.sidedSuccess(level.isClientSide);
    }

    @Override
    public InteractionResultHolder<ItemStack> use(Level level, Player player, InteractionHand hand) {
        ItemStack stack = player.getItemInHand(hand);
        if (!level.isClientSide && player instanceof ServerPlayer sp) {
            openPhoneMenu(sp);
        }
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide);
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
    private static BlockPos findBiocomputerPos(Level level, BlockPos clicked) {
        BlockEntity be = level.getBlockEntity(clicked);
        if (be instanceof ComputerBlockEntity) return clicked;
        BlockPos below = clicked.below();
        BlockEntity belowBe = level.getBlockEntity(below);
        if (belowBe instanceof ComputerBlockEntity) return below;
        return null;
    }

    public static void handleSelectionClick(ServerPlayer sp, ServerLevel sl, ItemStack phone, BlockPos clicked) {
        ResourceLocation curDim = sl.dimension().location();
        ResourceLocation oldDim = getSelectionDim(phone);
        boolean hasA = hasSelectionPosA(phone);
        boolean hasB = hasSelectionPosB(phone);

        if (!hasA || hasB || oldDim == null || !oldDim.equals(curDim)) {
            // 开始新选区，记录起点 A
            setSelectionPosA(phone, curDim, clicked);
            sl.playSound(null, clicked, SoundEvents.UI_BUTTON_CLICK.value(), SoundSource.PLAYERS, 0.7F, 1.35F);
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
            sl.playSound(null, clicked, SoundEvents.VILLAGER_NO, SoundSource.PLAYERS, 0.8F, 1.0F);
            return;
        }

        setSelectionPosB(phone, clicked);
        // 闭合选区后自动关闭普通右键框选开关，避免走动误右键覆盖已圈好的小选区（按住 Ctrl 随时仍可微调）
        setSelectMode(phone, false);

        BlockPos minPos = new BlockPos(Math.min(posA.getX(), clicked.getX()), Math.min(posA.getY(), clicked.getY()), Math.min(posA.getZ(), clicked.getZ()));
        BlockPos maxPos = new BlockPos(Math.max(posA.getX(), clicked.getX()), Math.max(posA.getY(), clicked.getY()), Math.max(posA.getZ(), clicked.getZ()));

        // 自动执行贵重方块扫描！
        Map<String, Integer> precious = PreciousBlockScanner.scan(sl, minPos, maxPos);
        if (!precious.isEmpty()) {
            setPreciousConfirmed(phone, false);
            sl.playSound(null, sp.blockPosition(), SoundEvents.NOTE_BLOCK_BASS.value(), SoundSource.PLAYERS, 0.9F, 0.65F);
            PacketDistributor.sendToPlayer(sp, new PhoneSyncPayloads.PreciousWarningPayload(
                minPos, maxPos, PhoneSyncPayloads.toSummaryTag(precious)
            ));
        } else {
            setPreciousConfirmed(phone, true);
            sl.playSound(null, clicked, SoundEvents.EXPERIENCE_ORB_PICKUP, SoundSource.PLAYERS, 0.55F, 1.35F);
            sp.displayClientMessage(Component.translatable(
                "message.biocomputer_maid_bridge.sel_complete",
                sx, sy, sz, vol
            ), true);
        }
    }

    @Override
    public void appendHoverText(ItemStack stack, TooltipContext context, List<Component> tooltip, TooltipFlag flag) {
        List<ContactEntry> contacts = getContacts(stack);
        tooltip.add(Component.translatable("tooltip.biocomputer_maid_bridge.phone_os").withStyle(ChatFormatting.AQUA));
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
        tooltip.add(Component.translatable("tooltip.biocomputer_maid_bridge.phone_hint_bind").withStyle(ChatFormatting.DARK_GRAY));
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
        for (int i = 0; i < list.size(); i++) {
            CompoundTag ct = list.getCompound(i);
            ResourceLocation dim = ResourceLocation.tryParse(ct.getString("Dim"));
            if (dim == null) dim = Level.OVERWORLD.location();
            BlockPos pos = BlockPos.of(ct.getLong("Pos"));
            String alias = ct.getString("Alias");
            if (alias.isBlank()) alias = "能工智人 #" + (i + 1);
            out.add(new ContactEntry(dim, pos, alias));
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
        CompoundTag root = readRoot(stack);
        ListTag list = root.getList(TAG_CONTACTS, Tag.TAG_COMPOUND);
        String dimStr = dim.toString();
        long posLong = pos.asLong();

        for (int i = 0; i < list.size(); i++) {
            CompoundTag ct = list.getCompound(i);
            if (dimStr.equals(ct.getString("Dim")) && ct.getLong("Pos") == posLong) {
                root.putInt(TAG_ACTIVE_IDX, i);
                writeRoot(stack, root);
                return false;
            }
        }

        CompoundTag added = new CompoundTag();
        added.putString("Dim", dimStr);
        added.putLong("Pos", posLong);
        added.putString("Alias", "能工智人 #" + (list.size() + 1));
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
        String trimmed = newAlias.trim();
        if (trimmed.length() > 24) trimmed = trimmed.substring(0, 24);
        list.getCompound(idx).putString("Alias", trimmed);
        root.put(TAG_CONTACTS, list);
        writeRoot(stack, root);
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
