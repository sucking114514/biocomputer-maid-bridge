package com.lingsan1225.maiddispatch.phone;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.compat.biotech.BiotechCompat;
import com.lingsan1225.maiddispatch.maid.StationWarpHelper;
import com.lingsan1225.maiddispatch.maid.WirelessIORouter;
import com.lingsan1225.maiddispatch.workspace.WorkspaceBox;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.contents.PlainTextContents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.saveddata.SavedData;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 服务端全局持久化（挂在主世界 SavedData）：
 * 1. 每台能工智人已通过「收到手机愿望」积木自动注册的愿望名列表与在线心跳；
 * 2. 待消费的手机愿望队列 & 当前正在执行的活跃愿望上下文；
 * 3. 每个玩家与每台能工智人之间的 Progravity OS 聊天记录（按最新 60 条滚动保存）。
 */
public class PhoneWishData extends SavedData {
    private static final String DATA_NAME = "biocomputer_maid_bridge_phone_wishes";
    private static final int MAX_CHAT_HISTORY = 60;
    private static final int MAX_INACTIVE_SNAPSHOT_CHAT_HISTORY = 12;
    private static final int MAX_PENDING_WISHES = 16;
    private static final int MAX_COMPUTER_RECORDS = 512;
    private static final int MAX_CHAT_THREADS = 1024;
    private static final long STALE_COMPUTER_EXPIRE_TICKS = 24000L * 7L; // 7 个游戏日无心跳自动淘汰孤立记录

    public record WishEnvelope(
        String wishName,
        UUID senderUuid,
        String senderName,
        ResourceLocation senderDim,
        BlockPos targetPos,
        @Nullable BlockPos boxMin,
        @Nullable BlockPos boxMax,
        boolean forcePreciousOverride,
        String schematicFile,
        CompoundTag schematicStackTag,
        String itemId,
        int itemCount,
        CompoundTag itemStackTag,
        CompoundTag extraItemListTag,
        String listSummary,
        long sentGameTime
    ) {
        public String posString() {
            return targetPos.getX() + "," + targetPos.getY() + "," + targetPos.getZ();
        }

        public String areaString() {
            if (boxMin != null && boxMax != null) {
                return boxMin.getX() + "," + boxMin.getY() + "," + boxMin.getZ()
                    + ";"
                    + boxMax.getX() + "," + boxMax.getY() + "," + boxMax.getZ();
            }
            return posString();
        }

        public Component attachmentComponent() {
            return buildAttachmentComponent(
                targetPos, boxMin, boxMax, true, schematicFile, itemId, itemCount, listSummary
            );
        }

        public String attachmentSummary() {
            return attachmentComponent().getString();
        }

        public CompoundTag toTag() {
            CompoundTag tag = new CompoundTag();
            tag.putString("WishName", wishName);
            tag.putUUID("SenderUuid", senderUuid);
            tag.putString("SenderName", senderName);
            tag.putString("SenderDim", senderDim.toString());
            tag.putLong("TargetPos", targetPos.asLong());
            if (boxMin != null && boxMax != null) {
                tag.putLong("BoxMin", boxMin.asLong());
                tag.putLong("BoxMax", boxMax.asLong());
            }
            tag.putBoolean("ForcePrecious", forcePreciousOverride);
            tag.putString("SchematicFile", schematicFile == null ? "" : schematicFile);
            if (schematicStackTag != null && !schematicStackTag.isEmpty()) {
                tag.put("SchematicStack", schematicStackTag.copy());
            }
            tag.putString("ItemId", itemId == null ? "" : itemId);
            tag.putInt("ItemCount", itemCount);
            if (itemStackTag != null && !itemStackTag.isEmpty()) {
                tag.put("ItemStack", itemStackTag.copy());
            }
            if (extraItemListTag != null && !extraItemListTag.isEmpty()) {
                tag.put("ItemList", extraItemListTag.copy());
            }
            if (listSummary != null && !listSummary.isBlank()) {
                tag.putString("ListSummary", listSummary);
            }
            tag.putLong("SentTime", sentGameTime);
            return tag;
        }

        public static WishEnvelope fromTag(CompoundTag tag) {
            BlockPos bMin = tag.contains("BoxMin") ? BlockPos.of(tag.getLong("BoxMin")) : null;
            BlockPos bMax = tag.contains("BoxMax") ? BlockPos.of(tag.getLong("BoxMax")) : null;
            ResourceLocation dim = ResourceLocation.tryParse(tag.getString("SenderDim"));
            if (dim == null) dim = Level.OVERWORLD.location();
            return new WishEnvelope(
                tag.getString("WishName"),
                tag.hasUUID("SenderUuid") ? tag.getUUID("SenderUuid") : new UUID(0L, 0L),
                tag.getString("SenderName"),
                dim,
                BlockPos.of(tag.getLong("TargetPos")),
                bMin,
                bMax,
                tag.getBoolean("ForcePrecious"),
                tag.getString("SchematicFile"),
                tag.contains("SchematicStack", Tag.TAG_COMPOUND) ? tag.getCompound("SchematicStack").copy() : new CompoundTag(),
                tag.getString("ItemId"),
                tag.getInt("ItemCount"),
                tag.contains("ItemStack", Tag.TAG_COMPOUND) ? tag.getCompound("ItemStack").copy() : new CompoundTag(),
                tag.contains("ItemList", Tag.TAG_COMPOUND) ? tag.getCompound("ItemList").copy() : new CompoundTag(),
                tag.getString("ListSummary"),
                tag.getLong("SentTime")
            );
        }
    }

    public static Component buildAttachmentComponent(
        @Nullable BlockPos targetPos,
        @Nullable BlockPos boxMin,
        @Nullable BlockPos boxMax,
        boolean includeCoordsFallback,
        @Nullable String schematicFile,
        @Nullable String itemId,
        int itemCount,
        @Nullable String listSummary
    ) {
        List<Component> parts = new ArrayList<>();
        if (boxMin != null && boxMax != null) {
            int sx = Math.abs(boxMax.getX() - boxMin.getX()) + 1;
            int sy = Math.abs(boxMax.getY() - boxMin.getY()) + 1;
            int sz = Math.abs(boxMax.getZ() - boxMin.getZ()) + 1;
            parts.add(Component.translatable("message.biocomputer_maid_bridge.attachment.selection", sx, sy, sz));
        } else if (includeCoordsFallback && targetPos != null) {
            parts.add(Component.translatable(
                "message.biocomputer_maid_bridge.attachment.coords",
                targetPos.getX(), targetPos.getY(), targetPos.getZ()
            ));
        }
        if (schematicFile != null && !schematicFile.isBlank()) {
            parts.add(Component.translatable("message.biocomputer_maid_bridge.attachment.schematic", schematicFile));
        }
        if (listSummary != null && !listSummary.isBlank()) {
            parts.add(Component.literal(listSummary));
        } else if (itemId != null && !itemId.isBlank() && itemCount > 0) {
            String shortItem = itemId.contains(":") ? itemId.substring(itemId.indexOf(':') + 1) : itemId;
            parts.add(Component.translatable("message.biocomputer_maid_bridge.attachment.item", shortItem, itemCount));
        }
        if (parts.isEmpty()) {
            return Component.empty();
        }
        MutableComponent out = Component.empty();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                out.append(Component.literal(" · "));
            }
            out.append(parts.get(i));
        }
        return out;
    }

    public record ChatMessage(
        boolean fromPlayer,
        String senderLabel,
        String text,
        String attachmentSummary,
        long gameTime,
        boolean isError,
        @Nullable Component senderComponent,
        @Nullable Component textComponent,
        @Nullable Component attachComponent
    ) {
        public ChatMessage(boolean fromPlayer, String senderLabel, String text, String attachmentSummary, long gameTime) {
            this(fromPlayer, senderLabel, text, attachmentSummary, gameTime, !fromPlayer && looksLikeErrorText(text), null, null, null);
        }

        public ChatMessage(boolean fromPlayer, String senderLabel, String text, String attachmentSummary, long gameTime, boolean isError) {
            this(fromPlayer, senderLabel, text, attachmentSummary, gameTime, isError, null, null, null);
        }

        public ChatMessage(
            boolean fromPlayer,
            String senderLabel,
            String text,
            String attachmentSummary,
            long gameTime,
            boolean isError,
            @Nullable Component senderComponent,
            @Nullable Component textComponent
        ) {
            this(fromPlayer, senderLabel, text, attachmentSummary, gameTime, isError, senderComponent, textComponent, null);
        }

        public static ChatMessage ofComponents(
            boolean fromPlayer,
            @Nullable Component senderComponent,
            @Nullable Component textComponent,
            String attachmentSummary,
            long gameTime,
            boolean isError
        ) {
            String fallbackSender = senderComponent == null ? "" : senderComponent.getString();
            String fallbackText = textComponent == null ? "" : textComponent.getString();
            return new ChatMessage(
                fromPlayer,
                fallbackSender,
                fallbackText,
                attachmentSummary == null ? "" : attachmentSummary,
                gameTime,
                isError,
                senderComponent,
                textComponent,
                null
            );
        }

        public static ChatMessage ofComponents(
            boolean fromPlayer,
            @Nullable Component senderComponent,
            @Nullable Component textComponent,
            @Nullable Component attachComponent,
            long gameTime,
            boolean isError
        ) {
            String fallbackSender = senderComponent == null ? "" : senderComponent.getString();
            String fallbackText = textComponent == null ? "" : textComponent.getString();
            Component safeAttach = isEmptyComponent(attachComponent) ? null : attachComponent;
            String fallbackAttach = safeAttach == null ? "" : safeAttach.getString();
            return new ChatMessage(
                fromPlayer,
                fallbackSender,
                fallbackText,
                fallbackAttach,
                gameTime,
                isError,
                senderComponent,
                textComponent,
                safeAttach
            );
        }

        public Component resolvedSenderComponent() {
            if (senderComponent != null) return senderComponent;
            return Component.literal(senderLabel == null ? "" : senderLabel);
        }

        public Component resolvedTextComponent() {
            if (textComponent != null) return textComponent;
            return Component.literal(text == null ? "" : text);
        }

        public boolean hasAttachment() {
            return !isEmptyComponent(attachComponent) || (attachmentSummary != null && !attachmentSummary.isBlank());
        }

        public Component resolvedAttachComponent() {
            if (!isEmptyComponent(attachComponent)) return attachComponent;
            return Component.literal(attachmentSummary == null ? "" : attachmentSummary);
        }

        public CompoundTag toTag(@Nullable HolderLookup.Provider registries) {
            HolderLookup.Provider provider = registries != null ? registries : RegistryAccess.EMPTY;
            CompoundTag tag = new CompoundTag();
            tag.putBoolean("FromPlayer", fromPlayer);
            tag.putString("Sender", senderLabel == null ? "" : senderLabel);
            tag.putString("Text", text == null ? "" : text);
            tag.putString("Attach", attachmentSummary == null ? "" : attachmentSummary);
            tag.putLong("Time", gameTime);
            tag.putBoolean("IsError", isError);
            if (senderComponent != null) {
                try {
                    tag.putString("SenderJson", Component.Serializer.toJson(senderComponent, provider));
                } catch (Exception e) {
                    BiocomputerMaidBridge.LOGGER.debug("Failed to serialize ChatMessage senderComponent", e);
                }
            }
            if (textComponent != null) {
                try {
                    tag.putString("TextJson", Component.Serializer.toJson(textComponent, provider));
                } catch (Exception e) {
                    BiocomputerMaidBridge.LOGGER.debug("Failed to serialize ChatMessage textComponent", e);
                }
            }
            if (!isEmptyComponent(attachComponent)) {
                try {
                    tag.putString("AttachJson", Component.Serializer.toJson(attachComponent, provider));
                } catch (Exception e) {
                    BiocomputerMaidBridge.LOGGER.debug("Failed to serialize ChatMessage attachComponent", e);
                }
            }
            return tag;
        }

        public static ChatMessage fromTag(CompoundTag tag, @Nullable HolderLookup.Provider registries) {
            HolderLookup.Provider provider = registries != null ? registries : RegistryAccess.EMPTY;
            boolean fromPlayer = tag.getBoolean("FromPlayer");
            String sender = tag.getString("Sender");
            String text = tag.getString("Text");
            Component senderComp = null;
            if (tag.contains("SenderJson", Tag.TAG_STRING)) {
                String senderJson = tag.getString("SenderJson");
                if (!senderJson.isBlank()) {
                    try {
                        senderComp = Component.Serializer.fromJson(senderJson, provider);
                    } catch (Exception e) {
                        BiocomputerMaidBridge.LOGGER.debug("Failed to deserialize ChatMessage SenderJson", e);
                    }
                }
            }
            Component textComp = null;
            if (tag.contains("TextJson", Tag.TAG_STRING)) {
                String textJson = tag.getString("TextJson");
                if (!textJson.isBlank()) {
                    try {
                        textComp = Component.Serializer.fromJson(textJson, provider);
                    } catch (Exception e) {
                        BiocomputerMaidBridge.LOGGER.debug("Failed to deserialize ChatMessage TextJson", e);
                    }
                }
            }
            Component attachComp = null;
            if (tag.contains("AttachJson", Tag.TAG_STRING)) {
                String attachJson = tag.getString("AttachJson");
                if (!attachJson.isBlank()) {
                    try {
                        attachComp = Component.Serializer.fromJson(attachJson, provider);
                    } catch (Exception e) {
                        BiocomputerMaidBridge.LOGGER.debug("Failed to deserialize ChatMessage AttachJson", e);
                    }
                }
            }
            boolean err = tag.contains("IsError") ? tag.getBoolean("IsError") : (!fromPlayer && looksLikeErrorText(text));
            return new ChatMessage(
                fromPlayer,
                sender,
                text,
                tag.getString("Attach"),
                tag.getLong("Time"),
                err,
                senderComp,
                textComp,
                attachComp
            );
        }
    }

    private static boolean isEmptyComponent(@Nullable Component component) {
        if (component == null) return true;
        return component.getSiblings().isEmpty()
            && component.getContents() instanceof PlainTextContents plain
            && plain.text().isBlank();
    }

    /**
     * 兜底识别任务错误/告警类通知文本，确保即使未显式传 isError 也能正确改播「村民：拒绝」音效。
     */
    public static boolean looksLikeErrorText(@Nullable String text) {
        if (text == null || text.isBlank()) return false;
        return text.contains("缺料")
            || text.contains("缺少")
            || text.contains("不足")
            || text.contains("失败")
            || text.contains("未找到")
            || text.contains("未附带")
            || text.contains("未配置")
            || text.contains("停工")
            || text.contains("出错")
            || text.contains("报错")
            || text.contains("超限")
            || text.contains("已满")
            || text.contains("无法")
            || text.contains("更高级");
    }

    public static final class ComputerRecord {
        /** 愿望名 -> 最后一次被能工智人轮询到的世界刻；超过 100 刻（5秒）未再轮询的已删除愿望会自动过期隐藏 */
        public final LinkedHashMap<String, Long> registeredWishes = new LinkedHashMap<>();
        public final Deque<WishEnvelope> pendingWishes = new ArrayDeque<>();
        public final Set<UUID> knownOwners = new LinkedHashSet<>();
        @Nullable
        public UUID boundOperatorUuid = null;
        @Nullable
        public WishEnvelope activeWish = null;
        public long lastHeartbeatTick = 0L;
        public String lastKnownState = ModCompat.STATE_STOPPED;
        public String lastErrorDetail = "";
    }

    private final Map<String, ComputerRecord> computers = new HashMap<>();
    private final Map<String, List<ChatMessage>> chats = new HashMap<>();

    public static final String STATION_KEY_PREFIX = "station:";

    public static String computerKey(ResourceLocation dim, BlockPos pos) {
        return dim.toString() + "@" + pos.asLong();
    }

    public static String stationKey(ResourceLocation dim, BlockPos pos) {
        return STATION_KEY_PREFIX + dim.toString() + "@" + pos.asLong();
    }

    public static boolean isStationKey(@Nullable String key) {
        return key != null && key.startsWith(STATION_KEY_PREFIX);
    }

    public static String contactKey(ProgravityPhoneItem.ContactKind kind, ResourceLocation dim, BlockPos pos) {
        return kind == ProgravityPhoneItem.ContactKind.STATION
            ? stationKey(dim, pos)
            : computerKey(dim, pos);
    }

    @Nullable
    public static ParsedContactKey parseContactKey(@Nullable String key) {
        if (key == null || key.isBlank() || key.length() > 128) return null;
        boolean station = isStationKey(key);
        String body = station ? key.substring(STATION_KEY_PREFIX.length()) : key;
        int at = body.indexOf('@');
        if (at <= 0 || at >= body.length() - 1 || body.indexOf('@', at + 1) >= 0) return null;
        ResourceLocation dim = ResourceLocation.tryParse(body.substring(0, at));
        if (dim == null) return null;
        try {
            long posLong = Long.parseLong(body.substring(at + 1));
            return new ParsedContactKey(
                station ? ProgravityPhoneItem.ContactKind.STATION : ProgravityPhoneItem.ContactKind.BIOCOMPUTER,
                dim,
                BlockPos.of(posLong)
            );
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public record ParsedContactKey(
        ProgravityPhoneItem.ContactKind kind,
        ResourceLocation dimension,
        BlockPos pos
    ) {
        public boolean isStation() {
            return kind == ProgravityPhoneItem.ContactKind.STATION;
        }
    }

    public static String chatKey(UUID playerUuid, String compKey) {
        return playerUuid.toString() + "|" + compKey;
    }

    public static PhoneWishData get(ServerLevel anyLevel) {
        ServerLevel overworld = anyLevel.getServer().overworld();
        return overworld.getDataStorage().computeIfAbsent(
            new SavedData.Factory<>(PhoneWishData::new, PhoneWishData::load, null),
            DATA_NAME
        );
    }

    public PhoneWishData() {}

    public static PhoneWishData load(CompoundTag root, HolderLookup.Provider registries) {
        PhoneWishData data = new PhoneWishData();
        CompoundTag compsTag = root.getCompound("Computers");
        for (String key : compsTag.getAllKeys()) {
            CompoundTag ct = compsTag.getCompound(key);
            ComputerRecord rec = new ComputerRecord();
            ListTag wishList = ct.getList("Wishes", Tag.TAG_STRING);
            long hb = ct.getLong("Heartbeat");
            rec.lastHeartbeatTick = hb;
            for (int i = 0; i < wishList.size(); i++) {
                String w = PhoneSyncPayloads.truncateForPacket(wishList.getString(i).trim(), 64);
                if (!w.isBlank()) rec.registeredWishes.put(w, hb);
            }
            ListTag wishEntryList = ct.getList("WishEntries", Tag.TAG_COMPOUND);
            for (int i = 0; i < wishEntryList.size(); i++) {
                CompoundTag wt = wishEntryList.getCompound(i);
                String w = PhoneSyncPayloads.truncateForPacket(wt.getString("Name").trim(), 64);
                if (!w.isBlank()) rec.registeredWishes.put(w, wt.getLong("Tick"));
            }
            ListTag pendingList = ct.getList("Pending", Tag.TAG_COMPOUND);
            for (int i = 0; i < pendingList.size(); i++) {
                rec.pendingWishes.addLast(WishEnvelope.fromTag(pendingList.getCompound(i)));
            }
            ListTag ownersList = ct.getList("Owners", Tag.TAG_STRING);
            for (int i = 0; i < ownersList.size(); i++) {
                try { rec.knownOwners.add(UUID.fromString(ownersList.getString(i))); } catch (IllegalArgumentException ignored) {}
            }
            if (ct.hasUUID("BoundOperator")) {
                rec.boundOperatorUuid = ct.getUUID("BoundOperator");
            }
            if (ct.contains("ActiveWish", Tag.TAG_COMPOUND)) {
                rec.activeWish = WishEnvelope.fromTag(ct.getCompound("ActiveWish"));
            }
            rec.lastHeartbeatTick = ct.getLong("Heartbeat");
            data.computers.put(key, rec);
        }

        CompoundTag chatsTag = root.getCompound("Chats");
        for (String ck : chatsTag.getAllKeys()) {
            ListTag msgs = chatsTag.getList(ck, Tag.TAG_COMPOUND);
            List<ChatMessage> list = new ArrayList<>();
            for (int i = 0; i < msgs.size(); i++) {
                list.add(ChatMessage.fromTag(msgs.getCompound(i), registries));
            }
            data.chats.put(ck, list);
        }
        return data;
    }

    @Override
    public CompoundTag save(CompoundTag root, HolderLookup.Provider registries) {
        CompoundTag compsTag = new CompoundTag();
        for (Map.Entry<String, ComputerRecord> entry : computers.entrySet()) {
            ComputerRecord rec = entry.getValue();
            CompoundTag ct = new CompoundTag();
            ListTag wishList = new ListTag();
            for (Map.Entry<String, Long> we : rec.registeredWishes.entrySet()) {
                CompoundTag wt = new CompoundTag();
                wt.putString("Name", we.getKey());
                wt.putLong("Tick", we.getValue());
                wishList.add(wt);
            }
            ct.put("WishEntries", wishList);

            ListTag pendingList = new ListTag();
            for (WishEnvelope env : rec.pendingWishes) pendingList.add(env.toTag());
            ct.put("Pending", pendingList);

            ListTag ownersList = new ListTag();
            for (UUID u : rec.knownOwners) ownersList.add(StringTag.valueOf(u.toString()));
            ct.put("Owners", ownersList);

            if (rec.boundOperatorUuid != null) {
                ct.putUUID("BoundOperator", rec.boundOperatorUuid);
            }
            if (rec.activeWish != null) {
                ct.put("ActiveWish", rec.activeWish.toTag());
            }
            ct.putLong("Heartbeat", rec.lastHeartbeatTick);
            compsTag.put(entry.getKey(), ct);
        }
        root.put("Computers", compsTag);

        CompoundTag chatsTag = new CompoundTag();
        for (Map.Entry<String, List<ChatMessage>> entry : chats.entrySet()) {
            ListTag msgs = new ListTag();
            for (ChatMessage m : entry.getValue()) msgs.add(m.toTag(registries));
            chatsTag.put(entry.getKey(), msgs);
        }
        root.put("Chats", chatsTag);
        return root;
    }

    public ComputerRecord getOrCreateComputer(String compKey) {
        return computers.computeIfAbsent(compKey, k -> new ComputerRecord());
    }

    public void registerOwner(String compKey, UUID playerUuid) {
        if (getOrCreateComputer(compKey).knownOwners.add(playerUuid)) {
            setDirty();
        }
    }

    public Set<UUID> getKnownOwners(String compKey) {
        if (compKey == null || compKey.isBlank()) return Set.of();
        ComputerRecord rec = computers.get(compKey);
        return rec == null ? Set.of() : Set.copyOf(rec.knownOwners);
    }

    /**
     * 记录能工智人显式绑定的所有者/操作者 UUID（用于红石自动触发时的受限鉴权，绝不把 null 当全权限）。
     */
    public void setComputerOperator(String compKey, UUID operatorUuid) {
        if (compKey == null || compKey.isBlank() || operatorUuid == null) return;
        ComputerRecord rec = getOrCreateComputer(compKey);
        boolean changed = !operatorUuid.equals(rec.boundOperatorUuid);
        rec.boundOperatorUuid = operatorUuid;
        if (rec.knownOwners.add(operatorUuid)) {
            changed = true;
        }
        if (changed) {
            setDirty();
        }
    }

    @Nullable
    public UUID getComputerOperator(String compKey) {
        if (compKey == null || compKey.isBlank()) return null;
        ComputerRecord rec = computers.get(compKey);
        return rec != null ? rec.boundOperatorUuid : null;
    }

    /**
     * 由「收到手机愿望 [名称]」传感积木每次求值时调用：
     * 1. 自动把该愿望名称注册进这台能工智人的联系人菜单；
     * 2. 刷新在线心跳；
     * 3. 若待办愿望队列里存在同名愿望，立即出队并锁入 activeWish，返回 true！
     */
    public boolean pollMatchingWish(ServerLevel level, BlockPos computerPos, String wishName) {
        String key = computerKey(level.dimension().location(), computerPos);
        ComputerRecord rec = getOrCreateComputer(key);
        long now = level.getServer().overworld().getGameTime();
        rec.lastHeartbeatTick = now;

        String trimmed = PhoneSyncPayloads.truncateForPacket(wishName == null ? "" : wishName.trim(), 64);
        if (!trimmed.isBlank()) {
            boolean isNew = !rec.registeredWishes.containsKey(trimmed);
            rec.registeredWishes.put(trimmed, now);
            // 清理超过 120 tick（6秒）未被本机再次轮询的已删除旧愿望
            boolean pruned = rec.registeredWishes.entrySet().removeIf(e -> (now - e.getValue()) > 120L);
            if (isNew || pruned) setDirty();
        }

        if (trimmed.isBlank() || rec.pendingWishes.isEmpty()) {
            return false;
        }

        // 查找队列中最早一条匹配该名称的愿望（忽略首尾空格与大小写）
        WishEnvelope matched = null;
        for (WishEnvelope env : rec.pendingWishes) {
            if (env.wishName().equalsIgnoreCase(trimmed)) {
                matched = env;
                break;
            }
        }
        if (matched != null) {
            rec.pendingWishes.remove(matched);
            rec.activeWish = matched;
            rec.knownOwners.add(matched.senderUuid());
            setDirty();
            return true;
        }
        return false;
    }

    @Nullable
    public WishEnvelope getActiveWish(ResourceLocation dim, BlockPos computerPos) {
        ComputerRecord rec = computers.get(computerKey(dim, computerPos));
        return rec != null ? rec.activeWish : null;
    }

    public void enqueueWish(ServerLevel anyLevel, String compKey, WishEnvelope envelope) {
        ComputerRecord rec = getOrCreateComputer(compKey);
        rec.knownOwners.add(envelope.senderUuid());
        while (rec.pendingWishes.size() >= MAX_PENDING_WISHES) {
            rec.pendingWishes.pollFirst();
        }
        rec.pendingWishes.addLast(envelope);
        // 同步记入玩家的发送气泡
        Component attachComp = envelope.attachmentComponent();
        appendChatInternal(
            envelope.senderUuid(),
            compKey,
            new ChatMessage(
                true,
                envelope.senderName(),
                envelope.wishName(),
                isEmptyComponent(attachComp) ? "" : attachComp.getString(),
                envelope.sentGameTime(),
                false,
                null,
                null,
                isEmptyComponent(attachComp) ? null : attachComp
            )
        );
        setDirty();
    }

    /**
     * 记录玩家发给休息站（或任意联系人）的一条聊天发送气泡，不进入能工智人愿望轮询队列。
     */
    public void recordPlayerChat(
        ServerLevel anyLevel,
        UUID playerUuid,
        String contactKey,
        String senderName,
        String text,
        String attachmentSummary
    ) {
        if (playerUuid == null || contactKey == null || contactKey.isBlank() || text == null || text.isBlank()) return;
        long now = anyLevel.getServer().overworld().getGameTime();
        appendChatInternal(
            playerUuid,
            contactKey,
            new ChatMessage(true, senderName == null ? "" : senderName, text.trim(), attachmentSummary == null ? "" : attachmentSummary, now)
        );
        setDirty();
    }

    public void recordPlayerChat(
        ServerLevel anyLevel,
        UUID playerUuid,
        String contactKey,
        String senderName,
        Component text,
        String attachmentSummary
    ) {
        if (playerUuid == null || contactKey == null || contactKey.isBlank() || isEmptyComponent(text)) return;
        long now = anyLevel.getServer().overworld().getGameTime();
        Component senderComp = Component.literal(senderName == null ? "" : senderName);
        appendChatInternal(
            playerUuid,
            contactKey,
            ChatMessage.ofComponents(true, senderComp, text, attachmentSummary == null ? "" : attachmentSummary, now, false)
        );
        setDirty();
    }

    public void recordPlayerChat(
        ServerLevel anyLevel,
        UUID playerUuid,
        String contactKey,
        String senderName,
        Component text,
        @Nullable Component attachComponent
    ) {
        if (playerUuid == null || contactKey == null || contactKey.isBlank() || isEmptyComponent(text)) return;
        long now = anyLevel.getServer().overworld().getGameTime();
        Component senderComp = Component.literal(senderName == null ? "" : senderName);
        appendChatInternal(
            playerUuid,
            contactKey,
            ChatMessage.ofComponents(true, senderComp, text, attachComponent, now, false)
        );
        setDirty();
    }

    /**
     * 能工智人或休息站向手机发送回复气泡，并实时推送给在线玩家（正常消息播“村民：同意”，错误消息播“村民：拒绝”）。
     */
    public void sendReplyToPhone(ServerLevel level, BlockPos computerPos, String senderLabel, String text) {
        sendReplyToPhone(level, computerPos, senderLabel, text, looksLikeErrorText(text));
    }

    public void sendReplyToPhone(ServerLevel level, BlockPos computerPos, String senderLabel, String text, boolean isError) {
        if (text == null || text.isBlank()) return;
        long now = level.getServer().overworld().getGameTime();
        dispatchComputerReply(level, computerPos, new ChatMessage(false, senderLabel, text.trim(), "", now, isError), now);
    }

    public void sendReplyToPhone(ServerLevel level, BlockPos computerPos, Component sender, Component text, boolean isError) {
        if (isEmptyComponent(text)) return;
        long now = level.getServer().overworld().getGameTime();
        Component safeSender = sender == null ? Component.empty() : sender;
        dispatchComputerReply(level, computerPos, ChatMessage.ofComponents(false, safeSender, text, "", now, isError), now);
    }

    private void dispatchComputerReply(ServerLevel level, BlockPos computerPos, ChatMessage msg, long now) {
        String compKey = computerKey(level.dimension().location(), computerPos);
        ComputerRecord rec = getOrCreateComputer(compKey);
        rec.lastHeartbeatTick = now;

        Set<UUID> recipients = new LinkedHashSet<>();
        if (rec.activeWish != null && rec.activeWish.senderUuid().getMostSignificantBits() != 0L) {
            recipients.add(rec.activeWish.senderUuid());
        } else {
            recipients.addAll(rec.knownOwners);
        }

        MinecraftServer server = level.getServer();
        HolderLookup.Provider registries = level.registryAccess();
        for (UUID playerUuid : recipients) {
            appendChatInternal(playerUuid, compKey, msg);
            ServerPlayer online = server.getPlayerList().getPlayer(playerUuid);
            if (online != null) {
                PacketDistributor.sendToPlayer(online, new PhoneSyncPayloads.PhoneChatPushPayload(compKey, msg.toTag(registries)));
            }
        }
        setDirty();
    }

    /**
     * 直接向指定玩家某个联系人窗口推送一条系统/休息站消息（如缺料清单、快递回执）。
     */
    public void pushDirectNotification(ServerLevel anyLevel, UUID playerUuid, String compKey, String senderLabel, String text) {
        pushDirectNotification(anyLevel, playerUuid, compKey, senderLabel, text, looksLikeErrorText(text));
    }

    public void pushDirectNotification(ServerLevel anyLevel, UUID playerUuid, String compKey, String senderLabel, String text, boolean isError) {
        if (playerUuid == null || text == null || text.isBlank()) return;
        long now = anyLevel.getServer().overworld().getGameTime();
        pushDirectMessageInternal(anyLevel, playerUuid, compKey, new ChatMessage(false, senderLabel, text.trim(), "", now, isError));
    }

    public void pushDirectNotification(ServerLevel anyLevel, UUID playerUuid, String compKey, Component sender, Component text, boolean isError) {
        if (playerUuid == null || isEmptyComponent(text)) return;
        long now = anyLevel.getServer().overworld().getGameTime();
        Component safeSender = sender == null ? Component.empty() : sender;
        pushDirectMessageInternal(anyLevel, playerUuid, compKey, ChatMessage.ofComponents(false, safeSender, text, "", now, isError));
    }

    private void pushDirectMessageInternal(ServerLevel anyLevel, UUID playerUuid, String compKey, ChatMessage msg) {
        appendChatInternal(playerUuid, compKey, msg);
        setDirty();

        ServerPlayer online = anyLevel.getServer().getPlayerList().getPlayer(playerUuid);
        if (online != null) {
            PacketDistributor.sendToPlayer(online, new PhoneSyncPayloads.PhoneChatPushPayload(compKey, msg.toTag(anyLevel.registryAccess())));
        }
    }

    @Nullable
    private String resolveCourierTargetKey(UUID playerUuid, @Nullable String preferredCompKey) {
        if (preferredCompKey != null && !preferredCompKey.isBlank()) {
            return preferredCompKey;
        }
        String targetKey = null;
        long bestTick = Long.MIN_VALUE;
        for (Map.Entry<String, ComputerRecord> entry : computers.entrySet()) {
            ComputerRecord rec = entry.getValue();
            if (rec.knownOwners.contains(playerUuid) && rec.lastHeartbeatTick >= bestTick) {
                bestTick = rec.lastHeartbeatTick;
                targetKey = entry.getKey();
            }
        }
        return targetKey;
    }

    /**
     * 推送跨维度快递回执：优先归档到发起本次任务的能工智人聊天窗；
     * 若非手机发起（例如定时巡检），自动回退到该玩家最近活跃的绑定能工智人窗口；
     * 若尚未绑定任何能工智人，则直接以聊天栏系统提示兜底显示。
     */
    public void pushCourierReceipt(
        ServerLevel anyLevel,
        UUID playerUuid,
        @Nullable String preferredCompKey,
        String senderLabel,
        String text
    ) {
        if (playerUuid == null || text == null || text.isBlank()) return;
        String targetKey = resolveCourierTargetKey(playerUuid, preferredCompKey);
        if (targetKey != null) {
            pushDirectNotification(anyLevel, playerUuid, targetKey, senderLabel, text);
            return;
        }
        ServerPlayer online = anyLevel.getServer().getPlayerList().getPlayer(playerUuid);
        if (online != null) {
            online.displayClientMessage(Component.literal(senderLabel + " " + text), false);
        }
    }

    public void pushCourierReceipt(
        ServerLevel anyLevel,
        UUID playerUuid,
        @Nullable String preferredCompKey,
        Component sender,
        Component text,
        boolean isError
    ) {
        if (playerUuid == null || isEmptyComponent(text)) return;
        String targetKey = resolveCourierTargetKey(playerUuid, preferredCompKey);
        if (targetKey != null) {
            pushDirectNotification(anyLevel, playerUuid, targetKey, sender, text, isError);
            return;
        }
        ServerPlayer online = anyLevel.getServer().getPlayerList().getPlayer(playerUuid);
        if (online != null) {
            Component line = isEmptyComponent(sender)
                ? text
                : Component.empty().append(sender).append(Component.literal(" ")).append(text);
            online.displayClientMessage(line, false);
        }
    }

    private void appendChatInternal(UUID playerUuid, String compKey, ChatMessage msg) {
        String key = chatKey(playerUuid, compKey);
        List<ChatMessage> list = chats.computeIfAbsent(key, k -> new ArrayList<>());
        list.add(msg);
        while (list.size() > MAX_CHAT_HISTORY) {
            list.remove(0);
        }
        pruneOversizedMapsIfNeeded();
    }

    /**
     * P1 #9：玩家删除联系人时清理对应聊天记录与已知主人关联；若该联系人已无任何主人且无活跃愿望，顺手回收其记录。
     */
    public void onPlayerRemovedContact(UUID playerUuid, String contactKey) {
        if (playerUuid == null || contactKey == null || contactKey.isBlank()) return;
        boolean changed = chats.remove(chatKey(playerUuid, contactKey)) != null;
        ComputerRecord rec = computers.get(contactKey);
        if (rec != null) {
            if (rec.knownOwners.remove(playerUuid)) {
                changed = true;
            }
            if (rec.knownOwners.isEmpty() && rec.pendingWishes.isEmpty() && rec.activeWish == null && rec.boundOperatorUuid == null) {
                computers.remove(contactKey);
                changed = true;
            }
        }
        if (changed) {
            setDirty();
        }
    }

    private void pruneOversizedMapsIfNeeded() {
        boolean changed = false;
        if (chats.size() > MAX_CHAT_THREADS) {
            String oldestKey = null;
            long oldestTick = Long.MAX_VALUE;
            for (Map.Entry<String, List<ChatMessage>> e : chats.entrySet()) {
                List<ChatMessage> msgs = e.getValue();
                long t = msgs.isEmpty() ? Long.MIN_VALUE : msgs.get(msgs.size() - 1).gameTime();
                if (t < oldestTick) {
                    oldestTick = t;
                    oldestKey = e.getKey();
                }
            }
            if (oldestKey != null) {
                chats.remove(oldestKey);
                changed = true;
            }
        }
        if (computers.size() > MAX_COMPUTER_RECORDS) {
            String oldestComp = null;
            long oldestHb = Long.MAX_VALUE;
            for (Map.Entry<String, ComputerRecord> e : computers.entrySet()) {
                if (e.getValue().lastHeartbeatTick < oldestHb) {
                    oldestHb = e.getValue().lastHeartbeatTick;
                    oldestComp = e.getKey();
                }
            }
            if (oldestComp != null) {
                computers.remove(oldestComp);
                changed = true;
            }
        }
        if (changed) {
            setDirty();
        }
    }

    public List<ChatMessage> getChatHistory(UUID playerUuid, String compKey) {
        List<ChatMessage> list = chats.get(chatKey(playerUuid, compKey));
        return list == null ? List.of() : List.copyOf(list);
    }

    /**
     * 每秒巡检全部已登记的能工智人状态：
     * - 实时追踪「运行中 / 出错了 / 已关机」跳变；
     * - 一旦检测到某台能工智人刚报错停机，立即向在线主人推送错误提醒（触发「村民：拒绝」提示音）并同步状态；
     * - P1 #9：顺带回收区块已加载但方块已拆除或长期无心跳的失效能工智人记录，防止 SavedData 无限膨胀。
     */
    public void tickMonitorComputers(MinecraftServer server) {
        if (computers.isEmpty()) return;
        ServerLevel overworld = server.overworld();
        long now = overworld.getGameTime();
        List<String> toRemove = new ArrayList<>();

        for (Map.Entry<String, ComputerRecord> entry : computers.entrySet()) {
            String compKey = entry.getKey();
            if (isStationKey(compKey)) continue;
            ComputerRecord rec = entry.getValue();

            // 区块已加载但目标位置不再是能工智人方块时，标记为已拆除并回收
            ParsedContactKey parsed = parseContactKey(compKey);
            if (parsed != null && !parsed.isStation()) {
                ServerLevel compLevel = server.getLevel(ResourceKey.create(Registries.DIMENSION, parsed.dimension()));
                if (compLevel != null && compLevel.isLoaded(parsed.pos())) {
                    var be = compLevel.getBlockEntity(parsed.pos());
                    ResourceLocation blockId = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(compLevel.getBlockState(parsed.pos()).getBlock());
                    boolean isBiotechComp = be != null && blockId != null && "create_biotech".equals(blockId.getNamespace());
                    if (!isBiotechComp) {
                        toRemove.add(compKey);
                        continue;
                    }
                }
            }
            // 长期无心跳且无待办愿望/无关联主人时淘汰
            if (rec.lastHeartbeatTick > 0 && (now - rec.lastHeartbeatTick) > STALE_COMPUTER_EXPIRE_TICKS
                && rec.pendingWishes.isEmpty() && rec.knownOwners.isEmpty()) {
                toRemove.add(compKey);
                continue;
            }

            BiotechCompat.ProbeView probed = BiotechCompat.probeComputer(server, compKey);
            if (!probed.loaded()) continue;

            String prev = rec.lastKnownState;
            String next = probed.state();
            rec.lastKnownState = next;
            rec.lastErrorDetail = probed.errorDetail();

            if (!next.equals(prev)) {
                boolean newlyErrored = ModCompat.STATE_ERROR.equals(next);
                for (UUID ownerUuid : rec.knownOwners) {
                    ServerPlayer online = server.getPlayerList().getPlayer(ownerUuid);
                    if (online == null) continue;
                    if (newlyErrored) {
                        Component reasonComp = StationMessages.biocomputerErrorDetailComponent(probed.errorDetail());
                        pushDirectNotification(
                            overworld, ownerUuid, compKey,
                            StationMessages.biocomputerSender(),
                            Component.translatable("message.biocomputer_maid_bridge.biocomputer.runtime_stopped", reasonComp),
                            true
                        );
                    }
                    // 向在线主人同步一次手机快照，确保打开/手持终端时状态即时更新
                    PhoneSyncPayloads.sendFullPhoneSnapshot(online, false);
                }
            }
        }
        if (!toRemove.isEmpty()) {
            for (String deadKey : toRemove) {
                computers.remove(deadKey);
            }
            setDirty();
        }
    }

    /**
     * 解析某台能工智人当前权威状态（已加载区块直接探针实测；未加载区块按缓存/心跳降级）。
     */
    private String resolveComputerState(MinecraftServer server, String compKey, @Nullable ComputerRecord rec, long now, String[] detailOut, boolean[] loadedOut) {
        BiotechCompat.ProbeView probed = BiotechCompat.probeComputer(server, compKey);
        if (probed.loaded()) {
            loadedOut[0] = true;
            if (rec != null) {
                rec.lastKnownState = probed.state();
                rec.lastErrorDetail = probed.errorDetail();
            }
            detailOut[0] = probed.errorDetail();
            return probed.state();
        }
        loadedOut[0] = false;
        if (rec != null) {
            if (ModCompat.STATE_ERROR.equals(rec.lastKnownState)) {
                detailOut[0] = rec.lastErrorDetail;
                return ModCompat.STATE_ERROR;
            }
            if (rec.lastHeartbeatTick > 0 && (now - rec.lastHeartbeatTick) <= 120L) {
                detailOut[0] = "";
                return ModCompat.STATE_RUNNING;
            }
        }
        detailOut[0] = "";
        return ModCompat.STATE_STOPPED;
    }

    public CompoundTag buildPhoneSyncTag(ServerPlayer player, List<String> contactKeys) {
        return buildPhoneSyncTag(player, contactKeys, null);
    }

    /**
     * 为玩家手机打包所有联系人的实时状态（running / error / stopped）、注册愿望列表与聊天记录快照。
     * 当前活跃联系人下发完整近期聊天记录，非活跃联系人仅下发最近 12 条（切换时按需补全），降低 S2C 快照体积。
     */
    public CompoundTag buildPhoneSyncTag(ServerPlayer player, List<String> contactKeys, @Nullable String activeContactKey) {
        CompoundTag out = new CompoundTag();
        long now = player.server.overworld().getGameTime();
        CompoundTag contactsData = new CompoundTag();

        for (String compKey : contactKeys) {
            CompoundTag ct = new CompoundTag();
            if (isStationKey(compKey)) {
                fillStationContactSyncTag(player.server, player.getUUID(), compKey, ct);
                ct.put("Wishes", new ListTag());
            } else {
                ComputerRecord rec = computers.get(compKey);
                String[] detailOut = new String[]{""};
                boolean[] loadedOut = new boolean[]{false};
                String state = resolveComputerState(player.server, compKey, rec, now, detailOut, loadedOut);
                boolean online = ModCompat.STATE_RUNNING.equals(state);
                ct.putString("Kind", ProgravityPhoneItem.ContactKind.BIOCOMPUTER.getSerializedName());
                ct.putString("State", state);
                ct.putString("ErrorDetail", detailOut[0]);
                if (detailOut[0] != null && !detailOut[0].isBlank()) {
                    try {
                        ct.putString(
                            "ErrorDetailJson",
                            Component.Serializer.toJson(
                                StationMessages.biocomputerErrorDetailComponent(detailOut[0]),
                                player.registryAccess()
                            )
                        );
                    } catch (Exception e) {
                        BiocomputerMaidBridge.LOGGER.debug("Failed to serialize biocomputer ErrorDetailJson", e);
                    }
                }
                ct.putBoolean("Online", online);
                ct.putBoolean("ChunkLoaded", loadedOut[0]);

                ListTag wishTags = new ListTag();
                if (rec != null) {
                    long refTick = online ? now : rec.lastHeartbeatTick;
                    for (Map.Entry<String, Long> we : rec.registeredWishes.entrySet()) {
                        if (refTick - we.getValue() <= 120L) {
                            wishTags.add(StringTag.valueOf(PhoneSyncPayloads.truncateForPacket(we.getKey(), 64)));
                        }
                    }
                }
                ct.put("Wishes", wishTags);
            }

            ListTag msgTags = new ListTag();
            List<ChatMessage> history = getChatHistory(player.getUUID(), compKey);
            HolderLookup.Provider registries = player.registryAccess();
            int msgLimit = (activeContactKey == null || compKey.equals(activeContactKey))
                ? MAX_CHAT_HISTORY
                : MAX_INACTIVE_SNAPSHOT_CHAT_HISTORY;
            int startIdx = Math.max(0, history.size() - msgLimit);
            for (int i = startIdx; i < history.size(); i++) {
                msgTags.add(history.get(i).toTag(registries));
            }
            ct.put("Messages", msgTags);
            contactsData.put(compKey, ct);
        }

        out.put("ContactsData", contactsData);
        return out;
    }

    private void fillStationContactSyncTag(MinecraftServer server, UUID viewerUuid, String stationKey, CompoundTag ct) {
        ct.putString("Kind", ProgravityPhoneItem.ContactKind.STATION.getSerializedName());
        ParsedContactKey parsed = parseContactKey(stationKey);
        if (parsed == null || !parsed.isStation()) {
            ct.putString("State", ModCompat.STATE_STOPPED);
            ct.putString("ErrorDetail", "");
            ct.putString("ErrorDetailJson", "");
            ct.putBoolean("Online", false);
            return;
        }
        ServerLevel level = StationWarpHelper.resolveLevel(server, parsed.dimension());
        // 手机同步快照默认只读已加载休息站，绝不在每次刷新时同步 getChunk 拉起全部远程联系人区块
        MaidRestStationBlockEntity station = StationWarpHelper.resolveStation(server, parsed.dimension(), parsed.pos(), false);
        if (level == null || station == null) {
            ct.putString("State", ModCompat.STATE_STOPPED);
            ct.putString("ErrorDetail", "");
            ct.putString("ErrorDetailJson", "");
            ct.putBoolean("Online", false);
            return;
        }
        boolean alerting = station.getAlertState().isAlerting();
        ct.putString("State", alerting ? ModCompat.STATE_ERROR : ModCompat.STATE_RUNNING);
        ct.putString("ErrorDetail", station.getAlertDetail());
        String alertDetailJson = station.getAlertDetailJson();
        if (alertDetailJson != null && !alertDetailJson.isEmpty()) {
            ct.putString("ErrorDetailJson", alertDetailJson);
        }
        ct.putBoolean("Online", true);
        String liveStationName = ProgravityPhoneItem.sanitizeAlias(station.getStationName());
        ct.putString("StationName", liveStationName.isBlank() ? station.getStationName() : liveStationName);
        ct.putInt("IdleMaids", station.getIdleWorkingMaidCount(level));
        ct.putInt("TotalMaids", station.getBoundMaids().size());
        ct.putInt("QueueSize", station.getQueueSize());
        ct.putString("AlertState", station.getAlertState().getSerializedName());
        ct.putInt("WorkspaceBoxCount", station.getWorkspaceBoxCount());
        ct.putLong("WorkspaceUnionVolume", station.getWorkspaceUnionVolume());
        ct.putBoolean("HasWarpUpgrade", station.hasWarpDispatchUpgrade());
        ct.putInt("CombatSupportActiveCount", station.getActiveCombatSupportCount(level));
        ListTag wsBoxes = new ListTag();
        for (WorkspaceBox box : station.getWorkspaceBoxes()) {
            wsBoxes.add(box.toTag());
        }
        ct.put("WorkspaceBoxes", wsBoxes);

        ListTag bpLabels = new ListTag();
        for (String label : WirelessIORouter.listPlayerBackpackLabels(station, viewerUuid)) {
            bpLabels.add(StringTag.valueOf(label));
        }
        ct.put("BackpackLabels", bpLabels);
    }
}
