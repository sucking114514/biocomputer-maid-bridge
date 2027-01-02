package com.lingsan1225.maiddispatch.menu;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.AlertState;
import com.lingsan1225.maiddispatch.block.DispatchPolicy;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.item.FactoryContractCardItem;
import com.lingsan1225.maiddispatch.maid.CombatSupportService;
import com.lingsan1225.maiddispatch.util.BridgeSounds;
import com.github.tartaricacid.touhoulittlemaid.entity.passive.EntityMaid;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.UUID;

/**
 * 休息站 GUI 双向同步网络包（NeoForge 1.21.1 CustomPacketPayload）。
 */
public final class StationSyncPayloads {
    public static final int MAX_FACTORY_CARD_NBT_BYTES = 32 * 1024;
    public static final int MAX_TEMPLATE_NBT_BYTES = 16 * 1024;

    private StationSyncPayloads() {}

    private static CompoundTag readBoundedCompoundTag(FriendlyByteBuf buf, long maxBytes) {
        net.minecraft.nbt.Tag tag = buf.readNbt(net.minecraft.nbt.NbtAccounter.create(maxBytes));
        return tag instanceof CompoundTag ct ? ct : new CompoundTag();
    }

    public enum Action {
        SET_NAME,
        CYCLE_POLICY,
        MOVE_MAID_UP,
        MOVE_MAID_DOWN,
        RECALL_MAID,
        RECALL_ALL,
        CLEAR_ALERT,
        SET_IO_TAG,
        TOGGLE_PROTECTED_SLOT,
        TOGGLE_FILTER_BLACKLIST,
        TOGGLE_USE_WHITELIST,
        TOGGLE_ACCESS_PLAYER,
        OPEN_MAID_INV,
        SET_ACTIVE_TAB,
        CANCEL_QUEUE_ITEM,
        CLEAR_QUEUE,
        TOGGLE_SHEAR_FOLIAGE,
        SET_SUPPORT_COUNT,
        CYCLE_SUPPORT_MODE,
        SET_SUPPORT_AMMO_COUNT,
        SET_ARMORY_TAG,
        TOGGLE_SUPPORT_RETREAT,
        CLEAR_ARMORY_TEMPLATE,
        CYCLE_CRAFTING_POLICY,
        TOGGLE_CRAFT_FALLBACK,
        SET_FACTORY_FROG_ADDRESS,
        TOGGLE_FOOD_SLOT,
        CLEAR_FILTER_TEMPLATE,
        REOPEN_STATION
    }

    /** C2S：设置休息站「防误存」9 格幽灵过滤模板槽（不消耗实物，支持 JEI 拖入） */
    public record StationFilterTemplatePayload(BlockPos stationPos, int filterSlot, CompoundTag itemStackTag) implements CustomPacketPayload {
        public static final Type<StationFilterTemplatePayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "station_filter_template")
        );

        public static final StreamCodec<FriendlyByteBuf, StationFilterTemplatePayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeBlockPos(p.stationPos());
                buf.writeVarInt(p.filterSlot());
                buf.writeNbt(p.itemStackTag() == null ? new CompoundTag() : p.itemStackTag());
            },
            buf -> {
                BlockPos pos = buf.readBlockPos();
                int slot = buf.readVarInt();
                CompoundTag tag = readBoundedCompoundTag(buf, MAX_TEMPLATE_NBT_BYTES + 4096L);
                return new StationFilterTemplatePayload(pos, slot, tag);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：设置休息站「女仆支援」6+1 装备幽灵模板槽（支持物品栏左键或 JEI 拖入，不消耗真实物品） */
    public record StationArmoryTemplatePayload(BlockPos stationPos, int templateSlot, CompoundTag itemStackTag) implements CustomPacketPayload {
        public static final Type<StationArmoryTemplatePayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "station_armory_template")
        );

        public static final StreamCodec<FriendlyByteBuf, StationArmoryTemplatePayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeBlockPos(p.stationPos());
                buf.writeVarInt(p.templateSlot());
                buf.writeNbt(p.itemStackTag() == null ? new CompoundTag() : p.itemStackTag());
            },
            buf -> {
                BlockPos pos = buf.readBlockPos();
                int slot = buf.readVarInt();
                CompoundTag tag = readBoundedCompoundTag(buf, MAX_TEMPLATE_NBT_BYTES + 4096L);
                return new StationArmoryTemplatePayload(pos, slot, tag);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：客户端在休息站 GUI 发起的一切配置/调度操作 */
    public record StationActionPayload(BlockPos stationPos, Action action, int intArg, String strArg, String uuidStr) implements CustomPacketPayload {
        public static final Type<StationActionPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "station_action")
        );

        public static final StreamCodec<FriendlyByteBuf, StationActionPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeBlockPos(p.stationPos());
                buf.writeEnum(p.action());
                buf.writeVarInt(p.intArg());
                buf.writeUtf(p.strArg() == null ? "" : p.strArg(), 64);
                buf.writeUtf(p.uuidStr() == null ? "" : p.uuidStr(), 40);
            },
            buf -> new StationActionPayload(
                buf.readBlockPos(),
                buf.readEnum(Action.class),
                buf.readVarInt(),
                buf.readUtf(64),
                buf.readUtf(40)
            )
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** S2C：服务端下发休息站完整状态快照，刷新打开中的 5 标签页界面 */
    public record StationSnapshotPayload(BlockPos stationPos, CompoundTag snapshot) implements CustomPacketPayload {
        public static final Type<StationSnapshotPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "station_snapshot")
        );

        public static final StreamCodec<FriendlyByteBuf, StationSnapshotPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeBlockPos(p.stationPos());
                buf.writeNbt(p.snapshot());
            },
            buf -> {
                BlockPos pos = buf.readBlockPos();
                CompoundTag tag = buf.readNbt();
                return new StationSnapshotPayload(pos, tag == null ? new CompoundTag() : tag);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：手持工厂标记卡左键已绑定容器，取消绑定该容器 */
    public record FactoryCardUnbindPosPayload(BlockPos pos) implements CustomPacketPayload {
        public static final Type<FactoryCardUnbindPosPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "factory_card_unbind_pos")
        );
        public static final StreamCodec<FriendlyByteBuf, FactoryCardUnbindPosPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> buf.writeBlockPos(p.pos()),
            buf -> new FactoryCardUnbindPosPayload(buf.readBlockPos())
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** C2S：剪贴板工艺单界面保存/更新当前工厂标记卡的完整 NBT 配置 */
    public record FactoryCardUpdateSpecPayload(int handOrdinal, CompoundTag rootTag) implements CustomPacketPayload {
        public static final Type<FactoryCardUpdateSpecPayload> TYPE = new Type<>(
            ResourceLocation.fromNamespaceAndPath(BiocomputerMaidBridge.MOD_ID, "factory_card_update_spec")
        );
        public static final StreamCodec<FriendlyByteBuf, FactoryCardUpdateSpecPayload> STREAM_CODEC = StreamCodec.of(
            (buf, p) -> {
                buf.writeVarInt(p.handOrdinal());
                buf.writeNbt(p.rootTag() == null ? new CompoundTag() : p.rootTag());
            },
            buf -> {
                int handOrd = buf.readVarInt();
                CompoundTag tag = readBoundedCompoundTag(buf, MAX_FACTORY_CARD_NBT_BYTES + 4096L);
                return new FactoryCardUpdateSpecPayload(handOrd, tag);
            }
        );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    public static void register(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("2");
        registrar.playToServer(
            StationActionPayload.TYPE,
            StationActionPayload.STREAM_CODEC,
            StationSyncPayloads::handleServerAction
        );
        registrar.playToServer(
            StationArmoryTemplatePayload.TYPE,
            StationArmoryTemplatePayload.STREAM_CODEC,
            StationSyncPayloads::handleArmoryTemplate
        );
        registrar.playToServer(
            StationFilterTemplatePayload.TYPE,
            StationFilterTemplatePayload.STREAM_CODEC,
            StationSyncPayloads::handleFilterTemplate
        );
        registrar.playToServer(
            FactoryCardUnbindPosPayload.TYPE,
            FactoryCardUnbindPosPayload.STREAM_CODEC,
            StationSyncPayloads::handleFactoryCardUnbindPos
        );
        registrar.playToServer(
            FactoryCardUpdateSpecPayload.TYPE,
            FactoryCardUpdateSpecPayload.STREAM_CODEC,
            StationSyncPayloads::handleFactoryCardUpdateSpec
        );
        registrar.playToClient(
            StationSnapshotPayload.TYPE,
            StationSnapshotPayload.STREAM_CODEC,
            StationSyncPayloads::handleClientSnapshot
        );
        com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads.registerAll(registrar);
    }

    private static void handleFactoryCardUnbindPos(FactoryCardUnbindPosPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            if (!(sp.level() instanceof ServerLevel level)) return;
            ItemStack card = sp.getMainHandItem();
            if (!(card.getItem() instanceof FactoryContractCardItem)) {
                card = sp.getOffhandItem();
            }
            if (!(card.getItem() instanceof FactoryContractCardItem)) return;
            BlockPos target = payload.pos();
            if (target.distSqr(sp.blockPosition()) > 32.0 * 32.0) return;

            var res = FactoryContractCardItem.unbindContainerPos(card, level.registryAccess(), target);
            if (res.removed()) {
                BridgeSounds.playPersonal(sp, net.minecraft.sounds.SoundEvents.SLIME_BLOCK_BREAK,
                    net.minecraft.sounds.SoundSource.PLAYERS, 0.7F, 1.15F);
                net.minecraft.network.chat.Component role = net.minecraft.network.chat.Component.translatable(
                    res.wasOutput()
                        ? "message.biocomputer_maid_bridge.factory_card.role_output"
                        : "message.biocomputer_maid_bridge.factory_card.role_input"
                );
                sp.displayClientMessage(net.minecraft.network.chat.Component.translatable(
                    "message.biocomputer_maid_bridge.factory_card.unbound",
                    role, res.code(), target.toShortString()
                ), true);
            }
        });
    }

    public static boolean isNbtWithinByteLimit(@org.jetbrains.annotations.Nullable CompoundTag tag, int maxBytes) {
        return com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads.isNbtWithinByteLimit(tag, maxBytes);
    }

    private static void handleFactoryCardUpdateSpec(FactoryCardUpdateSpecPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            if (!(sp.containerMenu instanceof FactoryCardMenu)) return;
            CompoundTag incomingRoot = payload.rootTag();
            if (incomingRoot == null || !isNbtWithinByteLimit(incomingRoot, MAX_FACTORY_CARD_NBT_BYTES)) {
                BiocomputerMaidBridge.LOGGER.debug("Rejected oversized FactoryCardUpdateSpecPayload from {}", sp.getGameProfile().getName());
                return;
            }
            net.minecraft.world.InteractionHand hand = payload.handOrdinal() == 1
                ? net.minecraft.world.InteractionHand.OFF_HAND
                : net.minecraft.world.InteractionHand.MAIN_HAND;
            ItemStack card = sp.getItemInHand(hand);
            if (!(card.getItem() instanceof FactoryContractCardItem)) {
                card = sp.getMainHandItem();
                if (!(card.getItem() instanceof FactoryContractCardItem)) {
                    card = sp.getOffhandItem();
                }
            }
            if (!(card.getItem() instanceof FactoryContractCardItem)) return;
            var reg = sp.level().registryAccess();
            var existing = FactoryContractCardItem.readSpec(card, reg);
            var incoming = FactoryContractCardItem.readSpecFromRoot(incomingRoot, reg);
            var merged = FactoryContractCardItem.mergeClientEditedSpec(existing, incoming);
            FactoryContractCardItem.saveSpec(card, reg, merged);
            sp.inventoryMenu.broadcastChanges();
        });
    }

    private static void handleServerAction(StationActionPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            if (!(sp.level() instanceof ServerLevel level)) return;
            BlockPos pos = payload.stationPos();
            if (!level.isLoaded(pos) || sp.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > 100.0) return;
            if (!(level.getBlockEntity(pos) instanceof MaidRestStationBlockEntity be)) return;
            if (!be.canOperatorAccess(sp.getUUID())) return;

            if (payload.action() == Action.REOPEN_STATION) {
                be.openGuiFor(sp);
                return;
            }
            if (!(sp.containerMenu instanceof MaidRestStationMenu openMenu) || !openMenu.getStationPos().equals(pos)) return;

            UUID parsedUuid = null;
            if (!payload.uuidStr().isBlank()) {
                try { parsedUuid = UUID.fromString(payload.uuidStr()); } catch (IllegalArgumentException ignored) {}
            }

            switch (payload.action()) {
                case SET_NAME -> be.setStationName(level, payload.strArg());
                case CYCLE_POLICY -> be.setDispatchPolicy(be.getDispatchPolicy().next());
                case MOVE_MAID_UP -> { if (parsedUuid != null) be.moveMaidOrder(parsedUuid, -1); }
                case MOVE_MAID_DOWN -> { if (parsedUuid != null) be.moveMaidOrder(parsedUuid, 1); }
                case RECALL_MAID -> { if (parsedUuid != null && be.isMaidBound(parsedUuid)) be.recallSingleMaid(level, parsedUuid); }
                case RECALL_ALL -> be.recallMaids(level, "");
                case CLEAR_ALERT -> be.setAlertState(level, AlertState.NONE, "");
                case SET_IO_TAG -> be.setIoTag(payload.intArg(), payload.strArg());
                case TOGGLE_PROTECTED_SLOT -> be.toggleProtectedSlot(payload.intArg());
                case TOGGLE_FILTER_BLACKLIST -> be.setFilterBlacklist(!be.isFilterBlacklist());
                case TOGGLE_USE_WHITELIST -> {
                    if (be.isAdmin(sp.getUUID())) be.setUseWhitelist(!be.isUseWhitelist());
                }
                case TOGGLE_ACCESS_PLAYER -> {
                    if (be.isAdmin(sp.getUUID()) && parsedUuid != null) {
                        be.toggleAccessPlayer(parsedUuid, payload.strArg());
                    }
                }
                case OPEN_MAID_INV -> {
                    if (parsedUuid != null && be.isMaidBound(parsedUuid)) {
                        Entity e = level.getEntity(parsedUuid);
                        if (e instanceof EntityMaid maid && maid.isAlive() && (maid.isOwnedBy(sp) || sp.hasPermissions(2))) {
                            maid.openMaidGui(sp);
                            return; // 已切到女仆背包界面，无需再发休息站快照
                        }
                    }
                }
                case SET_ACTIVE_TAB -> {
                    if (sp.containerMenu instanceof MaidRestStationMenu menu) {
                        menu.setActiveTab(payload.intArg());
                    }
                }
                case CANCEL_QUEUE_ITEM -> be.cancelQueuedOrder(payload.intArg());
                case CLEAR_QUEUE -> be.clearTaskQueue();
                case TOGGLE_SHEAR_FOLIAGE -> be.setShearFoliage(!be.isShearFoliage());
                case SET_SUPPORT_COUNT -> be.setSupportCount(payload.intArg());
                case CYCLE_SUPPORT_MODE -> be.cycleSupportCombatMode();
                case SET_SUPPORT_AMMO_COUNT -> be.setSupportAmmoCount(be.getSupportCombatMode(), payload.intArg());
                case SET_ARMORY_TAG -> be.setArmoryIoTag(payload.strArg());
                case TOGGLE_SUPPORT_RETREAT -> be.setSupportLowHpRetreat(!be.isSupportLowHpRetreat());
                case CLEAR_ARMORY_TEMPLATE -> be.setArmoryTemplate(payload.intArg(), ItemStack.EMPTY);
                case CYCLE_CRAFTING_POLICY -> be.setCraftingPolicy(be.getCraftingPolicy().next());
                case TOGGLE_CRAFT_FALLBACK -> be.setCraftFallbackToHandcraft(!be.isCraftFallbackToHandcraft());
                case SET_FACTORY_FROG_ADDRESS -> be.setFactoryFrogAddress(payload.strArg());
                case TOGGLE_FOOD_SLOT -> be.toggleFoodSlotIndex(payload.intArg());
                case CLEAR_FILTER_TEMPLATE -> be.setFilterGhostSlot(payload.intArg(), ItemStack.EMPTY);
                case REOPEN_STATION -> {}
            }

            // 纯个人标签页切换仅刷新发起者本人；其余状态修改即时广播给所有打开同一休息站且有权限的在线玩家
            if (payload.action() == Action.SET_ACTIVE_TAB) {
                PacketDistributor.sendToPlayer(sp, new StationSnapshotPayload(pos, be.buildGuiSnapshot(level)));
            } else {
                broadcastStationSnapshot(level, pos, be);
            }
        });
    }

    public static void broadcastStationSnapshot(ServerLevel level, BlockPos pos, MaidRestStationBlockEntity be) {
        StationSnapshotPayload packet = new StationSnapshotPayload(pos, be.buildGuiSnapshot(level));
        for (ServerPlayer viewer : level.players()) {
            if (viewer.containerMenu instanceof MaidRestStationMenu openMenu
                && openMenu.getStationPos().equals(pos)
                && be.canOperatorAccess(viewer.getUUID())) {
                PacketDistributor.sendToPlayer(viewer, packet);
            }
        }
    }

    private static void handleArmoryTemplate(StationArmoryTemplatePayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            if (!(sp.level() instanceof ServerLevel level)) return;
            BlockPos pos = payload.stationPos();
            if (!level.isLoaded(pos) || sp.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > 100.0) return;
            if (!(level.getBlockEntity(pos) instanceof MaidRestStationBlockEntity be)) return;
            if (!be.canOperatorAccess(sp.getUUID())) return;
            if (!(sp.containerMenu instanceof MaidRestStationMenu openMenu) || !openMenu.getStationPos().equals(pos)) return;

            int slot = payload.templateSlot();
            if (slot < 0 || slot >= CombatSupportService.TEMPLATE_SLOT_COUNT) return;
            CompoundTag raw = payload.itemStackTag();
            if (raw != null && !raw.isEmpty() && !isNbtWithinByteLimit(raw, MAX_TEMPLATE_NBT_BYTES)) {
                BiocomputerMaidBridge.LOGGER.debug("Rejected oversized StationArmoryTemplatePayload from {}", sp.getGameProfile().getName());
                return;
            }
            ItemStack parsed = (raw == null || raw.isEmpty())
                ? ItemStack.EMPTY
                : ItemStack.parseOptional(level.registryAccess(), raw);
            if (!parsed.isEmpty()) {
                var check = CombatSupportService.validateTemplateSlot(slot, be.getSupportCombatMode(), parsed);
                if (!check.valid()) {
                    sp.displayClientMessage(net.minecraft.network.chat.Component.translatable(
                        "gui.biocomputer_maid_bridge.armory_reject", check.rejectComponent()
                    ), true);
                    BridgeSounds.playPersonal(sp, net.minecraft.sounds.SoundEvents.VILLAGER_NO,
                        net.minecraft.sounds.SoundSource.PLAYERS, 0.7F, 1.0F);
                    return;
                }
            }
            be.setArmoryTemplate(slot, parsed.isEmpty() ? ItemStack.EMPTY : parsed.copyWithCount(1));
            broadcastStationSnapshot(level, pos, be);
        });
    }

    private static void handleFilterTemplate(StationFilterTemplatePayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            if (!(sp.level() instanceof ServerLevel level)) return;
            BlockPos pos = payload.stationPos();
            if (!(sp.containerMenu instanceof MaidRestStationMenu openMenu) || !openMenu.getStationPos().equals(pos)) return;
            if (!level.isLoaded(pos) || sp.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > 100.0) return;
            if (!(level.getBlockEntity(pos) instanceof MaidRestStationBlockEntity be)) return;
            if (!be.canOperatorAccess(sp.getUUID())) return;

            int slot = payload.filterSlot();
            if (slot < 0 || slot >= MaidRestStationBlockEntity.FILTER_SLOT_COUNT) return;
            CompoundTag raw = payload.itemStackTag();
            if (raw != null && !raw.isEmpty() && !isNbtWithinByteLimit(raw, MAX_TEMPLATE_NBT_BYTES)) {
                BiocomputerMaidBridge.LOGGER.debug("Rejected oversized StationFilterTemplatePayload from {}", sp.getGameProfile().getName());
                return;
            }
            ItemStack parsed = (raw == null || raw.isEmpty())
                ? ItemStack.EMPTY
                : ItemStack.parseOptional(level.registryAccess(), raw);
            be.setFilterGhostSlot(slot, parsed.isEmpty() ? ItemStack.EMPTY : parsed.copyWithCount(1));
            broadcastStationSnapshot(level, pos, be);
        });
    }

    private static void handleClientSnapshot(StationSnapshotPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (ctx.player().containerMenu instanceof MaidRestStationMenu menu
                && menu.getStationPos().equals(payload.stationPos())) {
                menu.applySnapshot(payload.snapshot());
            }
        });
    }
}
