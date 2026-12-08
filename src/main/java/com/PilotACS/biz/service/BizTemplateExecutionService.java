package com.PilotACS.biz.service;

import com.PilotACS.cpe.util.BatchSnUtils;
import com.PilotACS.biz.entity.BizTemplate;
import com.PilotACS.biz.entity.BizTemplateExecution;
import com.PilotACS.biz.entity.BizTemplateItem;
import com.PilotACS.biz.mapper.BizTemplateExecutionMapper;
import com.PilotACS.biz.mapper.BizTemplateMapper;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.PilotACS.cpe.service.TaskWaitRegistry;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.template.exec.IntentDeliveryService;
import com.PilotACS.worklist.service.WorklistVariables;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/** 业务模板整包独立下发执行器：把多张配置模板合并在单次编排会话内按序下发，仅记录到 biz_template_execution，不污染工单表。 */
@Service
@RequiredArgsConstructor
public class BizTemplateExecutionService {

    private static final int MIN_DELIVERY_CONCURRENCY = 128;
    private static final int MAX_DELIVERY_CONCURRENCY = 512;
    private static final int MAX_PENDING_TASKS = 2048;

    private static final Set<String> WAN_SENSITIVE_WILDCARD_KEYS = Set.of(
            "vlan_id", "service_list", "username", "password",
            "external_ip", "subnet_mask", "default_gateway", "bind_ports", "bridge_type");

    private record MemberConfig(Map<String, Object> view, Map<String, Object> fields, boolean incremental) {
    }

    private record PreparedTemplate(BizTemplate template, List<BizTemplateItem> items, Map<Long, MemberConfig> configs) {
    }

    private final BizTemplateMapper templateMapper;
    private final BizTemplateExecutionMapper executionMapper;
    private final BizTemplateService bizTemplateService;
    private final ConfigTemplateResolver templateResolver;
    private final IntentDeliveryService intentDeliveryService;
    private final CpeStore store;
    private final TaskWaitRegistry waitRegistry;
    private final ObjectMapper objectMapper;
    private final com.PilotACS.cpe.config.CpeProperties cpeProps;

    static final class ExecSlot {
        final long token;
        final AtomicLong execId = new AtomicLong();

        ExecSlot(long token) {
            this.token = token;
        }
    }

    public enum AwaitResult { COMPLETED, TIMEOUT, UNTRACKED, INTERRUPTED }

    private final AtomicLong slotSequence = new AtomicLong();
    private final ConcurrentHashMap<String, ExecSlot> runningBySn = new ConcurrentHashMap<>();
    /** 整包执行完成即时信号（供工单调度毫秒级唤醒，替代 500ms 轮询查库） */
    private final ConcurrentHashMap<Long, CompletableFuture<Void>> completionWaiters = new ConcurrentHashMap<>();
    private final AtomicInteger pendingAndActive = new AtomicInteger();

    /** 虚拟线程整包执行器（由信号量控制并发台数，默认至少 64 台并行满足 50+ 台单波次下发，队列上限 1024 防爆） */
    private volatile ExecutorService executor;
    private volatile Semaphore concurrencyPermits;

    @jakarta.annotation.PostConstruct
    void initExecutor() {
        ensureExecutor();
    }

    private synchronized void ensureExecutor() {
        if (executor != null && !executor.isShutdown()) {
            return;
        }
        int configured = cpeProps == null ? MIN_DELIVERY_CONCURRENCY : cpeProps.getDeliveryThreads();
        int concurrency = Math.min(MAX_DELIVERY_CONCURRENCY, Math.max(MIN_DELIVERY_CONCURRENCY, configured));
        concurrencyPermits = new Semaphore(concurrency);
        executor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("biz-template-exec-", 1).factory());
    }

    @PreDestroy
    public void shutdown() {
        if (executor != null) {
            executor.shutdownNow();
        }
        for (CompletableFuture<Void> f : completionWaiters.values()) {
            f.complete(null);
        }
        completionWaiters.clear();
    }

    /** 等待某条整包执行记录结束（事件唤醒，供 WorklistDeliveryService 替代固定 500ms sleep 轮询） */
    public AwaitResult awaitExecution(Long execId, Duration timeout) {
        CompletableFuture<Void> future = completionWaiters.get(execId);
        if (future == null) {
            return AwaitResult.UNTRACKED;
        }
        try {
            future.get(Math.max(0, timeout.toMillis()), TimeUnit.MILLISECONDS);
            return AwaitResult.COMPLETED;
        } catch (TimeoutException e) {
            return AwaitResult.TIMEOUT;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return AwaitResult.INTERRUPTED;
        } catch (ExecutionException e) {
            throw new IllegalStateException("整包完成信号异常", e);
        }
    }

    public AwaitResult awaitExecution(Long execId, long timeoutMs) {
        return awaitExecution(execId, Duration.ofMillis(timeoutMs));
    }

    public String statusOf(Long execId) {
        List<Object> statuses = executionMapper.selectObjs(new LambdaQueryWrapper<BizTemplateExecution>()
                .select(BizTemplateExecution::getStatus).eq(BizTemplateExecution::getId, execId));
        return statuses.isEmpty() ? null : String.valueOf(statuses.get(0));
    }

    private void signalCompletion(Long execId) {
        if (execId == null) {
            return;
        }
        CompletableFuture<Void> future = completionWaiters.remove(execId);
        if (future != null) {
            future.complete(null);
        }
    }

    /** 启动恢复：将上次进程异常退出遗留在 running 的整包执行记录收敛为失败 */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverStaleRunningOnStartup() {
        try {
            LocalDateTime now = LocalDateTime.now();
            int n = executionMapper.update(null, new LambdaUpdateWrapper<BizTemplateExecution>()
                    .eq(BizTemplateExecution::getStatus, "running")
                    .set(BizTemplateExecution::getStatus, "fail")
                    .set(BizTemplateExecution::getErrorMessage, "服务重启中断，未自动重放，请确认设备状态后重新下发")
                    .set(BizTemplateExecution::getFinishedAt, now));
            if (n > 0) {
                Logs.warn(Logs.Module.CPE_PUSH, "启动恢复：已将 {} 条遗留运行中整包记录标记为失败", n);
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "启动恢复整包执行状态失败: {}", e.getMessage());
        }
    }

    /** 提交整包下发，返回执行记录 id */
    public Long execute(Long templateId, String sn, Map<String, Map<String, String>> itemParams,
                        String roomNo, String username) {
        return execute(templateId, sn, itemParams, roomNo, username, null, Set.of());
    }

    public Long execute(Long templateId, String sn, Map<String, Map<String, String>> itemParams,
                        String roomNo, String username, Long linkedWorklistId) {
        return execute(templateId, sn, itemParams, roomNo, username, linkedWorklistId, Set.of());
    }

    public Long execute(Long templateId, String sn, Map<String, Map<String, String>> itemParams,
                        String roomNo, String username, Long linkedWorklistId, Set<Integer> skipIndexes) {
        PreparedTemplate prepared = prepareTemplate(templateId, itemParams);
        return submitOne(prepared, sn, itemParams, roomNo, username, skipIndexes);
    }

    /** 批量整包下发：模板校验与成员配置仅查库一次，多台设备单波次并发入池 */
    public Map<String, Object> executeBatch(Long templateId, List<String> sns,
                                            Map<String, Map<String, String>> itemParams,
                                            String roomNo, String username) {
        PreparedTemplate prepared = prepareTemplate(templateId, itemParams);
        List<String> uniqueSns = BatchSnUtils.normalizeBatchSns(sns, BatchSnUtils.MAX_BATCH_SNS);
        List<Map<String, Object>> rows = new ArrayList<>(uniqueSns.size());
        int submitted = 0;
        int failed = 0;
        for (String sn : uniqueSns) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sn", sn);
            try {
                Long execId = submitOne(prepared, sn, itemParams, roomNo, username, Set.of());
                row.put("executionId", execId);
                row.put("status", "running");
                row.put("errorMsg", null);
                submitted++;
            } catch (Exception e) {
                row.put("executionId", null);
                row.put("status", "fail");
                if (e instanceof BusinessException) {
                    row.put("errorMsg", e.getMessage());
                } else {
                    Logs.error(Logs.Module.CPE_PUSH, "批量整包受理失败", e, "sn", sn);
                    row.put("errorMsg", "内部错误");
                }
                failed++;
            }
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("submitted", submitted);
        out.put("failed", failed);
        out.put("rows", rows);
        return out;
    }

    private PreparedTemplate prepareTemplate(Long templateId, Map<String, Map<String, String>> itemParams) {
        BizTemplate template = templateMapper.selectById(templateId);
        if (template == null) {
            throw new BusinessException("业务模板不存在: " + templateId);
        }
        if (template.getEnabled() == null || !template.getEnabled()) {
            throw new BusinessException("业务模板已停用: " + template.getName());
        }
        List<BizTemplateItem> items = bizTemplateService.itemsOf(templateId);
        if (items.isEmpty()) {
            throw new BusinessException("业务模板没有任何成员，无法下发");
        }
        List<String> problems = bizTemplateService.validate(templateId);
        if (!problems.isEmpty()) {
            throw new BusinessException("模板校验未通过：" + String.join("；", problems));
        }

        // 预加载全部成员配置模板视图与默认字段，消除 N 台设备 * M 个成员的重复查库
        Set<Long> keys = new LinkedHashSet<>();
        for (BizTemplateItem it : items) {
            Long k = parseKey(it.getTemplateKey());
            if (k != null) {
                keys.add(k);
            }
        }
        Map<Long, Map<String, Object>> views = keys.isEmpty() ? Map.of() : templateResolver.findViewsBatch(keys);
        Map<Long, MemberConfig> configs = new LinkedHashMap<>(keys.size());
        for (Long k : keys) {
            Map<String, Object> view = views.get(k);
            if (view != null) {
                configs.put(k, new MemberConfig(view, templateResolver.fieldsOf(k), templateResolver.incrementalOf(k)));
            }
        }

        // 多 WAN 成员整包禁止通过通配符 * 覆盖 WAN 专有字段（防止多条 WAN 被写成相同 VLAN/业务）
        Map<String, String> wildcard = itemParams == null ? null : itemParams.get("*");
        if (wildcard != null && !wildcard.isEmpty()) {
            long wanCount = 0;
            for (BizTemplateItem it : items) {
                Long k = parseKey(it.getTemplateKey());
                MemberConfig mc = k == null ? null : configs.get(k);
                if (mc != null && String.valueOf(mc.view().get("category")).toUpperCase(Locale.ROOT).startsWith("WAN_")) {
                    wanCount++;
                }
            }
            if (wanCount > 1) {
                for (Map.Entry<String, String> we : wildcard.entrySet()) {
                    if (we.getKey() != null && we.getValue() != null && !we.getValue().isBlank()
                            && WAN_SENSITIVE_WILDCARD_KEYS.contains(we.getKey().trim().toLowerCase(Locale.ROOT))) {
                        throw new BusinessException(400,
                                "整包包含多条 WAN 成员，禁止使用通配符 * 覆盖字段 " + we.getKey() + "，请按成员模板 ID 分别传入");
                    }
                }
            }
        }
        return new PreparedTemplate(template, items, configs);
    }

    private Long submitOne(PreparedTemplate prepared, String sn, Map<String, Map<String, String>> itemParams,
                           String roomNo, String username, Set<Integer> skipIndexes) {
        BizTemplate template = prepared.template();
        List<BizTemplateItem> items = prepared.items();
        Map<Long, MemberConfig> configs = prepared.configs();

        ExecSlot slot = new ExecSlot(slotSequence.incrementAndGet());
        if (runningBySn.putIfAbsent(sn, slot) != null) {
            throw new BusinessException("设备 " + sn + " 已有整包下发正在执行，请等待完成后重试");
        }
        Long execId = null;
        boolean handedOff = false;
        try {
            if (roomNo != null && !roomNo.isBlank()) {
                try {
                    store.updateDeviceColumns(sn, Map.of("room_no", roomNo.trim()));
                } catch (Exception e) {
                    Logs.debug(Logs.Module.CPE_PUSH, "预同步设备房间号跳过 sn={}: {}", sn, e.getMessage());
                }
            }

            BizTemplateExecution exec = new BizTemplateExecution();
            exec.setTemplateId(template.getId());
            exec.setTemplateName(template.getName());
            exec.setSn(sn);
            exec.setStatus("running");
            exec.setUsername(username);
            exec.setTotalCount(items.size());
            exec.setFinishedCount(0);
            exec.setSuccessCount(0);
            exec.setFailCount(0);
            exec.setResult("[]");
            executionMapper.insert(exec);
            execId = exec.getId();
            slot.execId.set(execId);
            completionWaiters.put(execId, new CompletableFuture<>());

            boolean continueOnError = template.getContinueOnError() != null && template.getContinueOnError();
            Map<String, Map<String, String>> overrides = itemParams == null ? new HashMap<>() : itemParams;
            Set<Integer> skipSet = skipIndexes == null ? Set.of() : Set.copyOf(skipIndexes);
            final Long finalExecId = execId;
            try {
                submitBounded(finalExecId, sn, slot, items.size(),
                        () -> executeOwned(sn, slot, () -> {
                            try {
                                run(finalExecId, sn, items, configs, overrides,
                                        roomNo, username, continueOnError, skipSet);
                            } catch (Exception e) {
                                Logs.error(Logs.Module.CPE_PUSH, "整包预计算或执行异常", e, "execId", finalExecId);
                                finish(finalExecId, List.of(Map.of("status", "fail", "message", "执行异常")),
                                        0, items.size(), true);
                            }
                        }));
                handedOff = true;
            } catch (RejectedExecutionException ree) {
                throw new BusinessException(503, "整包下发队列繁忙，请稍后重试");
            }
            return execId;
        } finally {
            if (!handedOff) {
                executeOwned(sn, slot, () -> {
                    if (slot.execId.get() > 0) {
                        finish(slot.execId.get(), List.of(), 0, items.size(), true);
                    }
                });
            }
        }
    }

    private void executeOwned(String sn, ExecSlot slot, Runnable task) {
        try {
            task.run();
        } finally {
            runningBySn.remove(sn, slot);
            if (slot.execId.get() > 0) {
                signalCompletion(slot.execId.get());
            }
        }
    }

    private void submitBounded(Long execId, String sn, ExecSlot slot, int totalItems, Runnable task) {
        ensureExecutor();
        if (pendingAndActive.incrementAndGet() > MAX_PENDING_TASKS) {
            pendingAndActive.decrementAndGet();
            throw new RejectedExecutionException("整包下发队列已满: " + MAX_PENDING_TASKS);
        }
        Semaphore permits = concurrencyPermits;
        try {
            executor.execute(() -> {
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
                    if (!entered) {
                        executeOwned(sn, slot, () -> finish(execId, List.of(), 0, totalItems, true));
                    }
                } finally {
                    if (acquired && permits != null) {
                        permits.release();
                    }
                    pendingAndActive.decrementAndGet();
                }
            });
        } catch (RuntimeException e) {
            pendingAndActive.decrementAndGet();
            throw e;
        }
    }

    /** 后台串行执行整包，保持单次 CWMP 编排窗口、有限等待互斥锁并防止多 WAN 成员互相删除及重试误重放 */
    private void run(Long execId, String sn, List<BizTemplateItem> items,
                     Map<Long, MemberConfig> configs,
                     Map<String, Map<String, String>> overrides, String roomNo,
                     String username, boolean continueOnError,
                     Set<Integer> skipIndexes) {
        List<Map<String, Object>> results = new ArrayList<>();
        int success = 0;
        int fail = 0;
        boolean aborted = false;
        boolean seenWan = false;

        String effectiveRoom = roomNo;
        String effectiveDesc = null;
        try {
            Map<String, Object> dev = store.findDevice(sn);
            if (dev != null) {
                if (effectiveRoom == null || effectiveRoom.isBlank()) {
                    effectiveRoom = dev.get("room_no") == null ? null : String.valueOf(dev.get("room_no"));
                }
                effectiveDesc = dev.get("remark") == null ? null : String.valueOf(dev.get("remark"));
            }
        } catch (Exception ignore) {
        }

        // 预计算同频段 WiFi 成员顺序槽位（第1个 2.4G→SSID1、第2个 2.4G→SSID2；第1个 5.8G→首个 5G SSID、第2个→次个 5G SSID）
        // 以及同频段是否存在启用中的兄弟 WiFi（防止前序 WIFI_2.4_off 关闭 SSID1 时误关射频总开关或留下同名 SSID 冲突）
        Map<Integer, Integer> wifiBandSlots = new HashMap<>();
        int next24Slot = 0;
        int next58Slot = 0;
        boolean hasEnabled24 = false;
        boolean hasEnabled58 = false;
        java.util.Set<String> enabledSsids24 = new java.util.LinkedHashSet<>();
        java.util.Set<String> enabledSsids58 = new java.util.LinkedHashSet<>();
        for (int i = 0; i < items.size(); i++) {
            BizTemplateItem it = items.get(i);
            Long k = parseKey(it.getTemplateKey());
            MemberConfig mc = k == null ? null : configs.get(k);
            Map<String, Object> c = mc != null ? mc.view() : (k == null ? null : templateResolver.findView(k));
            if (c == null) {
                continue;
            }
            String cat = String.valueOf(c.get("category")).trim().toUpperCase(Locale.ROOT);
            if (!"WIFI_24G".equals(cat) && !"WIFI_58G".equals(cat)) {
                continue;
            }
            Map<String, String> allow = BizTemplateService.canonicalFieldKeys(cat);
            Map<String, Object> preFields = new LinkedHashMap<>(mc != null ? mc.fields() : templateResolver.fieldsOf(k));
            applyNormalizedParams(preFields, parseItemParams(it.getParams()), allow, false);
            Map<String, String> ex = overrides.get(it.getTemplateKey());
            if (ex != null) {
                applyNormalizedStrings(preFields, ex, allow, false);
            } else if (overrides.containsKey("*")) {
                applyNormalizedStrings(preFields, overrides.get("*"), allow, true);
            }
            Object expInst = preFields.get("wifi_instance");
            boolean hasExplicitInstance = expInst != null && !String.valueOf(expInst).trim().isEmpty();
            if (!hasExplicitInstance) {
                if ("WIFI_58G".equals(cat)) {
                    wifiBandSlots.put(i, next58Slot++);
                } else {
                    wifiBandSlots.put(i, next24Slot++);
                }
            }
            Object enObj = preFields.get("radio_enable");
            boolean enabled = enObj == null || !"false".equalsIgnoreCase(String.valueOf(enObj).trim());
            if (enabled) {
                if ("WIFI_58G".equals(cat)) {
                    hasEnabled58 = true;
                } else {
                    hasEnabled24 = true;
                }
                Object ssidObj = preFields.get("ssid");
                if (ssidObj instanceof String rawSsid && !rawSsid.isBlank()) {
                    try {
                        String resolvedSsid = WorklistVariables.resolveField("ssid", rawSsid, effectiveRoom, effectiveDesc);
                        if (resolvedSsid != null && !resolvedSsid.isBlank()) {
                            if ("WIFI_58G".equals(cat)) {
                                enabledSsids58.add(resolvedSsid.trim());
                            } else {
                                enabledSsids24.add(resolvedSsid.trim());
                            }
                        }
                    } catch (Exception ignore) {
                    }
                }
            }
        }

        ReentrantLock orchLock = waitRegistry.orchestrationLock(sn);
        boolean locked = false;
        try {
            locked = orchLock.tryLock(60, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!locked) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("status", "fail");
            row.put("message", "等待设备 " + sn + " 其他业务编排互斥锁超时(60s)");
            results.add(row);
            finish(execId, results, 0, items.size(), true);
            return;
        }
        waitRegistry.beginOrchestration(sn);
        try {
            for (int idx = 0; idx < items.size(); idx++) {
                BizTemplateItem item = items.get(idx);
                Long key = parseKey(item.getTemplateKey());
                MemberConfig mc = key == null ? null : configs.get(key);
                Map<String, Object> cfg = mc != null ? mc.view() : (key == null ? null : templateResolver.findView(key));
                String category = cfg == null ? "" : String.valueOf(cfg.get("category"));
                boolean isWan = category.toUpperCase(Locale.ROOT).startsWith("WAN_");

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("index", idx);
                row.put("templateKey", item.getTemplateKey());
                row.put("name", cfg == null ? "(模板已删除)" : cfg.get("name"));
                row.put("category", category);
                row.put("categoryLabel", cfg == null ? "" : cfg.get("categoryLabel"));

                if (skipIndexes.contains(idx)) {
                    if (isWan) {
                        seenWan = true;
                    }
                    row.put("status", "success");
                    row.put("skippedReplay", true);
                    row.put("message", "前次执行已成功，重试自动跳过（不重复下发）");
                    results.add(row);
                    success++;
                    persist(execId, results, success, fail, item.getTemplateKey());
                    continue;
                }

                executionMapper.update(null, new LambdaUpdateWrapper<BizTemplateExecution>()
                        .eq(BizTemplateExecution::getId, execId)
                        .set(BizTemplateExecution::getCurrentKey, item.getTemplateKey()));

                if (aborted || cfg == null) {
                    row.put("status", aborted ? "skipped" : "fail");
                    row.put("message", aborted ? "前序成员失败，已跳过" : "配置模板不存在: " + item.getTemplateKey());
                    results.add(row);
                    if (!aborted) {
                        fail++;
                        if (!continueOnError) {
                            aborted = true;
                        }
                    }
                    persist(execId, results, success, fail, null);
                    continue;
                }

                // 三层参数合并（大小写无关归一键，* 通配符仅作用于当前类别声明的字段）
                Map<String, String> allowedKeys = BizTemplateService.canonicalFieldKeys(category);
                Map<String, Object> fields = new LinkedHashMap<>(mc != null ? mc.fields() : templateResolver.fieldsOf(key));
                applyNormalizedParams(fields, parseItemParams(item.getParams()), allowedKeys, false);
                Map<String, String> exactOverride = overrides.get(item.getTemplateKey());
                if (exactOverride != null) {
                    applyNormalizedStrings(fields, exactOverride, allowedKeys, false);
                } else if (overrides.containsKey("*")) {
                    applyNormalizedStrings(fields, overrides.get("*"), allowedKeys, true);
                }
                final String rRoom = effectiveRoom;
                final String rDesc = effectiveDesc;
                try {
                    fields.replaceAll((k, v) -> v instanceof String s ? WorklistVariables.resolveField(k, s, rRoom, rDesc) : v);
                } catch (BusinessException ve) {
                    row.put("status", "fail");
                    row.put("message", ve.getMessage());
                    results.add(row);
                    fail++;
                    boolean fatal = !continueOnError && (isWan || category.isBlank());
                    if (fatal) {
                        aborted = true;
                    }
                    persist(execId, results, success, fail, item.getTemplateKey());
                    continue;
                }

                boolean incremental = (mc != null ? mc.incremental() : templateResolver.incrementalOf(key)) || (isWan && seenWan);
                if (isWan) {
                    seenWan = true;
                }
                String upperCategory = category.trim().toUpperCase(Locale.ROOT);
                if ("WIFI_24G".equals(upperCategory) || "WIFI_58G".equals(upperCategory)) {
                    boolean b5 = "WIFI_58G".equals(upperCategory);
                    Integer slot = wifiBandSlots.get(idx);
                    if (slot != null) {
                        fields.put("__band_slot", String.valueOf(slot));
                    }
                    if (b5 ? hasEnabled58 : hasEnabled24) {
                        fields.put("__band_has_enabled_sibling", "true");
                    }
                    java.util.Set<String> sibSsids = b5 ? enabledSsids58 : enabledSsids24;
                    if (!sibSsids.isEmpty() && "false".equalsIgnoreCase(String.valueOf(fields.get("radio_enable")))) {
                        fields.put("__band_sibling_ssids", String.join("\n", sibSsids));
                    }
                }

                Map<String, Object> result = intentDeliveryService.deliver(sn, category, fields,
                        incremental, username);
                boolean ok = Boolean.TRUE.equals(result.get("success"));
                Logs.info(Logs.Module.CPE_PUSH, "整包成员 execId={} sn={} 模板={}({}) 增量={} 结果={}{}",
                        execId, sn, row.get("name"), category, incremental, ok ? "成功" : "失败",
                        ok ? "" : "，原因=" + result.get("error"));
                row.put("status", ok ? "success" : "fail");
                row.put("message", ok ? "下发成功" : String.valueOf(result.get("error")));
                row.put("detail", result.get("detail"));
                results.add(row);
                if (ok) {
                    success++;
                } else {
                    fail++;
                    // 仅基础 WAN 连接失败时中止整包；WiFi/SIP/LAN/OTHER 失败继续执行后续成员（避免单频光猫 5.8G 失败连带跳过 SIP 与重启）
                    boolean fatal = !continueOnError && (isWan || category.isBlank());
                    if (fatal) {
                        aborted = true;
                    } else if (!continueOnError) {
                        Logs.warn(Logs.Module.CPE_PUSH, "非基础成员失败，继续后续成员 execId={} sn={} 模板={}({}) 原因={}",
                                execId, sn, row.get("name"), category, result.get("error"));
                    }
                }
                persist(execId, results, success, fail, item.getTemplateKey());

                if (ok && roomNo != null && !roomNo.isBlank() && success == 1) {
                    try {
                        store.updateDeviceColumns(sn, Map.of("room_no", roomNo.trim()));
                    } catch (Exception e) {
                        Logs.warn(Logs.Module.CPE_PUSH, "房间号同步失败 sn={}: {}", sn, e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            Logs.error(Logs.Module.CPE_PUSH, "业务模板整包下发异常", e, "execId", execId);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("status", "fail");
            row.put("message", "执行异常: " + e.getMessage());
            results.add(row);
            fail++;
        } finally {
            waitRegistry.endOrchestration(sn);
            orchLock.unlock();
        }
        finish(execId, results, success, fail, aborted);
    }

    private static void applyNormalizedParams(Map<String, Object> target, Map<String, Object> source,
                                              Map<String, String> allowedKeys, boolean filterByAllowed) {
        source.forEach((k, v) -> {
            if (k == null || v == null) {
                return;
            }
            String canonical = allowedKeys.get(k.trim().toLowerCase(Locale.ROOT));
            if (canonical != null) {
                target.put(canonical, v);
            } else if (!filterByAllowed) {
                target.put(k, v);
            }
        });
    }

    private static void applyNormalizedStrings(Map<String, Object> target, Map<String, String> source,
                                               Map<String, String> allowedKeys, boolean filterByAllowed) {
        if (source == null) {
            return;
        }
        source.forEach((k, v) -> {
            if (k == null || v == null || v.isBlank()) {
                return;
            }
            String canonical = allowedKeys.get(k.trim().toLowerCase(Locale.ROOT));
            if (canonical != null) {
                target.put(canonical, v);
            } else if (!filterByAllowed) {
                target.put(k, v);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseItemParams(String json) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (json == null || json.isBlank()) {
            return out;
        }
        try {
            Map<String, Object> parsed = objectMapper.readValue(json, Map.class);
            if (parsed != null) {
                parsed.forEach((k, v) -> {
                    if (k == null || v == null) {
                        return;
                    }
                    if (v instanceof java.util.Collection<?> c && c.isEmpty()) {
                        return;
                    }
                    if (v instanceof Map<?, ?> m && m.isEmpty()) {
                        return;
                    }
                    if (!String.valueOf(v).isBlank()) {
                        out.put(k, v);
                    }
                });
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "成员覆盖参数解析失败: {}", e.getMessage());
        }
        return out;
    }

    /** 增量保存执行进度 */
    private void persist(Long execId, List<Map<String, Object>> results, int success, int fail, String currentKey) {
        LambdaUpdateWrapper<BizTemplateExecution> uw = new LambdaUpdateWrapper<BizTemplateExecution>()
                .eq(BizTemplateExecution::getId, execId)
                .set(BizTemplateExecution::getFinishedCount, success + fail)
                .set(BizTemplateExecution::getSuccessCount, success)
                .set(BizTemplateExecution::getFailCount, fail)
                .set(BizTemplateExecution::getResult, writeJson(results));
        if (currentKey != null) {
            uw.set(BizTemplateExecution::getCurrentKey, currentKey);
        }
        executionMapper.update(null, uw);
    }

    /** 收尾：更新执行记录状态（独立整包下发仅写 biz_template_execution，不污染工单表） */
    private void finish(Long execId, List<Map<String, Object>> results, int success, int fail,
                        boolean aborted) {
        try {
            BizTemplateExecution exec = executionMapper.selectById(execId);
            if (exec == null) {
                return;
            }
            exec.setFinishedCount(success + fail);
            exec.setSuccessCount(success);
            exec.setFailCount(fail);
            exec.setResult(writeJson(results));
            exec.setCurrentKey("");
            exec.setFinishedAt(LocalDateTime.now());
            String status = fail == 0 ? "success" : (success == 0 ? "fail" : "partial");
            exec.setStatus(status);
            if (aborted && fail > 0) {
                exec.setErrorMessage("存在失败成员，后续已跳过");
            }
            if (executionMapper.updateById(exec) != 1) {
                throw new IllegalStateException("整包终态更新未命中执行记录");
            }
            Logs.info(Logs.Module.CPE_PUSH, "业务模板整包下发完成 execId={} status={} success={} fail={}", execId, status, success, fail);
        } catch (Exception e) {
            Logs.error(Logs.Module.CPE_PUSH, "整包终态落库失败，保留 running 等待对账", e, "execId", execId);
        }
    }

    /** 执行记录列表 */
    public List<Map<String, Object>> executions(String sn, int limit) {
        return executions(sn, limit, null);
    }

    public List<Map<String, Object>> executions(String sn, int limit, Set<String> hiddenSns) {
        LambdaQueryWrapper<BizTemplateExecution> query = new LambdaQueryWrapper<>();
        if (sn != null && !sn.isBlank()) {
            query.eq(BizTemplateExecution::getSn, sn.trim());
        }
        if (hiddenSns != null && !hiddenSns.isEmpty()) {
            query.notIn(BizTemplateExecution::getSn, hiddenSns);
        }
        query.orderByDesc(BizTemplateExecution::getId);
        query.last("LIMIT " + Math.max(1, Math.min(limit, 100)));
        List<Map<String, Object>> views = new ArrayList<>();
        for (BizTemplateExecution exec : executionMapper.selectList(query)) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", exec.getId());
            view.put("templateId", exec.getTemplateId());
            view.put("templateName", exec.getTemplateName());
            view.put("sn", exec.getSn());
            view.put("status", exec.getStatus());
            view.put("username", exec.getUsername());
            view.put("totalCount", exec.getTotalCount());
            view.put("finishedCount", exec.getFinishedCount());
            view.put("successCount", exec.getSuccessCount());
            view.put("failCount", exec.getFailCount());
            view.put("currentKey", exec.getCurrentKey());
            view.put("errorMessage", exec.getErrorMessage());
            view.put("createdAt", exec.getCreatedAt());
            view.put("finishedAt", exec.getFinishedAt());
            views.add(view);
        }
        return views;
    }

    /** 单次执行详情 */
    public Map<String, Object> execution(Long id) {
        BizTemplateExecution exec = executionMapper.selectById(id);
        if (exec == null) {
            throw new BusinessException("执行记录不存在: " + id);
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", exec.getId());
        view.put("templateId", exec.getTemplateId());
        view.put("templateName", exec.getTemplateName());
        view.put("sn", exec.getSn());
        view.put("status", exec.getStatus());
        view.put("username", exec.getUsername());
        view.put("totalCount", exec.getTotalCount());
        view.put("finishedCount", exec.getFinishedCount());
        view.put("successCount", exec.getSuccessCount());
        view.put("failCount", exec.getFailCount());
        view.put("currentKey", exec.getCurrentKey());
        view.put("errorMessage", exec.getErrorMessage());
        view.put("createdAt", exec.getCreatedAt());
        view.put("finishedAt", exec.getFinishedAt());
        view.put("results", readJson(exec.getResult()));
        return view;
    }

    private Long parseKey(String templateKey) {
        if (templateKey == null || templateKey.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(templateKey.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String writeJson(List<Map<String, Object>> results) {
        try {
            return objectMapper.writeValueAsString(results);
        } catch (Exception e) {
            return "[]";
        }
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> readJson(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            return objectMapper.readValue(json, List.class);
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }
}
