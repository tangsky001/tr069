/**
 * @author: tangsky001
 * @date:   2026年11月18日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.IspVariant;
import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.PilotACS.common.security.LoginUser;
import com.PilotACS.common.security.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 设备本地管理与敏感信息读取：超管账号查询、Telnet 状态/开关/凭据。 */
@Service
@RequiredArgsConstructor
public class DeviceAdminService {

    /** 本地账号父路径形态（含 CLI 用户） */
    private static final Pattern LOCAL_ACCOUNT_PARENT =
            Pattern.compile("[._](User|WebUserInfo|CLIUserInfo|TeleComAccount)\\.(\\d+\\.)?$");

    /** User 实例探测上限 */
    private static final int MAX_USER_INSTANCE = 4;

    private static final Set<String> USERNAME_LEAVES =
            Set.of("username", "adminusername", "superusername");
    private static final Set<String> PASSWORD_LEAVES =
            Set.of("password", "userpassword", "adminpassword", "superpassword");

    /** GPV 采集任务等待窗口（秒） */
    private static final int READ_TIMEOUT_SECONDS = 70;

    /** Telnet 开关下发等待窗口（秒） */
    private static final int TELNET_SWITCH_TIMEOUT_SECONDS = 30;

    /** 一次凭据查询全流程的总超时预算（查询状态 + 自动开启 + 读凭据三步共用） */
    private static final long CREDENTIALS_BUDGET_MS = 110_000L;

    private final CpeStore store;
    private final TaskService taskService;
    private final CwmpService cwmpService;
    private final CpeProperties props;

    /** 查询设备本地账号 */
    public Map<String, Object> queryAdminAccount(String sn) {
        Map<String, Object> device = requireDevice(sn);
        String root = rootOf(device);
        String isp = str(device.get("isp"));
        boolean online = sessionAlive(sn) || "online".equals(device.get("status"));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sn", sn);
        out.put("online", online);
        out.put("rootNode", root);

        if (!online && blank(str(device.get("connection_request_url")))) {
            return finish(out, "offline", List.of(),
                    "设备离线且无法反向唤醒：台账里没有这台设备的连接请求地址，"
                            + "检查纳管时设备是否上报了 ConnectionRequestURL");
        }

        Map<String, CpeParam> tree = mergedTree(sn);
        List<String> candidates = adminCandidates(root, isp, tree);
        ReadResult read = readValues(sn, candidates, READ_TIMEOUT_SECONDS);
        if ("fail".equals(read.status)) {
            return finish(out, "fail", List.of(),
                    "读取账号参数失败：" + blankTo(read.fault, "设备回 Fault，重试无效请查后端日志"));
        }
        if ("timeout".equals(read.status)) {
            return finish(out, "timeout", List.of(),
                    online
                            ? "设备 " + READ_TIMEOUT_SECONDS + " 秒内没有回账号参数，稍后重试"
                            : "设备离线，指令已排队，等设备上报（周期上报约 5 分钟）后自动执行，请稍后重试");
        }
        List<Map<String, Object>> accounts = assemble(read.values);
        if (accounts.isEmpty()) {
            return finish(out, "empty", List.of(),
                    "设备没有可用的本地账号节点，定制节点与通用 User 实例都读不到");
        }
        Logs.info(Logs.Module.CPE_PUSH, "查询设备本地账号完成", "sn", sn, "账号数", accounts.size());
        return finish(out, "success", accounts, null);
    }

    /** GPV 读取结果 */
    private record ReadResult(String status, String fault, Map<String, String> values) {
        static ReadResult of(String status, Map<String, String> values) {
            return new ReadResult(status, null, values);
        }

        static ReadResult of(String status, String fault, Map<String, String> values) {
            return new ReadResult(status, fault, values);
        }
    }

    /** 建 GPV 任务读指定参数并轮询取值；names 支持以 . 结尾的对象路径（展开子树取值） */
    private ReadResult readValues(String sn, List<String> names, int timeoutSeconds) {
        if (names.isEmpty()) {
            return ReadResult.of("fail", "没有可读取的参数路径", Map.of());
        }
        long taskId;
        try {
            taskId = taskService.createTask(sn, "GetParameterValues", Map.of("names", names),
                    currentOperator());
        } catch (Exception e) {
            return ReadResult.of("fail", e.getMessage(), Map.of());
        }
        Map<String, Object> task = taskService.awaitTask(taskId, timeoutSeconds);
        String status = task == null ? "timeout" : str(task.get("status"));
        if ("fail".equals(status)) {
            return ReadResult.of("fail", str(task.get("fault_string")), Map.of());
        }
        if (!"success".equals(status)) {
            // 超时且任务还在排队（设备不在线），取消排队避免之后设备上线时空跑一次无主任务
            if ("queued".equals(status)) {
                taskService.cancelQueuedTask(taskId, sn, "管理参数读取超时取消排队");
            }
            return ReadResult.of("timeout", Map.of());
        }
        Map<String, String> values = new LinkedHashMap<>();
        long deadline = System.currentTimeMillis() + 6000;
        int lastFound = -1;
        int stable = 0;
        while (System.currentTimeMillis() < deadline) {
            Map<String, CpeParam> tree = mergedTree(sn);
            int found = 0;
            for (String n : names) {
                if (n.endsWith(".")) {
                    // 对象路径：取该子树下所有叶子值
                    for (Map.Entry<String, CpeParam> e : tree.entrySet()) {
                        if (e.getKey().startsWith(n) && e.getValue() != null
                                && e.getValue().value() != null && !e.getValue().value().isBlank()) {
                            values.putIfAbsent(e.getKey(), e.getValue().value());
                            found++;
                        }
                    }
                    continue;
                }
                CpeParam p = tree.get(n);
                if (p != null && p.value() != null && !p.value().isBlank()) {
                    values.put(n, p.value());
                    found++;
                }
            }
            if (found == lastFound) {
                if (++stable >= 2) {
                    break;
                }
            } else {
                stable = 0;
                lastFound = found;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return ReadResult.of("success", values);
    }

    /** 账号候选路径 */
    private List<String> adminCandidates(String root, String isp, Map<String, CpeParam> tree) {
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        for (String p : tree.keySet()) {
            if (p.endsWith(".")) {
                continue;
            }
            String leaf = leafOf(p).toLowerCase(Locale.ROOT);
            if (!USERNAME_LEAVES.contains(leaf) && !PASSWORD_LEAVES.contains(leaf)) {
                continue;
            }
            String parent = parentOf(p);
            if (!LOCAL_ACCOUNT_PARENT.matcher(parent).find()) {
                continue;
            }
            // 命中的叶子本身也在候选里（adminusername/superpassword 等别名叶子直接可读）
            paths.add(p);
            for (String cand : new String[]{"Username", "UserName", "Password", "Userpassword"}) {
                if (tree.containsKey(parent + cand)) {
                    paths.add(parent + cand);
                }
            }
        }
        for (String node : ispAdminNodes(isp)) {
            // 树非空时定制节点必须真实存在才下发 GPV，避免对不支持机型整批回 Fault
            if (!tree.isEmpty() && !tree.containsKey(root + node + "Username") && !tree.containsKey(root + node)) {
                continue;
            }
            paths.add(root + node + "Username");
            paths.add(root + node + "Password");
        }
        if (paths.isEmpty()) {
            paths.addAll(genericPaths(root));
        }
        return new ArrayList<>(paths);
    }

    /** 运营商定制超管节点 */
    private List<String> ispAdminNodes(String isp) {
        String code = str(IspVariant.of(isp));
        return switch (code == null ? "" : code) {
            case "CM" -> List.of("DeviceInfo.X_CMCC_TeleComAccount.");
            case "CT" -> List.of("DeviceInfo.X_CT-COM_TeleComAccount.");
            case "CU" -> List.of("DeviceInfo.X_CU_TeleComAccount.");
            default -> List.of();
        };
    }

    /** 通用账号路径 */
    private static List<String> genericPaths(String root) {
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        for (int i = 1; i <= MAX_USER_INSTANCE; i++) {
            String base = root + "UserInterface.X_HW_WebUserInfo." + i + ".";
            paths.add(base + "UserName");
            paths.add(base + "Username");
            paths.add(base + "Password");
        }
        for (int i = 1; i <= MAX_USER_INSTANCE; i++) {
            paths.add(root + "User." + i + ".Username");
            paths.add(root + "User." + i + ".Password");
        }
        return new ArrayList<>(paths);
    }

    /** 把读到的路径按账号对象实例配对成账号 */
    static List<Map<String, Object>> assemble(Map<String, String> values) {
        Map<String, Map<String, String>> grouped = new TreeMap<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String path = entry.getKey();
            String parent = parentOf(path);
            if (!LOCAL_ACCOUNT_PARENT.matcher(parent).find()) {
                continue;
            }
            String field;
            String leaf = leafOf(path).toLowerCase();
            if (USERNAME_LEAVES.contains(leaf)) {
                field = "username";
            } else if (PASSWORD_LEAVES.contains(leaf)) {
                field = "password";
            } else {
                continue;
            }
            String value = entry.getValue();
            if (value == null || value.isBlank()) {
                continue;
            }
            grouped.computeIfAbsent(parent, k -> new LinkedHashMap<>())
                    .putIfAbsent(field, value);
        }
        List<Map<String, Object>> accounts = new ArrayList<>(grouped.size());
        for (Map.Entry<String, Map<String, String>> entry : grouped.entrySet()) {
            Map<String, String> fields = entry.getValue();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", entry.getKey());
            item.put("instance", instanceOf(entry.getKey()));
            item.put("username", fields.getOrDefault("username", ""));
            item.put("password", fields.getOrDefault("password", ""));
            accounts.add(item);
        }
        return accounts;
    }

    /** 查询设备 Telnet 使能状态 */
    public Map<String, Object> telnetStatus(String sn) {
        Map<String, Object> device = requireDevice(sn);
        Map<String, Object> out = baseOut(sn, device);
        Map<String, CpeParam> tree = mergedTree(sn);
        String enablePath = telnetEnablePath(tree);
        if (enablePath == null) {
            return finish(out, "unsupported", null,
                    "设备参数树中未发现 Telnet 开关节点（TelnetEnable / X_CMCC_TelnetEnable 等），"
                            + "请先完成机型适配采集参数树");
        }
        // 在线设备走 GPV 取实时值；离线或超时再回落缓存树里的旧值
        boolean online = sessionAlive(sn) || "online".equals(device.get("status"));
        String value = null;
            if (online) {
                ReadResult read = readValues(sn, List.of(enablePath), TELNET_SWITCH_TIMEOUT_SECONDS);
                if ("success".equals(read.status)) {
                    value = read.values().get(enablePath);
                } else if ("fail".equals(read.status)) {
                    return finish(out, "fail", null, "读取 Telnet 状态失败：" + blankTo(read.fault, "设备回 Fault"));
                } else {
                    // 超时：缓存树里有旧值就先用旧值，否则按超时返回
                    value = valueOf(tree, enablePath);
                    if (value == null || value.isBlank()) {
                        return finish(out, "timeout", null, "设备没有在等待时间内回 Telnet 状态，稍后重试");
                    }
                }
            } else {
                value = valueOf(tree, enablePath);
            }
        Boolean enabled = value == null ? null : truthy(value);
        out.put("path", enablePath);
        if (enabled == null) {
            return finish(out, "empty", null, "设备没有回 Telnet 使能值");
        }
        out.put("enabled", enabled);
        return finish(out, enabled ? "enabled" : "disabled", null, null);
    }

    /** 开启/关闭 Telnet */
    public Map<String, Object> setTelnet(String sn, boolean enabled, Boolean wanAccess) {
        return setTelnet(sn, enabled, wanAccess, TELNET_SWITCH_TIMEOUT_SECONDS, null);
    }

    /** 带缓存树与超时的内部下发；cachedTree 由 telnetCredentials 传入避免重复取树 */
    private Map<String, Object> setTelnet(String sn, boolean enabled, Boolean wanAccess,
                                          int timeoutSeconds, Map<String, CpeParam> cachedTree) {
        Map<String, Object> device = requireDevice(sn);
        Map<String, Object> out = baseOut(sn, device);
        Map<String, CpeParam> tree = cachedTree != null ? cachedTree : mergedTree(sn);
        String enablePath = telnetEnablePath(tree);
        if (enablePath == null) {
            return finish(out, "unsupported", null,
                    "设备参数树中未发现 Telnet 开关节点，请先完成机型适配采集参数树");
        }
        List<Map<String, Object>> values = new ArrayList<>();
        values.add(nvSwitch(tree, enablePath, enabled));
        String wanPath = wanAccess == null ? null : wanAccessPath(tree);
        if (wanPath != null) {
            values.add(nvSwitch(tree, wanPath, wanAccess));
        }
        long taskId = taskService.createTask(sn, "SetParameterValues",
                Map.of("values", values), currentOperator());
        Map<String, Object> task = taskService.awaitTask(taskId, Math.max(5, timeoutSeconds));
        String status = task == null ? "timeout" : str(task.get("status"));
        out.put("taskId", taskId);
        out.put("path", enablePath);
        if ("success".equals(status)) {
            Logs.info(Logs.Module.CPE_PUSH, "Telnet 开关下发成功", "sn", sn,
                    "目标", enabled ? "开启" : "关闭", "路径", enablePath);
            return finish(out, "success", null,
                    wanPath == null && wanAccess != null ? "已下发 Telnet 开关；设备参数树中没有 WAN 侧访问节点，该项未下发" : null);
        }
        if ("fail".equals(status)) {
            return finish(out, "fail", null, "Telnet 开关下发失败：" + blankTo(str(task.get("fault_string")),
                    "设备回 Fault，确认参数是否可写"));
        }
        if ("queued".equals(status)
                && taskService.cancelQueuedTask(taskId, sn, "Telnet 开关等待超时取消排队")) {
            return finish(out, "timeout", null,
                    "设备在 " + timeoutSeconds + " 秒内未响应，已取消排队（任务 " + taskId + "），请确认设备在线后重试");
        }
        return finish(out, "timeout", null,
                "Telnet 开关已下发但等待回执超时（任务 " + taskId + "），请稍后查询确认状态");
    }

    /** 查询 Telnet 状态及默认账号密码（未开启会自动开启）；三步共享一个总超时预算 */
    public Map<String, Object> telnetCredentials(String sn) {
        Map<String, Object> device = requireDevice(sn);
        Map<String, Object> out = baseOut(sn, device);
        long deadlineMs = System.currentTimeMillis() + CREDENTIALS_BUDGET_MS;

        Map<String, CpeParam> tree = mergedTree(sn);
        String enablePath = telnetEnablePath(tree);
        if (enablePath == null) {
            return finish(out, "unsupported", null,
                    "设备参数树中未发现 Telnet 开关节点，请先完成机型适配采集参数树");
        }
        boolean online = sessionAlive(sn) || "online".equals(device.get("status"));
        String enableValue = null;
        if (online) {
            ReadResult read = readValues(sn, List.of(enablePath),
                    remainingSeconds(deadlineMs, TELNET_SWITCH_TIMEOUT_SECONDS));
            if ("success".equals(read.status)) {
                enableValue = read.values().get(enablePath);
            } else if ("fail".equals(read.status)) {
                return finish(out, "fail", null, "读取 Telnet 状态失败：" + blankTo(read.fault, "设备回 Fault"));
            } else {
                enableValue = valueOf(tree, enablePath);
                if (enableValue == null || enableValue.isBlank()) {
                    return finish(out, "timeout", null, "设备没有在等待时间内回 Telnet 状态，稍后重试");
                }
            }
        } else {
            enableValue = valueOf(tree, enablePath);
        }
        Boolean enabled = enableValue == null || enableValue.isBlank() ? null : truthy(enableValue);
        if (enabled == null) {
            return finish(out, "empty", null, "设备没有回 Telnet 使能值");
        }
        out.put("enabled", enabled);
        out.put("path", enablePath);

        if (!enabled) {
            int swTimeout = remainingSeconds(deadlineMs, TELNET_SWITCH_TIMEOUT_SECONDS);
            if (swTimeout <= 0) {
                return finish(out, "timeout", null, "Telnet 状态查询耗时过长，已达总超时上限，请重试");
            }
            Map<String, Object> sw = setTelnet(sn, true, null, swTimeout, tree);
            out.put("enablePath", enablePath);
            out.put("enableTaskId", sw.get("taskId"));
            if (!"success".equals(sw.get("status"))) {
                out.put("status", sw.get("status"));
                out.put("message", "Telnet 原为关闭，自动开启未成功：" + sw.get("message"));
                return out;
            }
            out.put("enabled", true);
        }

        List<String> credPaths = credentialPaths(tree, rootOf(device));
        if (credPaths.isEmpty()) {
            out.put("status", "success");
            out.put("statusText", "已开启");
            out.put("statusLevel", "success");
            out.put("credentialStatus", "empty");
            out.put("message", "Telnet 已开启，但设备参数树中没有 TelnetUserName / TelnetPassword / CLIUserInfo 节点");
            return out;
        }
        int readTimeout = remainingSeconds(deadlineMs, READ_TIMEOUT_SECONDS);
        if (readTimeout <= 0) {
            out.put("status", "timeout");
            out.put("statusText", "读取超时");
            out.put("statusLevel", "warning");
            out.put("credentialStatus", "timeout");
            out.put("message", "Telnet 已开启，但剩余超时预算不足，请重新点击查询凭据");
            return out;
        }
        ReadResult read = readValues(sn, credPaths, readTimeout);
        if ("fail".equals(read.status) || "timeout".equals(read.status)) {
            out.put("status", read.status);
            out.put("statusText", "fail".equals(read.status) ? "失败" : "读取超时");
            out.put("statusLevel", "fail".equals(read.status) ? "danger" : "warning");
            out.put("credentialStatus", read.status);
            out.put("message", "Telnet 已开启，读取账号密码失败："
                    + blankTo(read.fault, "设备没有在等待时间内回值"));
            return out;
        }
        Map<String, String> values = read.values();
        String username = firstMatchingValue(values, credPaths,
                Set.of("telnetusername", "username"));
        String password = firstMatchingValue(values, credPaths,
                Set.of("telnetpassword", "userpassword", "password"));
        String port = firstMatchingValue(values, credPaths, Set.of("telnetport"));
        out.put("username", username == null ? "" : username);
        out.put("password", password == null ? "" : password);
        out.put("port", port == null ? "" : port);
        boolean empty = (username == null || username.isBlank()) && (password == null || password.isBlank());
        out.put("credentialStatus", empty ? "empty" : "success");
        return finish(out, "success", null, empty ? "设备没有回 Telnet 账号密码" : null);
    }

    /** Telnet 凭据路径（含 CLIUserInfo 子树） */
    private List<String> credentialPaths(Map<String, CpeParam> tree, String root) {
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        for (String p : tree.keySet()) {
            if (p.endsWith(".")) {
                continue;
            }
            String leaf = leafOf(p).toLowerCase(Locale.ROOT);
            if (leaf.equals("telnetusername") || leaf.equals("telnetpassword") || leaf.equals("telnetport")) {
                paths.add(p);
                continue;
            }
            if (p.contains("CLIUserInfo.")
                    && (leaf.equals("username") || leaf.equals("userpassword") || leaf.equals("password"))) {
                paths.add(p);
            }
        }
        if (paths.isEmpty() && tree.isEmpty()) {
            // 树为空（离线且从未采集）时才退回根节点通用猜测路径
            paths.add(root + "TelnetUserName");
            paths.add(root + "TelnetPassword");
            paths.add(root + "TelnetPort");
        }
        return new ArrayList<>(paths);
    }

    /** Telnet 使能节点路径 */
    private static String telnetEnablePath(Map<String, CpeParam> tree) {
        Set<String> exact = Set.of("telnetenable", "x_cmcc_telnetenable", "x_ct-com_telnetenable",
                "x_cu_telnetenable", "telnetlanenable");
        for (String p : tree.keySet()) {
            if (!p.endsWith(".") && exact.contains(leafOf(p).toLowerCase(Locale.ROOT))) {
                return p;
            }
        }
        // 华为 CLITelnetAccess.Access 是叶子但以 . 结尾的特例形态
        for (String p : tree.keySet()) {
            if (!p.endsWith(".") && p.endsWith("CLITelnetAccess.Access")) {
                return p;
            }
        }
        return null;
    }

    /** WAN 侧访问节点路径（必须带 telnet/servicemanage 语境，避免误下发无关开关） */
    private static String wanAccessPath(Map<String, CpeParam> tree) {
        Set<String> want = Set.of("telnetwanenable", "wanaccess", "remoteaccess",
                "telnetwanaccess", "wanremoteaccess");
        for (String p : tree.keySet()) {
            if (p.endsWith(".")) {
                continue;
            }
            String leaf = leafOf(p).toLowerCase(Locale.ROOT);
            if (!want.contains(leaf)) {
                continue;
            }
            String low = p.toLowerCase(Locale.ROOT);
            if (leaf.startsWith("telnet") || low.contains("telnet") || low.contains("servicemanage")) {
                return p;
            }
        }
        return null;
    }

    /** 剩余超时预算（秒），上限 capSeconds，不足 1 秒视为耗尽 */
    private static int remainingSeconds(long deadlineMs, int capSeconds) {
        long leftMs = deadlineMs - System.currentTimeMillis();
        if (leftMs <= 1_000L) {
            return 0;
        }
        return (int) Math.min(capSeconds, Math.max(1, leftMs / 1000L));
    }

    /** 当前登录人，取不到时落 console */
    private static String currentOperator() {
        LoginUser u = UserContext.get();
        return u != null && u.getUsername() != null && !u.getUsername().isBlank()
                ? u.getUsername() : "console";
    }

    /** 设备存在校验，返回台账行 */
    private Map<String, Object> requireDevice(String sn) {
        Map<String, Object> device = null;
        try {
            device = store.findDevice(sn);
        } catch (Exception e) {
            // 查询异常按不存在处理
        }
        if (device == null) {
            throw new BusinessException(404, "设备不存在");
        }
        return device;
    }

    private Map<String, Object> baseOut(String sn, Map<String, Object> device) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sn", sn);
        out.put("online", sessionAlive(sn) || "online".equals(device.get("status")));
        return out;
    }

    /** 统一补状态文案与标签色（前端 statusText / statusLevel） */
    private Map<String, Object> finish(Map<String, Object> out, String status,
                                       List<Map<String, Object>> accounts, String message) {
        out.put("status", status);
        out.put("message", message);
        if (accounts != null) {
            out.put("accounts", accounts);
        }
        switch (status) {
            case "success", "enabled" -> {
                out.put("statusText", "success".equals(status) ? "成功" : "已开启");
                out.put("statusLevel", "success");
            }
            case "disabled", "empty", "unsupported" -> {
                out.put("statusText", switch (status) {
                    case "disabled" -> "未开启";
                    case "empty" -> "无结果";
                    default -> "不支持";
                });
                out.put("statusLevel", "info");
            }
            case "timeout" -> {
                out.put("statusText", "超时");
                out.put("statusLevel", "warning");
            }
            default -> {
                out.put("statusText", "offline".equals(status) ? "离线" : "失败");
                out.put("statusLevel", "danger");
            }
        }
        return out;
    }

    /** 合并参数树（落库树 + 活跃会话内存树） */
    private Map<String, CpeParam> mergedTree(String sn) {
        Map<String, CpeParam> out = new LinkedHashMap<>();
        try {
            out.putAll(store.loadParams(sn));
        } catch (Exception ignore) {
        }
        CwmpSession session = cwmpService.findSessionBySn(sn);
        if (session != null && !session.isEnded()) {
            out.putAll(session.getData().all());
        }
        return out;
    }

    private boolean sessionAlive(String sn) {
        CwmpSession session = cwmpService.findSessionBySn(sn);
        return session != null && !session.isEnded();
    }

    /** 台账登记的根节点 */
    private String rootOf(Map<String, Object> device) {
        String root = str(device.get("root_node"));
        return root == null || root.isBlank() ? props.getDefaultRootNode() : root;
    }

    private static String valueOf(Map<String, CpeParam> tree, String path) {
        CpeParam p = tree.get(path);
        return p == null ? null : p.value();
    }

    /** "1"/"true"/"enable"/"on" 视为开 */
    private static boolean truthy(String value) {
        String v = value.trim().toLowerCase();
        return v.equals("1") || v.equals("true") || v.equals("enable") || v.equals("enabled") || v.equals("on");
    }

    /** 从值表里按叶子名集合取第一个非空值 */
    private static String firstMatchingValue(Map<String, String> values, List<String> paths, Set<String> leavesLower) {
        for (String p : paths) {
            if (leavesLower.contains(leafOf(p).toLowerCase(Locale.ROOT))) {
                String v = values.get(p);
                if (v != null && !v.isBlank()) {
                    return v;
                }
            }
        }
        return null;
    }

    /** 布尔开关下发项：type 取参数树里登记的类型，缺失/any 时按 boolean */
    private static Map<String, Object> nvSwitch(Map<String, CpeParam> tree, String name, boolean enabled) {
        CpeParam p = tree.get(name);
        String type = p != null && p.type() != null && !p.type().isBlank() && !"any".equalsIgnoreCase(p.type())
                ? p.type() : "boolean";
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("value", enabled ? "1" : "0");
        m.put("type", type);
        return m;
    }

    /** 路径叶子名，如 …User.1.Username → Username */
    private static String leafOf(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        String p = path.endsWith(".") ? path.substring(0, path.length() - 1) : path;
        int i = p.lastIndexOf('.');
        return i < 0 ? p : p.substring(i + 1);
    }

    /** 路径父对象，如 …User.1.Username → …User.1. */
    private static String parentOf(String path) {
        String p = path.endsWith(".") ? path.substring(0, path.length() - 1) : path;
        int i = p.lastIndexOf('.');
        return i < 0 ? "" : p.substring(0, i + 1);
    }

    /** 从 {@code …User.2.} 里取实例号，TeleComAccount 这类无实例节点返回空串 */
    private static String instanceOf(String parent) {
        Matcher m = LOCAL_ACCOUNT_PARENT.matcher(parent);
        return m.find() && m.group(2) != null ? m.group(2).replace(".", "") : "";
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String blankTo(String s, String fallback) {
        return blank(s) ? fallback : s;
    }
}
