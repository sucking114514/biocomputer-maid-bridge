package com.lingsan1225.maiddispatch.compat.biotech;

import com.lingsan1225.maiddispatch.client.ProgramPresetScreen;
import com.lingsan1225.maiddispatch.compat.ModCompat;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerBlockDefinition;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerCatalog;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerLibrary;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgram;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerProgramJson;
import com.nobodiiiii.createbiotech.content.biocomputing.client.ComputerScratchScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.client.event.ScreenEvent;
import org.jetbrains.annotations.Nullable;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Create: Biotech 客户端懒加载桥接类（仅在 {@link ModCompat#isBiotechLoaded()} 为 true 时调用）。
 */
public final class BiotechClientCompat {
    private BiotechClientCompat() {}

    public static void handleScreenInitPost(ScreenEvent.Init.Post event) {
        if (!ModCompat.isBiotechLoaded()) return;
        ScreenHookHolder.onInit(event);
    }

    public static boolean notifyPresetScreenUpdate(Component feedback) {
        if (!ModCompat.isBiotechLoaded()) return false;
        return PresetRefreshHolder.onUpdate(feedback);
    }

    /**
     * 客户端严格校验 AI 生成的能工智人积木 JSON。
     * @return null 表示通过；否则返回精确错误说明供自动回喂给 AI 自修复。
     */
    @Nullable
    public static String validateProgramClient(
        String programJson,
        JsonObject ctxObj,
        int blockLimit,
        Set<String> allowedOps,
        int rawOpCount
    ) {
        if (!ModCompat.isBiotechLoaded()) {
            return Component.translatable("gui.biocomputer_maid_bridge.ai.err_biotech_missing").getString();
        }
        return ProgramValidatorHolder.validate(programJson, ctxObj, blockLimit, allowedOps, rawOpCount);
    }

    private static final class ScreenHookHolder {
        static void onInit(ScreenEvent.Init.Post event) {
            if (!(event.getScreen() instanceof ComputerScratchScreen screen)) return;
            int btnW = 54;
            int btnH = 14;
            int guiRight = screen.getGuiLeft() + screen.getXSize();
            int x = Math.max(screen.getGuiLeft() + 80, guiRight - btnW - 8);
            int y = Math.max(4, screen.getGuiTop() + 4);
            Button presetBtn = Button.builder(
                Component.translatable("gui.biocomputer_maid_bridge.preset_btn"),
                b -> Minecraft.getInstance().setScreen(new ProgramPresetScreen(screen, screen.getMenu()))
            ).bounds(x, y, btnW, btnH).build();
            event.addListener(presetBtn);
        }
    }

    private static final class PresetRefreshHolder {
        static boolean onUpdate(Component feedback) {
            Minecraft mc = Minecraft.getInstance();
            if (mc.screen instanceof ProgramPresetScreen presetScreen) {
                presetScreen.onServerUpdate(feedback);
                return true;
            }
            return false;
        }
    }

    private static final class ProgramValidatorHolder {
        @Nullable
        static String validate(String programJson, JsonObject ctxObj, int blockLimit, Set<String> allowedOps, int rawOpCount) {
            ComputerLibrary.LibrarySet libSet = parseLibrarySet(ctxObj);
            Optional<ComputerProgram> parsed = ComputerProgramJson.fromJson(programJson);
            if (parsed.isEmpty()) {
                return Component.translatable("gui.biocomputer_maid_bridge.ai.err_biotech_parse").getString();
            }
            ComputerCatalog clientCatalog = ComputerCatalog.client();
            ComputerProgram prog = parsed.get();
            if (clientCatalog != null && !clientCatalog.categories().isEmpty()) {
                ComputerProgram rebound = prog.rebind(clientCatalog);
                if (!rebound.fits(blockLimit)) {
                    return Component.translatable("gui.biocomputer_maid_bridge.ai.err_biotech_limit_simplify", blockLimit).getString();
                }
                ComputerBlockDefinition unavail = rebound.firstUnavailable(libSet);
                if (unavail != null) {
                    return unavail.missing()
                        ? Component.translatable("gui.biocomputer_maid_bridge.ai.err_biotech_unknown_op", unavail.id().toString()).getString()
                        : Component.translatable("gui.biocomputer_maid_bridge.ai.err_biotech_locked_op", unavail.id().toString()).getString();
                }
                if (rebound.hasEmptyInputs()) {
                    return Component.translatable("gui.biocomputer_maid_bridge.ai.err_biotech_empty_inputs").getString();
                }
                int parsedOpCount = countOpNodes(JsonParser.parseString(ComputerProgramJson.toJson(rebound)));
                if (parsedOpCount < rawOpCount) {
                    return Component.translatable("gui.biocomputer_maid_bridge.ai.err_biotech_dropped_nodes", rawOpCount, parsedOpCount).getString();
                }
                return null;
            }
            if (!prog.fits(blockLimit)) {
                return Component.translatable("gui.biocomputer_maid_bridge.ai.err_biotech_limit", blockLimit).getString();
            }
            if (!allowedOps.isEmpty()) {
                String badOp = findDisallowedOp(JsonParser.parseString(programJson), allowedOps);
                if (badOp != null) {
                    return Component.translatable("gui.biocomputer_maid_bridge.ai.err_biotech_disallowed_op", badOp).getString();
                }
            }
            return null;
        }

        private static ComputerLibrary.LibrarySet parseLibrarySet(JsonObject ctxObj) {
            if (!ctxObj.has("libraries") || !ctxObj.get("libraries").isJsonArray()) {
                return ComputerLibrary.LibrarySet.CORE_ONLY;
            }
            Set<ResourceLocation> ids = new HashSet<>();
            for (JsonElement el : ctxObj.getAsJsonArray("libraries")) {
                String s = el.getAsString();
                if ("ALL".equalsIgnoreCase(s)) {
                    return ComputerLibrary.LibrarySet.ALL;
                }
                ResourceLocation rl = ResourceLocation.tryParse(s);
                if (rl != null) ids.add(rl);
            }
            return new ComputerLibrary.LibrarySet(false, ids);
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

        @Nullable
        private static String findDisallowedOp(JsonElement el, Set<String> allowedOps) {
            if (el == null || el.isJsonNull()) return null;
            if (el.isJsonArray()) {
                for (JsonElement child : el.getAsJsonArray()) {
                    String bad = findDisallowedOp(child, allowedOps);
                    if (bad != null) return bad;
                }
            } else if (el.isJsonObject()) {
                JsonObject obj = el.getAsJsonObject();
                if (obj.has("op") && obj.get("op").isJsonPrimitive()) {
                    String op = obj.get("op").getAsString();
                    if (!allowedOps.contains(op)) return op;
                }
                for (var e : obj.entrySet()) {
                    String bad = findDisallowedOp(e.getValue(), allowedOps);
                    if (bad != null) return bad;
                }
            }
            return null;
        }
    }
}
