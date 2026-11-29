/**
 * @author: tangsky001
 * @date:   2026年11月16日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.TaskRun;
import com.PilotACS.cpe.rpc.TaskPlanner;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.log.Logs;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** 首次上报初始化下发 */
@Service
@RequiredArgsConstructor
public class InitProvisionService {

    /** 系统自动任务创建人标识 */
    public static final String CREATED_BY = "system-init";
    /** 任务参数里的初始化标记 */
    public static final String PARAM_FLAG = "initProvision";
    /** 任务参数里的初始化配置摘要 */
    public static final String PARAM_SIG = "initProvisionSig";

    private static final int MAX_TRACKED_SNS = 50_000;

    /** 已排过初始化的 SN → 当时的配置摘要（LRU 防爆内存）；摘要不同即重下发 */
    private final Map<String, String> scheduled =
            Collections.synchronizedMap(new LinkedHashMap<>(1024, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_TRACKED_SNS;
                }
            });
    /** 下发失败次数 */
    private final Map<String, Integer> failures = new ConcurrentHashMap<>();

    private final CpeStore store;
    private final CpeProperties props;
    private final TaskPlanner planner;

    private void trackScheduled(String sn, String sig) {
        scheduled.put(sn, sig);
    }

    /** 当前 CR 账密 + 周期上报配置的摘要，配置变更后摘要变化触发重下发 */
    public String configSignature() {
        String raw = Objects.toString(props.getCrUsername(), "") + "|"
                + Objects.toString(props.getCrPassword(), "") + "|"
                + props.getInitPeriodicInformSeconds();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (int i = 0; i < 16; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    /** 未下发过（或配置已变更）则排初始化 SPV 到会话队首 */
    public void provisionIfNeeded(CwmpSession s) {
        String sn = s.getSn();
        if (sn == null) {
            return;
        }
        String sig = configSignature();
        if (sig.equals(scheduled.get(sn))) {
            return;
        }
        try {
            if (store.isInitProvisioned(sn, sig)) {
                trackScheduled(sn, sig);
                return;
            }
            if (store.countActiveTasks(sn, TaskPlanner.TYPE_SPV, CREATED_BY) > 0) {
                return;
            }
            long taskId = schedule(s, sig);
            trackScheduled(sn, sig);
            if (taskId > 0) {
                Logs.info(Logs.Module.CPE_PUSH, "首次上报，下发反向连接账密与周期上报",
                        "sn", sn, "任务", taskId,
                        "反向连接账号", props.getCrUsername(),
                        "周期上报秒", props.getInitPeriodicInformSeconds());
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "首次下发初始化参数失败", "sn", sn, "原因", e.toString());
        }
    }

    /** 设备恢复出厂后清去重与失败计数 */
    public void resetForBootstrap(String sn) {
        if (sn == null) {
            return;
        }
        scheduled.remove(sn);
        failures.remove(sn);
    }

    /** 下发失败后放开去重，连续 3 次失败则放弃 */
    public void retryLater(String sn) {
        if (sn == null) {
            return;
        }
        int n = failures.merge(sn, 1, Integer::sum);
        if (n >= 3) {
            trackScheduled(sn, configSignature());
            Logs.warn(Logs.Module.CPE_PUSH, "首次初始化参数多次下发失败，停止自动重试", "sn", sn, "失败次数", n);
        } else {
            scheduled.remove(sn);
        }
    }

    /** 只下发与设备当前值不一致的项，避免每次全量覆盖；无差异直接落摘要 */
    private long schedule(CwmpSession s, String sig) {
        String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
        List<Map<String, Object>> values = new ArrayList<>();
        String crUserPath = root + "ManagementServer.ConnectionRequestUsername";
        String crPassPath = root + "ManagementServer.ConnectionRequestPassword";
        String periodEnPath = root + "ManagementServer.PeriodicInformEnable";
        String periodIntPath = root + "ManagementServer.PeriodicInformInterval";

        String curUser = s.getData().value(crUserPath);
        boolean userChanged = !Objects.equals(props.getCrUsername(), curUser);
        if (isWritableOrUnknown(s, crUserPath)
                && props.getCrUsername() != null && !props.getCrUsername().isBlank() && userChanged) {
            values.add(nv(crUserPath, props.getCrUsername(), "string"));
        }
        String curPass = s.getData().value(crPassPath);
        if (isWritableOrUnknown(s, crPassPath)
                && props.getCrPassword() != null && !props.getCrPassword().isBlank()
                && (curPass == null || curPass.isEmpty() || !props.getCrPassword().equals(curPass) || userChanged)) {
            values.add(nv(crPassPath, props.getCrPassword(), "string"));
        }
        String curEn = s.getData().value(periodEnPath);
        if (isWritableOrUnknown(s, periodEnPath)
                && (curEn == null || "0".equals(curEn.trim()) || "false".equalsIgnoreCase(curEn.trim()))) {
            values.add(nv(periodEnPath, "1", "boolean"));
        }
        String targetPeriod = String.valueOf(props.getInitPeriodicInformSeconds());
        String curPeriod = s.getData().value(periodIntPath);
        if (isWritableOrUnknown(s, periodIntPath) && !targetPeriod.equals(curPeriod)) {
            values.add(nv(periodIntPath, targetPeriod, "unsignedInt"));
        }

        if (values.isEmpty()) {
            store.markInitProvisioned(s.getSn(), sig);
            return 0;
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("values", values);
        params.put(PARAM_FLAG, true);
        params.put(PARAM_SIG, sig);

        long taskId = store.insertTask(s.getSn(), TaskPlanner.TYPE_SPV, params, CREATED_BY);
        if (taskId <= 0) {
            return 0;
        }
        Map<String, Object> row = store.getTask(taskId);
        if (row == null) {
            return 0;
        }
        TaskRun run = planner.build(row, s.getData(), root, s.getModelParams());
        s.getQueue().addFirst(run);
        return taskId;
    }

    /** 初始化全量被设备拒绝后的降级：只补下发 CR 账密（保住反向唤醒能力） */
    public boolean scheduleCrOnlyFallback(CwmpSession s) {
        if (s == null || s.isEnded()) {
            return false;
        }
        String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
        List<Map<String, Object>> values = new ArrayList<>();
        String crUserPath = root + "ManagementServer.ConnectionRequestUsername";
        String crPassPath = root + "ManagementServer.ConnectionRequestPassword";
        if (isWritableOrUnknown(s, crUserPath)
                && props.getCrUsername() != null && !props.getCrUsername().isBlank()) {
            values.add(nv(crUserPath, props.getCrUsername(), "string"));
        }
        if (isWritableOrUnknown(s, crPassPath)
                && props.getCrPassword() != null && !props.getCrPassword().isBlank()) {
            values.add(nv(crPassPath, props.getCrPassword(), "string"));
        }
        if (values.isEmpty()) {
            return false;
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("values", values);
        params.put(PARAM_FLAG, true);
        params.put(PARAM_SIG, configSignature());
        params.put("initFallback", true);
        long taskId = store.insertTask(s.getSn(), TaskPlanner.TYPE_SPV, params, CREATED_BY);
        if (taskId <= 0) {
            return false;
        }
        Map<String, Object> row = store.getTask(taskId);
        if (row == null) {
            return false;
        }
        TaskRun run = planner.build(row, s.getData(), root, s.getModelParams());
        s.getQueue().addFirst(run);
        Logs.info(Logs.Module.CPE_PUSH, "初始化周期参数被设备拒绝，降级单独下发 CR 账密",
                "sn", s.getSn(), "任务", taskId);
        return true;
    }

    /** 参数不存在视为可写（设备还没上报过该节点）；存在则要求可写 */
    private boolean isWritableOrUnknown(CwmpSession s, String path) {
        CpeParam p = s.getData().get(path);
        return p == null || p.writable();
    }

    private Map<String, Object> nv(String name, String value, String type) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("value", value == null ? "" : value);
        m.put("type", type);
        return m;
    }
}
