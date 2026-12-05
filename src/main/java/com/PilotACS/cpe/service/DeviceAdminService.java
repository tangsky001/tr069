package com.PilotACS.cpe.service;

import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.PilotACS.common.security.LoginUser;
import com.PilotACS.common.security.UserContext;
import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.IspVariant;
import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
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

/** 设备本地管理与敏感信息读取：超管账号查询、Telnet 状态/开关/凭据（支持 SQLite 机型参数树打底与单会话编排）。 */
@Service
@RequiredArgsConstructor
public class DeviceAdminService {

    /** 本地账号父路径形态（含华为 CLIUserInfo/WebUserInfo、三网 TeleComAccount/UserAccount 及联通 X_CU_Function.Web） */
    private static final Pattern LOCAL_ACCOUNT_PARENT =
            Pattern.compile("(?:[._](User|UserAccount|WebUserInfo|CLIUserInfo|TeleComAccount)\\.(\\d+\\.)?$|\\.(X_CU(?:-COM)?_Function\\.Web)\\.$)");

    private static final int MAX_USER_INSTANCE = 4;

    private static final Set<String> ADMIN_USERNAME_LEAVES = Set.of("adminname", "adminusername", "superusername", "supername");
    private static final Set<String> ADMIN_PASSWORD_LEAVES = Set.of("adminpassword", "superpassword");
    private static final Set<String> USERNAME_LEAVES = Set.of("username", "adminname", "adminusername", "superusername", "supername");
    private static final Set<String> PASSWORD_LEAVES = Set.of("password", "userpassword", "adminpassword", "superpassword");

    private static final int READ_TIMEOUT_SECONDS = 24;
    private static final int TELNET_SWITCH_TIMEOUT_SECONDS = 18;
    private static final long CREDENTIALS_BUDGET_MS = 28_000L;
    private static final SecureRandom TELNET_CRED_RANDOM = new SecureRandom();
    private static final String PWD_UPPER = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final String PWD_LOWER = "abcdefghijkmnopqrstuvwxyz";
    private static final String PWD_DIGIT = "23456789";
    private static final String PWD_ALL = PWD_UPPER + PWD_LOWER + PWD_DIGIT;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final CpeStore store;
    private final TaskService taskService;
    private final CwmpService cwmpService;
    private final CpeProperties props;
    private final ModelProfileService modelProfileService;
    private final TaskWaitRegistry waitRegistry;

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

        waitRegistry.beginOrchestration(sn);
        try {
            Map<String, CpeParam> tree = mergedTree(sn);
            List<String> candidates = adminCandidates(root, isp, tree);
            ReadResult read = readValues(sn, candidates, READ_TIMEOUT_SECONDS);
            if ("fail".equals(read.status)) {
                return finish(out, "fail", List.of(),
                        "读取账号参数失败：" + blankTo(read.fault, "设备回 Fault，重试无效请查后端日志"));
            }
            if ("timeout".equals(read.status)) {
                List<Map<String, Object>> cachedAccounts = assemble(ownCachedValues(sn, candidates));
                if (!cachedAccounts.isEmpty()) {
                    Logs.info(Logs.Module.CPE_PUSH, "查询设备本地账号实时超时，回退本机实测缓存", "sn", sn,
                            "账号数", cachedAccounts.size());
                    return finish(out, "success", cachedAccounts,
                            "设备处于反向唤醒冷却期未即时响应，已返回本机最近实测缓存的账号信息（如需实时刷新请约 60 秒后重试）");
                }
                return finish(out, "timeout", List.of(),
                        "设备 " + READ_TIMEOUT_SECONDS + " 秒内未响应账号查询（部分光猫如中移 H3-2s 存在约 60 秒反向唤醒冷却间隔），已取消排队，请约 1 分钟后重试");
            }
            List<Map<String, Object>> accounts = assemble(read.values);
            if (accounts.isEmpty()) {
                return finish(out, "empty", List.of(),
                        "设备没有可用的本地账号节点，定制节点与通用 User 实例都读不到");
            }
            boolean allPwdBlank = accounts.stream()
                    .allMatch(a -> blank(str(a.get("password"))) || isMaskedPlaceholder(str(a.get("password"))));
            String note = allPwdBlank
                    ? "已读到账号，但该设备固件按 TR-069 安全规范禁止回读密码明文（GPV 返回空串或星号占位）；如需改密可通过「配置模板→其他→超管密码」下发"
                    : null;
            Logs.info(Logs.Module.CPE_PUSH, "查询设备本地账号完成", "sn", sn, "账号数", accounts.size());
            return finish(out, "success", accounts, note);
        } finally {
            waitRegistry.endOrchestration(sn);
        }
    }

    private record ReadResult(String status, String fault, Map<String, String> values) {
        static ReadResult of(String status, Map<String, String> values) {
            return new ReadResult(status, null, values);
        }

        static ReadResult of(String status, String fault, Map<String, String> values) {
            return new ReadResult(status, fault, values);
        }
    }

    /** 建 GPV 任务读指定参数并直接从任务结果及合并树提取取值 */
    @SuppressWarnings("unchecked")
    private ReadResult readValues(String sn, List<String> names, int timeoutSeconds) {
        if (names.isEmpty()) {
            return ReadResult.of("fail", "没有可读取的参数路径", Map.of());
        }
        long taskId;
        try {
            taskId = taskService.createTask(sn, "GetParameterValues", Map.of("names", names), currentOperator());
        } catch (Exception e) {
            return ReadResult.of("fail", e.getMessage(), Map.of());
        }
        Map<String, Object> task = taskService.awaitTask(taskId, timeoutSeconds);
        String status = task == null ? "timeout" : str(task.get("status"));
        if ("fail".equals(status)) {
            return ReadResult.of("fail", str(task.get("fault_string")), Map.of());
        }
        if (!"success".equals(status)) {
            if ("queued".equals(status)) {
                taskService.cancelQueuedTask(taskId, sn, "管理参数读取超时取消排队");
            }
            return ReadResult.of("timeout", Map.of());
        }
        // 优先从内存 GPV 实时结果缓存及合并树读取采集值；若实时 GPV 对某密码叶明确返回空串（写只读规范），严禁拿历史缓存密文伪装实时明文
        Map<String, String> values = new LinkedHashMap<>();
        Set<String> liveEmptyKeys = new LinkedHashSet<>();
        Map<String, String> memVals = waitRegistry.takeGpvResult(taskId);
        if (memVals != null) {
            memVals.forEach((k, v) -> {
                if (k == null) {
                    return;
                }
                if (v == null || v.isBlank() || isMaskedPlaceholder(v)) {
                    liveEmptyKeys.add(k);
                } else {
                    values.put(k, v);
                }
            });
        }
        Map<String, CpeParam> tree = mergedTree(sn);
        for (String n : names) {
            if (n.endsWith(".")) {
                for (Map.Entry<String, CpeParam> e : tree.entrySet()) {
                    if (e.getKey().startsWith(n) && !liveEmptyKeys.contains(e.getKey())
                            && e.getValue() != null
                            && e.getValue().value() != null && !e.getValue().value().isBlank()) {
                        values.putIfAbsent(e.getKey(), e.getValue().value());
                    }
                }
            } else if (!liveEmptyKeys.contains(n)) {
                CpeParam p = tree.get(n);
                if (p != null && p.value() != null && !p.value().isBlank()) {
                    values.putIfAbsent(n, p.value());
                }
            }
        }
        Object rc = task.get("result_content");
        if (rc instanceof String json && !json.isBlank()) {
            try {
                Map<String, Object> parsed = JSON.readValue(json, Map.class);
                Object gv = parsed.get("values");
                if (gv instanceof Map<?, ?> mv) {
                    mv.forEach((k, v) -> {
                        if (k != null && v != null && !liveEmptyKeys.contains(String.valueOf(k))) {
                            String sv = String.valueOf(v);
                            if (!sv.isBlank() && !isMaskedPlaceholder(sv)) {
                                values.putIfAbsent(String.valueOf(k), sv);
                            }
                        }
                    });
                }
            } catch (Exception ignore) {
            }
        }
        return ReadResult.of("success", values);
    }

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
            paths.add(p);
            for (String cand : new String[]{
                    "Username", "UserName", "Password", "UserPassword", "Userpassword",
                    "AdminName", "AdminUserName", "AdminPassword", "SuperUserName", "SuperPassword"}) {
                if (tree.containsKey(parent + cand)) {
                    paths.add(parent + cand);
                }
            }
        }
        for (String node : ispAdminNodes(isp)) {
            String fullNode = root + node;
            boolean isCuWeb = node.endsWith("Function.Web.");
            String[] leaves = isCuWeb
                    ? new String[]{"AdminName", "AdminPassword", "UserName", "UserPassword"}
                    : new String[]{"Username", "UserName", "Password"};
            if (tree.isEmpty()) {
                if (isCuWeb) {
                    paths.add(fullNode + "AdminName");
                    paths.add(fullNode + "AdminPassword");
                    paths.add(fullNode + "UserName");
                    paths.add(fullNode + "UserPassword");
                } else {
                    paths.add(fullNode + "Username");
                    paths.add(fullNode + "Password");
                }
            } else {
                boolean matchedAnyLeaf = false;
                for (String lf : leaves) {
                    if (tree.containsKey(fullNode + lf)) {
                        paths.add(fullNode + lf);
                        matchedAnyLeaf = true;
                    }
                }
                if (!matchedAnyLeaf && tree.containsKey(fullNode)) {
                    if (isCuWeb) {
                        paths.add(fullNode + "AdminName");
                        paths.add(fullNode + "AdminPassword");
                    } else {
                        paths.add(fullNode + "Password");
                    }
                }
            }
        }
        if (paths.isEmpty()) {
            paths.addAll(genericPaths(root));
        }
        return new ArrayList<>(paths);
    }

    private List<String> ispAdminNodes(String isp) {
        String code = str(IspVariant.of(isp));
        return switch (code == null ? "" : code) {
            case "CM" -> List.of("DeviceInfo.X_CMCC_TeleComAccount.");
            case "CT" -> List.of("DeviceInfo.X_CT-COM_TeleComAccount.", "DeviceInfo.X_CTC_TeleComAccount.");
            case "CU" -> List.of("X_CU_Function.Web.", "X_CU-COM_Function.Web.",
                    "DeviceInfo.X_CU_TeleComAccount.", "DeviceInfo.X_CU-COM_TeleComAccount.");
            default -> List.of();
        };
    }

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

    static List<Map<String, Object>> assemble(Map<String, String> values) {
        // 先统计各父容器内是否同时存在双账号配对（联通 Function.Web 或同容器含两套用户名/密码），避免拆分 User.1.AdminName + User.1.Password 单账号
        Map<String, Integer> parentMask = new LinkedHashMap<>();
        final int BIT_ADMIN_USER = 1;
        final int BIT_ADMIN_PASS = 2;
        final int BIT_REG_USER = 4;
        final int BIT_REG_PASS = 8;
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String value = entry.getValue();
            if (value == null || value.isBlank()) {
                continue;
            }
            String parent = parentOf(entry.getKey());
            if (!LOCAL_ACCOUNT_PARENT.matcher(parent).find()) {
                continue;
            }
            String leaf = leafOf(entry.getKey()).toLowerCase(Locale.ROOT);
            int bit = 0;
            if (ADMIN_USERNAME_LEAVES.contains(leaf)) {
                bit = BIT_ADMIN_USER;
            } else if (ADMIN_PASSWORD_LEAVES.contains(leaf)) {
                bit = BIT_ADMIN_PASS;
            } else if (USERNAME_LEAVES.contains(leaf)) {
                bit = BIT_REG_USER;
            } else if (PASSWORD_LEAVES.contains(leaf)) {
                bit = BIT_REG_PASS;
            }
            if (bit != 0) {
                parentMask.merge(parent, bit, (a, b) -> a | b);
            }
        }

        Map<String, Map<String, String>> grouped = new TreeMap<>();
        Map<String, String> groupPath = new LinkedHashMap<>();
        Map<String, String> groupRole = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : values.entrySet()) {
            String path = entry.getKey();
            String parent = parentOf(path);
            if (!LOCAL_ACCOUNT_PARENT.matcher(parent).find()) {
                continue;
            }
            String leaf = leafOf(path).toLowerCase(Locale.ROOT);
            String field;
            boolean adminLeaf = false;
            if (ADMIN_USERNAME_LEAVES.contains(leaf)) {
                field = "username";
                adminLeaf = true;
            } else if (ADMIN_PASSWORD_LEAVES.contains(leaf)) {
                field = "password";
                adminLeaf = true;
            } else if (USERNAME_LEAVES.contains(leaf)) {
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
            int mask = parentMask.getOrDefault(parent, 0);
            boolean splitDual = parent.endsWith("Function.Web.")
                    || ((mask & BIT_ADMIN_USER) != 0 && (mask & BIT_REG_USER) != 0)
                    || ((mask & BIT_ADMIN_PASS) != 0 && (mask & BIT_REG_PASS) != 0);
            String key = (splitDual && adminLeaf) ? (parent + "#admin") : parent;
            groupPath.putIfAbsent(key, parent);
            if (adminLeaf) {
                groupRole.put(key, "admin");
            }
            grouped.computeIfAbsent(key, k -> new LinkedHashMap<>())
                    .putIfAbsent(field, value);
        }

        // 仅当同一 TeleComAccount 父容器下的 UserAccount 子账号已返回相同超管主体及密码（如 ITIBIA SDG880-G/SDG440）时去重，
        // 严禁被不同子树或普通 useradmin 同密码误杀；否则按三网规范补齐默认超管账号名（telecomadmin / CMCCAdmin / CUAdmin）
        List<Map<String, Object>> accounts = new ArrayList<>(grouped.size());
        for (Map.Entry<String, Map<String, String>> entry : grouped.entrySet()) {
            String key = entry.getKey();
            String parent = groupPath.getOrDefault(key, key);
            Map<String, String> fields = entry.getValue();
            String username = fields.getOrDefault("username", "");
            String password = fields.getOrDefault("password", "");
            if (blank(username) && !blank(password) && parent.endsWith("TeleComAccount.")) {
                String defaultSuper = defaultTeleComAccountUsername(parent);
                if (hasMatchingSuperChildAccount(grouped, groupPath, parent, defaultSuper, password)) {
                    continue;
                }
                username = defaultSuper;
            }
            String inst = instanceOf(parent);
            if (blank(inst)) {
                if ("admin".equals(groupRole.get(key))) {
                    inst = "admin";
                } else if (grouped.containsKey(parent + "#admin")) {
                    inst = "user";
                }
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", parent);
            item.put("instance", inst);
            item.put("username", username);
            item.put("password", password);
            accounts.add(item);
        }
        accounts.sort((a, b) -> Integer.compare(accountSortRank(a), accountSortRank(b)));
        return accounts;
    }

    private static boolean isMaskedPlaceholder(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String t = value.trim();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c != '*' && c != '•' && c != '●') {
                return false;
            }
        }
        return true;
    }

    private static boolean hasMatchingSuperChildAccount(Map<String, Map<String, String>> grouped,
                                                        Map<String, String> groupPath,
                                                        String teleComParent,
                                                        String defaultSuper,
                                                        String password) {
        String childPrefix = teleComParent + "UserAccount.";
        boolean parentMasked = isMaskedPlaceholder(password);
        for (Map.Entry<String, Map<String, String>> e : grouped.entrySet()) {
            String p = groupPath.getOrDefault(e.getKey(), e.getKey());
            if (!p.startsWith(childPrefix)) {
                continue;
            }
            Map<String, String> f = e.getValue();
            String childUser = f.get("username");
            String childPwd = f.get("password");
            if (blank(childUser) || blank(childPwd)) {
                continue;
            }
            boolean pwdMatches = password.equals(childPwd)
                    || (parentMasked && !isMaskedPlaceholder(childPwd));
            if (!pwdMatches) {
                continue;
            }
            String u = childUser.trim().toLowerCase(Locale.ROOT);
            if ("useradmin".equals(u)) {
                continue;
            }
            if ((!blank(defaultSuper) && childUser.trim().equalsIgnoreCase(defaultSuper))
                    || u.contains("telecomadmin") || u.contains("cmccadmin") || u.contains("cuadmin")) {
                return true;
            }
        }
        return false;
    }

    private static String defaultTeleComAccountUsername(String parent) {
        if (parent == null) {
            return "";
        }
        String low = parent.toLowerCase(Locale.ROOT);
        if (low.contains("x_ct-com_telecomaccount") || low.contains("x_ctc_telecomaccount")) {
            return "telecomadmin";
        }
        if (low.contains("x_cmcc_telecomaccount")) {
            return "CMCCAdmin";
        }
        if (low.contains("x_cu_telecomaccount") || low.contains("x_cu-com_telecomaccount")) {
            return "CUAdmin";
        }
        return "";
    }

    private static int accountSortRank(Map<String, Object> item) {
        String user = str(item.get("username"));
        String pass = str(item.get("password"));
        String path = str(item.get("path"));
        String inst = str(item.get("instance"));
        String u = user == null ? "" : user.trim().toLowerCase(Locale.ROOT);
        String p = path == null ? "" : path.toLowerCase(Locale.ROOT);
        boolean hasPwd = !blank(pass) && !isMaskedPlaceholder(pass);
        boolean isSuper = "admin".equalsIgnoreCase(inst)
                || u.equals("telecomadmin") || u.equals("cmccadmin") || u.equals("cuadmin")
                || u.contains("telecomadmin") || u.contains("cuadmin") || u.contains("cmccadmin")
                || (p.endsWith("telecomaccount.") && !u.equals("useradmin"));
        if (isSuper && hasPwd) {
            return 0;
        }
        if (isSuper) {
            return 1;
        }
        if (hasPwd) {
            return 2;
        }
        return 3;
    }

    /** 查询设备 Telnet 使能状态 */
    public Map<String, Object> telnetStatus(String sn) {
        Map<String, Object> device = requireDevice(sn);
        Map<String, Object> out = baseOut(sn, device);
        waitRegistry.beginOrchestration(sn);
        try {
            Map<String, CpeParam> tree = mergedTree(sn);
            String enablePath = resolveTelnetEnablePath(tree, rootOf(device), str(device.get("isp")));
            if (enablePath == null) {
                return finish(out, "unsupported", null,
                        "设备参数树中未发现 Telnet 开关节点（TelnetEnable / TELNETLanEnable 等），请先完成机型适配");
            }
            boolean online = sessionAlive(sn) || "online".equals(device.get("status"));
            String value = null;
            if (online) {
                ReadResult read = readValues(sn, List.of(enablePath), TELNET_SWITCH_TIMEOUT_SECONDS);
                if ("success".equals(read.status)) {
                    value = read.values().get(enablePath);
                } else if ("fail".equals(read.status)) {
                    return finish(out, "fail", null, "读取 Telnet 状态失败：" + blankTo(read.fault, "设备回 Fault"));
                } else if ("timeout".equals(read.status)) {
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
        } finally {
            waitRegistry.endOrchestration(sn);
        }
    }

    /** 开启/关闭 Telnet */
    public Map<String, Object> setTelnet(String sn, boolean enabled, Boolean wanAccess) {
        return setTelnet(sn, enabled, wanAccess, TELNET_SWITCH_TIMEOUT_SECONDS, null);
    }

    private Map<String, Object> setTelnet(String sn, boolean enabled, Boolean wanAccess,
                                          int timeoutSeconds, Map<String, CpeParam> cachedTree) {
        Map<String, Object> device = requireDevice(sn);
        Map<String, Object> out = baseOut(sn, device);
        waitRegistry.beginOrchestration(sn);
        try {
            Map<String, CpeParam> tree = cachedTree != null ? cachedTree : mergedTree(sn);
            String enablePath = resolveTelnetEnablePath(tree, rootOf(device), str(device.get("isp")));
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
                        wanPath == null && wanAccess != null
                                ? "已下发 Telnet 开关；设备参数树中没有 WAN 侧访问节点，该项未下发" : null);
            }
            if ("fail".equals(status)) {
                return finish(out, "fail", null, "Telnet 开关下发失败：" + blankTo(str(task.get("fault_string")),
                        "设备回 Fault，确认参数是否可写"));
            }
            if ("queued".equals(status)) {
                boolean cancelled = taskService.cancelQueuedTask(taskId, sn, "Telnet 开关等待超时取消排队");
                if (cancelled) {
                    return finish(out, "timeout", null,
                            "设备在 " + timeoutSeconds + " 秒内未响应，已取消排队（任务 " + taskId + "），请确认设备在线后重试");
                }
            }
            return finish(out, "timeout", null,
                    "Telnet 开关已下发但等待回执超时（任务 " + taskId + "），请稍后查询确认状态");
        } finally {
            waitRegistry.endOrchestration(sn);
        }
    }

    /** 查询 Telnet 状态及默认账号密码（单次合并 GPV 读状态+凭据；未开启时同会话自动开启；冷却期超时回退本机实测缓存） */
    public Map<String, Object> telnetCredentials(String sn) {
        Map<String, Object> device = requireDevice(sn);
        Map<String, Object> out = baseOut(sn, device);
        long deadlineMs = System.currentTimeMillis() + CREDENTIALS_BUDGET_MS;

        waitRegistry.beginOrchestration(sn);
        try {
            Map<String, CpeParam> tree = mergedTree(sn);
            String enablePath = resolveTelnetEnablePath(tree, rootOf(device), str(device.get("isp")));
            if (enablePath == null) {
                return finish(out, "unsupported", null,
                        "设备参数树中未发现 Telnet 开关节点，请先完成机型适配采集参数树");
            }
            List<String> credPaths = credentialPaths(tree, rootOf(device), str(device.get("isp")));
            String wanPath = wanAccessPath(tree);
            boolean online = sessionAlive(sn) || "online".equals(device.get("status"));

            // 1) 单次合并 GPV 同时读取 TelnetEnable、TelnetWANEnable（如存在）与账号/密码/端口，消除分次 GPV 与二次 CR 冷却冲突
            String enableValue = null;
            String wanEnableValue = null;
            Map<String, String> liveValues = null;
            boolean readCombinedCreds = false;
            boolean timedOut = false;

            if (online) {
                LinkedHashSet<String> firstBatch = new LinkedHashSet<>();
                firstBatch.add(enablePath);
                if (wanPath != null) {
                    firstBatch.add(wanPath);
                }
                firstBatch.addAll(credPaths);
                int stepTimeout = remainingSeconds(deadlineMs, READ_TIMEOUT_SECONDS);
                ReadResult read = readValues(sn, new ArrayList<>(firstBatch), stepTimeout);
                if ("fail".equals(read.status) && firstBatch.size() > 1) {
                    // 少数机型合并含兜底凭据路径被拒时，降级仅读 enablePath
                    int fbTimeout = remainingSeconds(deadlineMs, TELNET_SWITCH_TIMEOUT_SECONDS);
                    if (fbTimeout > 0) {
                        read = readValues(sn, List.of(enablePath), fbTimeout);
                    }
                } else if ("success".equals(read.status)) {
                    readCombinedCreds = !credPaths.isEmpty();
                }

                if ("success".equals(read.status)) {
                    liveValues = read.values();
                    enableValue = liveValues.get(enablePath);
                    if (wanPath != null) {
                        wanEnableValue = liveValues.get(wanPath);
                    }
                } else if ("fail".equals(read.status)) {
                    return finish(out, "fail", null, "读取 Telnet 状态失败：" + blankTo(read.fault, "设备回 Fault"));
                } else if ("timeout".equals(read.status)) {
                    timedOut = true;
                    enableValue = valueOf(tree, enablePath);
                    if (wanPath != null) {
                        wanEnableValue = valueOf(tree, wanPath);
                    }
                    if (enableValue == null || enableValue.isBlank()) {
                        return finish(out, "timeout", null,
                                "设备 " + READ_TIMEOUT_SECONDS + " 秒内未响应（部分光猫如中移 H3-2s 存在约 60 秒反向唤醒冷却间隔），请等待约 1 分钟后再点「重新查询」");
                    }
                }
            } else {
                enableValue = valueOf(tree, enablePath);
                if (wanPath != null) {
                    wanEnableValue = valueOf(tree, wanPath);
                }
            }

            Boolean enabled = enableValue == null || enableValue.isBlank() ? null : truthy(enableValue);
            Boolean wanEnabled = wanEnableValue == null || wanEnableValue.isBlank() ? null : truthy(wanEnableValue);
            if (enabled == null) {
                return finish(out, "empty", null, "设备没有回 Telnet 使能值");
            }
            out.put("enabled", enabled);
            out.put("path", enablePath);
            if (wanPath != null) {
                out.put("wanPath", wanPath);
                out.put("wanEnabled", wanEnabled);
            }

            // 若首次 GPV 已超时（设备在 CR 冷却期），绝不再发第二条注定超时的 RPC；Telnet 已开启时直接回退本机实测缓存凭据
            if (timedOut) {
                if (!enabled) {
                    return finish(out, "timeout", null,
                            "Telnet 当前为关闭状态，但设备处于反向唤醒冷却期未响应，无法自动开启，请等待约 60 秒后重试");
                }
                if (credPaths.isEmpty()) {
                    out.put("status", "success");
                    out.put("statusText", "已开启");
                    out.put("statusLevel", "success");
                    out.put("credentialStatus", "empty");
                    out.put("message", "Telnet 已开启，但设备参数树中没有 TelnetUserName / TelnetPassword / CLIUserInfo 节点");
                    return out;
                }
                Map<String, String> cachedVals = ownCachedValues(sn, credPaths);
                String cUser = firstMatchingValue(cachedVals, credPaths, Set.of("telnetusername", "username"));
                String cPass = firstMatchingValue(cachedVals, credPaths, Set.of("telnetpassword", "userpassword", "password"));
                String cPort = firstMatchingValue(cachedVals, credPaths, Set.of("telnetport", "port"));
                if ((cUser != null && !cUser.isBlank()) || (cPass != null && !cPass.isBlank())) {
                    out.put("username", cUser == null ? "" : cUser);
                    out.put("password", cPass == null ? "" : cPass);
                    out.put("port", cPort == null ? "" : cPort);
                    out.put("credentialStatus", "cached");
                    Logs.info(Logs.Module.CPE_PUSH, "Telnet 实时读取超时，回退本机实测缓存凭据", "sn", sn);
                    return finish(out, "success", null,
                            "设备当前处于反向唤醒冷却期未即时响应，已返回本机最近实测缓存的 Telnet 凭据（如需强制实时刷新，请等待约 60 秒后再点「重新查询」）");
                }
                out.put("status", "timeout");
                out.put("statusText", "读取超时");
                out.put("statusLevel", "warning");
                out.put("credentialStatus", "timeout");
                out.put("message", "Telnet 已开启，设备在 " + READ_TIMEOUT_SECONDS
                        + " 秒内未响应（部分光猫如中移 H3-2s 存在约 60 秒反向唤醒冷却间隔），请等待约 1 分钟后再点「重新查询」");
                return out;
            }

            // 2) 若原本关闭：在当前同一 CWMP 会话内自动开启，并强制重读最新凭据（防止开启后动态生成/重置密码）
            boolean autoEnabled = false;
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
                autoEnabled = true;
                readCombinedCreds = false;
            }

            // 3) 若参数树尚无凭据叶节点，检查是否存在可写的 CLIUserInfo 表（如华为光猫未建 CLI 账号实例），同会话 AddObject 新建实例
            boolean freshlyAddedCliInstance = false;
            String altPassPath = null;
            if (credPaths.isEmpty()) {
                String cliTable = findWritableCliUserTable(tree);
                if (cliTable != null) {
                    int addTimeout = remainingSeconds(deadlineMs, TELNET_SWITCH_TIMEOUT_SECONDS);
                    if (addTimeout > 0) {
                        Long inst = addObjectInstance(sn, cliTable, addTimeout);
                        if (inst != null && inst > 0) {
                            String instPrefix = cliTable + inst + ".";
                            credPaths = new ArrayList<>(List.of(instPrefix + "Username", instPrefix + "Userpassword"));
                            altPassPath = instPrefix + "Password";
                            freshlyAddedCliInstance = true;
                        }
                    }
                }
            }
            if (credPaths.isEmpty()) {
                out.put("status", "success");
                out.put("statusText", "已开启");
                out.put("statusLevel", "success");
                out.put("credentialStatus", "empty");
                out.put("message", "Telnet 已开启，但设备参数树中没有 TelnetUserName / TelnetPassword / CLIUserInfo 节点");
                return out;
            }

            Map<String, String> values;
            if (freshlyAddedCliInstance) {
                values = Map.of();
            } else if (readCombinedCreds && liveValues != null) {
                values = liveValues;
            } else {
                int readTimeout = remainingSeconds(deadlineMs, READ_TIMEOUT_SECONDS);
                if (readTimeout <= 0) {
                    out.put("status", "timeout");
                    out.put("statusText", "读取超时");
                    out.put("statusLevel", "warning");
                    out.put("credentialStatus", "timeout");
                    out.put("message", "Telnet 已开启，但剩余超时预算不足，请等待约 60 秒后重新点击查询凭据");
                    return out;
                }
                ReadResult read = readValues(sn, credPaths, readTimeout);
                if ("fail".equals(read.status) || "timeout".equals(read.status)) {
                    if ("timeout".equals(read.status)) {
                        Map<String, String> cachedVals = ownCachedValues(sn, credPaths);
                        String cUser = firstMatchingValue(cachedVals, credPaths, Set.of("telnetusername", "username"));
                        String cPass = firstMatchingValue(cachedVals, credPaths, Set.of("telnetpassword", "userpassword", "password"));
                        String cPort = firstMatchingValue(cachedVals, credPaths, Set.of("telnetport", "port"));
                        if ((cUser != null && !cUser.isBlank()) || (cPass != null && !cPass.isBlank())) {
                            out.put("username", cUser == null ? "" : cUser);
                            out.put("password", cPass == null ? "" : cPass);
                            out.put("port", cPort == null ? "" : cPort);
                            out.put("credentialStatus", "cached");
                            return finish(out, "success", null,
                                    "Telnet 已开启；设备未在等待时间内回传最新凭据，已返回本机最近实测缓存值");
                        }
                    }
                    out.put("status", read.status);
                    out.put("statusText", "fail".equals(read.status) ? "失败" : "读取超时");
                    out.put("statusLevel", "fail".equals(read.status) ? "danger" : "warning");
                    out.put("credentialStatus", read.status);
                    out.put("message", "Telnet 已开启，读取账号密码失败："
                            + blankTo(read.fault, "设备没有在等待时间内回值（请等待约 60 秒后重试）"));
                    return out;
                }
                values = read.values();
            }

            String username = firstMatchingValue(values, credPaths, Set.of("telnetusername", "username"));
            String password = firstMatchingValue(values, credPaths, Set.of("telnetpassword", "userpassword", "password"));
            if (isMaskedPlaceholder(password)) {
                password = null;
            }
            String port = firstMatchingValue(values, credPaths, Set.of("telnetport", "port"));

            // 4) 若 Telnet 原本已开启且设备返回了用户名但按 TR-069 规范隐藏回读密码，优先复用本机已保存的实测/自建明文，避免重复查询反复改密
            boolean usedPreservedPassword = false;
            if (!autoEnabled && !freshlyAddedCliInstance && !blank(username) && blank(password)) {
                Map<String, String> cachedVals = ownCachedValues(sn, credPaths);
                String cUser = firstMatchingValue(cachedVals, credPaths, Set.of("telnetusername", "username"));
                String cPass = firstMatchingValue(cachedVals, credPaths, Set.of("telnetpassword", "userpassword", "password"));
                if (!blank(cPass) && !isMaskedPlaceholder(cPass)
                        && (blank(cUser) || cUser.equals(username))) {
                    password = cPass;
                    usedPreservedPassword = true;
                }
            }

            // 5) 若设备未返回 Telnet 账号或密码（如瑞斯康达等移动光猫初始为空），在同一 CWMP 会话内自动创建并下发账密
            String createNote = null;
            boolean autoCreated = false;
            if (blank(username) || blank(password)) {
                String userPath = firstMatchingPath(credPaths, Set.of("telnetusername", "username"));
                String passPath = firstMatchingPath(credPaths, Set.of("telnetpassword", "userpassword", "password"));
                boolean userWritable = userPath != null && (freshlyAddedCliInstance || isWritableParam(tree, userPath));
                boolean passWritable = passPath != null && (freshlyAddedCliInstance || isWritableParam(tree, passPath));
                boolean needUser = blank(username) && userWritable;
                boolean needPass = blank(password) && passWritable;
                if (needUser || needPass) {
                    CreateCredResult created = autoCreateTelnetCredentials(
                            sn, tree, userPath, passPath, altPassPath,
                            username, password, needUser, needPass, deadlineMs);
                    if ("success".equals(created.status())) {
                        username = created.username();
                        password = created.password();
                        autoCreated = true;
                        out.put("autoCreatedCredentials", true);
                        createNote = autoEnabled
                                ? "Telnet 原未开启，已自动开启并创建 Telnet 账号密码"
                                : "Telnet 已开启，设备未返回账密，已自动创建并下发 Telnet 账号密码";
                        Logs.info(Logs.Module.CPE_PUSH, "Telnet 未返回账密，已同会话自动创建",
                                "sn", sn, "账号", username);
                    } else if ("timeout".equals(created.status())) {
                        createNote = "Telnet 已开启，设备未回账密，自动创建账密超时，请点「重新查询」重试";
                    } else if ("fail".equals(created.status())) {
                        createNote = "Telnet 已开启，设备未回账密且自动创建失败："
                                + blankTo(created.fault(), "设备拒绝写入 Telnet 账密节点");
                    }
                }
            }

            out.put("username", username == null ? "" : username);
            out.put("password", password == null ? "" : password);
            out.put("port", port == null ? "" : port);
            boolean empty = blank(username) && blank(password);
            if (autoCreated) {
                out.put("credentialStatus", "created");
                return finish(out, "success", null, createNote);
            }
            if (usedPreservedPassword) {
                out.put("credentialStatus", "success");
                return finish(out, "success", null,
                        "Telnet 已开启（设备按安全规范隐藏密码回读，已展示本系统最近创建/采集的密码）");
            }
            out.put("credentialStatus", empty ? "empty" : "success");
            String note = createNote;
            if (note == null && empty) {
                note = "设备没有回 Telnet 账号密码（节点不可写或固件不支持下发）";
            } else if (note == null && autoEnabled) {
                note = "Telnet 原未开启，已自动开启并读取账号密码";
            } else if (note == null && Boolean.FALSE.equals(wanEnabled)) {
                note = "LAN 侧 Telnet 已开启，WAN 侧访问（" + leafOf(wanPath) + "）当前关闭；仅局域网可连，如需管理 IP 远程连接请显式开启 WAN 侧访问";
            }
            return finish(out, "success", null, note);
        } finally {
            waitRegistry.endOrchestration(sn);
        }
    }

    private record CreateCredResult(String status, String username, String password, String fault) {
    }

    /** 在当前 CWMP 会话内为缺少账密的设备自动创建 Telnet 账号密码（含 9007 密码复杂度/保留用户名自适应回退） */
    private CreateCredResult autoCreateTelnetCredentials(String sn, Map<String, CpeParam> tree,
                                                         String userPath, String passPath, String altPassPath,
                                                         String currentUser, String currentPass,
                                                         boolean needUser, boolean needPass,
                                                         long deadlineMs) {
        String strongPwd = generateTelnetPassword(true);
        String alnumPwd = generateTelnetPassword(false);

        List<String[]> attempts = new ArrayList<>();
        if (needUser && needPass) {
            attempts.add(new String[]{"admin", strongPwd, passPath});
            attempts.add(new String[]{"admin", alnumPwd, passPath});
            attempts.add(new String[]{"telnetadmin", alnumPwd, passPath});
            attempts.add(new String[]{"root", alnumPwd, passPath});
            if (altPassPath != null && !altPassPath.equals(passPath)) {
                attempts.add(new String[]{"admin", alnumPwd, altPassPath});
            }
        } else if (needPass) {
            attempts.add(new String[]{currentUser, strongPwd, passPath});
            attempts.add(new String[]{currentUser, alnumPwd, passPath});
            if (altPassPath != null && !altPassPath.equals(passPath)) {
                attempts.add(new String[]{currentUser, alnumPwd, altPassPath});
            }
        } else if (needUser) {
            attempts.add(new String[]{"admin", currentPass, passPath});
            attempts.add(new String[]{"telnetadmin", currentPass, passPath});
            attempts.add(new String[]{"root", currentPass, passPath});
        }

        String lastFault = null;
        for (String[] cand : attempts) {
            int timeout = remainingSeconds(deadlineMs, TELNET_SWITCH_TIMEOUT_SECONDS);
            if (timeout <= 0) {
                return new CreateCredResult("timeout", currentUser, currentPass, "超时预算不足");
            }
            String candUser = cand[0];
            String candPass = cand[1];
            String targetPassPath = cand[2];
            List<Map<String, Object>> values = new ArrayList<>();
            if (needUser && userPath != null) {
                values.add(nvString(tree, userPath, candUser));
            }
            if (needPass && targetPassPath != null) {
                values.add(nvString(tree, targetPassPath, candPass));
            }
            if (values.isEmpty()) {
                return new CreateCredResult("fail", currentUser, currentPass, "无有效可写账密节点");
            }
            long taskId;
            try {
                taskId = taskService.createTask(sn, "SetParameterValues", Map.of("values", values), currentOperator());
            } catch (Exception e) {
                return new CreateCredResult("fail", currentUser, currentPass, e.getMessage());
            }
            Map<String, Object> task = taskService.awaitTask(taskId, Math.max(5, timeout));
            String status = task == null ? "timeout" : str(task.get("status"));
            if ("success".equals(status)) {
                return new CreateCredResult("success",
                        needUser ? candUser : currentUser,
                        needPass ? candPass : currentPass,
                        null);
            }
            if ("fail".equals(status)) {
                lastFault = str(task.get("fault_string"));
                continue;
            }
            if ("queued".equals(status)) {
                taskService.cancelQueuedTask(taskId, sn, "自动创建 Telnet 账密超时取消排队");
            }
            return new CreateCredResult("timeout", currentUser, currentPass, "设备未在等待时间内应答");
        }
        return new CreateCredResult("fail", currentUser, currentPass, lastFault);
    }

    @SuppressWarnings("unchecked")
    private Long addObjectInstance(String sn, String objectPath, int timeoutSeconds) {
        long taskId;
        try {
            taskId = taskService.createTask(sn, "AddObject", Map.of("path", objectPath), currentOperator());
        } catch (Exception e) {
            return null;
        }
        Map<String, Object> task = taskService.awaitTask(taskId, Math.max(5, timeoutSeconds));
        if (task == null || !"success".equals(str(task.get("status")))) {
            if (task != null && "queued".equals(str(task.get("status")))) {
                taskService.cancelQueuedTask(taskId, sn, "新建 CLIUserInfo 实例超时取消排队");
            }
            return null;
        }
        Object rc = task.get("result_content");
        if (rc instanceof String json && !json.isBlank()) {
            try {
                Map<String, Object> parsed = JSON.readValue(json, Map.class);
                Object inst = parsed.get("instanceNumber");
                if (inst instanceof Number n) {
                    return n.longValue();
                }
                if (inst != null) {
                    return Long.parseLong(String.valueOf(inst).trim());
                }
            } catch (Exception ignore) {
            }
        }
        return null;
    }

    private static String findWritableCliUserTable(Map<String, CpeParam> tree) {
        for (Map.Entry<String, CpeParam> e : tree.entrySet()) {
            String path = e.getKey();
            CpeParam p = e.getValue();
            if (path != null && path.endsWith(".")
                    && path.toLowerCase(Locale.ROOT).endsWith("cliuserinfo.")
                    && p != null && p.writable()) {
                return path;
            }
        }
        return null;
    }

    private static boolean isWritableParam(Map<String, CpeParam> tree, String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        CpeParam p = tree.get(path);
        return p == null || p.writable();
    }

    private static String firstMatchingPath(List<String> paths, Set<String> leavesLower) {
        for (String p : paths) {
            if (leavesLower.contains(leafOf(p).toLowerCase(Locale.ROOT))) {
                return p;
            }
        }
        return null;
    }

    private static Map<String, Object> nvString(Map<String, CpeParam> tree, String name, String value) {
        CpeParam p = tree.get(name);
        String type = (p != null && p.type() != null && !p.type().isBlank() && !"any".equalsIgnoreCase(p.type()))
                ? p.type() : "string";
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("value", value == null ? "" : value);
        m.put("type", type);
        return m;
    }

    /** 生成满足三网光猫复杂度要求的 10 位随机 Telnet 密码（含大小写与数字，可选特殊字符 @，剔除易混淆字符） */
    private static String generateTelnetPassword(boolean includeSymbol) {
        StringBuilder sb = new StringBuilder(10);
        sb.append("Tn");
        if (includeSymbol) {
            sb.append('@');
        } else {
            sb.append(PWD_UPPER.charAt(TELNET_CRED_RANDOM.nextInt(PWD_UPPER.length())));
        }
        sb.append(PWD_UPPER.charAt(TELNET_CRED_RANDOM.nextInt(PWD_UPPER.length())));
        sb.append(PWD_LOWER.charAt(TELNET_CRED_RANDOM.nextInt(PWD_LOWER.length())));
        sb.append(PWD_DIGIT.charAt(TELNET_CRED_RANDOM.nextInt(PWD_DIGIT.length())));
        while (sb.length() < 10) {
            sb.append(PWD_ALL.charAt(TELNET_CRED_RANDOM.nextInt(PWD_ALL.length())));
        }
        return sb.toString();
    }

    /** 仅从当前设备自身实测参数（ts > 0，不含跨设备共享机型模板）提取缓存值，用于实时 GPV 遇到 CR 冷却超时时的安全回退 */
    private Map<String, String> ownCachedValues(String sn, List<String> names) {
        Map<String, String> out = new LinkedHashMap<>();
        if (names == null || names.isEmpty()) {
            return out;
        }
        Map<String, CpeParam> own = new LinkedHashMap<>();
        try {
            Map<String, CpeParam> loaded = store.loadParams(sn);
            if (loaded != null) {
                own.putAll(loaded);
            }
        } catch (Exception ignore) {
        }
        CwmpSession s = cwmpService.findSessionBySn(sn);
        if (s != null && !s.isEnded()) {
            own.putAll(s.getData().all());
        }
        for (String n : names) {
            if (n == null || n.isBlank()) {
                continue;
            }
            if (n.endsWith(".")) {
                for (Map.Entry<String, CpeParam> e : own.entrySet()) {
                    CpeParam p = e.getValue();
                    if (e.getKey().startsWith(n) && p != null && p.ts() > 0
                            && p.value() != null && !p.value().isBlank() && !isMaskedPlaceholder(p.value())) {
                        out.putIfAbsent(e.getKey(), p.value());
                    }
                }
            } else {
                CpeParam p = own.get(n);
                if (p != null && p.ts() > 0 && p.value() != null && !p.value().isBlank() && !isMaskedPlaceholder(p.value())) {
                    out.putIfAbsent(n, p.value());
                }
            }
        }
        return out;
    }

    /** Telnet 凭据路径（覆盖三网 ServiceManage、联通 X_CU_Function.Telnet 与华为 CLIUserInfo / CLITelnetAccess） */
    private List<String> credentialPaths(Map<String, CpeParam> tree, String root, String isp) {
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        for (String p : tree.keySet()) {
            if (p.endsWith(".")) {
                continue;
            }
            String leaf = leafOf(p).toLowerCase(Locale.ROOT);
            String low = p.toLowerCase(Locale.ROOT);
            if (leaf.equals("telnetusername") || leaf.equals("telnetpassword") || leaf.equals("telnetport")) {
                paths.add(p);
            } else if ((low.contains("cliuserinfo.") || low.contains(".x_cu_function.telnet.") || low.contains(".x_cu-com_function.telnet."))
                    && (leaf.equals("username") || leaf.equals("userpassword") || leaf.equals("password") || leaf.equals("port"))) {
                paths.add(p);
            }
        }
        if (paths.isEmpty() && IspVariant.CU == IspVariant.of(isp)) {
            String cuBase = cuTelnetBase(tree, root);
            if (cuBase != null) {
                paths.add(cuBase + "UserName");
                paths.add(cuBase + "Password");
                paths.add(cuBase + "Port");
            }
        }
        return new ArrayList<>(paths);
    }

    /** 解析 Telnet 使能节点路径（含联通 X_CU_Function.Telnet.Enable 兜底） */
    private static String resolveTelnetEnablePath(Map<String, CpeParam> tree, String root, String isp) {
        String found = telnetEnablePath(tree);
        if (found != null) {
            return found;
        }
        if (IspVariant.CU == IspVariant.of(isp)) {
            String cuBase = cuTelnetBase(tree, root);
            if (cuBase != null) {
                return cuBase + "Enable";
            }
        }
        return null;
    }

    private static String cuTelnetBase(Map<String, CpeParam> tree, String root) {
        for (String p : tree.keySet()) {
            if (p.startsWith(root + "X_CU-COM_Function.")) {
                return root + "X_CU-COM_Function.Telnet.";
            }
            if (p.startsWith(root + "X_CU_Function.")) {
                return root + "X_CU_Function.Telnet.";
            }
        }
        return null;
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
        for (String p : tree.keySet()) {
            if (p.endsWith(".")) {
                continue;
            }
            String low = p.toLowerCase(Locale.ROOT);
            if (p.endsWith("CLITelnetAccess.Access")
                    || low.endsWith(".x_cu_function.telnet.enable")
                    || low.endsWith(".x_cu-com_function.telnet.enable")) {
                return p;
            }
        }
        return null;
    }

    /** WAN 侧访问节点路径（限定 Telnet / ServiceManage 域，避免误伤 HTTP/Web/CWMP 节点） */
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

    private static int remainingSeconds(long deadlineMs, int capSeconds) {
        long leftMs = deadlineMs - System.currentTimeMillis();
        if (leftMs <= 1000L) {
            return 0;
        }
        return (int) Math.min(capSeconds, Math.max(1L, leftMs / 1000L));
    }

    private static String currentOperator() {
        LoginUser u = UserContext.get();
        return (u != null && u.getUsername() != null && !u.getUsername().isBlank()) ? u.getUsername() : "console";
    }

    private Map<String, Object> requireDevice(String sn) {
        Map<String, Object> device = store.findDevice(sn);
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

    /** 合并参数树（SQLite 适配机型树 + 设备落库树 + 活跃会话内存树） */
    private Map<String, CpeParam> mergedTree(String sn) {
        Map<String, CpeParam> out = new LinkedHashMap<>();
        try {
            Map<String, CpeParam> eff = modelProfileService.effectiveTree(sn);
            if (eff != null && !eff.isEmpty()) {
                out.putAll(eff);
            } else {
                out.putAll(store.loadParams(sn));
            }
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

    private String rootOf(Map<String, Object> device) {
        String root = str(device.get("root_node"));
        return root == null || root.isBlank() ? props.getDefaultRootNode() : root;
    }

    private static String valueOf(Map<String, CpeParam> tree, String path) {
        CpeParam p = tree.get(path);
        return p == null ? null : p.value();
    }

    private static boolean truthy(String value) {
        String v = value.trim().toLowerCase(Locale.ROOT);
        return v.equals("1") || v.equals("true") || v.equals("enable") || v.equals("enabled") || v.equals("on");
    }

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

    private static Map<String, Object> nvSwitch(Map<String, CpeParam> tree, String name, boolean enabled) {
        CpeParam p = tree.get(name);
        String type = (p != null && p.type() != null && !p.type().isBlank() && !"any".equalsIgnoreCase(p.type()))
                ? p.type() : "boolean";
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("value", enabled ? "1" : "0");
        m.put("type", type);
        return m;
    }

    private static String leafOf(String path) {
        if (path == null || path.isEmpty()) {
            return "";
        }
        String p = path.endsWith(".") ? path.substring(0, path.length() - 1) : path;
        int i = p.lastIndexOf('.');
        return i < 0 ? p : p.substring(i + 1);
    }

    private static String parentOf(String path) {
        String p = path.endsWith(".") ? path.substring(0, path.length() - 1) : path;
        int i = p.lastIndexOf('.');
        return i < 0 ? "" : p.substring(0, i + 1);
    }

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
