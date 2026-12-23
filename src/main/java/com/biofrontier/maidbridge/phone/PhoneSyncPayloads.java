package com.biofrontier.maidbridge.phone;

import com.biofrontier.maidbridge.BiocomputerMaidBridge;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerBlockDefinition;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerCatalog;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgram;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgramJson;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgramMenu;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgramPacket;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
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
import java.util.Map;
import java.util.Optional;

/**
 * Progravity OS 手机终端、防误拆警告与能工智人程序预设库的网络包协议。
 */
public final class PhoneSyncPayloads {
    private static final double MAX_BOX_EDIT_DIST_SQR = 64.0 * 64.0;
    private static final int MAX_WISH_ITEM_COUNT = 16384;
    private static final int MAX_WISH_EXTRA_ITEMS = 32;
    private static final int MAX_WISH_SINGLE_ENTRY_COUNT = 999;
    private static final int MAX_SINGLE_STACK_NBT_BYTES = 16 * 1024;
    private static final int MAX_ITEM_LIST_NBT_BYTES = 64 * 1024;
    private static final int MAX_KIT_TAG_NBT_BYTES = 64 * 1024;
    private static final int MAX_PRESET_JSON_LENGTH = 64 * 1024;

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
                buf.writeNbt(p.data());
                buf.writeBoolean(p.openScreen());
            },
            buf -> {
                CompoundTag tag = buf.readNbt();
                return new PhoneStateSnapshotPayload(tag == null ? new CompoundTag() : tag, buf.readBoolean());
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
                buf.writeUtf(p.computerKey(), 128);
                buf.writeUtf(p.wishName(), 64);
                buf.writeBoolean(p.useSelectionBox());
                buf.writeVarInt(p.schematicInventorySlot());
                buf.writeUtf(p.itemId() == null ? "" : p.itemId(), 128);
                buf.writeVarInt(p.itemCount());
                buf.writeNbt(p.itemStackTag() == null ? new CompoundTag() : p.itemStackTag());
                buf.writeNbt(p.extraItemListTag() == null ? new CompoundTag() : p.extraItemListTag());
                buf.writeUtf(p.listSummary() == null ? "" : p.listSummary(), 128);
            },
            buf -> {
                String ck = buf.readUtf(128);
                String wn = buf.readUtf(64);
                boolean useBox = buf.readBoolean();
                int schSlot = buf.readVarInt();
                String iId = buf.readUtf(128);
                int iCnt = buf.readVarInt();
                CompoundTag st = buf.readNbt();
                CompoundTag list = buf.readNbt();
                String sum = buf.readUtf(128);
                return new PhoneSendWishPayload(
                    ck, wn, useBox, schSlot, iId, iCnt,
                    st == null ? new CompoundTag() : st,
                    list == null ? new CompoundTag() : list,
                    sum
                );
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
                buf.writeUtf(p.kitId() == null ? "" : p.kitId(), 64);
                buf.writeNbt(p.kitTag() == null ? new CompoundTag() : p.kitTag());
            },
            buf -> {
                KitAction act = buf.readEnum(KitAction.class);
                String id = buf.readUtf(64);
                CompoundTag tag = buf.readNbt();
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
    public record PresetListPayload(CompoundTag listTag, String feedback) implements CustomPacketPayload {
        public static final Type<PresetListPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "preset_list")
        );
        public static final StreamCodec<FriendlyByteBuf, PresetListPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeNbt(p.listTag());
                buf.writeUtf(p.feedback() == null ? "" : p.feedback(), 128);
            },
            buf -> {
                CompoundTag tag = buf.readNbt();
                return new PresetListPayload(tag == null ? new CompoundTag() : tag, buf.readUtf(128));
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
    }

    // ==================== 服务端处理器 ====================

    public static ItemStack findHeldPhone(ServerPlayer player) {
        ItemStack main = player.getItemInHand(InteractionHand.MAIN_HAND);
        if (main.getItem() instanceof ProgravityPhoneItem) return main;
        ItemStack off = player.getItemInHand(InteractionHand.OFF_HAND);
        if (off.getItem() instanceof ProgravityPhoneItem) return off;
        return ItemStack.EMPTY;
    }

    public static void sendFullPhoneSnapshot(ServerPlayer player, boolean openScreen) {
        ItemStack phone = findHeldPhone(player);
        List<ProgravityPhoneItem.ContactEntry> contactList = phone.isEmpty()
            ? List.of()
            : ProgravityPhoneItem.getContacts(phone);
        List<String> keys = new ArrayList<>();
        ListTag contactsMeta = new ListTag();
        for (ProgravityPhoneItem.ContactEntry c : contactList) {
            keys.add(c.computerKey());
            CompoundTag ct = new CompoundTag();
            ct.putString("Dim", c.dimension().toString());
            ct.putLong("Pos", c.pos().asLong());
            ct.putString("Alias", c.alias());
            contactsMeta.add(ct);
        }
        CompoundTag syncTag = PhoneWishData.get(player.serverLevel()).buildPhoneSyncTag(player, keys);
        syncTag.put("Presets", ProgramPresetData.get(player.serverLevel()).buildListTag());
        syncTag.put("SupplyKits", SupplyKitData.get(player.serverLevel()).buildSyncTag(player.serverLevel(), player.getUUID()));

        // 同步手机权威元数据（联系人/当前选中/框选开关/选区），避免依赖延迟一帧的原版 ItemStack 槽位同步
        CompoundTag phoneMeta = new CompoundTag();
        phoneMeta.put("Contacts", contactsMeta);
        phoneMeta.putInt("ActiveIdx", phone.isEmpty() ? -1 : ProgravityPhoneItem.getActiveContactIndex(phone));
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

        PacketDistributor.sendToPlayer(player, new PhoneStateSnapshotPayload(syncTag, openScreen));
    }

    private static void handleRequestSync(PhoneRequestSyncPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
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
            if (!isValidComputerKey(compKey) || !hasBoundContact(phone, compKey)) return;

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
            level.playSound(null, sp.blockPosition(), SoundEvents.VILLAGER_YES, SoundSource.PLAYERS, 0.85F, 1.08F);
            sendFullPhoneSnapshot(sp, false);
        });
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
                case RENAME_CONTACT -> ProgravityPhoneItem.renameContact(phone, payload.index(), payload.textArg());
                case REMOVE_CONTACT -> ProgravityPhoneItem.removeContact(phone, payload.index());
                case TOGGLE_SELECT_MODE -> {
                    boolean next = !ProgravityPhoneItem.isSelectMode(phone);
                    ProgravityPhoneItem.setSelectMode(phone, next);
                    sp.displayClientMessage(Component.translatable(
                        next ? "message.biocomputer_maid_bridge.select_mode_on" : "message.biocomputer_maid_bridge.select_mode_off"
                    ), true);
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
            String feedback = "";

            switch (payload.action()) {
                case REQUEST_LIST -> {}
                case SAVE_FROM_MENU -> {
                    if (sp.containerMenu instanceof ComputerProgramMenu menu) {
                        ComputerProgram saved = menu.programState().saved();
                        String json = ComputerProgramJson.toJson(saved);
                        String cleanName = payload.presetName() == null ? "" : payload.presetName().trim();
                        if (cleanName.length() > 36) cleanName = cleanName.substring(0, 36);
                        if (cleanName.isBlank()) {
                            feedback = "请输入预设名称";
                        } else if (json.length() > MAX_PRESET_JSON_LENGTH) {
                            feedback = "当前程序体积过大，无法保存为预设";
                        } else if (store.isBuiltInName(cleanName)) {
                            feedback = "该名称已被官方内置预设占用，请更换名称";
                        } else if (store.hasCustomPreset(cleanName)
                            && !store.canModifyCustomPreset(cleanName, sp.getUUID(), sp.getGameProfile().getName(), sp.hasPermissions(2))) {
                            feedback = "该预设由其他玩家创建，仅作者或管理员可覆盖";
                        } else if (!store.hasCustomPreset(cleanName) && store.customPresetCount() >= ProgramPresetData.MAX_CUSTOM_PRESETS) {
                            feedback = "自建预设数量已达上限（" + ProgramPresetData.MAX_CUSTOM_PRESETS + "）";
                        } else {
                            store.saveCustomPreset(cleanName, payload.description(), sp.getGameProfile().getName(), sp.getUUID(), json);
                            feedback = "已保存预设「" + cleanName + "」";
                            level.playSound(null, sp.blockPosition(), SoundEvents.VILLAGER_YES, SoundSource.PLAYERS, 0.8F, 1.1F);
                        }
                    } else {
                        feedback = "请先打开一台能工智人的编程界面再保存预设";
                    }
                }
                case APPLY_TO_MENU -> {
                    if (sp.containerMenu instanceof ComputerProgramMenu menu) {
                        ProgramPresetData.PresetEntry entry = store.findPreset(payload.presetName());
                        if (entry == null) {
                            feedback = "未找到预设「" + payload.presetName() + "」";
                        } else {
                            Optional<ComputerProgram> parsed = ComputerProgramJson.fromJson(entry.programJson());
                            if (parsed.isEmpty()) {
                                BiocomputerMaidBridge.LOGGER.warn(
                                    "Failed to parse biocomputer program preset '{}' (builtIn={}, jsonLen={})",
                                    entry.name(), entry.builtIn(), entry.programJson().length()
                                );
                                feedback = "预设 JSON 解析失败";
                            } else {
                                ComputerProgram rebound = parsed.get().rebind(ComputerCatalog.server());
                                ComputerProgramPacket.ProgramState st = menu.programState();
                                ComputerBlockDefinition unavailable = rebound.firstUnavailable(st.libraries());
                                if (!rebound.fits(st.blockLimit())) {
                                    feedback = "当前能工智人算力不足（超过步数上限 " + st.blockLimit() + "）";
                                } else if (unavailable != null) {
                                    BiocomputerMaidBridge.LOGGER.warn(
                                        "Preset '{}' blocked by missing/unavailable block '{}' (missing={})",
                                        entry.name(), unavailable.id(), unavailable.missing()
                                    );
                                    feedback = unavailable.missing()
                                        ? "预设包含未注册积木：" + unavailable.id()
                                        : "当前能工智人缺少所需支持库（" + unavailable.id().getPath() + "）";
                                } else {
                                    new ComputerProgramPacket(
                                        menu.containerId,
                                        ComputerProgramPacket.Action.SAVE,
                                        st.revision(),
                                        st.catalogRevision(),
                                        Optional.of(rebound)
                                    ).handle(sp);
                                    feedback = "已加载预设「" + entry.name() + "」";
                                    level.playSound(null, sp.blockPosition(), SoundEvents.VILLAGER_YES, SoundSource.PLAYERS, 0.85F, 1.05F);
                                }
                            }
                        }
                    } else {
                        feedback = "请在能工智人编程界面里加载预设";
                    }
                }
                case DELETE_PRESET -> {
                    String cleanName = payload.presetName() == null ? "" : payload.presetName().trim();
                    if (!store.hasCustomPreset(cleanName)) {
                        feedback = "官方内置预设不可删除或预设不存在";
                    } else if (!store.canModifyCustomPreset(cleanName, sp.getUUID(), sp.getGameProfile().getName(), sp.hasPermissions(2))) {
                        feedback = "仅预设作者或管理员可删除该预设";
                    } else if (store.deleteCustomPreset(cleanName)) {
                        feedback = "已删除预设「" + cleanName + "」";
                    } else {
                        feedback = "官方内置预设不可删除或预设不存在";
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

    /** 校验能工智人键格式必须严格满足 <dimResourceLocation>@<posLong> */
    private static boolean isValidComputerKey(@Nullable String key) {
        if (key == null || key.isBlank() || key.length() > 128) return false;
        int at = key.indexOf('@');
        if (at <= 0 || at >= key.length() - 1 || key.indexOf('@', at + 1) >= 0) return false;
        ResourceLocation dim = ResourceLocation.tryParse(key.substring(0, at));
        if (dim == null) return false;
        try {
            Long.parseLong(key.substring(at + 1));
            return true;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    /** 校验目标能工智人确实存在于玩家当前手持手机的联系人列表中 */
    private static boolean hasBoundContact(ItemStack phone, String computerKey) {
        for (ProgravityPhoneItem.ContactEntry c : ProgravityPhoneItem.getContacts(phone)) {
            if (computerKey.equals(c.computerKey())) {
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

    /** 通过无分配字节计数器检测 CompoundTag 序列化体积是否超出上限，超限时立刻中止 */
    private static boolean isNbtWithinByteLimit(@Nullable CompoundTag tag, int maxBytes) {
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

    // ==================== 客户端路由（仅客户端类延迟调用） ====================

    private static void handleClientStateSnapshot(PhoneStateSnapshotPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (FMLEnvironment.dist == Dist.CLIENT) {
                com.biofrontier.maidbridge.client.PhoneClientHandlers.onStateSnapshot(payload.data(), payload.openScreen());
            }
        });
    }

    private static void handleClientChatPush(PhoneChatPushPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (FMLEnvironment.dist == Dist.CLIENT) {
                com.biofrontier.maidbridge.client.PhoneClientHandlers.onChatPush(payload.computerKey(), payload.messageTag());
            }
        });
    }

    private static void handleClientPreciousWarning(PreciousWarningPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (FMLEnvironment.dist == Dist.CLIENT) {
                com.biofrontier.maidbridge.client.PhoneClientHandlers.onPreciousWarning(payload.minPos(), payload.maxPos(), payload.blocksSummary());
            }
        });
    }

    private static void handleClientPresetList(PresetListPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (FMLEnvironment.dist == Dist.CLIENT) {
                com.biofrontier.maidbridge.client.PhoneClientHandlers.onPresetList(payload.listTag(), payload.feedback());
            }
        });
    }
}
