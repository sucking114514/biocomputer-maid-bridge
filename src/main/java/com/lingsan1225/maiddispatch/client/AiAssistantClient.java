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
        String revisionSuggestion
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
            appendLocalMessage(contactKey, false, "【AI 助手】", "请先点击右上角「AI设置」填写接口 Base URL 和模型名称！", "", true);
            return;
        }

        long gen = REQUEST_GEN.incrementAndGet();
        busy = true;
        busyStatus = revisionBase != null
            ? "正在按你的建议修订上一版方案…"
            : (isStation ? "正在读取休息站实时状态…" : "正在读取能工智人积木目录与算力…");
        DRAFTS.remove(contactKey);
        pendingContextRequest = new PendingRequest(
            gen, contactKey, isStation, cleanPrompt,
            attachmentContext == null ? "" : attachmentContext,
            revisionBase, cleanRev
        );

        String bubbleText = revisionBase != null ? ("【修改建议】" + cleanRev) : cleanPrompt;
        appendLocalMessage(contactKey, true, "我 (AI)", bubbleText, attachmentContext == null ? "" : attachmentContext, false);
        refreshPhoneScreen(true);

        PacketDistributor.sendToServer(new PhoneSyncPayloads.AiRequestContextPayload(contactKey));
    }

    private static boolean isStale(long generation) {
        return REQUEST_GEN.get() != generation;
    }

    /**
     * 收到服务端下发的 AI 上下文快照后，在独立后台线程执行 HTTP 请求 + 校验 + 自修复闭环。
     */
    public static void onContextSnapshot(String contactKey, boolean ok, String errorMsg, String contextJson) {
        PendingRequest req = pendingContextRequest;
        if (req == null || !req.contactKey().equals(contactKey) || isStale(req.generation())) {
            return;
        }
        pendingContextRequest = null;

        if (!ok) {
            if (!isStale(req.generation())) {
                busy = false;
                busyStatus = "";
                appendLocalMessage(contactKey, false, "【AI 助手】", "获取上下文失败：" + errorMsg, "", true);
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

        busyStatus = (req.revisionBase() != null ? "正在修订方案（" : "正在请求 AI 模型（")
            + AiClientConfig.getModel() + "）…";
        refreshPhoneScreen(false);

        activeWorkflowFuture = CompletableFuture.runAsync(() -> runAiWorkflow(req, contextJson), AI_POOL);
    }

    public static void onApplyResult(String contactKey, boolean ok, String message, boolean hasBackup, boolean clearDraft) {
        BACKUP_FLAGS.put(contactKey, hasBackup);
        if (ok && clearDraft) {
            DRAFTS.remove(contactKey);
        }
        appendLocalMessage(contactKey, false, "【AI 助手】", message, "", !ok);
        playFeedbackSound(!ok);
        refreshPhoneScreen(true);
    }

    /**
     * 「AI设置」面板连通性测试（异步 GET /models，绝不记录或回显 API Key）。
     */
    public static void testConnection(String baseUrl, String apiKey, String model, int timeoutSeconds) {
        lastTestStatus = "正在测试连通性…";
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
                        lastTestStatus = "§a✓ 连通成功（HTTP " + code + " · 模型 " + trimmedModel + "）";
                    } else {
                        lastTestOk = false;
                        lastTestStatus = "§e⚠ " + matchNote;
                    }
                } else {
                    closeQuietly(resp.body());
                    lastTestOk = false;
                    if (code == 401 || code == 403) {
                        lastTestStatus = "§c✖ 认证失败（HTTP " + code + "），请检查 API Key / 权限";
                    } else {
                        lastTestStatus = "§c✖ 接口返回 HTTP " + code + "，请检查地址与模型";
                    }
                }
            } catch (Exception e) {
                lastTestOk = false;
                String msg = sanitizeApiError(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(), apiKey);
                if (msg.length() > 48) msg = msg.substring(0, 47) + "…";
                lastTestStatus = "§c✖ 连接失败：" + msg;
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
            return "接口可达，但模型列表未找到 " + model;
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
            appendLocalMessage(req.contactKey(), false, "【AI 助手】", "AI 调用失败：" + msg, "", true);
            playFeedbackSound(true);
        }
    }

    private static void runStationWorkflow(PendingRequest req, String contextJson) throws Exception {
        String systemPrompt = """
            你是 Minecraft 整合包《Progravity OS》的女仆休息站智能调度助手。
            你必须只输出一个严格合法的 JSON 对象（不要输出多余解释或 markdown），格式如下：
            {
              "reply": "简洁自然的中文说明，告诉玩家你将派女仆按什么顺序做什么",
              "serial": true,
              "actions": [
                { "command": "StationCommand枚举名", "ioTag": "", "itemId": "", "itemCount": 0, "extraArg": "" }
              ]
            }
            重要规则：
            1. actions 中的 command 必须严格来自上下文 JSON 的 commands[].id 列表，禁止虚构；
            2. 默认 "serial": true，所有步骤将严格按数组顺序串行执行（前一步彻底完成后再派下一步，例如先 TERRAFORM_CLEAR 再 LIGHT_AREA）；仅当步骤完全互不干扰且玩家明确要求同时执行时才可设为 false；多步方案禁止混入 RECALL_ALL 或 COMBAT_SUPPORT；
            3. 特别注意农田开荒场景：若玩家要求“在选区中间挖洞倒水/加水源/灌溉，再锄地种某种作物（如土豆、小麦、胡萝卜、甜菜）”，只需输出 1 条 FARM_SETUP 指令，设置 "extraArg": "irrigate"，并在 "itemId" 填写作物物品ID（如 "minecraft:potato" / "minecraft:wheat_seeds" / "minecraft:carrot" / "minecraft:beetroot_seeds"）；严禁为了挖水坑而额外添加 TERRAFORM_CLEAR 或 TERRAFORM_FILL！
            4. 如果玩家只是闲聊或无法对应任何指令，actions 可为空数组 []，在 reply 中友好说明。
            """;

        JsonArray messages = new JsonArray();
        messages.add(chatMsg("system", systemPrompt));
        StringBuilder userContent = new StringBuilder();
        userContent.append("【休息站上下文】\n").append(contextJson);
        if (!req.attachmentContext().isBlank()) {
            userContent.append("\n【当前手机附件】").append(req.attachmentContext());
        }
        if (req.revisionBase() != null) {
            userContent.append("\n【玩家原始需求】").append(req.revisionBase().originalPrompt());
            userContent.append("\n【上一版已生成方案 JSON】\n").append(req.revisionBase().rawPlanJson());
            userContent.append("\n【玩家本次修改建议】").append(req.revisionSuggestion());
            userContent.append("\n请严格依据修改建议修订上述方案，并输出新的完整合法 JSON 对象。");
        } else {
            userContent.append("\n【玩家需求】").append(req.userPrompt());
        }
        messages.add(chatMsg("user", userContent.toString()));

        int maxRepairs = AiClientConfig.getMaxRepairRounds();
        for (int round = 0; round <= maxRepairs; round++) {
            if (isStale(req.generation())) return;
            if (round > 0) {
                busyStatus = "正在自动修正指令（第 " + round + "/" + maxRepairs + " 轮）…";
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
                replyText = obj.has("reply") ? obj.get("reply").getAsString() : "已生成休息站调度方案";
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
                            validationErr = "未知的休息站指令 command='" + cmdStr + "'，请严格使用上下文 commands[].id 列表中的枚举名";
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
                validationErr = "返回不是合法 JSON 对象：" + e.getMessage();
            }

            if (validationErr == null) {
                if (isStale(req.generation())) return;
                String basePrompt = req.revisionBase() != null
                    ? (req.revisionBase().originalPrompt() + "（修订：" + req.revisionSuggestion() + "）")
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
                String modePrefix = (planned.size() > 1 && serial) ? "待确认串行指令：" : "待确认指令：";
                String actionTags = planned.isEmpty() ? "" : (modePrefix + summarizeStationActions(planned));
                appendLocalMessage(req.contactKey(), false, "【AI 调度】", replyText, actionTags, false);
                playFeedbackSound(false);
                return;
            }

            if (round < maxRepairs) {
                messages.add(chatMsg("assistant", content));
                messages.add(chatMsg("user", "校验失败：" + validationErr + "。请立即修正并只返回合法 JSON 对象。"));
            } else {
                if (isStale(req.generation())) return;
                busy = false;
                busyStatus = "";
                appendLocalMessage(req.contactKey(), false, "【AI 调度】", "经过 " + maxRepairs + " 轮自修复仍未通过校验：" + validationErr, "", true);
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
            appendLocalMessage(req.contactKey(), false, "【AI 助手】", "当前未安装 Create: Biotech（能工智人）模组。", "", true);
            playFeedbackSound(true);
            return;
        }
        JsonObject ctxObj = JsonParser.parseString(contextJson).getAsJsonObject();
        int blockLimit = ctxObj.has("blockLimit") ? ctxObj.get("blockLimit").getAsInt() : 64;
        Set<String> allowedOps = extractAllowedOps(ctxObj);

        String systemPrompt = """
            你是 Minecraft 模组《Create: Biotech（能工智人）》+《Maid Dispatch Hub》的积木编程专家。
            你必须只输出一个严格合法的 JSON 对象（禁止输出多余解释文字或 markdown），结构如下：
            {
              "summary": "用简洁中文解释这段积木程序的逻辑与使用方法",
              "presetName": "简短中文预设名（不超过16字）",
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
                                    "inputs": [{ "type": "text", "value": "示例愿望" }]
                                  }
                                ],
                                "bodies": [
                                  [
                                    {
                                      "op": "biocomputer_maid_bridge:maid_dispatch/reply_phone",
                                      "shape": "command",
                                      "inputs": [{ "type": "text", "value": "收到！" }]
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
            硬性语法规则（违反必报错）：
            1. program.commands 中每一个积木的 op 必须严格来自上下文 allowedBlocks 列表；
            2. 字面量输入 ONLY 使用 {"type":"text","value":"..."} 或 {"type":"number","value":"20"} 或 {"type":"boolean","value":"true"}；
            3. 嵌套传感/条件/表达式积木 ONLY 使用 {"op":"...","shape":"boolean"或"reporter","mode":"可选","inputs":[...]}，绝对禁止在嵌套积木对象上添加 "type" 或 "value" 字段（否则解析器会丢弃 op！）；
            4. create_biotech:flow/if 的条件槽位必须是真实的 boolean 积木（如 wish_received、create_biotech:operators/equals 等），严禁填常量 {"type":"boolean","value":"true"} 造成无条件死循环刷屏！
            5. 所有积木的 inputs 数组长度必须与 allowedBlocks 定义一致，严禁留空槽；总积木数不得超过 blockLimit；休息站名优先使用上下文 stations 中的真实名称。
            """;

        JsonArray messages = new JsonArray();
        messages.add(chatMsg("system", systemPrompt));
        StringBuilder userContent = new StringBuilder();
        userContent.append("【能工智人上下文】\n").append(contextJson);
        if (!req.attachmentContext().isBlank()) {
            userContent.append("\n【当前手机附件】").append(req.attachmentContext());
        }
        if (req.revisionBase() != null) {
            userContent.append("\n【玩家原始编程需求】").append(req.revisionBase().originalPrompt());
            userContent.append("\n【上一版已生成程序 JSON】\n").append(req.revisionBase().rawPlanJson());
            userContent.append("\n【玩家本次修改建议】").append(req.revisionSuggestion());
            userContent.append("\n请严格依据修改建议修订上述积木程序，并输出新的完整合法 JSON 对象。");
        } else {
            userContent.append("\n【玩家编程需求】").append(req.userPrompt());
        }
        messages.add(chatMsg("user", userContent.toString()));

        int maxRepairs = AiClientConfig.getMaxRepairRounds();
        for (int round = 0; round <= maxRepairs; round++) {
            if (isStale(req.generation())) return;
            if (round > 0) {
                busyStatus = "积木校验未通过，AI 自动修复第 " + round + "/" + maxRepairs + " 轮…";
                Minecraft.getInstance().execute(() -> refreshPhoneScreen(false));
            }
            String content = callChatCompletions(messages);
            if (isStale(req.generation())) return;

            String cleaned = stripCodeFence(content);

            String summary = "";
            String presetName = "AI自建方案";
            String programJson = "";
            String validationErr = null;

            try {
                JsonObject obj = JsonParser.parseString(cleaned).getAsJsonObject();
                summary = obj.has("summary") ? obj.get("summary").getAsString() : "已生成能工智人积木程序";
                if (obj.has("presetName") && !obj.get("presetName").getAsString().isBlank()) {
                    presetName = PhoneSyncPayloads.truncateForPacket(obj.get("presetName").getAsString().trim(), 48);
                }
                if (obj.has("program") && obj.get("program").isJsonObject()) {
                    programJson = GSON.toJson(obj.getAsJsonObject("program"));
                } else if (obj.has("format") && obj.has("commands")) {
                    programJson = GSON.toJson(obj);
                } else {
                    validationErr = "JSON 缺少 program 对象字段";
                }
            } catch (Exception e) {
                validationErr = "返回内容无法解析为 JSON：" + e.getMessage();
            }

            if (validationErr == null) {
                validationErr = validateBiocomputerProgramClient(programJson, ctxObj, blockLimit, allowedOps);
            }

            if (validationErr == null) {
                if (isStale(req.generation())) return;
                String basePrompt = req.revisionBase() != null
                    ? (req.revisionBase().originalPrompt() + "（修订：" + req.revisionSuggestion() + "）")
                    : req.userPrompt();
                AiDraft draft = new AiDraft(
                    req.contactKey(), false, summary, programJson, presetName, List.of(), round, true,
                    true, basePrompt, cleaned
                );
                DRAFTS.put(req.contactKey(), draft);
                busy = false;
                busyStatus = "";
                String badge = round > 0
                    ? ("✓ 校验通过（自动修复 " + round + " 轮）· 请在下方确认写入或点击修改方案")
                    : "✓ 积木校验通过 · 请在下方选择「写入并启动 / 仅写入 / 存为预设 / 修改方案」";
                appendLocalMessage(req.contactKey(), false, "【AI 编程助手】", summary, badge, false);
                playFeedbackSound(false);
                return;
            }

            if (round < maxRepairs) {
                messages.add(chatMsg("assistant", content));
                messages.add(chatMsg("user",
                    "程序校验失败，精确报错：" + validationErr
                        + "\n请严格修复上述错误，只输出修正后的完整 JSON 对象（不要输出解释）。"));
            } else {
                if (isStale(req.generation())) return;
                busy = false;
                busyStatus = "";
                appendLocalMessage(
                    req.contactKey(), false, "【AI 编程助手】",
                    "经过 " + maxRepairs + " 轮自动修复仍未通过校验：" + validationErr,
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
            return "program JSON 为空";
        }
        JsonElement rawRoot;
        try {
            rawRoot = JsonParser.parseString(programJson);
        } catch (Exception e) {
            return "program 不是合法 JSON：" + e.getMessage();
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
            return "积木 '" + obj.get("op").getAsString() + "' 同时包含 'op' 和 'type' 字段，解析器会忽略 'op' 并退化为字面量！"
                + "请删除嵌套积木对象上的 'type' 和 'value' 字段，仅保留 op / shape / mode / inputs。";
        }

        if (obj.has("op") && obj.get("op").isJsonPrimitive()) {
            String op = obj.get("op").getAsString();
            if ("create_biotech:flow/if".equals(op) || "create_biotech:flow/if_else".equals(op)
                || "create_biotech:flow/while".equals(op)) {
                if (obj.has("inputs") && obj.get("inputs").isJsonArray() && !obj.getAsJsonArray("inputs").isEmpty()) {
                    JsonElement cond = obj.getAsJsonArray("inputs").get(0);
                    if (cond.isJsonObject() && cond.getAsJsonObject().has("type") && !cond.getAsJsonObject().has("op")) {
                        return "条件语句 '" + op + "' 的条件输入是常量布尔字面量（会造成无条件循环刷屏或永不触发）！"
                            + "请必须在此处嵌套一个真正的 boolean 积木对象（例如 {\"op\":\"biocomputer_maid_bridge:maid_dispatch/wish_received\",\"shape\":\"boolean\",\"inputs\":[{\"type\":\"text\",\"value\":\"愿望名\"}]}），且不要带 type 字段！";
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
            throw new IllegalStateException("请求上下文体积超限，请精简提示词或降低自动修复轮数");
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
            throw new IllegalStateException("请求已取消");
        } catch (TimeoutException e) {
            httpFuture.cancel(true);
            throw new IllegalStateException("请求超时（" + timeout + " 秒）");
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
            throw new IllegalStateException("HTTP " + status + "：鉴权失败，请检查 API Key 或接口权限");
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
            throw new IllegalStateException("接口未返回 choices");
        }
        JsonObject msgObj = choices.get(0).getAsJsonObject().getAsJsonObject("message");
        if (msgObj == null || !msgObj.has("content")) {
            throw new IllegalStateException("接口响应缺少 message.content");
        }
        String content = msgObj.get("content").getAsString();
        if (content.length() > MAX_AI_CONTENT_CHARS) {
            throw new IllegalStateException("AI 回复体积超限（>" + (MAX_AI_CONTENT_CHARS / 1024) + "KB）");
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
            throw new IOException("响应体积超限（超过 " + (maxBytes / (1024 * 1024)) + " MiB）");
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
                    throw new IOException("响应体积超限（超过 " + (maxBytes / (1024 * 1024)) + " MiB）");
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
            String name = a.command().displayName();
            if (a.command() == PhoneSyncPayloads.StationCommand.FARM_SETUP
                && a.extraArg() != null && a.extraArg().toLowerCase(Locale.ROOT).contains("irrigate")) {
                name += "(含水源)";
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
