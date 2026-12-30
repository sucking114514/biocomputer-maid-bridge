package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.config.AiClientConfig;
import net.minecraft.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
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
import java.util.Map;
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
    private static final int MAX_SUMMARY_LENGTH = 120;
    private static final String FALLBACK_URL =
        "https://www.curseforge.com/minecraft/mc-mods/maid-dispatch-hub";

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
            tryNotify(event.getPlayer(), info, result);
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
            tryNotify(player, info, result);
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
        IModInfo info,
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
            String currentVersion = info.getVersion().toString();
            if (targetVersion == null || targetVersion.isBlank()) {
                return;
            }
            String summary = extractSummary(result, target, targetVersion);
            String url = resolveDownloadUrl(result.url());

            Component hoverText = summary.isEmpty()
                ? Component.translatable("message.biocomputer_maid_bridge.update_hover_no_summary")
                : Component.translatable("message.biocomputer_maid_bridge.update_hover", summary);

            Component link = Component.translatable("message.biocomputer_maid_bridge.update_link")
                .withStyle(style -> style
                    .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url))
                    .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, hoverText)));

            Component message = Component.translatable(
                    "message.biocomputer_maid_bridge.update_available",
                    targetVersion,
                    currentVersion
                )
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

    private static String extractSummary(
        VersionChecker.CheckResult result,
        ComparableVersion target,
        String targetVersion
    ) {
        Map<ComparableVersion, String> changes = result.changes();
        if (changes == null || changes.isEmpty()) {
            return "";
        }
        String matched = null;
        String fallbackLast = null;
        for (Map.Entry<ComparableVersion, String> entry : changes.entrySet()) {
            String cleaned = normalizeSummary(entry.getValue());
            if (cleaned.isEmpty()) {
                continue;
            }
            fallbackLast = cleaned;
            ComparableVersion key = entry.getKey();
            if (key != null && (targetVersion.equals(key.toString()) || key.compareTo(target) == 0)) {
                matched = cleaned;
            }
        }
        String chosen = matched != null ? matched : (fallbackLast != null ? fallbackLast : "");
        return truncateSummary(chosen);
    }

    private static String normalizeSummary(@Nullable String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return raw.replaceAll("\\s+", " ").trim();
    }

    private static String truncateSummary(String text) {
        if (text.length() <= MAX_SUMMARY_LENGTH) {
            return text;
        }
        int end = MAX_SUMMARY_LENGTH;
        if (end > 0 && Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end) + "…";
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
