package com.lingsan1225.maiddispatch.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.common.ModConfigSpec;

import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/**
 * 客户端本地 AI 配置管理：
 * <ul>
 *   <li>非敏感配置（Base URL / Model / 超时 / 自修复轮数）存于 {@code config/biocomputer_maid_bridge-client.toml}；</li>
 *   <li>敏感密钥（API Key）独立存于操作系统用户级私有目录（Windows: {@code %LOCALAPPDATA%\biocomputer_maid_bridge\ai_secret.json}，
 *       Linux/macOS: {@code ${XDG_CONFIG_HOME:-~/.config}/biocomputer_maid_bridge/ai_secret.json}，POSIX 设 {@code 0600}），
 *       避免 PCL2 等启动器导出整合包打包 {@code config/} 时泄露个人密钥；</li>
 *   <li>支持只读环境变量 {@code PROGRAVITY_AI_API_KEY} 覆盖；启动加载或读写时自动迁移并清空旧版 {@code client.toml} 残留密钥；</li>
 *   <li>严禁将 API Key 发送至服务端、存入世界 SavedData 或输出至任何日志，且不引用任何 {@code net.minecraft.client.*} 类。</li>
 * </ul>
 */
public final class AiClientConfig {
    public static final String ENV_API_KEY = "PROGRAVITY_AI_API_KEY";
    private static final String SECRET_DIR_NAME = "biocomputer_maid_bridge";
    private static final String SECRET_FILE_NAME = "ai_secret.json";

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Object SECRET_LOCK = new Object();
    private static volatile String cachedPrivateApiKey = null;

    public static final ModConfigSpec SPEC;

    public static final ModConfigSpec.BooleanValue ENABLE_UPDATE_NOTIFICATION;

    public static final ModConfigSpec.ConfigValue<String> BASE_URL;
    public static final ModConfigSpec.ConfigValue<String> API_KEY;
    public static final ModConfigSpec.ConfigValue<String> MODEL;
    public static final ModConfigSpec.IntValue TIMEOUT_SECONDS;
    public static final ModConfigSpec.IntValue MAX_REPAIR_ROUNDS;

    static {
        ModConfigSpec.Builder b = new ModConfigSpec.Builder();
        ENABLE_UPDATE_NOTIFICATION = b
            .comment(
                "Whether to remind the player in chat when a new version is available on first join (modpack authors can set false to disable)."
            )
            .define("enableUpdateNotification", true);

        b.comment(
            "Progravity OS AI Assistant Client Config (LOCAL ONLY)",
            "API Key is stored in your OS user-private directory (never inside config/) and is NEVER sent to the server, saved in world data, or logged."
        ).push("ai");

        BASE_URL = b
            .comment("OpenAI-compatible API Base URL (e.g. https://api.openai.com/v1, https://api.deepseek.com/v1, http://127.0.0.1:11434/v1)")
            .define("baseUrl", "https://api.openai.com/v1");

        API_KEY = b
            .comment(
                "DEPRECATED: Kept blank intentionally to prevent modpack export leaks.",
                "Any legacy value found here is automatically migrated to the OS user-private secret file and cleared."
            )
            .define("apiKey", "");

        MODEL = b
            .comment("Model identifier (e.g. gpt-4o-mini, deepseek-chat, qwen2.5:14b)")
            .define("model", "gpt-4o-mini");

        TIMEOUT_SECONDS = b
            .comment("HTTP request timeout in seconds (5..180)")
            .defineInRange("timeoutSeconds", 45, 5, 180);

        MAX_REPAIR_ROUNDS = b
            .comment("Maximum automatic validation-repair rounds when generating Biocomputer block programs (0..3)")
            .defineInRange("maxRepairRounds", 2, 0, 3);

        b.pop();
        SPEC = b.build();
    }

    private AiClientConfig() {}

    /**
     * 解析本机操作系统用户级私有密钥文件路径：
     * - Windows: %LOCALAPPDATA%\biocomputer_maid_bridge\ai_secret.json
     * - Linux/macOS: ${XDG_CONFIG_HOME:-~/.config}/biocomputer_maid_bridge/ai_secret.json
     */
    public static Path getSecretFilePath() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            String localAppData = System.getenv("LOCALAPPDATA");
            if (localAppData != null && !localAppData.isBlank()) {
                return Path.of(localAppData.trim(), SECRET_DIR_NAME, SECRET_FILE_NAME);
            }
            return Path.of(System.getProperty("user.home", "."), "AppData", "Local", SECRET_DIR_NAME, SECRET_FILE_NAME);
        }
        String xdg = System.getenv("XDG_CONFIG_HOME");
        if (xdg != null && !xdg.isBlank()) {
            return Path.of(xdg.trim(), SECRET_DIR_NAME, SECRET_FILE_NAME);
        }
        return Path.of(System.getProperty("user.home", "."), ".config", SECRET_DIR_NAME, SECRET_FILE_NAME);
    }

    /** 面向 UI 展示的脱敏存储路径说明（不含操作系统用户名） */
    public static String getSecretFileDisplayPath() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return "%LOCALAPPDATA%\\" + SECRET_DIR_NAME + "\\" + SECRET_FILE_NAME;
        }
        return "~/.config/" + SECRET_DIR_NAME + "/" + SECRET_FILE_NAME;
    }

    private static String getEnvApiKey() {
        String env = System.getenv(ENV_API_KEY);
        return env == null ? "" : env.trim();
    }

    public static boolean isApiKeyFromEnv() {
        return !getEnvApiKey().isEmpty();
    }

    /**
     * 在 ModConfig 加载/重载完成后调用：若旧版 client.toml 残留非空 apiKey，自动迁入用户私有文件并立即清空回写 client.toml。
     */
    public static void onConfigLoaded() {
        migrateLegacyApiKeyIfNeeded();
    }

    public static void migrateLegacyApiKeyIfNeeded() {
        String legacy;
        try {
            String raw = API_KEY.get();
            legacy = raw == null ? "" : raw.trim();
        } catch (IllegalStateException ignored) {
            return;
        }
        if (legacy.isEmpty()) {
            return;
        }

        synchronized (SECRET_LOCK) {
            String existingPrivate = readPrivateApiKeyLocked();
            boolean secretReady = !existingPrivate.isEmpty();
            if (!secretReady) {
                secretReady = writePrivateApiKeyLocked(legacy);
            }
            if (secretReady) {
                try {
                    API_KEY.set("");
                    SPEC.save();
                    BiocomputerMaidBridge.LOGGER.info(
                        "Migrated legacy AI API Key from client.toml to OS user-private storage and cleared client.toml."
                    );
                } catch (IllegalStateException ignored) {
                    // 尚未完成配置挂载时静默跳过，下次加载/保存会继续清理
                }
            } else {
                BiocomputerMaidBridge.LOGGER.warn(
                    "Failed to write OS user-private AI secret file; keeping legacy client.toml value untouched to avoid key loss."
                );
            }
        }
    }

    private static String readPrivateApiKeyLocked() {
        if (cachedPrivateApiKey != null) {
            return cachedPrivateApiKey;
        }
        Path path = getSecretFilePath();
        String loaded = "";
        try {
            if (Files.isRegularFile(path)) {
                String jsonText = Files.readString(path, StandardCharsets.UTF_8);
                if (!jsonText.isBlank()) {
                    JsonElement parsed = JsonParser.parseString(jsonText);
                    if (parsed != null && parsed.isJsonObject()) {
                        JsonObject obj = parsed.getAsJsonObject();
                        if (obj.has("apiKey") && obj.get("apiKey").isJsonPrimitive()) {
                            String v = obj.get("apiKey").getAsString();
                            loaded = v == null ? "" : v.trim();
                        }
                    }
                }
            }
        } catch (Exception e) {
            BiocomputerMaidBridge.LOGGER.warn("Failed to read OS user-private AI secret file: {}", e.getMessage());
            loaded = "";
        }
        cachedPrivateApiKey = loaded;
        return loaded;
    }

    private static boolean writePrivateApiKeyLocked(String cleanKey) {
        String value = cleanKey == null ? "" : cleanKey.trim();
        Path path = getSecretFilePath();
        try {
            Path parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
                applyPosixPermissionsBestEffort(parent, EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE
                ));
            }
            JsonObject obj = new JsonObject();
            obj.addProperty("apiKey", value);
            String json = GSON.toJson(obj) + "\n";

            Path tmp = path.resolveSibling(SECRET_FILE_NAME + ".tmp");
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            applyPosixPermissionsBestEffort(tmp, EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE
            ));
            try {
                Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
            }
            applyPosixPermissionsBestEffort(path, EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE
            ));
            cachedPrivateApiKey = value;
            return true;
        } catch (Exception e) {
            BiocomputerMaidBridge.LOGGER.warn("Failed to save OS user-private AI secret file: {}", e.getMessage());
            return false;
        }
    }

    private static void applyPosixPermissionsBestEffort(Path path, Set<PosixFilePermission> perms) {
        try {
            Files.setPosixFilePermissions(path, perms);
        } catch (UnsupportedOperationException ignored) {
            // Windows / 非 POSIX 文件系统忽略
        } catch (Exception ignored) {
            // 权限调整失败不阻断读写
        }
    }

    public static boolean isUpdateNotificationEnabled() {
        try {
            return ENABLE_UPDATE_NOTIFICATION.get();
        } catch (IllegalStateException ignored) {
            return true;
        }
    }

    public static String getBaseUrl() {
        try {
            String v = BASE_URL.get();
            return v == null || v.isBlank() ? "https://api.openai.com/v1" : v.trim();
        } catch (IllegalStateException ignored) {
            return "https://api.openai.com/v1";
        }
    }

    public static String getApiKey() {
        String envKey = getEnvApiKey();
        if (!envKey.isEmpty()) {
            // 即使当前使用环境变量覆盖，仍顺手把旧版 client.toml 残留明文迁出清空，防导出泄露
            migrateLegacyApiKeyIfNeeded();
            return envKey;
        }
        migrateLegacyApiKeyIfNeeded();
        synchronized (SECRET_LOCK) {
            return readPrivateApiKeyLocked();
        }
    }

    public static String getModel() {
        try {
            String v = MODEL.get();
            return v == null || v.isBlank() ? "gpt-4o-mini" : v.trim();
        } catch (IllegalStateException ignored) {
            return "gpt-4o-mini";
        }
    }

    public static int getTimeoutSeconds() {
        try {
            return Math.max(5, Math.min(180, TIMEOUT_SECONDS.get()));
        } catch (IllegalStateException ignored) {
            return 45;
        }
    }

    public static int getMaxRepairRounds() {
        try {
            return Math.max(0, Math.min(3, MAX_REPAIR_ROUNDS.get()));
        } catch (IllegalStateException ignored) {
            return 2;
        }
    }

    public static void saveSettings(String baseUrl, String apiKey, String model, int timeoutSeconds, int maxRepairRounds) {
        String cleanUrl = baseUrl == null || baseUrl.isBlank() ? "https://api.openai.com/v1" : baseUrl.trim();
        String cleanKey = apiKey == null ? "" : apiKey.trim();
        String cleanModel = model == null || model.isBlank() ? "gpt-4o-mini" : model.trim();
        int cleanTimeout = Math.max(5, Math.min(180, timeoutSeconds));
        int cleanRepair = Math.max(0, Math.min(3, maxRepairRounds));

        synchronized (SECRET_LOCK) {
            writePrivateApiKeyLocked(cleanKey);
        }

        try {
            BASE_URL.set(cleanUrl);
            // 始终保持 client.toml 中 apiKey 为空，杜绝整合包导出泄露
            API_KEY.set("");
            MODEL.set(cleanModel);
            TIMEOUT_SECONDS.set(cleanTimeout);
            MAX_REPAIR_ROUNDS.set(cleanRepair);
            SPEC.save();
        } catch (IllegalStateException ignored) {
            // 尚未加载完配置前静默忽略
        }
    }

    /** 用于 UI 状态条展示的脱敏 Key 预览组件，绝不泄露明文（端侧隔离安全） */
    public static Component maskedApiKeyComponent() {
        String key = getApiKey();
        if (key.isEmpty()) return Component.translatable("gui.biocomputer_maid_bridge.ai_key_empty");
        if (key.length() <= 8) return Component.literal("****");
        return Component.literal(key.substring(0, 3) + "****" + key.substring(key.length() - 3));
    }

    /** 用于 UI 状态条展示的脱敏 Key 预览，绝不泄露明文 */
    public static String maskedApiKey() {
        return maskedApiKeyComponent().getString();
    }
}
