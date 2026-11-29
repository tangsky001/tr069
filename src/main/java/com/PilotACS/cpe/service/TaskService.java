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
import com.PilotACS.cpe.server.DeliveryWaiter;
import com.PilotACS.cpe.server.TaskWaitRegistry;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.log.Logs;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;

/** 任务编排入口：前端下发 → cpe_task 落库 → 设备在线即执行（离线经 Redis 派发队列唤醒） */
@Service
@RequiredArgsConstructor
public class TaskService {

    /** 同步等待名额上限（下发线程池并行后每个线程都占一个名额） */
    private static final int MAX_WAITERS = 128;

    private final CpeStore store;
    private final CwmpService cwmpService;
    private final TaskPlanner planner;
    private final RedisTaskQueue redisTaskQueue;
    private final TaskDispatcher taskDispatcher;
    private final CpeProperties props;
    private final DeliveryWaiter deliveryWaiter;
    private final TaskWaitRegistry taskWaitRegistry;
    private final Semaphore waitPermits = new Semaphore(MAX_WAITERS);

    /** 重发等于二次执行的类型 */
    private static final java.util.Set<String> IDEMPOTENT_TYPES =
            java.util.Set.of(TaskPlanner.TYPE_REBOOT, TaskPlanner.TYPE_FACTORY_RESET);

    /** 建任务 */
    public long createTask(String sn, String type, Map<String, Object> params, String createdBy) {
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
            long id = store.insertTask(sn, type, params == null ? Map.of() : params, createdBy);
            try {
                enqueueOrWake(sn, id, type);
            } catch (RuntimeException e) {
                // 坏任务快速失败：组装/校验抛异常时立即标 fail 终结任务（原先任务永久卡 queued）
                store.updateTask(id, "fail", "0", "任务组装校验失败: " + e.getMessage(), null);
                taskWaitRegistry.signalDone(id);
                throw e;
            }
            return id;
        } finally {
            lock.unlock();
        }
    }

    /**
     * master awaitSession 口径：下发整包前先确认设备有一跳在线（挂起跳或活会话）。
     * 没有就先发 CR 唤醒并短等建链，再提交指令——避免"提交指令与发连接请求并行，
     * 会话还没建立指令就进了队列，只能干等下一次周期上报（十几分钟）"。
     * 等不到也按原样下发（指令落 cpe_task，设备下一跳空 POST 会无条件装载）。
     */
    public void awaitSession(String sn) {
        if (deliveryWaiter.hasPendingHop(sn)) {
            return;
        }
        CwmpSession session = cwmpService.findSessionBySn(sn);
        if (session != null && !session.isEnded()) {
            return;
        }
        taskDispatcher.wakeNow(sn, 0);
        long deadline = System.currentTimeMillis() + 8_000L;
        while (System.currentTimeMillis() < deadline) {
            if (deliveryWaiter.hasPendingHop(sn)) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        Logs.warn(Logs.Module.CPE_PUSH, "下发前等设备建链超时，指令落库等设备下一跳装载",
                "sn", sn, "等待ms", 8000);
    }

    /** 会话活着则入队执行并唤醒挂起跳，否则入 Redis 派发队列反踢唤醒 */
    private void enqueueOrWake(String sn, long id, String type) {
        CwmpSession session = cwmpService.findSessionBySn(sn);
        if (session != null && !session.isEnded()) {
            var lock = cwmpService.lockFor(sn);
            lock.lock();
            try {
                session = cwmpService.findSessionBySn(sn);
                if (session != null && !session.isEnded()) {
                    Map<String, Object> row = store.getTask(id);
                    String root = BusinessPaths.detectRoot(session.getData(), props.getDefaultRootNode());
                    TaskRun run = planner.build(row, session.getData(), root, session.getModelParams());
                    session.getQueue().add(run);
                    Logs.info(Logs.Module.CPE_PUSH, "任务入会话队列", "sn", sn, "任务", id, "类型", type);
                    // master signal 口径：立刻唤醒设备挂起的那一跳空 POST，同跳下发（毫秒级）
                    deliveryWaiter.signal(sn);
                    return;
                }
            } finally {
                lock.unlock();
            }
        }
        // 离线/无会话：等设备下次 Inform 时装载；入 Redis 派发队列触发反向连接唤醒
        boolean queued = redisTaskQueue.enqueue(sn, id);
        if (!queued) {
            taskDispatcher.wakeNow(sn, id);
        }
        deliveryWaiter.signal(sn);
        Logs.info(Logs.Module.CPE_PUSH, "任务排队等待设备上线", "sn", sn, "任务", id, "类型", type,
                "挂起跳", deliveryWaiter.hasPendingHop(sn));
    }

    /** 事件驱动等任务完成：终态瞬间唤醒（500ms 兜底轮询防漏信号） */
    public Map<String, Object> awaitTask(long taskId, int timeoutSeconds) {
        if (!waitPermits.tryAcquire()) {
            Logs.warn(Logs.Module.CPE_PUSH, "任务同步等待名额已满，直接返回当前状态", "任务", taskId);
            return store.getTask(taskId);
        }
        CompletableFuture<Void> signal = taskWaitRegistry.register(taskId);
        try {
            long deadline = System.currentTimeMillis() + Math.max(1, timeoutSeconds) * 1000L;
            while (System.currentTimeMillis() < deadline) {
                Map<String, Object> task = store.getTask(taskId);
                if (task == null) {
                    return null;
                }
                String status = str(task.get("status"));
                if ("success".equals(status) || "fail".equals(status)) {
                    return task;
                }
                // 任务终态瞬间 signalDone 唤醒；超时兜底轮询防漏信号
                taskWaitRegistry.awaitSignal(signal, 500);
            }
            return store.getTask(taskId);
        } finally {
            taskWaitRegistry.unregister(taskId, signal);
            waitPermits.release();
        }
    }

    /**
     * 复用已有任务后补一次唤醒：任务在库里但可能还没进会话队列/派发队列，
     * 会话活着就踢一跳，离线就走 Redis 派发队列反踢。
     */
    public void wakeIfIdle(String sn, long taskId) {
        if (sn == null || sn.isBlank() || taskId <= 0) {
            return;
        }
        CwmpSession session = cwmpService.findSessionBySn(sn);
        if (session != null && !session.isEnded()) {
            deliveryWaiter.signal(sn);
            return;
        }
        boolean queued = redisTaskQueue.enqueue(sn, taskId);
        if (!queued) {
            taskDispatcher.wakeNow(sn, taskId);
        }
    }

    /**
     * 撤销还在排队的任务（同步等待超时收口用）：
     * 正在执行的（session.current）不动，只摘会话队列里排队的，再落库标 fail(cancel) 并唤醒等待方。
     */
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
                session.getQueue().removeIf(r -> r.getTaskId() == taskId);
            }
            boolean cancelled = store.cancelQueuedTask(taskId, reason);
            if (cancelled) {
                taskWaitRegistry.signalDone(taskId);
                Logs.info(Logs.Module.CPE_PUSH, "排队任务已撤销", "sn", sn, "任务", taskId, "原因", reason);
            }
            return cancelled;
        } finally {
            lock.unlock();
        }
    }

    /** 任务结果 JSON → Map */
    public Map<String, Object> resultOf(Map<String, Object> task) {
        Object rc = task.get("result_content");
        if (rc instanceof String s && !s.isBlank()) {
            try {
                return new com.fasterxml.jackson.databind.ObjectMapper().readValue(s, Map.class);
            } catch (Exception ignore) {
            }
        }
        return new LinkedHashMap<>();
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
