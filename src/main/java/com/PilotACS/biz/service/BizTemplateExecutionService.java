package com.PilotACS.biz.service;

import com.PilotACS.common.log.Logs;
import com.PilotACS.biz.entity.BizTemplate;
import com.PilotACS.biz.entity.BizTemplateExecution;
import com.PilotACS.biz.entity.BizTemplateItem;
import com.PilotACS.biz.mapper.BizTemplateExecutionMapper;
import com.PilotACS.biz.mapper.BizTemplateMapper;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.template.exec.IntentDeliveryService;
import com.PilotACS.worklist.service.WorklistVariables;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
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

/** 业务模板整包下发执行器 */
@Service
@RequiredArgsConstructor
public class BizTemplateExecutionService {

    /** 多 WAN 成员时禁止用 "*" 通配覆盖的敏感字段（误配会同时串改多条 WAN 连接） */
    private static final Set<String> WAN_SENSITIVE_WILDCARD_KEYS = Set.of("vlan_id", "service_list",
            "username", "password", "external_ip", "subnet_mask", "default_gateway", "bind_ports", "bridge_type");

    private final BizTemplateMapper templateMapper;
    private final BizTemplateExecutionMapper executionMapper;
    private final BizTemplateService bizTemplateService;
    private final ConfigTemplateResolver templateResolver;
    private final IntentDeliveryService intentDeliveryService;
    private final CpeStore store;
    private final ObjectMapper objectMapper;
    private final com.PilotACS.cpe.config.CpeProperties props;

    /** 下发执行线程池：多设备并行（同设备由 IntentDeliveryService per-SN 锁串行），大小 acs.cpe.delivery-threads */
    private ExecutorService executor;

    /** 同一 SN 同时只允许一个整包执行：占位值 -1 表示已排队尚未落库 */
    private final ConcurrentHashMap<String, Long> runningBySn = new ConcurrentHashMap<>();

    @jakarta.annotation.PostConstruct
    void initExecutor() {
        // 固定池大小限制"同时下发台数"（超出排队），worker 用虚拟线程承载
        executor = Executors.newFixedThreadPool(Math.max(1, props.getDeliveryThreads()),
                Thread.ofVirtual().name("biz-delivery-", 0).factory());
    }

    /** 启动恢复：服务重启导致执行线程消失，遗留的 running 记录永远不会再更新，统一标记为失败 */
    @EventListener(ApplicationReadyEvent.class)
    public void recoverStaleRunningOnStartup() {
        try {
            int n = executionMapper.update(null, new LambdaUpdateWrapper<BizTemplateExecution>()
                    .eq(BizTemplateExecution::getStatus, "running")
                    .set(BizTemplateExecution::getStatus, "fail")
                    .set(BizTemplateExecution::getErrorMessage, "服务重启中断，未自动重放，请确认设备状态后重新下发")
                    .set(BizTemplateExecution::getFinishedAt, LocalDateTime.now()));
            if (n > 0) {
                Logs.warn(Logs.Module.BIZ, "启动恢复：已将 {} 条遗留运行中整包记录标记为失败", n);
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.BIZ, "启动恢复整包执行状态失败: {}", e.getMessage());
        }
    }

    /**
     * 提交整包下发（独立下发器通道，master 口径）：
     * 直接下发、不建工单、不写 worklist 表；只有手动新建工单才会产生工单记录并走工单调度。
     * 返回执行记录 id，进度看 biz_template_execution。
     */
    public Long execute(Long templateId, String sn, Map<String, Map<String, String>> itemParams,
                        String roomNo, String username) {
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

        // 整包包含多条 WAN 成员时，禁止 "*" 通配覆盖 WAN 敏感字段（vlan/账号/静态IP 等），防止一次误配串改多条 WAN
        Map<String, String> wildcardParams = itemParams == null ? null : itemParams.get("*");
        if (wildcardParams != null && !wildcardParams.isEmpty()) {
            long wanCount = 0;
            for (BizTemplateItem it : items) {
                Long k = parseKey(it.getTemplateKey());
                Map<String, Object> c = k == null ? null : templateResolver.findView(k);
                if (c != null && String.valueOf(c.get("category")).toUpperCase(Locale.ROOT).startsWith("WAN_")) {
                    wanCount++;
                }
            }
            if (wanCount > 1) {
                for (Map.Entry<String, String> e : wildcardParams.entrySet()) {
                    if (e.getKey() == null || e.getValue() == null || e.getValue().isBlank()) {
                        continue;
                    }
                    if (WAN_SENSITIVE_WILDCARD_KEYS.contains(e.getKey().trim().toLowerCase(Locale.ROOT))) {
                        throw new BusinessException(400, "整包包含多条 WAN 成员，禁止使用通配符 * 覆盖字段 "
                                + e.getKey() + "，请按成员模板 ID 分别传入");
                    }
                }
            }
        }

        // 同一 SN 同时只允许一个整包执行，防止并发下发互相踩踏
        if (runningBySn.putIfAbsent(sn, -1L) != null) {
            throw new BusinessException("设备 " + sn + " 已有整包下发正在执行，请等待完成后再试");
        }
        Long execId = null;
        try {
            // 下发前先同步房间号到设备台账（尽力而为，失败不影响下发）
            if (roomNo != null && !roomNo.isBlank()) {
                try {
                    store.updateDeviceColumns(sn, Map.of("room_no", roomNo.trim()));
                } catch (Exception e) {
                    Logs.debug(Logs.Module.BIZ, "预同步设备房间号跳过 sn={}: {}", sn, e.getMessage());
                }
            }
            BizTemplateExecution exec = new BizTemplateExecution();
            exec.setTemplateId(templateId);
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
            runningBySn.put(sn, execId);

            boolean continueOnError = template.getContinueOnError() != null && template.getContinueOnError();
            Map<String, Map<String, String>> overrides = itemParams == null ? new HashMap<>() : itemParams;
            Long finalExecId = execId;
            executor.submit(() -> run(finalExecId, sn, items, overrides, roomNo, username, continueOnError));
            return execId;
        } catch (RuntimeException e) {
            // 落库/提交失败要释放 SN 占位，否则该设备永远无法再下发
            runningBySn.remove(sn);
            throw e;
        }
    }

    /** 后台串行执行整包，逐成员写入执行记录 */
    private void run(Long execId, String sn, List<BizTemplateItem> items,
                     Map<String, Map<String, String>> overrides, String roomNo,
                     String username, boolean continueOnError) {
        List<Map<String, Object>> results = new ArrayList<>();
        int success = 0;
        int fail = 0;
        boolean aborted = false;
        // 已下发过一条 WAN 成员（用于后续 WAN 成员强制增量，避免重复建连）
        boolean seenWan = false;
        // 请求未带房间号时回填设备台账房间号；备注（%desc%）取设备台账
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
        } catch (Exception ignored) {
            // 台账读取失败不影响下发
        }
        try {
            for (int idx = 0; idx < items.size(); idx++) {
                BizTemplateItem item = items.get(idx);
                Long key = parseKey(item.getTemplateKey());
                Map<String, Object> cfg = key == null ? null : templateResolver.findView(key);
                String category = cfg == null ? "" : String.valueOf(cfg.get("category"));
                boolean isWan = category.toUpperCase(Locale.ROOT).startsWith("WAN_");

                BizTemplateExecution exec = executionMapper.selectById(execId);
                if (exec != null) {
                    exec.setCurrentKey(item.getTemplateKey());
                    executionMapper.updateById(exec);
                }

                Map<String, Object> row = new LinkedHashMap<>();
                row.put("index", idx);
                row.put("templateKey", item.getTemplateKey());
                row.put("name", cfg == null ? "(模板已删除)" : cfg.get("name"));
                row.put("category", category);
                row.put("categoryLabel", cfg == null ? "" : cfg.get("categoryLabel"));

                if (aborted || cfg == null) {
                    row.put("status", aborted ? "skipped" : "fail");
                    row.put("message", aborted ? "前序成员失败，已跳过" : "配置模板不存在: " + item.getTemplateKey());
                    results.add(row);
                    if (!aborted) {
                        fail++;
                        aborted = true;
                    }
                    persist(execId, results, success, fail, null);
                    continue;
                }

                // 覆盖顺序：成员保存的入参覆盖 → 工单 "*" 通配 → 工单成员级覆盖；
                // 键按模板类型字段清单归一（大小写兼容），空值不覆盖
                Map<String, Object> fields = new LinkedHashMap<>(templateResolver.fieldsOf(key));
                Map<String, String> allowedKeys = BizTemplateService.canonicalFieldKeys(category);
                applyNormalizedParams(fields, parseItemParams(item.getParams()), allowedKeys, false);
                Map<String, String> wildcard = overrides.get("*");
                if (wildcard != null) {
                    // 通配来自工单通用变量，清单外的键直接丢弃，防止脏字段污染意图
                    applyNormalizedStrings(fields, wildcard, allowedKeys, true);
                }
                Map<String, String> override = overrides.get(item.getTemplateKey());
                if (override != null) {
                    applyNormalizedStrings(fields, override, allowedKeys, false);
                }
                // 变量占位符解析（%room%/%desc%），房间号与备注取设备台账回填值；
                // 按字段键走敏感字段判定，密码类字段的默认占位符跳过未识别校验
                String rRoom = effectiveRoom;
                String rDesc = effectiveDesc;
                fields.replaceAll((k, v) -> v instanceof String s
                        ? WorklistVariables.resolveField(k, s, rRoom, rDesc) : v);
                // 多条 WAN 成员：第二条起强制增量下发，避免重复建立 WAN 连接
                boolean incremental = templateResolver.incrementalOf(key) || (isWan && seenWan);
                if (isWan) {
                    seenWan = true;
                }

                Map<String, Object> result = intentDeliveryService.deliver(sn, category, fields,
                        incremental, username);
                boolean ok = Boolean.TRUE.equals(result.get("success"));
                Logs.info(Logs.Module.BIZ, "[下发] 整包成员 execId={} sn={} 模板={}({}) 增量={} 结果={}{}",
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
                    // 只有 WAN 基础连接失败才中止整包（后续业务都依赖它）；
                    // WiFi/SIP/LAN/OTHER 失败继续执行后续成员，否则一个 5G/SIP 失败
                    // 会把后面的成员（含"完成后重启"）全部连环跳过
                    boolean fatal = !continueOnError
                            && (category.startsWith("WAN") || category.isBlank());
                    if (fatal) {
                        aborted = true;
                    } else {
                        Logs.warn(Logs.Module.BIZ, "[下发] 非基础成员失败，继续后续成员 execId={} sn={} 模板={}({}) 原因={}",
                                execId, sn, row.get("name"), category, result.get("error"));
                    }
                }
                persist(execId, results, success, fail, item.getTemplateKey());

                if (ok && roomNo != null && !roomNo.isBlank() && success == 1) {
                    try {
                        store.updateDeviceColumns(sn, Map.of("room_no", roomNo));
                    } catch (Exception e) {
                        Logs.warn(Logs.Module.BIZ, "房间号同步失败 sn={}: {}", sn, e.getMessage());
                    }
                }
            }
        } catch (Exception e) {
            Logs.error(Logs.Module.BIZ, "业务模板整包下发异常 execId={}", execId, e);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("status", "fail");
            row.put("message", "执行异常: " + e.getMessage());
            results.add(row);
            fail++;
        } finally {
            // 无论成功失败都释放该 SN 的整包执行占位
            runningBySn.remove(sn, execId);
            runningBySn.remove(sn, -1L);
        }
        finish(execId, results, success, fail, aborted);
    }

    /** 解析成员保存的入参覆盖 JSON：丢弃空键/空值/空集合/空对象 */
    private Map<String, Object> parseItemParams(String json) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (json == null || json.isBlank()) {
            return out;
        }
        try {
            Map<?, ?> parsed = objectMapper.readValue(json, Map.class);
            if (parsed != null) {
                for (Map.Entry<?, ?> e : parsed.entrySet()) {
                    Object k = e.getKey();
                    Object v = e.getValue();
                    if (k == null || v == null) {
                        continue;
                    }
                    if (v instanceof java.util.Collection<?> c && c.isEmpty()) {
                        continue;
                    }
                    if (v instanceof Map<?, ?> m && m.isEmpty()) {
                        continue;
                    }
                    if (!String.valueOf(v).isBlank()) {
                        out.put(String.valueOf(k), v);
                    }
                }
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.BIZ, "成员覆盖参数解析失败: {}", e.getMessage());
        }
        return out;
    }

    /** 按 allowedKeys 归一化应用覆盖值（值为任意对象）；清单外键在 filterByAllowed 时丢弃 */
    private static void applyNormalizedParams(Map<String, Object> target, Map<String, Object> source,
                                              Map<String, String> allowedKeys, boolean filterByAllowed) {
        if (source == null) {
            return;
        }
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

    /** 按 allowedKeys 归一化应用覆盖值（值为字符串）；空串跳过，清单外键在 filterByAllowed 时丢弃 */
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

    /** 增量保存执行进度 */
    private void persist(Long execId, List<Map<String, Object>> results, int success, int fail, String currentKey) {
        BizTemplateExecution exec = executionMapper.selectById(execId);
        if (exec == null) {
            return;
        }
        exec.setFinishedCount(success + fail);
        exec.setSuccessCount(success);
        exec.setFailCount(fail);
        if (currentKey != null) {
            exec.setCurrentKey(currentKey);
        }
        exec.setResult(writeJson(results));
        executionMapper.updateById(exec);
    }

    /** 收尾：只更新独立下发器的执行记录状态，不碰任何工单表 */
    private void finish(Long execId, List<Map<String, Object>> results, int success, int fail,
                        boolean aborted) {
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
        String status = fail == 0 ? "success" : (aborted && success == 0 ? "fail" : "partial");
        exec.setStatus(status);
        if (aborted && fail > 0) {
            exec.setErrorMessage("存在失败成员，后续已跳过");
        }
        executionMapper.updateById(exec);
        Logs.info(Logs.Module.BIZ, "业务模板整包下发完成 execId={} status={} success={} fail={}", execId, status, success, fail);
    }

    /** 执行记录列表 */
    public List<Map<String, Object>> executions(String sn, int limit) {
        LambdaQueryWrapper<BizTemplateExecution> query = new LambdaQueryWrapper<>();
        if (sn != null && !sn.isBlank()) {
            query.eq(BizTemplateExecution::getSn, sn.trim());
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
