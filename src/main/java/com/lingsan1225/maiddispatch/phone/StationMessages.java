package com.lingsan1225.maiddispatch.phone;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * 面向玩家的共享消息与发送者标签构造工具（端侧安全，严禁引入客户端专用类）：
 * - 统一以 {@link Component#translatable} 构造发送者标签，并嵌套 {@link StationNames#displayComponent(String)}，
 *   确保默认休息站名与所有通知文案均随客户端语言实时本地化；
 * - 提供公共组件列表连接、明细摘要与能工智人运行错误映射工具，供各服务端模块复用。
 */
public final class StationMessages {
    private StationMessages() {}

    // ==================== 公共发送者标签 ====================

    public static MutableComponent stationSender(@Nullable String stationName) {
        return Component.translatable(
            "message.biocomputer_maid_bridge.sender.station",
            StationNames.displayComponent(stationName)
        );
    }

    public static MutableComponent stationWorkspaceSender(@Nullable String stationName) {
        return Component.translatable(
            "message.biocomputer_maid_bridge.workspace.sender_workspace",
            StationNames.displayComponent(stationName)
        );
    }

    public static MutableComponent stationArmoryAuditSender(@Nullable String stationName) {
        return Component.translatable(
            "message.biocomputer_maid_bridge.sender.armory_audit",
            StationNames.displayComponent(stationName)
        );
    }

    public static MutableComponent stationMiningSender(@Nullable String stationName) {
        return Component.translatable(
            "message.biocomputer_maid_bridge.sender.mining_alert",
            StationNames.displayComponent(stationName)
        );
    }

    public static MutableComponent stationCombatSender(@Nullable String stationName) {
        return Component.translatable(
            "message.biocomputer_maid_bridge.sender.combat_protect",
            StationNames.displayComponent(stationName)
        );
    }

    public static MutableComponent courierSender(@Nullable String stationName) {
        return Component.translatable(
            "message.biocomputer_maid_bridge.sender.courier",
            StationNames.displayComponent(stationName)
        );
    }

    public static MutableComponent directStationSender() {
        return Component.translatable("message.biocomputer_maid_bridge.sender.direct_station");
    }

    public static MutableComponent biocomputerSender() {
        return Component.translatable("message.biocomputer_maid_bridge.sender.biocomputer");
    }

    public static MutableComponent aiCoderSender() {
        return Component.translatable("gui.biocomputer_maid_bridge.ai.sender_coder");
    }

    // ==================== 公共组件格式化辅助 ====================

    public static MutableComponent joinComponents(List<? extends Component> items, Component separator) {
        MutableComponent out = Component.empty();
        if (items == null || items.isEmpty()) return out;
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                out.append(separator.copy());
            }
            out.append(items.get(i));
        }
        return out;
    }

    public static MutableComponent joinList(List<? extends Component> items) {
        return joinComponents(items, Component.translatable("message.biocomputer_maid_bridge.list_sep"));
    }

    public static MutableComponent joinSummary(List<? extends Component> details, int maxItems) {
        if (details == null || details.isEmpty()) return Component.empty();
        int limit = Math.max(1, maxItems);
        if (details.size() <= limit) {
            return joinList(details);
        }
        MutableComponent head = joinList(details.subList(0, limit));
        return Component.translatable("message.biocomputer_maid_bridge.list_more", head, details.size());
    }

    public static MutableComponent maidDetailEntry(Component maidName, Component detail) {
        return Component.translatable("message.biocomputer_maid_bridge.maid_detail_entry", maidName, detail);
    }

    public static MutableComponent biocomputerErrorDetailComponent(@Nullable String rawDetail) {
        if (rawDetail == null || rawDetail.isBlank()) {
            return Component.translatable("message.biocomputer_maid_bridge.biocomputer.err.generic");
        }
        return switch (rawDetail.trim()) {
            case "单刻执行超限" -> Component.translatable("message.biocomputer_maid_bridge.biocomputer.err.execution_limit");
            case "缺少支持库" -> Component.translatable("message.biocomputer_maid_bridge.biocomputer.err.library_locked");
            case "缺少积木" -> Component.translatable("message.biocomputer_maid_bridge.biocomputer.err.missing_block");
            case "积木定义变更" -> Component.translatable("message.biocomputer_maid_bridge.biocomputer.err.definition_changed");
            case "调用栈超限" -> Component.translatable("message.biocomputer_maid_bridge.biocomputer.err.stack_limit");
            case "变量数超限" -> Component.translatable("message.biocomputer_maid_bridge.biocomputer.err.variable_limit");
            case "集合超限" -> Component.translatable("message.biocomputer_maid_bridge.biocomputer.err.collection_limit");
            case "变量为空" -> Component.translatable("message.biocomputer_maid_bridge.biocomputer.err.empty_variable");
            case "运行异常", "程序运行异常" -> Component.translatable("message.biocomputer_maid_bridge.biocomputer.err.generic");
            default -> Component.literal(rawDetail.trim());
        };
    }

    // ==================== 工作区操作提示 ====================

    public static MutableComponent workspaceStationUnloaded() {
        return Component.translatable("message.biocomputer_maid_bridge.workspace.station_unloaded");
    }

    public static MutableComponent workspaceIncompleteSelection() {
        return Component.translatable("message.biocomputer_maid_bridge.workspace.incomplete_selection");
    }

    public static MutableComponent workspaceDimensionMismatch() {
        return Component.translatable("message.biocomputer_maid_bridge.workspace.dimension_mismatch");
    }

    public static MutableComponent workspaceNoPermission() {
        return Component.translatable("message.biocomputer_maid_bridge.workspace.no_permission");
    }

    public static MutableComponent workspaceBoxAdded(
        int sizeX,
        int sizeY,
        int sizeZ,
        int boxCount,
        int maxBoxes,
        long unionVolume,
        long maxVolume
    ) {
        return Component.translatable(
            "message.biocomputer_maid_bridge.workspace.box_added",
            sizeX, sizeY, sizeZ, boxCount, maxBoxes, unionVolume, maxVolume
        );
    }

    public static MutableComponent workspaceMaxBoxes(int maxBoxes) {
        return Component.translatable("message.biocomputer_maid_bridge.workspace.max_boxes", maxBoxes);
    }

    public static MutableComponent workspaceTooFar(int maxDistance) {
        return Component.translatable("message.biocomputer_maid_bridge.workspace.too_far", maxDistance);
    }

    public static MutableComponent workspaceVolumeExceeded(long maxVolume) {
        return Component.translatable("message.biocomputer_maid_bridge.workspace.volume_exceeded", maxVolume);
    }

    public static MutableComponent workspaceInvalidBox() {
        return Component.translatable("message.biocomputer_maid_bridge.workspace.invalid_box");
    }

    public static MutableComponent workspaceBoxUndone(int remainingBoxes, long unionVolume) {
        return Component.translatable(
            "message.biocomputer_maid_bridge.workspace.box_undone",
            remainingBoxes, unionVolume
        );
    }

    public static MutableComponent workspaceNoneToUndo() {
        return Component.translatable("message.biocomputer_maid_bridge.workspace.none_to_undo");
    }

    public static MutableComponent workspaceAllCleared() {
        return Component.translatable("message.biocomputer_maid_bridge.workspace.all_cleared");
    }

    public static MutableComponent workspaceAlreadyEmpty() {
        return Component.translatable("message.biocomputer_maid_bridge.workspace.already_empty");
    }

    public static MutableComponent workspaceBoxRemoved(int oneBasedIndex, int remainingBoxes, long unionVolume) {
        return Component.translatable(
            "message.biocomputer_maid_bridge.workspace.box_removed",
            oneBasedIndex, remainingBoxes, unionVolume
        );
    }
}
