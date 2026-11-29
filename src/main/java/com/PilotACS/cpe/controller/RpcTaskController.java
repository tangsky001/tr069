/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.controller;

import com.PilotACS.acl.DeviceAclService;
import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.cpe.server.TaskWaitRegistry;
import com.PilotACS.cpe.service.BusinessSnapshotService;
import com.PilotACS.cpe.service.TaskService;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.result.Result;
import com.PilotACS.common.security.LoginUser;
import com.PilotACS.common.security.RequiresPermission;
import com.PilotACS.common.security.UserContext;
import com.PilotACS.service.SysOperLogService;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;

/** 下发任务进度查询（前端轮询 /rpc/{taskId}） */
@RestController
@RequestMapping("/rpc")
@RequiredArgsConstructor
@RequiresPermission("device:view")
public class RpcTaskController {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** 文本里内嵌的密码类赋值（json/url/命令行形态），展示前打码 */
    private static final Pattern EMBEDDED_SECRET_ASSIGN = Pattern.compile(
            "(?i)([A-Za-z0-9_.\\-]*(?:password|presharedkey|keypassphrase|wepkey|passphrase|secret|pincode|sharedkey)[A-Za-z0-9_.\\-]*[\"']?\\s*[:=]\\s*+)"
                    + "(?:\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|[^;；，,)\\]\\}\\r\\n]+)");

    private final CpeStore store;
    private final CwmpService cwmpService;
    private final TaskService taskService;
    private final TaskWaitRegistry taskWaitRegistry;
    private final DeviceAclService aclService;
    private final SysOperLogService operLogService;

    /** 任务归属权限校验 */
    private void requireOnu(String sn, String action) {
        if (!aclService.allowedOnu(UserContext.get(), sn, action)) {
            throw new BusinessException(403, "无该光猫的操作权限");
        }
    }

    /** 查询指定光猫待执行/执行中的 RPC 任务 */
    @GetMapping("/device/{sn}/pending")
    public Result<Map<String, Object>> devicePending(@PathVariable String sn) {
        requireOnu(sn, "view");
        List<Map<String, Object>> tasks =
                store.activeTasksBySn(List.of(sn)).getOrDefault(sn, List.of());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sn", sn);
        out.put("pendingCount", tasks.size());
        out.put("tasks", tasks);
        return Result.ok(out);
    }

    @GetMapping("/{taskId}")
    public Result<Map<String, Object>> task(@PathVariable long taskId) {
        Map<String, Object> row = store.getTask(taskId);
        if (row == null) {
            throw new BusinessException(404, "任务不存在");
        }
        String sn = String.valueOf(row.get("sn"));
        requireOnu(sn, "view");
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
        // 回参内容脱敏：SIP URI 密码段 + 内嵌密码赋值打码（无密钥查看权限时）
        Object rc = row.get("result_content");
        if (rc instanceof String s && !s.isBlank()) {
            rc = sanitizeTaskResult(sn, s);
        }
        out.put("resultContent", rc);
        out.put("faultCode", row.get("fault_code"));
        out.put("faultString", row.get("fault_string"));
        out.put("createdAt", row.get("created_at"));
        out.put("finishedAt", row.get("finished_at"));
        return Result.ok(out);
    }

    /** 无密钥查看权限时是否需要打码 */
    private boolean needMaskSecrets(String sn) {
        LoginUser user = UserContext.get();
        return !(user != null && (user.isSuperAdmin()
                || user.getPermissions() != null && user.getPermissions().contains("device:update")
                && aclService.allowedOnu(user, sn, "operate")));
    }

    /** 任务结果 JSON 脱敏（非 JSON 文本走整串清洗） */
    private String sanitizeTaskResult(String sn, String raw) {
        boolean mask = needMaskSecrets(sn);
        try {
            Object parsed = JSON.readValue(raw, Object.class);
            scrubTaskResultNode(parsed, mask);
            return JSON.writeValueAsString(parsed);
        } catch (Exception ignore) {
            return scrubEmbeddedText(raw, mask);
        }
    }

    /** 文本脱敏：SIP URI 密码段 + 内嵌密码赋值 */
    private static String scrubEmbeddedText(String raw, boolean maskSecrets) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        String s = BusinessSnapshotService.sanitizeSipUri(raw);
        if (maskSecrets) {
            s = EMBEDDED_SECRET_ASSIGN.matcher(s).replaceAll("$1******");
        }
        return s;
    }

    /** 递归脱敏任务结果树 */
    @SuppressWarnings("unchecked")
    private static void scrubTaskResultNode(Object node, boolean maskSecrets) {
        if (node instanceof Map<?, ?> rawMap) {
            Map<Object, Object> map = (Map<Object, Object>) rawMap;
            for (Map.Entry<Object, Object> entry : map.entrySet()) {
                String k = entry.getKey() == null ? "" : String.valueOf(entry.getKey());
                Object v = entry.getValue();
                if (v instanceof Map || v instanceof List) {
                    scrubTaskResultNode(v, maskSecrets);
                    continue;
                }
                if (!(v instanceof String s) || s.isEmpty()) {
                    continue;
                }
                if (maskSecrets && ("keyValue".equals(k) || CpeStore.isSecretLeaf(k))) {
                    entry.setValue("******");
                    continue;
                }
                String clean = scrubEmbeddedText(s, maskSecrets);
                if (!clean.equals(s)) {
                    entry.setValue(clean);
                }
            }
        } else if (node instanceof List<?> list) {
            List<Object> items = (List<Object>) list;
            for (int i = 0; i < items.size(); i++) {
                Object item = items.get(i);
                if (item instanceof Map || item instanceof List) {
                    scrubTaskResultNode(item, maskSecrets);
                    continue;
                }
                if (!(item instanceof String s) || s.isEmpty()) {
                    continue;
                }
                String clean = scrubEmbeddedText(s, maskSecrets);
                if (!clean.equals(s)) {
                    items.set(i, clean);
                }
            }
        }
    }

    /** 取消任务（仅排队中可取消） */
    @RequiresPermission("device:update")
    @PostMapping("/{taskId}/cancel")
    public Result<Void> cancel(@PathVariable long taskId) {
        Map<String, Object> row = store.getTask(taskId);
        if (row == null) {
            throw new BusinessException(404, "任务不存在");
        }
        String sn = String.valueOf(row.get("sn"));
        requireOnu(sn, "operate");
        // 排队中的直接走统一撤销（含会话队列摘除与等待方唤醒）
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
                if (s.getCurrent() != null && s.getCurrent().getTaskId() == taskId) {
                    throw new BusinessException("任务正在执行中，无法取消");
                }
                s.getQueue().removeIf(r -> r.getTaskId() == taskId);
            }
            store.updateTask(taskId, "fail", "cancel", "人工取消", null);
            taskWaitRegistry.signalDone(taskId);
        } finally {
            lock.unlock();
        }
        operLogService.log("设备", "取消任务", "sn=" + sn + "，taskId=" + taskId);
        return Result.ok();
    }
}
