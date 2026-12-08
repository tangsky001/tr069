/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.TaskRun;
import com.PilotACS.cpe.redis.RedisTaskQueue;
import com.PilotACS.cpe.rpc.TaskPlanner;
import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.log.Logs;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;

/** 任务编排入口：前端下发 → cpe_task 落库 → 设备在线即执行（离线经 Redis 派发队列唤醒） */
@Service
@RequiredArgsConstructor
public class TaskService {

    /** 同步等待名额上限（支撑 50~200+ 台并发整包/工单编排与回读等待，避免满额提前返回导致误判超时撤单） */
    private static final int MAX_WAITERS = 512;
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private final CpeStore store;
    private final CwmpService cwmpService;
    private final TaskPlanner planner;
    private final RedisTaskQueue redisTaskQueue;
    private final TaskDispatcher taskDispatcher;
    private final TaskWaitRegistry waitRegistry;
    private final CpeProperties props;
    private final Semaphore waitPermits = new Semaphore(MAX_WAITERS);

    public enum WaitOutcome { TERMINAL, TIMEOUT, CAPACITY_REJECTED, INTERRUPTED }

    public record WaitResult(WaitOutcome outcome, Map<String, Object> task) { }

    /** 重发等于二次执行的类型 */
    private static final java.util.Set<String> IDEMPOTENT_TYPES =
            java.util.Set.of(TaskPlanner.TYPE_REBOOT, TaskPlanner.TYPE_FACTORY_RESET);

    /** 建任务（仅入在线会话队列时持 per-SN 锁，离线校验与唤醒放到锁外避免阻塞 CWMP 线程） */
    public long createTask(String sn, String type, Map<String, Object> params, String createdBy) {
        long id;
        boolean enqueuedInSession = false;
        var lock = cwmpService.lockFor(sn);
        lock.lock();
        try {
            if (IDEMPOTENT_TYPES.contains(type)) {
                long existing = store.findActiveTaskId(sn, type);
                if (existing > 0) {
                    Logs.info(Logs.Module.CPE_PUSH, "同类任务执行中，复用不重复建单", "sn", sn, "类型", type, "任务", existing);
                    return existing;
                }
            }
            id = store.insertTask(sn, type, params == null ? Map.of() : params, createdBy);
            CwmpSession session = cwmpService.findSessionBySn(sn);
            if (session != null && !session.isEnded()) {
                try {
                    Map<String, Object> row = store.getTask(id);
                    String root = BusinessPaths.detectRoot(session.getData(), props.getDefaultRootNode());
                    TaskRun run = planner.build(row, session.getData(), root, session.getModelParams());
                    session.getQueue().add(run);
                    session.signalWork();
                    enqueuedInSession = true;
                    Logs.info(Logs.Module.CPE_PUSH, "任务入会话队列", "sn", sn, "任务", id, "类型", type);
                } catch (RuntimeException e) {
                    store.updateTask(id, "fail", "0", "任务组装校验失败: " + e.getMessage(), null);
                    waitRegistry.signalDone(id);
                    throw e;
                }
            }
        } finally {
            lock.unlock();
        }
        if (!enqueuedInSession) {
            try {
                // 离线/无会话：锁外校验任务可正常组装后入 Redis 派发队列触发反向连接唤醒
                // 对自包含显式 RPC（GPV 非续跑、显式 path 的 GPN、AddObject/DeleteObject/Reboot/FactoryReset/Download/Custom 等）
                // 无需从 Redis/SQLite 全量反序列化参数树，直接以空树完成同等严格的参数校验
                Map<String, Object> row = store.getTask(id);
                com.PilotACS.cpe.model.DeviceData offlineData = new com.PilotACS.cpe.model.DeviceData();
                if (needsOfflineDeviceTree(type, params)) {
                    offlineData.loadAll(store.loadParams(sn));
                }
                String root = BusinessPaths.detectRoot(offlineData, props.getDefaultRootNode());
                planner.build(row, offlineData, root, null);

                boolean queued = redisTaskQueue.enqueue(sn, id);
                if (!queued) {
                    taskDispatcher.wakeNow(sn, id);
                }
                Logs.info(Logs.Module.CPE_PUSH, "任务排队等待设备上线", "sn", sn, "任务", id, "类型", type);
            } catch (RuntimeException e) {
                store.updateTask(id, "fail", "0", "任务组装校验失败: " + e.getMessage(), null);
                waitRegistry.signalDone(id);
                throw e;
            }
        }
        return id;
    }

    private static boolean needsOfflineDeviceTree(String type, Map<String, Object> params) {
        if (type == null) {
            return true;
        }
        Map<String, Object> p = params == null ? Map.of() : params;
        return switch (type) {
            case TaskPlanner.TYPE_ADD, TaskPlanner.TYPE_DEL, TaskPlanner.TYPE_REBOOT,
                 TaskPlanner.TYPE_FACTORY_RESET, TaskPlanner.TYPE_DOWNLOAD,
                 TaskPlanner.TYPE_METHODS, TaskPlanner.TYPE_CUSTOM -> false;
            case TaskPlanner.TYPE_GPV -> Boolean.TRUE.equals(p.get("resume"));
            case TaskPlanner.TYPE_GPN -> {
                Object path = p.get("path");
                if (path == null) path = p.get("ParameterPath");
                if (path == null) path = p.get("parameterPath");
                yield path == null || String.valueOf(path).isBlank();
            }
            default -> true;
        };
    }

    /** 对离线/无活跃会话设备的既有排队任务补发一次反向唤醒（防止复用旧 queued 任务时静默空等） */
    public void wakeIfIdle(String sn, long taskId) {
        if (sn == null || sn.isBlank() || taskId <= 0) {
            return;
        }
        CwmpSession session = cwmpService.findSessionBySn(sn);
        if (session != null && !session.isEnded()) {
            session.signalWork();
            return;
        }
        boolean queued = redisTaskQueue.enqueue(sn, taskId);
        if (!queued) {
            taskDispatcher.wakeNow(sn, taskId);
        }
    }

    /** CAS 撤销仍在排队中的任务并从活跃会话队列摘除（防止编排超时后无人监督执行） */
    public boolean cancelQueuedTask(long taskId, String sn, String reason) {
        if (taskId <= 0 || sn == null || sn.isBlank()) {
            return false;
        }
        var lock = cwmpService.lockFor(sn);
        lock.lock();
        try {
            CwmpSession session = cwmpService.findSessionBySn(sn);
            if (session != null && !session.isEnded()) {
                if (session.getCurrent() != null && session.getCurrent().getTaskId() == taskId) {
                    return false;
                }
            }
            boolean cancelled = store.cancelQueuedTask(taskId, reason);
            if (cancelled) {
                if (session != null && !session.isEnded()) {
                    session.getQueue().removeIf(r -> r.getTaskId() == taskId);
                }
                waitRegistry.signalDone(taskId);
                Logs.info(Logs.Module.CPE_PUSH, "排队任务已撤销", "sn", sn, "任务", taskId, "原因", reason);
            }
            return cancelled;
        } finally {
            lock.unlock();
        }
    }

    /** 等待任务完成（事件信号 + 兜底轮询，毫秒级响应；名额满时快速返回当前行避免打满 Tomcat 线程池） */
    public Map<String, Object> awaitTask(long taskId, int timeoutSeconds) {
        WaitResult result = awaitTerminal(taskId, Duration.ofSeconds(Math.max(1, timeoutSeconds)));
        return result.outcome() == WaitOutcome.TERMINAL ? result.task() : store.getTask(taskId);
    }

    public WaitResult awaitTerminal(long taskId, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        if (!waitPermits.tryAcquire()) {
            Logs.warn(Logs.Module.CPE_PUSH, "任务同步等待名额已满", "任务", taskId);
            return new WaitResult(WaitOutcome.CAPACITY_REJECTED, store.getTaskStatus(taskId));
        }
        java.util.concurrent.CompletableFuture<Void> signal = waitRegistry.register(taskId);
        try {
            while (System.nanoTime() < deadline && !Thread.currentThread().isInterrupted()) {
                Map<String, Object> task = store.getTaskStatus(taskId);
                if (task == null) {
                    return new WaitResult(WaitOutcome.TIMEOUT, null);
                }
                String status = str(task.get("status"));
                if ("success".equals(status) || "fail".equals(status)) {
                    return new WaitResult(WaitOutcome.TERMINAL, store.getTask(taskId));
                }
                long remain = (deadline - System.nanoTime()) / 1_000_000;
                if (remain <= 0) {
                    break;
                }
                waitRegistry.awaitSignal(signal, Math.min(500L, remain));
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                if (signal.isDone()) {
                    waitRegistry.unregister(taskId, signal);
                    signal = waitRegistry.register(taskId);
                }
            }
            return new WaitResult(Thread.currentThread().isInterrupted()
                    ? WaitOutcome.INTERRUPTED : WaitOutcome.TIMEOUT, store.getTaskStatus(taskId));
        } finally {
            waitRegistry.unregister(taskId, signal);
            waitPermits.release();
        }
    }

    /** 任务结果 JSON → Map */
    @SuppressWarnings("unchecked")
    public Map<String, Object> resultOf(Map<String, Object> task) {
        Object rc = task.get("result_content");
        if (rc instanceof String s && !s.isBlank()) {
            try {
                return JSON.readValue(s, Map.class);
            } catch (Exception ignore) {
            }
        }
        return new LinkedHashMap<>();
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
