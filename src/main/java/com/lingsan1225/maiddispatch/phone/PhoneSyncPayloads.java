package com.lingsan1225.maiddispatch.phone;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.compat.biotech.BiotechCompat;
import com.lingsan1225.maiddispatch.compat.create.CreateCompat;
import com.lingsan1225.maiddispatch.data.OrderTracker;
import com.lingsan1225.maiddispatch.data.StationTaskOrder;
import com.lingsan1225.maiddispatch.maid.BackpackCourierBinding;
import com.lingsan1225.maiddispatch.maid.StandardIoTag;
import com.lingsan1225.maiddispatch.maid.StationWarpHelper;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.maid.jobs.ChunkMiningJob;
import com.lingsan1225.maiddispatch.maid.jobs.CourierSortJob;
import com.lingsan1225.maiddispatch.util.BridgeSounds;
import com.lingsan1225.maiddispatch.workspace.WorkspaceBox;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;
import org.jetbrains.annotations.Nullable;

import java.io.DataOutput;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Progravity OS 手机终端、防误拆警告与能工智人程序预设库的网络包协议。
 */
public final class PhoneSyncPayloads {
    private static final double MAX_BOX_EDIT_DIST_SQR = 64.0 * 64.0;
    private static final int MAX_WISH_ITEM_COUNT = 16384;
    private static final int MAX_WISH_EXTRA_ITEMS = 32;
    private static final int MAX_WISH_SINGLE_ENTRY_COUNT = 999;
    public static final int MAX_SINGLE_STACK_NBT_BYTES = 16 * 1024;
    public static final int MAX_ITEM_LIST_NBT_BYTES = 64 * 1024;
    public static final int MAX_KIT_TAG_NBT_BYTES = 64 * 1024;
    public static final int MAX_PHONE_SNAPSHOT_NBT_BYTES = 1024 * 1024;
    private static final int MAX_PRESET_JSON_LENGTH = 64 * 1024;
    private static final long SYNC_REQUEST_COOLDOWN_TICKS = 5L;
    private static final long OPEN_SYNC_COOLDOWN_TICKS = 4L;
    private static final Map<UUID, Long> LAST_SYNC_REQUEST_TICK = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<UUID, Long> LAST_OPEN_SYNC_REQUEST_TICK = new java.util.concurrent.ConcurrentHashMap<>();

    public static void clearServerRateLimits() {
        LAST_SYNC_REQUEST_TICK.clear();
        LAST_OPEN_SYNC_REQUEST_TICK.clear();
    }

    private static CompoundTag readBoundedCompoundTag(FriendlyByteBuf buf, long maxBytes) {
        Tag tag = buf.readNbt(net.minecraft.nbt.NbtAccounter.create(maxBytes));
        return tag instanceof CompoundTag ct ? ct : new CompoundTag();
    }

    /**
     * 协议安全截断工具：同时保证返回字符串的 UTF-16 字符数与 UTF-8 字节数均不超过 {@code maxLimit}，
     * 逐 code point 累加，绝不切坏代理对，彻底根治 FriendlyByteBuf.writeUtf 的 EncoderException。
     */
    public static String truncateForPacket(@Nullable String raw, int maxLimit) {
        if (raw == null || raw.isEmpty() || maxLimit <= 0) return "";
        if (raw.length() <= maxLimit && raw.getBytes(StandardCharsets.UTF_8).length <= maxLimit) {
            return raw;
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxLimit));
        int bytes = 0;
        int chars = 0;
        int i = 0;
        while (i < raw.length()) {
            int cp = raw.codePointAt(i);
            int charLen = Character.charCount(cp);
            int utf8Len = cp <= 0x7F ? 1 : (cp <= 0x7FF ? 2 : (cp <= 0xFFFF ? 3 : 4));
            if (chars + charLen > maxLimit || bytes + utf8Len > maxLimit) {
                break;
            }
            sb.appendCodePoint(cp);
            chars += charLen;
            bytes += utf8Len;
            i += charLen;
        }
        return sb.toString();
    }

    private PhoneSyncPayloads() {}

    public enum ContactAction {
        SELECT_CONTACT,
        RENAME_CONTACT,
        REMOVE_CONTACT,
        TOGGLE_SELECT_MODE,
        CLEAR_SELECTION,
        CONFIRM_PRECIOUS_SELECTION,
        CANCEL_PRECIOUS_SELECTION
    }

    public enum PresetAction {
        REQUEST_LIST,
        SAVE_FROM_MENU,
        APPLY_TO_MENU,
        DELETE_PRESET
    }

    public enum KitAction {
        SAVE_KIT,
        DELETE_KIT
    }

    public enum WorkspaceAction {
        ADD_SELECTION_BOX,
        UNDO_LAST_BOX,
        CLEAR_ALL_BOXES
    }

    public enum AiApplyMode {
        SAVE_AND_RUN,
        SAVE_ONLY,
        SAVE_AS_PRESET,
        ROLLBACK
    }

    public enum StationCommand {
        // 工程
        BUILD_SCHEMATIC("蓝图建造", true, true),
        TERRAFORM_CLEAR("整地推平", true, true),
        TERRAFORM_FILL("平铺填坑", false, true),
        LUMBERJACK("伐木造林", true, true),
        BLOCK_INTERACT("方块右键", false, true),
        BLOCK_SNEAK_INTERACT("潜行右键", false, true),
        // 制造 / 基地作业
        FARM("农田收种", false, true),
        MELON("收割瓜果", false, true),
        SUGAR_CANE("收割甘蔗", false, true),
        COOKING("厨房炒菜", false, true),
        TORCH("区域插火把", false, true),
        // 后勤
        COURIER_SORT("配货快递", false, false),
        DEPOSIT("全站卸货", false, false),
        WITHDRAW("主动取货", false, false),
        MOVE_TO("移动到此", false, true),
        // 战术 / 调度
        ATTACK("近战警戒", false, true),
        RANGED_ATTACK("弓箭警戒", false, true),
        DANMAKU_ATTACK("弹幕警戒", false, true),
        EXTINGUISHING("紧急灭火", false, true),
        RECALL_ALL("全队召回", false, false),
        // v2.1 后勤重构：面向玩家绑定精妙背包的跨维按需补货与一键卸货
        BACKPACK_RESTOCK("向背包补货", false, false),
        BACKPACK_COLLECT("从背包卸货", false, false),
        // v2.1 M2：女仆餐厅 & 开关式女仆支援（武装空降）
        RESTAURANT_CHEF("餐厅大厨", false, true),
        RESTAURANT_WAITER("餐厅侍者", false, true),
        COMBAT_SUPPORT("女仆支援", false, false),
        // v2.1 M3（Phase 6）：功能性方块家族 & 基地高频杂活
        WORKBENCH_CRAFT("工作台手搓", false, false),
        FACTORY_PRODUCE("工厂制造", false, false),
        SMART_SMELT("智能烧炼", false, false),
        STONECUT("批量切石", false, false),
        BREW_POTION("批量酿造", false, false),
        GRIND_DISENCHANT("砂轮祛魔", false, false),
        ANVIL_REPAIR("铁砧修补", false, false),
        COMPOST("种子堆肥", false, false),
        LIGHT_AREA("区域插火把", false, true),
        LOOT_SWEEP("掉落物清扫", false, true),
        CHEST_RELOCATE("仓库搬家", false, true),
        FARM_SETUP("开荒播种", false, true),
        // v2.1 M4（Phase 3）：2×2 区块螺旋矿道自主挖矿
        CHUNK_MINING("区块挖矿", true, true);

        private final String displayName;
        private final boolean destructive;
        private final boolean requiresSameDimension;

        StationCommand(String displayName, boolean destructive, boolean requiresSameDimension) {
            this.displayName = displayName;
            this.destructive = destructive;
            this.requiresSameDimension = requiresSameDimension;
        }

        public String displayName() {
            return displayName;
        }

        public Component displayComponent() {
            return Component.translatable("gui.biocomputer_maid_bridge.station_cmd." + name().toLowerCase(Locale.ROOT));
        }

        public boolean isDestructive() {
            return destructive;
        }

        public boolean requiresSameDimension() {
            return requiresSameDimension;
        }

        /**
         * 判断该直连指令是否真正使用左下角物品槽或补给单附件。
         * 不使用附件的指令（如 DEPOSIT / RECALL_ALL / COMBAT_SUPPORT 等）不应序列化 attachedItem，
         * 防止玩家把大 NBT 潜影盒留在左下角物品槽时误触 16 KB 协议上限导致指令被拦截。
         */
        public boolean usesItemAttachment() {
            return switch (this) {
                case TERRAFORM_FILL,
                     COURIER_SORT,
                     WITHDRAW,
                     BACKPACK_RESTOCK,
                     BACKPACK_COLLECT,
                     WORKBENCH_CRAFT,
                     FACTORY_PRODUCE,
                     SMART_SMELT,
                     STONECUT,
                     BREW_POTION,
                     GRIND_DISENCHANT,
                     ANVIL_REPAIR,
                     COMPOST,
                     FARM_SETUP -> true;
                default -> false;
            };
        }

        /**
         * 单物品指定指令（如开荒播种、平铺填坑、单品工坊加工等）：
         * 当左下角幽灵物品栏已放有物品时，优先使用该物品，避免被残留的补给单购物车覆盖。
         */
        public boolean prefersSingleAttachedItem() {
            return switch (this) {
                case FARM_SETUP,
                     TERRAFORM_FILL,
                     WORKBENCH_CRAFT,
                     FACTORY_PRODUCE,
                     SMART_SMELT,
                     STONECUT,
                     BREW_POTION,
                     GRIND_DISENCHANT,
                     ANVIL_REPAIR,
                     COMPOST -> true;
                default -> false;
            };
        }
    }

    /** C2S：请求同步手机全部联系人状态、愿望列表、聊天记录与预设列表 */
    public record PhoneRequestSyncPayload(boolean openScreenAfterSync) implements CustomPacketPayload {
        public static final Type<PhoneRequestSyncPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "phone_request_sync")
        );
        public static final StreamCodec<FriendlyByteBuf, PhoneRequestSyncPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> buf.writeBoolean(p.openScreenAfterSync()),
            buf -> new PhoneRequestSyncPayload(buf.readBoolean())
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C：下发手机完整状态快照（联系人运行态、愿望按钮、聊天历史、预设清单） */
    public record PhoneStateSnapshotPayload(CompoundTag data, boolean openScreen) implements CustomPacketPayload {
        public static final Type<PhoneStateSnapshotPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "phone_state_snapshot")
        );
        public static final StreamCodec<FriendlyByteBuf, PhoneStateSnapshotPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeNbt(p.data() == null ? new CompoundTag() : p.data());
                buf.writeBoolean(p.openScreen());
            },
            buf -> {
                CompoundTag tag = readBoundedCompoundTag(buf, 2L * 1024L * 1024L);
                return new PhoneStateSnapshotPayload(tag, buf.readBoolean());
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：玩家通过 Progravity OS 向某个能工智人发送愿望（含可选坐标/选区/蓝图/单件或多物品组合补给单） */
    public record PhoneSendWishPayload(
        String computerKey,
        String wishName,
        boolean useSelectionBox,
        int schematicInventorySlot,
        String itemId,
        int itemCount,
        CompoundTag itemStackTag,
        CompoundTag extraItemListTag,
        String listSummary
    ) implements CustomPacketPayload {
        public static final Type<PhoneSendWishPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "phone_send_wish")
        );
        public static final StreamCodec<FriendlyByteBuf, PhoneSendWishPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(truncateForPacket(p.computerKey(), 128), 128);
                buf.writeUtf(truncateForPacket(p.wishName(), 64), 64);
                buf.writeBoolean(p.useSelectionBox());
                buf.writeVarInt(p.schematicInventorySlot());
                buf.writeUtf(truncateForPacket(p.itemId(), 128), 128);
                buf.writeVarInt(p.itemCount());
                buf.writeNbt(p.itemStackTag() == null ? new CompoundTag() : p.itemStackTag());
                buf.writeNbt(p.extraItemListTag() == null ? new CompoundTag() : p.extraItemListTag());
                buf.writeUtf(truncateForPacket(p.listSummary(), 128), 128);
            },
            buf -> {
                String ck = buf.readUtf(128);
                String wn = buf.readUtf(64);
                boolean useBox = buf.readBoolean();
                int schSlot = buf.readVarInt();
                String iId = buf.readUtf(128);
                int iCnt = buf.readVarInt();
                CompoundTag st = readBoundedCompoundTag(buf, MAX_SINGLE_STACK_NBT_BYTES + 4096L);
                CompoundTag list = readBoundedCompoundTag(buf, MAX_ITEM_LIST_NBT_BYTES + 4096L);
                String sum = buf.readUtf(128);
                return new PhoneSendWishPayload(ck, wn, useBox, schSlot, iId, iCnt, st, list, sum);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：保存或删除玩家的自定义补给套组 */
    public record SupplyKitActionPayload(KitAction action, String kitId, CompoundTag kitTag) implements CustomPacketPayload {
        public static final Type<SupplyKitActionPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "supply_kit_action")
        );
        public static final StreamCodec<FriendlyByteBuf, SupplyKitActionPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeEnum(p.action());
                buf.writeUtf(truncateForPacket(p.kitId(), 64), 64);
                buf.writeNbt(p.kitTag() == null ? new CompoundTag() : p.kitTag());
            },
            buf -> {
                KitAction act = buf.readEnum(KitAction.class);
                String id = buf.readUtf(64);
                CompoundTag tag = readBoundedCompoundTag(buf, MAX_KIT_TAG_NBT_BYTES + 4096L);
                return new SupplyKitActionPayload(act, id, tag == null ? new CompoundTag() : tag);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C：能工智人或休息站实时推送一条回复气泡到手机，并在客户端触发村民“哼~”提示音 */
    public record PhoneChatPushPayload(String computerKey, CompoundTag messageTag) implements CustomPacketPayload {
        public static final Type<PhoneChatPushPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "phone_chat_push")
        );
        public static final StreamCodec<FriendlyByteBuf, PhoneChatPushPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(p.computerKey(), 128);
                buf.writeNbt(p.messageTag());
            },
            buf -> {
                String ck = buf.readUtf(128);
                CompoundTag tag = buf.readNbt();
                return new PhoneChatPushPayload(ck, tag == null ? new CompoundTag() : tag);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：手机联系人管理、框选模式切换、贵重方块警告确认/取消 */
    public record PhoneContactActionPayload(ContactAction action, int index, String textArg) implements CustomPacketPayload {
        public static final Type<PhoneContactActionPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "phone_contact_action")
        );
        public static final StreamCodec<FriendlyByteBuf, PhoneContactActionPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeEnum(p.action());
                buf.writeVarInt(p.index());
                buf.writeUtf(p.textArg() == null ? "" : p.textArg(), 64);
            },
            buf -> new PhoneContactActionPayload(
                buf.readEnum(ContactAction.class),
                buf.readVarInt(),
                buf.readUtf(64)
            )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C：框选区域命中贵重方块时，通知客户端弹出防误拆二次确认弹窗 */
    public record PreciousWarningPayload(BlockPos minPos, BlockPos maxPos, CompoundTag blocksSummary) implements CustomPacketPayload {
        public static final Type<PreciousWarningPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "phone_precious_warning")
        );
        public static final StreamCodec<FriendlyByteBuf, PreciousWarningPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeBlockPos(p.minPos());
                buf.writeBlockPos(p.maxPos());
                buf.writeNbt(p.blocksSummary());
            },
            buf -> {
                BlockPos min = buf.readBlockPos();
                BlockPos max = buf.readBlockPos();
                CompoundTag tag = buf.readNbt();
                return new PreciousWarningPayload(min, max, tag == null ? new CompoundTag() : tag);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：能工智人程序预设库操作（请求列表 / 保存当前拼图 / 加载预设 / 删除预设） */
    public record PresetActionPayload(PresetAction action, String presetName, String description) implements CustomPacketPayload {
        public static final Type<PresetActionPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "preset_action")
        );
        public static final StreamCodec<FriendlyByteBuf, PresetActionPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeEnum(p.action());
                buf.writeUtf(p.presetName() == null ? "" : p.presetName(), 48);
                buf.writeUtf(p.description() == null ? "" : p.description(), 96);
            },
            buf -> new PresetActionPayload(
                buf.readEnum(PresetAction.class),
                buf.readUtf(48),
                buf.readUtf(96)
            )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C：下发程序预设列表与操作反馈 */
    public record PresetListPayload(CompoundTag listTag, Component feedback) implements CustomPacketPayload {
        public static final Type<PresetListPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "preset_list")
        );
        public static final StreamCodec<RegistryFriendlyByteBuf, PresetListPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeNbt(p.listTag() == null ? new CompoundTag() : p.listTag());
                ComponentSerialization.STREAM_CODEC.encode(buf, p.feedback() == null ? Component.empty() : p.feedback());
            },
            buf -> {
                CompoundTag tag = buf.readNbt();
                Component fb = ComponentSerialization.STREAM_CODEC.decode(buf);
                return new PresetListPayload(tag == null ? new CompoundTag() : tag, fb);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：仿 Create 蓝图与笔——按住 Ctrl 选中空气/方块定点 A/B */
    public record PhoneMarkPointPayload(BlockPos targetPos) implements CustomPacketPayload {
        public static final Type<PhoneMarkPointPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "phone_mark_point")
        );
        public static final StreamCodec<FriendlyByteBuf, PhoneMarkPointPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> buf.writeBlockPos(p.targetPos()),
            buf -> new PhoneMarkPointPayload(buf.readBlockPos())
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：仿 Create 蓝图与笔——按住 Ctrl + 滚轮实时推拉缩放已闭合选区 */
    public record PhoneResizeBoxPayload(BlockPos minPos, BlockPos maxPos) implements CustomPacketPayload {
        public static final Type<PhoneResizeBoxPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "phone_resize_box")
        );
        public static final StreamCodec<FriendlyByteBuf, PhoneResizeBoxPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeBlockPos(p.minPos());
                buf.writeBlockPos(p.maxPos());
            },
            buf -> new PhoneResizeBoxPayload(buf.readBlockPos(), buf.readBlockPos())
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：手机直连「女仆休息站」下发即时指令（绕过能工智人，直接构造 StationTaskOrder 投递） */
    public record StationDirectCommandPayload(
        String stationKey,
        StationCommand command,
        String ioTag,
        boolean useSelectionBox,
        int schematicInventorySlot,
        String itemId,
        int itemCount,
        CompoundTag itemStackTag,
        CompoundTag extraItemListTag,
        String listSummary
    ) implements CustomPacketPayload {
        public static final Type<StationDirectCommandPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "station_direct_command")
        );
        public static final StreamCodec<FriendlyByteBuf, StationDirectCommandPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(truncateForPacket(p.stationKey(), 128), 128);
                buf.writeEnum(p.command());
                buf.writeUtf(truncateForPacket(p.ioTag(), 64), 64);
                buf.writeBoolean(p.useSelectionBox());
                buf.writeVarInt(p.schematicInventorySlot());
                buf.writeUtf(truncateForPacket(p.itemId(), 128), 128);
                buf.writeVarInt(p.itemCount());
                buf.writeNbt(p.itemStackTag() == null ? new CompoundTag() : p.itemStackTag());
                buf.writeNbt(p.extraItemListTag() == null ? new CompoundTag() : p.extraItemListTag());
                buf.writeUtf(truncateForPacket(p.listSummary(), 128), 128);
            },
            buf -> {
                String sk = buf.readUtf(128);
                StationCommand cmd = buf.readEnum(StationCommand.class);
                String tag = buf.readUtf(64);
                boolean useBox = buf.readBoolean();
                int schSlot = buf.readVarInt();
                String iId = buf.readUtf(128);
                int iCnt = buf.readVarInt();
                CompoundTag st = readBoundedCompoundTag(buf, MAX_SINGLE_STACK_NBT_BYTES + 4096L);
                CompoundTag list = readBoundedCompoundTag(buf, MAX_ITEM_LIST_NBT_BYTES + 4096L);
                String sum = buf.readUtf(128);
                return new StationDirectCommandPayload(sk, cmd, tag, useBox, schSlot, iId, iCnt, st, list, sum);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：AI 助手多步骤调度方案（支持串行依赖链，默认严格按步骤顺序依次执行） */
    public record SerialStepSpec(
        StationCommand command,
        String ioTag,
        String itemId,
        int itemCount,
        String extraArg
    ) {}

    public record StationSerialPlanPayload(
        String stationKey,
        boolean useSelectionBox,
        int schematicInventorySlot,
        boolean serial,
        List<SerialStepSpec> steps
    ) implements CustomPacketPayload {
        public static final Type<StationSerialPlanPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "station_serial_plan")
        );
        public static final StreamCodec<FriendlyByteBuf, StationSerialPlanPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(truncateForPacket(p.stationKey(), 128), 128);
                buf.writeBoolean(p.useSelectionBox());
                buf.writeVarInt(p.schematicInventorySlot());
                buf.writeBoolean(p.serial());
                List<SerialStepSpec> list = p.steps() == null ? List.of() : p.steps();
                int cnt = Math.min(12, list.size());
                buf.writeVarInt(cnt);
                for (int i = 0; i < cnt; i++) {
                    SerialStepSpec s = list.get(i);
                    buf.writeEnum(s.command());
                    buf.writeUtf(truncateForPacket(s.ioTag(), 24), 24);
                    buf.writeUtf(truncateForPacket(s.itemId(), 128), 128);
                    buf.writeVarInt(s.itemCount());
                    buf.writeUtf(truncateForPacket(s.extraArg(), 64), 64);
                }
            },
            buf -> {
                String sk = buf.readUtf(128);
                boolean useBox = buf.readBoolean();
                int schSlot = buf.readVarInt();
                boolean serial = buf.readBoolean();
                int cnt = Math.max(0, Math.min(12, buf.readVarInt()));
                List<SerialStepSpec> list = new ArrayList<>(cnt);
                for (int i = 0; i < cnt; i++) {
                    StationCommand cmd = buf.readEnum(StationCommand.class);
                    String tag = buf.readUtf(24);
                    String itemId = buf.readUtf(128);
                    int itemCnt = buf.readVarInt();
                    String extra = buf.readUtf(64);
                    list.add(new SerialStepSpec(cmd, tag, itemId, itemCnt, extra));
                }
                return new StationSerialPlanPayload(sk, useBox, schSlot, serial, list);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：强力胶式多盒「女仆工作区」编辑操作（追加选区盒 / 撤销最后一盒 / 清空工作区） */
    public record PhoneWorkspaceActionPayload(String stationKey, WorkspaceAction action) implements CustomPacketPayload {
        public static final Type<PhoneWorkspaceActionPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "phone_workspace_action")
        );
        public static final StreamCodec<FriendlyByteBuf, PhoneWorkspaceActionPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(p.stationKey() == null ? "" : p.stationKey(), 128);
                buf.writeEnum(p.action());
            },
            buf -> new PhoneWorkspaceActionPayload(
                buf.readUtf(128),
                buf.readEnum(WorkspaceAction.class)
            )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：仿 Create 强力胶——手持许愿终端左键直接移除准星命中的工作区盒子 */
    public record PhoneWorkspaceRemoveBoxPayload(String stationKey, int boxIndex) implements CustomPacketPayload {
        public static final Type<PhoneWorkspaceRemoveBoxPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "phone_workspace_remove_box")
        );
        public static final StreamCodec<FriendlyByteBuf, PhoneWorkspaceRemoveBoxPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(p.stationKey() == null ? "" : p.stationKey(), 128);
                buf.writeVarInt(p.boxIndex());
            },
            buf -> new PhoneWorkspaceRemoveBoxPayload(
                buf.readUtf(128),
                buf.readVarInt()
            )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C：轻量工作区多盒实时同步包（联机修改工作区后即时广播给所有有权限的相关在线玩家） */
    public record PhoneWorkspaceSyncPayload(
        String stationKey,
        long unionVolume,
        List<WorkspaceBox> boxes
    ) implements CustomPacketPayload {
        public static final Type<PhoneWorkspaceSyncPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "phone_workspace_sync")
        );
        public static final StreamCodec<FriendlyByteBuf, PhoneWorkspaceSyncPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(truncateForPacket(p.stationKey(), 128), 128);
                buf.writeVarLong(Math.max(0L, p.unionVolume()));
                List<WorkspaceBox> list = p.boxes() == null ? List.of() : p.boxes();
                int cnt = Math.min(MaidRestStationBlockEntity.MAX_WORKSPACE_BOXES, list.size());
                buf.writeVarInt(cnt);
                for (int i = 0; i < cnt; i++) {
                    WorkspaceBox wb = list.get(i);
                    buf.writeBlockPos(wb.min());
                    buf.writeBlockPos(wb.max());
                }
            },
            buf -> {
                String sk = buf.readUtf(128);
                long vol = Math.max(0L, buf.readVarLong());
                int cnt = Math.max(0, Math.min(MaidRestStationBlockEntity.MAX_WORKSPACE_BOXES, buf.readVarInt()));
                List<WorkspaceBox> list = new ArrayList<>(cnt);
                for (int i = 0; i < cnt; i++) {
                    BlockPos min = buf.readBlockPos();
                    BlockPos max = buf.readBlockPos();
                    list.add(WorkspaceBox.of(min, max));
                }
                return new PhoneWorkspaceSyncPayload(sk, vol, list);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：Phase 4 请求目标联系人（能工智人 / 休息站）的只读 AI 上下文快照 */
    public record AiRequestContextPayload(String contactKey) implements CustomPacketPayload {
        public static final Type<AiRequestContextPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "ai_request_context")
        );
        public static final StreamCodec<FriendlyByteBuf, AiRequestContextPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> buf.writeUtf(truncateForPacket(p.contactKey(), 128), 128),
            buf -> new AiRequestContextPayload(buf.readUtf(128))
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C：Phase 4 下发 AI 上下文快照（最大 128KB，仅包含公开目录 Schema 与运行态，不含任何密钥） */
    public record AiContextSnapshotPayload(String contactKey, boolean ok, Component errorMsg, String contextJson) implements CustomPacketPayload {
        public static final Type<AiContextSnapshotPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "ai_context_snapshot")
        );
        public static final StreamCodec<RegistryFriendlyByteBuf, AiContextSnapshotPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(truncateForPacket(p.contactKey(), 128), 128);
                buf.writeBoolean(p.ok());
                ComponentSerialization.STREAM_CODEC.encode(buf, p.errorMsg() == null ? Component.empty() : p.errorMsg());
                buf.writeUtf(truncateForPacket(p.contextJson(), 131072), 131072);
            },
            buf -> new AiContextSnapshotPayload(
                buf.readUtf(128),
                buf.readBoolean(),
                ComponentSerialization.STREAM_CODEC.decode(buf),
                buf.readUtf(131072)
            )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：Phase 4 玩家确认后，将 AI 生成的积木程序提交给服务端权威复验并写入/启动/存预设/回滚 */
    public record AiApplyProgramPayload(
        String computerKey,
        AiApplyMode mode,
        String programJson,
        String presetName,
        String presetDesc
    ) implements CustomPacketPayload {
        public static final Type<AiApplyProgramPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "ai_apply_program")
        );
        public static final StreamCodec<FriendlyByteBuf, AiApplyProgramPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(truncateForPacket(p.computerKey(), 128), 128);
                buf.writeEnum(p.mode());
                buf.writeUtf(truncateForPacket(p.programJson(), 65536), 65536);
                buf.writeUtf(truncateForPacket(p.presetName(), 48), 48);
                buf.writeUtf(truncateForPacket(p.presetDesc(), 128), 128);
            },
            buf -> new AiApplyProgramPayload(
                buf.readUtf(128),
                buf.readEnum(AiApplyMode.class),
                buf.readUtf(65536),
                buf.readUtf(48),
                buf.readUtf(128)
            )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C：Phase 4 返回 AI 程序写入/启动/存预设/回滚的权威执行结果 */
    public record AiApplyResultPayload(String contactKey, boolean ok, Component message, boolean hasBackup, boolean clearDraft) implements CustomPacketPayload {
        public static final Type<AiApplyResultPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "ai_apply_result")
        );
        public static final StreamCodec<RegistryFriendlyByteBuf, AiApplyResultPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeUtf(truncateForPacket(p.contactKey(), 128), 128);
                buf.writeBoolean(p.ok());
                ComponentSerialization.STREAM_CODEC.encode(buf, p.message() == null ? Component.empty() : p.message());
                buf.writeBoolean(p.hasBackup());
                buf.writeBoolean(p.clearDraft());
            },
            buf -> new AiApplyResultPayload(
                buf.readUtf(128),
                buf.readBoolean(),
                ComponentSerialization.STREAM_CODEC.decode(buf),
                buf.readBoolean(),
                buf.readBoolean()
            )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public static void registerAll(PayloadRegistrar registrar) {
        registrar.playToServer(PhoneRequestSyncPayload.TYPE, PhoneRequestSyncPayload.STREAM_CODEC, PhoneSyncPayloads::handleRequestSync);
        registrar.playToClient(PhoneStateSnapshotPayload.TYPE, PhoneStateSnapshotPayload.STREAM_CODEC, PhoneSyncPayloads::handleClientStateSnapshot);
        registrar.playToServer(PhoneSendWishPayload.TYPE, PhoneSendWishPayload.STREAM_CODEC, PhoneSyncPayloads::handleSendWish);
        registrar.playToClient(PhoneChatPushPayload.TYPE, PhoneChatPushPayload.STREAM_CODEC, PhoneSyncPayloads::handleClientChatPush);
        registrar.playToServer(PhoneContactActionPayload.TYPE, PhoneContactActionPayload.STREAM_CODEC, PhoneSyncPayloads::handleContactAction);
        registrar.playToClient(PreciousWarningPayload.TYPE, PreciousWarningPayload.STREAM_CODEC, PhoneSyncPayloads::handleClientPreciousWarning);
        registrar.playToServer(PresetActionPayload.TYPE, PresetActionPayload.STREAM_CODEC, PhoneSyncPayloads::handlePresetAction);
        registrar.playToClient(PresetListPayload.TYPE, PresetListPayload.STREAM_CODEC, PhoneSyncPayloads::handleClientPresetList);
        registrar.playToServer(PhoneMarkPointPayload.TYPE, PhoneMarkPointPayload.STREAM_CODEC, PhoneSyncPayloads::handleMarkPoint);
        registrar.playToServer(PhoneResizeBoxPayload.TYPE, PhoneResizeBoxPayload.STREAM_CODEC, PhoneSyncPayloads::handleResizeBox);
        registrar.playToServer(SupplyKitActionPayload.TYPE, SupplyKitActionPayload.STREAM_CODEC, PhoneSyncPayloads::handleSupplyKitAction);
        registrar.playToServer(StationDirectCommandPayload.TYPE, StationDirectCommandPayload.STREAM_CODEC, PhoneSyncPayloads::handleStationDirectCommand);
        registrar.playToServer(StationSerialPlanPayload.TYPE, StationSerialPlanPayload.STREAM_CODEC, PhoneSyncPayloads::handleStationSerialPlan);
        registrar.playToServer(PhoneWorkspaceActionPayload.TYPE, PhoneWorkspaceActionPayload.STREAM_CODEC, PhoneSyncPayloads::handleWorkspaceAction);
        registrar.playToServer(PhoneWorkspaceRemoveBoxPayload.TYPE, PhoneWorkspaceRemoveBoxPayload.STREAM_CODEC, PhoneSyncPayloads::handleWorkspaceRemoveBox);
        registrar.playToClient(PhoneWorkspaceSyncPayload.TYPE, PhoneWorkspaceSyncPayload.STREAM_CODEC, PhoneSyncPayloads::handleClientWorkspaceSync);
        registrar.playToServer(AiRequestContextPayload.TYPE, AiRequestContextPayload.STREAM_CODEC, PhoneSyncPayloads::handleAiRequestContext);
        registrar.playToClient(AiContextSnapshotPayload.TYPE, AiContextSnapshotPayload.STREAM_CODEC, PhoneSyncPayloads::handleClientAiContextSnapshot);
        registrar.playToServer(AiApplyProgramPayload.TYPE, AiApplyProgramPayload.STREAM_CODEC, PhoneSyncPayloads::handleAiApplyProgram);
        registrar.playToClient(AiApplyResultPayload.TYPE, AiApplyResultPayload.STREAM_CODEC, PhoneSyncPayloads::handleClientAiApplyResult);
    }

    // ==================== 服务端处理器 ====================

    public static ItemStack findHeldPhone(ServerPlayer player) {
        ItemStack main = player.getItemInHand(InteractionHand.MAIN_HAND);
        if (main.getItem() instanceof ProgravityPhoneItem) return main;
        ItemStack off = player.getItemInHand(InteractionHand.OFF_HAND);
        if (off.getItem() instanceof ProgravityPhoneItem) return off;
        return ItemStack.EMPTY;
    }

    /**
     * 休息站改名后强制同步所有在线玩家背包/主副手/光标内许愿终端绑定该站的联系人别名，
     * 并向持有或正在浏览对应手机的玩家即时推送最新快照。
     */
    public static void syncStationNameToPhones(ServerLevel level, BlockPos stationPos, String newName) {
        if (level == null || stationPos == null) return;
        MinecraftServer server = level.getServer();
        if (server == null) return;
        String clean = ProgravityPhoneItem.sanitizeAlias(newName);
        if (clean.isBlank()) return;
        ResourceLocation dim = level.dimension().location();

        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            boolean inventoryChanged = false;
            var inv = player.getInventory();
            for (int i = 0; i < inv.getContainerSize(); i++) {
                ItemStack st = inv.getItem(i);
                if (!st.isEmpty() && st.getItem() instanceof ProgravityPhoneItem) {
                    if (ProgravityPhoneItem.syncStationContactAlias(st, dim, stationPos, clean)) {
                        inventoryChanged = true;
                    }
                }
            }
            ItemStack carried = player.containerMenu != null ? player.containerMenu.getCarried() : ItemStack.EMPTY;
            if (!carried.isEmpty() && carried.getItem() instanceof ProgravityPhoneItem) {
                if (ProgravityPhoneItem.syncStationContactAlias(carried, dim, stationPos, clean)) {
                    inventoryChanged = true;
                }
            }
            if (inventoryChanged) {
                inv.setChanged();
                player.inventoryMenu.broadcastChanges();
                if (player.containerMenu != null && player.containerMenu != player.inventoryMenu) {
                    player.containerMenu.broadcastChanges();
                }
            }
            ItemStack held = findHeldPhone(player);
            boolean heldBound = !held.isEmpty() && ProgravityPhoneItem.hasStationContact(held, dim, stationPos);
            if (heldBound || (inventoryChanged && player.containerMenu instanceof ProgravityPhoneMenu)) {
                sendFullPhoneSnapshot(player, false);
            }
        }
    }

    /**
     * 在读取联系人并打包快照前，按已加载休息站实时站名校正手机 NBT 中的联系人别名（不强行加载未加载区块）。
     */
    private static boolean reconcileLoadedStationAliases(ServerPlayer player, ItemStack phone) {
        if (phone.isEmpty() || player.server == null) return false;
        List<ProgravityPhoneItem.ContactEntry> contacts = ProgravityPhoneItem.getContacts(phone);
        boolean changed = false;
        for (int i = 0; i < contacts.size(); i++) {
            ProgravityPhoneItem.ContactEntry c = contacts.get(i);
            if (!c.isStation()) continue;
            MaidRestStationBlockEntity station = StationWarpHelper.resolveStation(
                player.server, c.dimension(), c.pos(), false
            );
            if (station == null) continue;
            String liveName = ProgravityPhoneItem.sanitizeAlias(station.getStationName());
            if (!liveName.isBlank() && !liveName.equals(c.alias())) {
                if (ProgravityPhoneItem.forceSetContactAlias(phone, i, liveName)) {
                    changed = true;
                }
            }
        }
        return changed;
    }

    public static void sendFullPhoneSnapshot(ServerPlayer player, boolean openScreen) {
        ItemStack phone = findHeldPhone(player);
        if (!phone.isEmpty() && reconcileLoadedStationAliases(player, phone)) {
            player.getInventory().setChanged();
            player.inventoryMenu.broadcastChanges();
            if (player.containerMenu != null && player.containerMenu != player.inventoryMenu) {
                player.containerMenu.broadcastChanges();
            }
        }
        List<ProgravityPhoneItem.ContactEntry> contactList = phone.isEmpty()
            ? List.of()
            : ProgravityPhoneItem.getContacts(phone);
        List<String> keys = new ArrayList<>();
        ListTag contactsMeta = new ListTag();
        for (ProgravityPhoneItem.ContactEntry c : contactList) {
            keys.add(c.contactKey());
            CompoundTag ct = new CompoundTag();
            ct.putString("Dim", c.dimension().toString());
            ct.putLong("Pos", c.pos().asLong());
            ct.putString("Alias", c.alias());
            ct.putString("Kind", c.kind().getSerializedName());
            ct.putString("Key", c.contactKey());
            contactsMeta.add(ct);
        }
        int activeIdx = phone.isEmpty() ? -1 : ProgravityPhoneItem.getActiveContactIndex(phone);
        String activeContactKey = (activeIdx >= 0 && activeIdx < keys.size()) ? keys.get(activeIdx) : null;
        CompoundTag syncTag = PhoneWishData.get(player.serverLevel()).buildPhoneSyncTag(player, keys, activeContactKey);
        syncTag.put("Presets", ProgramPresetData.get(player.serverLevel()).buildListTag());
        syncTag.put("SupplyKits", SupplyKitData.get(player.serverLevel()).buildSyncTag(player.serverLevel(), player.getUUID()));

        // 同步手机权威元数据（联系人/当前选中/框选开关/选区），避免依赖延迟一帧的原版 ItemStack 槽位同步
        CompoundTag phoneMeta = new CompoundTag();
        phoneMeta.put("Contacts", contactsMeta);
        phoneMeta.putInt("ActiveIdx", activeIdx);
        phoneMeta.putBoolean("SelectMode", !phone.isEmpty() && ProgravityPhoneItem.isSelectMode(phone));
        boolean hasSel = !phone.isEmpty() && ProgravityPhoneItem.hasCompleteSelection(phone);
        phoneMeta.putBoolean("HasSel", hasSel);
        if (hasSel) {
            BlockPos a = ProgravityPhoneItem.getSelectionPosA(phone);
            BlockPos b = ProgravityPhoneItem.getSelectionPosB(phone);
            if (a != null && b != null) {
                phoneMeta.putLong("SelA", a.asLong());
                phoneMeta.putLong("SelB", b.asLong());
            }
        }
        syncTag.put("PhoneMeta", phoneMeta);

        // P0 #13：强制总字节预算（≤ 1 MiB），彻底避免超过客户端 2 MiB NBT 配额导致断线踢出
        enforcePhoneSnapshotByteBudget(syncTag, activeContactKey);

        PacketDistributor.sendToPlayer(player, new PhoneStateSnapshotPayload(syncTag, openScreen));
    }

    private static void enforcePhoneSnapshotByteBudget(CompoundTag syncTag, @Nullable String activeContactKey) {
        if (isNbtWithinByteLimit(syncTag, MAX_PHONE_SNAPSHOT_NBT_BYTES)) return;

        // 阶段 1：优先压缩非当前活跃联系人的历史消息至最近 3 条
        trimSnapshotChats(syncTag, activeContactKey, 3, Integer.MAX_VALUE);
        if (isNbtWithinByteLimit(syncTag, MAX_PHONE_SNAPSHOT_NBT_BYTES)) return;

        // 阶段 2：压缩活跃联系人消息至最近 20 条，非活跃清空（点选切换时再按需加载）
        trimSnapshotChats(syncTag, activeContactKey, 0, 20);
        if (isNbtWithinByteLimit(syncTag, MAX_PHONE_SNAPSHOT_NBT_BYTES)) return;

        // 阶段 3：若补给套组累计 NBT 过大，按尾部逐条裁剪直至满足预算
        if (syncTag.contains("SupplyKits", Tag.TAG_LIST)) {
            ListTag kits = syncTag.getList("SupplyKits", Tag.TAG_COMPOUND);
            while (!kits.isEmpty() && !isNbtWithinByteLimit(syncTag, MAX_PHONE_SNAPSHOT_NBT_BYTES)) {
                kits.remove(kits.size() - 1);
            }
        }
        if (isNbtWithinByteLimit(syncTag, MAX_PHONE_SNAPSHOT_NBT_BYTES)) return;

        // 阶段 4：极端情况下裁剪预设与剩余聊天，确保绝不触发 2 MiB 解码断线
        if (syncTag.contains("Presets", Tag.TAG_LIST)) {
            ListTag presets = syncTag.getList("Presets", Tag.TAG_COMPOUND);
            while (!presets.isEmpty() && !isNbtWithinByteLimit(syncTag, MAX_PHONE_SNAPSHOT_NBT_BYTES)) {
                presets.remove(presets.size() - 1);
            }
        }
        if (!isNbtWithinByteLimit(syncTag, MAX_PHONE_SNAPSHOT_NBT_BYTES)) {
            trimSnapshotChats(syncTag, activeContactKey, 0, 5);
            BiocomputerMaidBridge.LOGGER.warn("PhoneStateSnapshotPayload exceeded {} bytes budget and was truncated.", MAX_PHONE_SNAPSHOT_NBT_BYTES);
        }
    }

    private static void trimSnapshotChats(CompoundTag syncTag, @Nullable String activeContactKey, int inactiveLimit, int activeLimit) {
        if (!syncTag.contains("ContactsData", Tag.TAG_COMPOUND)) return;
        CompoundTag contactsData = syncTag.getCompound("ContactsData");
        for (String key : contactsData.getAllKeys()) {
            CompoundTag ct = contactsData.getCompound(key);
            if (!ct.contains("Messages", Tag.TAG_LIST)) continue;
            int limit = key.equals(activeContactKey) ? activeLimit : inactiveLimit;
            ListTag msgs = ct.getList("Messages", Tag.TAG_COMPOUND);
            if (msgs.size() > limit) {
                ListTag trimmed = new ListTag();
                int start = Math.max(0, msgs.size() - limit);
                for (int i = start; i < msgs.size(); i++) {
                    trimmed.add(msgs.getCompound(i));
                }
                ct.put("Messages", trimmed);
            }
        }
    }

    private static void handleRequestSync(PhoneRequestSyncPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            // P1 #8：必须手持手机或已打开手机界面，且对所有同步请求（含 openScreenAfterSync=true）强制速率限制
            if (findHeldPhone(sp).isEmpty() && !(sp.containerMenu instanceof ProgravityPhoneMenu)) return;
            long now = sp.serverLevel().getGameTime();
            if (payload.openScreenAfterSync()) {
                Long lastOpen = LAST_OPEN_SYNC_REQUEST_TICK.get(sp.getUUID());
                if (lastOpen != null && now >= lastOpen && (now - lastOpen) < OPEN_SYNC_COOLDOWN_TICKS) {
                    return;
                }
                if (LAST_OPEN_SYNC_REQUEST_TICK.size() > 512) {
                    LAST_OPEN_SYNC_REQUEST_TICK.clear();
                }
                LAST_OPEN_SYNC_REQUEST_TICK.put(sp.getUUID(), now);
            } else {
                Long last = LAST_SYNC_REQUEST_TICK.get(sp.getUUID());
                if (last != null && now >= last && (now - last) < SYNC_REQUEST_COOLDOWN_TICKS) {
                    return;
                }
                if (LAST_SYNC_REQUEST_TICK.size() > 512) {
                    LAST_SYNC_REQUEST_TICK.clear();
                }
                LAST_SYNC_REQUEST_TICK.put(sp.getUUID(), now);
            }
            sendFullPhoneSnapshot(sp, payload.openScreenAfterSync());
        });
    }

    private static void handleMarkPoint(PhoneMarkPointPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            ItemStack phone = findHeldPhone(sp);
            if (phone.isEmpty()) return;
            BlockPos target = payload.targetPos();
            if (target.distSqr(sp.blockPosition()) > 64.0 * 64.0) return;
            // 服务端兜底：若目标为女仆休息站或能工智人且正在潜行，直接走联系人绑定而非框选
            if ((sp.isSecondaryUseActive() || sp.isShiftKeyDown())
                && ProgravityPhoneItem.tryBindContactAt(sp, sp.serverLevel(), phone, target)) {
                return;
            }
            ProgravityPhoneItem.handleSelectionClick(sp, sp.serverLevel(), phone, target);
            sendFullPhoneSnapshot(sp, false);
        });
    }

    private static void handleResizeBox(PhoneResizeBoxPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            ServerLevel sl = sp.serverLevel();
            ItemStack phone = findHeldPhone(sp);
            if (phone.isEmpty()) return;
            BlockPos min = new BlockPos(
                Math.min(payload.minPos().getX(), payload.maxPos().getX()),
                Math.min(payload.minPos().getY(), payload.maxPos().getY()),
                Math.min(payload.minPos().getZ(), payload.maxPos().getZ())
            );
            BlockPos max = new BlockPos(
                Math.max(payload.minPos().getX(), payload.maxPos().getX()),
                Math.max(payload.minPos().getY(), payload.maxPos().getY()),
                Math.max(payload.minPos().getZ(), payload.maxPos().getZ())
            );
            if (min.distSqr(sp.blockPosition()) > MAX_BOX_EDIT_DIST_SQR
                || max.distSqr(sp.blockPosition()) > MAX_BOX_EDIT_DIST_SQR) {
                return;
            }
            int sx = max.getX() - min.getX() + 1;
            int sy = max.getY() - min.getY() + 1;
            int sz = max.getZ() - min.getZ() + 1;
            long vol = (long) sx * sy * sz;
            if (sx > 32 || sy > 32 || sz > 32 || vol > PreciousBlockScanner.MAX_SCAN_VOLUME) {
                sp.displayClientMessage(Component.translatable("message.biocomputer_maid_bridge.sel_too_large"), true);
                return;
            }
            ProgravityPhoneItem.setSelectionPosA(phone, sl.dimension().location(), min);
            ProgravityPhoneItem.setSelectionPosB(phone, max);
            Map<String, Integer> precious = PreciousBlockScanner.scan(sl, min, max);
            ProgravityPhoneItem.setPreciousConfirmed(phone, precious.isEmpty());
            sp.displayClientMessage(Component.translatable(
                precious.isEmpty() ? "message.biocomputer_maid_bridge.sel_resized" : "message.biocomputer_maid_bridge.sel_resized_precious",
                sx, sy, sz, vol
            ), true);
            sendFullPhoneSnapshot(sp, false);
        });
    }

    private static void handleSendWish(PhoneSendWishPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            ServerLevel level = sp.serverLevel();
            ItemStack phone = findHeldPhone(sp);
            if (phone.isEmpty()) return;

            String wishName = payload.wishName() == null ? "" : payload.wishName().trim();
            String compKey = payload.computerKey() == null ? "" : payload.computerKey().trim();
            if (wishName.isBlank() || wishName.length() > 64) return;
            if (!isValidContactKey(compKey) || !hasBoundContact(phone, compKey)) return;

            // 若目标为女仆休息站联系人，兼容识别文字关键词并走直连派单（绝不进入能工智人死队列）
            if (PhoneWishData.isStationKey(compKey)) {
                StationCommand mapped = matchTextToStationCommand(wishName);
                if (mapped == null) {
                    PhoneWishData.get(level).recordPlayerChat(level, sp.getUUID(), compKey, sp.getGameProfile().getName(), wishName, "");
                    PhoneWishData.get(level).pushDirectNotification(
                        level, sp.getUUID(), compKey, StationMessages.directStationSender(),
                        Component.translatable("message.biocomputer_maid_bridge.direct.use_drawer_hint"), true
                    );
                    sendFullPhoneSnapshot(sp, false);
                    return;
                }
                executeStationDirectCommand(
                    sp, phone,
                    new StationDirectCommandPayload(
                        compKey, mapped, "", payload.useSelectionBox(), payload.schematicInventorySlot(),
                        payload.itemId(), payload.itemCount(), payload.itemStackTag(), payload.extraItemListTag(), payload.listSummary()
                    )
                );
                return;
            }

            CompoundTag rawStackTag = payload.itemStackTag() == null ? new CompoundTag() : payload.itemStackTag();
            if (!rawStackTag.isEmpty() && !isNbtWithinByteLimit(rawStackTag, MAX_SINGLE_STACK_NBT_BYTES)) {
                BiocomputerMaidBridge.LOGGER.debug("Rejected oversized wish itemStackTag from {}", sp.getGameProfile().getName());
                return;
            }
            CompoundTag sanitizedListTag = sanitizeExtraItemListTag(payload.extraItemListTag());
            if (sanitizedListTag == null) {
                BiocomputerMaidBridge.LOGGER.debug("Rejected oversized wish extraItemListTag from {}", sp.getGameProfile().getName());
                return;
            }

            BlockPos targetPos = sp.blockPosition();
            BlockPos boxMin = null;
            BlockPos boxMax = null;
            boolean forcePrecious = false;

            if (payload.useSelectionBox() && ProgravityPhoneItem.hasCompleteSelection(phone)) {
                ResourceLocation selDim = ProgravityPhoneItem.getSelectionDim(phone);
                if (selDim != null && selDim.equals(level.dimension().location())) {
                    BlockPos a = ProgravityPhoneItem.getSelectionPosA(phone);
                    BlockPos b = ProgravityPhoneItem.getSelectionPosB(phone);
                    if (a != null && b != null) {
                        boxMin = new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
                        boxMax = new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()));
                        targetPos = new BlockPos((boxMin.getX() + boxMax.getX()) / 2, boxMin.getY(), (boxMin.getZ() + boxMax.getZ()) / 2);
                        forcePrecious = ProgravityPhoneItem.isPreciousConfirmed(phone);

                        // 若尚未确认过贵重方块警告，再做一次服务端兜底扫描
                        if (!forcePrecious) {
                            Map<String, Integer> precious = PreciousBlockScanner.scan(level, boxMin, boxMax);
                            if (!precious.isEmpty()) {
                                PacketDistributor.sendToPlayer(sp, new PreciousWarningPayload(boxMin, boxMax, toSummaryTag(precious)));
                                return;
                            }
                        }
                    }
                }
            }

            // 读取可选附带蓝图
            String schematicFile = "";
            CompoundTag schematicStackTag = new CompoundTag();
            int slot = payload.schematicInventorySlot();
            if (slot >= 0 && slot < sp.getInventory().getContainerSize()) {
                ItemStack stack = sp.getInventory().getItem(slot);
                if (!stack.isEmpty() && isCreateSchematic(stack)) {
                    schematicStackTag = (CompoundTag) stack.save(level.registryAccess());
                    schematicFile = extractSchematicName(stack);
                }
            }

            String cleanItemId = payload.itemId() == null ? "" : payload.itemId().trim();
            if (cleanItemId.length() > 128) cleanItemId = cleanItemId.substring(0, 128);
            String cleanSummary = payload.listSummary() == null ? "" : payload.listSummary().trim();
            if (cleanSummary.length() > 128) cleanSummary = cleanSummary.substring(0, 128);
            int clampedCount = Math.max(0, Math.min(MAX_WISH_ITEM_COUNT, payload.itemCount()));

            PhoneWishData.WishEnvelope env = new PhoneWishData.WishEnvelope(
                wishName,
                sp.getUUID(),
                sp.getGameProfile().getName(),
                level.dimension().location(),
                targetPos,
                boxMin,
                boxMax,
                forcePrecious,
                schematicFile,
                schematicStackTag,
                cleanItemId,
                clampedCount,
                rawStackTag.isEmpty() ? new CompoundTag() : rawStackTag.copy(),
                sanitizedListTag,
                cleanSummary,
                level.getServer().overworld().getGameTime()
            );

            PhoneWishData.get(level).enqueueWish(level, compKey, env);
            // 发送愿望时播放村民同意“哼~”音效
            BridgeSounds.playSuccess(sp);
            sendFullPhoneSnapshot(sp, false);
        });
    }

    private static void handleStationDirectCommand(StationDirectCommandPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            ItemStack phone = findHeldPhone(sp);
            if (phone.isEmpty()) return;
            executeStationDirectCommand(sp, phone, payload);
        });
    }

    private static void handleStationSerialPlan(StationSerialPlanPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            ItemStack phone = findHeldPhone(sp);
            if (phone.isEmpty()) return;
            List<SerialStepSpec> steps = payload.steps();
            if (steps == null || steps.isEmpty()) return;

            ServerLevel playerLevel = sp.serverLevel();
            String stationKey = payload.stationKey() == null ? "" : payload.stationKey().trim();
            PhoneWishData.ParsedContactKey parsed = PhoneWishData.parseContactKey(stationKey);
            if (parsed == null || !parsed.isStation() || !hasBoundContact(phone, stationKey)) return;

            ServerLevel stationLevel = StationWarpHelper.resolveLevel(sp.server, parsed.dimension());
            MaidRestStationBlockEntity station = StationWarpHelper.resolveStation(sp.server, parsed.dimension(), parsed.pos(), true);
            PhoneWishData wishData = PhoneWishData.get(playerLevel);
            if (stationLevel == null || station == null) {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, StationMessages.directStationSender(),
                    Component.translatable("message.biocomputer_maid_bridge.direct.station_unloaded"), true
                );
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }
            Component stationSender = StationMessages.stationSender(station.getStationName());
            if (!station.canOperatorAccess(sp.getUUID())) {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.no_permission"), true
                );
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }

            boolean sameDim = stationLevel.dimension().equals(playerLevel.dimension());
            boolean farSameDim = sameDim && sp.blockPosition().distSqr(station.getBlockPos()) > StationWarpHelper.WALK_MAX_DISTANCE_SQR;
            boolean anyNeedsSameDim = steps.stream().anyMatch(s -> s.command().requiresSameDimension());
            if (anyNeedsSameDim && (!sameDim || farSameDim) && !station.hasWarpDispatchUpgrade()) {
                Component reason = Component.translatable(!sameDim
                    ? "message.biocomputer_maid_bridge.direct.need_warp_dim"
                    : "message.biocomputer_maid_bridge.direct.need_warp_distance");
                wishData.pushDirectNotification(playerLevel, sp.getUUID(), stationKey, stationSender, reason, true);
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }

            BlockPos targetPos = sp.blockPosition();
            BlockPos boxMin = null;
            BlockPos boxMax = null;
            boolean forcePrecious = false;
            boolean anyDestructive = steps.stream().anyMatch(s -> s.command().isDestructive());
            if (payload.useSelectionBox() && ProgravityPhoneItem.hasCompleteSelection(phone)) {
                ResourceLocation selDim = ProgravityPhoneItem.getSelectionDim(phone);
                if (selDim != null && selDim.equals(playerLevel.dimension().location())) {
                    BlockPos a = ProgravityPhoneItem.getSelectionPosA(phone);
                    BlockPos b = ProgravityPhoneItem.getSelectionPosB(phone);
                    if (a != null && b != null) {
                        boxMin = new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
                        boxMax = new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()));
                        targetPos = new BlockPos((boxMin.getX() + boxMax.getX()) / 2, boxMin.getY(), (boxMin.getZ() + boxMax.getZ()) / 2);
                        forcePrecious = ProgravityPhoneItem.isPreciousConfirmed(phone);
                        if (anyDestructive && !forcePrecious) {
                            Map<String, Integer> precious = PreciousBlockScanner.scan(playerLevel, boxMin, boxMax);
                            if (!precious.isEmpty()) {
                                PacketDistributor.sendToPlayer(sp, new PreciousWarningPayload(boxMin, boxMax, toSummaryTag(precious)));
                                return;
                            }
                        }
                    }
                }
            }

            boolean anyNeedsWorldModify = steps.stream().anyMatch(s -> isWorldModifyingCommand(s.command()));
            if (anyNeedsWorldModify && !canPlayerModifyTargetArea(playerLevel, sp, targetPos, boxMin, boxMax)) {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.serial.no_area_permission"), true
                );
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }

            // 单步且无需链式串联的特殊命令直接走原执行器（完整保留蓝图/武装支援/背包补货/召回等专用分支）
            if (steps.size() == 1 && (steps.getFirst().extraArg() == null || steps.getFirst().extraArg().isBlank())) {
                SerialStepSpec only = steps.getFirst();
                executeStationDirectCommand(sp, phone, new StationDirectCommandPayload(
                    stationKey, only.command(), only.ioTag(), payload.useSelectionBox(),
                    payload.schematicInventorySlot(), only.itemId(), only.itemCount(),
                    new CompoundTag(), new CompoundTag(), ""
                ));
                return;
            }

            // 多步串行方案中拦截无法排队依赖的即时开关类控制指令（如 RECALL_ALL / COMBAT_SUPPORT）
            if (steps.size() > 1) {
                for (SerialStepSpec s : steps) {
                    if (s.command() == StationCommand.RECALL_ALL || s.command() == StationCommand.COMBAT_SUPPORT) {
                        wishData.pushDirectNotification(
                            playerLevel, sp.getUUID(), stationKey, stationSender,
                            Component.translatable(
                                "message.biocomputer_maid_bridge.serial.instant_cmd_not_allowed",
                                s.command().displayComponent()
                            ),
                            true
                        );
                        BridgeSounds.playFail(sp);
                        sendFullPhoneSnapshot(sp, false);
                        return;
                    }
                }
            }

            long now = stationLevel.getGameTime();
            UUID prevBatchId = null;
            int enqueued = 0;
            List<Component> stepLabels = new ArrayList<>();

            for (SerialStepSpec step : steps) {
                StationCommand cmd = step.command();
                String ioTag = truncateForPacket(step.ioTag() == null ? "" : step.ioTag().trim(), 64);
                String itemId = step.itemId() == null ? "" : step.itemId().trim();
                if (itemId.length() > 128) itemId = itemId.substring(0, 128);
                int itemCnt = Math.max(0, Math.min(MAX_WISH_ITEM_COUNT, step.itemCount()));
                String extraArg = step.extraArg() == null ? "" : step.extraArg().trim();

                if (cmd == StationCommand.BUILD_SCHEMATIC) {
                    // 蓝图建造立项后同样挂入串行依赖链，确保真正按顺序执行
                    if (!ModCompat.isCreateLoaded()) continue;
                    ItemStack schStack = ItemStack.EMPTY;
                    String schFile = "";
                    int schSlot = payload.schematicInventorySlot();
                    if (schSlot >= 0 && schSlot < sp.getInventory().getContainerSize()) {
                        ItemStack st = sp.getInventory().getItem(schSlot);
                        if (!st.isEmpty() && isCreateSchematic(st)) {
                            schStack = st;
                            schFile = extractSchematicName(st);
                        }
                    }
                    if (schStack.isEmpty()) continue;
                    CreateCompat.SchematicSessionInfo session = CreateCompat.createSchematicSession(playerLevel, schStack, targetPos, schFile);
                    if (session == null) continue;
                    if (!canPlayerModifyTargetArea(playerLevel, sp, targetPos, session.minPos(), session.maxPos())) {
                        CreateCompat.cleanupSchematicSession(playerLevel, session.jobId());
                        continue;
                    }
                    UUID schBatch = OrderTracker.startBatch(stationKey, 1);
                    StationTaskOrder schOrder = new StationTaskOrder(
                        StationTaskOrder.OrderKind.BUILD_SCHEMATIC, "build_schematic", null,
                        targetPos, 8, 0, ioTag, sp.getUUID(), now, schBatch,
                        boxMin, boxMax, schFile, 0, forcePrecious, stationKey, sp.getUUID(), session.jobId()
                    ).withTargetDimension(playerLevel.dimension().location());
                    if (payload.serial() && prevBatchId != null) {
                        schOrder = schOrder.withDependsOnBatch(prevBatchId);
                    }
                    var res = station.enqueueOrderWithResult(stationLevel, schOrder);
                    if (res.accepted()) {
                        if (!java.util.Objects.equals(res.effectiveBatchId(), schBatch)) {
                            // 命中队列去重，清理本次多余新建的 BuildSession 防泄漏
                            CreateCompat.cleanupSchematicSession(playerLevel, session.jobId());
                        }
                        if (res.effectiveBatchId() != null) prevBatchId = res.effectiveBatchId();
                        enqueued++;
                        stepLabels.add(cmd.displayComponent());
                    } else {
                        CreateCompat.cleanupSchematicSession(playerLevel, session.jobId());
                        OrderTracker.markWorkerDone(schBatch, OrderTracker.STATUS_RECALLED);
                    }
                    continue;
                }

                // 若为背包补货/卸货，先核验背包与仓库存在后再走队列并挂载串行依赖链
                if (cmd == StationCommand.BACKPACK_RESTOCK || cmd == StationCommand.BACKPACK_COLLECT) {
                    if (WirelessIORouter.findPlayerBackpackIOs(station, sp.getUUID(), ioTag).isEmpty()) continue;
                }

                // 若为 FARM_SETUP 且 AI 显式关闭灌溉，编码至 itemId/extraArg 中（默认有水桶即自动浇水）
                String resolvedItemArg = itemId;
                String lowerExtra = extraArg.toLowerCase(Locale.ROOT);
                if (cmd == StationCommand.FARM_SETUP) {
                    if (lowerExtra.contains("no_irrigate") || lowerExtra.contains("noirrigate") || lowerExtra.contains("dry")) {
                        resolvedItemArg = resolvedItemArg.isBlank() ? "no_irrigate" : ("no_irrigate|" + resolvedItemArg);
                    } else if (lowerExtra.contains("irrigate")) {
                        resolvedItemArg = resolvedItemArg.isBlank() ? "irrigate" : ("irrigate|" + resolvedItemArg);
                    }
                }

                // CHUNK_MINING 严禁透传客户端任意 itemId/extraArg，强制由服务端按选区计算范围并校验 2×2 跨度与区块交互权限
                if (cmd == StationCommand.CHUNK_MINING) {
                    ChunkMiningJob.ChunkRange range = ChunkMiningJob.computeRange(boxMin, boxMax, targetPos);
                    if (!range.withinLimit()) {
                        wishData.pushDirectNotification(
                            playerLevel, sp.getUUID(), stationKey, stationSender,
                            Component.translatable(
                                "message.biocomputer_maid_bridge.serial.mining_chunk_limit",
                                range.spanX(), range.spanZ()
                            ),
                            true
                        );
                        continue;
                    }
                    if (!canPlayerModifyMiningChunks(playerLevel, sp, range, targetPos.getY())) {
                        wishData.pushDirectNotification(
                            playerLevel, sp.getUUID(), stationKey, stationSender,
                            Component.translatable("message.biocomputer_maid_bridge.serial.mining_no_permission"),
                            true
                        );
                        continue;
                    }
                    resolvedItemArg = range.encode();
                }

                int boxRadius = (boxMin != null && boxMax != null)
                    ? Math.max(2, Math.min(24, Math.max(boxMax.getX() - boxMin.getX(), boxMax.getZ() - boxMin.getZ()) / 2 + 1))
                    : 8;
                StationTaskOrder order = buildDirectOrder(
                    cmd, stationLevel, playerLevel, station, sp, stationKey, ioTag,
                    targetPos, boxMin, boxMax, boxRadius, forcePrecious,
                    resolvedItemArg, itemCnt, new CompoundTag(), new CompoundTag()
                );
                if (order == null) {
                    continue;
                }
                if (payload.serial() && prevBatchId != null) {
                    order = order.withDependsOnBatch(prevBatchId);
                }
                var res = station.enqueueOrderWithResult(stationLevel, order);
                if (res.accepted()) {
                    if (res.effectiveBatchId() != null) {
                        prevBatchId = res.effectiveBatchId();
                    }
                    enqueued++;
                    Component label = cmd.displayComponent();
                    if (cmd == StationCommand.FARM_SETUP && extraArg.toLowerCase(Locale.ROOT).contains("irrigate")) {
                        label = Component.empty()
                            .append(label)
                            .append(Component.translatable("gui.biocomputer_maid_bridge.ai.action_irrigate_suffix"));
                    }
                    stepLabels.add(label);
                } else {
                    OrderTracker.markWorkerDone(order.batchId(), OrderTracker.STATUS_RECALLED);
                }
            }

            if (enqueued > 0) {
                Component stepsJoined = StationMessages.joinComponents(stepLabels, Component.literal(" → "));
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable(
                        (payload.serial() && enqueued > 1)
                            ? "message.biocomputer_maid_bridge.serial.enqueued_serial"
                            : "message.biocomputer_maid_bridge.serial.enqueued_exec",
                        enqueued, stepsJoined
                    ),
                    false
                );
                BridgeSounds.playSuccess(sp);
            } else {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.serial.queue_full"), true
                );
                BridgeSounds.playFail(sp);
            }
            sendFullPhoneSnapshot(sp, false);
        });
    }

    private static void executeStationDirectCommand(ServerPlayer sp, ItemStack phone, StationDirectCommandPayload payload) {
        ServerLevel playerLevel = sp.serverLevel();
        String stationKey = payload.stationKey() == null ? "" : payload.stationKey().trim();
        PhoneWishData.ParsedContactKey parsed = PhoneWishData.parseContactKey(stationKey);
        if (parsed == null || !parsed.isStation() || !hasBoundContact(phone, stationKey)) return;

        ServerLevel stationLevel = StationWarpHelper.resolveLevel(sp.server, parsed.dimension());
        MaidRestStationBlockEntity station = StationWarpHelper.resolveStation(sp.server, parsed.dimension(), parsed.pos(), true);
        PhoneWishData wishData = PhoneWishData.get(playerLevel);
        if (stationLevel == null || station == null) {
            wishData.pushDirectNotification(
                playerLevel, sp.getUUID(), stationKey, StationMessages.directStationSender(),
                Component.translatable("message.biocomputer_maid_bridge.direct.station_unloaded"), true
            );
            BridgeSounds.playFail(sp);
            sendFullPhoneSnapshot(sp, false);
            return;
        }

        Component stationSender = StationMessages.stationSender(station.getStationName());
        if (!station.canOperatorAccess(sp.getUUID())) {
            wishData.pushDirectNotification(
                playerLevel, sp.getUUID(), stationKey, stationSender,
                Component.translatable("message.biocomputer_maid_bridge.no_permission"), true
            );
            BridgeSounds.playFail(sp);
            sendFullPhoneSnapshot(sp, false);
            return;
        }

        StationCommand cmd = payload.command();
        boolean sameDim = stationLevel.dimension().equals(playerLevel.dimension());
        boolean farSameDim = sameDim && sp.blockPosition().distSqr(station.getBlockPos()) > StationWarpHelper.WALK_MAX_DISTANCE_SQR;
        if (cmd.requiresSameDimension() && (!sameDim || farSameDim) && !station.hasWarpDispatchUpgrade()) {
            Component reason = Component.translatable(!sameDim
                ? "message.biocomputer_maid_bridge.direct.need_warp_dim_field"
                : "message.biocomputer_maid_bridge.direct.need_warp_distance");
            wishData.pushDirectNotification(playerLevel, sp.getUUID(), stationKey, stationSender, reason, true);
            BridgeSounds.playFail(sp);
            sendFullPhoneSnapshot(sp, false);
            return;
        }

        boolean usesItemAttach = cmd.usesItemAttachment();
        CompoundTag rawStackTag = (usesItemAttach && payload.itemStackTag() != null) ? payload.itemStackTag() : new CompoundTag();
        if (usesItemAttach && !rawStackTag.isEmpty() && !isNbtWithinByteLimit(rawStackTag, MAX_SINGLE_STACK_NBT_BYTES)) return;
        CompoundTag sanitizedListTag = usesItemAttach ? sanitizeExtraItemListTag(payload.extraItemListTag()) : new CompoundTag();
        if (sanitizedListTag == null) return;

        BlockPos targetPos = sp.blockPosition();
        BlockPos boxMin = null;
        BlockPos boxMax = null;
        boolean forcePrecious = false;

        if (payload.useSelectionBox() && ProgravityPhoneItem.hasCompleteSelection(phone)) {
            ResourceLocation selDim = ProgravityPhoneItem.getSelectionDim(phone);
            if (selDim != null && selDim.equals(playerLevel.dimension().location())) {
                BlockPos a = ProgravityPhoneItem.getSelectionPosA(phone);
                BlockPos b = ProgravityPhoneItem.getSelectionPosB(phone);
                if (a != null && b != null) {
                    boxMin = new BlockPos(Math.min(a.getX(), b.getX()), Math.min(a.getY(), b.getY()), Math.min(a.getZ(), b.getZ()));
                    boxMax = new BlockPos(Math.max(a.getX(), b.getX()), Math.max(a.getY(), b.getY()), Math.max(a.getZ(), b.getZ()));
                    targetPos = new BlockPos((boxMin.getX() + boxMax.getX()) / 2, boxMin.getY(), (boxMin.getZ() + boxMax.getZ()) / 2);
                    forcePrecious = ProgravityPhoneItem.isPreciousConfirmed(phone);

                    if (cmd.isDestructive() && !forcePrecious) {
                        Map<String, Integer> precious = PreciousBlockScanner.scan(playerLevel, boxMin, boxMax);
                        if (!precious.isEmpty()) {
                            PacketDistributor.sendToPlayer(sp, new PreciousWarningPayload(boxMin, boxMax, toSummaryTag(precious)));
                            return;
                        }
                    }
                }
            }
        }

        if (isWorldModifyingCommand(cmd) && !canPlayerModifyTargetArea(playerLevel, sp, targetPos, boxMin, boxMax)) {
            wishData.pushDirectNotification(
                playerLevel, sp.getUUID(), stationKey, stationSender,
                Component.translatable("message.biocomputer_maid_bridge.direct.no_area_permission"), true
            );
            BridgeSounds.playFail(sp);
            sendFullPhoneSnapshot(sp, false);
            return;
        }
        if ((cmd == StationCommand.SMART_SMELT || cmd == StationCommand.BREW_POTION || cmd == StationCommand.COMPOST)
            && !stationLevel.mayInteract(sp, station.getBlockPos())) {
            wishData.pushDirectNotification(
                playerLevel, sp.getUUID(), stationKey, stationSender,
                Component.translatable("message.biocomputer_maid_bridge.direct.no_station_workshop_permission"), true
            );
            BridgeSounds.playFail(sp);
            sendFullPhoneSnapshot(sp, false);
            return;
        }
        // P0 #5：平铺填坑入口拒绝携带容器内容或自定义组件的方块物品，防止永久销毁潜影盒内容物或定制数据
        if (cmd == StationCommand.TERRAFORM_FILL && !rawStackTag.isEmpty()) {
            ItemStack fillSample = ItemStack.parseOptional(playerLevel.registryAccess(), rawStackTag);
            if (!fillSample.isEmpty() && !com.lingsan1225.maiddispatch.maid.jobs.CraftingBridgeService.isPlainIngredientStack(fillSample)) {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.direct.fill_plain_only", fillSample.getHoverName()),
                    true
                );
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }
        }

        String ioTag = truncateForPacket(payload.ioTag() == null ? "" : payload.ioTag().trim(), 64);
        String cleanItemId = usesItemAttach && payload.itemId() != null ? payload.itemId().trim() : "";
        if (cleanItemId.length() > 128) cleanItemId = cleanItemId.substring(0, 128);
        String cleanSummary = usesItemAttach && payload.listSummary() != null ? payload.listSummary().trim() : "";
        if (cleanSummary.length() > 128) cleanSummary = cleanSummary.substring(0, 128);
        int clampedCount = usesItemAttach ? Math.max(0, Math.min(MAX_WISH_ITEM_COUNT, payload.itemCount())) : 0;

        // 读取可选附带蓝图
        ItemStack schematicStack = ItemStack.EMPTY;
        String schematicFile = "";
        int slot = payload.schematicInventorySlot();
        if (slot >= 0 && slot < sp.getInventory().getContainerSize()) {
            ItemStack st = sp.getInventory().getItem(slot);
            if (!st.isEmpty() && isCreateSchematic(st)) {
                schematicStack = st;
                schematicFile = extractSchematicName(st);
            }
        }

        // 记录玩家直连指令气泡
        Component attachComp = buildDirectAttachmentComponent(cmd, targetPos, boxMin, boxMax, schematicFile, cleanItemId, clampedCount, cleanSummary);
        wishData.recordPlayerChat(playerLevel, sp.getUUID(), stationKey, sp.getGameProfile().getName(), cmd.displayComponent(), attachComp);

        // 1. 全队召回
        if (cmd == StationCommand.RECALL_ALL) {
            int recalled = station.recallMaids(stationLevel, "");
            wishData.pushDirectNotification(
                playerLevel, sp.getUUID(), stationKey, stationSender,
                recalled > 0
                    ? Component.translatable("message.biocomputer_maid_bridge.direct.recall_done", recalled)
                    : Component.translatable("message.biocomputer_maid_bridge.direct.recall_empty"),
                false
            );
            BridgeSounds.playSuccess(sp);
            sendFullPhoneSnapshot(sp, false);
            return;
        }

        // 1.5 开关式「女仆支援（武装空降）」
        if (cmd == StationCommand.COMBAT_SUPPORT) {
            int activeSupport = station.getActiveCombatSupportCount(stationLevel);
            if (activeSupport > 0) {
                var res = station.withdrawCombatSupport(stationLevel);
                Component base = res.totalDepositedLoot() > 0
                    ? Component.translatable(
                        "message.biocomputer_maid_bridge.support.withdraw_base_loot",
                        res.recalledCount(), res.totalReturnedItems(), res.totalDepositedLoot()
                    )
                    : Component.translatable(
                        "message.biocomputer_maid_bridge.support.withdraw_base",
                        res.recalledCount(), res.totalReturnedItems()
                    );
                Component msg;
                if (res.lostCount() > 0 && res.unreturnedCount() > 0) {
                    msg = Component.translatable(
                        "message.biocomputer_maid_bridge.support.withdraw_with_both",
                        base, res.lostCount(), res.lostDetailsSummaryComponent(),
                        res.unreturnedCount(), res.unreturnedDetailsSummaryComponent()
                    );
                } else if (res.lostCount() > 0) {
                    msg = Component.translatable(
                        "message.biocomputer_maid_bridge.support.withdraw_with_lost",
                        base, res.lostCount(), res.lostDetailsSummaryComponent()
                    );
                } else if (res.unreturnedCount() > 0) {
                    msg = Component.translatable(
                        "message.biocomputer_maid_bridge.support.withdraw_with_unreturned",
                        base, res.unreturnedCount(), res.unreturnedDetailsSummaryComponent()
                    );
                } else {
                    msg = Component.translatable("message.biocomputer_maid_bridge.support.withdraw_clean", base);
                }
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    msg,
                    res.lostCount() > 0 || res.unreturnedCount() > 0
                );
                BridgeSounds.playSuccess(sp);
            } else {
                if (!station.hasWarpDispatchUpgrade()) {
                    wishData.pushDirectNotification(
                        playerLevel, sp.getUUID(), stationKey, stationSender,
                        Component.translatable("message.biocomputer_maid_bridge.support.need_warp_upgrade"), true
                    );
                    BridgeSounds.playFail(sp);
                } else {
                    var res = station.deployCombatSupport(stationLevel, sp, stationKey);
                    if (res.deployedCount() > 0) {
                        Component healNote = null;
                        if (res.recoveredLegacyCount() > 0 && res.lostReleasedCount() > 0) {
                            healNote = Component.translatable(
                                "message.biocomputer_maid_bridge.support.deploy_heal_both",
                                res.recoveredLegacyCount(), res.lostReleasedCount()
                            );
                        } else if (res.recoveredLegacyCount() > 0) {
                            healNote = Component.translatable(
                                "message.biocomputer_maid_bridge.support.deploy_heal_recovered",
                                res.recoveredLegacyCount()
                            );
                        } else if (res.lostReleasedCount() > 0) {
                            healNote = Component.translatable(
                                "message.biocomputer_maid_bridge.support.deploy_heal_lost",
                                res.lostReleasedCount()
                            );
                        }

                        Component msg;
                        if (res.totalEquippedSlots() > 0) {
                            msg = healNote != null
                                ? Component.translatable(
                                    "message.biocomputer_maid_bridge.support.deploy_ok_with_heal",
                                    res.deployedCount(), res.totalEquippedSlots(), healNote
                                )
                                : Component.translatable(
                                    "message.biocomputer_maid_bridge.support.deploy_ok",
                                    res.deployedCount(), res.totalEquippedSlots()
                                );
                        } else {
                            Component reasonComp = res.zeroEquipReasonComponent() != null
                                ? res.zeroEquipReasonComponent()
                                : Component.translatable("message.biocomputer_maid_bridge.support.zero_equip.default");
                            msg = healNote != null
                                ? Component.translatable(
                                    "message.biocomputer_maid_bridge.support.deploy_no_gear_with_heal",
                                    res.deployedCount(), reasonComp, healNote
                                )
                                : Component.translatable(
                                    "message.biocomputer_maid_bridge.support.deploy_no_gear",
                                    res.deployedCount(), reasonComp
                                );
                        }
                        wishData.pushDirectNotification(
                            playerLevel, sp.getUUID(), stationKey, stationSender, msg, false
                        );
                        BridgeSounds.playSuccess(sp);
                    } else {
                        Component failComp = res.failureReasonComponent() != null
                            ? res.failureReasonComponent()
                            : Component.translatable("message.biocomputer_maid_bridge.support.no_idle_maid");
                        wishData.pushDirectNotification(
                            playerLevel, sp.getUUID(), stationKey, stationSender, failComp, true
                        );
                        BridgeSounds.playFail(sp);
                    }
                }
            }
            sendFullPhoneSnapshot(sp, false);
            return;
        }

        // 2. 蓝图协作建造（支持跨维度在 playerLevel 上立项；需安装机械动力）
        if (cmd == StationCommand.BUILD_SCHEMATIC) {
            if (!ModCompat.isCreateLoaded()) {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.direct.schematic_no_create"), true
                );
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }
            if (schematicStack.isEmpty()) {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.direct.schematic_missing"), true
                );
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }
            CreateCompat.SchematicSessionInfo session = CreateCompat.createSchematicSession(
                playerLevel, schematicStack, targetPos, schematicFile
            );
            if (session == null) {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.direct.schematic_load_failed", schematicFile), true
                );
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }
            if (!canPlayerModifyTargetArea(playerLevel, sp, targetPos, session.minPos(), session.maxPos())) {
                CreateCompat.cleanupSchematicSession(playerLevel, session.jobId());
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.direct.schematic_no_permission"), true
                );
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }
            StationTaskOrder baseOrder = new StationTaskOrder(
                StationTaskOrder.OrderKind.BUILD_SCHEMATIC,
                "build_schematic",
                null,
                targetPos,
                8,
                0,
                ioTag,
                sp.getUUID(),
                stationLevel.getGameTime(),
                null,
                boxMin,
                boxMax,
                schematicFile,
                0,
                forcePrecious,
                stationKey,
                sp.getUUID(),
                session.jobId()
            ).withTargetDimension(playerLevel.dimension().location());
            int recruited = station.enqueueCollaborativeSchematicBuild(stationLevel, baseOrder, session.jobId());
            if (recruited <= 0) {
                CreateCompat.cleanupSchematicSession(playerLevel, session.jobId());
            }
            wishData.pushDirectNotification(
                playerLevel, sp.getUUID(), stationKey, stationSender,
                recruited > 0
                    ? Component.translatable(
                        "message.biocomputer_maid_bridge.direct.schematic_started",
                        session.schematicName(), session.clearCount(), session.buildCount()
                    )
                    : Component.translatable("message.biocomputer_maid_bridge.direct.schematic_queue_full", session.schematicName()),
                recruited <= 0
            );
            BridgeSounds.playSuccess(sp);
            sendFullPhoneSnapshot(sp, false);
            return;
        }

        // 3. 校验需附带物品或精妙背包隙间的指令
        boolean hasItemOrList = !cleanItemId.isBlank() || !rawStackTag.isEmpty() || !sanitizedListTag.isEmpty();
        if (cmd == StationCommand.TERRAFORM_FILL && cleanItemId.isBlank() && rawStackTag.isEmpty()) {
            wishData.pushDirectNotification(
                playerLevel, sp.getUUID(), stationKey, stationSender,
                Component.translatable("message.biocomputer_maid_bridge.direct.fill_need_block"), true
            );
            BridgeSounds.playFail(sp);
            sendFullPhoneSnapshot(sp, false);
            return;
        }
        if ((cmd == StationCommand.COURIER_SORT || cmd == StationCommand.BACKPACK_RESTOCK) && !hasItemOrList) {
            wishData.pushDirectNotification(
                playerLevel, sp.getUUID(), stationKey, stationSender,
                Component.translatable("message.biocomputer_maid_bridge.direct.supply_need_item"), true
            );
            BridgeSounds.playFail(sp);
            sendFullPhoneSnapshot(sp, false);
            return;
        }
        if (cmd == StationCommand.BACKPACK_RESTOCK) {
            if (WirelessIORouter.findPlayerBackpackIOs(station, sp.getUUID(), ioTag).isEmpty()) {
                Component missingIoMsg = (ioTag != null && !ioTag.isBlank())
                    ? Component.translatable("message.biocomputer_maid_bridge.direct.courier_missing_io_tag", BackpackCourierBinding.displayLabelComponent(ioTag))
                    : Component.translatable("message.biocomputer_maid_bridge.direct.courier_missing_io");
                wishData.pushDirectNotification(playerLevel, sp.getUUID(), stationKey, stationSender, missingIoMsg, true);
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }
            boolean hasWithdrawSource = !WirelessIORouter.resolveNonBackpackStorageIOs(station, false, "", sp.getUUID()).isEmpty()
                || !WirelessIORouter.resolveFreeWorkspaceStorageContainers(stationLevel, station, sp.getUUID()).isEmpty();
            if (!hasWithdrawSource) {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.direct.restock_no_source"), true
                );
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }
        }
        if (cmd == StationCommand.BACKPACK_COLLECT) {
            if (WirelessIORouter.findPlayerBackpackIOs(station, sp.getUUID(), ioTag).isEmpty()) {
                Component missingIoMsg = (ioTag != null && !ioTag.isBlank())
                    ? Component.translatable("message.biocomputer_maid_bridge.direct.courier_missing_io_tag", BackpackCourierBinding.displayLabelComponent(ioTag))
                    : Component.translatable("message.biocomputer_maid_bridge.direct.courier_missing_io");
                wishData.pushDirectNotification(playerLevel, sp.getUUID(), stationKey, stationSender, missingIoMsg, true);
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }
            boolean hasDepositDest = !WirelessIORouter.resolveNonBackpackStorageIOs(station, true, "", sp.getUUID()).isEmpty()
                || !WirelessIORouter.resolveFreeWorkspaceStorageContainers(stationLevel, station, sp.getUUID()).isEmpty();
            if (!hasDepositDest) {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.direct.collect_no_dest"), true
                );
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }
        }

        // 3.5 全站广播卸货：遍历全部携带可卸物品的空闲女仆，杜绝只派 1 名空包女仆空跑（P1 #5：放行本人精妙背包快递隙间）
        if (cmd == StationCommand.DEPOSIT) {
            if (WirelessIORouter.resolveRouteNavigationTarget(stationLevel, station, true, ioTag, sp.getUUID(), true) == null) {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.direct.deposit_no_dest"), true
                );
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }
            StationTaskOrder baseDep = new StationTaskOrder(
                StationTaskOrder.OrderKind.DEPOSIT, "deposit", null,
                station.getBlockPos(), 4, 0, ioTag, sp.getUUID(), stationLevel.getGameTime(), null,
                null, null, "", 0, false, stationKey, sp.getUUID(), null
            );
            int dispatched = station.dispatchDepositForAllWithItems(stationLevel, baseDep);
            if (dispatched > 0) {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.direct.deposit_dispatched", dispatched), false
                );
                BridgeSounds.playSuccess(sp);
            } else {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.direct.deposit_nothing"), false
                );
            }
            sendFullPhoneSnapshot(sp, false);
            return;
        }

        // 3.6 Phase 3 区块挖矿 2×2 区块跨度与目标区块权限校验（超限或无权限立即友好拒绝）
        if (cmd == StationCommand.CHUNK_MINING) {
            ChunkMiningJob.ChunkRange range = ChunkMiningJob.computeRange(boxMin, boxMax, targetPos);
            if (!range.withinLimit()) {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.direct.mining_chunk_limit", range.spanX(), range.spanZ()),
                    true
                );
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }
            if (!canPlayerModifyMiningChunks(playerLevel, sp, range, targetPos.getY())) {
                wishData.pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey, stationSender,
                    Component.translatable("message.biocomputer_maid_bridge.direct.mining_no_permission"),
                    true
                );
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }
            cleanItemId = range.encode();
        }

        // 4. 构造通用 StationTaskOrder 并直接入队休息站
        int boxRadius = (boxMin != null && boxMax != null)
            ? Math.max(2, Math.min(24, Math.max(boxMax.getX() - boxMin.getX(), boxMax.getZ() - boxMin.getZ()) / 2 + 1))
            : 8;

        StationTaskOrder order = buildDirectOrder(
            cmd, stationLevel, playerLevel, station, sp, stationKey, ioTag,
            targetPos, boxMin, boxMax, boxRadius, forcePrecious,
            cleanItemId, clampedCount, rawStackTag, sanitizedListTag
        );
        if (order == null) return;

        boolean accepted = station.enqueueOrder(stationLevel, order);
        if (!accepted) {
            OrderTracker.markWorkerDone(order.batchId(), OrderTracker.STATUS_FAILED);
            wishData.pushDirectNotification(
                playerLevel, sp.getUUID(), stationKey, stationSender,
                Component.translatable("message.biocomputer_maid_bridge.direct.queue_full", MaidRestStationBlockEntity.MAX_QUEUE_SIZE),
                true
            );
            BridgeSounds.playFail(sp);
        } else {
            int idleNow = station.getIdleWorkingMaidCount(stationLevel);
            int qSize = station.getQueueSize();
            Component statusNote = qSize > 0
                ? Component.translatable("message.biocomputer_maid_bridge.direct.accepted_queued", cmd.displayComponent(), qSize)
                : Component.translatable("message.biocomputer_maid_bridge.direct.accepted_dispatched", cmd.displayComponent(), idleNow);
            wishData.pushDirectNotification(playerLevel, sp.getUUID(), stationKey, stationSender, statusNote, false);
            BridgeSounds.playSuccess(sp);
        }
        sendFullPhoneSnapshot(sp, false);
    }

    @Nullable
    private static StationTaskOrder buildDirectOrder(
        StationCommand cmd,
        ServerLevel stationLevel,
        ServerLevel playerLevel,
        MaidRestStationBlockEntity station,
        ServerPlayer sp,
        String stationKey,
        String ioTag,
        BlockPos targetPos,
        @Nullable BlockPos boxMin,
        @Nullable BlockPos boxMax,
        int boxRadius,
        boolean forcePrecious,
        String itemId,
        int itemCount,
        CompoundTag rawStackTag,
        CompoundTag sanitizedListTag
    ) {
        long now = stationLevel.getGameTime();
        ResourceLocation targetDim = playerLevel.dimension().location();
        java.util.UUID batchId = OrderTracker.startBatch(stationKey, 1);
        CompoundTag stackCopy = rawStackTag.isEmpty() ? null : rawStackTag.copy();
        CompoundTag listCopy = sanitizedListTag.isEmpty() ? null : sanitizedListTag.copy();

        StationTaskOrder raw = switch (cmd) {
            case TERRAFORM_CLEAR -> new StationTaskOrder(
                StationTaskOrder.OrderKind.TERRAFORM_CLEAR, "terraform_clear", null,
                targetPos, boxRadius, 0, ioTag, sp.getUUID(), now, batchId,
                boxMin, boxMax, "", 0, forcePrecious, stationKey, sp.getUUID(), null
            );
            case TERRAFORM_FILL -> new StationTaskOrder(
                StationTaskOrder.OrderKind.TERRAFORM_FILL, "terraform_fill", null,
                targetPos, boxMin == null ? 3 : boxRadius, 0, ioTag, sp.getUUID(), now, batchId,
                boxMin, boxMax, itemId, itemCount, forcePrecious, stationKey, sp.getUUID(), null, stackCopy, null
            );
            case LUMBERJACK -> new StationTaskOrder(
                StationTaskOrder.OrderKind.LUMBERJACK, "lumberjack", null,
                targetPos, boxRadius, 0, ioTag, sp.getUUID(), now, batchId,
                boxMin, boxMax, "", 0, forcePrecious, stationKey, sp.getUUID(), null
            );
            case BLOCK_INTERACT -> new StationTaskOrder(
                StationTaskOrder.OrderKind.BLOCK_INTERACT, "block_interact", null,
                targetPos, boxRadius, 0, ioTag, sp.getUUID(), now, batchId,
                boxMin, boxMax, "", 0, false, stationKey, sp.getUUID(), null
            );
            case BLOCK_SNEAK_INTERACT -> new StationTaskOrder(
                StationTaskOrder.OrderKind.BLOCK_INTERACT, "block_sneak_interact", null,
                targetPos, boxRadius, 0, ioTag, sp.getUUID(), now, batchId,
                boxMin, boxMax, "", 0, false, stationKey, sp.getUUID(), null
            );
            case COURIER_SORT -> new StationTaskOrder(
                StationTaskOrder.OrderKind.COURIER_SORT, CourierSortJob.MODE_GENERAL, null,
                station.getBlockPos(), 4, 0, ioTag, sp.getUUID(), now, batchId,
                null, null, itemId, itemCount, false, stationKey, sp.getUUID(), null, stackCopy, listCopy
            );
            case BACKPACK_RESTOCK -> new StationTaskOrder(
                StationTaskOrder.OrderKind.COURIER_SORT, CourierSortJob.MODE_BACKPACK_RESTOCK, null,
                station.getBlockPos(), 4, 0, ioTag, sp.getUUID(), now, batchId,
                null, null, itemId, itemCount, false, stationKey, sp.getUUID(), null, stackCopy, listCopy
            );
            case BACKPACK_COLLECT -> new StationTaskOrder(
                StationTaskOrder.OrderKind.COURIER_SORT, CourierSortJob.MODE_BACKPACK_COLLECT, null,
                station.getBlockPos(), 4, 0, ioTag, sp.getUUID(), now, batchId,
                null, null, itemId, itemCount, false, stationKey, sp.getUUID(), null, stackCopy, listCopy
            );
            case DEPOSIT -> new StationTaskOrder(
                StationTaskOrder.OrderKind.DEPOSIT, "deposit", null,
                station.getBlockPos(), 4, 0, ioTag, sp.getUUID(), now, batchId,
                null, null, "", 0, false, stationKey, sp.getUUID(), null
            );
            case WITHDRAW -> {
                boolean hasFilter = !itemId.isBlank() || stackCopy != null || listCopy != null;
                yield hasFilter
                    ? new StationTaskOrder(
                        StationTaskOrder.OrderKind.COURIER_SORT, CourierSortJob.MODE_BACKPACK_RESTOCK, null,
                        station.getBlockPos(), 4, 0, ioTag, sp.getUUID(), now, batchId,
                        null, null, itemId, itemCount, false, stationKey, sp.getUUID(), null, stackCopy, listCopy
                    )
                    : new StationTaskOrder(
                        StationTaskOrder.OrderKind.WITHDRAW, "withdraw", null,
                        station.getBlockPos(), 4, 0, ioTag, sp.getUUID(), now, batchId,
                        null, null, "", 0, false, stationKey, sp.getUUID(), null
                    );
            }
            case MOVE_TO -> new StationTaskOrder(
                StationTaskOrder.OrderKind.MOVE_TO, "move", null,
                targetPos, 2, 15, "", sp.getUUID(), now, batchId,
                null, null, "", 0, false, stationKey, sp.getUUID(), null
            );
            case FARM, MELON, SUGAR_CANE, COOKING, RESTAURANT_CHEF, RESTAURANT_WAITER, TORCH, ATTACK, RANGED_ATTACK, DANMAKU_ATTACK, EXTINGUISHING -> {
                String modeKey = cmd.name().toLowerCase(java.util.Locale.ROOT);
                int duration = (cmd == StationCommand.ATTACK || cmd == StationCommand.RANGED_ATTACK || cmd == StationCommand.DANMAKU_ATTACK) ? 180 : 90;
                yield new StationTaskOrder(
                    StationTaskOrder.OrderKind.MAID_TASK, modeKey, null,
                    targetPos, boxRadius, duration, ioTag, sp.getUUID(), now, batchId,
                    boxMin, boxMax, "", 0, false, stationKey, sp.getUUID(), null
                );
            }
            case WORKBENCH_CRAFT -> new StationTaskOrder(
                StationTaskOrder.OrderKind.WORKBENCH_CRAFT, "workbench_craft", null,
                station.getBlockPos(), 8, 0, ioTag, sp.getUUID(), now, batchId,
                null, null, itemId, itemCount, false, stationKey, sp.getUUID(), null, stackCopy, listCopy
            );
            case FACTORY_PRODUCE -> new StationTaskOrder(
                StationTaskOrder.OrderKind.FACTORY_PRODUCE, "factory_produce", null,
                station.getBlockPos(), 16, 0, ioTag, sp.getUUID(), now, batchId,
                null, null, itemId, itemCount, false, stationKey, sp.getUUID(), null, stackCopy, listCopy
            );
            case SMART_SMELT -> new StationTaskOrder(
                StationTaskOrder.OrderKind.SMART_SMELT, "smart_smelt", null,
                station.getBlockPos(), 12, 0, ioTag, sp.getUUID(), now, batchId,
                null, null, itemId, itemCount, false, stationKey, sp.getUUID(), null, stackCopy, listCopy
            );
            case STONECUT -> new StationTaskOrder(
                StationTaskOrder.OrderKind.STONECUT, "stonecut", null,
                station.getBlockPos(), 8, 0, ioTag, sp.getUUID(), now, batchId,
                null, null, itemId, itemCount, false, stationKey, sp.getUUID(), null, stackCopy, listCopy
            );
            case BREW_POTION -> new StationTaskOrder(
                StationTaskOrder.OrderKind.BREW_POTION, "brew_potion", null,
                station.getBlockPos(), 12, 0, ioTag, sp.getUUID(), now, batchId,
                null, null, itemId, itemCount, false, stationKey, sp.getUUID(), null, stackCopy, listCopy
            );
            case GRIND_DISENCHANT -> new StationTaskOrder(
                StationTaskOrder.OrderKind.GRIND_REPAIR, "grind_disenchant", null,
                station.getBlockPos(), 8, 0, ioTag, sp.getUUID(), now, batchId,
                null, null, "grind", itemCount, false, stationKey, sp.getUUID(), null, stackCopy, null
            );
            case ANVIL_REPAIR -> new StationTaskOrder(
                StationTaskOrder.OrderKind.GRIND_REPAIR, "anvil_repair", null,
                station.getBlockPos(), 8, 0, ioTag, sp.getUUID(), now, batchId,
                null, null, "anvil", itemCount, false, stationKey, sp.getUUID(), null, stackCopy, null
            );
            case COMPOST -> new StationTaskOrder(
                StationTaskOrder.OrderKind.COMPOST, "compost", null,
                station.getBlockPos(), 8, 0, ioTag, sp.getUUID(), now, batchId,
                null, null, itemId, itemCount, false, stationKey, sp.getUUID(), null, stackCopy, null
            );
            case LIGHT_AREA -> new StationTaskOrder(
                StationTaskOrder.OrderKind.LIGHT_AREA, "light_area", null,
                targetPos, boxRadius, 0, ioTag, sp.getUUID(), now, batchId,
                boxMin, boxMax, "", 0, false, stationKey, sp.getUUID(), null
            );
            case LOOT_SWEEP -> new StationTaskOrder(
                StationTaskOrder.OrderKind.LOOT_SWEEP, "loot_sweep", null,
                targetPos, boxMin == null ? 12 : boxRadius, 0, ioTag, sp.getUUID(), now, batchId,
                boxMin, boxMax, "", 0, false, stationKey, sp.getUUID(), null
            );
            case CHEST_RELOCATE -> new StationTaskOrder(
                StationTaskOrder.OrderKind.CHEST_RELOCATE, "chest_relocate", null,
                targetPos, boxRadius, 0, ioTag, sp.getUUID(), now, batchId,
                boxMin, boxMax, "", 0, false, stationKey, sp.getUUID(), null
            );
            case FARM_SETUP -> new StationTaskOrder(
                StationTaskOrder.OrderKind.FARM_SETUP, "farm_setup", null,
                targetPos, boxRadius, 0, ioTag, sp.getUUID(), now, batchId,
                boxMin, boxMax, itemId, itemCount, false, stationKey, sp.getUUID(), null, stackCopy, null
            );
            case CHUNK_MINING -> new StationTaskOrder(
                StationTaskOrder.OrderKind.CHUNK_MINING, "chunk_mining", null,
                targetPos, boxRadius, 0, ioTag, sp.getUUID(), now, batchId,
                boxMin, boxMax, itemId, 0, forcePrecious, stationKey, sp.getUUID(), null
            );
            case BUILD_SCHEMATIC, RECALL_ALL, COMBAT_SUPPORT -> null;
        };
        if (raw == null) return null;
        return cmd.requiresSameDimension() ? raw.withTargetDimension(targetDim) : raw;
    }

    private static Component buildDirectAttachmentComponent(
        StationCommand cmd,
        BlockPos targetPos,
        @Nullable BlockPos boxMin,
        @Nullable BlockPos boxMax,
        String schematicFile,
        String itemId,
        int itemCount,
        String listSummary
    ) {
        if (cmd == StationCommand.RECALL_ALL || cmd == StationCommand.DEPOSIT || cmd == StationCommand.COMBAT_SUPPORT) {
            return Component.empty();
        }
        boolean allowBox = cmd != StationCommand.BACKPACK_RESTOCK
            && cmd != StationCommand.BACKPACK_COLLECT
            && cmd != StationCommand.COURIER_SORT;
        boolean includeCoordsFallback = cmd != StationCommand.COURIER_SORT
            && cmd != StationCommand.BACKPACK_RESTOCK
            && cmd != StationCommand.BACKPACK_COLLECT
            && cmd != StationCommand.WITHDRAW;
        return PhoneWishData.buildAttachmentComponent(
            targetPos,
            allowBox ? boxMin : null,
            allowBox ? boxMax : null,
            includeCoordsFallback,
            schematicFile,
            itemId,
            itemCount,
            listSummary
        );
    }

    @Nullable
    private static StationCommand matchTextToStationCommand(String text) {
        String s = text.toLowerCase(java.util.Locale.ROOT);
        if (s.contains("召回") || s.contains("recall")) return StationCommand.RECALL_ALL;
        if (s.contains("支援") || s.contains("空降") || s.contains("support")) return StationCommand.COMBAT_SUPPORT;
        if (s.contains("大厨") || s.contains("厨师") || s.contains("chef")) return StationCommand.RESTAURANT_CHEF;
        if (s.contains("侍者") || s.contains("上菜") || s.contains("waiter")) return StationCommand.RESTAURANT_WAITER;
        if (s.contains("蓝图") || s.contains("建造") || s.contains("build")) return StationCommand.BUILD_SCHEMATIC;
        if (s.contains("推平") || s.contains("整地") || s.contains("清场")) return StationCommand.TERRAFORM_CLEAR;
        if (s.contains("填坑") || s.contains("平铺")) return StationCommand.TERRAFORM_FILL;
        if (s.contains("伐木") || s.contains("砍树")) return StationCommand.LUMBERJACK;
        if (s.contains("补货") || s.contains("补给") || s.contains("配货") || s.contains("快递")) return StationCommand.BACKPACK_RESTOCK;
        if (s.contains("回收") || s.contains("清包")) return StationCommand.BACKPACK_COLLECT;
        if (s.contains("卸货") || s.contains("存货")) return StationCommand.DEPOSIT;
        if (s.contains("取货")) return StationCommand.BACKPACK_RESTOCK;
        if (s.contains("工厂制造") || s.contains("工厂生产") || s.contains("产线")) return StationCommand.FACTORY_PRODUCE;
        if (s.contains("手搓") || s.contains("合成") || s.contains("craft")) return StationCommand.WORKBENCH_CRAFT;
        if (s.contains("烧炼") || s.contains("熔炉") || s.contains("smelt")) return StationCommand.SMART_SMELT;
        if (s.contains("切石") || s.contains("stonecut")) return StationCommand.STONECUT;
        if (s.contains("酿造") || s.contains("药水") || s.contains("brew")) return StationCommand.BREW_POTION;
        if (s.contains("祛魔") || s.contains("砂轮") || s.contains("grind")) return StationCommand.GRIND_DISENCHANT;
        if (s.contains("修补") || s.contains("铁砧") || s.contains("repair")) return StationCommand.ANVIL_REPAIR;
        if (s.contains("堆肥") || s.contains("骨粉") || s.contains("compost")) return StationCommand.COMPOST;
        if (s.contains("清扫") || s.contains("捡") || s.contains("掉落物")) return StationCommand.LOOT_SWEEP;
        if (s.contains("搬家") || s.contains("搬箱")) return StationCommand.CHEST_RELOCATE;
        if (s.contains("开荒") || s.contains("耕地") || s.contains("播种")) return StationCommand.FARM_SETUP;
        if (s.contains("挖矿") || s.contains("矿道") || s.contains("采矿") || s.contains("mining")) return StationCommand.CHUNK_MINING;
        if (s.contains("农田") || s.contains("收割") || s.contains("种地")) return StationCommand.FARM;
        if (s.contains("火把") || s.contains("驱暗")) return StationCommand.LIGHT_AREA;
        if (s.contains("灭火")) return StationCommand.EXTINGUISHING;
        if (s.contains("移动") || s.contains("过来")) return StationCommand.MOVE_TO;
        return null;
    }

    private static void handleWorkspaceAction(PhoneWorkspaceActionPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            ServerLevel playerLevel = sp.serverLevel();
            ItemStack phone = findHeldPhone(sp);
            if (phone.isEmpty()) return;

            String stationKey = payload.stationKey() == null ? "" : payload.stationKey().trim();
            PhoneWishData.ParsedContactKey parsed = PhoneWishData.parseContactKey(stationKey);
            if (parsed == null || !parsed.isStation() || !hasBoundContact(phone, stationKey)) return;

            ServerLevel stationLevel = sp.server.getLevel(ResourceKey.create(Registries.DIMENSION, parsed.dimension()));
            PhoneWishData wishData = PhoneWishData.get(playerLevel);
            if (stationLevel == null || !stationLevel.isLoaded(parsed.pos())
                || !(stationLevel.getBlockEntity(parsed.pos()) instanceof MaidRestStationBlockEntity station)) {
                sp.displayClientMessage(StationMessages.workspaceStationUnloaded().withStyle(ChatFormatting.RED), true);
                BridgeSounds.playFail(sp);
                sendFullPhoneSnapshot(sp, false);
                return;
            }

            if (!station.canOperatorAccess(sp.getUUID())) {
                sp.displayClientMessage(Component.translatable("message.biocomputer_maid_bridge.no_permission"), true);
                BridgeSounds.playFail(sp);
                return;
            }

            Component sender = StationMessages.stationWorkspaceSender(station.getStationName());
            boolean workspaceChanged = false;
            switch (payload.action()) {
                case ADD_SELECTION_BOX -> {
                    if (!ProgravityPhoneItem.hasCompleteSelection(phone)) {
                        wishData.pushDirectNotification(
                            playerLevel, sp.getUUID(), stationKey, sender, StationMessages.workspaceIncompleteSelection(), true
                        );
                        BridgeSounds.playFail(sp);
                        break;
                    }
                    ResourceLocation selDim = ProgravityPhoneItem.getSelectionDim(phone);
                    BlockPos selA = ProgravityPhoneItem.getSelectionPosA(phone);
                    BlockPos selB = ProgravityPhoneItem.getSelectionPosB(phone);
                    if (selDim == null || selA == null || selB == null || !selDim.equals(parsed.dimension())) {
                        wishData.pushDirectNotification(
                            playerLevel, sp.getUUID(), stationKey, sender, StationMessages.workspaceDimensionMismatch(), true
                        );
                        BridgeSounds.playFail(sp);
                        break;
                    }
                    WorkspaceBox box = WorkspaceBox.of(selA, selB);
                    BlockPos boxCenter = new BlockPos(
                        (box.min().getX() + box.max().getX()) / 2,
                        (box.min().getY() + box.max().getY()) / 2,
                        (box.min().getZ() + box.max().getZ()) / 2
                    );
                    if (!canPlayerModifyTargetArea(stationLevel, sp, boxCenter, box.min(), box.max())) {
                        wishData.pushDirectNotification(
                            playerLevel, sp.getUUID(), stationKey, sender, StationMessages.workspaceNoPermission(), true
                        );
                        BridgeSounds.playFail(sp);
                        break;
                    }
                    MaidRestStationBlockEntity.WorkspaceEditResult res = station.addWorkspaceBox(stationLevel, box);
                    switch (res) {
                        case OK -> {
                            workspaceChanged = true;
                            ProgravityPhoneItem.clearSelection(phone);
                            MutableComponent msg = StationMessages.workspaceBoxAdded(
                                box.sizeX(), box.sizeY(), box.sizeZ(),
                                station.getWorkspaceBoxCount(), MaidRestStationBlockEntity.MAX_WORKSPACE_BOXES,
                                station.getWorkspaceUnionVolume(), MaidRestStationBlockEntity.MAX_WORKSPACE_VOLUME
                            );
                            wishData.pushDirectNotification(playerLevel, sp.getUUID(), stationKey, sender, msg, false);
                            sp.displayClientMessage(msg.copy().withStyle(ChatFormatting.GREEN), true);
                            BridgeSounds.playPersonal(sp, SoundEvents.SLIME_BLOCK_PLACE, SoundSource.PLAYERS, 0.75F, 1.15F);
                        }
                        case MAX_BOXES_EXCEEDED -> {
                            wishData.pushDirectNotification(
                                playerLevel, sp.getUUID(), stationKey, sender,
                                StationMessages.workspaceMaxBoxes(MaidRestStationBlockEntity.MAX_WORKSPACE_BOXES), true
                            );
                            BridgeSounds.playFail(sp);
                        }
                        case TOO_FAR_FROM_STATION -> {
                            wishData.pushDirectNotification(
                                playerLevel, sp.getUUID(), stationKey, sender,
                                StationMessages.workspaceTooFar(MaidRestStationBlockEntity.MAX_WORKSPACE_DISTANCE), true
                            );
                            BridgeSounds.playFail(sp);
                        }
                        case VOLUME_LIMIT_EXCEEDED -> {
                            wishData.pushDirectNotification(
                                playerLevel, sp.getUUID(), stationKey, sender,
                                StationMessages.workspaceVolumeExceeded(MaidRestStationBlockEntity.MAX_WORKSPACE_VOLUME), true
                            );
                            BridgeSounds.playFail(sp);
                        }
                        case INVALID_BOX -> {
                            wishData.pushDirectNotification(
                                playerLevel, sp.getUUID(), stationKey, sender, StationMessages.workspaceInvalidBox(), true
                            );
                            BridgeSounds.playFail(sp);
                        }
                    }
                }
                case UNDO_LAST_BOX -> {
                    if (station.removeLastWorkspaceBox(stationLevel)) {
                        workspaceChanged = true;
                        MutableComponent msg = StationMessages.workspaceBoxUndone(
                            station.getWorkspaceBoxCount(), station.getWorkspaceUnionVolume()
                        );
                        wishData.pushDirectNotification(playerLevel, sp.getUUID(), stationKey, sender, msg, false);
                        sp.displayClientMessage(msg.copy().withStyle(ChatFormatting.YELLOW), true);
                        BridgeSounds.playPersonal(sp, SoundEvents.SLIME_BLOCK_BREAK, SoundSource.PLAYERS, 0.7F, 1.05F);
                    } else {
                        sp.displayClientMessage(StationMessages.workspaceNoneToUndo().withStyle(ChatFormatting.GRAY), true);
                    }
                }
                case CLEAR_ALL_BOXES -> {
                    if (station.clearWorkspaceBoxes(stationLevel)) {
                        workspaceChanged = true;
                        MutableComponent msg = StationMessages.workspaceAllCleared();
                        wishData.pushDirectNotification(playerLevel, sp.getUUID(), stationKey, sender, msg, false);
                        sp.displayClientMessage(msg.copy().withStyle(ChatFormatting.YELLOW), true);
                        BridgeSounds.playPersonal(sp, SoundEvents.SLIME_BLOCK_BREAK, SoundSource.PLAYERS, 0.75F, 0.85F);
                    } else {
                        sp.displayClientMessage(StationMessages.workspaceAlreadyEmpty().withStyle(ChatFormatting.GRAY), true);
                    }
                }
            }
            if (workspaceChanged) {
                broadcastStationWorkspace(stationLevel, stationKey, station);
            }
            sendFullPhoneSnapshot(sp, false);
        });
    }

    private static void handleWorkspaceRemoveBox(PhoneWorkspaceRemoveBoxPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            ServerLevel playerLevel = sp.serverLevel();
            ItemStack phone = findHeldPhone(sp);
            if (phone.isEmpty()) return;

            String stationKey = payload.stationKey() == null ? "" : payload.stationKey().trim();
            PhoneWishData.ParsedContactKey parsed = PhoneWishData.parseContactKey(stationKey);
            if (parsed == null || !parsed.isStation() || !hasBoundContact(phone, stationKey)) return;

            ServerLevel stationLevel = sp.server.getLevel(ResourceKey.create(Registries.DIMENSION, parsed.dimension()));
            if (stationLevel == null || !stationLevel.isLoaded(parsed.pos())
                || !(stationLevel.getBlockEntity(parsed.pos()) instanceof MaidRestStationBlockEntity station)) {
                return;
            }
            if (!station.canOperatorAccess(sp.getUUID())) {
                sp.displayClientMessage(Component.translatable("message.biocomputer_maid_bridge.no_permission"), true);
                BridgeSounds.playFail(sp);
                return;
            }

            int idx = payload.boxIndex();
            if (idx >= 0 && idx < station.getWorkspaceBoxCount() && station.removeWorkspaceBox(stationLevel, idx)) {
                MutableComponent msg = StationMessages.workspaceBoxRemoved(
                    idx + 1, station.getWorkspaceBoxCount(), station.getWorkspaceUnionVolume()
                );
                PhoneWishData.get(playerLevel).pushDirectNotification(
                    playerLevel, sp.getUUID(), stationKey,
                    StationMessages.stationWorkspaceSender(station.getStationName()),
                    msg, false
                );
                sp.displayClientMessage(msg.copy().withStyle(ChatFormatting.YELLOW), true);
                BridgeSounds.playPersonal(sp, SoundEvents.SLIME_BLOCK_BREAK, SoundSource.PLAYERS, 0.75F, 1.12F);
                broadcastStationWorkspace(stationLevel, stationKey, station);
                sendFullPhoneSnapshot(sp, false);
            }
        });
    }

    /**
     * 将休息站最新工作区多盒数据即时推送给所有具备访问权限的相关在线玩家
     * （knownOwners、背包/手持绑定了该站手机的玩家、以及同维度可见玩家）。
     */
    public static void broadcastStationWorkspace(
        ServerLevel stationLevel,
        String stationKey,
        MaidRestStationBlockEntity station
    ) {
        PhoneWorkspaceSyncPayload packet = new PhoneWorkspaceSyncPayload(
            stationKey,
            station.getWorkspaceUnionVolume(),
            station.getWorkspaceBoxes()
        );
        java.util.Set<UUID> knownOwners = PhoneWishData.get(stationLevel).getKnownOwners(stationKey);
        ResourceKey<net.minecraft.world.level.Level> stationDim = stationLevel.dimension();
        for (ServerPlayer online : stationLevel.getServer().getPlayerList().getPlayers()) {
            if (!station.canOperatorAccess(online.getUUID())) continue;
            boolean relevant = knownOwners.contains(online.getUUID())
                || online.serverLevel().dimension().equals(stationDim)
                || hasBoundPhoneInInventory(online, stationKey);
            if (relevant) {
                PacketDistributor.sendToPlayer(online, packet);
            }
        }
    }

    private static boolean hasBoundPhoneInInventory(ServerPlayer player, String contactKey) {
        for (ItemStack st : player.getInventory().items) {
            if (st.getItem() instanceof ProgravityPhoneItem && hasBoundContact(st, contactKey)) {
                return true;
            }
        }
        for (ItemStack st : player.getInventory().offhand) {
            if (st.getItem() instanceof ProgravityPhoneItem && hasBoundContact(st, contactKey)) {
                return true;
            }
        }
        return false;
    }

    private static void handleSupplyKitAction(SupplyKitActionPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            if (findHeldPhone(sp).isEmpty() && !(sp.containerMenu instanceof ProgravityPhoneMenu)) return;

            ServerLevel level = sp.serverLevel();
            SupplyKitData data = SupplyKitData.get(level);
            switch (payload.action()) {
                case SAVE_KIT -> {
                    CompoundTag rawTag = payload.kitTag();
                    if (rawTag == null || !isNbtWithinByteLimit(rawTag, MAX_KIT_TAG_NBT_BYTES)) return;
                    SupplyKitData.SupplyKit parsed = SupplyKitData.SupplyKit.fromTag(rawTag);
                    String cleanName = parsed.name() == null ? "" : parsed.name().trim();
                    if (cleanName.isBlank()) return;
                    if (cleanName.length() > SupplyKitData.MAX_KIT_NAME_LENGTH) {
                        cleanName = cleanName.substring(0, SupplyKitData.MAX_KIT_NAME_LENGTH);
                    }
                    List<SupplyKitData.KitItemEntry> safeItems = new ArrayList<>();
                    for (SupplyKitData.KitItemEntry entry : parsed.items()) {
                        if (safeItems.size() >= SupplyKitData.MAX_ITEMS_PER_KIT) break;
                        if (entry.stackTag() != null && !entry.stackTag().isEmpty()
                            && isNbtWithinByteLimit(entry.stackTag(), MAX_SINGLE_STACK_NBT_BYTES)) {
                            safeItems.add(entry);
                        }
                    }
                    data.saveKit(level, sp.getUUID(), new SupplyKitData.SupplyKit(parsed.id(), cleanName, safeItems));
                }
                case DELETE_KIT -> {
                    String kitId = payload.kitId() == null ? "" : payload.kitId().trim();
                    if (!kitId.isBlank() && kitId.length() <= 64) {
                        data.deleteKit(level, sp.getUUID(), kitId);
                    }
                }
            }
            sendFullPhoneSnapshot(sp, false);
        });
    }

    private static void handleContactAction(PhoneContactActionPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            ItemStack phone = findHeldPhone(sp);
            if (phone.isEmpty()) return;

            switch (payload.action()) {
                case SELECT_CONTACT -> ProgravityPhoneItem.setActiveContactIndex(phone, payload.index());
                case RENAME_CONTACT -> {
                    List<ProgravityPhoneItem.ContactEntry> contacts = ProgravityPhoneItem.getContacts(phone);
                    if (payload.index() >= 0 && payload.index() < contacts.size()) {
                        ProgravityPhoneItem.ContactEntry target = contacts.get(payload.index());
                        if (target.isStation()) {
                            sp.displayClientMessage(
                                Component.translatable("message.biocomputer_maid_bridge.station_rename_in_station_gui"),
                                true
                            );
                        } else {
                            ProgravityPhoneItem.renameContact(phone, payload.index(), payload.textArg());
                        }
                    }
                }
                case REMOVE_CONTACT -> {
                    List<ProgravityPhoneItem.ContactEntry> before = ProgravityPhoneItem.getContacts(phone);
                    String removedKey = (payload.index() >= 0 && payload.index() < before.size())
                        ? before.get(payload.index()).contactKey()
                        : null;
                    ProgravityPhoneItem.removeContact(phone, payload.index());
                    if (removedKey != null && !removedKey.isBlank()) {
                        PhoneWishData.get(sp.serverLevel()).onPlayerRemovedContact(sp.getUUID(), removedKey);
                    }
                }
                case TOGGLE_SELECT_MODE -> {
                    // 框选开关已取消（改为纯潜行右键/Ctrl+右键无状态框选），保留枚举值向后兼容
                    ProgravityPhoneItem.setSelectMode(phone, false);
                }
                case CLEAR_SELECTION -> {
                    ProgravityPhoneItem.clearSelection(phone);
                    sp.displayClientMessage(Component.translatable("message.biocomputer_maid_bridge.selection_cleared"), true);
                }
                case CONFIRM_PRECIOUS_SELECTION -> {
                    ProgravityPhoneItem.setPreciousConfirmed(phone, true);
                    sp.displayClientMessage(Component.translatable("message.biocomputer_maid_bridge.precious_confirmed"), true);
                }
                case CANCEL_PRECIOUS_SELECTION -> {
                    ProgravityPhoneItem.clearSelection(phone);
                    sp.displayClientMessage(Component.translatable("message.biocomputer_maid_bridge.precious_cancelled"), true);
                }
            }
            sendFullPhoneSnapshot(sp, false);
        });
    }

    private static void handlePresetAction(PresetActionPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            ServerLevel level = sp.serverLevel();
            ProgramPresetData store = ProgramPresetData.get(level);
            Component feedback = Component.empty();

            switch (payload.action()) {
                case REQUEST_LIST -> {}
                case SAVE_FROM_MENU -> feedback = BiotechCompat.savePresetFromActiveMenu(sp, store, payload.presetName(), payload.description());
                case APPLY_TO_MENU -> feedback = BiotechCompat.applyPresetToActiveMenu(sp, store, payload.presetName());
                case DELETE_PRESET -> {
                    String cleanName = payload.presetName() == null ? "" : payload.presetName().trim();
                    if (!store.hasCustomPreset(cleanName)) {
                        feedback = Component.translatable("message.biocomputer_maid_bridge.preset.err.builtin_or_missing");
                    } else if (!store.canModifyCustomPreset(cleanName, sp.getUUID(), sp.getGameProfile().getName(), sp.hasPermissions(2))) {
                        feedback = Component.translatable("message.biocomputer_maid_bridge.preset.err.delete_forbidden");
                    } else if (store.deleteCustomPreset(cleanName)) {
                        feedback = Component.translatable("message.biocomputer_maid_bridge.preset.ok.deleted", ProgramPresetData.displayNameComponent(cleanName));
                    } else {
                        feedback = Component.translatable("message.biocomputer_maid_bridge.preset.err.builtin_or_missing");
                    }
                }
            }

            PacketDistributor.sendToPlayer(sp, new PresetListPayload(store.buildListTag(), feedback));
        });
    }

    public static CompoundTag toSummaryTag(Map<String, Integer> map) {
        CompoundTag tag = new CompoundTag();
        ListTag list = new ListTag();
        for (Map.Entry<String, Integer> e : map.entrySet()) {
            CompoundTag item = new CompoundTag();
            item.putString("Name", e.getKey());
            item.putInt("Count", e.getValue());
            list.add(item);
        }
        tag.put("Items", list);
        return tag;
    }

    public static boolean isCreateSchematic(ItemStack stack) {
        ResourceLocation id = net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem());
        return id != null && "create".equals(id.getNamespace()) && "schematic".equals(id.getPath());
    }

    public static String extractSchematicName(ItemStack stack) {
        String hover = stack.getHoverName().getString();
        if (hover != null && !hover.isBlank()) return hover;
        return "schematic.nbt";
    }

    /** 校验联系人键格式必须严格满足 <dimResourceLocation>@<posLong> 或 station:<dimResourceLocation>@<posLong> */
    public static boolean isValidContactKey(@Nullable String key) {
        return PhoneWishData.parseContactKey(key) != null;
    }

    /** 兼容旧调用名，同时放行合法的 station:<dim>@<posLong> 与 <dim>@<posLong> */
    public static boolean isValidComputerKey(@Nullable String key) {
        return isValidContactKey(key);
    }

    /** 校验目标联系人确实存在于玩家当前手持手机的联系人列表中 */
    private static boolean hasBoundContact(ItemStack phone, String contactKey) {
        for (ProgravityPhoneItem.ContactEntry c : ProgravityPhoneItem.getContacts(phone)) {
            if (contactKey.equals(c.contactKey())) {
                return true;
            }
        }
        return false;
    }

    /** 清洗并限制组合补给单 extraItemListTag 的条数、单条数量与 NBT 字节体积；超限时返回 null */
    @Nullable
    private static CompoundTag sanitizeExtraItemListTag(@Nullable CompoundTag raw) {
        if (raw == null || raw.isEmpty()) return new CompoundTag();
        if (!isNbtWithinByteLimit(raw, MAX_ITEM_LIST_NBT_BYTES)) return null;
        if (!raw.contains("Items", Tag.TAG_LIST)) return new CompoundTag();

        ListTag src = raw.getList("Items", Tag.TAG_COMPOUND);
        if (src.size() > MAX_WISH_EXTRA_ITEMS) return null;

        ListTag cleanList = new ListTag();
        for (int i = 0; i < src.size(); i++) {
            CompoundTag itemEntry = src.getCompound(i);
            if (!itemEntry.contains("Stack", Tag.TAG_COMPOUND)) continue;
            CompoundTag st = itemEntry.getCompound("Stack");
            if (st.isEmpty() || !isNbtWithinByteLimit(st, MAX_SINGLE_STACK_NBT_BYTES)) return null;
            int cnt = Math.max(1, Math.min(MAX_WISH_SINGLE_ENTRY_COUNT, itemEntry.getInt("Count")));
            CompoundTag cleanEntry = new CompoundTag();
            cleanEntry.put("Stack", st.copy());
            cleanEntry.putInt("Count", cnt);
            cleanList.add(cleanEntry);
        }
        CompoundTag out = new CompoundTag();
        if (!cleanList.isEmpty()) {
            out.put("Items", cleanList);
        }
        return out;
    }

    /** 通过无分配字节计数器检测 CompoundTag 序列化体积是否超出上限，超限时立刻中止（供客户端发包前预检与服务端校验共用） */
    public static boolean isNbtWithinByteLimit(@Nullable CompoundTag tag, int maxBytes) {
        if (tag == null || tag.isEmpty()) return true;
        try {
            NbtIo.writeUnnamedTag(tag, new BoundedCountingDataOutput(maxBytes));
            return true;
        } catch (LimitExceededException e) {
            return false;
        } catch (IOException e) {
            return false;
        }
    }

    private static final class LimitExceededException extends RuntimeException {
        private static final LimitExceededException INSTANCE = new LimitExceededException();

        private LimitExceededException() {
            super(null, null, false, false);
        }
    }

    private static final class BoundedCountingDataOutput implements DataOutput {
        private final int limit;
        private int count = 0;

        private BoundedCountingDataOutput(int limit) {
            this.limit = limit;
        }

        private void advance(int bytes) {
            count += bytes;
            if (count > limit) {
                throw LimitExceededException.INSTANCE;
            }
        }

        @Override public void write(int b) { advance(1); }
        @Override public void write(byte[] b) { advance(b.length); }
        @Override public void write(byte[] b, int off, int len) { advance(len); }
        @Override public void writeBoolean(boolean v) { advance(1); }
        @Override public void writeByte(int v) { advance(1); }
        @Override public void writeShort(int v) { advance(2); }
        @Override public void writeChar(int v) { advance(2); }
        @Override public void writeInt(int v) { advance(4); }
        @Override public void writeLong(long v) { advance(8); }
        @Override public void writeFloat(float v) { advance(4); }
        @Override public void writeDouble(double v) { advance(8); }
        @Override public void writeBytes(String s) { advance(s.length()); }
        @Override public void writeChars(String s) { advance(s.length() * 2); }
        @Override public void writeUTF(String s) { advance(2 + s.getBytes(StandardCharsets.UTF_8).length); }
    }

    private static void handleAiRequestContext(AiRequestContextPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            ItemStack phone = findHeldPhone(sp);
            String key = payload.contactKey() == null ? "" : payload.contactKey().trim();
            if (phone.isEmpty() || !isValidContactKey(key) || !hasBoundContact(phone, key)) {
                PacketDistributor.sendToPlayer(sp, new AiContextSnapshotPayload(
                    key, false, Component.translatable("message.biocomputer_maid_bridge.ai_bridge.err.hold_phone_contact"), ""
                ));
                return;
            }
            PhoneWishData.ParsedContactKey parsed = PhoneWishData.parseContactKey(key);
            if (parsed != null && parsed.isStation()) {
                ServerLevel targetLevel = StationWarpHelper.resolveLevel(sp.server, parsed.dimension());
                if (targetLevel == null || !targetLevel.isLoaded(parsed.pos())) {
                    PacketDistributor.sendToPlayer(sp, new AiContextSnapshotPayload(
                        key, false, Component.translatable("message.biocomputer_maid_bridge.ai_bridge.err.chunk_unloaded"), ""
                    ));
                    return;
                }
                if (!(targetLevel.getBlockEntity(parsed.pos()) instanceof MaidRestStationBlockEntity station)) {
                    PacketDistributor.sendToPlayer(sp, new AiContextSnapshotPayload(
                        key, false, Component.translatable("message.biocomputer_maid_bridge.ai_bridge.err.station_missing"), ""
                    ));
                    return;
                }
                if (!station.canOperatorAccess(sp.getUUID())) {
                    PacketDistributor.sendToPlayer(sp, new AiContextSnapshotPayload(
                        key, false, Component.translatable("message.biocomputer_maid_bridge.ai_bridge.err.station_no_permission"), ""
                    ));
                    return;
                }
                String json = AiStationContextBuilder.buildStationContextJson(targetLevel, station, key);
                sendSafeAiContextSnapshot(sp, key, true, Component.empty(), json);
                return;
            }
            BiotechCompat.AiContextOutcome res = BiotechCompat.buildBiocomputerAiContext(sp, key);
            sendSafeAiContextSnapshot(sp, key, res.ok(), res.error(), res.contextJson());
        });
    }

    private static final int MAX_AI_CONTEXT_UTF8_BYTES = 128 * 1024;

    private static void sendSafeAiContextSnapshot(ServerPlayer sp, String key, boolean ok, @Nullable Component error, String json) {
        String safeKey = truncateForPacket(key, 128);
        Component safeErr = error == null ? Component.empty() : error;
        String safeJson = json == null ? "" : json;
        if (ok && (safeJson.length() > MAX_AI_CONTEXT_UTF8_BYTES
            || safeJson.getBytes(StandardCharsets.UTF_8).length > MAX_AI_CONTEXT_UTF8_BYTES)) {
            // 优先安全裁剪非关键的描述文本，防止 writeUtf 超过 128KB 协议上限断线
            try {
                com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(safeJson).getAsJsonObject();
                obj.remove("currentProgram");
                if (obj.has("allowedBlocks") && obj.get("allowedBlocks").isJsonArray()) {
                    for (com.google.gson.JsonElement el : obj.getAsJsonArray("allowedBlocks")) {
                        if (el.isJsonObject()) {
                            el.getAsJsonObject().remove("desc");
                        }
                    }
                }
                safeJson = obj.toString();
            } catch (Exception ignored) {}
            if (safeJson.length() > MAX_AI_CONTEXT_UTF8_BYTES
                || safeJson.getBytes(StandardCharsets.UTF_8).length > MAX_AI_CONTEXT_UTF8_BYTES) {
                PacketDistributor.sendToPlayer(sp, new AiContextSnapshotPayload(
                    safeKey, false, Component.translatable("message.biocomputer_maid_bridge.ai_bridge.err.context_too_large"), ""
                ));
                return;
            }
        }
        PacketDistributor.sendToPlayer(sp, new AiContextSnapshotPayload(safeKey, ok, safeErr, safeJson));
    }

    private static boolean isWorldModifyingCommand(StationCommand cmd) {
        return cmd.isDestructive()
            || cmd == StationCommand.TERRAFORM_FILL
            || cmd == StationCommand.BUILD_SCHEMATIC
            || cmd == StationCommand.LIGHT_AREA
            || cmd == StationCommand.TORCH
            || cmd == StationCommand.FARM
            || cmd == StationCommand.MELON
            || cmd == StationCommand.SUGAR_CANE
            || cmd == StationCommand.EXTINGUISHING
            || cmd == StationCommand.FARM_SETUP
            || cmd == StationCommand.CHUNK_MINING
            || cmd == StationCommand.CHEST_RELOCATE
            || cmd == StationCommand.BLOCK_INTERACT
            || cmd == StationCommand.BLOCK_SNEAK_INTERACT;
    }

    private static boolean canPlayerModifyTargetArea(
        ServerLevel targetLevel,
        ServerPlayer sp,
        BlockPos targetPos,
        @Nullable BlockPos boxMin,
        @Nullable BlockPos boxMax
    ) {
        if (!targetLevel.mayInteract(sp, targetPos)) return false;
        if (boxMin != null && boxMax != null) {
            int minX = Math.min(boxMin.getX(), boxMax.getX());
            int minY = Math.min(boxMin.getY(), boxMax.getY());
            int minZ = Math.min(boxMin.getZ(), boxMax.getZ());
            int maxX = Math.max(boxMin.getX(), boxMax.getX());
            int maxY = Math.max(boxMin.getY(), boxMax.getY());
            int maxZ = Math.max(boxMin.getZ(), boxMax.getZ());
            BlockPos[] checkPoints = {
                new BlockPos(minX, minY, minZ),
                new BlockPos(maxX, minY, minZ),
                new BlockPos(minX, minY, maxZ),
                new BlockPos(maxX, minY, maxZ),
                new BlockPos(minX, maxY, minZ),
                new BlockPos(maxX, maxY, minZ),
                new BlockPos(minX, maxY, maxZ),
                new BlockPos(maxX, maxY, maxZ),
                new BlockPos((minX + maxX) / 2, (minY + maxY) / 2, (minZ + maxZ) / 2)
            };
            for (BlockPos p : checkPoints) {
                if (!targetLevel.mayInteract(sp, p)) return false;
            }
        }
        return true;
    }

    private static boolean canPlayerModifyMiningChunks(
        ServerLevel targetLevel,
        ServerPlayer sp,
        ChunkMiningJob.ChunkRange range,
        int refY
    ) {
        int y = Math.max(targetLevel.getMinBuildHeight() + 6, Math.min(targetLevel.getMaxBuildHeight() - 2, refY));
        for (int cx = range.minCx(); cx <= range.maxCx(); cx++) {
            for (int cz = range.minCz(); cz <= range.maxCz(); cz++) {
                int bx = cx << 4;
                int bz = cz << 4;
                if (!targetLevel.mayInteract(sp, new BlockPos(bx + 8, y, bz + 8))) return false;
                if (!targetLevel.mayInteract(sp, new BlockPos(bx + 1, y, bz + 1))) return false;
                if (!targetLevel.mayInteract(sp, new BlockPos(bx + 14, y, bz + 14))) return false;
            }
        }
        return true;
    }

    private static void handleAiApplyProgram(AiApplyProgramPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            ItemStack phone = findHeldPhone(sp);
            String key = payload.computerKey() == null ? "" : payload.computerKey().trim();
            if (phone.isEmpty() || !isValidContactKey(key) || !hasBoundContact(phone, key)) {
                PacketDistributor.sendToPlayer(sp, new AiApplyResultPayload(
                    key, false, Component.translatable("message.biocomputer_maid_bridge.ai_bridge.err.hold_phone_biocomputer"), false, false
                ));
                return;
            }
            BiotechCompat.AiApplyOutcome res = switch (payload.mode()) {
                case SAVE_AND_RUN -> BiotechCompat.applyAiProgram(sp, key, payload.programJson(), true);
                case SAVE_ONLY -> BiotechCompat.applyAiProgram(sp, key, payload.programJson(), false);
                case SAVE_AS_PRESET -> BiotechCompat.saveAiPreset(sp, key, payload.presetName(), payload.presetDesc(), payload.programJson());
                case ROLLBACK -> BiotechCompat.rollbackAiProgram(sp, key);
            };
            boolean clearDraft = res.ok() && payload.mode() != AiApplyMode.SAVE_AS_PRESET;
            PacketDistributor.sendToPlayer(sp, new AiApplyResultPayload(key, res.ok(), res.message(), res.hasBackup(), clearDraft));
            sendFullPhoneSnapshot(sp, false);
        });
    }

    // ==================== 客户端路由（仅客户端类延迟调用） ====================

    private static void handleClientStateSnapshot(PhoneStateSnapshotPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (FMLEnvironment.dist == Dist.CLIENT) {
                com.lingsan1225.maiddispatch.client.PhoneClientHandlers.onStateSnapshot(payload.data(), payload.openScreen());
            }
        });
    }

    private static void handleClientChatPush(PhoneChatPushPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (FMLEnvironment.dist == Dist.CLIENT) {
                com.lingsan1225.maiddispatch.client.PhoneClientHandlers.onChatPush(payload.computerKey(), payload.messageTag());
            }
        });
    }

    private static void handleClientPreciousWarning(PreciousWarningPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (FMLEnvironment.dist == Dist.CLIENT) {
                com.lingsan1225.maiddispatch.client.PhoneClientHandlers.onPreciousWarning(payload.minPos(), payload.maxPos(), payload.blocksSummary());
            }
        });
    }

    private static void handleClientPresetList(PresetListPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (FMLEnvironment.dist == Dist.CLIENT) {
                com.lingsan1225.maiddispatch.client.PhoneClientHandlers.onPresetList(payload.listTag(), payload.feedback());
            }
        });
    }

    private static void handleClientAiContextSnapshot(AiContextSnapshotPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (FMLEnvironment.dist == Dist.CLIENT) {
                com.lingsan1225.maiddispatch.client.PhoneClientHandlers.onAiContextSnapshot(
                    payload.contactKey(), payload.ok(), payload.errorMsg(), payload.contextJson()
                );
            }
        });
    }

    private static void handleClientAiApplyResult(AiApplyResultPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (FMLEnvironment.dist == Dist.CLIENT) {
                com.lingsan1225.maiddispatch.client.PhoneClientHandlers.onAiApplyResult(
                    payload.contactKey(), payload.ok(), payload.message(), payload.hasBackup(), payload.clearDraft()
                );
            }
        });
    }

    private static void handleClientWorkspaceSync(PhoneWorkspaceSyncPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (FMLEnvironment.dist == Dist.CLIENT) {
                com.lingsan1225.maiddispatch.client.PhoneClientHandlers.onWorkspaceSync(
                    payload.stationKey(), payload.unionVolume(), payload.boxes()
                );
            }
        });
    }
}
