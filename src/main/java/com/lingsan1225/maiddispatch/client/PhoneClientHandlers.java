package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.util.BridgeSounds;
import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.compat.biotech.BiotechClientCompat;
import com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads;
import com.lingsan1225.maiddispatch.phone.PhoneWishData;
import com.lingsan1225.maiddispatch.phone.ProgravityPhoneItem;
import com.lingsan1225.maiddispatch.phone.StationNames;
import com.lingsan1225.maiddispatch.phone.SupplyKitData;
import com.lingsan1225.maiddispatch.workspace.WorkspaceBox;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 客户端本地状态缓存与网络回调分发器（仅在 Dist.CLIENT 下加载）。
 */
public final class PhoneClientHandlers {
    public record ContactRuntimeView(
        ProgravityPhoneItem.ContactKind kind,
        String state,
        String errorDetail,
        @Nullable Component errorDetailComponent,
        List<String> registeredWishes,
        List<PhoneWishData.ChatMessage> messages,
        boolean loaded,
        int idleMaids,
        int totalMaids,
        int queueSize,
        String alertState,
        long workspaceUnionVolume,
        List<WorkspaceBox> workspaceBoxes,
        boolean hasWarpUpgrade,
        int combatSupportActiveCount,
        List<String> backpackLabels,
        @Nullable String stationName
    ) {
        public ContactRuntimeView(
            String state,
            String errorDetail,
            List<String> registeredWishes,
            List<PhoneWishData.ChatMessage> messages
        ) {
            this(
                ProgravityPhoneItem.ContactKind.BIOCOMPUTER, state, errorDetail, null, registeredWishes, messages,
                ModCompat.STATE_RUNNING.equals(state), 0, 0, 0, "none", 0L, List.of(), false, 0, List.of(), null
            );
        }

        public boolean isStation() {
            return kind == ProgravityPhoneItem.ContactKind.STATION;
        }

        public boolean online() {
            return isStation() ? loaded : ModCompat.STATE_RUNNING.equals(state);
        }

        public boolean isError() {
            return ModCompat.STATE_ERROR.equals(state);
        }

        public String resolvedErrorDetail() {
            if (errorDetailComponent != null) {
                return errorDetailComponent.getString();
            }
            return errorDetail == null ? "" : errorDetail;
        }

        public ContactRuntimeView withMessages(List<PhoneWishData.ChatMessage> nextMsgs) {
            return new ContactRuntimeView(
                kind, state, errorDetail, errorDetailComponent, registeredWishes, nextMsgs,
                loaded, idleMaids, totalMaids, queueSize, alertState, workspaceUnionVolume, workspaceBoxes,
                hasWarpUpgrade, combatSupportActiveCount, backpackLabels, stationName
            );
        }

        public ContactRuntimeView withWorkspace(long nextUnionVolume, List<WorkspaceBox> nextBoxes) {
            return new ContactRuntimeView(
                kind, state, errorDetail, errorDetailComponent, registeredWishes, messages,
                loaded, idleMaids, totalMaids, queueSize, alertState,
                Math.max(0L, nextUnionVolume), nextBoxes == null ? List.of() : List.copyOf(nextBoxes),
                hasWarpUpgrade, combatSupportActiveCount, backpackLabels, stationName
            );
        }
    }

    public record ActiveStationWorkspace(
        String stationKey,
        String stationName,
        ResourceLocation dimension,
        BlockPos stationPos,
        List<WorkspaceBox> boxes
    ) {}

    public record PresetMeta(
        String name,
        String description,
        String author,
        boolean builtIn
    ) {}

    public record PhoneMetaView(
        List<ProgravityPhoneItem.ContactEntry> contacts,
        int activeIdx,
        boolean selectMode,
        boolean hasSelection,
        @Nullable BlockPos selA,
        @Nullable BlockPos selB
    ) {}

    private static final Map<String, ContactRuntimeView> CONTACT_CACHE = new HashMap<>();
    private static final Map<String, Integer> UNREAD_COUNTS = new HashMap<>();
    private static List<PresetMeta> PRESET_CACHE = new ArrayList<>();
    private static List<SupplyKitData.SupplyKit> SUPPLY_KIT_CACHE = new ArrayList<>();
    @Nullable
    private static PhoneMetaView PHONE_META_CACHE = null;

    private PhoneClientHandlers() {}

    private static HolderLookup.Provider resolveClientRegistries() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level != null) {
            return mc.level.registryAccess();
        }
        if (mc.getConnection() != null) {
            return mc.getConnection().registryAccess();
        }
        return RegistryAccess.EMPTY;
    }

    @Nullable
    public static PhoneMetaView getPhoneMetaCache() {
        return PHONE_META_CACHE;
    }

    public static ContactRuntimeView getContactView(String computerKey) {
        return CONTACT_CACHE.getOrDefault(
            computerKey,
            new ContactRuntimeView(ModCompat.STATE_STOPPED, "", List.of(), List.of())
        );
    }

    public static int getUnreadCount(String computerKey) {
        return UNREAD_COUNTS.getOrDefault(computerKey, 0);
    }

    public static void clearUnread(String computerKey) {
        UNREAD_COUNTS.remove(computerKey);
    }

    public static List<PresetMeta> getPresetCache() {
        return List.copyOf(PRESET_CACHE);
    }

    public static List<SupplyKitData.SupplyKit> getSupplyKitCache() {
        return List.copyOf(SUPPLY_KIT_CACHE);
    }

    /** 玩家退出世界/切服时清空所有客户端缓存，防止跨服务器串显示旧联系人与聊天。 */
    public static void clearClientSessionCache() {
        CONTACT_CACHE.clear();
        UNREAD_COUNTS.clear();
        PRESET_CACHE.clear();
        SUPPLY_KIT_CACHE.clear();
        PHONE_META_CACHE = null;
        PhoneSelectionRenderer.resetClientState();
    }

    /**
     * 获取当前手机选中（且位于指定维度）的休息站工作区多盒信息，供世界线框渲染器实时绘制强力胶叠加框。
     */
    @Nullable
    public static ActiveStationWorkspace getActiveStationWorkspace(@Nullable ResourceLocation currentDim) {
        if (currentDim == null || PHONE_META_CACHE == null) return null;
        List<ProgravityPhoneItem.ContactEntry> list = PHONE_META_CACHE.contacts();
        int idx = PHONE_META_CACHE.activeIdx();
        if (idx < 0 || idx >= list.size()) return null;
        ProgravityPhoneItem.ContactEntry active = list.get(idx);
        if (!active.isStation() || !currentDim.equals(active.dimension())) return null;
        ContactRuntimeView view = CONTACT_CACHE.get(active.contactKey());
        List<WorkspaceBox> boxes = view != null ? view.workspaceBoxes() : List.of();
        String rawName = (view != null && view.stationName() != null && !view.stationName().isBlank())
            ? view.stationName()
            : active.alias();
        String resolvedName = ProgravityPhoneItem.displayAliasString(ProgravityPhoneItem.ContactKind.STATION, rawName);
        return new ActiveStationWorkspace(active.contactKey(), resolvedName, active.dimension(), active.pos(), boxes);
    }

    public static void onStateSnapshot(CompoundTag data, boolean openScreen) {
        HolderLookup.Provider registries = resolveClientRegistries();
        CompoundTag contactsTag = data.getCompound("ContactsData");
        for (String key : contactsTag.getAllKeys()) {
            CompoundTag ct = contactsTag.getCompound(key);
            ProgravityPhoneItem.ContactKind kind = ct.contains("Kind", Tag.TAG_STRING)
                ? ProgravityPhoneItem.ContactKind.fromSerializedName(ct.getString("Kind"))
                : (PhoneWishData.isStationKey(key) ? ProgravityPhoneItem.ContactKind.STATION : ProgravityPhoneItem.ContactKind.BIOCOMPUTER);
            String state = ct.getString("State");
            if (state.isBlank()) {
                state = ct.getBoolean("Online")
                    ? ModCompat.STATE_RUNNING
                    : ModCompat.STATE_STOPPED;
            }
            String errorDetail = ct.getString("ErrorDetail");
            Component errorDetailComp = null;
            if (ct.contains("ErrorDetailJson", Tag.TAG_STRING)) {
                String errorDetailJson = ct.getString("ErrorDetailJson");
                if (!errorDetailJson.isBlank()) {
                    try {
                        errorDetailComp = Component.Serializer.fromJson(errorDetailJson, registries);
                    } catch (Exception ignored) {
                        errorDetailComp = null;
                    }
                }
            }
            boolean loaded = ct.contains("ChunkLoaded") ? ct.getBoolean("ChunkLoaded") : ct.getBoolean("Online");

            List<String> wishes = new ArrayList<>();
            ListTag wList = ct.getList("Wishes", Tag.TAG_STRING);
            for (int i = 0; i < wList.size(); i++) {
                wishes.add(wList.getString(i));
            }

            List<PhoneWishData.ChatMessage> msgs = new ArrayList<>();
            ListTag mList = ct.getList("Messages", Tag.TAG_COMPOUND);
            for (int i = 0; i < mList.size(); i++) {
                msgs.add(PhoneWishData.ChatMessage.fromTag(mList.getCompound(i), registries));
            }

            List<WorkspaceBox> wsBoxes = new ArrayList<>();
            if (ct.contains("WorkspaceBoxes", Tag.TAG_LIST)) {
                ListTag bList = ct.getList("WorkspaceBoxes", Tag.TAG_COMPOUND);
                for (int i = 0; i < bList.size(); i++) {
                    WorkspaceBox box = WorkspaceBox.fromTag(bList.getCompound(i));
                    if (box != null) wsBoxes.add(box);
                }
            }

            List<String> bpLabels = new ArrayList<>();
            if (ct.contains("BackpackLabels", Tag.TAG_LIST)) {
                ListTag bl = ct.getList("BackpackLabels", Tag.TAG_STRING);
                for (int i = 0; i < bl.size(); i++) {
                    String s = bl.getString(i);
                    if (!s.isBlank()) bpLabels.add(s);
                }
            }

            String stationName = ct.contains("StationName", Tag.TAG_STRING)
                ? ProgravityPhoneItem.sanitizeAlias(ct.getString("StationName"))
                : "";

            CONTACT_CACHE.put(key, new ContactRuntimeView(
                kind,
                state,
                errorDetail,
                errorDetailComp,
                wishes,
                msgs,
                loaded,
                ct.getInt("IdleMaids"),
                ct.getInt("TotalMaids"),
                ct.getInt("QueueSize"),
                ct.getString("AlertState"),
                ct.getLong("WorkspaceUnionVolume"),
                List.copyOf(wsBoxes),
                ct.getBoolean("HasWarpUpgrade"),
                ct.getInt("CombatSupportActiveCount"),
                List.copyOf(bpLabels),
                stationName.isEmpty() ? null : stationName
            ));
        }

        if (data.contains("Presets", Tag.TAG_COMPOUND)) {
            parsePresetList(data.getCompound("Presets"));
        }

        if (data.contains("SupplyKits", Tag.TAG_COMPOUND)) {
            parseSupplyKits(data.getCompound("SupplyKits"));
        }

        if (data.contains("PhoneMeta", Tag.TAG_COMPOUND)) {
            CompoundTag pm = data.getCompound("PhoneMeta");
            List<ProgravityPhoneItem.ContactEntry> cList = new ArrayList<>();
            ListTag arr = pm.getList("Contacts", Tag.TAG_COMPOUND);
            for (int i = 0; i < arr.size(); i++) {
                CompoundTag ct = arr.getCompound(i);
                ResourceLocation dim = ResourceLocation.tryParse(ct.getString("Dim"));
                if (dim == null) dim = Level.OVERWORLD.location();
                ProgravityPhoneItem.ContactKind kind = ct.contains("Kind", Tag.TAG_STRING)
                    ? ProgravityPhoneItem.ContactKind.fromSerializedName(ct.getString("Kind"))
                    : ProgravityPhoneItem.ContactKind.BIOCOMPUTER;
                cList.add(new ProgravityPhoneItem.ContactEntry(dim, BlockPos.of(ct.getLong("Pos")), ct.getString("Alias"), kind));
            }
            boolean hasSel = pm.getBoolean("HasSel");
            BlockPos selA = hasSel && pm.contains("SelA") ? BlockPos.of(pm.getLong("SelA")) : null;
            BlockPos selB = hasSel && pm.contains("SelB") ? BlockPos.of(pm.getLong("SelB")) : null;
            PHONE_META_CACHE = new PhoneMetaView(
                cList,
                pm.getInt("ActiveIdx"),
                pm.getBoolean("SelectMode"),
                hasSel && selA != null && selB != null,
                selA,
                selB
            );
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc.screen instanceof ProgravityPhoneScreen phoneScreen) {
            phoneScreen.refreshFromCache();
        }
    }

    public static void onWorkspaceSync(String stationKey, long unionVolume, List<WorkspaceBox> boxes) {
        if (stationKey == null || stationKey.isBlank()) return;
        List<WorkspaceBox> safeBoxes = boxes == null ? List.of() : List.copyOf(boxes);
        ContactRuntimeView old = CONTACT_CACHE.get(stationKey);
        if (old != null) {
            CONTACT_CACHE.put(stationKey, old.withWorkspace(unionVolume, safeBoxes));
        } else {
            CONTACT_CACHE.put(stationKey, new ContactRuntimeView(
                ProgravityPhoneItem.ContactKind.STATION,
                ModCompat.STATE_RUNNING,
                "",
                null,
                List.of(),
                List.of(),
                true,
                0,
                0,
                0,
                "none",
                Math.max(0L, unionVolume),
                safeBoxes,
                false,
                0,
                List.of(),
                null
            ));
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen instanceof ProgravityPhoneScreen phoneScreen) {
            phoneScreen.refreshFromCache();
        }
    }

    public static void onChatPush(String computerKey, CompoundTag messageTag) {
        PhoneWishData.ChatMessage msg = PhoneWishData.ChatMessage.fromTag(messageTag, resolveClientRegistries());
        ContactRuntimeView old = CONTACT_CACHE.getOrDefault(
            computerKey,
            new ContactRuntimeView(ModCompat.STATE_STOPPED, "", List.of(), List.of())
        );
        List<PhoneWishData.ChatMessage> nextMsgs = new ArrayList<>(old.messages());
        nextMsgs.add(msg);
        while (nextMsgs.size() > 60) nextMsgs.remove(0);
        // 绝不因收到休息站/错误通知而把能工智人强行改回运行中，严格保留服务端同步来的真实状态
        CONTACT_CACHE.put(computerKey, old.withMessages(nextMsgs));

        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            BridgeSounds.playClientNotify(mc.player, msg.isError());
        }

        if (mc.screen instanceof ProgravityPhoneScreen phoneScreen) {
            if (!computerKey.equals(phoneScreen.getSelectedComputerKey())) {
                UNREAD_COUNTS.merge(computerKey, 1, Integer::sum);
            }
            phoneScreen.refreshFromCache();
            phoneScreen.scrollToBottom();
            PacketDistributor.sendToServer(new PhoneSyncPayloads.PhoneRequestSyncPayload(false));
        } else {
            UNREAD_COUNTS.merge(computerKey, 1, Integer::sum);
            if (mc.player != null) {
                Component actionBar = Component.empty()
                    .append(Component.literal("[Progravity OS] ").withStyle(ChatFormatting.AQUA))
                    .append(msg.resolvedSenderComponent().copy().withStyle(ChatFormatting.YELLOW))
                    .append(Component.literal(": ").withStyle(ChatFormatting.GRAY))
                    .append(msg.resolvedTextComponent().copy().withStyle(msg.isError() ? ChatFormatting.RED : ChatFormatting.WHITE));
                mc.player.displayClientMessage(actionBar, true);
            }
        }
    }

    public static void onPreciousWarning(BlockPos minPos, BlockPos maxPos, CompoundTag blocksSummary) {
        Map<String, Integer> map = new LinkedHashMap<>();
        ListTag items = blocksSummary.getList("Items", Tag.TAG_COMPOUND);
        for (int i = 0; i < items.size(); i++) {
            CompoundTag t = items.getCompound(i);
            map.put(t.getString("Name"), t.getInt("Count"));
        }
        Minecraft.getInstance().setScreen(new PreciousWarningScreen(minPos, maxPos, map));
    }

    public static void onPresetList(CompoundTag listTag, Component feedback) {
        parsePresetList(listTag);
        if (BiotechClientCompat.notifyPresetScreenUpdate(feedback)) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen instanceof ProgravityPhoneScreen phoneScreen) {
            phoneScreen.refreshFromCache();
        }
    }

    public static void onAiContextSnapshot(String contactKey, boolean ok, Component errorMsg, String contextJson) {
        AiAssistantClient.onContextSnapshot(contactKey, ok, errorMsg, contextJson);
    }

    public static void onAiApplyResult(String contactKey, boolean ok, Component message, boolean hasBackup, boolean clearDraft) {
        AiAssistantClient.onApplyResult(contactKey, ok, message, hasBackup, clearDraft);
    }

    private static void parsePresetList(CompoundTag listTag) {
        List<PresetMeta> next = new ArrayList<>();
        ListTag arr = listTag.getList("List", Tag.TAG_COMPOUND);
        for (int i = 0; i < arr.size(); i++) {
            CompoundTag t = arr.getCompound(i);
            next.add(new PresetMeta(
                t.getString("Name"),
                t.getString("Desc"),
                t.getString("Author"),
                t.getBoolean("BuiltIn")
            ));
        }
        PRESET_CACHE = next;
    }

    private static void parseSupplyKits(CompoundTag kitsTag) {
        List<SupplyKitData.SupplyKit> next = new ArrayList<>();
        ListTag arr = kitsTag.getList("Kits", Tag.TAG_COMPOUND);
        for (int i = 0; i < arr.size(); i++) {
            next.add(SupplyKitData.SupplyKit.fromTag(arr.getCompound(i)));
        }
        SUPPLY_KIT_CACHE = next;
    }
}
