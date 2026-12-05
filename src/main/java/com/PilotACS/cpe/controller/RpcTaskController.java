/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.controller;

import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.cpe.service.TaskService;
import com.PilotACS.cpe.service.TaskWaitRegistry;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.result.Result;
import com.PilotACS.common.security.RequiresPermission;
import com.PilotACS.common.security.UserContext;
import com.PilotACS.service.SysOperLogService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 下发任务进度查询（前端轮询 /rpc/{taskId}） */
@Tag(name = "RPC任务", description = "TR-069 RPC 任务状态轮询、待执行队列与取消")
@RestController
@RequestMapping("/rpc")
@RequiresPermission("device:view")
@RequiredArgsConstructor
public class RpcTaskController {

    private final CpeStore store;
    private final CwmpService cwmpService;
    private final TaskService taskService;
    private final TaskWaitRegistry waitRegistry;
    private final SysOperLogService operLogService;

    @Operation(summary = "查询指定光猫待执行/执行中的 RPC 任务")
    @GetMapping("/device/{sn}/pending")
    public Result<Map<String, Object>> devicePending(@PathVariable String sn) {
        List<Map<String, Object>> tasks = store.activeTasksBySn(List.of(sn)).getOrDefault(sn, List.of());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sn", sn);
        out.put("pendingCount", tasks.size());
        out.put("tasks", tasks);
        return Result.ok(out);
    }

    @Operation(summary = "查询单条 RPC 任务进度与返回内容")
    @GetMapping("/{taskId}")
    public Result<Map<String, Object>> task(@PathVariable long taskId) {
        Map<String, Object> row = store.getTask(taskId);
        if (row == null) {
            throw new BusinessException(404, "任务不存在");
        }
        String sn = String.valueOf(row.get("sn"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("taskId", row.get("id"));
        out.put("taskNo", row.get("task_no"));
        String status = String.valueOf(row.get("status"));
        out.put("status", status);
        out.put("statusText", switch (status) {
            case "queued" -> "排队中";
            case "running" -> "执行中";
            case "success" -> "已完成";
            case "fail" -> "失败";
            default -> status;
        });
        out.put("statusLevel", switch (status) {
            case "success" -> "success";
            case "fail" -> "error";
            default -> "info";
        });
        Object rc = row.get("result_content");
        if (rc instanceof String s && !s.isBlank()) {
            rc = sanitizeTaskResult(sn, s);
        }
        out.put("resultContent", rc);
        out.put("faultCode", row.get("fault_code"));
        Object faultString = row.get("fault_string");
        out.put("faultString", faultString instanceof String text
                ? scrubEmbeddedText(text, !canSeeSecrets(sn)) : faultString);
        out.put("createdAt", row.get("created_at"));
        out.put("finishedAt", row.get("finished_at"));
        return Result.ok(out);
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();
    /** 兜底脱敏历史 result_content 诊断文本中内嵌的密钥赋值（占有量词 \s*+ 防回溯，覆盖裸值、单/双引号含转义值及内嵌键值） */
    private static final java.util.regex.Pattern EMBEDDED_SECRET_ASSIGN = java.util.regex.Pattern.compile(
            "(?i)([A-Za-z0-9_.\\-]*(?:password|presharedkey|keypassphrase|wepkey|passphrase|secret|pincode|sharedkey)[A-Za-z0-9_.\\-]*[\"']?\\s*[:=]\\s*+)(?:\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|[^;；，,\\)\\]\\}\\r\\n]+)");

    private static String scrubEmbeddedText(String raw, boolean maskSecrets) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        String s = com.PilotACS.cpe.service.BusinessSnapshotService.sanitizeSipUri(raw);
        if (maskSecrets) {
            s = EMBEDDED_SECRET_ASSIGN.matcher(s).replaceAll("$1******");
        }
        return s;
    }

    /** 防御性脱敏任务结果中的密钥/密码与 SIP URI 密码段（含历史诊断字符串内嵌密钥） */
    private String sanitizeTaskResult(String sn, String raw) {
        boolean canSeeSecrets = canSeeSecrets(sn);
        try {
            Object parsed = JSON.readValue(raw, Object.class);
            scrubTaskResultNode(parsed, !canSeeSecrets);
            return JSON.writeValueAsString(parsed);
        } catch (Exception ignore) {
            return scrubEmbeddedText(raw, !canSeeSecrets);
        }
    }

    private boolean canSeeSecrets(String sn) {
        var user = UserContext.get();
        return user != null && (user.isSuperAdmin()
                || (user.getPermissions() != null && user.getPermissions().contains("device:update")));
    }

    @SuppressWarnings("unchecked")
    private static void scrubTaskResultNode(Object node, boolean maskSecrets) {
        if (node instanceof Map<?, ?> rawMap) {
            Map<Object, Object> map = (Map<Object, Object>) rawMap;
            for (Map.Entry<Object, Object> e : map.entrySet()) {
                String k = e.getKey() == null ? "" : String.valueOf(e.getKey());
                Object v = e.getValue();
                if (v instanceof Map<?, ?> || v instanceof List<?>) {
                    scrubTaskResultNode(v, maskSecrets);
                } else if (v instanceof String s && !s.isEmpty()) {
                    if (maskSecrets && ("keyValue".equals(k) || CpeStore.isSecretLeaf(k))) {
                        e.setValue("******");
                    } else {
                        String clean = scrubEmbeddedText(s, maskSecrets);
                        if (!clean.equals(s)) {
                            e.setValue(clean);
                        }
                    }
                }
            }
        } else if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                Object item = list.get(i);
                if (item instanceof Map<?, ?> || item instanceof List<?>) {
                    scrubTaskResultNode(item, maskSecrets);
                } else if (item instanceof String s && !s.isEmpty()) {
                    String clean = scrubEmbeddedText(s, maskSecrets);
                    if (!clean.equals(s)) {
                        ((List<Object>) list).set(i, clean);
                    }
                }
            }
        }
    }

    /** 取消任务（仅排队中或无活跃会话的卡死任务可取消，优先 CAS 取消并记操作审计） */
    @RequiresPermission("device:update")
    @PostMapping("/{taskId}/cancel")
    public Result<Void> cancel(@PathVariable long taskId) {
        Map<String, Object> row = store.getTask(taskId);
        if (row == null) {
            throw new BusinessException(404, "任务不存在");
        }
        String sn = String.valueOf(row.get("sn"));
        if (taskService.cancelQueuedTask(taskId, sn, "人工取消")) {
            operLogService.log("设备", "取消任务", "sn=" + sn + "，taskId=" + taskId);
            return Result.ok();
        }
        var lock = cwmpService.lockFor(sn);
        lock.lock();
        try {
            row = store.getTask(taskId);
            if (row == null) {
                throw new BusinessException(404, "任务不存在");
            }
            String status = String.valueOf(row.get("status"));
            if ("success".equals(status) || "fail".equals(status)) {
                throw new BusinessException("任务已结束，无法取消");
            }
            CwmpSession s = cwmpService.findSessionBySn(sn);
            if (s != null && !s.isEnded()) {
                throw new BusinessException("任务状态已变化或仍有活跃会话，无法取消");
            }
            if (!store.cancelInactiveTask(taskId, "人工取消")) {
                throw new BusinessException("任务状态已变化，无法取消");
            }
            waitRegistry.signalDone(taskId);
        } finally {
            lock.unlock();
        }
        operLogService.log("设备", "取消任务", "sn=" + sn + "，taskId=" + taskId);
        return Result.ok();
    }
}
