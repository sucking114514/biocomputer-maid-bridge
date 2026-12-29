package com.lingsan1225.maiddispatch.biocomputing;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.block.MaidRestStationBlockEntity;
import com.lingsan1225.maiddispatch.data.StationRegistryData;
import com.lingsan1225.maiddispatch.maid.StationWarpHelper;
import com.lingsan1225.maiddispatch.phone.PhoneSyncPayloads;
import com.lingsan1225.maiddispatch.util.BridgeSounds;
import com.lingsan1225.maiddispatch.phone.PhoneWishData;
import com.lingsan1225.maiddispatch.phone.ProgramPresetData;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerBlockDefinition;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerBlockEntity;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerCatalog;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerLibrary;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgram;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgramJson;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgramPacket;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Phase 4 服务端权威桥接器（零 Mixin）：
 * <ul>
 *   <li>向客户端提供目标能工智人或女仆休息站的只读元数据快照（可用积木 Schema、支持库、步数上限、当前拼图、附近休息站等）；</li>
 *   <li>服务端权威复验 AI 生成的 {@code ComputerProgramJson}（格式 / 支持库 / 算力上限 / 槽位完整度 / 编辑权限）；</li>
 *   <li>覆盖前自动备份旧拼图，支持一键「写入并启动 / 仅写入 / 存为预设 / 回滚旧程序」。</li>
 * </ul>
 */
public final class AiBiocomputerBridge {
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final int MAX_PROGRAM_JSON_BYTES = 64 * 1024;
    private static final int MAX_PROGRAM_BACKUPS = 128;

    /** (playerUuid + "|" + computerKey) -> 写入前自动备份的旧程序 JSON */
    private static final Map<String, String> PROGRAM_BACKUPS = new ConcurrentHashMap<>();

    private static boolean isProgramJsonWithinLimit(@Nullable String json) {
        if (json == null || json.isBlank()) return false;
        return json.length() <= MAX_PROGRAM_JSON_BYTES
            && json.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= MAX_PROGRAM_JSON_BYTES;
    }

    private static String safeShortErr(@Nullable Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        if (m == null || m.isBlank()) m = t.getClass().getSimpleName();
        return PhoneSyncPayloads.truncateForPacket(m.replace('\r', ' ').replace('\n', ' ').trim(), 160);
    }

    @Nullable private static final Method BE_NETWORK_METHOD;
    @Nullable private static final Method BE_PROGRAM_METHOD;
    @Nullable private static final Method BE_MAY_EDIT_METHOD;
    @Nullable private static final Method NET_BLOCK_LIMIT_METHOD;
    @Nullable private static final Method NET_LIBRARIES_METHOD;
    @Nullable private static final Method NET_MAY_EDIT_METHOD;
    @Nullable private static final Method NET_SUBMIT_METHOD;

    static {
        Method mNet = null, mProg = null, mBeEdit = null, mLimit = null, mLibs = null, mNetEdit = null, mSubmit = null;
        try {
            mNet = ComputerBlockEntity.class.getDeclaredMethod("network");
            mNet.setAccessible(true);
            mProg = ComputerBlockEntity.class.getDeclaredMethod("program");
            mProg.setAccessible(true);
            mBeEdit = ComputerBlockEntity.class.getDeclaredMethod("mayEdit", net.minecraft.world.entity.player.Player.class);
            mBeEdit.setAccessible(true);

            Class<?> netCls = Class.forName("com.nobodiiiii.createbiotech.content.biocomputing.ComputerNetwork");
            mLimit = netCls.getDeclaredMethod("blockLimit");
            mLimit.setAccessible(true);
            mLibs = netCls.getDeclaredMethod("libraries");
            mLibs.setAccessible(true);
            mNetEdit = netCls.getDeclaredMethod("mayEdit", net.minecraft.world.entity.player.Player.class);
            mNetEdit.setAccessible(true);
            mSubmit = netCls.getDeclaredMethod(
                "submit",
                ComputerBlockEntity.class,
                net.minecraft.world.entity.player.Player.class,
                ComputerProgram.class,
                ComputerProgramPacket.Action.class
            );
            mSubmit.setAccessible(true);
        } catch (Throwable t) {
            BiocomputerMaidBridge.LOGGER.warn("Failed to bind Create: Biotech reflection methods for AI bridge: {}", t.getMessage());
        }
        BE_NETWORK_METHOD = mNet;
        BE_PROGRAM_METHOD = mProg;
        BE_MAY_EDIT_METHOD = mBeEdit;
        NET_BLOCK_LIMIT_METHOD = mLimit;
        NET_LIBRARIES_METHOD = mLibs;
        NET_MAY_EDIT_METHOD = mNetEdit;
        NET_SUBMIT_METHOD = mSubmit;
    }

    private AiBiocomputerBridge() {}

    public record ContextResult(boolean ok, String error, String contextJson) {}

    public record ApplyResult(boolean ok, String message, boolean hasBackup) {}

    public static void clearBackups() {
        PROGRAM_BACKUPS.clear();
    }

    public static boolean hasBackup(UUID playerId, String computerKey) {
        return PROGRAM_BACKUPS.containsKey(backupKey(playerId, computerKey));
    }

    private static String backupKey(UUID playerId, String computerKey) {
        return playerId + "|" + computerKey;
    }

    /**
     * 按联系人键构建 AI 上下文元数据 JSON（同时支持能工智人与女仆休息站双轨）。
     */
    public static ContextResult buildContextSnapshot(ServerPlayer player, String contactKey) {
        PhoneWishData.ParsedContactKey parsed = PhoneWishData.parseContactKey(contactKey);
        if (parsed == null) {
            return new ContextResult(false, "联系人键格式无效", "");
        }
        ServerLevel targetLevel = StationWarpHelper.resolveLevel(player.server, parsed.dimension());
        if (targetLevel == null || !targetLevel.isLoaded(parsed.pos())) {
            return new ContextResult(false, "目标区块未加载，请靠近目标或加载其所在区块", "");
        }

        if (parsed.isStation()) {
            if (!(targetLevel.getBlockEntity(parsed.pos()) instanceof MaidRestStationBlockEntity station)) {
                return new ContextResult(false, "目标女仆休息站不存在或已被拆除", "");
            }
            if (!station.canOperatorAccess(player.getUUID())) {
                return new ContextResult(false, "你不在该女仆休息站的访问许可名单内", "");
            }
            return new ContextResult(true, "", buildStationContextJson(targetLevel, station, contactKey));
        }

        if (!(targetLevel.getBlockEntity(parsed.pos()) instanceof ComputerBlockEntity cbe)) {
            return new ContextResult(false, "目标能工智人不存在或已被拆除", "");
        }
        return buildBiocomputerContextJson(targetLevel, player, cbe, contactKey);
    }

    private static String buildStationContextJson(ServerLevel level, MaidRestStationBlockEntity station, String stationKey) {
        JsonObject root = new JsonObject();
        root.addProperty("type", "station");
        root.addProperty("contactKey", stationKey);
        root.addProperty("stationName", station.getStationName());
        root.addProperty("dimension", level.dimension().location().toString());
        root.addProperty("idleMaids", station.getIdleWorkingMaidCount(level));
        root.addProperty("totalMaids", station.getBoundMaids().size());
        root.addProperty("queueSize", station.getQueueSize());
        root.addProperty("hasWarpUpgrade", station.hasWarpDispatchUpgrade());
        root.addProperty("workspaceBoxCount", station.getWorkspaceBoxCount());
        root.addProperty("craftingPolicy", station.getCraftingPolicy().getSerializedName());
        root.addProperty("combatSupportActive", station.getActiveCombatSupportCount(level));

        JsonArray cmds = new JsonArray();
        for (PhoneSyncPayloads.StationCommand cmd : PhoneSyncPayloads.StationCommand.values()) {
            if (cmd == PhoneSyncPayloads.StationCommand.BLOCK_INTERACT
                || cmd == PhoneSyncPayloads.StationCommand.BLOCK_SNEAK_INTERACT
                || cmd == PhoneSyncPayloads.StationCommand.WITHDRAW
                || cmd == PhoneSyncPayloads.StationCommand.COURIER_SORT
                || cmd == PhoneSyncPayloads.StationCommand.TORCH) {
                continue; // 精简不常用或已合并的旧枚举，提升 AI 准确率
            }
            JsonObject c = new JsonObject();
            c.addProperty("id", cmd.name());
            c.addProperty("name", cmd.displayName());
            c.addProperty("destructive", cmd.isDestructive());
            cmds.add(c);
        }
        root.add("commands", cmds);
        return GSON.toJson(root);
    }

    private static ContextResult buildBiocomputerContextJson(
        ServerLevel level,
        ServerPlayer player,
        ComputerBlockEntity cbe,
        String computerKey
    ) {
        if (BE_NETWORK_METHOD == null || BE_PROGRAM_METHOD == null || NET_BLOCK_LIMIT_METHOD == null || NET_LIBRARIES_METHOD == null) {
            return new ContextResult(false, "能工智人桥接接口不可用", "");
        }
        try {
            Object net = BE_NETWORK_METHOD.invoke(cbe);
            if (net == null) {
                return new ContextResult(false, "能工智人网络未就绪", "");
            }
            if (!canPlayerEdit(cbe, net, player)) {
                return new ContextResult(false, "你没有编辑该能工智人的权限", "");
            }

            int blockLimit = ((Number) NET_BLOCK_LIMIT_METHOD.invoke(net)).intValue();
            ComputerLibrary.LibrarySet libs = (ComputerLibrary.LibrarySet) NET_LIBRARIES_METHOD.invoke(net);
            ComputerProgram curProg = (ComputerProgram) BE_PROGRAM_METHOD.invoke(cbe);
            String curProgJson = curProg != null ? ComputerProgramJson.toJson(curProg) : "";

            JsonObject root = new JsonObject();
            root.addProperty("type", "biocomputer");
            root.addProperty("contactKey", computerKey);
            root.addProperty("dimension", level.dimension().location().toString());
            root.addProperty("blockLimit", blockLimit);
            root.addProperty("hasBackup", hasBackup(player.getUUID(), computerKey));

            BiocomputerStateProbe.ProbeResult probe = BiocomputerStateProbe.probeBlockEntity(cbe);
            root.addProperty("runtimeState", probe.state());
            if (!probe.errorDetail().isBlank()) {
                root.addProperty("runtimeError", probe.errorDetail());
            }

            // 已安装支持库
            JsonArray libArr = new JsonArray();
            if (libs.all()) {
                libArr.add("ALL");
            } else {
                for (ResourceLocation lid : libs.ids()) {
                    libArr.add(lid.toString());
                }
            }
            root.add("libraries", libArr);

            // 同维度已登记休息站名称列表（便于 AI 填对站名）
            JsonArray stationNames = new JsonArray();
            Set<String> uniqueNames = new LinkedHashSet<>();
            for (String name : StationRegistryData.get(level).listStationNames()) {
                if (name != null && !name.isBlank()) {
                    uniqueNames.add(name);
                }
            }
            if (uniqueNames.isEmpty()) uniqueNames.add("默认休息站");
            for (String s : uniqueNames) stationNames.add(s);
            root.add("stations", stationNames);

            // 当前已保存程序 JSON（截断防止超大）
            if (!curProgJson.isBlank() && curProgJson.length() <= 16384) {
                try {
                    root.add("currentProgram", JsonParser.parseString(curProgJson));
                } catch (Exception ignored) {
                    root.addProperty("currentProgramRaw", curProgJson);
                }
            }

            // 当前能工智人实际可用的积木目录 Schema（精简版，精确到 op / shape / modes / inputs）
            ComputerCatalog catalog = ComputerCatalog.server();
            JsonArray blocksArr = new JsonArray();
            Set<String> seenOps = new LinkedHashSet<>();
            for (ComputerCatalog.Category cat : catalog.categories()) {
                for (ComputerCatalog.Section sec : cat.sections()) {
                    for (ComputerBlockDefinition def : sec.blocks()) {
                        if (def == null || def.missing() || !libs.allows(def)) continue;
                        String opId = def.id().toString();
                        if (!seenOps.add(opId)) continue;

                        JsonObject bObj = new JsonObject();
                        bObj.addProperty("op", opId);
                        bObj.addProperty("shape", def.shape().name().toLowerCase(Locale.ROOT));
                        if (def.isDeclaration()) bObj.addProperty("declaration", true);
                        if (def.bodyCount() > 0) bObj.addProperty("bodies", def.bodyCount());
                        if (def.result() != null) {
                            bObj.addProperty("result", def.result().name().toLowerCase(Locale.ROOT));
                        }
                        String label = def.label() != null ? def.label().getString() : "";
                        if (!label.isBlank()) bObj.addProperty("label", label);

                        List<ComputerBlockDefinition> choices = catalog.choices(def);
                        if (choices != null && choices.size() > 1) {
                            JsonArray modesArr = new JsonArray();
                            for (ComputerBlockDefinition ch : choices) {
                                if (ch.saved() != null && ch.saved().mode() != null && !ch.saved().mode().isBlank()) {
                                    modesArr.add(ch.saved().mode());
                                }
                            }
                            if (!modesArr.isEmpty()) {
                                bObj.add("modes", modesArr);
                            }
                        }

                        if (def.slots() != null && !def.slots().isEmpty()) {
                            JsonArray inArr = new JsonArray();
                            for (ComputerProgram.Slot sl : def.slots()) {
                                JsonObject sObj = new JsonObject();
                                sObj.addProperty("id", sl.id());
                                sObj.addProperty("type", sl.dataType().name().toLowerCase(Locale.ROOT));
                                if (sl.initial() != null && !sl.initial().isEmpty()) {
                                    sObj.addProperty("default", sl.initial());
                                }
                                inArr.add(sObj);
                            }
                            bObj.add("inputs", inArr);
                        }
                        blocksArr.add(bObj);
                    }
                }
            }
            root.add("allowedBlocks", blocksArr);

            return new ContextResult(true, "", GSON.toJson(root));
        } catch (Throwable t) {
            BiocomputerMaidBridge.LOGGER.warn("Failed to build biocomputer AI context: {}", t.getMessage());
            return new ContextResult(false, "读取能工智人信息失败：" + safeShortErr(t), "");
        }
    }

    /**
     * 服务端权威复验并应用 AI 生成的积木程序（自动备份旧拼图，支持写入并启动 / 仅写入）。
     */
    public static ApplyResult applyProgram(
        ServerPlayer player,
        String computerKey,
        String programJson,
        boolean startAfterSave
    ) {
        if (programJson == null || programJson.isBlank()) {
            return new ApplyResult(false, "程序 JSON 为空", hasBackup(player.getUUID(), computerKey));
        }
        if (!isProgramJsonWithinLimit(programJson)) {
            return new ApplyResult(false, "程序体积超过上限（64KB）", hasBackup(player.getUUID(), computerKey));
        }

        PhoneWishData.ParsedContactKey parsed = PhoneWishData.parseContactKey(computerKey);
        if (parsed == null || parsed.isStation()) {
            return new ApplyResult(false, "目标不是有效的能工智人联系人", false);
        }
        ServerLevel level = StationWarpHelper.resolveLevel(player.server, parsed.dimension());
        if (level == null || !level.isLoaded(parsed.pos())
            || !(level.getBlockEntity(parsed.pos()) instanceof ComputerBlockEntity cbe)) {
            return new ApplyResult(false, "目标能工智人区块未加载或已拆除", hasBackup(player.getUUID(), computerKey));
        }

        if (BE_NETWORK_METHOD == null || BE_PROGRAM_METHOD == null || NET_BLOCK_LIMIT_METHOD == null
            || NET_LIBRARIES_METHOD == null || NET_SUBMIT_METHOD == null) {
            return new ApplyResult(false, "能工智人写入接口不可用", hasBackup(player.getUUID(), computerKey));
        }

        try {
            Object net = BE_NETWORK_METHOD.invoke(cbe);
            if (net == null) {
                return new ApplyResult(false, "能工智人网络未就绪", hasBackup(player.getUUID(), computerKey));
            }
            if (!canPlayerEdit(cbe, net, player)) {
                return new ApplyResult(false, "你没有编辑该能工智人的权限", hasBackup(player.getUUID(), computerKey));
            }

            Optional<ComputerProgram> opt = ComputerProgramJson.fromJson(programJson);
            if (opt.isEmpty()) {
                return new ApplyResult(false, "服务端校验失败：无法解析为合法的能工智人积木 JSON", hasBackup(player.getUUID(), computerKey));
            }

            ComputerProgram rebound = opt.get().rebind(ComputerCatalog.server());
            int blockLimit = ((Number) NET_BLOCK_LIMIT_METHOD.invoke(net)).intValue();
            ComputerLibrary.LibrarySet libs = (ComputerLibrary.LibrarySet) NET_LIBRARIES_METHOD.invoke(net);

            if (!rebound.fits(blockLimit)) {
                return new ApplyResult(false, "算力不足：程序超出该能工智人步数上限（" + blockLimit + "）", hasBackup(player.getUUID(), computerKey));
            }
            ComputerBlockDefinition unavail = rebound.firstUnavailable(libs);
            if (unavail != null) {
                String msg = unavail.missing()
                    ? ("包含未注册的积木：" + unavail.id())
                    : ("缺少支持库导致积木不可用：" + unavail.id());
                return new ApplyResult(false, msg, hasBackup(player.getUUID(), computerKey));
            }
            if (startAfterSave && rebound.hasEmptyInputs()) {
                return new ApplyResult(false, "程序存在未填空的输入槽，无法直接启动（可先仅写入再手动补充）", hasBackup(player.getUUID(), computerKey));
            }

            // 覆盖前自动备份旧拼图，方便一键回滚（控制总备份容量上限，防止长期运行内存膨胀）
            ComputerProgram oldProgram = (ComputerProgram) BE_PROGRAM_METHOD.invoke(cbe);
            if (oldProgram != null) {
                String oldJson = ComputerProgramJson.toJson(oldProgram);
                if (oldJson != null && !oldJson.isBlank() && isProgramJsonWithinLimit(oldJson)) {
                    if (PROGRAM_BACKUPS.size() >= MAX_PROGRAM_BACKUPS) {
                        var it = PROGRAM_BACKUPS.keySet().iterator();
                        if (it.hasNext()) {
                            it.next();
                            it.remove();
                        }
                    }
                    PROGRAM_BACKUPS.put(backupKey(player.getUUID(), computerKey), oldJson);
                }
            }

            ComputerProgramPacket.Action action = startAfterSave
                ? ComputerProgramPacket.Action.RUN
                : ComputerProgramPacket.Action.SAVE;
            Object resObj = NET_SUBMIT_METHOD.invoke(net, cbe, player, rebound, action);
            ComputerProgramPacket.EditResult editRes = (resObj instanceof ComputerProgramPacket.EditResult er)
                ? er : ComputerProgramPacket.EditResult.REJECTED;

            if (editRes == ComputerProgramPacket.EditResult.ACCEPTED || editRes == ComputerProgramPacket.EditResult.SYNC) {
                String okMsg = startAfterSave
                    ? "已通过服务端校验，成功写入能工智人并启动运行！（旧程序已自动备份，可随时回滚）"
                    : "已通过服务端校验并写入能工智人！（旧程序已自动备份，可随时回滚）";
                PhoneWishData.get(player.serverLevel()).pushDirectNotification(
                    player.serverLevel(), player.getUUID(), computerKey, "【AI 编程助手】", okMsg, false
                );
                BridgeSounds.playSuccess(player);
                return new ApplyResult(true, okMsg, hasBackup(player.getUUID(), computerKey));
            }

            String errMsg = describeEditResult(editRes);
            return new ApplyResult(false, errMsg, hasBackup(player.getUUID(), computerKey));
        } catch (Throwable t) {
            BiocomputerMaidBridge.LOGGER.warn("Failed to apply AI program to {}: {}", computerKey, t.getMessage());
            return new ApplyResult(false, "写入能工智人时发生异常：" + safeShortErr(t), hasBackup(player.getUUID(), computerKey));
        }
    }

    /**
     * 一键回滚上次 AI 覆盖前的旧拼图。
     */
    public static ApplyResult rollbackProgram(ServerPlayer player, String computerKey) {
        String key = backupKey(player.getUUID(), computerKey);
        String oldJson = PROGRAM_BACKUPS.get(key);
        if (oldJson == null || oldJson.isBlank()) {
            return new ApplyResult(false, "暂无可回滚的旧程序备份", false);
        }
        ApplyResult res = applyProgramWithoutRebackup(player, computerKey, oldJson);
        if (res.ok()) {
            PROGRAM_BACKUPS.remove(key);
            PhoneWishData.get(player.serverLevel()).pushDirectNotification(
                player.serverLevel(), player.getUUID(), computerKey, "【AI 编程助手】",
                "已成功回滚至 AI 覆盖前的旧程序！", false
            );
            BridgeSounds.playSuccess(player);
            return new ApplyResult(true, "已成功回滚至 AI 覆盖前的旧程序！", false);
        }
        return res;
    }

    private static ApplyResult applyProgramWithoutRebackup(ServerPlayer player, String computerKey, String programJson) {
        PhoneWishData.ParsedContactKey parsed = PhoneWishData.parseContactKey(computerKey);
        if (parsed == null || parsed.isStation()) {
            return new ApplyResult(false, "目标不是有效的能工智人联系人", true);
        }
        ServerLevel level = StationWarpHelper.resolveLevel(player.server, parsed.dimension());
        if (level == null || !level.isLoaded(parsed.pos())
            || !(level.getBlockEntity(parsed.pos()) instanceof ComputerBlockEntity cbe)) {
            return new ApplyResult(false, "目标能工智人区块未加载或已拆除", true);
        }
        try {
            Object net = BE_NETWORK_METHOD.invoke(cbe);
            if (net == null || !canPlayerEdit(cbe, net, player)) {
                return new ApplyResult(false, "你没有编辑该能工智人的权限", true);
            }
            Optional<ComputerProgram> opt = ComputerProgramJson.fromJson(programJson);
            if (opt.isEmpty()) {
                return new ApplyResult(false, "备份程序解析失败", false);
            }
            ComputerProgram rebound = opt.get().rebind(ComputerCatalog.server());
            Object resObj = NET_SUBMIT_METHOD.invoke(net, cbe, player, rebound, ComputerProgramPacket.Action.SAVE);
            if (resObj == ComputerProgramPacket.EditResult.ACCEPTED || resObj == ComputerProgramPacket.EditResult.SYNC) {
                return new ApplyResult(true, "已回滚", false);
            }
            return new ApplyResult(false, "回滚被拒绝：" + resObj, true);
        } catch (Throwable t) {
            return new ApplyResult(false, "回滚失败：" + safeShortErr(t), true);
        }
    }

    /**
     * 将 AI 生成的合法积木程序直接存入世界程序预设库。
     */
    public static ApplyResult saveAsPreset(
        ServerPlayer player,
        String computerKey,
        String rawName,
        String rawDesc,
        String programJson
    ) {
        boolean hasBk = hasBackup(player.getUUID(), computerKey);
        if (!isProgramJsonWithinLimit(programJson)) {
            return new ApplyResult(false, "程序 JSON 无效或体积超限（64KB）", hasBk);
        }
        Optional<ComputerProgram> parsed = ComputerProgramJson.fromJson(programJson);
        if (parsed.isEmpty()) {
            return new ApplyResult(false, "无法解析为合法的能工智人程序，未保存预设", hasBk);
        }
        String canonicalJson = ComputerProgramJson.toJson(parsed.get().rebind(ComputerCatalog.server()));
        String name = rawName == null ? "" : rawName.trim();
        if (name.isBlank()) name = "AI方案-" + (player.serverLevel().getGameTime() % 10000);
        if (name.length() > 36) name = name.substring(0, 36);
        String desc = rawDesc == null ? "由 Progravity OS AI 助手生成" : rawDesc.trim();
        if (desc.length() > 96) desc = desc.substring(0, 96);

        ProgramPresetData store = ProgramPresetData.get(player.serverLevel());
        if (store.isBuiltInName(name)) {
            name = name + " (AI)";
            if (name.length() > 36) name = name.substring(0, 36);
        }
        if (store.hasCustomPreset(name)
            && !store.canModifyCustomPreset(name, player.getUUID(), player.getGameProfile().getName(), player.hasPermissions(2))) {
            return new ApplyResult(false, "预设名「" + name + "」已被其他玩家占用", hasBk);
        }
        if (!store.hasCustomPreset(name) && store.customPresetCount() >= ProgramPresetData.MAX_CUSTOM_PRESETS) {
            return new ApplyResult(false, "自建预设数量已达上限（" + ProgramPresetData.MAX_CUSTOM_PRESETS + "）", hasBk);
        }
        store.saveCustomPreset(name, desc, player.getGameProfile().getName(), player.getUUID(), canonicalJson);
        String msg = "已将 AI 方案保存至程序预设库：「" + name + "」";
        PhoneWishData.get(player.serverLevel()).pushDirectNotification(
            player.serverLevel(), player.getUUID(), computerKey, "【AI 编程助手】", msg, false
        );
        BridgeSounds.playSuccess(player);
        return new ApplyResult(true, msg, hasBk);
    }

    private static boolean canPlayerEdit(ComputerBlockEntity cbe, Object net, ServerPlayer player) throws Exception {
        if (NET_MAY_EDIT_METHOD != null && !Boolean.TRUE.equals(NET_MAY_EDIT_METHOD.invoke(net, player))) {
            return false;
        }
        if (BE_MAY_EDIT_METHOD != null && !Boolean.TRUE.equals(BE_MAY_EDIT_METHOD.invoke(cbe, player))) {
            return false;
        }
        return true;
    }

    private static String describeEditResult(ComputerProgramPacket.EditResult res) {
        return switch (res) {
            case BLOCK_LIMIT -> "算力不足：超出该能工智人步数上限";
            case LIBRARY_LOCKED -> "缺少支持库：该能工智人未解锁程序中的部分积木";
            case INCOMPLETE -> "程序存在未填空的输入槽，无法直接启动";
            case STOCK_LINK_REQUIRED -> "程序引用了未绑定的库存网链接";
            case CONFLICT -> "程序版本冲突，请重试";
            default -> "能工智人拒绝写入该程序（" + res.name() + "）";
        };
    }
}
