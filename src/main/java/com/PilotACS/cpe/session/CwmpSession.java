/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.session;

import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.model.RpcRequest;
import com.PilotACS.cpe.model.TaskRun;
import lombok.Data;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** 一个 CPE 的 CWMP 会话 */
@Data
public class CwmpSession {

    public static final int STATE_CREATED = 0;
    public static final int STATE_INFORMED = 1;
    public static final int STATE_RPC_RUNNING = 2;

    private final String sessionId;
    private static final java.util.concurrent.atomic.AtomicLong GENERATIONS = new java.util.concurrent.atomic.AtomicLong();
    private final long generation = GENERATIONS.incrementAndGet();
    /** 设备序列号 */
    private final String sn;
    /** 设备 ID（Inform 时填） */
    private String deviceId;

    /** 会话状态 */
    private volatile int state = STATE_CREATED;

    /** 在飞 RPC 的步骤用途 */
    private volatile String pendingPurpose;
    private final long created = System.currentTimeMillis();
    private volatile long lastActivity = created;
    /** 设备声明的会话超时（毫秒，0=未声明） */
    private volatile long timeoutMs;
    /** 基本信息（Inform 时填） */
    private String manufacturer;
    private String oui;
    private String productClass;
    private String hardwareVersion;
    private String softwareVersion;
    private String connectionRequestUrl;
    private String cwmpVersion;
    private String cwmpNamespace = "urn:dslforum-org:cwmp-1-0";
    private List<String> events = new ArrayList<>();
    private boolean bootstrap;
    /** 本次 Inform 是否为真实恢复出厂（已排除 ACS 下发 URL 后的回声与粘滞周期上报） */
    private volatile boolean genuineFactoryReset;
    /** 本次 Inform 是否为外部/非本机指令触发的设备重启（已排除本 ACS 下发 Reboot 后的回连） */
    private volatile boolean genuineDeviceReboot;
    /** 设备来源地址 */
    private volatile String remoteAddr;
    /** 本次 Inform 请求实际访问的 ACS URL（用于首次建连自动下发 ManagementServer.URL） */
    private volatile String requestAcsUrl;

    /** 会话内存参数树 */
    private final DeviceData data = new DeviceData();

    /** 设备绑定的机型模板 */
    private transient Map<String, Object> modelRow;
    private transient Map<String, CpeParam> modelParams;

    /** 待执行任务队列 */
    private final Deque<TaskRun> queue = new ConcurrentLinkedDeque<>();
    /** 当前任务 */
    private volatile TaskRun current;
    /** 当前在飞的 ACS RPC */
    private volatile RpcRequest pending;
    private volatile int rpcCount;
    /** 本会话是否执行过持久化任务（用于区分例行周期心跳与业务下发会话日志级别） */
    private volatile boolean userTaskExecuted;
    /** 在飞读 RPC 收到异常空 POST 时的重发计数 */
    private volatile int emptyPostRetries;

    /** 捎带等待信号锁（采用 ReentrantLock + Condition，避免 Java 21 虚拟线程在 synchronized.wait 中钉死载体线程） */
    private final ReentrantLock workLock = new ReentrantLock();
    private final Condition workCond = workLock.newCondition();

    /** 防止重复空 POST 并发进入捎带等待 */
    private volatile boolean awaitingPiggyback;

    /** 会话是否已结束 */
    private volatile boolean ended;

    public void signalWork() {
        workLock.lock();
        try {
            workCond.signalAll();
        } finally {
            workLock.unlock();
        }
    }

    public void awaitWork(long waitMs, java.util.function.BooleanSupplier keepWaiting) {
        if (waitMs <= 0 || !queue.isEmpty() || ended) {
            return;
        }
        long deadline = System.currentTimeMillis() + waitMs;
        workLock.lock();
        try {
            while (queue.isEmpty() && !ended && (keepWaiting == null || keepWaiting.getAsBoolean())) {
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    break;
                }
                try {
                    workCond.await(remain, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        } finally {
            workLock.unlock();
        }
    }

    public void touch() {
        this.lastActivity = System.currentTimeMillis();
    }

    public boolean expired(long timeoutMs) {
        return System.currentTimeMillis() - lastActivity > timeoutMs;
    }

    /** 空闲超时口径（优先设备声明，限 30s~30min） */
    public long effectiveTimeout(long defaultMs) {
        long t = timeoutMs;
        if (t <= 0) {
            return defaultMs;
        }
        return Math.min(Math.max(t, 30_000L), 30 * 60_000L);
    }

    /** 未结束且仍可接住排队任务；最后一个在飞 RPC 收口前仍保留会话。 */
    public boolean canAcceptTasks(long defaultTimeoutMs, int maxRpcCount) {
        return !ended && state != STATE_CREATED && !expired(effectiveTimeout(defaultTimeoutMs))
                && (rpcCount < maxRpcCount || pending != null);
    }

    /** 会话是否还有活干 */
    public boolean hasWork() {
        return !queue.isEmpty() || (current != null && !current.finished());
    }
}
