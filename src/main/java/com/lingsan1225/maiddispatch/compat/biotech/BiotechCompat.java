package com.lingsan1225.maiddispatch.compat.biotech;

import com.lingsan1225.maiddispatch.BiocomputerMaidBridge;
import com.lingsan1225.maiddispatch.biocomputing.AiBiocomputerBridge;
import com.lingsan1225.maiddispatch.biocomputing.BiocomputerStateProbe;
import com.lingsan1225.maiddispatch.biocomputing.BridgeComputerOperations;
import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.lingsan1225.maiddispatch.phone.ProgramPresetData;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerBlockDefinition;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerBlockEntity;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerCatalog;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgram;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgramJson;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgramMenu;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgramPacket;
import com.lingsan1225.maiddispatch.util.BridgeSounds;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.jetbrains.annotations.Nullable;

import java.util.Optional;

/**
 * Create: Biotech（能工智人）服务端与公共层懒加载桥接入口。
 * 核心类禁止直接 import 任何 {@code com.nobodiiiii.createbiotech.*} 或 {@code com.lingsan1225.maiddispatch.biocomputing.*} 类型，
 * 全部经由本类检查 {@link ModCompat#isBiotechLoaded()} 后路由。
 */
public final class BiotechCompat {
    private static final int MAX_PRESET_JSON_LENGTH = 64 * 1024;

    private BiotechCompat() {}

    public record ProbeView(String state, String errorDetail, boolean loaded) {}

    public record AiContextOutcome(boolean ok, Component error, String contextJson) {}

    public record AiApplyOutcome(boolean ok, Component message, boolean hasBackup) {}

    public static void registerOperations() {
        if (!ModCompat.isBiotechLoaded()) return;
        OpsHolder.registerAll();
    }

    public static void clearOptionsForLevel(ResourceLocation dimId) {
        if (!ModCompat.isBiotechLoaded()) return;
        OpsHolder.clearForLevel(dimId);
    }

    public static void clearAllOptions() {
        if (!ModCompat.isBiotechLoaded()) return;
        OpsHolder.clearAll();
    }

    public static void flushPendingSchematicBuilds(MinecraftServer server) {
        if (!ModCompat.isBiotechLoaded() || !ModCompat.isCreateLoaded()) return;
        OpsHolder.flushPendingSchematicBuilds(server);
    }

    public static void clearAiBackups() {
        if (!ModCompat.isBiotechLoaded()) return;
        AiHolder.clearBackups();
    }

    public static boolean isBiocomputerBlockEntity(@Nullable BlockEntity be) {
        if (be == null || !ModCompat.isBiotechLoaded()) return false;
        return EntityHolder.isComputerBe(be);
    }

    @Nullable
    public static BlockPos findBiocomputerPos(Level level, BlockPos clicked) {
        if (!ModCompat.isBiotechLoaded()) return null;
        return EntityHolder.findPos(level, clicked);
    }

    public static ProbeView probeComputer(MinecraftServer server, String compKey) {
        if (!ModCompat.isBiotechLoaded()) {
            return new ProbeView(ModCompat.STATE_STOPPED, "", false);
        }
        return ProbeHolder.probe(server, compKey);
    }

    public static AiContextOutcome buildBiocomputerAiContext(ServerPlayer player, String contactKey) {
        if (!ModCompat.isBiotechLoaded()) {
            return new AiContextOutcome(false, Component.translatable("message.biocomputer_maid_bridge.ai_bridge.err.biotech_not_installed"), "");
        }
        return AiHolder.buildContext(player, contactKey);
    }

    public static AiApplyOutcome applyAiProgram(ServerPlayer player, String key, String programJson, boolean autoRun) {
        if (!ModCompat.isBiotechLoaded()) {
            return new AiApplyOutcome(false, Component.translatable("message.biocomputer_maid_bridge.ai_bridge.err.biotech_not_installed"), false);
        }
        return AiHolder.applyProgram(player, key, programJson, autoRun);
    }

    public static AiApplyOutcome saveAiPreset(ServerPlayer player, String key, String name, String desc, String programJson) {
        if (!ModCompat.isBiotechLoaded()) {
            return new AiApplyOutcome(false, Component.translatable("message.biocomputer_maid_bridge.ai_bridge.err.biotech_not_installed"), false);
        }
        return AiHolder.saveAsPreset(player, key, name, desc, programJson);
    }

    public static AiApplyOutcome rollbackAiProgram(ServerPlayer player, String key) {
        if (!ModCompat.isBiotechLoaded()) {
            return new AiApplyOutcome(false, Component.translatable("message.biocomputer_maid_bridge.ai_bridge.err.biotech_not_installed"), false);
        }
        return AiHolder.rollbackProgram(player, key);
    }

    public static Component savePresetFromActiveMenu(ServerPlayer sp, ProgramPresetData store, @Nullable String presetName, @Nullable String presetDesc) {
        if (!ModCompat.isBiotechLoaded()) {
            return Component.translatable("message.biocomputer_maid_bridge.preset.err.biotech_not_installed");
        }
        return PresetMenuHolder.saveFromMenu(sp, store, presetName, presetDesc);
    }

    public static Component applyPresetToActiveMenu(ServerPlayer sp, ProgramPresetData store, @Nullable String presetName) {
        if (!ModCompat.isBiotechLoaded()) {
            return Component.translatable("message.biocomputer_maid_bridge.preset.err.biotech_not_installed");
        }
        return PresetMenuHolder.applyToMenu(sp, store, presetName);
    }

    // ==================== 内部懒加载隔离类 ====================

    private static final class OpsHolder {
        static void registerAll() {
            BridgeComputerOperations.registerAll();
        }

        static void clearForLevel(ResourceLocation dimId) {
            BridgeComputerOperations.clearOptionsForLevel(dimId);
        }

        static void clearAll() {
            BridgeComputerOperations.clearAllOptions();
        }

        static void flushPendingSchematicBuilds(MinecraftServer server) {
            BridgeComputerOperations.flushPendingSchematicBuilds(server);
        }
    }

    private static final class EntityHolder {
        static boolean isComputerBe(BlockEntity be) {
            return be instanceof ComputerBlockEntity;
        }

        @Nullable
        static BlockPos findPos(Level level, BlockPos clicked) {
            if (level.getBlockEntity(clicked) instanceof ComputerBlockEntity) return clicked;
            BlockPos below = clicked.below();
            if (level.getBlockEntity(below) instanceof ComputerBlockEntity) return below;
            return null;
        }
    }

    private static final class ProbeHolder {
        static ProbeView probe(MinecraftServer server, String compKey) {
            BiocomputerStateProbe.ProbeResult r = BiocomputerStateProbe.probe(server, compKey);
            return new ProbeView(r.state(), r.errorDetail(), r.loaded());
        }
    }

    private static final class AiHolder {
        static void clearBackups() {
            AiBiocomputerBridge.clearBackups();
        }

        static AiContextOutcome buildContext(ServerPlayer player, String key) {
            AiBiocomputerBridge.ContextResult r = AiBiocomputerBridge.buildContextSnapshot(player, key);
            return new AiContextOutcome(r.ok(), r.error(), r.contextJson());
        }

        static AiApplyOutcome applyProgram(ServerPlayer player, String key, String json, boolean autoRun) {
            AiBiocomputerBridge.ApplyResult r = AiBiocomputerBridge.applyProgram(player, key, json, autoRun);
            return new AiApplyOutcome(r.ok(), r.message(), r.hasBackup());
        }

        static AiApplyOutcome saveAsPreset(ServerPlayer player, String key, String name, String desc, String json) {
            AiBiocomputerBridge.ApplyResult r = AiBiocomputerBridge.saveAsPreset(player, key, name, desc, json);
            return new AiApplyOutcome(r.ok(), r.message(), r.hasBackup());
        }

        static AiApplyOutcome rollbackProgram(ServerPlayer player, String key) {
            AiBiocomputerBridge.ApplyResult r = AiBiocomputerBridge.rollbackProgram(player, key);
            return new AiApplyOutcome(r.ok(), r.message(), r.hasBackup());
        }
    }

    private static final class PresetMenuHolder {
        static Component saveFromMenu(ServerPlayer sp, ProgramPresetData store, @Nullable String presetName, @Nullable String presetDesc) {
            if (!(sp.containerMenu instanceof ComputerProgramMenu menu)) {
                return Component.translatable("message.biocomputer_maid_bridge.preset.err.not_in_program_menu_save");
            }
            ComputerProgram saved = menu.programState().saved();
            String json = ComputerProgramJson.toJson(saved);
            String cleanName = presetName == null ? "" : presetName.trim();
            if (cleanName.length() > 36) cleanName = cleanName.substring(0, 36);
            if (cleanName.isBlank()) {
                return Component.translatable("message.biocomputer_maid_bridge.preset.err.name_required");
            }
            if (json.length() > MAX_PRESET_JSON_LENGTH) {
                return Component.translatable("message.biocomputer_maid_bridge.preset.err.too_large");
            }
            if (store.isBuiltInName(cleanName)) {
                return Component.translatable("message.biocomputer_maid_bridge.preset.err.builtin_name_taken");
            }
            if (store.hasCustomPreset(cleanName)
                && !store.canModifyCustomPreset(cleanName, sp.getUUID(), sp.getGameProfile().getName(), sp.hasPermissions(2))) {
                return Component.translatable("message.biocomputer_maid_bridge.preset.err.owned_by_other");
            }
            if (!store.hasCustomPreset(cleanName) && store.customPresetCount() >= ProgramPresetData.MAX_CUSTOM_PRESETS) {
                return Component.translatable("message.biocomputer_maid_bridge.preset.err.limit_reached", ProgramPresetData.MAX_CUSTOM_PRESETS);
            }
            store.saveCustomPreset(cleanName, presetDesc, sp.getGameProfile().getName(), sp.getUUID(), json);
            BridgeSounds.playSuccess(sp);
            return Component.translatable("message.biocomputer_maid_bridge.preset.ok.saved", ProgramPresetData.displayNameComponent(cleanName));
        }

        static Component applyToMenu(ServerPlayer sp, ProgramPresetData store, @Nullable String presetName) {
            if (!(sp.containerMenu instanceof ComputerProgramMenu menu)) {
                return Component.translatable("message.biocomputer_maid_bridge.preset.err.not_in_program_menu_load");
            }
            ProgramPresetData.PresetEntry entry = store.findPreset(presetName);
            if (entry == null) {
                return Component.translatable(
                    "message.biocomputer_maid_bridge.preset.err.not_found",
                    ProgramPresetData.displayNameComponent(presetName == null ? "" : presetName)
                );
            }
            Optional<ComputerProgram> parsed = ComputerProgramJson.fromJson(entry.programJson());
            if (parsed.isEmpty()) {
                BiocomputerMaidBridge.LOGGER.warn(
                    "Failed to parse biocomputer program preset '{}' (builtIn={}, jsonLen={})",
                    entry.name(), entry.builtIn(), entry.programJson().length()
                );
                return Component.translatable("message.biocomputer_maid_bridge.preset.err.json_parse_failed");
            }
            ComputerProgram rebound = parsed.get().rebind(ComputerCatalog.server());
            ComputerProgramPacket.ProgramState st = menu.programState();
            ComputerBlockDefinition unavailable = rebound.firstUnavailable(st.libraries());
            if (!rebound.fits(st.blockLimit())) {
                return Component.translatable("message.biocomputer_maid_bridge.preset.err.block_limit", st.blockLimit());
            }
            if (unavailable != null) {
                BiocomputerMaidBridge.LOGGER.warn(
                    "Preset '{}' blocked by missing/unavailable block '{}' (missing={})",
                    entry.name(), unavailable.id(), unavailable.missing()
                );
                return unavailable.missing()
                    ? Component.translatable("message.biocomputer_maid_bridge.preset.err.unregistered_block", unavailable.id().toString())
                    : Component.translatable("message.biocomputer_maid_bridge.preset.err.missing_library", unavailable.id().getPath());
            }
            new ComputerProgramPacket(
                menu.containerId,
                ComputerProgramPacket.Action.SAVE,
                st.revision(),
                st.catalogRevision(),
                Optional.of(rebound)
            ).handle(sp);
            BridgeSounds.playSuccess(sp);
            return Component.translatable("message.biocomputer_maid_bridge.preset.ok.loaded", ProgramPresetData.displayNameComponent(entry.name()));
        }
    }
}
