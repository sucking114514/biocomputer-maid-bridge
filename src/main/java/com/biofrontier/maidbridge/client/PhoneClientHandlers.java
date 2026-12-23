package com.biofrontier.maidbridge.client;

import com.biofrontier.maidbridge.biocomputing.BiocomputerStateProbe;
import com.biofrontier.maidbridge.phone.PhoneSyncPayloads;
import com.biofrontier.maidbridge.phone.PhoneWishData;
import com.biofrontier.maidbridge.phone.ProgravityPhoneItem;
import com.biofrontier.maidbridge.phone.SupplyKitData;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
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
        String state,
        String errorDetail,
        List<String> registeredWishes,
        List<PhoneWishData.ChatMessage> messages
    ) {
        public boolean online() {
            return BiocomputerStateProbe.STATE_RUNNING.equals(state);
        }

        public boolean isError() {
            return BiocomputerStateProbe.STATE_ERROR.equals(state);
        }
    }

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

    @Nullable
    public static PhoneMetaView getPhoneMetaCache() {
        return PHONE_META_CACHE;
    }

    public static ContactRuntimeView getContactView(String computerKey) {
        return CONTACT_CACHE.getOrDefault(
            computerKey,
            new ContactRuntimeView(BiocomputerStateProbe.STATE_STOPPED, "", List.of(), List.of())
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

    public static void onStateSnapshot(CompoundTag data, boolean openScreen) {
        CompoundTag contactsTag = data.getCompound("ContactsData");
        for (String key : contactsTag.getAllKeys()) {
            CompoundTag ct = contactsTag.getCompound(key);
            String state = ct.getString("State");
            if (state.isBlank()) {
                state = ct.getBoolean("Online")
                    ? BiocomputerStateProbe.STATE_RUNNING
                    : BiocomputerStateProbe.STATE_STOPPED;
            }
            String errorDetail = ct.getString("ErrorDetail");

            List<String> wishes = new ArrayList<>();
            ListTag wList = ct.getList("Wishes", Tag.TAG_STRING);
            for (int i = 0; i < wList.size(); i++) {
                wishes.add(wList.getString(i));
            }

            List<PhoneWishData.ChatMessage> msgs = new ArrayList<>();
            ListTag mList = ct.getList("Messages", Tag.TAG_COMPOUND);
            for (int i = 0; i < mList.size(); i++) {
                msgs.add(PhoneWishData.ChatMessage.fromTag(mList.getCompound(i)));
            }

            CONTACT_CACHE.put(key, new ContactRuntimeView(state, errorDetail, wishes, msgs));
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
                cList.add(new ProgravityPhoneItem.ContactEntry(dim, BlockPos.of(ct.getLong("Pos")), ct.getString("Alias")));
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

    public static void onChatPush(String computerKey, CompoundTag messageTag) {
        PhoneWishData.ChatMessage msg = PhoneWishData.ChatMessage.fromTag(messageTag);
        ContactRuntimeView old = CONTACT_CACHE.getOrDefault(
            computerKey,
            new ContactRuntimeView(BiocomputerStateProbe.STATE_STOPPED, "", List.of(), List.of())
        );
        List<PhoneWishData.ChatMessage> nextMsgs = new ArrayList<>(old.messages());
        nextMsgs.add(msg);
        while (nextMsgs.size() > 60) nextMsgs.remove(0);
        // 绝不因收到休息站/错误通知而把能工智人强行改回运行中，严格保留服务端同步来的真实状态
        CONTACT_CACHE.put(computerKey, new ContactRuntimeView(old.state(), old.errorDetail(), old.registeredWishes(), nextMsgs));

        Minecraft mc = Minecraft.getInstance();
        if (mc.player != null) {
            if (msg.isError()) {
                mc.player.playNotifySound(SoundEvents.VILLAGER_NO, SoundSource.PLAYERS, 0.85F, 1.0F);
            } else {
                mc.player.playNotifySound(SoundEvents.VILLAGER_YES, SoundSource.PLAYERS, 0.85F, 1.05F);
            }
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
                String textColor = msg.isError() ? "§c" : "§f";
                mc.player.displayClientMessage(
                    Component.literal("§b[Progravity OS] §e" + msg.senderLabel() + "§7: " + textColor + msg.text()),
                    true
                );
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

    public static void onPresetList(CompoundTag listTag, String feedback) {
        parsePresetList(listTag);
        Minecraft mc = Minecraft.getInstance();
        if (mc.screen instanceof ProgramPresetScreen presetScreen) {
            presetScreen.onServerUpdate(feedback);
        } else if (mc.screen instanceof ProgravityPhoneScreen phoneScreen) {
            phoneScreen.refreshFromCache();
        }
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
