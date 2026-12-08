/**
 * @author: tangsky001
 * @date:   2026年11月19日
 *
 */

package com.PilotACS.cpe.redis;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.service.ConnectionRequestService.KickResult;
import com.PilotACS.common.log.Logs;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 任务派发通知队列 tr069:queue:rpc（可靠队列）。
 * <p>
 * 入队 LPUSH 后即时唤醒异步单飞消费（毫秒级延迟，500ms 定时扫描作可靠兜底），
 * 消费 RPOPLPUSH 到处理中队列，处理成功后 LREM 确认；
 * 失败有限次重试，进程重启时把处理中队列里未确认的消息回收到主队列。
 * 队列满时不丢弃已有通知，而是返回 false 让调用方降级直接唤醒。
 * （兼容 Redis 3.0：不使用 LMOVE / BLMOVE）
 */
@Component
public class RedisTaskQueue {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 单轮最多派发条数 */
    private static final int MAX_BATCH = 512;

    /** 单轮并行派发虚拟线程并发上限（既支撑 500 光猫波次唤醒，又控制 DB/Redis 峰值连接数） */
    private static final int MAX_DRAIN_CONCURRENCY = 64;

    /** 单条消息最大异常重试次数 */
    private static final int MAX_RETRY = 3;

    /** 单条消息连续遇到 BUSY 的最大回队次数（防止队列内无限 500ms 空转，超限后留库等设备下次 Inform 装载） */
    private static final int MAX_BUSY_RETRY = 6;

    /** 每轮只处理一页，避免一次回收长时间占用 Redis。 */
    private static final int RECOVERY_BATCH_SIZE = 1000;
    private static final long PROCESSING_LEASE_MS = 60_000L;

    /** 处理中队列：消费时先转移到这里，确认后删除 */
    public static final String PROCESSING_QUEUE = CpeRedisKeys.TASK_QUEUE + ":processing";
    public static final String PROCESSING_SINCE = PROCESSING_QUEUE + ":since";
    private static final DefaultRedisScript<Long> ENQUEUE_BOUNDED = new DefaultRedisScript<>("""
            if redis.call('LLEN', KEYS[1]) >= tonumber(ARGV[1]) then
              return 0
            end
            redis.call('LPUSH', KEYS[1], ARGV[2])
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> ACK = new DefaultRedisScript<>("""
            local removed = redis.call('LREM', KEYS[1], 1, ARGV[1])
            redis.call('HDEL', KEYS[2], ARGV[1])
            return removed
            """, Long.class);
    private static final DefaultRedisScript<Long> REQUEUE = new DefaultRedisScript<>("""
            if redis.call('LREM', KEYS[1], 1, ARGV[1]) == 1 then
              redis.call('LPUSH', KEYS[2], ARGV[2])
              redis.call('HDEL', KEYS[3], ARGV[1])
              return 1
            end
            return 0
            """, Long.class);
    private static final DefaultRedisScript<Long> RECOVER = new DefaultRedisScript<>("""
            local count = math.min(redis.call('LLEN', KEYS[1]), tonumber(ARGV[1]))
            if count == 0 then return 0 end
            -- Lua 运行期错误不回滚；移动消息前确认目标键类型正确。
            redis.call('LLEN', KEYS[2])
            redis.call('HLEN', KEYS[3])
            local cutoff = tonumber(ARGV[3])
            local startup = ARGV[4] == '1'
            local moved = 0
            for i = 1, count do
              local msg = redis.call('RPOP', KEYS[1])
              local raw = redis.call('HGET', KEYS[3], msg)
              local since = raw and string.match(raw, '^%d+$') and tonumber(raw)
              if startup or (raw and (not since or since < cutoff)) then
                redis.call('LPUSH', KEYS[2], msg)
                redis.call('HDEL', KEYS[3], msg)
                moved = moved + 1
              else
                if not raw then redis.call('HSET', KEYS[3], msg, ARGV[2]) end
                -- 尚未到期的移到队头；下轮从队尾检查其余消息。
                redis.call('LPUSH', KEYS[1], msg)
              end
            end
            return moved
            """, Long.class);
    private final AtomicLong busyCount = new AtomicLong();

    private final StringRedisTemplate template;
    private final CpeProperties props;
    private final DispatchHandler handler;

    /** 首次消费时尝试立即回收一批，剩余的由定时租约扫描处理。 */
    private boolean startupRecoveryAttempted;
    private volatile boolean stopped = false;
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private final AtomicBoolean drainRequested = new AtomicBoolean(false);
    private final Object drainMonitor = new Object();
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicLong lastResetAtMs = new AtomicLong();
    private final Semaphore dispatchPermits = new Semaphore(MAX_DRAIN_CONCURRENCY);
    private volatile ExecutorService dispatchExecutor;

    public RedisTaskQueue(StringRedisTemplate template,
                          CpeProperties props, DispatchHandler handler) {
        this.template = template;
        this.props = props;
        this.handler = handler;
    }

    private ExecutorService ensureDispatchExecutor() {
        ExecutorService exec = dispatchExecutor;
        if (exec != null && !exec.isShutdown()) {
            return exec;
        }
        synchronized (this) {
            if (dispatchExecutor == null || dispatchExecutor.isShutdown()) {
                dispatchExecutor = Executors.newThreadPerTaskExecutor(
                        Thread.ofVirtual().name("redis-task-dispatch-", 1).factory());
            }
            return dispatchExecutor;
        }
    }

    @PreDestroy
    public void shutdown() {
        stopped = true;
        ExecutorService exec = dispatchExecutor;
        if (exec != null) {
            exec.shutdownNow();
        }
    }

    /** 消费处理器：拿到 {sn, taskId} 后做反向唤醒 */
    public interface DispatchHandler {
        KickResult dispatch(String sn, long taskId);
    }

    /** 任务入队；Lua 原子校验容量并入队后即时异步触发消费，Redis 故障或队列已满返回 false（调用方降级直接唤醒） */
    public boolean enqueue(String sn, long taskId) {
        try {
            int cap = Math.max(100, props.getTaskQueueMaxSize());
            Long accepted = template.execute(ENQUEUE_BOUNDED,
                    List.of(CpeRedisKeys.TASK_QUEUE),
                    String.valueOf(cap),
                    toMessage(sn, taskId, 0, 0));
            if (accepted == null || accepted == 0L) {
                Logs.warn(Logs.Module.CPE_PUSH, "任务派发队列已满（降级直接唤醒）", "sn", sn, "任务", taskId,
                        "上限", cap);
                return false;
            }
            consecutiveFailures.set(0);
            signalDrain();
            return true;
        } catch (Exception e) {
            onRedisFailure(e);
            Logs.warn(Logs.Module.CPE_PUSH, "任务派发入队失败（降级直接唤醒）", "sn", sn, "任务", taskId,
                    "原因", e.getMessage());
            return false;
        }
    }

    /** 合并唤醒异步消费（单飞虚拟线程，避免每次入队干等定时周期） */
    private void signalDrain() {
        if (stopped) {
            return;
        }
        drainRequested.set(true);
        if (draining.compareAndSet(false, true)) {
            Thread.ofVirtual().name("redis-task-drain").start(this::drainLoop);
        }
    }

    /** 派发兜底线程：每 500ms 异步触发单飞虚拟线程消费，不阻塞 Spring @Scheduled 公共线程池 */
    @Scheduled(fixedDelay = 500)
    public void drain() {
        signalDrain();
    }

    /** 同步消费直至当前波次排空（若后台虚拟线程正在消费则等待其完成，确保返回时本轮已彻底排空） */
    void drainSync() {
        if (stopped) {
            return;
        }
        drainRequested.set(true);
        if (draining.compareAndSet(false, true)) {
            drainLoop();
            return;
        }
        synchronized (drainMonitor) {
            while (!stopped && draining.get()) {
                try {
                    drainMonitor.wait(50);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        if (!stopped && drainRequested.get() && draining.compareAndSet(false, true)) {
            drainLoop();
        }
    }

    private void drainLoop() {
        while (!stopped) {
            try {
                while (!stopped && drainRequested.getAndSet(false)) {
                    drainOnce();
                }
            } finally {
                draining.set(false);
                synchronized (drainMonitor) {
                    drainMonitor.notifyAll();
                }
            }
            if (!stopped && drainRequested.get() && draining.compareAndSet(false, true)) {
                continue;
            }
            return;
        }
    }

    private void drainOnce() {
        if (!startupRecoveryAttempted) {
            startupRecoveryAttempted = true;
            recoverProcessing(true);
        }
        int processed = 0;
        AtomicBoolean pauseBatch = new AtomicBoolean(false);
        AtomicBoolean hitBusy = new AtomicBoolean(false);
        List<Future<?>> futures = new ArrayList<>();
        ExecutorService exec = ensureDispatchExecutor();
        for (int i = 0; i < MAX_BATCH && !stopped && !pauseBatch.get(); i++) {
            try {
                dispatchPermits.acquire();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
            if (stopped || pauseBatch.get()) {
                dispatchPermits.release();
                break;
            }
            String msg;
            try {
                msg = template.opsForList().rightPopAndLeftPush(CpeRedisKeys.TASK_QUEUE, PROCESSING_QUEUE);
                consecutiveFailures.set(0);
            } catch (Exception e) {
                dispatchPermits.release();
                onRedisFailure(e);
                Logs.warn(Logs.Module.CPE_PUSH, "任务派发队列消费失败", "原因", e.getMessage());
                break;
            }
            if (msg == null) {
                dispatchPermits.release();
                break;
            }
            try {
                template.opsForHash().put(PROCESSING_SINCE, msg, String.valueOf(System.currentTimeMillis()));
            } catch (Exception e) {
                dispatchPermits.release();
                Logs.warn(Logs.Module.CPE_PUSH, "派发租约记录失败，交由回收扫描补记", "原因", e.getMessage());
                break;
            }
            processed++;
            try {
                futures.add(exec.submit(() -> {
                    try {
                        DispatchOutcome outcome = handleOne(msg);
                        if (outcome == DispatchOutcome.BUSY) {
                            hitBusy.set(true);
                            pauseBatch.set(true);
                        } else if (outcome == DispatchOutcome.RETRY) {
                            pauseBatch.set(true);
                        }
                    } finally {
                        dispatchPermits.release();
                    }
                }));
            } catch (RuntimeException submitEx) {
                dispatchPermits.release();
                requeue(msg, msg);
                break;
            }
        }
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ignore) {
            }
        }
        if (hitBusy.get() && !stopped) {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (!stopped && !pauseBatch.get() && processed >= MAX_BATCH) {
            drainRequested.set(true);
        }
    }

    private enum DispatchOutcome { OK, BUSY, RETRY }

    /** 处理单条消息：成功确认，失败原子回队。 */
    private DispatchOutcome handleOne(String msg) {
        String sn;
        long taskId;
        int retry;
        int busy;
        try {
            Map<?, ?> m = JSON.readValue(msg, Map.class);
            Object rawSn = m.get("sn");
            sn = rawSn == null ? null : String.valueOf(rawSn);
            taskId = m.get("taskId") instanceof Number n ? n.longValue() : 0;
            retry = m.get("retry") instanceof Number r ? r.intValue() : 0;
            busy = m.get("busy") instanceof Number b ? b.intValue() : 0;
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "派发消息格式错误，已丢弃", "消息", msg, "原因", e.getMessage());
            ack(msg);
            return DispatchOutcome.OK;
        }
        if (sn == null || sn.isBlank() || "null".equals(sn) || taskId <= 0) {
            Logs.warn(Logs.Module.CPE_PUSH, "派发消息缺少 sn/taskId，已丢弃", "消息", msg);
            ack(msg);
            return DispatchOutcome.OK;
        }
        try {
            KickResult result = handler.dispatch(sn, taskId);
            if (result == KickResult.BUSY) {
                if (busy + 1 > MAX_BUSY_RETRY) {
                    ack(msg);
                    Logs.warn(Logs.Module.CPE_PUSH, "反向唤醒持续忙碌达到上限，停止回队（任务保留在库中等设备下次 Inform 装载）",
                            "sn", sn, "任务", taskId, "忙碌次数", busy + 1);
                    return DispatchOutcome.BUSY;
                }
                requeue(msg, toMessage(sn, taskId, retry, busy + 1));
                Logs.warn(Logs.Module.CPE_PUSH, "反向唤醒忙碌，通知回队",
                        "sn", sn, "任务", taskId, "第几次忙碌", busy + 1, "累计BUSY", busyCount.incrementAndGet());
                return DispatchOutcome.BUSY;
            }
            ack(msg);
        } catch (Exception e) {
            if (retry + 1 > MAX_RETRY) {
                ack(msg);
                Logs.warn(Logs.Module.CPE_PUSH, "派发重试次数用尽，任务保留在库中等设备下次 Inform 装载",
                        "sn", sn, "任务", taskId, "重试", retry,
                        "异常", e.getClass().getSimpleName(), "原因", e.getMessage());
                return DispatchOutcome.OK;
            }
            try {
                requeue(msg, toMessage(sn, taskId, retry + 1, busy));
                Logs.warn(Logs.Module.CPE_PUSH, "派发失败，稍后重试", "sn", sn, "任务", taskId,
                        "第几次重试", retry + 1,
                        "异常", e.getClass().getSimpleName(), "原因", e.getMessage());
            } catch (Exception se) {
                Logs.warn(Logs.Module.CPE_PUSH, "派发重试消息序列化失败", "sn", sn, "任务", taskId,
                        "原因", se.getMessage());
            }
            return DispatchOutcome.RETRY;
        }
        return DispatchOutcome.OK;
    }

    private void requeue(String original, String replacement) {
        template.execute(REQUEUE, List.of(PROCESSING_QUEUE, CpeRedisKeys.TASK_QUEUE, PROCESSING_SINCE),
                original, replacement);
    }

    @Scheduled(fixedDelay = 30000)
    public void recoverExpired() {
        if (!stopped) {
            recoverProcessing(false);
        }
    }

    /** 确认：从处理中队列删除 */
    private void ack(String msg) {
        try {
            template.execute(ACK, List.of(PROCESSING_QUEUE, PROCESSING_SINCE), msg);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "派发消息确认失败", "消息", msg, "原因", e.getMessage());
        }
    }

    /** 启动时立即收回一批；定时轮转回收超时或损坏的租约。 */
    private void recoverProcessing(boolean startup) {
        try {
            long now = System.currentTimeMillis();
            Long moved = template.execute(RECOVER,
                    List.of(PROCESSING_QUEUE, CpeRedisKeys.TASK_QUEUE, PROCESSING_SINCE),
                    String.valueOf(RECOVERY_BATCH_SIZE), String.valueOf(now),
                    String.valueOf(now - PROCESSING_LEASE_MS), startup ? "1" : "0");
            if (moved != null && moved > 0) {
                Logs.info(Logs.Module.CPE_PUSH, "已回收未确认的派发消息", "条数", moved);
            }
        } catch (Exception e) {
            onRedisFailure(e);
            Logs.warn(Logs.Module.CPE_PUSH, "派发消息回收失败，等待下轮租约扫描", "原因", e.getMessage());
        }
    }

    /** 连续超时或断连时主动重置 Lettuce 共享连接，避免 Windows 休眠/控制台暂停后永久假死 */
    private void onRedisFailure(Exception e) {
        if (!isTimeoutOrDisconnect(e)) {
            return;
        }
        int fails = consecutiveFailures.incrementAndGet();
        if (fails < 3) {
            return;
        }
        long now = System.currentTimeMillis();
        long prev = lastResetAtMs.get();
        if (now - prev < 10_000L || !lastResetAtMs.compareAndSet(prev, now)) {
            return;
        }
        consecutiveFailures.set(0);
        if (template.getConnectionFactory() instanceof LettuceConnectionFactory lcf) {
            try {
                lcf.resetConnection();
                Logs.warn(Logs.Module.CPE_PUSH, "Redis 连续超时，已重置 Lettuce 共享连接触发重连",
                        "连续失败", fails, "原因", e.getMessage());
            } catch (Exception resetEx) {
                Logs.warn(Logs.Module.CPE_PUSH, "重置 Lettuce 共享连接失败", "原因", resetEx.getMessage());
            }
        }
    }

    private static boolean isTimeoutOrDisconnect(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            String name = cur.getClass().getSimpleName();
            if (name.contains("Timeout") || name.contains("ConnectionFailure")) {
                return true;
            }
            String msg = cur.getMessage();
            if (msg != null && msg.toLowerCase(java.util.Locale.ROOT).contains("timed out")) {
                return true;
            }
        }
        return false;
    }

    private String toMessage(String sn, long taskId, int retry, int busy) throws Exception {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sn", sn);
        m.put("taskId", taskId);
        m.put("retry", retry);
        if (busy > 0) {
            m.put("busy", busy);
        }
        m.put("ts", System.currentTimeMillis());
        return JSON.writeValueAsString(m);
    }
}
