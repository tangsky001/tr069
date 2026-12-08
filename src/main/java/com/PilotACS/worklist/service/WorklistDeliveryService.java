package com.PilotACS.worklist.service;

import com.PilotACS.common.security.UserContext;
import com.PilotACS.biz.service.BizTemplateExecutionService;
import com.PilotACS.biz.service.ConfigTemplateResolver;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.service.TaskDispatcher;
import com.PilotACS.cpe.service.TaskService;
import com.PilotACS.cpe.service.TaskWaitRegistry;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.template.exec.IntentDeliveryService;
import com.PilotACS.template.model.TemplateFieldDefs;
import com.PilotACS.worklist.entity.Worklist;
import com.PilotACS.worklist.entity.WorklistStepRecord;
import com.PilotACS.worklist.entity.WorklistSecrets;
import com.PilotACS.worklist.mapper.WorklistMapper;
import com.PilotACS.worklist.mapper.WorklistStepMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** 管理端下发工单服务：支持 SN/MAC/LOID 反查、离线自动反向唤醒、上线即时触发、单模板与业务整包下发。 */
@Service
@RequiredArgsConstructor
public class WorklistDeliveryService {

    private final WorklistMapper worklistMapper;
    private final WorklistStepMapper stepMapper;
    private final CpeStore store;
    private final ObjectMapper objectMapper;
    private final IntentDeliveryService intentDeliveryService;
    private final ConfigTemplateResolver templateResolver;
    private final BizTemplateExecutionService bizExecutionService;
    private final TaskService taskService;
    private final TaskDispatcher taskDispatcher;
    private final TaskWaitRegistry waitRegistry;
    private final CpeProperties cpeProps;

    private static final AtomicLong DESC_SEQ = new AtomicLong();
    private static final DateTimeFormatter DESC_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    /** 整包下发单次等待上限：超时降级失败，交给重试 */
    private static final long BIZ_EXEC_TIMEOUT_MS = 5 * 60_000L;

    private static final class ClaimProgress {
        boolean submitted;
    }

    /** 下发失败重试上限（共 3 次尝试），退避 30s / 120s */
    private static final int MAX_ATTEMPTS = 3;

    /** 离线工单反向唤醒冷却（毫秒），避免 10 秒调度刷爆光猫 */
    private static final long WAKE_COOLDOWN_MS = 45_000L;

    private final ConcurrentHashMap<Long, Integer> attempts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> lastWakeAt = new ConcurrentHashMap<>();
    /** 正在运行中的整包执行 ID（工单超时重试时优先继续等待已有执行，禁止并发起第二路整包） */
    private final ConcurrentHashMap<Long, Long> activeBizExecs = new ConcurrentHashMap<>();
    /** 整包工单前次已成功的成员序号（重试时跳过已成功成员，避免重删 WAN 或二次重启） */
    private final ConcurrentHashMap<Long, Set<Integer>> bizSucceededIndexes = new ConcurrentHashMap<>();
    /** 正在队列中或执行中的工单 ID 去重集，防止 10 秒调度重复投递堆积线程池 */
    private final Set<Long> inFlightWorklistIds = ConcurrentHashMap.newKeySet();
    /** 定时扫描滚动游标（防止前 200 条离线工单永久饿死后续工单） */
    private final AtomicLong lastScannedId = new AtomicLong(0L);

    private static final int MIN_DELIVERY_CONCURRENCY = 128;
    private static final int MAX_DELIVERY_CONCURRENCY = 512;
    private static final int MIN_WAKE_CONCURRENCY = 128;
    private static final int MAX_PENDING_WORKLISTS = 2048;
    private static final int MAX_PENDING_WAKES = 2048;

    private final AtomicInteger pendingWorklists = new AtomicInteger();
    private final AtomicInteger pendingWakes = new AtomicInteger();

    /** 虚拟线程工单执行器（由信号量控制并发台数，默认至少 64 台并行避免 50 台分波次阻塞，上限 1024 防堆爆） */
    private volatile ExecutorService worker;
    private volatile Semaphore workerPermits;

    /** 独立虚拟线程离线唤醒器（隔离离线反踢与在线工单执行，队列满直接丢弃留待下轮冷却后重试） */
    private volatile ExecutorService wakeExecutor;
    private volatile Semaphore wakePermits;

    @PostConstruct
    void initWorker() {
        ensureExecutors();
    }

    private synchronized void ensureExecutors() {
        if (worker == null || worker.isShutdown()) {
            int configured = cpeProps == null ? MIN_DELIVERY_CONCURRENCY : cpeProps.getDeliveryThreads();
            int concurrency = Math.min(MAX_DELIVERY_CONCURRENCY, Math.max(MIN_DELIVERY_CONCURRENCY, configured));
            workerPermits = new Semaphore(concurrency);
            worker = Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual().name("worklist-delivery-", 1).factory());
        }
        if (wakeExecutor == null || wakeExecutor.isShutdown()) {
            int crConfigured = cpeProps == null ? MIN_WAKE_CONCURRENCY : cpeProps.getCrThreads();
            int wakeConcurrency = Math.min(MAX_DELIVERY_CONCURRENCY, Math.max(MIN_WAKE_CONCURRENCY, crConfigured));
            wakePermits = new Semaphore(wakeConcurrency);
            wakeExecutor = Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual().name("worklist-wake-", 1).factory());
        }
    }

    private void executeWorkerBounded(Runnable task, Runnable onAbortBeforeStart) {
        ensureExecutors();
        if (pendingWorklists.incrementAndGet() > MAX_PENDING_WORKLISTS) {
            pendingWorklists.decrementAndGet();
            throw new RejectedExecutionException("工单执行队列已满: " + MAX_PENDING_WORKLISTS);
        }
        Semaphore permits = workerPermits;
        try {
            worker.execute(() -> {
                boolean acquired = false;
                boolean entered = false;
                try {
                    if (permits != null) {
                        permits.acquire();
                        acquired = true;
                    }
                    entered = true;
                    task.run();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    if (!entered && onAbortBeforeStart != null) {
                        onAbortBeforeStart.run();
                    }
                } finally {
                    if (acquired && permits != null) {
                        permits.release();
                    }
                    pendingWorklists.decrementAndGet();
                }
            });
        } catch (RuntimeException e) {
            pendingWorklists.decrementAndGet();
            throw e;
        }
    }

    private void executeWakeBounded(Runnable task) {
        ensureExecutors();
        if (pendingWakes.incrementAndGet() > MAX_PENDING_WAKES) {
            pendingWakes.decrementAndGet();
            return;
        }
        Semaphore permits = wakePermits;
        try {
            wakeExecutor.execute(() -> {
                boolean acquired = false;
                try {
                    if (permits != null) {
                        permits.acquire();
                        acquired = true;
                    }
                    task.run();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    if (acquired && permits != null) {
                        permits.release();
                    }
                    pendingWakes.decrementAndGet();
                }
            });
        } catch (RuntimeException e) {
            pendingWakes.decrementAndGet();
        }
    }

    @PreDestroy
    public void shutdown() {
        if (worker != null) {
            worker.shutdownNow();
        }
        if (wakeExecutor != null) {
            wakeExecutor.shutdownNow();
        }
    }

    /** 启动恢复：将上次进程异常退出遗留在 sending/running 的工单收敛为失败，绝不盲目重放写操作 */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverStaleInFlightOnStartup() {
        try {
            LocalDateTime now = LocalDateTime.now();
            int n = worklistMapper.update(null, new LambdaUpdateWrapper<Worklist>()
                    .in(Worklist::getStatus, "sending", "running")
                    .set(Worklist::getStatus, "fail")
                    .set(Worklist::getResult, "服务重启中断，未自动重放写操作，请确认设备实际状态后重新下发")
                    .set(Worklist::getTimeExecFinish, now)
                    .set(Worklist::getUpdatedAt, now));
            if (n > 0) {
                Logs.warn(Logs.Module.CPE_WORKLIST, "启动恢复：已将 {} 条遗留执行中工单标记为失败（不自动重放）", n);
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_WORKLIST, "启动恢复工单状态失败: {}", e.getMessage());
        }
    }

    private boolean submitWorklist(Long id, Runnable task) {
        if (id == null || !inFlightWorklistIds.add(id)) {
            return false;
        }
        try {
            executeWorkerBounded(() -> {
                try {
                    task.run();
                } finally {
                    inFlightWorklistIds.remove(id);
                }
            }, () -> inFlightWorklistIds.remove(id));
            return true;
        } catch (RejectedExecutionException e) {
            inFlightWorklistIds.remove(id);
            Logs.warn(Logs.Module.CPE_WORKLIST, "工单执行队列已满，延后至下一轮调度: id={}", id);
            return false;
        }
    }

    /** 生成工单流水号（幂等键），格式 {@code ADMIN-{业务}-{时间戳}-{自增}-{随机}} */
    private String newWorklistDesc(String category) {
        String biz = category == null || category.isBlank() ? "biz" : category;
        return String.format(Locale.ROOT, "ADMIN-%s-%s-%d-%03d",
                biz, LocalDateTime.now().format(DESC_STAMP),
                DESC_SEQ.incrementAndGet(), ThreadLocalRandom.current().nextInt(1000));
    }

    /** 创建下发工单。 */
    public Worklist create(String sn, String category, String worklistDesc,
                           Map<String, String> values, String username, Long templateId,
                           OrderExtras ext) {
        if (sn == null || sn.isBlank()) {
            throw new BusinessException("缺少设备序列号");
        }
        if (worklistDesc == null || worklistDesc.isBlank()) {
            worklistDesc = newWorklistDesc(category);
        }

        Worklist exist = worklistMapper.selectOne(new LambdaQueryWrapper<Worklist>()
                .eq(Worklist::getWorklistDesc, worklistDesc)
                .last("LIMIT 1"));
        if (exist != null) {
            Logs.info(Logs.Module.CPE_WORKLIST, "工单已存在，本次提交忽略: desc={}, id={}", worklistDesc, exist.getId());
            return Worklist.decorate(exist);
        }

        Map<String, Object> device = resolveDevice(sn.trim());
        String actualSn = device != null ? String.valueOf(device.get("sn")) : sn.trim();
        requireOperableTarget(device, actualSn);

        if (device != null && ext != null) {
            applyDeviceExtras(actualSn, ext.roomNo(), ext.remark());
        }

        boolean bizOrder = ext != null && ext.bizTemplateId() != null;
        Map<String, String> filled = WorklistVariables.applyDefaults(category, values);
        if (bizOrder) {
            filled.put("bizTemplateId", String.valueOf(ext.bizTemplateId()));
        }
        if (templateId != null) {
            filled.put("__templateId", String.valueOf(templateId));
        }

        LocalDateTime now = LocalDateTime.now();
        boolean online = device != null && "online".equals(device.get("status"));
        Worklist w = new Worklist();
        w.setWorklistDesc(worklistDesc);
        w.setWorklistName(bizOrder
                ? "整包下发 · " + (ext.bizTemplateName() == null ? "业务模板" : ext.bizTemplateName())
                : category);
        w.setWorklistType("logic");
        w.setSn(actualSn);
        if (device != null) {
            w.setIsp((String) device.get("isp"));
            w.setDomain((String) device.get("device_type"));
        }
        w.setStatus(statusAtCreate(ext, online));
        w.setBizType(ext == null || ext.bizType() == null || ext.bizType().isBlank()
                ? "normal" : ext.bizType());
        if (ext != null) {
            w.setRoomNo(ext.roomNo() == null || ext.roomNo().isBlank() ? null : ext.roomNo().trim());
            w.setExtra(ext.extra() == null || ext.extra().isBlank() ? null : ext.extra().trim());
            w.setRemark(ext.remark() == null || ext.remark().isBlank() ? null : ext.remark().trim());
        }
        w.setActive(ext == null || ext.active() == null || ext.active() ? 1 : 0);
        w.setParameters(toJson(filled));
        w.setUsername(username);
        w.setRollbackFlag(0);
        w.setTimeInit(now);
        if ("reserve".equals(w.getStatus())) {
            w.setTimeReserve(now);
        }
        w.setCreatedAt(now);
        w.setUpdatedAt(now);
        worklistMapper.insert(w);
        Logs.info(Logs.Module.CPE_WORKLIST, "创建下发工单: id={}, sn={}, category={}, bizType={}, status={}, 变量={}", w.getId(),
                w.getSn(), category, w.getBizType(), w.getStatus(), filled.keySet());

        if (w.getActive() != null && w.getActive() == 1) {
            if (online) {
                // 在线设备无需干等 10 秒调度，异步入池立即抢占下发（去重防重复投递）
                submitWorklist(w.getId(), () -> claimAndExecute(w, device, LocalDateTime.now()));
            } else if (device != null) {
                maybeWakeOfflineDevice(actualSn);
            }
        }
        return Worklist.decorate(w);
    }

    private void applyDeviceExtras(String sn, String roomNo, String remark) {
        String room = roomNo == null ? "" : roomNo.trim();
        String rmk = remark == null ? "" : remark.trim();
        if (!room.isBlank() || !rmk.isBlank()) {
            syncDeviceProfile(sn, room, rmk);
        }
    }

    private void maybeWakeOfflineDevice(String sn) {
        long nowMs = System.currentTimeMillis();
        if (lastWakeAt.size() > 2000) {
            lastWakeAt.entrySet().removeIf(e -> nowMs - e.getValue() > WAKE_COOLDOWN_MS * 2);
        }
        Long prev = lastWakeAt.get(sn);
        if (prev != null && nowMs - prev < WAKE_COOLDOWN_MS) {
            return;
        }
        lastWakeAt.put(sn, nowMs);
        executeWakeBounded(() -> {
            try {
                taskDispatcher.wakeNow(sn, 0L);
            } catch (Exception e) {
                Logs.debug(Logs.Module.CPE_WORKLIST, "离线工单反向唤醒跳过 sn={}: {}", sn, e.getMessage());
            }
        });
    }

    /** 设备发送 Inform 上线时按本机标识精确匹配待执行工单，同步开启编排保活窗口以复用首次 Inform 会话 */
    @EventListener
    public void onDeviceInform(TaskWaitRegistry.DeviceInformEvent event) {
        if (event == null || event.sn() == null || event.sn().isBlank()) {
            return;
        }
        String sn = event.sn().trim();
        try {
            if (event.factoryReset() || event.deviceReboot()) {
                rearmRecurringWorklists(sn, Set.of(sn), event.factoryReset(), event.deviceReboot());
            }
            List<Worklist> matched = worklistMapper.selectList(new LambdaQueryWrapper<Worklist>()
                    .in(Worklist::getStatus, "standby", "reserve")
                    .eq(Worklist::getActive, 1)
                    .eq(Worklist::getSn, sn)
                    .orderByAsc(Worklist::getId));
            if (matched.isEmpty()) {
                return;
            }
            LocalDateTime now = LocalDateTime.now();
            List<Worklist> ready = new ArrayList<>();
            for (Worklist w : matched) {
                if (w.getTimeReserve() != null && w.getTimeReserve().isAfter(now)) {
                    continue;
                }
                ready.add(w);
            }
            if (ready.isEmpty()) {
                return;
            }
            List<Worklist> claimedBatch = new ArrayList<>();
            for (Worklist w : ready) {
                if (w.getId() != null && inFlightWorklistIds.add(w.getId())) {
                    claimedBatch.add(w);
                }
            }
            if (claimedBatch.isEmpty()) {
                return;
            }
            // 在 InformResponse 写回前就标记编排中，保证设备空 POST 命中同一 CWMP 会话捎带下发
            waitRegistry.beginOrchestration(sn);
            try {
                executeWorkerBounded(() -> {
                    try {
                        Map<String, Object> device = store.findDevice(sn);
                        LocalDateTime execNow = LocalDateTime.now();
                        for (Worklist w : claimedBatch) {
                            try {
                                claimAndExecute(w, device, execNow);
                            } catch (Exception e) {
                                Logs.error(Logs.Module.CPE_WORKLIST, "单条上线工单处理失败", e, "id", w.getId());
                            }
                        }
                    } catch (Exception e) {
                        Logs.warn(Logs.Module.CPE_WORKLIST, "设备上线触发工单执行异常 sn={}: {}", sn, e.getMessage());
                    } finally {
                        for (Worklist w : claimedBatch) {
                            inFlightWorklistIds.remove(w.getId());
                        }
                        waitRegistry.endOrchestration(sn);
                    }
                }, () -> {
                    for (Worklist w : claimedBatch) {
                        inFlightWorklistIds.remove(w.getId());
                    }
                    waitRegistry.endOrchestration(sn);
                });
            } catch (RuntimeException ex) {
                for (Worklist w : claimedBatch) {
                    inFlightWorklistIds.remove(w.getId());
                }
                waitRegistry.endOrchestration(sn);
                Logs.warn(Logs.Module.CPE_WORKLIST, "设备上线工单入池受限，留待定时调度 sn={}: {}", sn, ex.getMessage());
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_WORKLIST, "设备上线触发工单检查异常 sn={}: {}", sn, e.getMessage());
        }
    }

    /**
     * 检测到真实恢复出厂（0 BOOTSTRAP）或非本机指令触发重启（1 BOOT）时，
     * 将同设备已激活的「复位下发工单(reset)」/「重启下发工单(reboot)」重新置为 standby，以便本次上线会话立即重发配置。
     */
    private void rearmRecurringWorklists(String sn, Set<String> keys, boolean factoryReset, boolean deviceReboot) {
        List<String> targetBizTypes = factoryReset
                ? List.of("reset", "reboot")
                : (deviceReboot ? List.of("reboot") : List.of());
        if (targetBizTypes.isEmpty() || keys == null || keys.isEmpty()) {
            return;
        }
        List<Worklist> candidates = worklistMapper.selectList(new LambdaQueryWrapper<Worklist>()
                .in(Worklist::getBizType, targetBizTypes)
                .eq(Worklist::getActive, 1)
                .in(Worklist::getSn, keys)
                .in(Worklist::getStatus, "success", "fail", "failed", "abnormal")
                .orderByAsc(Worklist::getId));
        if (candidates.isEmpty()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        String triggerLabel = factoryReset ? "恢复出厂(0 BOOTSTRAP)" : "设备重启(1 BOOT)";
        String reason = "检测到" + triggerLabel + "，自动重新下发";
        for (Worklist w : candidates) {
            if (w.getId() == null || inFlightWorklistIds.contains(w.getId()) || !hasDeliveryTarget(w)) {
                continue;
            }
            int updated = worklistMapper.update(null, new LambdaUpdateWrapper<Worklist>()
                    .eq(Worklist::getId, w.getId())
                    .eq(Worklist::getActive, 1)
                    .in(Worklist::getStatus, "success", "fail", "failed", "abnormal")
                    .set(Worklist::getStatus, "standby")
                    .set(Worklist::getResult, reason)
                    .set(Worklist::getTimeExecFinish, null)
                    .set(Worklist::getUpdatedAt, now));
            if (updated > 0) {
                attempts.remove(w.getId());
                activeBizExecs.remove(w.getId());
                bizSucceededIndexes.remove(w.getId());
                Logs.info(Logs.Module.CPE_WORKLIST,
                        "工单命中自动重发条件: id={}, sn={}, bizType={}, 触发={}",
                        w.getId(), sn, w.getBizType(), triggerLabel);
            }
        }
    }

    private boolean hasDeliveryTarget(Worklist w) {
        if (w == null) {
            return false;
        }
        if (bizTemplateIdOf(w) != null) {
            return true;
        }
        return w.getWorklistName() != null && !w.getWorklistName().isBlank();
    }

    private String statusAtCreate(OrderExtras ext, boolean online) {
        if (ext != null && ext.active() != null && !ext.active()) {
            return "build";
        }
        return online ? "reserve" : "standby";
    }

    private void syncDeviceProfile(String sn, String roomNo, String remark) {
        try {
            Map<String, Object> cols = new LinkedHashMap<>();
            if (roomNo != null && !roomNo.isBlank()) {
                cols.put("room_no", roomNo);
            }
            if (remark != null && !remark.isBlank()) {
                cols.put("remark", remark);
            }
            store.updateDeviceColumns(sn, cols);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_WORKLIST, "工单同步设备房间号/备注失败: sn={}, err={}", sn, e.getMessage());
        }
    }

    /** 定时扫描等待执行 / 预约中的工单（滚动游标分批，每 3s 快速拉起，杜绝前 200 条离线工单饿死后续工单） */
    @Scheduled(fixedDelay = 3000, initialDelay = 3000)
    public void deliverPendingWorklists() {
        List<Worklist> pending;
        long cursor = lastScannedId.get();
        try {
            LambdaQueryWrapper<Worklist> q = new LambdaQueryWrapper<Worklist>()
                    .in(Worklist::getStatus, "standby", "reserve")
                    .eq(Worklist::getActive, 1)
                    .orderByAsc(Worklist::getId)
                    .last("limit 200");
            if (cursor > 0) {
                q.gt(Worklist::getId, cursor);
            }
            pending = worklistMapper.selectList(q);
            if (pending.isEmpty() && cursor > 0) {
                lastScannedId.set(0L);
                pending = worklistMapper.selectList(new LambdaQueryWrapper<Worklist>()
                        .in(Worklist::getStatus, "standby", "reserve")
                        .eq(Worklist::getActive, 1)
                        .orderByAsc(Worklist::getId)
                        .last("limit 200"));
            }
            if (pending.size() < 200) {
                lastScannedId.set(0L);
            } else {
                lastScannedId.set(pending.get(pending.size() - 1).getId());
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_WORKLIST, "扫描待执行工单失败: {}", e.getMessage());
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        for (Worklist w : pending) {
            try {
                processPending(w, now);
            } catch (Exception e) {
                Logs.warn(Logs.Module.CPE_WORKLIST, "处理待执行工单失败: id={}, err={}", w.getId(), e.getMessage());
            }
        }
    }

    private void processPending(Worklist w, LocalDateTime now) {
        if (w.getTimeReserve() != null && w.getTimeReserve().isAfter(now)) {
            return;
        }
        Map<String, Object> device = resolveDevice(w.getSn());
        if (device == null) {
            worklistMapper.update(null, snapshotCondition(w)
                    .set(Worklist::getResult, "设备标识未唯一绑定，等待设备信息确认"));
            return;
        }
        String actualSn = String.valueOf(device.get("sn"));
        if (!actualSn.equals(w.getSn())) {
            LocalDateTime version = nextVersion(w.getUpdatedAt());
            if (worklistMapper.update(null, snapshotCondition(w)
                    .set(Worklist::getSn, actualSn).set(Worklist::getUpdatedAt, version)) == 0) {
                return;
            }
            w.setSn(actualSn);
            w.setUpdatedAt(version);
        }
        boolean online = "online".equals(device.get("status"));
        if ("standby".equals(w.getStatus())) {
            if (online) {
                submitWorklist(w.getId(), () -> claimAndExecute(w, store.findDevice(actualSn), LocalDateTime.now()));
            } else {
                maybeWakeOfflineDevice(actualSn);
            }
            return;
        }
        if (!online) {
            worklistMapper.update(null, snapshotCondition(w)
                    .eq(Worklist::getStatus, "reserve")
                    .set(Worklist::getStatus, "standby")
                    .set(Worklist::getUpdatedAt, now));
            maybeWakeOfflineDevice(actualSn);
            return;
        }
        LocalDateTime reserved = w.getTimeReserve() == null ? now.minusSeconds(60) : w.getTimeReserve();
        if (reserved.isAfter(now)) {
            return;
        }
        submitWorklist(w.getId(), () -> claimAndExecute(w, device, LocalDateTime.now()));
    }

    private LambdaUpdateWrapper<Worklist> snapshotCondition(Worklist w) {
        LambdaUpdateWrapper<Worklist> condition = new LambdaUpdateWrapper<Worklist>()
                .eq(Worklist::getId, w.getId())
                .eq(Worklist::getSn, w.getSn())
                .in(Worklist::getStatus, "standby", "reserve")
                .eq(Worklist::getActive, 1);
        return versionCondition(condition, w.getUpdatedAt());
    }

    private LambdaUpdateWrapper<Worklist> versionCondition(LambdaUpdateWrapper<Worklist> condition,
                                                            LocalDateTime version) {
        return version == null ? condition.isNull(Worklist::getUpdatedAt)
                : condition.eq(Worklist::getUpdatedAt, version);
    }

    private LocalDateTime nextVersion(LocalDateTime previous) {
        LocalDateTime now = LocalDateTime.now().withNano(0);
        return previous != null && !now.isAfter(previous) ? previous.plusSeconds(1).withNano(0) : now;
    }

    /** 认领只接受仍与候选完全一致的权威 SN 和版本。 */
    private void claimAndExecute(Worklist w, Map<String, Object> device, LocalDateTime now) {
        String actualSn = device != null && device.get("sn") != null ? String.valueOf(device.get("sn")) : w.getSn();
        if (!actualSn.equals(w.getSn())) {
            return;
        }
        if (waitRegistry.isOrchestrationBusyByOtherThread(actualSn) && !activeBizExecs.containsKey(w.getId())) {
            Logs.debug(Logs.Module.CPE_WORKLIST, "同 SN 正在执行其他编排，延后抢占工单 id={} sn={}", w.getId(), actualSn);
            return;
        }
        LambdaUpdateWrapper<Worklist> cas = snapshotCondition(w)
                .set(Worklist::getStatus, "sending")
                .set(Worklist::getTimeExecStart, now)
                .set(Worklist::getUpdatedAt, nextVersion(w.getUpdatedAt()));
        if (device != null) {
            if (device.get("isp") != null) {
                cas.set(Worklist::getIsp, String.valueOf(device.get("isp")));
            }
            if (device.get("device_type") != null) {
                cas.set(Worklist::getDomain, String.valueOf(device.get("device_type")));
            }
        }
        if (worklistMapper.update(null, cas) == 0) {
            return;
        }
        ClaimProgress progress = new ClaimProgress();
        try {
            Worklist fresh = worklistMapper.selectById(w.getId());
            if (fresh == null) {
                throw new IllegalStateException("认领后的工单不存在");
            }
            applyDeviceExtras(actualSn, fresh.getRoomNo(), fresh.getRemark());
            Map<String, Object> freshDev = store.findDevice(actualSn);
            executeClaimed(fresh, bizTemplateIdOf(fresh), freshDev != null ? freshDev : device, progress);
        } catch (Exception e) {
            Logs.error(Logs.Module.CPE_WORKLIST, "工单下发异常", e, "id", w.getId());
            if (progress.submitted) {
                abnormal(w, "下发结果未知，需人工确认: " + e.getMessage());
            } else {
                worklistMapper.update(null, new LambdaUpdateWrapper<Worklist>()
                        .eq(Worklist::getId, w.getId()).eq(Worklist::getSn, actualSn)
                        .eq(Worklist::getStatus, "sending")
                        .set(Worklist::getStatus, "standby")
                        .set(Worklist::getTimeReserve, LocalDateTime.now().plusSeconds(30))
                        .set(Worklist::getResult, "下发前异常，30 秒后重试: " + e.getMessage())
                        .set(Worklist::getUpdatedAt, nextVersion(w.getUpdatedAt())));
            }
        }
    }

    /** 实际执行入口：绑定了业务模板/配置模板的工单（含复位下发/重启下发）均执行模板下发；仅未绑定模板的纯复位/重启单走裸 RPC */
    private void executeClaimed(Worklist w, Long bizTemplateId, Map<String, Object> device, ClaimProgress progress) {
        if (bizTemplateId != null) {
            runBizDelivery(w, bizTemplateId, progress);
        } else if (w.getWorklistName() != null && !w.getWorklistName().isBlank()) {
            runTemplateDelivery(w, device, progress);
        } else if ("reset".equals(w.getBizType()) || "reboot".equals(w.getBizType())) {
            runRpcDelivery(w, "reboot".equals(w.getBizType()), progress);
        } else {
            runTemplateDelivery(w, device, progress);
        }
    }

    /** 配置模板意图下发 */
    private void runTemplateDelivery(Worklist w, Map<String, Object> device, ClaimProgress progress) {
        Map<String, String> values = readValues(w);
        values.remove("bizTemplateId");
        String explicitTpl = values.remove("__templateId");

        Long tpl = parseLongQuietly(explicitTpl);
        if (tpl == null) {
            tpl = defaultTemplateId(w.getWorklistName());
        }

        Map<String, Object> fields = new LinkedHashMap<>();
        boolean incremental = false;
        if (tpl != null && templateResolver.findView(tpl) != null) {
            fields.putAll(templateResolver.fieldsOf(tpl));
            incremental = templateResolver.incrementalOf(tpl);
        } else {
            // 即使未建配置模板行，也允许直接用工单录入的业务变量 + 默认定义下发
            for (Map<String, Object> def : TemplateFieldDefs.FIELD_DEFS) {
                if (String.valueOf(def.get("category")).equalsIgnoreCase(w.getWorklistName())
                        && def.get("defaultValue") != null) {
                    fields.put(String.valueOf(def.get("key")), def.get("defaultValue"));
                }
            }
        }

        values.forEach((k, v) -> {
            if (v != null && !v.isBlank()) {
                fields.put(k, v);
            }
        });
        String room = (w.getRoomNo() != null && !w.getRoomNo().isBlank())
                ? w.getRoomNo().trim() : (device == null ? null : (String) device.get("room_no"));
        String desc = (w.getRemark() != null && !w.getRemark().isBlank())
                ? w.getRemark().trim() : (device == null ? null : (String) device.get("remark"));
        fields.replaceAll((k, v) -> v instanceof String s ? WorklistVariables.resolveField(k, s, room, desc) : v);

        WorklistStepRecord step = addStep(w.getId(),
                "意图下发: " + w.getWorklistName(), "IntentDelivery", fields);
        long startMs = System.currentTimeMillis();
        progress.submitted = true;
        Map<String, Object> result = intentDeliveryService.deliver(
                w.getSn(), w.getWorklistName(), fields, incremental, w.getUsername());
        long duration = System.currentTimeMillis() - startMs;
        boolean ok = Boolean.TRUE.equals(result.get("success"));
        finishStep(step, ok, duration, toJson(result));
        if (ok) {
            succeed(w, verifySummary(result));
        } else if (Boolean.TRUE.equals(result.get("busy"))) {
            deferBusy(w, String.valueOf(result.get("error")));
        } else {
            failOrRetry(w, String.valueOf(result.get("error")));
        }
    }

    private String verifySummary(Map<String, Object> result) {
        Object v = result.get("verified");
        if (v == null) {
            return null;
        }
        return switch (String.valueOf(v)) {
            case "yes" -> "回读确认 " + result.get("verifyTotal") + " 个参数全部生效";
            case "partial" -> "回读不一致 " + result.get("verifyDiff") + "/" + result.get("verifyTotal")
                    + " 个参数，详见步骤记录";
            case "unknown" -> "回读确认未完成";
            default -> null;
        };
    }

    /** 业务模板整包下发（若前次超时但整包仍在运行，重试时继续跟踪原执行记录，绝不并发起第二路整包） */
    private void runBizDelivery(Worklist w, Long bizTemplateId, ClaimProgress progress) {
        WorklistStepRecord step = addStep(w.getId(),
                "整包下发 · 业务模板", "BizTemplate", Map.of("templateId", bizTemplateId));
        try {
            Long execId = activeBizExecs.get(w.getId());
            if (execId != null) {
                progress.submitted = true;
            }
            if (execId == null) {
                Map<String, String> rawVals = readValues(w);
                rawVals.remove("bizTemplateId");
                rawVals.remove("__templateId");
                Map<String, Map<String, String>> itemOverrides = new HashMap<>();
                if (!rawVals.isEmpty()) {
                    itemOverrides.put("*", rawVals);
                }
                Set<Integer> skipIndexes = bizSucceededIndexes.getOrDefault(w.getId(), Set.of());
                execId = bizExecutionService.execute(bizTemplateId, w.getSn(),
                        itemOverrides, w.getRoomNo(), w.getUsername(), w.getId(), skipIndexes);
                activeBizExecs.put(w.getId(), execId);
                progress.submitted = true;
            }
            long deadline = System.nanoTime() + Duration.ofMillis(bizExecutionTimeoutMs()).toNanos();
            long backoffMs = 1000;
            Map<String, Object> exec = null;
            while (System.nanoTime() < deadline) {
                try {
                    String status = bizExecutionService.statusOf(execId);
                    if ("success".equals(status) || "fail".equals(status) || "partial".equals(status)) {
                        exec = bizExecutionService.execution(execId);
                        break;
                    }
                } catch (Exception e) {
                    Logs.warn(Logs.Module.CPE_WORKLIST, "子整包状态查询失败，继续对账 id={} execId={}", w.getId(), execId);
                }
                long remain = (deadline - System.nanoTime()) / 1_000_000;
                if (remain <= 0) {
                    break;
                }
                BizTemplateExecutionService.AwaitResult result = bizExecutionService.awaitExecution(
                        execId, Duration.ofMillis(Math.min(2000L, remain)));
                if (result == BizTemplateExecutionService.AwaitResult.INTERRUPTED) {
                    throw new InterruptedException();
                }
                if (result == BizTemplateExecutionService.AwaitResult.UNTRACKED
                        || result == BizTemplateExecutionService.AwaitResult.COMPLETED) {
                    waitForBizPoll(Math.min(backoffMs, Math.max(0, (deadline - System.nanoTime()) / 1_000_000)));
                    backoffMs = backoffMs == 1000 ? 2000 : 5000;
                }
            }
            if (exec == null) {
                step.setStatus("fail");
                step.setErrorMsg("子整包状态未知，需人工确认，执行记录 " + execId);
                stepMapper.updateById(step);
                abnormal(w, "子整包状态未知，需人工确认，执行记录 " + execId);
                return;
            }
            activeBizExecs.remove(w.getId(), execId);
            String status = String.valueOf(exec.get("status"));
            boolean ok = "success".equals(status);
            String summary = "成员 成功" + exec.get("successCount") + "/失败" + exec.get("failCount")
                    + "，执行记录 " + execId;
            finishStep(step, ok, null, toJson(exec.get("results")));
            if (ok) {
                succeed(w, summary);
            } else {
                recordSucceededBizIndexes(w.getId(), exec.get("results"));
                failOrRetry(w, "整包下发未全部成功: " + summary);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finishStep(step, false, null, "整包下发被中断");
            abnormal(w, "子整包状态未知，需人工确认（等待被中断）");
        } catch (BusinessException e) {
            finishStep(step, false, null, e.getMessage());
            if (e.getMessage() != null && (e.getMessage().contains("已有整包下发正在执行")
                    || e.getMessage().contains("队列繁忙"))) {
                deferBusy(w, e.getMessage());
            } else {
                fail(w, e.getMessage());
            }
        } catch (Exception e) {
            finishStep(step, false, null, e.getMessage());
            throw e;
        }
    }

    long bizExecutionTimeoutMs() {
        return BIZ_EXEC_TIMEOUT_MS;
    }

    void waitForBizPoll(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }

    private void recordSucceededBizIndexes(Long worklistId, Object rawResults) {
        if (!(rawResults instanceof List<?> list)) {
            return;
        }
        Set<Integer> okSet = bizSucceededIndexes.computeIfAbsent(worklistId, k -> ConcurrentHashMap.newKeySet());
        boolean hasFailedBefore = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) instanceof Map<?, ?> row) {
                String st = String.valueOf(row.get("status"));
                Object catObj = row.get("category");
                String cat = catObj == null ? "" : String.valueOf(catObj).trim().toUpperCase(Locale.ROOT);
                if ("success".equals(st)) {
                    // 若前面已有成员失败，排在后面的 OTHER（如「下发业务完成后重启光猫」）不记入跳过集，
                    // 确保后续重试补齐前面失败项后，收尾重启仍会再执行一次使全部配置最终生效
                    if ("OTHER".equals(cat) && hasFailedBefore) {
                        continue;
                    }
                    Object idxObj = row.get("index");
                    int idx = idxObj instanceof Number n ? n.intValue() : i;
                    okSet.add(idx);
                } else if (!"skipped".equals(st)) {
                    hasFailedBefore = true;
                }
            }
        }
    }

    /** 复位 / 重启工单 */
    private void runRpcDelivery(Worklist w, boolean reboot, ClaimProgress progress) {
        String rpc = reboot ? "Reboot" : "FactoryReset";
        String comment = reboot ? "重启设备" : "恢复出厂";
        WorklistStepRecord step = addStep(w.getId(), comment, rpc, Map.of());
        try {
            progress.submitted = true;
            long taskId = taskService.createTask(w.getSn(), rpc, Map.of(), "worklist");
            Map<String, Object> task = taskService.awaitTask(taskId, 200);
            String status = task == null ? null : String.valueOf(task.get("status"));
            if ("queued".equals(status)) {
                taskService.cancelQueuedTask(taskId, w.getSn(), "工单等待超时取消排队任务");
                task = store.getTask(taskId);
                status = task == null ? null : String.valueOf(task.get("status"));
            }
            boolean ok = "success".equals(status) || "done".equals(status);
            finishStep(step, ok, null, task == null ? null : String.valueOf(task.get("result_content")));
            if (ok) {
                succeed(w, null);
            } else {
                fail(w, task == null ? "任务超时未完成" : String.valueOf(
                        task.getOrDefault("fault_string", task.get("status"))));
            }
        } catch (Exception e) {
            finishStep(step, false, null, e.getMessage());
            abnormal(w, "下发结果未知，需人工确认: " + e.getMessage());
        }
    }

    private Long bizTemplateIdOf(Worklist w) {
        return parseLongQuietly(readValues(w).get("bizTemplateId"));
    }

    private static Long parseLongQuietly(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return Long.valueOf(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 未指定模板时按业务类型取第一条已启用模板 */
    private Long defaultTemplateId(String category) {
        try {
            List<Map<String, Object>> templates = templateResolver.list(category, null);
            for (Map<String, Object> t : templates) {
                if (Boolean.TRUE.equals(t.get("enabled")) && t.get("id") != null) {
                    return Long.valueOf(String.valueOf(t.get("id")));
                }
            }
            return null;
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_WORKLIST, "按业务类型查找模板失败: category={}, err={}", category, e.getMessage());
            return null;
        }
    }

    public record OrderExtras(String bizType, String roomNo,
                              String extra, String remark, Boolean active,
                              Long bizTemplateId, String bizTemplateName) {
    }

    public record OrderUpdate(String sn, String roomNo, String worklistType,
                              String extra, String remark, Boolean active) {
    }

    private boolean inFlight(String status) {
        return "sending".equals(status) || "running".equals(status) || "bind".equals(status);
    }

    private boolean pending(String status) {
        return "build".equals(status) || "standby".equals(status) || "reserve".equals(status);
    }

    public Worklist update(Long id, OrderUpdate cmd) {
        Worklist w = worklistMapper.selectById(id);
        if (w == null) {
            throw new BusinessException("工单不存在: " + id);
        }
        if (inFlight(w.getStatus())) {
            throw new BusinessException("工单正在执行，暂不能修改");
        }
        LocalDateTime now = nextVersion(w.getUpdatedAt());
        LambdaUpdateWrapper<Worklist> uw = versionCondition(new LambdaUpdateWrapper<Worklist>()
                .eq(Worklist::getId, id)
                .notIn(Worklist::getStatus, "sending", "running", "bind")
                .set(Worklist::getUpdatedAt, now), w.getUpdatedAt());

        if (cmd.sn() != null && !cmd.sn().isBlank() && !cmd.sn().trim().equals(w.getSn())) {
            if (!pending(w.getStatus())) {
                throw new BusinessException("工单已执行，设备标识不能再改");
            }
            Map<String, Object> device = resolveDevice(cmd.sn);
            String newSn = device != null ? String.valueOf(device.get("sn")) : cmd.sn.trim();
            w.setSn(newSn);
            uw.set(Worklist::getSn, newSn);
            if (device != null) {
                w.setIsp((String) device.get("isp"));
                w.setDomain((String) device.get("device_type"));
                uw.set(Worklist::getIsp, w.getIsp());
                uw.set(Worklist::getDomain, w.getDomain());
            }
        }
        if (cmd.roomNo() != null) {
            String v = cmd.roomNo().isBlank() ? null : cmd.roomNo().trim();
            w.setRoomNo(v);
            uw.set(Worklist::getRoomNo, v);
        }
        if (cmd.remark() != null) {
            String v = cmd.remark().isBlank() ? null : cmd.remark().trim();
            w.setRemark(v);
            uw.set(Worklist::getRemark, v);
        }
        if (cmd.worklistType() != null && !cmd.worklistType().isBlank()
                && (pending(w.getStatus()) || w.getBizType() == null)) {
            w.setBizType(cmd.worklistType().trim());
            uw.set(Worklist::getBizType, w.getBizType());
        }
        if (cmd.extra() != null) {
            String v = cmd.extra().isBlank() ? null : cmd.extra().trim();
            w.setExtra(v);
            uw.set(Worklist::getExtra, v);
        }
        if (cmd.active() != null) {
            w.setActive(cmd.active() ? 1 : 0);
            uw.set(Worklist::getActive, w.getActive());
            if (cmd.active() && "build".equals(w.getStatus())) {
                w.setStatus("standby");
                uw.set(Worklist::getStatus, "standby");
            }
        }
        if (worklistMapper.update(null, uw) == 0) {
            throw new BusinessException("工单已进入执行状态，暂不能修改");
        }
        applyDeviceExtras(w.getSn(), w.getRoomNo(), w.getRemark());
        w.setUpdatedAt(now);
        Logs.info(Logs.Module.CPE_WORKLIST, "修改工单: id={}, sn={}, status={}, roomNo={}", w.getId(), w.getSn(),
                w.getStatus(), w.getRoomNo());
        return Worklist.decorate(w);
    }

    public void delete(Long id) {
        Worklist w = worklistMapper.selectById(id);
        if (w == null) {
            return;
        }
        if (inFlight(w.getStatus())) {
            throw new BusinessException("工单正在执行，暂不能删除");
        }
        int deleted = worklistMapper.delete(new LambdaQueryWrapper<Worklist>()
                .eq(Worklist::getId, id)
                .notIn(Worklist::getStatus, "sending", "running", "bind"));
        if (deleted == 0) {
            if (worklistMapper.selectById(id) != null) {
                throw new BusinessException("工单正在执行，暂不能删除");
            }
            return;
        }
        attempts.remove(id);
        activeBizExecs.remove(id);
        bizSucceededIndexes.remove(id);
        stepMapper.delete(new LambdaQueryWrapper<WorklistStepRecord>()
                .eq(WorklistStepRecord::getWorklistId, id));
        Logs.info(Logs.Module.CPE_WORKLIST, "删除工单: id={}, sn={}, desc={}", id, w.getSn(), w.getWorklistDesc());
    }

    public WorklistStepRecord addStep(Long worklistId, String comment,
                                      String rpc, Object requestArgs) {
        Long count = stepMapper.selectCount(new LambdaQueryWrapper<WorklistStepRecord>()
                .eq(WorklistStepRecord::getWorklistId, worklistId));
        WorklistStepRecord step = new WorklistStepRecord();
        step.setWorklistId(worklistId);
        step.setStepIndex(count == null ? 0 : count.intValue());
        step.setComment(comment);
        step.setRpc(rpc);
        step.setRequestArgs(toJson(WorklistSecrets.mask(requestArgs)));
        step.setStatus("init");
        step.setCreatedAt(LocalDateTime.now());
        stepMapper.insert(step);
        return step;
    }

    private void finishStep(WorklistStepRecord step, boolean ok, Long durationMs, String response) {
        try {
            step.setStatus(ok ? "success" : "fail");
            step.setDurationMs(durationMs);
            String safeResp = response != null && response.length() > 16_384
                    ? response.substring(0, 16_380) + "..." : response;
            step.setResponseContent(safeResp);
            stepMapper.updateById(step);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_WORKLIST, "工单步骤回写失败: worklistId={}, err={}", step.getWorklistId(), e.getMessage());
        }
    }

    private void succeed(Worklist w, String summary) {
        attempts.remove(w.getId());
        activeBizExecs.remove(w.getId());
        bizSucceededIndexes.remove(w.getId());
        LocalDateTime now = LocalDateTime.now();
        worklistMapper.update(null, new LambdaUpdateWrapper<Worklist>()
                .eq(Worklist::getId, w.getId())
                .set(Worklist::getStatus, "success")
                .set(Worklist::getResult, summary)
                .set(Worklist::getTimeExecFinish, now)
                .set(Worklist::getUpdatedAt, now));
        Logs.info(Logs.Module.CPE_WORKLIST, "工单下发成功: id={}, sn={}", w.getId(), w.getSn());
    }

    /** 同设备锁竞争/队列繁忙时延后 15 秒，不消耗重试次数 */
    private void deferBusy(Worklist w, String reason) {
        LocalDateTime now = LocalDateTime.now();
        worklistMapper.update(null, new LambdaUpdateWrapper<Worklist>()
                .eq(Worklist::getId, w.getId())
                .set(Worklist::getStatus, "reserve")
                .set(Worklist::getTimeReserve, now.plusSeconds(15))
                .set(Worklist::getResult, "设备忙碌，15 秒后继续执行: " + reason)
                .set(Worklist::getUpdatedAt, now));
        Logs.info(Logs.Module.CPE_WORKLIST, "工单因设备忙碌延后 15 秒（不扣重试次数）: id={}, sn={}", w.getId(), w.getSn());
    }

    private void failOrRetry(Worklist w, String reason) {
        int n = attempts.merge(w.getId(), 1, Integer::sum);
        if (n < MAX_ATTEMPTS) {
            long backoffSec = n == 1 ? 30 : 120;
            LocalDateTime now = LocalDateTime.now();
            worklistMapper.update(null, new LambdaUpdateWrapper<Worklist>()
                    .eq(Worklist::getId, w.getId())
                    .set(Worklist::getStatus, "reserve")
                    .set(Worklist::getTimeReserve, now.plusSeconds(backoffSec))
                    .set(Worklist::getResult, "第 " + n + " 次下发失败，" + backoffSec + " 秒后重试: " + reason)
                    .set(Worklist::getUpdatedAt, now));
            Logs.info(Logs.Module.CPE_WORKLIST, "工单转入重试: id={}, 第{}次, {}秒后重试, 原因={}", w.getId(), n, backoffSec, reason);
            return;
        }
        attempts.remove(w.getId());
        fail(w, "重试 " + MAX_ATTEMPTS + " 次仍失败: " + reason);
    }

    private void fail(Worklist w, String reason) {
        attempts.remove(w.getId());
        activeBizExecs.remove(w.getId());
        bizSucceededIndexes.remove(w.getId());
        LocalDateTime now = LocalDateTime.now();
        worklistMapper.update(null, new LambdaUpdateWrapper<Worklist>()
                .eq(Worklist::getId, w.getId())
                .set(Worklist::getStatus, "fail")
                .set(Worklist::getResult, reason)
                .set(Worklist::getTimeExecFinish, now)
                .set(Worklist::getUpdatedAt, now));
        Logs.warn(Logs.Module.CPE_WORKLIST, "工单下发失败: id={}, err={}", w.getId(), reason);
    }

    private void abnormal(Worklist w, String reason) {
        attempts.remove(w.getId());
        LocalDateTime now = LocalDateTime.now();
        worklistMapper.update(null, new LambdaUpdateWrapper<Worklist>()
                .eq(Worklist::getId, w.getId()).eq(Worklist::getSn, w.getSn())
                .eq(Worklist::getStatus, "sending")
                .set(Worklist::getStatus, "abnormal").set(Worklist::getResult, reason)
                .set(Worklist::getTimeExecFinish, now).set(Worklist::getUpdatedAt, now));
        Logs.warn(Logs.Module.CPE_WORKLIST, "工单结果未知 id={} 原因={}", w.getId(), reason);
    }

    public Map<String, String> readValues(Worklist worklist) {
        if (worklist == null || worklist.getParameters() == null || worklist.getParameters().isBlank()) {
            return new HashMap<>();
        }
        try {
            return objectMapper.readValue(worklist.getParameters(),
                    new TypeReference<Map<String, String>>() {
                    });
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_WORKLIST, "工单参数解析失败，按空处理", e, "id", worklist.getId());
            return new HashMap<>();
        }
    }

    public String requireOperableSn(String identifier) {
        Map<String, Object> device = resolveDevice(identifier);
        String sn = device == null ? identifier.trim() : String.valueOf(device.get("sn"));
        requireOperableTarget(device, sn);
        return sn;
    }

    private void requireOperableTarget(Map<String, Object> device, String sn) {
        var user = UserContext.get();
        if (user == null) {
            return;
        }
        if (device == null && !user.isAdmin()) {
            throw new BusinessException(403, "非管理员请使用已上线设备的 SN 创建工单");
        }
    }

    /** 按 SN 精确查找，未命中则按 MAC / LOID 参数值反查设备台账 */
    private Map<String, Object> resolveDevice(String identifier) {
        if (identifier == null || identifier.isBlank()) {
            return null;
        }
        String key = identifier.trim();
        try {
            Map<String, Object> direct = store.findDevice(key);
            if (direct != null) {
                return direct;
            }
        } catch (Exception ignore) {
        }
        try {
            List<String> sns = store.findSnsByParamValue(key);
            if (sns.size() == 1) {
                return store.findDevice(sns.get(0));
            }
            if (sns.size() > 1) {
                Logs.warn(Logs.Module.CPE_WORKLIST, "设备标识匹配到多台设备，拒绝模糊下发: identifier={}, matched={}", key, sns);
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    private String toJson(Object value) {
        if (value == null) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_WORKLIST, "参数序列化失败，存空对象", e);
            return "{}";
        }
    }
}
