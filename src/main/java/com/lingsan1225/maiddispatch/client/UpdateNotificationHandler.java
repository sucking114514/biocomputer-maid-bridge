package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.config.AiClientConfig;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.VersionChecker;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLConfig;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforgespi.language.IModInfo;
import org.apache.maven.artifact.versioning.ComparableVersion;
import org.jetbrains.annotations.Nullable;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 纯客户端内置版本更新提醒（复用 NeoForge/FML 原生 {@link VersionChecker} 异步结果，不自建线程或网络请求）：
 * <ul>
 *   <li>玩家首次进入世界时读取内存中的 {@link VersionChecker.CheckResult}，仅在 {@code OUTDATED}/{@code BETA_OUTDATED} 时提示一次；</li>
 *   <li>若尚处于 {@code PENDING}（例如 FML 单线程串行队列被前置模组阻塞），在全局版本检查开启时每 40 tick（2 秒）做一次纯内存 Map 复查，
 *       最多等待 90 次（约 180 秒）；一旦离开 {@code PENDING} 或超限即停止，绝不阻塞主线程、不另开线程；</li>
 *   <li>同一游戏进程会话内最多提醒一次（切换存档/重连不复位）；异常、断网或开关关闭时全静默。</li>
 * </ul>
 */
@EventBusSubscriber(modid = BiocomputerMaidBridge.MOD_ID, value = Dist.CLIENT)
public final class UpdateNotificationHandler {
    private static final AtomicBoolean NOTIFIED_THIS_SESSION = new AtomicBoolean(false);
    private static final int PENDING_POLL_INTERVAL_TICKS = 40;
    private static final int PENDING_MAX_POLL_ATTEMPTS = 90;
    private static final String FALLBACK_URL =
        "https://www.curseforge.com/minecraft/mc-mods/maid-dispatch-hub";
    private static final String ZH_FALLBACK_PREFIX = "§6[Maid Dispatch Hub] §f已更新至 §a";
    private static final String ZH_FALLBACK_LINK = "§b§n[前往 CurseForge 下载]";
    private static final String ZH_FALLBACK_HOVER = "点击打开 CurseForge 页面查看更新详情";

    private static int pendingPollCountdown = -1;
    private static int pendingRemainingAttempts = 0;

    private UpdateNotificationHandler() {}

    @SubscribeEvent
    public static void onLoggingIn(ClientPlayerNetworkEvent.LoggingIn event) {
        clearPendingPoll();
        if (!AiClientConfig.isUpdateNotificationEnabled()
            || NOTIFIED_THIS_SESSION.get()
            || !isGlobalVersionCheckEnabled()) {
            return;
        }
        IModInfo info = resolveModInfo();
        if (info == null || info.getUpdateURL().isEmpty()) {
            return;
        }
        VersionChecker.CheckResult result = VersionChecker.getResult(info);
        if (isOutdatedStatus(result)) {
            tryNotify(event.getPlayer(), result);
        } else if (result != null && result.status() == VersionChecker.Status.PENDING) {
            pendingPollCountdown = PENDING_POLL_INTERVAL_TICKS;
            pendingRemainingAttempts = PENDING_MAX_POLL_ATTEMPTS;
        }
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        if (pendingPollCountdown < 0 || pendingRemainingAttempts <= 0) {
            return;
        }
        if (NOTIFIED_THIS_SESSION.get() || !AiClientConfig.isUpdateNotificationEnabled()) {
            clearPendingPoll();
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        LocalPlayer player = mc.player;
        if (player == null || mc.level == null) {
            return;
        }
        if (pendingPollCountdown > 0) {
            pendingPollCountdown--;
            if (pendingPollCountdown > 0) {
                return;
            }
        }
        pendingRemainingAttempts--;

        IModInfo info = resolveModInfo();
        if (info == null || info.getUpdateURL().isEmpty()) {
            clearPendingPoll();
            return;
        }
        VersionChecker.CheckResult result = VersionChecker.getResult(info);
        if (isOutdatedStatus(result)) {
            clearPendingPoll();
            tryNotify(player, result);
        } else if (result != null && result.status() == VersionChecker.Status.PENDING && pendingRemainingAttempts > 0) {
            pendingPollCountdown = PENDING_POLL_INTERVAL_TICKS;
        } else {
            clearPendingPoll();
        }
    }

    @SubscribeEvent
    public static void onLoggingOut(ClientPlayerNetworkEvent.LoggingOut event) {
        // 仅清理未执行的延迟复查；绝不复位 NOTIFIED_THIS_SESSION，保证单会话只提示一次
        clearPendingPoll();
    }

    private static void clearPendingPoll() {
        pendingPollCountdown = -1;
        pendingRemainingAttempts = 0;
    }

    private static boolean isGlobalVersionCheckEnabled() {
        try {
            return FMLConfig.getBoolConfigValue(FMLConfig.ConfigValue.VERSION_CHECK);
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    @Nullable
    private static IModInfo resolveModInfo() {
        return ModList.get()
            .getModContainerById(BiocomputerMaidBridge.MOD_ID)
            .map(ModContainer::getModInfo)
            .orElse(null);
    }

    private static boolean isOutdatedStatus(@Nullable VersionChecker.CheckResult result) {
        if (result == null || result.status() == null) {
            return false;
        }
        return result.status() == VersionChecker.Status.OUTDATED
            || result.status() == VersionChecker.Status.BETA_OUTDATED;
    }

    private static void tryNotify(
        @Nullable LocalPlayer player,
        VersionChecker.CheckResult result
    ) {
        if (player == null || !isOutdatedStatus(result)) {
            return;
        }
        ComparableVersion target = result.target();
        if (target == null) {
            return;
        }
        try {
            String targetVersion = target.toString();
            if (targetVersion == null || targetVersion.isBlank()) {
                return;
            }
            String url = resolveDownloadUrl(result.url());
            boolean useChineseFallback = shouldUseChineseFallback();

            Component hoverText = useChineseFallback
                ? Component.literal(ZH_FALLBACK_HOVER)
                : Component.translatable("message.biocomputer_maid_bridge.update_hover_no_summary");

            MutableComponent link = (useChineseFallback
                ? Component.literal(ZH_FALLBACK_LINK)
                : Component.translatable("message.biocomputer_maid_bridge.update_link"))
                .withStyle(style -> style
                    .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url))
                    .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, hoverText)));

            MutableComponent message = (useChineseFallback
                ? Component.literal(ZH_FALLBACK_PREFIX + targetVersion)
                : Component.translatable("message.biocomputer_maid_bridge.update_available", targetVersion))
                .append(Component.literal(" "))
                .append(link);

            if (!NOTIFIED_THIS_SESSION.compareAndSet(false, true)) {
                return;
            }
            player.displayClientMessage(message, false);
        } catch (RuntimeException e) {
            BiocomputerMaidBridge.LOGGER.debug("Failed to display update notification silently: {}", e.getMessage());
        }
    }

    /**
     * 模组当前仅维护 zh_cn 与 en_us 两套语言文件；在繁中（zh_tw/zh_hk）、文言文（lzh）或其他 zh_ 变体下
     * Minecraft 会默认回退至 en_us，因此显式切回中文精简提示，其余语言一律走本地化键（命中 zh_cn 或 en_us）。
     */
    private static boolean shouldUseChineseFallback() {
        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.getLanguageManager() == null) {
            return false;
        }
        String selected = mc.getLanguageManager().getSelected();
        if (selected == null || selected.isBlank()) {
            return false;
        }
        String code = selected.toLowerCase(Locale.ROOT);
        return !"zh_cn".equals(code) && ("lzh".equals(code) || code.startsWith("zh_"));
    }

    private static String resolveDownloadUrl(@Nullable String rawUrl) {
        if (rawUrl == null) {
            return FALLBACK_URL;
        }
        String candidate = rawUrl.trim();
        if (candidate.isEmpty()) {
            return FALLBACK_URL;
        }
        try {
            URI uri = Util.parseAndValidateUntrustedUri(candidate);
            if (uri.getHost() == null || uri.getHost().isBlank()) {
                return FALLBACK_URL;
            }
            return candidate;
        } catch (URISyntaxException ignored) {
            return FALLBACK_URL;
        }
    }
}
