package com.lingsan1225.maiddispatch.data;

import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 能工智人派单生命周期追踪器：
 * 支撑「上一次派单已完成」与「上一次派单结果」传感积木，
 * 自动兼容单女仆派单与多女仆蓝图协建（等全部参建女仆完工才判定批次完成）。
 */
public final class OrderTracker {
    public static final String STATUS_IDLE = "空闲";
    public static final String STATUS_RUNNING = "进行中";
    public static final String STATUS_DONE = "完成";
    public static final String STATUS_FAILED = "失败";
    public static final String STATUS_RECALLED = "召回";

    private static final class BatchState {
        int remainingWorkers;
        String outcome = STATUS_RUNNING;
        boolean anyFailed = false;
        boolean anyRecalled = false;

        BatchState(int workers) {
            this.remainingWorkers = Math.max(1, workers);
        }
    }

    private static final Map<String, UUID> LAST_BATCH_BY_COMPUTER = new ConcurrentHashMap<>();
    private static final Map<UUID, BatchState> BATCHES = new ConcurrentHashMap<>();

    private OrderTracker() {}

    public static UUID startBatch(@Nullable String computerKey, int workerCount) {
        UUID batchId = UUID.randomUUID();
        BATCHES.put(batchId, new BatchState(workerCount));
        if (computerKey != null && !computerKey.isBlank()) {
            LAST_BATCH_BY_COMPUTER.put(computerKey, batchId);
        }
        // 防止长期运行内存膨胀
        if (BATCHES.size() > 512) {
            BATCHES.entrySet().removeIf(e -> e.getValue().remainingWorkers <= 0 && !LAST_BATCH_BY_COMPUTER.containsValue(e.getKey()));
        }
        return batchId;
    }

    public static void addWorkerToBatch(@Nullable UUID batchId) {
        if (batchId == null) return;
        BatchState st = BATCHES.get(batchId);
        if (st != null && st.remainingWorkers > 0) {
            synchronized (st) {
                st.remainingWorkers++;
            }
        }
    }

    public static void markWorkerDone(@Nullable UUID batchId, String workerOutcome) {
        if (batchId == null) return;
        BatchState st = BATCHES.get(batchId);
        if (st == null) return;
        synchronized (st) {
            if (STATUS_FAILED.equals(workerOutcome)) st.anyFailed = true;
            if (STATUS_RECALLED.equals(workerOutcome)) st.anyRecalled = true;
            st.remainingWorkers = Math.max(0, st.remainingWorkers - 1);
            if (st.remainingWorkers <= 0) {
                if (st.anyRecalled) {
                    st.outcome = STATUS_RECALLED;
                } else if (st.anyFailed) {
                    st.outcome = STATUS_FAILED;
                } else {
                    st.outcome = STATUS_DONE;
                }
            }
        }
    }

    public static boolean isBatchDone(@Nullable UUID batchId) {
        if (batchId == null) return true;
        BatchState st = BATCHES.get(batchId);
        return st == null || st.remainingWorkers <= 0;
    }

    public static String getBatchOutcome(@Nullable UUID batchId) {
        if (batchId == null) return STATUS_DONE;
        BatchState st = BATCHES.get(batchId);
        if (st == null) return STATUS_DONE;
        return st.remainingWorkers > 0 ? STATUS_RUNNING : st.outcome;
    }

    public static boolean isLastOrderDone(String computerKey) {
        UUID batchId = LAST_BATCH_BY_COMPUTER.get(computerKey);
        if (batchId == null) return true;
        BatchState st = BATCHES.get(batchId);
        return st == null || st.remainingWorkers <= 0;
    }

    public static String getLastOrderStatus(String computerKey) {
        UUID batchId = LAST_BATCH_BY_COMPUTER.get(computerKey);
        if (batchId == null) return STATUS_IDLE;
        BatchState st = BATCHES.get(batchId);
        if (st == null) return STATUS_IDLE;
        return st.remainingWorkers > 0 ? STATUS_RUNNING : st.outcome;
    }

    public static void clearAll() {
        LAST_BATCH_BY_COMPUTER.clear();
        BATCHES.clear();
    }
}
