package com.biofrontier.maidbridge.menu;

import com.biofrontier.maidbridge.BiocomputerMaidBridge;
import com.biofrontier.maidbridge.block.AlertState;
import com.biofrontier.maidbridge.block.DispatchPolicy;
import com.biofrontier.maidbridge.block.MaidRestStationBlockEntity;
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
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.UUID;

/**
 * 休息站 GUI 双向同步网络包（NeoForge 1.21.1 CustomPacketPayload）。
 */
public final class StationSyncPayloads {
    private StationSyncPayloads() {}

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
        TOGGLE_SHEAR_FOLIAGE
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

    public static void register(RegisterPayloadHandlersEvent event) {
        PayloadRegistrar registrar = event.registrar("2");
        registrar.playToServer(
            StationActionPayload.TYPE,
            StationActionPayload.STREAM_CODEC,
            StationSyncPayloads::handleServerAction
        );
        registrar.playToClient(
            StationSnapshotPayload.TYPE,
            StationSnapshotPayload.STREAM_CODEC,
            StationSyncPayloads::handleClientSnapshot
        );
        com.biofrontier.maidbridge.phone.PhoneSyncPayloads.registerAll(registrar);
    }

    private static void handleServerAction(StationActionPayload payload, IPayloadContext ctx) {
        ctx.enqueueWork(() -> {
            if (!(ctx.player() instanceof ServerPlayer sp)) return;
            if (!(sp.level() instanceof ServerLevel level)) return;
            BlockPos pos = payload.stationPos();
            if (!(sp.containerMenu instanceof MaidRestStationMenu openMenu) || !openMenu.getStationPos().equals(pos)) return;
            if (!level.isLoaded(pos) || sp.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > 100.0) return;
            if (!(level.getBlockEntity(pos) instanceof MaidRestStationBlockEntity be)) return;
            if (!be.canOperatorAccess(sp.getUUID())) return;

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
            }

            // 每次操作后立即推最新快照回客户端刷新 UI
            PacketDistributor.sendToPlayer(sp, new StationSnapshotPayload(pos, be.buildGuiSnapshot(level)));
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
