/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.session;

import com.PilotACS.cpe.model.TaskRun;
import com.PilotACS.common.log.Logs;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/** 活跃会话注册表：同设备互斥 + per-SN 处理锁。 */
@Component
public class SessionRegistry {

    private final Map<String, CwmpSession> bySn = new ConcurrentHashMap<>();
    private final Map<String, CwmpSession> bySessionId = new ConcurrentHashMap<>();
    private final Map<String, LockEntry> processingLocks = new ConcurrentHashMap<>();
    private final ReentrantLock createLock = new ReentrantLock();
    private final AtomicLong fallbackHits = new AtomicLong();
    private final AtomicLong ambiguousFallbacks = new AtomicLong();

    /** 新会话 + 被顶替的旧会话 */
    public record Created(CwmpSession session, CwmpSession superseded) {
    }

    public Created create(String sn) {
        createLock.lock();
        try {
            CwmpSession old = bySn.get(sn);
            CwmpSession superseded = null;
            if (old != null && !old.isEnded()) {
                bySessionId.remove(old.getSessionId());
                superseded = old;
            }
            CwmpSession s = new CwmpSession(UUID.randomUUID().toString().replace("-", ""), sn);
            bySn.put(sn, s);
            bySessionId.put(s.getSessionId(), s);
            return new Created(s, superseded);
        } finally {
            createLock.unlock();
        }
    }

    public CwmpSession bySessionId(String sessionId) {
        return sessionId == null ? null : bySessionId.get(sessionId);
    }

    public CwmpSession bySn(String sn) {
        return sn == null ? null : bySn.get(sn);
    }

    /** 该会话是否仍是现役会话 */
    public boolean isCurrent(CwmpSession s) {
        return s != null && !s.isEnded() && bySn.get(s.getSn()) == s;
    }

    /** 来源 IP 只可辅助恢复唯一会话，不能在共享出口下代替设备身份。 */
    public CwmpSession byRemoteAddr(String addr) {
        if (addr == null || addr.isBlank()) {
            return null;
        }
        CwmpSession best = null;
        for (CwmpSession s : bySn.values()) {
            if (s.isEnded() || !addr.equals(s.getRemoteAddr())) {
                continue;
            }
            if (best != null) {
                Logs.warn(Logs.Module.CPE_ONLINE, "IP 会话回退存在歧义，拒绝", "地址", addr,
                        "累计", ambiguousFallbacks.incrementAndGet());
                return null;
            }
            best = s;
        }
        if (best != null) {
            Logs.debug(Logs.Module.CPE_ONLINE, "唯一 IP 会话回退", "地址", addr,
                    "累计", fallbackHits.incrementAndGet());
        }
        return best;
    }

    public void remove(CwmpSession s) {
        bySn.remove(s.getSn(), s);
        bySessionId.remove(s.getSessionId(), s);
    }

    public Map<String, CwmpSession> allBySn() {
        return bySn;
    }

    private static final class LockEntry {
        private final ReentrantLock lock = new ReentrantLock();
        private int users;
    }

    /** 包含持有者和等待者的引用，最后一个使用者离开后才能替换锁。 */
    public final class SnLock implements AutoCloseable {
        private final String sn;
        private final LockEntry entry;

        private SnLock(String sn, LockEntry entry) {
            this.sn = sn;
            this.entry = entry;
        }

        @Override
        public void close() {
            entry.lock.unlock();
            release(sn);
        }
    }

    public SnLock lockFor(String sn) {
        LockEntry entry = retain(sn);
        entry.lock.lock();
        return new SnLock(sn, entry);
    }

    public SnLock tryLockFor(String sn, long timeout, TimeUnit unit) throws InterruptedException {
        LockEntry entry = retain(sn);
        boolean acquired = false;
        try {
            acquired = entry.lock.tryLock(timeout, unit);
            return acquired ? new SnLock(sn, entry) : null;
        } finally {
            if (!acquired) {
                release(sn);
            }
        }
    }

    private LockEntry retain(String sn) {
        return processingLocks.compute(sn, (key, entry) -> {
            LockEntry used = entry == null ? new LockEntry() : entry;
            used.users++;
            return used;
        });
    }

    private void release(String sn) {
        processingLocks.compute(sn, (key, entry) -> --entry.users == 0 ? null : entry);
    }

    /** 活会话执行中的任务 id 集合 */
    public Set<Long> runningTaskIds() {
        Set<Long> out = new HashSet<>();
        for (CwmpSession s : bySn.values()) {
            TaskRun cur = s.getCurrent();
            if (cur != null && !cur.isCompleted() && cur.getTaskId() > 0) {
                out.add(cur.getTaskId());
            }
        }
        return out;
    }

    /** sn → 唤醒标记过期时刻（毫秒） */
    private final Map<String, Long> pendingKicks = new ConcurrentHashMap<>();

    /** CR 踢成功后挂标记 */
    public void markKickPending(String sn, long ttlMs) {
        if (sn != null && !sn.isBlank()) {
            pendingKicks.put(sn, System.currentTimeMillis() + ttlMs);
        }
    }

    /** Inform 到达时取走标记 */
    public boolean consumeKick(String sn) {
        if (sn == null) {
            return false;
        }
        Long deadline = pendingKicks.remove(sn);
        return deadline != null && deadline >= System.currentTimeMillis();
    }

    /** 清理过期唤醒标记 */
    public void sweepExpiredKicks() {
        long now = System.currentTimeMillis();
        pendingKicks.entrySet().removeIf(e -> e.getValue() < now);
    }
}
