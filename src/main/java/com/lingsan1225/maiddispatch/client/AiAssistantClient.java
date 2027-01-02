package com.lingsan1225.maiddispatch.client;

import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.compat.biotech.BiotechClientCompat;
import com.lingsan1225.maiddispatch.config.AiClientConfig;
import com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads;
import com.lingsan1225.maiddispatch.phone.PhoneWishData;
import com.lingsan1225.maiddispatch.util.BridgeSounds;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.network.PacketDistributor;
import org.jetbrains.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Phase 4 客户端异步 AI 助手内核（仅运行在 Dist.CLIENT）：
 * <ul>
 *   <li>使用 JDK 21 原生 {@link HttpClient} 异步调用 OpenAI Chat Completions 兼容接口，绝不阻塞游戏主线程；</li>
 *   <li>API Key 仅在客户端本地读取并放入 Authorization 请求头，绝不上传服务端、不入存档、不打日志；</li>
 *   <li>支持双轨：对「女仆休息站」做自然语言拆解并默认串行派单；对「能工智人」做积木生成 + 严格本地校验 + 自修复；</li>
 *   <li>支持「撤回并编辑」取消在途请求与移除气泡，以及「修改方案」基于上一版草案与修改建议迭代修订。</li>
 * </ul>
 */
public final class AiAssistantClient {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final ExecutorService AI_POOL = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "Progravity-AI-Worker");
        t.setDaemon(true);
        return t;
    });
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .proxy(ProxySelector.getDefault())
        .build();

    public record PlannedStationAction(
        PhoneSyncPayloads.StationCommand command,
        String ioTag,
        String itemId,
        int itemCount,
        String extraArg
    ) {}

    public record AiDraft(
        String contactKey,
        boolean isStation,
        String summary,
        String programJson,
        String presetName,
        List<PlannedStationAction> stationActions,
        int repairRoundsUsed,
        boolean readyToApply,
        boolean serialExecution,
        String originalPrompt,
        String rawPlanJson
    ) {}

    private record PendingRequest(
        long generation,
        String contactKey,
        boolean isStation,
        String userPrompt,
        String attachmentContext,
        @Nullable AiDraft revisionBase,
        String revisionSuggestion,
        String uiLanguageCode
    ) {}

    private static final int MAX_HTTP_RESPONSE_BYTES = 2 * 1024 * 1024; // 2 MiB
    private static final int MAX_AI_CONTENT_CHARS = 128 * 1024;
    private static final int MAX_REPAIR_HISTORY_CHARS = 256 * 1024;
    private static final Pattern BEARER_PATTERN = Pattern.compile("(?i)Bearer\\s+\\S+");
    private static final Pattern AUTH_HEADER_PATTERN = Pattern.compile("(?i)Authorization\\s*:\\s*\\S+");
    private static final Pattern SK_KEY_PATTERN = Pattern.compile("sk-[A-Za-z0-9_-]{6,}");
    private static final Pattern THINK_BLOCK_PATTERN = Pattern.compile("(?is)<think>.*?</think>");

    private static final Map<String, AiDraft> DRAFTS = new ConcurrentHashMap<>();
    private static final Map<String, Boolean> BACKUP_FLAGS = new ConcurrentHashMap<>();
    private static final Map<String, List<PhoneWishData.ChatMessage>> LOCAL_AI_BUBBLES = new HashMap<>();
    private static final AtomicLong REQUEST_GEN = new AtomicLong(0L);

    @Nullable
    private static volatile PendingRequest pendingContextRequest = null;
    @Nullable
    private static volatile CompletableFuture<?> activeWorkflowFuture = null;
    @Nullable
    private static volatile CompletableFuture<?> activeHttpFuture = null;
    private static volatile boolean busy = false;
    private static volatile String busyStatus = "";
    private static volatile String lastTestStatus = "";
    private static volatile boolean lastTestOk = false;

    private AiAssistantClient() {}

    private static String tr(String key, Object... args) {
        return Component.translatable(key, args).getString();
    }

    private static String resolveClientLanguageCode() {
        try {
            Minecraft mc = Minecraft.getInstance();
            if (mc != null && mc.getLanguageManager() != null) {
                String selected = mc.getLanguageManager().getSelected();
                if (selected != null && !selected.isBlank()) {
                    return selected.trim().toLowerCase(Locale.ROOT);
                }
            }
        } catch (RuntimeException ignored) {}
        return "en_us";
    }

    private static boolean isChineseLanguage(@Nullable String langCode) {
        return langCode != null && ("lzh".equals(langCode) || langCode.startsWith("zh_"));
    }

    private static String buildOutputLanguageInstruction(String langCode, String targetFields) {
        String code = (langCode == null || langCode.isBlank()) ? "en_us" : langCode;
        if ("zh_cn".equals(code)) {
            return "Output language requirement: The player's current game UI language is zh_cn. Write "
                + targetFields
                + " in natural, concise Simplified Chinese, unless the player explicitly asks for another language in their request.";
        }
        if (isChineseLanguage(code)) {
            return "Output language requirement: The player's current game UI language is " + code + ". Write "
                + targetFields
                + " in natural, concise Chinese matching the player's UI language, unless the player explicitly asks for another language in their request.";
        }
        return "Output language requirement: The player's current game UI language is " + code + ". Write "
            + targetFields
            + " in natural, concise English (matching the player's UI language), unless the player explicitly asks for another language in their request.";
    }

    public static boolean isBusy() {
        return busy;
    }

    public static String getBusyStatus() {
        return busyStatus;
    }

    public static String getLastTestStatus() {
        return lastTestStatus;
    }

    public static boolean isLastTestOk() {
        return lastTestOk;
    }

    @Nullable
    public static AiDraft getDraft(String contactKey) {
        return DRAFTS.get(contactKey);
    }

    public static void clearDraft(String contactKey) {
        DRAFTS.remove(contactKey);
    }

    /** 玩家退出世界/切服时清空全部客户端静态 AI 缓存，避免跨服串显示旧气泡与草案。 */
    public static void clearClientSessionCache() {
        cancelActiveRequest();
        DRAFTS.clear();
        BACKUP_FLAGS.clear();
        LOCAL_AI_BUBBLES.clear();
        lastTestStatus = "";
        lastTestOk = false;
    }

    public static boolean hasBackup(String contactKey) {
        return Boolean.TRUE.equals(BACKUP_FLAGS.get(contactKey));
    }

    public static List<PhoneWishData.ChatMessage> getLocalAiMessages(String contactKey) {
        List<PhoneWishData.ChatMessage> list = LOCAL_AI_BUBBLES.get(contactKey);
        return list == null ? List.of() : List.copyOf(list);
    }

    /**
     * 取消当前正在等待或思考中的 AI 请求（用于玩家撤回消息或发起新请求时避免迟到响应污染聊天）。
     */
    public static void cancelActiveRequest() {
        REQUEST_GEN.incrementAndGet();
        pendingContextRequest = null;
        CompletableFuture<?> hf = activeHttpFuture;
        activeHttpFuture = null;
        if (hf != null) {
            hf.cancel(true);
        }
        CompletableFuture<?> f = activeWorkflowFuture;
        activeWorkflowFuture = null;
        if (f != null) {
            f.cancel(true);
        }
        busy = false;
        busyStatus = "";
        refreshPhoneScreen(false);
    }

    @Nullable
    public static String recallPlayerMessage(String contactKey, int localIndex) {
        return recallPlayerMessage(contactKey, localIndex, null);
    }

    /**
     * 撤回指定索引的玩家本地 AI 消息（连同该消息之后的 AI 回复与待确认草案一并撤回），返回原文供玩家重新编辑。
     * 若传入 expectedText，在索引因 24 条历史上限裁剪偏移时自动回退按原文倒序定位，避免误撤回别条消息。
     */
    @Nullable
    public static String recallPlayerMessage(String contactKey, int localIndex, @Nullable String expectedText) {
        List<PhoneWishData.ChatMessage> list = LOCAL_AI_BUBBLES.get(contactKey);
        if (list == null || list.isEmpty()) return null;

        int resolvedIdx = localIndex;
        boolean directMatch = resolvedIdx >= 0 && resolvedIdx < list.size()
            && list.get(resolvedIdx).fromPlayer()
            && (expectedText == null || expectedText.isBlank() || expectedText.equals(list.get(resolvedIdx).text()));
        if (!directMatch && expectedText != null && !expectedText.isBlank()) {
            resolvedIdx = -1;
            for (int i = list.size() - 1; i >= 0; i--) {
                PhoneWishData.ChatMessage m = list.get(i);
                if (m.fromPlayer() && expectedText.equals(m.text())) {
                    resolvedIdx = i;
                    break;
                }
            }
        }
        if (resolvedIdx < 0 || resolvedIdx >= list.size() || !list.get(resolvedIdx).fromPlayer()) return null;

        cancelActiveRequest();
        String recalledText = list.get(resolvedIdx).text();
        // 移除该条玩家消息及其之后紧跟的本次交互气泡
        while (list.size() > resolvedIdx) {
            list.remove(list.size() - 1);
        }
        DRAFTS.remove(contactKey);
        refreshPhoneScreen(true);
        return recalledText;
    }

    private static void appendLocalMessage(String contactKey, boolean fromPlayer, String sender, String text, String attach, boolean isError) {
        Minecraft.getInstance().execute(() -> {
            long gt = Minecraft.getInstance().level != null ? Minecraft.getInstance().level.getGameTime() : 0L;
            List<PhoneWishData.ChatMessage> list = LOCAL_AI_BUBBLES.computeIfAbsent(contactKey, k -> new ArrayList<>());
            list.add(new PhoneWishData.ChatMessage(fromPlayer, sender, text, attach, gt, isError));
            while (list.size() > 24) list.remove(0);
            refreshPhoneScreen(true);
        });
    }

    /**
     * 提交一条 AI 自然语言需求：先向服务端请求实时只读上下文快照，收到后自动在后台线程调用 OpenAI 兼容接口。
     */
    public static void submitPrompt(String contactKey, boolean isStation, String userPrompt, String attachmentContext) {
        submitInternal(contactKey, isStation, userPrompt, attachmentContext, null, "");
    }

    /**
     * 基于上一版 AI 草案提交修改建议，让 AI 结合原需求与上一版方案 JSON 直接迭代修订。
     */
    public static void submitRevisionPrompt(
        String contactKey,
        boolean isStation,
        AiDraft baseDraft,
        String revisionSuggestion,
        String attachmentContext
    ) {
        String cleanRev = revisionSuggestion == null ? "" : revisionSuggestion.trim();
        if (cleanRev.isBlank() || baseDraft == null) return;
        submitInternal(contactKey, isStation, baseDraft.originalPrompt(), attachmentContext, baseDraft, cleanRev);
    }

    private static void submitInternal(
        String contactKey,
        boolean isStation,
        String userPrompt,
        String attachmentContext,
        @Nullable AiDraft revisionBase,
        String revisionSuggestion
    ) {
        if (busy) return;
        String cleanPrompt = userPrompt == null ? "" : userPrompt.trim();
        String cleanRev = revisionSuggestion == null ? "" : revisionSuggestion.trim();
        if (cleanPrompt.isBlank() && cleanRev.isBlank()) return;

        String baseUrl = AiClientConfig.getBaseUrl();
        if (baseUrl.isBlank()) {
            appendLocalMessage(
                contactKey, false,
                tr("gui.biocomputer_maid_bridge.ai.sender_assistant"),
                tr("gui.biocomputer_maid_bridge.ai.err_missing_base_url"),
                "", true
            );
            return;
        }

        long gen = REQUEST_GEN.incrementAndGet();
        busy = true;
        busyStatus = revisionBase != null
            ? tr("gui.biocomputer_maid_bridge.ai.status_revising")
            : (isStation
                ? tr("gui.biocomputer_maid_bridge.ai.status_reading_station")
                : tr("gui.biocomputer_maid_bridge.ai.status_reading_biocomputer"));
        DRAFTS.remove(contactKey);
        String uiLang = resolveClientLanguageCode();
        pendingContextRequest = new PendingRequest(
            gen, contactKey, isStation, cleanPrompt,
            attachmentContext == null ? "" : attachmentContext,
            revisionBase, cleanRev, uiLang
        );

        String bubbleText = revisionBase != null
            ? tr("gui.biocomputer_maid_bridge.ai.revision_bubble", cleanRev)
            : cleanPrompt;
        appendLocalMessage(
            contactKey, true,
            tr("gui.biocomputer_maid_bridge.ai.sender_player"),
            bubbleText, attachmentContext == null ? "" : attachmentContext, false
        );
        refreshPhoneScreen(true);

        PacketDistributor.sendToServer(new PhoneSyncPayloads.AiRequestContextPayload(contactKey));
    }

    private static boolean isStale(long generation) {
        return REQUEST_GEN.get() != generation;
    }

    /**
     * 收到服务端下发的 AI 上下文快照后，在独立后台线程执行 HTTP 请求 + 校验 + 自修复闭环。
     */
    public static void onContextSnapshot(String contactKey, boolean ok, Component errorMsg, String contextJson) {
        PendingRequest req = pendingContextRequest;
        if (req == null || !req.contactKey().equals(contactKey) || isStale(req.generation())) {
            return;
        }
        pendingContextRequest = null;

        if (!ok) {
            if (!isStale(req.generation())) {
                busy = false;
                busyStatus = "";
                Component safeErr = errorMsg == null ? Component.empty() : errorMsg;
                appendLocalMessage(
                    contactKey, false,
                    tr("gui.biocomputer_maid_bridge.ai.sender_assistant"),
                    Component.translatable("gui.biocomputer_maid_bridge.ai.err_context_failed", safeErr).getString(),
                    "", true
                );
                playFeedbackSound(true);
            }
            return;
        }

        try {
            JsonObject ctxObj = JsonParser.parseString(contextJson).getAsJsonObject();
            if (ctxObj.has("hasBackup")) {
                BACKUP_FLAGS.put(contactKey, ctxObj.get("hasBackup").getAsBoolean());
            }
        } catch (Exception ignored) {}

        busyStatus = tr(
            req.revisionBase() != null
                ? "gui.biocomputer_maid_bridge.ai.status_revising_model"
                : "gui.biocomputer_maid_bridge.ai.status_requesting_model",
            AiClientConfig.getModel()
        );
        refreshPhoneScreen(false);

        activeWorkflowFuture = CompletableFuture.runAsync(() -> runAiWorkflow(req, contextJson), AI_POOL);
    }

    public static void onApplyResult(String contactKey, boolean ok, Component message, boolean hasBackup, boolean clearDraft) {
        BACKUP_FLAGS.put(contactKey, hasBackup);
        if (ok && clearDraft) {
            DRAFTS.remove(contactKey);
        }
        String resolvedMsg = message == null ? "" : message.getString();
        appendLocalMessage(contactKey, false, tr("gui.biocomputer_maid_bridge.ai.sender_assistant"), resolvedMsg, "", !ok);
        playFeedbackSound(!ok);
        refreshPhoneScreen(true);
    }

    /**
     * 「AI设置」面板连通性测试（异步 GET /models，绝不记录或回显 API Key）。
     */
    public static void testConnection(String baseUrl, String apiKey, String model, int timeoutSeconds) {
        lastTestStatus = tr("gui.biocomputer_maid_bridge.ai.test_running");
        lastTestOk = false;
        refreshPhoneScreen(false);

        CompletableFuture.runAsync(() -> {
            try {
                String cleanBase = normalizeBaseUrl(baseUrl);
                URI uri = URI.create(cleanBase + "/models");
                HttpRequest.Builder rb = HttpRequest.newBuilder(uri)
                    .timeout(Duration.ofSeconds(Math.max(5, Math.min(30, timeoutSeconds))))
                    .GET();
                if (apiKey != null && !apiKey.isBlank()) {
                    rb.header("Authorization", "Bearer " + apiKey.trim());
                }
                HttpResponse<InputStream> resp = HTTP_CLIENT.send(rb.build(), HttpResponse.BodyHandlers.ofInputStream());
                int code = resp.statusCode();
                if (code >= 200 && code < 300) {
                    String body = readBodyWithLimit(resp, MAX_HTTP_RESPONSE_BYTES);
                    String trimmedModel = model == null ? "" : model.trim();
                    String matchNote = checkModelInResponse(body, trimmedModel);
                    if (matchNote == null) {
                        lastTestOk = true;
                        lastTestStatus = tr("gui.biocomputer_maid_bridge.ai.test_ok", code, trimmedModel);
                    } else {
                        lastTestOk = false;
                        lastTestStatus = "§e⚠ " + matchNote;
                    }
                } else {
                    closeQuietly(resp.body());
                    lastTestOk = false;
                    if (code == 401 || code == 403) {
                        lastTestStatus = tr("gui.biocomputer_maid_bridge.ai.test_auth_failed", code);
                    } else {
                        lastTestStatus = tr("gui.biocomputer_maid_bridge.ai.test_http_error", code);
                    }
                }
            } catch (Exception e) {
                lastTestOk = false;
                String msg = sanitizeApiError(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), apiKey);
                if (msg.length() > 48) msg = msg.substring(0, 47) + "…";
                lastTestStatus = tr("gui.biocomputer_maid_bridge.ai.test_connect_failed", msg);
            }
            Minecraft.getInstance().execute(() -> refreshPhoneScreen(false));
        }, AI_POOL);
    }

    /**
     * 校验 GET /models 返回体中是否包含目标模型 ID。
     * 若接口未返回标准 data[].id 列表，则返回 null（不误判非标准兼容服务）。
     */
    private static String checkModelInResponse(String body, String model) {
        if (model == null || model.isBlank() || body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonObject obj = JsonParser.parseString(body).getAsJsonObject();
            if (!obj.has("data") || !obj.get("data").isJsonArray()) {
                return null;
            }
            JsonArray arr = obj.getAsJsonArray("data");
            if (arr.isEmpty()) {
                return null;
            }
            for (int i = 0; i < arr.size(); i++) {
                if (!arr.get(i).isJsonObject()) continue;
                JsonObject item = arr.get(i).getAsJsonObject();
                if (item.has("id") && model.equals(item.get("id").getAsString().trim())) {
                    return null;
                }
            }
            return tr("gui.biocomputer_maid_bridge.ai.test_model_missing", model);
        } catch (Exception ignored) {
            return null;
        }
    }

    // ==================== 后台异步 AI 调用 + 校验 + 自修复闭环 ====================

    private static void runAiWorkflow(PendingRequest req, String contextJson) {
        try {
            if (req.isStation()) {
                runStationWorkflow(req, contextJson);
            } else {
                runBiocomputerWorkflow(req, contextJson);
            }
        } catch (Exception e) {
            if (isStale(req.generation())) return;
            String msg = sanitizeApiError(
                e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(),
                AiClientConfig.getApiKey()
            );
            busy = false;
            busyStatus = "";
            appendLocalMessage(
                req.contactKey(), false,
                tr("gui.biocomputer_maid_bridge.ai.sender_assistant"),
                tr("gui.biocomputer_maid_bridge.ai.err_call_failed", msg),
                "", true
            );
            playFeedbackSound(true);
        }
    }

    private static void runStationWorkflow(PendingRequest req, String contextJson) throws Exception {
        String langRule = buildOutputLanguageInstruction(req.uiLanguageCode(), "the \"reply\" field");
        String systemPrompt = """
            You are the Maid Rest Station smart dispatch assistant in Minecraft modpack "Progravity OS" (Maid Dispatch Hub).
            You MUST output ONLY one strictly valid JSON object (no extra explanation or markdown fences), with this schema:
            {
              "reply": "Concise, natural explanation telling the player what the Maids will do and in what order",
              "serial": true,
              "actions": [
                { "command": "StationCommand enum name", "ioTag": "", "itemId": "", "itemCount": 0, "extraArg": "" }
              ]
            }
            Critical rules:
            1. Every "command" in "actions" MUST come strictly from the context JSON's commands[].id list; never invent commands.
            2. Default to "serial": true so steps run strictly in array order (wait until each step finishes before dispatching the next, e.g. TERRAFORM_CLEAR then LIGHT_AREA). Set "serial": false ONLY when steps are completely independent and the player explicitly asks to run them simultaneously. Multi-step plans MUST NOT include RECALL_ALL or COMBAT_SUPPORT.
            3. Farmland setup & irrigation: If the player asks to dig center water holes / add water / irrigate the selection and hoe/plant a crop (e.g. potato, wheat, carrot, beetroot), output ONLY ONE FARM_SETUP action with "extraArg": "irrigate" and set "itemId" to the crop item ID (such as "minecraft:potato" / "minecraft:wheat_seeds" / "minecraft:carrot" / "minecraft:beetroot_seeds"). NEVER add extra TERRAFORM_CLEAR or TERRAFORM_FILL actions just to dig a water hole!
            4. If the player is only chatting or no command matches, set "actions" to [] and reply politely in "reply".
            5. """ + langRule + "\n";

        JsonArray messages = new JsonArray();
        messages.add(chatMsg("system", systemPrompt));
        StringBuilder userContent = new StringBuilder();
        userContent.append("[Rest Station Context]\n").append(contextJson);
        if (!req.attachmentContext().isBlank()) {
            userContent.append("\n[Current Phone Attachment]\n").append(req.attachmentContext());
        }
        if (req.revisionBase() != null) {
            userContent.append("\n[Original Player Request]\n").append(req.revisionBase().originalPrompt());
            userContent.append("\n[Previous Generated Plan JSON]\n").append(req.revisionBase().rawPlanJson());
            userContent.append("\n[Player Revision Request]\n").append(req.revisionSuggestion());
            userContent.append("\nRevise the plan above strictly according to the revision request and return ONLY a new complete valid JSON object. ")
                .append(langRule);
        } else {
            userContent.append("\n[Player Request]\n").append(req.userPrompt());
        }
        messages.add(chatMsg("user", userContent.toString()));

        int maxRepairs = AiClientConfig.getMaxRepairRounds();
        for (int round = 0; round <= maxRepairs; round++) {
            if (isStale(req.generation())) return;
            if (round > 0) {
                busyStatus = tr("gui.biocomputer_maid_bridge.ai.status_repair_station", round, maxRepairs);
                Minecraft.getInstance().execute(() -> refreshPhoneScreen(false));
            }
            String content = callChatCompletions(messages);
            if (isStale(req.generation())) return;

            String cleaned = stripCodeFence(content);
            String validationErr = null;
            String replyText = "";
            boolean serial = true;
            List<PlannedStationAction> planned = new ArrayList<>();

            try {
                JsonObject obj = JsonParser.parseString(cleaned).getAsJsonObject();
                replyText = obj.has("reply")
                    ? obj.get("reply").getAsString()
                    : tr("gui.biocomputer_maid_bridge.ai.default_station_reply");
                if (obj.has("serial") && obj.get("serial").isJsonPrimitive()) {
                    serial = obj.get("serial").getAsBoolean();
                }
                if (obj.has("actions") && obj.get("actions").isJsonArray()) {
                    for (JsonElement el : obj.getAsJsonArray("actions")) {
                        if (!el.isJsonObject()) continue;
                        JsonObject aObj = el.getAsJsonObject();
                        String cmdStr = aObj.has("command") ? aObj.get("command").getAsString().trim() : "";
                        PhoneSyncPayloads.StationCommand cmd = parseStationCommand(cmdStr);
                        if (cmd == null) {
                            validationErr = tr("gui.biocomputer_maid_bridge.ai.err_unknown_station_cmd", cmdStr);
                            break;
                        }
                        String ioTag = PhoneSyncPayloads.truncateForPacket(
                            aObj.has("ioTag") ? aObj.get("ioTag").getAsString().trim() : "", 24
                        );
                        String itemId = PhoneSyncPayloads.truncateForPacket(
                            aObj.has("itemId") ? aObj.get("itemId").getAsString().trim() : "", 128
                        );
                        int itemCount = aObj.has("itemCount") ? aObj.get("itemCount").getAsInt() : 0;
                        String extraArg = PhoneSyncPayloads.truncateForPacket(
                            aObj.has("extraArg") ? aObj.get("extraArg").getAsString().trim() : "", 64
                        );
                        planned.add(new PlannedStationAction(cmd, ioTag, itemId, Math.max(0, Math.min(1024, itemCount)), extraArg));
                    }
                }
            } catch (Exception e) {
                validationErr = tr("gui.biocomputer_maid_bridge.ai.err_invalid_json", e.getMessage());
            }

            if (validationErr == null) {
                if (isStale(req.generation())) return;
                String basePrompt = req.revisionBase() != null
                    ? (req.revisionBase().originalPrompt() + " (Revision: " + req.revisionSuggestion() + ")")
                    : req.userPrompt();
                AiDraft draft = new AiDraft(
                    req.contactKey(), true, replyText, "", "", planned, round, !planned.isEmpty(),
                    serial, basePrompt, cleaned
                );
                if (!planned.isEmpty()) {
                    DRAFTS.put(req.contactKey(), draft);
                }
                busy = false;
                busyStatus = "";
                String actionTags = planned.isEmpty() ? "" : tr(
                    (planned.size() > 1 && serial)
                        ? "gui.biocomputer_maid_bridge.ai.pending_serial_orders"
                        : "gui.biocomputer_maid_bridge.ai.pending_orders",
                    summarizeStationActions(planned)
                );
                appendLocalMessage(
                    req.contactKey(), false,
                    tr("gui.biocomputer_maid_bridge.ai.sender_dispatch"),
                    replyText, actionTags, false
                );
                playFeedbackSound(false);
                return;
            }

            if (round < maxRepairs) {
                messages.add(chatMsg("assistant", content));
                messages.add(chatMsg("user",
                    "Validation failed: " + validationErr
                        + ". Fix the error immediately and return ONLY a valid JSON object. " + langRule));
            } else {
                if (isStale(req.generation())) return;
                busy = false;
                busyStatus = "";
                appendLocalMessage(
                    req.contactKey(), false,
                    tr("gui.biocomputer_maid_bridge.ai.sender_dispatch"),
                    tr("gui.biocomputer_maid_bridge.ai.err_repair_exhausted", maxRepairs, validationErr),
                    "", true
                );
                playFeedbackSound(true);
                return;
            }
        }
    }

    private static void runBiocomputerWorkflow(PendingRequest req, String contextJson) throws Exception {
        if (!ModCompat.isBiotechLoaded()) {
            if (isStale(req.generation())) return;
            busy = false;
            busyStatus = "";
            appendLocalMessage(
                req.contactKey(), false,
                tr("gui.biocomputer_maid_bridge.ai.sender_assistant"),
                tr("gui.biocomputer_maid_bridge.ai.err_biotech_not_installed"),
                "", true
            );
            playFeedbackSound(true);
            return;
        }
        JsonObject ctxObj = JsonParser.parseString(contextJson).getAsJsonObject();
        int blockLimit = ctxObj.has("blockLimit") ? ctxObj.get("blockLimit").getAsInt() : 64;
        Set<String> allowedOps = extractAllowedOps(ctxObj);

        String langRule = buildOutputLanguageInstruction(req.uiLanguageCode(), "the \"summary\" and \"presetName\" fields");
        String systemPrompt = """
            You are a block-programming expert for Minecraft mods "Create: Biotech" and "Maid Dispatch Hub".
            You MUST output ONLY one strictly valid JSON object (no extra explanation or markdown fences), with this schema:
            {
              "summary": "Concise explanation of this block program's logic and how to use it",
              "presetName": "Short preset name (concise, <= 16 Chinese chars or <= 32 ASCII chars)",
              "program": {
                "format": "create_biotech.scratch",
                "version": 7,
                "commands": [
                  {
                    "op": "create_biotech:flow/startup",
                    "shape": "command",
                    "declaration": true,
                    "x": 20,
                    "y": 16,
                    "bodies": [
                      [
                        {
                          "op": "create_biotech:flow/forever",
                          "mode": "ticks",
                          "shape": "command",
                          "inputs": [{ "type": "number", "value": "20" }],
                          "bodies": [
                            [
                              {
                                "op": "create_biotech:flow/if",
                                "shape": "command",
                                "inputs": [
                                  {
                                    "op": "biocomputer_maid_bridge:maid_dispatch/wish_received",
                                    "shape": "boolean",
                                    "inputs": [{ "type": "text", "value": "example_wish" }]
                                  }
                                ],
                                "bodies": [
                                  [
                                    {
                                      "op": "biocomputer_maid_bridge:maid_dispatch/reply_phone",
                                      "shape": "command",
                                      "inputs": [{ "type": "text", "value": "Received!" }]
                                    }
                                  ]
                                ]
                              }
                            ]
                          ]
                        }
                      ]
                    ]
                  }
                ]
              }
            }
            Strict syntax rules (violations cause validation errors):
            1. Every block "op" in program.commands MUST come strictly from the context "allowedBlocks" list.
            2. Literal inputs MUST ONLY use {"type":"text","value":"..."}, {"type":"number","value":"20"}, or {"type":"boolean","value":"true"}.
            3. Nested sensor/condition/expression blocks MUST ONLY use {"op":"...","shape":"boolean" or "reporter","mode":"optional","inputs":[...]}; NEVER add "type" or "value" fields to a nested block object (the parser will drop "op"!).
            4. The condition slot of create_biotech:flow/if MUST be a real boolean block (such as wish_received or create_biotech:operators/equals); NEVER put a constant {"type":"boolean","value":"true"} that causes an unconditional spam loop!
            5. Every block's "inputs" array length MUST match its definition in allowedBlocks (no empty slots); total block count MUST NOT exceed blockLimit; prefer real station names from the context "stations" list.
            6. """ + langRule + "\n";

        JsonArray messages = new JsonArray();
        messages.add(chatMsg("system", systemPrompt));
        StringBuilder userContent = new StringBuilder();
        userContent.append("[Biocomputer Context]\n").append(contextJson);
        if (!req.attachmentContext().isBlank()) {
            userContent.append("\n[Current Phone Attachment]\n").append(req.attachmentContext());
        }
        if (req.revisionBase() != null) {
            userContent.append("\n[Original Programming Request]\n").append(req.revisionBase().originalPrompt());
            userContent.append("\n[Previous Program JSON]\n").append(req.revisionBase().rawPlanJson());
            userContent.append("\n[Player Revision Request]\n").append(req.revisionSuggestion());
            userContent.append("\nRevise the block program above strictly according to the revision request and return ONLY a new complete valid JSON object. ")
                .append(langRule);
        } else {
            userContent.append("\n[Player Programming Request]\n").append(req.userPrompt());
        }
        messages.add(chatMsg("user", userContent.toString()));

        int maxRepairs = AiClientConfig.getMaxRepairRounds();
        for (int round = 0; round <= maxRepairs; round++) {
            if (isStale(req.generation())) return;
            if (round > 0) {
                busyStatus = tr("gui.biocomputer_maid_bridge.ai.status_repair_biocomputer", round, maxRepairs);
                Minecraft.getInstance().execute(() -> refreshPhoneScreen(false));
            }
            String content = callChatCompletions(messages);
            if (isStale(req.generation())) return;

            String cleaned = stripCodeFence(content);

            String summary = "";
            String presetName = tr("gui.biocomputer_maid_bridge.ai.default_preset_name");
            String programJson = "";
            String validationErr = null;

            try {
                JsonObject obj = JsonParser.parseString(cleaned).getAsJsonObject();
                summary = obj.has("summary")
                    ? obj.get("summary").getAsString()
                    : tr("gui.biocomputer_maid_bridge.ai.default_biocomputer_summary");
                if (obj.has("presetName") && !obj.get("presetName").getAsString().isBlank()) {
                    presetName = PhoneSyncPayloads.truncateForPacket(obj.get("presetName").getAsString().trim(), 48);
                }
                if (obj.has("program") && obj.get("program").isJsonObject()) {
                    programJson = GSON.toJson(obj.getAsJsonObject("program"));
                } else if (obj.has("format") && obj.has("commands")) {
                    programJson = GSON.toJson(obj);
                } else {
                    validationErr = tr("gui.biocomputer_maid_bridge.ai.err_missing_program_field");
                }
            } catch (Exception e) {
                validationErr = tr("gui.biocomputer_maid_bridge.ai.err_unparseable_json", e.getMessage());
            }

            if (validationErr == null) {
                validationErr = validateBiocomputerProgramClient(programJson, ctxObj, blockLimit, allowedOps);
            }

            if (validationErr == null) {
                if (isStale(req.generation())) return;
                String basePrompt = req.revisionBase() != null
                    ? (req.revisionBase().originalPrompt() + " (Revision: " + req.revisionSuggestion() + ")")
                    : req.userPrompt();
                AiDraft draft = new AiDraft(
                    req.contactKey(), false, summary, programJson, presetName, List.of(), round, true,
                    true, basePrompt, cleaned
                );
                DRAFTS.put(req.contactKey(), draft);
                busy = false;
                busyStatus = "";
                String badge = round > 0
                    ? tr("gui.biocomputer_maid_bridge.ai.badge_repaired", round)
                    : tr("gui.biocomputer_maid_bridge.ai.badge_ready");
                appendLocalMessage(
                    req.contactKey(), false,
                    tr("gui.biocomputer_maid_bridge.ai.sender_coder"),
                    summary, badge, false
                );
                playFeedbackSound(false);
                return;
            }

            if (round < maxRepairs) {
                messages.add(chatMsg("assistant", content));
                messages.add(chatMsg("user",
                    "Program validation failed with exact error: " + validationErr
                        + "\nFix the error strictly and return ONLY the corrected complete JSON object (no extra explanation). "
                        + langRule));
            } else {
                if (isStale(req.generation())) return;
                busy = false;
                busyStatus = "";
                appendLocalMessage(
                    req.contactKey(), false,
                    tr("gui.biocomputer_maid_bridge.ai.sender_coder"),
                    tr("gui.biocomputer_maid_bridge.ai.err_repair_exhausted", maxRepairs, validationErr),
                    "", true
                );
                playFeedbackSound(true);
                return;
            }
        }
    }

    @Nullable
    private static String validateBiocomputerProgramClient(
        String programJson,
        JsonObject ctxObj,
        int blockLimit,
        Set<String> allowedOps
    ) {
        if (programJson == null || programJson.isBlank()) {
            return tr("gui.biocomputer_maid_bridge.ai.err_program_empty");
        }
        JsonElement rawRoot;
        try {
            rawRoot = JsonParser.parseString(programJson);
        } catch (Exception e) {
            return tr("gui.biocomputer_maid_bridge.ai.err_program_invalid_json", e.getMessage());
        }
        String semanticErr = checkRawProgramSemantics(rawRoot);
        if (semanticErr != null) {
            return semanticErr;
        }
        int rawOpCount = countOpNodes(rawRoot);
        return BiotechClientCompat.validateProgramClient(programJson, ctxObj, blockLimit, allowedOps, rawOpCount);
    }

    @Nullable
    private static String checkRawProgramSemantics(JsonElement el) {
        if (el == null || el.isJsonNull()) return null;
        if (el.isJsonArray()) {
            for (JsonElement child : el.getAsJsonArray()) {
                String err = checkRawProgramSemantics(child);
                if (err != null) return err;
            }
            return null;
        }
        if (!el.isJsonObject()) return null;
        JsonObject obj = el.getAsJsonObject();

        if (obj.has("op") && obj.has("type")) {
            return tr("gui.biocomputer_maid_bridge.ai.err_op_and_type", obj.get("op").getAsString());
        }

        if (obj.has("op") && obj.get("op").isJsonPrimitive()) {
            String op = obj.get("op").getAsString();
            if ("create_biotech:flow/if".equals(op) || "create_biotech:flow/if_else".equals(op)
                || "create_biotech:flow/while".equals(op)) {
                if (obj.has("inputs") && obj.get("inputs").isJsonArray() && !obj.getAsJsonArray("inputs").isEmpty()) {
                    JsonElement cond = obj.getAsJsonArray("inputs").get(0);
                    if (cond.isJsonObject() && cond.getAsJsonObject().has("type") && !cond.getAsJsonObject().has("op")) {
                        return tr("gui.biocomputer_maid_bridge.ai.err_const_bool_cond", op);
                    }
                }
            }
        }

        for (var entry : obj.entrySet()) {
            String err = checkRawProgramSemantics(entry.getValue());
            if (err != null) return err;
        }
        return null;
    }

    private static int countOpNodes(JsonElement el) {
        if (el == null || el.isJsonNull()) return 0;
        int count = 0;
        if (el.isJsonArray()) {
            for (JsonElement child : el.getAsJsonArray()) {
                count += countOpNodes(child);
            }
        } else if (el.isJsonObject()) {
            JsonObject obj = el.getAsJsonObject();
            if (obj.has("op") && obj.get("op").isJsonPrimitive()) {
                count++;
            }
            for (var entry : obj.entrySet()) {
                count += countOpNodes(entry.getValue());
            }
        }
        return count;
    }

    private static String callChatCompletions(JsonArray messages) throws Exception {
        String baseUrl = normalizeBaseUrl(AiClientConfig.getBaseUrl());
        String endpoint = baseUrl.endsWith("/chat/completions") ? baseUrl : (baseUrl + "/chat/completions");
        String apiKey = AiClientConfig.getApiKey();
        String model = AiClientConfig.getModel();
        int timeout = AiClientConfig.getTimeoutSeconds();

        JsonObject body = new JsonObject();
        body.addProperty("model", model);
        body.addProperty("temperature", 0.2);
        body.add("messages", messages);

        String requestPayload = GSON.toJson(body);
        if (requestPayload.getBytes(StandardCharsets.UTF_8).length > MAX_REPAIR_HISTORY_CHARS) {
            throw new IllegalStateException(tr("gui.biocomputer_maid_bridge.ai.err_payload_too_large"));
        }

        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(endpoint))
            .timeout(Duration.ofSeconds(timeout))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(requestPayload, StandardCharsets.UTF_8));
        if (!apiKey.isBlank()) {
            rb.header("Authorization", "Bearer " + apiKey);
        }

        CompletableFuture<HttpResponse<InputStream>> httpFuture = HTTP_CLIENT.sendAsync(
            rb.build(),
            HttpResponse.BodyHandlers.ofInputStream()
        );
        activeHttpFuture = httpFuture;
        HttpResponse<InputStream> resp;
        try {
            resp = httpFuture.get(timeout + 5L, TimeUnit.SECONDS);
        } catch (CancellationException | InterruptedException e) {
            httpFuture.cancel(true);
            throw new IllegalStateException(tr("gui.biocomputer_maid_bridge.ai.err_cancelled"));
        } catch (TimeoutException e) {
            httpFuture.cancel(true);
            throw new IllegalStateException(tr("gui.biocomputer_maid_bridge.ai.err_timeout", timeout));
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IllegalStateException(cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage());
        } finally {
            if (activeHttpFuture == httpFuture) {
                activeHttpFuture = null;
            }
        }
        int status = resp.statusCode();
        if (status == 401 || status == 403) {
            closeQuietly(resp.body());
            throw new IllegalStateException(tr("gui.biocomputer_maid_bridge.ai.err_http_auth", status));
        }
        String raw = readBodyWithLimit(resp, MAX_HTTP_RESPONSE_BYTES);
        if (status < 200 || status >= 300) {
            String sanitized = sanitizeApiError(raw, apiKey);
            String snippet = sanitized.length() > 100 ? sanitized.substring(0, 100) + "…" : sanitized;
            throw new IllegalStateException("HTTP " + status + (snippet.isBlank() ? "" : (": " + snippet)));
        }

        JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
        JsonArray choices = root.getAsJsonArray("choices");
        if (choices == null || choices.isEmpty()) {
            throw new IllegalStateException(tr("gui.biocomputer_maid_bridge.ai.err_no_choices"));
        }
        JsonObject msgObj = choices.get(0).getAsJsonObject().getAsJsonObject("message");
        if (msgObj == null || !msgObj.has("content")) {
            throw new IllegalStateException(tr("gui.biocomputer_maid_bridge.ai.err_no_content"));
        }
        String content = msgObj.get("content").getAsString();
        if (content.length() > MAX_AI_CONTENT_CHARS) {
            throw new IllegalStateException(tr("gui.biocomputer_maid_bridge.ai.err_reply_too_large", MAX_AI_CONTENT_CHARS / 1024));
        }
        return content;
    }

    /**
     * 对所有准备展示到游戏 UI 的报错文本进行敏感凭据脱敏：
     * 抹除当前配置的完整 API Key、Bearer Token、Authorization 头及 sk-... 形态密钥。
     */
    static String sanitizeApiError(@Nullable String raw, @Nullable String explicitKey) {
        if (raw == null || raw.isBlank()) return "";
        String cleaned = raw.replace('\r', ' ').replace('\n', ' ').trim();
        String configuredKey = AiClientConfig.getApiKey();
        if (explicitKey != null && !explicitKey.isBlank()) {
            cleaned = cleaned.replace(explicitKey.trim(), "[REDACTED]");
        }
        if (configuredKey != null && !configuredKey.isBlank()) {
            cleaned = cleaned.replace(configuredKey.trim(), "[REDACTED]");
        }
        cleaned = BEARER_PATTERN.matcher(cleaned).replaceAll("Bearer [REDACTED]");
        cleaned = AUTH_HEADER_PATTERN.matcher(cleaned).replaceAll("Authorization: [REDACTED]");
        cleaned = SK_KEY_PATTERN.matcher(cleaned).replaceAll("[REDACTED_KEY]");
        if (cleaned.length() > 200) {
            cleaned = cleaned.substring(0, 200) + "…";
        }
        return cleaned;
    }

    private static String readBodyWithLimit(HttpResponse<InputStream> resp, int maxBytes) throws IOException {
        long contentLength = resp.headers().firstValueAsLong("Content-Length").orElse(-1L);
        if (contentLength > maxBytes) {
            closeQuietly(resp.body());
            throw new IOException(tr("gui.biocomputer_maid_bridge.ai.err_response_too_large", maxBytes / (1024 * 1024)));
        }
        try (InputStream in = resp.body()) {
            if (in == null) return "";
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(8192, Math.max(256, maxBytes)));
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException(tr("gui.biocomputer_maid_bridge.ai.err_response_too_large", maxBytes / (1024 * 1024)));
                }
                out.write(buf, 0, n);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    private static void closeQuietly(@Nullable InputStream in) {
        if (in == null) return;
        try {
            in.close();
        } catch (IOException ignored) {}
    }

    private static JsonObject chatMsg(String role, String content) {
        JsonObject o = new JsonObject();
        o.addProperty("role", role);
        o.addProperty("content", content);
        return o;
    }

    private static String normalizeBaseUrl(String raw) {
        String s = raw == null ? "" : raw.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static String stripCodeFence(String raw) {
        String s = raw == null ? "" : raw.trim();
        s = THINK_BLOCK_PATTERN.matcher(s).replaceAll("").trim();
        if (s.startsWith("```")) {
            int firstNl = s.indexOf('\n');
            if (firstNl > 0) s = s.substring(firstNl + 1);
            if (s.endsWith("```")) s = s.substring(0, s.length() - 3);
            s = s.trim();
        }
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return s.substring(start, end + 1);
        }
        return s;
    }

    @Nullable
    private static PhoneSyncPayloads.StationCommand parseStationCommand(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        for (PhoneSyncPayloads.StationCommand c : PhoneSyncPayloads.StationCommand.values()) {
            if (c.name().equals(upper)) return c;
        }
        return null;
    }

    private static String summarizeStationActions(List<PlannedStationAction> actions) {
        List<String> parts = new ArrayList<>();
        for (PlannedStationAction a : actions) {
            String key = "gui.biocomputer_maid_bridge.station_cmd." + a.command().name().toLowerCase(Locale.ROOT);
            String name = I18n.exists(key) ? tr(key) : a.command().displayName();
            if (a.command() == PhoneSyncPayloads.StationCommand.FARM_SETUP
                && a.extraArg() != null && a.extraArg().toLowerCase(Locale.ROOT).contains("irrigate")) {
                name += tr("gui.biocomputer_maid_bridge.ai.action_irrigate_suffix");
            }
            parts.add(name);
        }
        return String.join(" → ", parts);
    }

    private static Set<String> extractAllowedOps(JsonObject ctxObj) {
        Set<String> set = new HashSet<>();
        if (ctxObj.has("allowedBlocks") && ctxObj.get("allowedBlocks").isJsonArray()) {
            for (JsonElement el : ctxObj.getAsJsonArray("allowedBlocks")) {
                if (el.isJsonObject() && el.getAsJsonObject().has("op")) {
                    set.add(el.getAsJsonObject().get("op").getAsString());
                }
            }
        }
        return set;
    }

    private static void playFeedbackSound(boolean isError) {
        Minecraft.getInstance().execute(() -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null) {
                BridgeSounds.playClientNotify(mc.player, isError);
            }
        });
    }

    private static void refreshPhoneScreen(boolean scrollBottom) {
        Runnable task = () -> {
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen instanceof ProgravityPhoneScreen screen) {
                screen.onAiStateChanged(scrollBottom);
            }
        };
        Minecraft mc = Minecraft.getInstance();
        if (mc.isSameThread()) {
            task.run();
        } else {
            mc.execute(task);
        }
    }
}
