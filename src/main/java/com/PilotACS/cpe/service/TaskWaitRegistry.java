package com.PilotACS.cpe.service;

import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.session.SessionRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.lang.ref.WeakReference;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 任务完成即时信号与多步编排会话保持注册表。
 * <p>
 * 1) 任务进入终态（success/fail）时毫秒级唤醒 awaitTask 调用方；
 * 2) 标记设备正处于多步模板/工单编排期：CWMP 会话在准备回 204 结束前短暂等待下一步任务捎带，
 *    编排结束归零时立即唤醒会话发出 204，零额外阻塞。
 */
@Component
@RequiredArgsConstructor
public class TaskWaitRegistry {

    /** 设备 Inform 上线事件（解耦 CwmpService 与 WorklistDeliveryService，避免循环依赖） */
    public record DeviceInformEvent(String sn, boolean factoryReset, boolean deviceReboot) {
        public DeviceInformEvent(String sn) {
            this(sn, false, false);
        }
    }

    private final SessionRegistry sessionRegistry;

    private static final class Waiter {
        final CompletableFuture<Void> future = new CompletableFuture<>();
        final AtomicInteger refs = new AtomicInteger();
    }

    private final Map<Long, Waiter> waiters = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> orchestratingSns = new ConcurrentHashMap<>();
    /** 近期 GPV 任务实时返回值短期内存缓存（供 verify/admin 读取，避免将大体积参数 JSON 落入 MySQL cpe_task） */
    private final Map<Long, Map<String, String>> recentGpvResults = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, Map<String, String>> eldest) {
                    return size() > 512;
                }
            });
    private final Map<Long, Set<String>> recentGpnLeaves = Collections.synchronizedMap(
            new LinkedHashMap<>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, Set<String>> eldest) {
                    return size() > 512;
                }
            });
    /** 按 SN 弱引用可重入编排锁（不同 SN 零哈希碰撞，空闲后自动 GC 回收，杜绝 24x7 内存增长） */
    private final ConcurrentHashMap<String, WeakReference<ReentrantLock>> orchestrationLocks = new ConcurrentHashMap<>();

    public void recordGpvResult(long taskId, Map<String, String> values) {
        if (taskId > 0 && values != null) {
            recentGpvResults.put(taskId, new LinkedHashMap<>(values));
        }
    }

    public Map<String, String> takeGpvResult(long taskId) {
        if (taskId <= 0) {
            return null;
        }
        return recentGpvResults.remove(taskId);
    }

    public void recordGpnLeaves(long taskId, Set<String> leaves) {
        recentGpnLeaves.put(taskId, Set.copyOf(leaves));
    }

    public Set<String> takeGpnLeaves(long taskId) {
        return recentGpnLeaves.remove(taskId);
    }

    /** 按 SN 获取可重入编排互斥锁（同线程整包内嵌套 deliver 自动重入，跨线程严格串行，跨 SN 零碰撞） */
    public ReentrantLock orchestrationLock(String sn) {
        String key = (sn == null || sn.isBlank()) ? "_global_" : sn.trim();
        if (orchestrationLocks.size() > 2048) {
            orchestrationLocks.entrySet().removeIf(e -> e.getValue().get() == null);
        }
        ReentrantLock[] holder = new ReentrantLock[1];
        orchestrationLocks.compute(key, (k, ref) -> {
            ReentrantLock existing = ref == null ? null : ref.get();
            if (existing != null) {
                holder[0] = existing;
                return ref;
            }
            ReentrantLock created = new ReentrantLock(true);
            holder[0] = created;
            return new WeakReference<>(created);
        });
        return holder[0];
    }

    /** 该 SN 是否正被其他线程占用编排锁 */
    public boolean isOrchestrationBusyByOtherThread(String sn) {
        if (sn == null || sn.isBlank()) {
            return false;
        }
        WeakReference<ReentrantLock> ref = orchestrationLocks.get(sn.trim());
        ReentrantLock lock = ref == null ? null : ref.get();
        return lock != null && lock.isLocked() && !lock.isHeldByCurrentThread();
    }

    public CompletableFuture<Void> register(long taskId) {
        return waiters.compute(taskId, (id, existing) -> {
            Waiter waiter = existing == null ? new Waiter() : existing;
            waiter.refs.incrementAndGet();
            return waiter;
        }).future;
    }

    public void signalDone(long taskId) {
        if (taskId <= 0) {
            return;
        }
        waiters.computeIfPresent(taskId, (id, waiter) -> {
            waiter.future.complete(null);
            return null;
        });
    }

    public void awaitSignal(CompletableFuture<Void> future, long waitMs) {
        if (future == null || waitMs <= 0) {
            return;
        }
        try {
            future.get(waitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException ignore) {
        }
    }

    public void unregister(long taskId, CompletableFuture<Void> future) {
        if (future != null) {
            waiters.computeIfPresent(taskId, (id, waiter) -> {
                if (waiter.future != future) {
                    return waiter;
                }
                return waiter.refs.decrementAndGet() == 0 ? null : waiter;
            });
        }
    }

    public void beginOrchestration(String sn) {
        if (sn == null || sn.isBlank()) {
            return;
        }
        orchestratingSns.compute(sn, (k, cnt) -> {
            if (cnt == null) {
                return new AtomicInteger(1);
            }
            cnt.incrementAndGet();
            return cnt;
        });
    }

    public void endOrchestration(String sn) {
        if (sn == null || sn.isBlank()) {
            return;
        }
        AtomicInteger remaining = orchestratingSns.computeIfPresent(sn, (k, cnt) ->
                cnt.decrementAndGet() <= 0 ? null : cnt);
        if (remaining == null) {
            CwmpSession s = sessionRegistry.bySn(sn);
            if (s != null && !s.isEnded()) {
                s.signalWork();
            }
        }
    }

    public boolean isOrchestrating(String sn) {
        if (sn == null || sn.isBlank()) {
            return false;
        }
        AtomicInteger cnt = orchestratingSns.get(sn);
        return cnt != null && cnt.get() > 0;
    }
}
