package com.lingsan1225.maiddispatch.biocomputing;

import com.nobodiiiii.createbiotech.content.biocomputing.ComputerBlockEntity;
import com.nobodiiiii.createbiotech.content.biocomputing.ComputerRuntime;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;

/**
 * 零 Mixin 能工智人实时运行状态探针：
 * 直接查询已加载区块内的 ComputerBlockEntity 与其 ComputerNetwork/ComputerRuntime.Snapshot，
 * 精确区分「运行中（running） / 出错了（error） / 已关机（stopped）」三态。
 */
public final class BiocomputerStateProbe {
    public static final String STATE_RUNNING = "running";
    public static final String STATE_ERROR = "error";
    public static final String STATE_STOPPED = "stopped";

    public record ProbeResult(String state, String errorDetail, boolean loaded) {}

    @Nullable
    private static final Method BE_NETWORK_METHOD;
    @Nullable
    private static final Method BE_SHOWING_ERROR_METHOD;
    @Nullable
    private static final Method NET_RUNNING_METHOD;
    @Nullable
    private static final Method NET_SNAPSHOT_METHOD;

    static {
        Method mNet = null;
        Method mShowErr = null;
        Method mRunning = null;
        Method mSnap = null;
        try {
            mNet = ComputerBlockEntity.class.getDeclaredMethod("network");
            mNet.setAccessible(true);
            mShowErr = ComputerBlockEntity.class.getDeclaredMethod("showingOutputError");
            mShowErr.setAccessible(true);
            Class<?> netCls = Class.forName("com.nobodiiiii.createbiotech.content.biocomputing.ComputerNetwork");
            mRunning = netCls.getDeclaredMethod("running");
            mRunning.setAccessible(true);
            mSnap = netCls.getDeclaredMethod("snapshot");
            mSnap.setAccessible(true);
        } catch (Throwable ignored) {}
        BE_NETWORK_METHOD = mNet;
        BE_SHOWING_ERROR_METHOD = mShowErr;
        NET_RUNNING_METHOD = mRunning;
        NET_SNAPSHOT_METHOD = mSnap;
    }

    private BiocomputerStateProbe() {}

    /**
     * 按 compKey ("minecraft:overworld@posLong") 实时探测对应能工智人的状态。
     */
    public static ProbeResult probe(MinecraftServer server, String compKey) {
        if (server == null || compKey == null) {
            return new ProbeResult(STATE_STOPPED, "", false);
        }
        int at = compKey.indexOf('@');
        if (at <= 0 || at >= compKey.length() - 1) {
            return new ProbeResult(STATE_STOPPED, "", false);
        }
        ResourceLocation dimId = ResourceLocation.tryParse(compKey.substring(0, at));
        if (dimId == null) {
            return new ProbeResult(STATE_STOPPED, "", false);
        }
        long posLong;
        try {
            posLong = Long.parseLong(compKey.substring(at + 1));
        } catch (NumberFormatException e) {
            return new ProbeResult(STATE_STOPPED, "", false);
        }
        ServerLevel level = server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
        if (level == null) {
            return new ProbeResult(STATE_STOPPED, "", false);
        }
        BlockPos pos = BlockPos.of(posLong);
        if (!level.isLoaded(pos)) {
            return new ProbeResult(STATE_STOPPED, "", false);
        }
        if (!(level.getBlockEntity(pos) instanceof ComputerBlockEntity cbe)) {
            return new ProbeResult(STATE_STOPPED, "", true);
        }
        return probeBlockEntity(cbe);
    }

    public static ProbeResult probeBlockEntity(ComputerBlockEntity cbe) {
        if (BE_NETWORK_METHOD == null || NET_RUNNING_METHOD == null || NET_SNAPSHOT_METHOD == null) {
            return new ProbeResult(STATE_STOPPED, "", false);
        }
        try {
            Object net = BE_NETWORK_METHOD.invoke(cbe);
            if (net == null) {
                return new ProbeResult(STATE_STOPPED, "", true);
            }
            boolean running = Boolean.TRUE.equals(NET_RUNNING_METHOD.invoke(net));
            Object snapObj = NET_SNAPSHOT_METHOD.invoke(net);
            ComputerRuntime.Snapshot snap = (snapObj instanceof ComputerRuntime.Snapshot s) ? s : null;
            boolean showingErr = BE_SHOWING_ERROR_METHOD != null
                && Boolean.TRUE.equals(BE_SHOWING_ERROR_METHOD.invoke(cbe));

            if (running || (snap != null && snap.status() == ComputerRuntime.Status.RUNNING)) {
                return new ProbeResult(STATE_RUNNING, "", true);
            }
            if ((snap != null && snap.status().isError()) || showingErr) {
                String detail = snap != null ? describeStatus(snap.status()) : "程序运行异常";
                return new ProbeResult(STATE_ERROR, detail, true);
            }
            return new ProbeResult(STATE_STOPPED, "", true);
        } catch (Throwable ignored) {
            return new ProbeResult(STATE_STOPPED, "", false);
        }
    }

    private static String describeStatus(ComputerRuntime.Status status) {
        if (status == null) return "运行异常";
        return switch (status) {
            case EXECUTION_LIMIT -> "单刻执行超限";
            case LIBRARY_LOCKED -> "缺少支持库";
            case MISSING_BLOCK -> "缺少积木";
            case DEFINITION_CHANGED -> "积木定义变更";
            case STACK_LIMIT -> "调用栈超限";
            case VARIABLE_LIMIT -> "变量数超限";
            case COLLECTION_LIMIT -> "集合超限";
            case EMPTY_VARIABLE -> "变量为空";
            default -> "运行异常";
        };
    }
}
