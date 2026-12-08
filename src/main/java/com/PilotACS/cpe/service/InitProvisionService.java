/**
 * @author: tangsky001
 * @date:   2026年11月16日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.config.CpeProperties;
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

/** 首次上报初始化下发（ManagementServer.URL + ConnectionRequestUsername/Password + PeriodicInform*，TR-098 / TR-181 自动适配） */
@Service
@RequiredArgsConstructor
public class InitProvisionService {

    /** 系统自动任务创建人标识 */
    public static final String CREATED_BY = "system-init";
    /** 任务参数里的初始化标记 */
    public static final String PARAM_FLAG = "initProvision";
    /** 任务参数里的配置签名（ACS URL / CR 账密 / 周期变更后可自动重新下发） */
    public static final String PARAM_SIG = "initProvisionSig";
    /** 任务参数里的目标 ACS URL */
    public static final String PARAM_ACS_URL = "initTargetUrl";
    /** 任务参数里的降级层级（0=全量含周期, 1=仅URL+CR账密, 2=仅CR账密） */
    public static final String PARAM_FALLBACK_LEVEL = "initFallbackLevel";

    private static final int MAX_TRACKED_SNS = 50_000;
    /** TR-069 §3.7.1.5 写入 ManagementServer.URL 后设备立刻触发 0 BOOTSTRAP 确认的防循环冷却窗口 */
    private static final long SELF_BOOTSTRAP_COOLDOWN_MS = 120_000L;
    /** FactoryReset 指令受理后等待设备真正复位上报 0 BOOTSTRAP/1 BOOT 的保护窗口（覆盖慢速光猫最长 3~5 分钟擦除重启） */
    private static final long PENDING_RESET_TTL_MS = 600_000L;
    /** ACS 主动下发 Reboot 指令后的自重启识别窗口（避免重启下发工单因模板内自带 Reboot 陷入死循环） */
    private static final long PENDING_REBOOT_TTL_MS = 180_000L;
    /** 反向连接 401 鉴权失败触发自动重初始化的最小冷却间隔（防止设备拒绝 SPV 时反复清空） */
    private static final long CR_AUTH_INVALIDATE_COOLDOWN_MS = 300_000L;

    /** 已排过初始化的 SN → 配置签名（有界 LRU，避免 5 万容量清空抖动） */
    private final Map<String, String> scheduled = Collections.synchronizedMap(
            new LinkedHashMap<>(1024, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_TRACKED_SNS;
                }
            });
    /** 下发失败次数 */
    private final Map<String, Integer> failures = new ConcurrentHashMap<>();
    /** 最近一次排程的签名（用于三次失败后按签名封顶，配置变更后仍可自动重发） */
    private final Map<String, String> lastSigBySn = new ConcurrentHashMap<>();
    /** 最近一次初始化下发成功时间戳（内存快速路径，配合 MySQL init_provisioned_at 跨重启生效） */
    private final Map<String, Long> lastSucceededAt = new ConcurrentHashMap<>();
    /** 最近受理 FactoryReset 但尚未收到复位后 0 BOOTSTRAP/1 BOOT 的设备时间戳 */
    private final Map<String, Long> pendingFactoryResetAt = new ConcurrentHashMap<>();
    /** 最近由本 ACS 下发 Reboot 指令的设备时间戳（防重启下发工单因模板自带 Reboot 死循环） */
    private final Map<String, Long> pendingSelfRebootAt = new ConcurrentHashMap<>();
    /** 反向连接 401 自动清除初始化标记的节流记录 */
    private final Map<String, Long> lastCrAuthInvalidatedAt = new ConcurrentHashMap<>();

    private void trackScheduled(String sn, String sig) {
        scheduled.put(sn, sig);
        if (lastSigBySn.size() >= MAX_TRACKED_SNS && !lastSigBySn.containsKey(sn)) {
            var it = lastSigBySn.keySet().iterator();
            for (int i = 0; i < 1000 && it.hasNext(); i++) {
                it.next();
                it.remove();
            }
        }
        lastSigBySn.put(sn, sig);
    }

    /** 初始化 SPV 成功后清失败计数、锁定当前签名并记录完成时间 */
    public void markSucceeded(String sn, String sig) {
        if (sn == null) {
            return;
        }
        failures.remove(sn);
        if (lastSucceededAt.size() >= MAX_TRACKED_SNS && !lastSucceededAt.containsKey(sn)) {
            var it = lastSucceededAt.keySet().iterator();
            for (int i = 0; i < 1000 && it.hasNext(); i++) {
                it.next();
                it.remove();
            }
        }
        lastSucceededAt.put(sn, System.currentTimeMillis());
        if (sig != null && !sig.isBlank()) {
            trackScheduled(sn, sig);
        }
    }

    /** 兼容旧签名调用 */
    public boolean isSelfTriggeredBootstrap(String sn, String targetUrl, boolean hasBootEvent) {
        return isSelfTriggeredBootstrap(sn, targetUrl, hasBootEvent, false);
    }

    /**
     * 判断本次 0 BOOTSTRAP 是否由本 ACS 写入 ManagementServer.URL 所触发（TR-069 §3.7.1.5）：
     * - 刚完成同签名初始化不足 120s（内存或 MySQL init_provisioned_at）→ 必为 URL 确认回声（如 NBEL 0.3s / ZTE 20s / RCOM 0.3s），绝不清库重发；
     * - 未携带 1 BOOT 但携带 2 PERIODIC 且同签名已入库（如 NBEL 固件粘滞的 [0 BOOTSTRAP, X CMCC BIND, 2 PERIODIC]）→ 视为粘滞确认，避免周期循环；
     * - 超过 120s 且非周期上报（如手动捅复位孔或恢复出厂完成后的 [0 BOOTSTRAP] / [4 VALUE CHANGE, 0 BOOTSTRAP] / [0 BOOTSTRAP, X CMCC BIND]）→ 放行重新下发 CR 账密与 ACS URL！
     */
    public boolean isSelfTriggeredBootstrap(String sn, String targetUrl, boolean hasBootEvent, boolean hasPeriodicEvent) {
        return isSelfTriggeredBootstrap(sn, targetUrl, hasBootEvent, hasPeriodicEvent, false);
    }

    public boolean isSelfTriggeredBootstrap(String sn, String targetUrl, boolean hasBootEvent,
                                            boolean hasPeriodicEvent, boolean isSelfReboot) {
        if (sn == null || sn.isBlank()) {
            return false;
        }
        if (isPendingFactoryReset(sn)) {
            return false;
        }
        String sig = configSignature(targetUrl);
        try {
            Long dbAt = store.findInitProvisionedAt(sn, sig);
            if (dbAt == null) {
                return false;
            }
            if (!hasBootEvent && hasPeriodicEvent) {
                trackScheduled(sn, sig);
                return true;
            }
            long latest = dbAt > 0 ? dbAt : lastSucceededAt.getOrDefault(sn, 0L);
            if (latest > 0 && (System.currentTimeMillis() - latest) < SELF_BOOTSTRAP_COOLDOWN_MS) {
                trackScheduled(sn, sig);
                return true;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    /** 记录本 ACS 刚刚向设备下发并受理了 Reboot RPC */
    public void markPendingSelfReboot(String sn) {
        if (sn == null || sn.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (pendingSelfRebootAt.size() >= MAX_TRACKED_SNS && !pendingSelfRebootAt.containsKey(sn)) {
            pendingSelfRebootAt.entrySet().removeIf(e -> (now - e.getValue()) >= PENDING_REBOOT_TTL_MS);
        }
        pendingSelfRebootAt.put(sn, now);
    }

    /** 消费待自重启标记：仅在收到 1 BOOT 时调用，避免普通周期上报提前消耗 */
    public boolean consumePendingSelfReboot(String sn) {
        if (sn == null || sn.isBlank()) {
            return false;
        }
        Long at = pendingSelfRebootAt.remove(sn);
        return at != null && (System.currentTimeMillis() - at) < PENDING_REBOOT_TTL_MS;
    }

    /** 受理 FactoryReset 后进入待复位保护窗口：在真正收到 0 BOOTSTRAP/1 BOOT 前禁止抢跑预下发初始化（防止写进复位前旧配置后被新复位抹掉） */
    public void markPendingFactoryReset(String sn) {
        if (sn == null || sn.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (pendingFactoryResetAt.size() >= MAX_TRACKED_SNS && !pendingFactoryResetAt.containsKey(sn)) {
            pendingFactoryResetAt.entrySet().removeIf(e -> (now - e.getValue()) >= PENDING_RESET_TTL_MS);
        }
        pendingFactoryResetAt.put(sn, now);
        resetForBootstrap(sn);
    }

    /** 查询设备是否处于 FactoryReset 待复位保护窗口（同时兼容进程重启后的 MySQL PENDING_RESET 标记） */
    public boolean isPendingFactoryReset(String sn) {
        if (sn == null || sn.isBlank()) {
            return false;
        }
        long now = System.currentTimeMillis();
        Long memAt = pendingFactoryResetAt.get(sn);
        if (memAt != null) {
            if ((now - memAt) < PENDING_RESET_TTL_MS) {
                return true;
            }
            pendingFactoryResetAt.remove(sn, memAt);
        }
        try {
            Long dbAt = store.findPendingResetAt(sn);
            if (dbAt != null && dbAt > 0 && (now - dbAt) < PENDING_RESET_TTL_MS) {
                pendingFactoryResetAt.put(sn, dbAt);
                return true;
            }
        } catch (Exception ignore) {
        }
        return false;
    }

    /** 收到复位后的 0 BOOTSTRAP 或 1 BOOT 时消费待复位标记，放行立即下发初始化参数 */
    public void consumePendingFactoryReset(String sn) {
        if (sn != null) {
            pendingFactoryResetAt.remove(sn);
        }
    }

    /**
     * 反向连接（CR）收到设备 HTTP 401 鉴权拒绝时的自愈兜底：
     * 清除初始化标记，使设备下一次 Inform 自动重新下发 ConnectionRequestUsername/Password（按 5 分钟冷却防循环）。
     */
    public void invalidateForCrAuthFailure(String sn) {
        if (sn == null || sn.isBlank()) {
            return;
        }
        if (isPendingFactoryReset(sn)) {
            return;
        }
        long now = System.currentTimeMillis();
        Long prevAt = lastCrAuthInvalidatedAt.get(sn);
        if (prevAt != null && (now - prevAt) < CR_AUTH_INVALIDATE_COOLDOWN_MS) {
            return;
        }
        String prevSched = scheduled.get(sn);
        if (prevSched != null && prevSched.startsWith("FAILED:")) {
            return;
        }
        if (lastCrAuthInvalidatedAt.size() >= MAX_TRACKED_SNS && !lastCrAuthInvalidatedAt.containsKey(sn)) {
            lastCrAuthInvalidatedAt.entrySet().removeIf(e -> (now - e.getValue()) >= CR_AUTH_INVALIDATE_COOLDOWN_MS);
        }
        lastCrAuthInvalidatedAt.put(sn, now);
        try {
            store.clearInitProvisioned(sn);
            resetForBootstrap(sn);
            Logs.info(Logs.Module.CPE_PUSH, "检测到反向连接 401 鉴权失败，已标记设备下次上报自动重下发反向连接账密", "sn", sn);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "401 重置初始化标记失败", "sn", sn, "原因", e.toString());
        }
    }

    /** 解除内存去重（用于队列内初始化任务因会话提前中断尚未执行时，允许下一次 Inform 立即重排） */
    public void clearScheduled(String sn) {
        if (sn != null) {
            scheduled.remove(sn);
        }
    }

    /** 解析应下发给设备的 ACS URL（优先显式配置 acs.cpe.acs-url，留空则自动使用光猫本次 Inform 请求地址） */
    public String resolveTargetAcsUrl(CwmpSession s) {
        if (props.getAcsUrl() != null && !props.getAcsUrl().isBlank()) {
            return props.getAcsUrl().trim();
        }
        if (s != null && s.getRequestAcsUrl() != null && !s.getRequestAcsUrl().isBlank()) {
            return s.getRequestAcsUrl().trim();
        }
        return null;
    }

    /** 当前初始化配置签名（无会话兜底） */
    public String configSignature() {
        return configSignature(props.getAcsUrl());
    }

    /** 当前初始化配置签名（含 ACS URL + CR 账密 + 周期，任一变更自动重新下发） */
    public String configSignature(String targetAcsUrl) {
        String raw = "v2-init-url|"
                + Objects.toString(targetAcsUrl == null ? "" : targetAcsUrl.trim(), "") + "|"
                + Objects.toString(props.getCrUsername(), "") + "|"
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

    private final CpeStore store;
    private final CpeProperties props;
    private final TaskPlanner planner;

    /** 库中未下发（init_provisioned=0）或配置签名已变更时，第一时间将 URL + 反向连接账密 + 周期上报 SPV 排到会话队首 */
    public void provisionIfNeeded(CwmpSession s) {
        String sn = s.getSn();
        if (sn == null) {
            return;
        }
        String targetUrl = resolveTargetAcsUrl(s);
        String sig = configSignature(targetUrl);
        String prev = scheduled.get(sn);
        if (sig.equals(prev) || ("FAILED:" + sig).equals(prev)) {
            return;
        }
        if (isPendingFactoryReset(sn)) {
            Logs.debug(Logs.Module.CPE_PUSH,
                    "设备正等待恢复出厂复位，暂缓预下发初始化参数，待复位后 0 BOOTSTRAP/1 BOOT 立即下发",
                    "sn", sn);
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
            long taskId = schedule(s, sig, targetUrl);
            if (taskId > 0) {
                trackScheduled(sn, sig);
                Logs.info(Logs.Module.CPE_PUSH, "首次上报，第一时间下发 ACS URL、反向连接账密与周期上报",
                        "sn", sn, "任务", taskId,
                        "acsUrl", targetUrl == null ? "(跳过)" : targetUrl,
                        "反向连接账号", props.getCrUsername(),
                        "周期上报秒", props.getInitPeriodicInformSeconds());
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "首次下发初始化参数失败", "sn", sn, "原因", e.toString());
        }
    }

    /** 设备恢复出厂后清去重、失败计数与冷却时间 */
    public void resetForBootstrap(String sn) {
        if (sn == null) {
            return;
        }
        scheduled.remove(sn);
        failures.remove(sn);
        lastSigBySn.remove(sn);
        lastSucceededAt.remove(sn);
    }

    /** 下发失败后放开去重，连续 3 次失败则按当前配置签名停止自动重试（MySQL init_provisioned 保持 0 未下发，配置变更后仍可重试） */
    public void retryLater(String sn) {
        retryLater(sn, null);
    }

    public void retryLater(String sn, String sig) {
        if (sn == null) {
            return;
        }
        int n = failures.merge(sn, 1, Integer::sum);
        if (n >= 3) {
            String effectiveSig = (sig != null && !sig.isBlank())
                    ? sig : lastSigBySn.getOrDefault(sn, configSignature());
            scheduled.put(sn, "FAILED:" + effectiveSig);
            Logs.warn(Logs.Module.CPE_PUSH, "首次初始化参数多次下发失败，停止自动重试", "sn", sn, "失败次数", n);
        } else {
            scheduled.remove(sn);
        }
    }

    private long schedule(CwmpSession s, String sig, String targetUrl) {
        String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
        List<Map<String, Object>> values = new ArrayList<>();
        String urlPath = root + "ManagementServer.URL";
        String crUserPath = root + "ManagementServer.ConnectionRequestUsername";
        String crPassPath = root + "ManagementServer.ConnectionRequestPassword";
        String periodEnPath = root + "ManagementServer.PeriodicInformEnable";
        String periodIntPath = root + "ManagementServer.PeriodicInformInterval";

        // 绝不因存量 GPN 误报 Writable=0 跳过核心初始化参数，直接交由设备侧 SPV 裁决，失败自动走 1→2 级降级
        if (targetUrl != null && !targetUrl.isBlank()) {
            values.add(nv(urlPath, targetUrl, "string"));
        }
        if (props.getCrUsername() != null && !props.getCrUsername().isBlank()) {
            values.add(nv(crUserPath, props.getCrUsername(), "string"));
        }
        if (props.getCrPassword() != null) {
            values.add(nv(crPassPath, props.getCrPassword(), "string"));
        }
        values.add(nv(periodEnPath, "1", "boolean"));
        values.add(nv(periodIntPath, String.valueOf(props.getInitPeriodicInformSeconds()), "unsignedInt"));

        return enqueueInitTask(s, root, values, sig, targetUrl, 0);
    }

    /**
     * 运营商固件锁定 PeriodicInform* 或 ManagementServer.URL 导致整包 init SPV 失败时逐级降级：
     * - level 1：下发 [URL, ConnectionRequestUsername, ConnectionRequestPassword]（剔除周期参数）
     * - level 2：仅下发 [ConnectionRequestUsername, ConnectionRequestPassword]（运营商硬锁 URL 时保底写通 CR 账密）
     */
    public boolean scheduleFallback(CwmpSession s, int nextLevel, String sig, String targetUrl) {
        if (s == null || s.isEnded()) {
            return false;
        }
        String effectiveUrl = (targetUrl != null && !targetUrl.isBlank()) ? targetUrl.trim() : resolveTargetAcsUrl(s);
        int level = nextLevel;
        if (level == 1 && (effectiveUrl == null || effectiveUrl.isBlank())) {
            level = 2;
        }
        if (level > 2) {
            return false;
        }
        String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
        List<Map<String, Object>> values = new ArrayList<>();
        if (level == 1) {
            values.add(nv(root + "ManagementServer.URL", effectiveUrl, "string"));
        }
        if (props.getCrUsername() != null && !props.getCrUsername().isBlank()) {
            values.add(nv(root + "ManagementServer.ConnectionRequestUsername", props.getCrUsername(), "string"));
        }
        if (props.getCrPassword() != null) {
            values.add(nv(root + "ManagementServer.ConnectionRequestPassword", props.getCrPassword(), "string"));
        }
        if (values.isEmpty()) {
            return false;
        }
        String effectiveSig = (sig != null && !sig.isBlank()) ? sig : configSignature(effectiveUrl);
        long taskId = enqueueInitTask(s, root, values, effectiveSig, effectiveUrl, level);
        if (taskId <= 0) {
            return false;
        }
        Logs.info(Logs.Module.CPE_PUSH,
                level == 1 ? "初始化周期参数被设备拒绝，降级下发 ACS URL + CR 账密"
                        : "初始化 ManagementServer.URL 被设备锁定，降级仅下发 CR 账密",
                "sn", s.getSn(), "任务", taskId, "降级级别", level);
        return true;
    }

    /** 兼容旧调用：降级仅下发 CR 账密 */
    public boolean scheduleCrOnlyFallback(CwmpSession s) {
        String targetUrl = resolveTargetAcsUrl(s);
        return scheduleFallback(s, 2, configSignature(targetUrl), targetUrl);
    }

    private long enqueueInitTask(CwmpSession s, String root, List<Map<String, Object>> values,
                                 String sig, String targetUrl, int fallbackLevel) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("values", values);
        params.put(PARAM_FLAG, true);
        params.put(PARAM_SIG, sig);
        if (targetUrl != null && !targetUrl.isBlank()) {
            params.put(PARAM_ACS_URL, targetUrl);
        }
        params.put(PARAM_FALLBACK_LEVEL, fallbackLevel);
        if (fallbackLevel > 0) {
            params.put("initFallback", true);
        }

        long taskId = store.insertTask(s.getSn(), TaskPlanner.TYPE_SPV, params, CREATED_BY);
        if (taskId <= 0) {
            return 0L;
        }
        try {
            Map<String, Object> row = store.getTask(taskId);
            if (row == null) {
                throw new IllegalStateException("已建初始化任务无法读取: " + taskId);
            }
            TaskRun run = planner.build(row, s.getData(), root, s.getModelParams());
            s.getQueue().addFirst(run);
            return taskId;
        } catch (RuntimeException e) {
            store.updateTask(taskId, "fail", "0", "初始化任务组装失败: " + e.getMessage(), null);
            throw e;
        }
    }

    private Map<String, Object> nv(String name, String value, String type) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("value", value == null ? "" : value);
        m.put("type", type);
        return m;
    }
}
