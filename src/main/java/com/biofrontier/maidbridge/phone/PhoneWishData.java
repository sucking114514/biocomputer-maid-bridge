package com.biofrontier.maidbridge.phone;

import com.biofrontier.maidbridge.biocomputing.BiocomputerStateProbe;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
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
    private static final int MAX_PENDING_WISHES = 16;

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

        public String attachmentSummary() {
            List<String> parts = new ArrayList<>();
            if (boxMin != null && boxMax != null) {
                int sx = Math.abs(boxMax.getX() - boxMin.getX()) + 1;
                int sy = Math.abs(boxMax.getY() - boxMin.getY()) + 1;
                int sz = Math.abs(boxMax.getZ() - boxMin.getZ()) + 1;
                parts.add("选区 " + sx + "×" + sy + "×" + sz);
            } else {
                parts.add("坐标 " + targetPos.getX() + "," + targetPos.getY() + "," + targetPos.getZ());
            }
            if (schematicFile != null && !schematicFile.isBlank()) {
                parts.add("蓝图 " + schematicFile);
            }
            if (listSummary != null && !listSummary.isBlank()) {
                parts.add(listSummary);
            } else if (itemId != null && !itemId.isBlank() && itemCount > 0) {
                String shortItem = itemId.contains(":") ? itemId.substring(itemId.indexOf(':') + 1) : itemId;
                parts.add(shortItem + " ×" + itemCount);
            }
            return String.join(" · ", parts);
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

    public record ChatMessage(
        boolean fromPlayer,
        String senderLabel,
        String text,
        String attachmentSummary,
        long gameTime,
        boolean isError
    ) {
        public ChatMessage(boolean fromPlayer, String senderLabel, String text, String attachmentSummary, long gameTime) {
            this(fromPlayer, senderLabel, text, attachmentSummary, gameTime, !fromPlayer && looksLikeErrorText(text));
        }

        public CompoundTag toTag() {
            CompoundTag tag = new CompoundTag();
            tag.putBoolean("FromPlayer", fromPlayer);
            tag.putString("Sender", senderLabel == null ? "" : senderLabel);
            tag.putString("Text", text == null ? "" : text);
            tag.putString("Attach", attachmentSummary == null ? "" : attachmentSummary);
            tag.putLong("Time", gameTime);
            tag.putBoolean("IsError", isError);
            return tag;
        }

        public static ChatMessage fromTag(CompoundTag tag) {
            boolean fromPlayer = tag.getBoolean("FromPlayer");
            String text = tag.getString("Text");
            boolean err = tag.contains("IsError") ? tag.getBoolean("IsError") : (!fromPlayer && looksLikeErrorText(text));
            return new ChatMessage(
                fromPlayer,
                tag.getString("Sender"),
                text,
                tag.getString("Attach"),
                tag.getLong("Time"),
                err
            );
        }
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
        public WishEnvelope activeWish = null;
        public long lastHeartbeatTick = 0L;
        public String lastKnownState = BiocomputerStateProbe.STATE_STOPPED;
        public String lastErrorDetail = "";
    }

    private final Map<String, ComputerRecord> computers = new HashMap<>();
    private final Map<String, List<ChatMessage>> chats = new HashMap<>();

    public static String computerKey(ResourceLocation dim, BlockPos pos) {
        return dim.toString() + "@" + pos.asLong();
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
                String w = wishList.getString(i).trim();
                if (!w.isBlank()) rec.registeredWishes.put(w, hb);
            }
            ListTag wishEntryList = ct.getList("WishEntries", Tag.TAG_COMPOUND);
            for (int i = 0; i < wishEntryList.size(); i++) {
                CompoundTag wt = wishEntryList.getCompound(i);
                String w = wt.getString("Name").trim();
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
                list.add(ChatMessage.fromTag(msgs.getCompound(i)));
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
            for (ChatMessage m : entry.getValue()) msgs.add(m.toTag());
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

        String trimmed = wishName == null ? "" : wishName.trim();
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
        appendChatInternal(
            envelope.senderUuid(),
            compKey,
            new ChatMessage(true, envelope.senderName(), envelope.wishName(), envelope.attachmentSummary(), envelope.sentGameTime())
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
        String compKey = computerKey(level.dimension().location(), computerPos);
        ComputerRecord rec = getOrCreateComputer(compKey);
        long now = level.getServer().overworld().getGameTime();
        rec.lastHeartbeatTick = now;

        Set<UUID> recipients = new LinkedHashSet<>();
        if (rec.activeWish != null && rec.activeWish.senderUuid().getMostSignificantBits() != 0L) {
            recipients.add(rec.activeWish.senderUuid());
        } else {
            recipients.addAll(rec.knownOwners);
        }

        MinecraftServer server = level.getServer();
        ChatMessage msg = new ChatMessage(false, senderLabel, text.trim(), "", now, isError || looksLikeErrorText(text));
        for (UUID playerUuid : recipients) {
            appendChatInternal(playerUuid, compKey, msg);
            ServerPlayer online = server.getPlayerList().getPlayer(playerUuid);
            if (online != null) {
                PacketDistributor.sendToPlayer(online, new PhoneSyncPayloads.PhoneChatPushPayload(compKey, msg.toTag()));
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
        ChatMessage msg = new ChatMessage(false, senderLabel, text.trim(), "", now, isError || looksLikeErrorText(text));
        appendChatInternal(playerUuid, compKey, msg);
        setDirty();

        ServerPlayer online = anyLevel.getServer().getPlayerList().getPlayer(playerUuid);
        if (online != null) {
            PacketDistributor.sendToPlayer(online, new PhoneSyncPayloads.PhoneChatPushPayload(compKey, msg.toTag()));
        }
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
        String targetKey = (preferredCompKey != null && !preferredCompKey.isBlank()) ? preferredCompKey : null;
        if (targetKey == null) {
            long bestTick = Long.MIN_VALUE;
            for (Map.Entry<String, ComputerRecord> entry : computers.entrySet()) {
                ComputerRecord rec = entry.getValue();
                if (rec.knownOwners.contains(playerUuid) && rec.lastHeartbeatTick >= bestTick) {
                    bestTick = rec.lastHeartbeatTick;
                    targetKey = entry.getKey();
                }
            }
        }
        if (targetKey != null) {
            pushDirectNotification(anyLevel, playerUuid, targetKey, senderLabel, text);
            return;
        }
        ServerPlayer online = anyLevel.getServer().getPlayerList().getPlayer(playerUuid);
        if (online != null) {
            online.displayClientMessage(net.minecraft.network.chat.Component.literal(senderLabel + " " + text), false);
        }
    }

    private void appendChatInternal(UUID playerUuid, String compKey, ChatMessage msg) {
        List<ChatMessage> list = chats.computeIfAbsent(chatKey(playerUuid, compKey), k -> new ArrayList<>());
        list.add(msg);
        while (list.size() > MAX_CHAT_HISTORY) {
            list.remove(0);
        }
    }

    public List<ChatMessage> getChatHistory(UUID playerUuid, String compKey) {
        List<ChatMessage> list = chats.get(chatKey(playerUuid, compKey));
        return list == null ? List.of() : List.copyOf(list);
    }

    /**
     * 每秒巡检全部已登记的能工智人状态：
     * - 实时追踪「运行中 / 出错了 / 已关机」跳变；
     * - 一旦检测到某台能工智人刚报错停机，立即向在线主人推送错误提醒（触发「村民：拒绝」提示音）并同步状态。
     */
    public void tickMonitorComputers(MinecraftServer server) {
        if (computers.isEmpty()) return;
        ServerLevel overworld = server.overworld();
        for (Map.Entry<String, ComputerRecord> entry : computers.entrySet()) {
            String compKey = entry.getKey();
            ComputerRecord rec = entry.getValue();
            BiocomputerStateProbe.ProbeResult probed = BiocomputerStateProbe.probe(server, compKey);
            if (!probed.loaded()) continue;

            String prev = rec.lastKnownState;
            String next = probed.state();
            rec.lastKnownState = next;
            rec.lastErrorDetail = probed.errorDetail();

            if (!next.equals(prev)) {
                boolean newlyErrored = BiocomputerStateProbe.STATE_ERROR.equals(next);
                for (UUID ownerUuid : rec.knownOwners) {
                    ServerPlayer online = server.getPlayerList().getPlayer(ownerUuid);
                    if (online == null) continue;
                    if (newlyErrored) {
                        String reason = probed.errorDetail().isBlank() ? "程序运行异常" : probed.errorDetail();
                        pushDirectNotification(
                            overworld, ownerUuid, compKey,
                            "能工智人", "程序报错已停止（" + reason + "），请检查拼图后重新启动！",
                            true
                        );
                    }
                    // 向在线主人同步一次手机快照，确保打开/手持终端时状态即时更新
                    PhoneSyncPayloads.sendFullPhoneSnapshot(online, false);
                }
            }
        }
    }

    /**
     * 解析某台能工智人当前权威状态（已加载区块直接探针实测；未加载区块按缓存/心跳降级）。
     */
    private String resolveComputerState(MinecraftServer server, String compKey, @Nullable ComputerRecord rec, long now, String[] detailOut) {
        BiocomputerStateProbe.ProbeResult probed = BiocomputerStateProbe.probe(server, compKey);
        if (probed.loaded()) {
            if (rec != null) {
                rec.lastKnownState = probed.state();
                rec.lastErrorDetail = probed.errorDetail();
            }
            detailOut[0] = probed.errorDetail();
            return probed.state();
        }
        if (rec != null) {
            if (BiocomputerStateProbe.STATE_ERROR.equals(rec.lastKnownState)) {
                detailOut[0] = rec.lastErrorDetail;
                return BiocomputerStateProbe.STATE_ERROR;
            }
            if (rec.lastHeartbeatTick > 0 && (now - rec.lastHeartbeatTick) <= 120L) {
                detailOut[0] = "";
                return BiocomputerStateProbe.STATE_RUNNING;
            }
        }
        detailOut[0] = "";
        return BiocomputerStateProbe.STATE_STOPPED;
    }

    /**
     * 为玩家手机打包所有联系人的实时状态（running / error / stopped）、注册愿望列表与聊天记录快照。
     */
    public CompoundTag buildPhoneSyncTag(ServerPlayer player, List<String> contactKeys) {
        CompoundTag out = new CompoundTag();
        long now = player.server.overworld().getGameTime();
        CompoundTag contactsData = new CompoundTag();

        for (String compKey : contactKeys) {
            CompoundTag ct = new CompoundTag();
            ComputerRecord rec = computers.get(compKey);
            String[] detailOut = new String[]{""};
            String state = resolveComputerState(player.server, compKey, rec, now, detailOut);
            boolean online = BiocomputerStateProbe.STATE_RUNNING.equals(state);
            ct.putString("State", state);
            ct.putString("ErrorDetail", detailOut[0]);
            ct.putBoolean("Online", online);

            ListTag wishTags = new ListTag();
            if (rec != null) {
                long refTick = online ? now : rec.lastHeartbeatTick;
                for (Map.Entry<String, Long> we : rec.registeredWishes.entrySet()) {
                    if (refTick - we.getValue() <= 120L) {
                        wishTags.add(StringTag.valueOf(we.getKey()));
                    }
                }
            }
            ct.put("Wishes", wishTags);

            ListTag msgTags = new ListTag();
            for (ChatMessage m : getChatHistory(player.getUUID(), compKey)) {
                msgTags.add(m.toTag());
            }
            ct.put("Messages", msgTags);
            contactsData.put(compKey, ct);
        }

        out.put("ContactsData", contactsData);
        return out;
    }
}
