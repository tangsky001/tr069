package com.PilotACS.worklist.service;

import com.PilotACS.common.log.Logs;
import com.PilotACS.biz.mapper.BizTemplateExecutionMapper;
import com.PilotACS.biz.service.BizTemplateExecutionService;
import com.PilotACS.biz.service.ConfigTemplateResolver;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.cpe.service.TaskService;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.group.GroupService;
import com.PilotACS.template.exec.IntentDeliveryService;
import com.PilotACS.template.model.TemplateFieldDefs;
import com.PilotACS.worklist.entity.Worklist;
import com.PilotACS.worklist.entity.WorklistStepRecord;
import com.PilotACS.worklist.mapper.WorklistMapper;
import com.PilotACS.worklist.mapper.WorklistStepMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** 管理端下发工单服务 */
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
    private final BizTemplateExecutionMapper bizExecutionMapper;
    private final TaskService taskService;
    private final com.PilotACS.cpe.service.TaskDispatcher taskDispatcher;
    private final GroupService groupService;
    private final com.PilotACS.cpe.config.CpeProperties cpeProps;

    /** 流水号自增段：同一秒内连开多单时靠它区分 */
    private static final AtomicLong DESC_SEQ = new AtomicLong();

    private static final DateTimeFormatter DESC_STAMP = DateTimeFormatter.ofPattern("yyyyMMddHHmmss");

    /** 整包下发单次等待上限：超时降级失败，交给重试 */
    private static final long BIZ_EXEC_TIMEOUT_MS = 5 * 60_000L;

    /** 下发失败重试上限（共 3 次尝试），退避 30s / 120s */
    private static final int MAX_ATTEMPTS = 3;

    /** 离线设备反向唤醒冷却：同一 SN 45 秒内只唤一次，防止扫描轮询打爆唤醒通道 */
    private static final long WAKE_COOLDOWN_MS = 45_000L;

    /** 步骤记录里要脱敏的敏感参数键 */
    private static final Set<String> STEP_SECRET_KEYS =
            Set.of("password", "wpa_key", "super_password", "telnet_password", "sip_user_info");

    private final java.util.concurrent.ConcurrentHashMap<Long, Integer> attempts =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 离线唤醒最近时间表：sn → 上次唤醒毫秒值 */
    private final java.util.concurrent.ConcurrentHashMap<String, Long> lastWakeAt =
            new java.util.concurrent.ConcurrentHashMap<>();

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
            Logs.info(Logs.Module.WORKLIST, "工单已存在，本次提交忽略: desc={}, id={}", worklistDesc, exist.getId());
            return Worklist.decorate(exist);
        }

        Map<String, Object> device = findDevice(sn);
        // 工单落库用台账里的规范 SN（按 MAC/LOID 等标识建单时，不能把标识当 SN 存）
        String actualSn = device != null ? String.valueOf(device.get("sn")) : sn.trim();
        if (device != null && ext != null) {
            // 建单时房间号/备注/分组同步失败要报错（strict），让调用方立即感知
            applyDeviceExtras(actualSn, ext.roomNo(), ext.remark(), ext.groupId(), username, true);
        }

        boolean bizOrder = ext != null && ext.bizTemplateId() != null;
        Map<String, String> filled = WorklistVariables.applyDefaults(category, values);
        if (bizOrder) {
            filled.put("bizTemplateId", String.valueOf(ext.bizTemplateId()));
        }
        // 显式指定的配置模板 id 存进工单参数（原先此参数被丢弃，永远走默认第一条模板）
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
            w.setGroupId(ext.groupId());
            w.setRoomNo(ext.roomNo());
            w.setExtra(ext.extra());
            w.setRemark(ext.remark());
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
        Logs.info(Logs.Module.WORKLIST, "创建下发工单: id={}, sn={}, category={}, bizType={}, status={}, 变量={}", w.getId(),
                w.getSn(), category, w.getBizType(), w.getStatus(), filled.keySet());
        // 未激活的单不触发任何动作；离线设备先反向唤醒一次，缩短等待上线的时间
        if (w.getActive() != null && w.getActive() == 1) {
            if (device != null && !online) {
                maybeWakeOfflineDevice(actualSn);
            }
        }
        return Worklist.decorate(w);
    }

    /** 建单时的状态：未激活 build / 找不到设备或离线 standby / 在线 reserve（10 秒后下发） */
    private String statusAtCreate(OrderExtras ext, boolean online) {
        if (ext != null && ext.active() != null && !ext.active()) {
            return "build";
        }
        return online ? "reserve" : "standby";
    }

    /**
     * 房间号/备注/分组随工单同步到设备台账。
     * strict=true（建单时）：分组移动失败抛异常，让调用方立即感知；
     * strict=false（领取执行前）：同步失败只记日志，不阻断下发。
     */
    private void applyDeviceExtras(String sn, String roomNo, String remark, Long groupId,
                                   String username, boolean strictGroupError) {
        String room = roomNo == null ? "" : roomNo.trim();
        String rmk = remark == null ? "" : remark.trim();
        if (!room.isBlank() || !rmk.isBlank()) {
            syncDeviceProfile(sn, room, rmk);
        }
        if (groupId != null && groupId > 0) {
            try {
                String moveError = groupService.moveMember("G:" + groupId, "ONU", sn.trim(), username);
                if (moveError != null && strictGroupError) {
                    throw new BusinessException("设备移动到分组失败: " + moveError);
                }
                if (moveError == null) {
                    Logs.info(Logs.Module.WORKLIST, "工单同步设备分组: sn={}, groupId={}", sn, groupId);
                }
            } catch (BusinessException e) {
                if (strictGroupError) {
                    throw e;
                }
                Logs.warn(Logs.Module.WORKLIST, "工单领取时移动分组被拒 sn={}: {}", sn, e.getMessage());
            } catch (Exception e) {
                Logs.warn(Logs.Module.WORKLIST, "工单移动分组异常 sn={}: {}", sn, e.getMessage());
            }
        }
    }

    /** 房间号/备注同步设备台账：下发替换 %room% 与页面备注列读的都是台账值 */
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
            Logs.warn(Logs.Module.WORKLIST, "工单同步设备房间号/备注失败: sn={}, err={}", sn, e.getMessage());
        }
    }

    /** 定时扫描等待执行 / 预约中的工单 */
    @Scheduled(fixedDelay = 10000, initialDelay = 5000)
    public void deliverPendingWorklists() {
        List<Worklist> pending;
        try {
            pending = worklistMapper.selectList(new LambdaQueryWrapper<Worklist>()
                    .in(Worklist::getStatus, "standby", "reserve")
                    .eq(Worklist::getActive, 1)
                    .orderByAsc(Worklist::getId)
                    .last("limit 200"));
        } catch (Exception e) {
            Logs.warn(Logs.Module.WORKLIST, "扫描待执行工单失败: {}", e.getMessage());
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        for (Worklist w : pending) {
            try {
                processPending(w, now);
            } catch (Exception e) {
                Logs.warn(Logs.Module.WORKLIST, "处理待执行工单失败: id={}, err={}", w.getId(), e.getMessage());
            }
        }
    }

    private void processPending(Worklist w, LocalDateTime now) {
        Map<String, Object> device = findDevice(w.getSn());
        if (device == null) {
            return;
        }
        String actualSn = device.get("sn") != null ? String.valueOf(device.get("sn")) : w.getSn();
        boolean online = "online".equals(device.get("status"));
        if ("standby".equals(w.getStatus())) {
            if (online) {
                Worklist patch = new Worklist();
                patch.setId(w.getId());
                patch.setStatus("reserve");
                patch.setTimeReserve(now);
                patch.setUpdatedAt(now);
                worklistMapper.updateById(patch);
                Logs.info(Logs.Module.WORKLIST, "工单预约下发: id={}, sn={}, 10 秒后执行", w.getId(), w.getSn());
            } else {
                // 离线先反向唤醒，设备上线后下一轮扫描即可下发
                maybeWakeOfflineDevice(actualSn);
            }
            return;
        }
        // reserve：预约中
        if (!online) {
            Worklist patch = new Worklist();
            patch.setId(w.getId());
            patch.setStatus("standby");
            patch.setUpdatedAt(now);
            worklistMapper.updateById(patch);
            maybeWakeOfflineDevice(actualSn);
            return;
        }
        LocalDateTime reserved = w.getTimeReserve() == null ? now.minusSeconds(60) : w.getTimeReserve();
        if (reserved.plusSeconds(10).isAfter(now)) {
            return;
        }
        // CAS 抢占改成 sending：带 status/active 条件原子更新，防止定时扫描与并发触发重复执行同一工单
        com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Worklist> cas =
                new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<Worklist>()
                        .eq(Worklist::getId, w.getId())
                        .in(Worklist::getStatus, "standby", "reserve")
                        .eq(Worklist::getActive, 1)
                        .set(Worklist::getSn, actualSn)
                        .set(Worklist::getStatus, "sending")
                        .set(Worklist::getTimeExecStart, now)
                        .set(Worklist::getUpdatedAt, now);
        if (device.get("isp") != null) {
            cas.set(Worklist::getIsp, String.valueOf(device.get("isp")));
        }
        if (device.get("device_type") != null) {
            cas.set(Worklist::getDomain, String.valueOf(device.get("device_type")));
        }
        if (worklistMapper.update(null, cas) == 0) {
            return;   // 已被其它线程/扫描抢占
        }
        w.setSn(actualSn);
        w.setStatus("sending");
        Long bizTemplateId = bizTemplateIdOf(w);
        // 全部走工作池异步执行：整包/重启工单同步执行会阻塞调度线程数分钟，拖死整轮扫描
        worker.execute(() -> {
            try {
                // 领取后重读工单与设备：房间号/备注/分组可能已被改过，下发前再同步一次（失败不阻断）
                Worklist fresh = worklistMapper.selectById(w.getId());
                if (fresh != null) {
                    applyDeviceExtras(actualSn, fresh.getRoomNo(), fresh.getRemark(),
                            fresh.getGroupId(), fresh.getUsername(), false);
                }
                Map<String, Object> freshDev = findDevice(actualSn);
                executeClaimed(w, bizTemplateId, freshDev != null ? freshDev : device);
            } catch (Exception e) {
                Logs.error(Logs.Module.WORKLIST, "工单下发异常: id={}", w.getId(), e);
                fail(w, e.getMessage());
            }
        });
    }

    /** 工单下发工作池：多设备并行（同设备由 IntentDeliveryService per-SN 锁串行），大小 acs.cpe.delivery-threads */
    private java.util.concurrent.ExecutorService worker;

    /** 离线设备反向唤醒池：容量 2、队列满直接丢弃（有冷却兜底，丢了等下一轮扫描即可） */
    private java.util.concurrent.ExecutorService wakeExecutor;

    @jakarta.annotation.PostConstruct
    void initWorker() {
        // 与业务模板共用"最大并发下发台数"限流，worker 用虚拟线程承载
        worker = java.util.concurrent.Executors.newFixedThreadPool(
                Math.max(1, cpeProps.getDeliveryThreads()),
                Thread.ofVirtual().name("worklist-delivery-", 0).factory());
        wakeExecutor = new ThreadPoolExecutor(2, 2, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(128),
                Thread.ofVirtual().name("worklist-wake-", 0).factory(),
                new ThreadPoolExecutor.DiscardPolicy());
    }

    @PreDestroy
    void shutdown() {
        if (worker != null) {
            worker.shutdownNow();
        }
        if (wakeExecutor != null) {
            wakeExecutor.shutdownNow();
        }
    }

    /** 服务重启恢复：遗留的 sending/running 工单标记失败（不自动重放写操作，防止重复下发） */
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
                Logs.warn(Logs.Module.WORKLIST, "启动恢复：已将 {} 条遗留执行中工单标记为失败（不自动重放）", n);
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.WORKLIST, "启动恢复工单状态失败: {}", e.getMessage());
        }
    }

    /** 离线设备反向唤醒：带 45 秒冷却与容量淘汰，唤醒失败只记 debug（离线是常态） */
    private void maybeWakeOfflineDevice(String sn) {
        long nowMs = System.currentTimeMillis();
        if (lastWakeAt.size() > 2000) {
            lastWakeAt.entrySet().removeIf(e -> nowMs - e.getValue() > 90_000L);
        }
        Long prev = lastWakeAt.get(sn);
        if (prev != null && nowMs - prev < WAKE_COOLDOWN_MS) {
            return;
        }
        lastWakeAt.put(sn, nowMs);
        wakeExecutor.execute(() -> {
            try {
                taskDispatcher.wakeNow(sn, 0L);
            } catch (Exception e) {
                Logs.debug(Logs.Module.WORKLIST, "离线工单反向唤醒跳过 sn={}: {}", sn, e.getMessage());
            }
        });
    }

    /** 实际执行入口 */
    private void executeClaimed(Worklist w, Long bizTemplateId, Map<String, Object> device) {
        if (bizTemplateId != null) {
            runBizDelivery(w, bizTemplateId);
        } else if ("reset".equals(w.getBizType()) || "reboot".equals(w.getBizType())) {
            runRpcDelivery(w, "reboot".equals(w.getBizType()));
        } else {
            runTemplateDelivery(w, device);
        }
    }

    /** 配置模板意图下发 */
    private void runTemplateDelivery(Worklist w, Map<String, Object> device) {
        Map<String, String> values = readValues(w);
        values.remove("bizTemplateId");
        // 建单时显式指定的模板优先，否则按业务类型取默认第一条
        String explicitTpl = values.remove("__templateId");
        Long tpl = parseLongQuietly(explicitTpl);
        if (tpl == null) {
            tpl = defaultTemplateId(w.getWorklistName());
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        boolean incremental;
        if (tpl != null && templateResolver.findView(tpl) != null) {
            fields.putAll(templateResolver.fieldsOf(tpl));
            incremental = templateResolver.incrementalOf(tpl);
        } else {
            // 没配模板时退回内置字段默认值，让工单按默认参数下发（原先直接终态失败）
            for (Map<String, Object> def : TemplateFieldDefs.FIELD_DEFS) {
                if (String.valueOf(def.get("category")).equalsIgnoreCase(w.getWorklistName())
                        && def.get("defaultValue") != null) {
                    fields.put(String.valueOf(def.get("key")), def.get("defaultValue"));
                }
            }
            incremental = false;
        }
        values.forEach((k, v) -> {
            if (v != null && !v.isBlank()) {
                fields.put(k, v);
            }
        });
        // 房间号/备注优先用工单上录入的值，其次取台账（工单值是建单人当面录入的）
        String room = w.getRoomNo() != null && !w.getRoomNo().isBlank() ? w.getRoomNo()
                : (device == null ? null : (String) device.get("room_no"));
        String desc = w.getRemark() != null && !w.getRemark().isBlank() ? w.getRemark()
                : (device == null ? null : (String) device.get("remark"));
        fields.replaceAll((k, v) -> v instanceof String s
                ? WorklistVariables.resolveField(k, s, room, desc) : v);

        WorklistStepRecord step = addStep(w.getId(),
                "意图下发: " + w.getWorklistName(), "IntentDelivery", fields);
        long startMs = System.currentTimeMillis();
        Map<String, Object> result = intentDeliveryService.deliver(
                w.getSn(), w.getWorklistName(), fields, incremental, w.getUsername());
        long duration = System.currentTimeMillis() - startMs;
        boolean ok = Boolean.TRUE.equals(result.get("success"));
        finishStep(step, ok, duration, toJson(result));
        if (ok) {
            succeed(w, verifySummary(result));
        } else if (Boolean.TRUE.equals(result.get("busy"))) {
            // 设备忙（其它下发占着互斥锁）：15 秒后重试，不扣重试次数
            deferBusy(w, String.valueOf(result.get("error")));
        } else {
            failOrRetry(w, String.valueOf(result.get("error")));
        }
    }

    /** 回读确认结果摘要 */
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

    /** 业务模板整包下发 */
    private void runBizDelivery(Worklist w, Long bizTemplateId) {
        WorklistStepRecord step = addStep(w.getId(),
                "整包下发 · 业务模板", "BizTemplate", Map.of("templateId", bizTemplateId));
        try {
            // 工单里填写的变量随 "*" 通配传给所有整包成员（原先传空 Map，工单变量全部丢弃）
            Map<String, String> rawVals = readValues(w);
            rawVals.remove("bizTemplateId");
            rawVals.remove("__templateId");
            Map<String, Map<String, String>> itemOverrides = new HashMap<>();
            if (!rawVals.isEmpty()) {
                itemOverrides.put("*", rawVals);
            }
            // 手动工单：执行独立下发器，本工单的终态由下方 succeed/failOrRetry 回写
            Long execId = bizExecutionService.execute(bizTemplateId, w.getSn(),
                    itemOverrides, w.getRoomNo(), w.getUsername());
            long deadline = System.currentTimeMillis() + BIZ_EXEC_TIMEOUT_MS;
            Map<String, Object> exec = null;
            while (System.currentTimeMillis() < deadline) {
                try {
                    Map<String, Object> cur = bizExecutionService.execution(execId);
                    String status = String.valueOf(cur.get("status"));
                    if (!"running".equals(status)) {
                        exec = cur;
                        break;
                    }
                } catch (Exception e) {
                    // 查询执行记录的瞬时异常不中断等待（原先直接跳出被当成超时）
                }
                Thread.sleep(500);
            }
            if (exec == null) {
                step.setStatus("fail");
                step.setErrorMsg("整包下发等待超时（原执行记录 " + execId + " 仍在运行）");
                stepMapper.updateById(step);
                failOrRetry(w, "整包下发等待超时（继续跟踪执行记录 " + execId + "）");
                return;
            }
            String status = String.valueOf(exec.get("status"));
            boolean ok = "success".equals(status);
            String summary = "成员 成功" + exec.get("successCount") + "/失败" + exec.get("failCount")
                    + "，执行记录 " + execId;
            finishStep(step, ok, null, toJson(exec.get("results")));
            if (ok) {
                succeed(w, summary);
            } else {
                failOrRetry(w, "整包下发未全部成功: " + summary);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finishStep(step, false, null, "整包下发被中断");
            fail(w, "整包下发被中断");
        } catch (BusinessException e) {
            finishStep(step, false, null, e.getMessage());
            // 忙碌类冲突走延迟重试（不扣重试次数），其余业务异常直接终态失败
            if (e.getMessage() != null && (e.getMessage().contains("已有整包下发正在执行")
                    || e.getMessage().contains("队列繁忙"))) {
                deferBusy(w, e.getMessage());
            } else {
                fail(w, e.getMessage());
            }
        } catch (Exception e) {
            finishStep(step, false, null, e.getMessage());
            failOrRetry(w, e.getMessage());
        }
    }

    /** 复位 / 重启工单 */
    private void runRpcDelivery(Worklist w, boolean reboot) {
        String rpc = reboot ? "Reboot" : "FactoryReset";
        String comment = reboot ? "重启设备" : "恢复出厂";
        WorklistStepRecord step = addStep(w.getId(), comment, rpc, Map.of());
        try {
            long taskId = taskService.createTask(w.getSn(), rpc, Map.of(), "worklist");
            Map<String, Object> task = taskService.awaitTask(taskId, 200);
            String status = task == null ? null : String.valueOf(task.get("status"));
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
            fail(w, e.getMessage());
        }
    }

    /** 工单参数里的业务模板 id，普通工单没有 */
    private Long bizTemplateIdOf(Worklist w) {
        String id = readValues(w).get("bizTemplateId");
        return parseLongQuietly(id);
    }

    /** 宽松转 Long：空/非法返回 null */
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

    /** 未指定模板时按业务类型取第一条，让前端不开模板选择也能下发 */
    private Long defaultTemplateId(String category) {
        try {
            List<Map<String, Object>> templates =
                    templateResolver.list(category, null);
            if (templates.isEmpty()) {
                return null;
            }
            Object id = templates.get(0).get("id");
            return id == null ? null : Long.valueOf(String.valueOf(id));
        } catch (Exception e) {
            Logs.warn(Logs.Module.WORKLIST, "按业务类型查找模板失败: category={}, err={}", category, e.getMessage());
            return null;
        }
    }

    /** 建单扩展字段 */
    public record OrderExtras(String bizType, Long groupId, String roomNo,
                              String extra, String remark, Boolean active,
                              Long bizTemplateId, String bizTemplateName) {
    }

    /** 工单修改请求 */
    public record OrderUpdate(String sn, Long groupId, String roomNo, String worklistType,
                              String extra, String remark, Boolean active) {
    }

    /** 判断是否执行中状态 */
    private boolean inFlight(String status) {
        return "sending".equals(status) || "running".equals(status) || "bind".equals(status);
    }

    /** 判断是否待执行状态 */
    private boolean pending(String status) {
        return "build".equals(status) || "standby".equals(status) || "reserve".equals(status);
    }

    /** 修改工单：条件更新兜底并发，执行中的单拒改 */
    public Worklist update(Long id, OrderUpdate cmd) {
        Worklist w = worklistMapper.selectById(id);
        if (w == null) {
            throw new BusinessException("工单不存在: " + id);
        }
        if (inFlight(w.getStatus())) {
            throw new BusinessException("工单正在执行，暂不能修改");
        }
        LocalDateTime now = LocalDateTime.now();
        LambdaUpdateWrapper<Worklist> uw = new LambdaUpdateWrapper<Worklist>()
                .eq(Worklist::getId, id)
                // 原子兜底：检查与落库之间工单被抢占执行时拒绝修改，防止整单回写覆盖执行状态
                .notIn(Worklist::getStatus, "sending", "running", "bind")
                .set(Worklist::getUpdatedAt, now);
        if (cmd.sn() != null && !cmd.sn().isBlank() && !cmd.sn().trim().equals(w.getSn())) {
            if (!pending(w.getStatus())) {
                throw new BusinessException("工单已执行，设备标识不能再改");
            }
            Map<String, Object> device = findDevice(cmd.sn);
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
        if (cmd.groupId() != null) {
            Long gid = cmd.groupId() <= 0 ? null : cmd.groupId();
            w.setGroupId(gid);
            uw.set(Worklist::getGroupId, gid);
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
        // 落库成功后再同步台账，同步失败不影响工单已修改的事实
        if ((w.getRoomNo() != null && !w.getRoomNo().isBlank())
                || (w.getRemark() != null && !w.getRemark().isBlank())) {
            syncDeviceProfile(w.getSn(), w.getRoomNo(), w.getRemark());
        }
        w.setUpdatedAt(now);
        Logs.info(Logs.Module.WORKLIST, "修改工单: id={}, sn={}, status={}, roomNo={}", w.getId(), w.getSn(),
                w.getStatus(), w.getRoomNo());
        return Worklist.decorate(w);
    }

    /** 删除工单：条件删除兜底并发，执行中的单拒删 */
    public void delete(Long id) {
        Worklist w = worklistMapper.selectById(id);
        if (w == null) {
            return;
        }
        if (inFlight(w.getStatus())) {
            throw new BusinessException("工单正在执行，暂不能删除");
        }
        // 条件删除兜底并发：检查与删除之间工单被抢占执行时拒绝删除（原先直接按 id 删）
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
        stepMapper.delete(new LambdaQueryWrapper<WorklistStepRecord>()
                .eq(WorklistStepRecord::getWorklistId, id));
        Logs.info(Logs.Module.WORKLIST, "删除工单: id={}, sn={}, desc={}", id, w.getSn(), w.getWorklistDesc());
    }

    /** 记录一条执行步骤 */
    public WorklistStepRecord addStep(Long worklistId, String comment,
                                      String rpc, Object requestArgs) {
        Long count = stepMapper.selectCount(new LambdaQueryWrapper<WorklistStepRecord>()
                .eq(WorklistStepRecord::getWorklistId, worklistId));
        WorklistStepRecord step = new WorklistStepRecord();
        step.setWorklistId(worklistId);
        step.setStepIndex(count == null ? 0 : count.intValue());
        step.setComment(comment);
        step.setRpc(rpc);
        // 步骤参数落库前脱敏：密码/密钥类值不能明文存进执行记录
        step.setRequestArgs(toJson(sanitizeStepArgs(requestArgs)));
        step.setStatus("init");
        step.setCreatedAt(LocalDateTime.now());
        stepMapper.insert(step);
        return step;
    }

    /** 步骤参数脱敏：敏感键的值替换为 ****** */
    private static Object sanitizeStepArgs(Object requestArgs) {
        if (!(requestArgs instanceof Map<?, ?> m)) {
            return requestArgs;
        }
        LinkedHashMap<Object, Object> copy = new LinkedHashMap<>();
        m.forEach((k, v) -> {
            if (k == null) {
                return;
            }
            String ks = String.valueOf(k);
            if (STEP_SECRET_KEYS.contains(ks.toLowerCase(Locale.ROOT))
                    && v != null && !String.valueOf(v).isBlank()) {
                copy.put(ks, "******");
            } else {
                copy.put(ks, v);
            }
        });
        return copy;
    }

    private void finishStep(WorklistStepRecord step, boolean ok, Long durationMs, String response) {
        try {
            step.setStatus(ok ? "success" : "fail");
            step.setDurationMs(durationMs);
            // 设备响应可能很大，超长截断，防止步骤表被单条记录撑爆
            String safeResp = response != null && response.length() > 16384
                    ? response.substring(0, 16380) + "..." : response;
            step.setResponseContent(safeResp);
            stepMapper.updateById(step);
        } catch (Exception e) {
            Logs.warn(Logs.Module.WORKLIST, "工单步骤回写失败: worklistId={}, err={}", step.getWorklistId(), e.getMessage());
        }
    }

    private void succeed(Worklist w, String summary) {
        attempts.remove(w.getId());
        // 只更新状态相关列，避免把内存里的旧实体整单回写、覆盖并发期间的其它字段变更
        LocalDateTime now = LocalDateTime.now();
        worklistMapper.update(null, new LambdaUpdateWrapper<Worklist>()
                .eq(Worklist::getId, w.getId())
                .set(Worklist::getStatus, "success")
                .set(Worklist::getResult, summary)
                .set(Worklist::getTimeExecFinish, now)
                .set(Worklist::getUpdatedAt, now));
        Logs.info(Logs.Module.WORKLIST, "工单下发成功: id={}, sn={}", w.getId(), w.getSn());
    }

    /** 下发失败重试或终态失败 */
    private void failOrRetry(Worklist w, String reason) {
        int n = attempts.merge(w.getId(), 1, Integer::sum);
        if (n < MAX_ATTEMPTS) {
            long backoffSec = n == 1 ? 30 : 120;
            Worklist patch = new Worklist();
            patch.setId(w.getId());
            patch.setStatus("reserve");
            patch.setTimeReserve(LocalDateTime.now().plusSeconds(backoffSec));
            patch.setResult("第 " + n + " 次下发失败，" + backoffSec + " 秒后重试: " + reason);
            patch.setUpdatedAt(LocalDateTime.now());
            worklistMapper.updateById(patch);
            Logs.info(Logs.Module.WORKLIST, "工单转入重试: id={}, 第{}次, {}秒后重试, 原因={}", w.getId(), n, backoffSec, reason);
            return;
        }
        attempts.remove(w.getId());
        fail(w, "重试 " + MAX_ATTEMPTS + " 次仍失败: " + reason);
    }

    /** 设备忙碌延迟重试：15 秒后重新预约下发，不扣重试次数 */
    private void deferBusy(Worklist w, String reason) {
        LocalDateTime now = LocalDateTime.now();
        Worklist patch = new Worklist();
        patch.setId(w.getId());
        patch.setStatus("reserve");
        patch.setTimeReserve(now.plusSeconds(15));
        patch.setResult("设备忙碌，15 秒后继续执行: " + reason);
        patch.setUpdatedAt(now);
        worklistMapper.updateById(patch);
        Logs.info(Logs.Module.WORKLIST, "工单因设备忙碌延后 15 秒（不扣重试次数）: id={}, sn={}", w.getId(), w.getSn());
    }

    private void fail(Worklist w, String reason) {
        attempts.remove(w.getId());
        // 统一写 STATUSES 里的规范码 "fail"（原先写 "failed"，前端按全集筛"失败"漏单）；
        // 只更新状态相关列，避免整单回写覆盖并发期间的其它字段变更
        LocalDateTime now = LocalDateTime.now();
        worklistMapper.update(null, new LambdaUpdateWrapper<Worklist>()
                .eq(Worklist::getId, w.getId())
                .set(Worklist::getStatus, "fail")
                .set(Worklist::getResult, reason)
                .set(Worklist::getTimeExecFinish, now)
                .set(Worklist::getUpdatedAt, now));
        Logs.warn(Logs.Module.WORKLIST, "工单下发失败: id={}, err={}", w.getId(), reason);
    }

    /** 读回工单参数值 */
    public Map<String, String> readValues(Worklist worklist) {
        if (worklist == null || worklist.getParameters() == null || worklist.getParameters().isBlank()) {
            return new HashMap<>();
        }
        try {
            return objectMapper.readValue(worklist.getParameters(),
                    new TypeReference<Map<String, String>>() {
                    });
        } catch (Exception e) {
            Logs.warn(Logs.Module.WORKLIST, "工单参数解析失败，按空处理: id={}", worklist.getId(), e);
            return new HashMap<>();
        }
    }

    /** 按台账找设备，找不到返回 null */
    /** 设备定位：SN 直查失败后按参数值反查（MAC/LOID 等标识建单也能找到设备） */
    private Map<String, Object> findDevice(String sn) {
        if (sn == null || sn.isBlank()) {
            return null;
        }
        String key = sn.trim();
        try {
            Map<String, Object> direct = store.findDevice(key);
            if (direct != null) {
                return direct;
            }
        } catch (Exception ignored) {
        }
        try {
            List<String> sns = store.findSnsByParamValue(key);
            if (!sns.isEmpty()) {
                return store.findDevice(sns.get(0));
            }
        } catch (Exception ignored) {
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
            Logs.warn(Logs.Module.WORKLIST, "参数序列化失败，存空对象", e, "类型", value == null ? "null" : value.getClass().getSimpleName());
            return "{}";
        }
    }
}
