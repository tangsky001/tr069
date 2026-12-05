package com.PilotACS.cpe.service;

import com.PilotACS.common.log.Logs;
import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 中兴光猫 WiFi SSID 前缀自动清理服务。
 *
 * <p>仅在 TR-069 下发中兴光猫 WiFi SSID 遇到 9003/9007 拒写时触发：
 * 1) 先只读查询设备 Telnet 状态与账号端口（严禁改写 TelnetPassword）；
 * 2) 若 Telnet 已开启则直接尝试连接设备管理 IP，连接失败且 WAN 侧开关关闭时才临时下发开启 WAN 侧 Telnet；
 *    若 Telnet 未开启则下发开启 Telnet 及 WAN 侧 Telnet；
 * 3) 登录后仅读取并清空 WLANCfg 表中非空的 ESSIDPrefix 并执行 DB save，绝不修改 DevAuthInfo 账号权限；
 * 4) 若固件返回 Access Denied（受限只读 Shell）则立即中止并如实报告；
 * 5) finally 中自动恢复本次临时开启的 Telnet/WAN Telnet 开关。
 */
@Service
public class ZteWifiPrefixCleaner {

    public enum Status {
        CLEARED,
        NO_PREFIX_FOUND,
        ACCESS_DENIED,
        CONNECT_FAILED,
        AUTH_FAILED,
        COMMAND_FAILED,
        SKIPPED
    }

    public record CleanResult(Status status, List<Integer> clearedRows, boolean openedWanTelnet,
                              boolean restoredTelnet, String message) {
        public CleanResult {
            clearedRows = clearedRows == null ? List.of() : List.copyOf(clearedRows);
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int TR069_STEP_TIMEOUT_SECONDS = 18;
    private static final int MAX_PASSWORD_CANDIDATES = 3;
    private static final int MAX_BUFFER_BYTES = 128 * 1024;
    private static final long ACCESS_DENIED_COOLDOWN_MS = 60_000L;
    private static final int MAX_COOLDOWN_ENTRIES = 2048;

    private final ConcurrentHashMap<String, Long> accessDeniedUntilMs = new ConcurrentHashMap<>();

    private static final int IAC = 255;
    private static final int DONT = 254;
    private static final int DO = 253;
    private static final int WONT = 252;
    private static final int WILL = 251;
    private static final int SB = 250;
    private static final int SE = 240;

    private static final Pattern IPV4_LITERAL = Pattern.compile("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$");
    private static final Pattern IPV6_LITERAL = Pattern.compile("^[0-9a-fA-F:]+$");
    private static final Pattern LOGIN_PROMPT = Pattern.compile("(?i)(?:login|user(?:name)?)\\s*:\\s*\\z");
    private static final Pattern PASSWORD_PROMPT = Pattern.compile("(?i)password\\s*:\\s*\\z");
    private static final Pattern SHELL_PROMPT = Pattern.compile(
            "(?:^|\\r?\\n)[ \\t]*(?:[^\\r\\n<>]{0,40}[#$]|[^\\r\\n<>\"/=]{1,32}>)[ \\t]*\\z");
    private static final Pattern AUTH_FAIL = Pattern.compile(
            "(?i)(login\\s+incorrect|authentication\\s+failed|incorrect\\s+password|login\\s+failed|invalid\\s+password|bad\\s+password)");
    private static final Pattern ACCESS_DENIED = Pattern.compile(
            "(?i)(access\\s+denied|permission\\s+denied|operation\\s+not\\s+permitted)");
    private static final Pattern CMD_NOT_FOUND = Pattern.compile("(?i)(not\\s+found|no\\s+such\\s+file)");
    private static final Pattern ROW_BLOCK = Pattern.compile(
            "<Row\\s+No=\"(\\d+)\"[^>]*>(.*?)</Row>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
    private static final Pattern PREFIX_DM = Pattern.compile(
            "<DM\\s+name=\"ESSIDPrefix\"\\s+val=\"([^\"]*)\"\\s*/?>", Pattern.CASE_INSENSITIVE);

    private final CpeStore store;
    private final TaskService taskService;
    private final CwmpService cwmpService;
    private final TaskWaitRegistry waitRegistry;
    private final CpeProperties props;

    /** 仅单测开启允许 127.0.0.1 回环 Mock Telnet 服务端，生产环境恒为 false 防 SSRF */
    boolean allowLoopbackForTest = false;
    long postEnableDelayMs = 500L;

    @Autowired
    public ZteWifiPrefixCleaner(CpeStore store, TaskService taskService, CwmpService cwmpService,
                                TaskWaitRegistry waitRegistry, CpeProperties props) {
        this.store = store;
        this.taskService = taskService;
        this.cwmpService = cwmpService;
        this.waitRegistry = waitRegistry;
        this.props = props;
    }

    /** 全局默认是否启用 WiFi 运营商强制前缀自动补齐兼容（供未显式配置该字段的模板回退使用） */
    public boolean isGlobalWifiSsidPrefixFallback() {
        return props != null && props.isWifiSsidPrefixFallback();
    }

    /**
     * 尝试清理中兴光猫底层 WLANCfg.ESSIDPrefix。
     * 调用方需位于单设备编排会话内（已持有编排锁）。
     */
    public CleanResult tryClearPrefixes(String sn, Map<String, Object> device, Map<String, CpeParam> mergedTree) {
        if (props != null && !props.isZteWifiPrefixTelnetEnabled()) {
            return new CleanResult(Status.SKIPPED, List.of(), false, false,
                    "未开启中兴 Telnet 自动清理前缀开关");
        }
        long now = System.currentTimeMillis();
        Long deniedUntil = sn == null ? null : accessDeniedUntilMs.get(sn);
        if (deniedUntil != null) {
            if (now < deniedUntil) {
                return new CleanResult(Status.ACCESS_DENIED, List.of(), false, false,
                        "该设备刚才已确认固件 Telnet Shell 为只读权限（Access Denied），跳过重复开关 WAN Telnet");
            }
            accessDeniedUntilMs.remove(sn, deniedUntil);
        }
        String targetIp = resolveDeviceIp(sn, device);
        InetAddress targetAddr = parseValidatedTargetIp(targetIp);
        if (targetAddr == null) {
            return new CleanResult(Status.SKIPPED, List.of(), false, false,
                    "未获取到有效设备管理 IP，无法发起 Telnet 清理前缀");
        }

        Map<String, CpeParam> tree = mergedTree != null ? mergedTree : Map.of();
        String enablePath = resolveTelnetEnablePath(tree);
        String wanPath = resolveWanAccessPath(tree);
        String userPath = resolveLeafPath(tree, Set.of("telnetusername", "username"));
        String passPath = resolveLeafPath(tree, Set.of("telnetpassword", "userpassword", "password"));
        String portPath = resolveLeafPath(tree, Set.of("telnetport", "port"));

        // 若参数树尚未采集到 ServiceManage 节点，对 TR-098 移动中兴按标准 X_CMCC_ServiceManage 路径只读探活（存在才纳入开关路径）
        boolean usedCmccFallback = false;
        if (enablePath == null && isTr098Tree(device, tree)) {
            String base = "InternetGatewayDevice.DeviceInfo.X_CMCC_ServiceManage.";
            enablePath = base + "TelnetEnable";
            if (wanPath == null) wanPath = base + "TelnetWANEnable";
            if (userPath == null) userPath = base + "TelnetUserName";
            if (passPath == null) passPath = base + "TelnetPassword";
            if (portPath == null) portPath = base + "TelnetPort";
            usedCmccFallback = true;
        }

        // 1) 纯只读 GPV 查询当前 Telnet 状态与账密端口（严禁触发任何写操作）
        Map<String, String> liveValues = readTelnetStateReadOnly(sn, enablePath, wanPath, userPath, passPath, portPath);
        if (usedCmccFallback) {
            if (!liveValues.containsKey(enablePath)) enablePath = null;
            if (wanPath != null && !liveValues.containsKey(wanPath)) wanPath = null;
        }
        Boolean telnetEnabled = readBool(liveValues, tree, enablePath);
        Boolean wanEnabled = readBool(liveValues, tree, wanPath);
        String username = resolveUsername(sn, liveValues, tree, userPath);
        List<String> passwords = resolvePasswordCandidates(sn, liveValues, passPath);
        int port = resolvePort(liveValues, tree, portPath);

        if (passwords.isEmpty()) {
            return new CleanResult(Status.SKIPPED, List.of(), false, false,
                    "未获取到可用 Telnet 登录密码（TR-069 回读已掩码且未配置兜底密码）");
        }

        boolean openedEnableByUs = false;
        boolean openedWanByUs = false;
        boolean restored = false;
        CleanResult result;
        try {
            // 2) 判断 Telnet 是否开启：已开启先直接连接；直连不通或原本未开启时，再下发开启 WAN 侧 Telnet
            if (Boolean.TRUE.equals(telnetEnabled)) {
                Logs.info(Logs.Module.CPE_PUSH, "检测到设备 Telnet 已开启，先尝试直连清理中兴 WiFi 前缀 sn={} ip={} port={}",
                        sn, targetIp, port);
                result = runTelnetClear(sn, targetAddr, targetIp, port, username, passwords);
                if (result.status() == Status.CONNECT_FAILED && wanPath != null && !Boolean.TRUE.equals(wanEnabled)) {
                    Logs.info(Logs.Module.CPE_PUSH, "直连 Telnet 不可达且 WAN 侧未开，下发开启 WAN 侧 Telnet sn={} path={}",
                            sn, wanPath);
                    if (setTelnetSwitches(sn, tree, null, false, wanPath, true)) {
                        openedWanByUs = true;
                        sleepQuietly(postEnableDelayMs);
                        result = runTelnetClear(sn, targetAddr, targetIp, port, username, passwords);
                    } else {
                        result = new CleanResult(Status.CONNECT_FAILED, List.of(), false, false,
                                "直连 Telnet 端口 " + port + " 失败，且通过 TR-069 开启 WAN 侧 Telnet 未成功");
                    }
                }
            } else {
                boolean canEnableAny = enablePath != null || (wanPath != null && !Boolean.TRUE.equals(wanEnabled));
                if (canEnableAny) {
                    Logs.info(Logs.Module.CPE_PUSH, "检测到设备 Telnet 未开启，通过 TR-069 临时开启 WAN 侧 Telnet sn={} enablePath={} wanPath={}",
                            sn, enablePath, wanPath);
                    boolean enableMain = enablePath != null;
                    boolean enableWan = wanPath != null && !Boolean.TRUE.equals(wanEnabled);
                    if (!setTelnetSwitches(sn, tree, enablePath, enableMain, wanPath, enableWan)) {
                        return new CleanResult(Status.CONNECT_FAILED, List.of(), false, false,
                                "设备 Telnet 未开启，且通过 TR-069 开启 WAN 侧 Telnet 失败");
                    }
                    openedEnableByUs = enableMain;
                    openedWanByUs = enableWan;
                    sleepQuietly(postEnableDelayMs);
                }
                result = runTelnetClear(sn, targetAddr, targetIp, port, username, passwords);
            }
        } finally {
            // 3) 无论成功与否，自动关闭本次临时开启的 WAN/Telnet 开关，避免端口残留暴露
            boolean closeAfter = props == null || props.isZteWifiPrefixCloseWanAfter();
            if (closeAfter && (openedWanByUs || openedEnableByUs)) {
                restored = setTelnetSwitches(sn, tree,
                        openedEnableByUs ? enablePath : null, false,
                        openedWanByUs ? wanPath : null, false);
                if (restored) {
                    Logs.info(Logs.Module.CPE_PUSH, "中兴前缀清理结束，已自动关闭临时开启的 Telnet 开关 sn={} closeEnable={} closeWan={}",
                            sn, openedEnableByUs, openedWanByUs);
                } else {
                    Logs.warn(Logs.Module.CPE_PUSH, "中兴前缀清理结束后自动关闭临时 Telnet 开关未确认成功，请人工核查 sn={}", sn);
                }
            }
        }

        if (sn != null) {
            if (result.status() == Status.ACCESS_DENIED) {
                if (accessDeniedUntilMs.size() >= MAX_COOLDOWN_ENTRIES) {
                    long cur = System.currentTimeMillis();
                    accessDeniedUntilMs.entrySet().removeIf(e -> e.getValue() <= cur);
                    if (accessDeniedUntilMs.size() >= MAX_COOLDOWN_ENTRIES) {
                        accessDeniedUntilMs.clear();
                    }
                }
                accessDeniedUntilMs.put(sn, System.currentTimeMillis() + ACCESS_DENIED_COOLDOWN_MS);
            } else if (result.status() == Status.CLEARED) {
                accessDeniedUntilMs.remove(sn);
            }
        }
        return new CleanResult(result.status(), result.clearedRows(), openedWanByUs, restored, result.message());
    }

    /** 执行一次 Telnet 登录并清理 WLANCfg 非空 ESSIDPrefix */
    private CleanResult runTelnetClear(String sn, InetAddress targetAddr, String targetIp, int port,
                                       String username, List<String> passwords) {
        int connectTimeout = props == null ? 3000 : Math.max(500, props.getZteWifiPrefixConnectTimeoutMs());
        int readTimeout = props == null ? 4000 : Math.max(1000, props.getZteWifiPrefixReadTimeoutMs());
        long totalBudgetMs = props == null ? 15000L : Math.max(5000L, props.getZteWifiPrefixTotalTimeoutMs());
        long deadlineMs = System.currentTimeMillis() + totalBudgetMs;

        boolean everConnected = false;
        String lastAuthMsg = null;

        int tries = Math.min(passwords.size(), MAX_PASSWORD_CANDIDATES);
        for (int i = 0; i < tries; i++) {
            if (System.currentTimeMillis() >= deadlineMs) {
                return new CleanResult(Status.COMMAND_FAILED, List.of(), false, false,
                        "Telnet 清理中兴前缀总耗时超出预算");
            }
            String password = passwords.get(i);
            try (Socket socket = new Socket()) {
                int remaining = (int) Math.max(500L, Math.min(connectTimeout, deadlineMs - System.currentTimeMillis()));
                socket.connect(new InetSocketAddress(targetAddr, port), remaining);
                socket.setSoTimeout(readTimeout);
                everConnected = true;

                TelnetSession session = new TelnetSession(socket, deadlineMs, readTimeout);
                LoginOutcome login = session.login(username, password);
                if (login == LoginOutcome.AUTH_FAILED) {
                    lastAuthMsg = "Telnet 认证失败（账号=" + username + "）";
                    continue;
                }
                if (login != LoginOutcome.OK) {
                    return new CleanResult(Status.COMMAND_FAILED, List.of(), false, false,
                            "Telnet 连接已建立但未等到预期登录/命令行提示符");
                }

                // 仅读取并清理 WLANCfg.ESSIDPrefix，绝不修改 DevAuthInfo
                String tool = "sendcmd";
                String queryOut = session.execCommand(tool + " 1 DB p WLANCfg");
                if (ACCESS_DENIED.matcher(queryOut).find()) {
                    return new CleanResult(Status.ACCESS_DENIED, List.of(), false, false,
                            "已连上设备 Telnet，但固件受限 Shell 返回 Access Denied，无权读取/修改 WLANCfg");
                }
                if (CMD_NOT_FOUND.matcher(queryOut).find()) {
                    tool = "sidbg";
                    queryOut = session.execCommand(tool + " 1 DB p WLANCfg");
                    if (ACCESS_DENIED.matcher(queryOut).find()) {
                        return new CleanResult(Status.ACCESS_DENIED, List.of(), false, false,
                                "已连上设备 Telnet，但固件受限 Shell 返回 Access Denied，无权读取/修改 WLANCfg");
                    }
                    if (CMD_NOT_FOUND.matcher(queryOut).find()) {
                        return new CleanResult(Status.COMMAND_FAILED, List.of(), false, false,
                                "设备 Telnet Shell 中未找到 sendcmd/sidbg 命令");
                    }
                }

                Map<Integer, String> nonEmptyRows = parseNonEmptyPrefixRows(queryOut);
                if (nonEmptyRows.isEmpty()) {
                    session.sendQuietly("exit");
                    return new CleanResult(Status.NO_PREFIX_FOUND, List.of(), false, false,
                            "已连接 Telnet 检查 WLANCfg，所有行 ESSIDPrefix 均已为空");
                }

                List<Integer> clearedRows = new ArrayList<>();
                for (Map.Entry<Integer, String> entry : nonEmptyRows.entrySet()) {
                    int rowNo = entry.getKey();
                    String setOut = session.execCommand(tool + " 1 DB set WLANCfg " + rowNo + " ESSIDPrefix \"\"");
                    if (ACCESS_DENIED.matcher(setOut).find()) {
                        session.sendQuietly("exit");
                        return new CleanResult(Status.ACCESS_DENIED, List.of(), false, false,
                                "固件 Telnet Shell 返回 Access Denied（只读权限），无法写入 WLANCfg 清理 ESSIDPrefix，请在 Web 管理页清理前缀或更换固件");
                    }
                    if (hasNonXmlCommandError(setOut)) {
                        session.sendQuietly("exit");
                        return new CleanResult(Status.COMMAND_FAILED, List.of(), false, false,
                                "执行清理 WLANCfg Row " + rowNo + " 前缀命令返回异常");
                    }
                    // 若回显带 XML 表，复核目标行 ESSIDPrefix 确实已清空
                    if (setOut.contains("<Row")) {
                        Map<Integer, String> after = parseNonEmptyPrefixRows(setOut);
                        if (after.containsKey(rowNo)) {
                            session.sendQuietly("exit");
                            return new CleanResult(Status.COMMAND_FAILED, List.of(), false, false,
                                    "执行清理 WLANCfg Row " + rowNo + " 后回显前缀仍未清空");
                        }
                    }
                    clearedRows.add(rowNo);
                }

                String saveOut = session.execCommand(tool + " 1 DB save");
                if (ACCESS_DENIED.matcher(saveOut).find()) {
                    session.sendQuietly("exit");
                    return new CleanResult(Status.ACCESS_DENIED, List.of(), false, false,
                            "执行 DB save 时固件 Telnet Shell 返回 Access Denied（只读权限）");
                }
                if (hasNonXmlCommandError(saveOut)) {
                    session.sendQuietly("exit");
                    return new CleanResult(Status.COMMAND_FAILED, List.of(), false, false,
                            "执行 DB save 持久化前缀清理失败");
                }

                session.sendQuietly("exit");
                Logs.info(Logs.Module.CPE_PUSH, "中兴光猫 Telnet 清理 WiFi ESSIDPrefix 成功 sn={} ip={} rows={}",
                        sn, targetIp, clearedRows);
                return new CleanResult(Status.CLEARED, clearedRows, false, false,
                        "已通过 Telnet 清理 WLANCfg 行 " + clearedRows + " 的 ESSIDPrefix 并保存");
            } catch (IOException e) {
                if (!everConnected) {
                    Logs.info(Logs.Module.CPE_PUSH, "中兴光猫 Telnet 连接失败 sn={} ip={} port={} err={}",
                            sn, targetIp, port, e.getMessage());
                    return new CleanResult(Status.CONNECT_FAILED, List.of(), false, false,
                            "连接设备 " + targetIp + ":" + port + " 失败: " + e.getMessage());
                }
                lastAuthMsg = "Telnet 会话通信异常: " + e.getMessage();
            }
        }

        return new CleanResult(everConnected ? Status.AUTH_FAILED : Status.CONNECT_FAILED,
                List.of(), false, false,
                lastAuthMsg != null ? lastAuthMsg : "Telnet 登录失败");
    }

    /** 解析 sendcmd 1 DB p WLANCfg 输出中 ESSIDPrefix 非空的行号及原前缀 */
    static Map<Integer, String> parseNonEmptyPrefixRows(String xml) {
        Map<Integer, String> rows = new LinkedHashMap<>();
        if (xml == null || xml.isBlank()) {
            return rows;
        }
        Matcher rm = ROW_BLOCK.matcher(xml);
        while (rm.find()) {
            int rowNo;
            try {
                rowNo = Integer.parseInt(rm.group(1));
            } catch (NumberFormatException ignore) {
                continue;
            }
            String body = rm.group(2);
            Matcher pm = PREFIX_DM.matcher(body);
            if (pm.find()) {
                String val = pm.group(1);
                if (val != null && !val.trim().isEmpty()) {
                    rows.put(rowNo, val.trim());
                }
            }
        }
        return rows;
    }

    private static boolean hasNonXmlCommandError(String output) {
        if (output == null || output.isBlank()) {
            return false;
        }
        for (String line : output.split("\\r?\\n")) {
            String t = line.trim();
            if (t.isEmpty() || t.startsWith("<") || t.startsWith("sendcmd ") || t.startsWith("sidbg ")
                    || SHELL_PROMPT.matcher(t).matches()) {
                continue;
            }
            String low = t.toLowerCase(Locale.ROOT);
            if (low.contains("command not found") || low.contains("invalid param")
                    || low.contains("set failed") || low.contains("save failed")
                    || low.contains("error:")) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> readTelnetStateReadOnly(String sn, String enablePath, String wanPath,
                                                        String userPath, String passPath, String portPath) {
        LinkedHashSet<String> names = new LinkedHashSet<>();
        if (enablePath != null) names.add(enablePath);
        if (wanPath != null) names.add(wanPath);
        if (userPath != null) names.add(userPath);
        if (passPath != null) names.add(passPath);
        if (portPath != null) names.add(portPath);
        if (names.isEmpty()) {
            return Map.of();
        }
        try {
            long taskId = taskService.createTask(sn, "GetParameterValues",
                    Map.of("names", new ArrayList<>(names), "__summary", "中兴WiFi前缀清理前只读检查Telnet状态"),
                    "wifi-prefix");
            TaskService.WaitResult wait = taskService.awaitTerminal(taskId, Duration.ofSeconds(TR069_STEP_TIMEOUT_SECONDS));
            Map<String, Object> task = wait.task();
            String st = task == null ? null : str(task.get("status"));
            if ("queued".equals(st) && wait.outcome() == TaskService.WaitOutcome.TIMEOUT) {
                taskService.cancelQueuedTask(taskId, sn, "只读检查Telnet状态超时取消排队");
                waitRegistry.takeGpvResult(taskId);
                return Map.of();
            }
            Map<String, String> result = new LinkedHashMap<>();
            Map<String, String> mem = waitRegistry.takeGpvResult(taskId);
            if (mem != null) {
                result.putAll(mem);
            } else if (task != null && "success".equals(st) && task.get("result_content") instanceof String json && !json.isBlank()) {
                Map<String, Object> parsed = JSON.readValue(json, Map.class);
                if (parsed.get("values") instanceof Map<?, ?> mv) {
                    mv.forEach((k, v) -> {
                        if (k != null && v != null) {
                            result.put(String.valueOf(k), String.valueOf(v));
                        }
                    });
                }
            }
            return result;
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "只读检查设备 Telnet 状态异常 sn={} err={}", sn, e.getMessage());
            return Map.of();
        }
    }

    private boolean setTelnetSwitches(String sn, Map<String, CpeParam> tree,
                                      String enablePath, boolean enableVal,
                                      String wanPath, boolean wanVal) {
        List<Map<String, Object>> values = new ArrayList<>();
        if (enablePath != null && !enablePath.isBlank()) {
            values.add(nvSwitch(tree, enablePath, enableVal));
        }
        if (wanPath != null && !wanPath.isBlank()) {
            values.add(nvSwitch(tree, wanPath, wanVal));
        }
        if (values.isEmpty()) {
            return false;
        }
        try {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("values", values);
            params.put("readback", false);
            params.put("__summary", (enableVal || wanVal) ? "临时开启中兴WAN侧Telnet" : "自动关闭临时WAN侧Telnet");
            long taskId = taskService.createTask(sn, "SetParameterValues", params, "wifi-prefix");
            TaskService.WaitResult wait = taskService.awaitTerminal(taskId, Duration.ofSeconds(TR069_STEP_TIMEOUT_SECONDS));
            Map<String, Object> task = wait.task();
            String st = task == null ? null : str(task.get("status"));
            if ("queued".equals(st) && wait.outcome() == TaskService.WaitOutcome.TIMEOUT) {
                taskService.cancelQueuedTask(taskId, sn, "Telnet开关操作超时取消排队");
                return false;
            }
            return "success".equals(st);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "下发中兴 Telnet 开关异常 sn={} err={}", sn, e.getMessage());
            return false;
        }
    }

    private static Map<String, Object> nvSwitch(Map<String, CpeParam> tree, String path, boolean enabled) {
        CpeParam p = tree.get(path);
        String rawType = p == null || p.type() == null ? "boolean" : p.type().trim();
        String low = rawType.toLowerCase(Locale.ROOT);
        String type;
        String value;
        if (low.contains("int")) {
            type = rawType.contains(":") ? rawType.substring(rawType.indexOf(':') + 1) : rawType;
            value = enabled ? "1" : "0";
        } else if ("string".equals(low) || "xsd:string".equals(low)) {
            type = "string";
            value = enabled ? "1" : "0";
        } else {
            type = "boolean";
            value = enabled ? "1" : "0";
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", path);
        m.put("value", value);
        m.put("type", type);
        return m;
    }

    private String resolveDeviceIp(String sn, Map<String, Object> device) {
        if (device != null) {
            String crUrl = str(device.get("connection_request_url"));
            if (crUrl != null && !crUrl.isBlank()) {
                try {
                    URI uri = URI.create(crUrl.trim());
                    String host = uri.getHost();
                    if (host != null && !host.isBlank()) {
                        return stripBrackets(host);
                    }
                } catch (Exception ignore) {
                }
            }
        }
        CwmpSession session = cwmpService == null ? null : cwmpService.findSessionBySn(sn);
        if (session != null) {
            String remote = normalizeAddrHost(session.getRemoteAddr());
            if (remote != null) {
                return remote;
            }
        }
        if (device != null) {
            String ip = normalizeAddrHost(str(device.get("ip")));
            if (ip != null) {
                return ip;
            }
        }
        return null;
    }

    InetAddress parseValidatedTargetIp(String ip) {
        if (ip == null || ip.isBlank()) {
            return null;
        }
        String s = stripBrackets(ip.trim());
        try {
            Matcher m4 = IPV4_LITERAL.matcher(s);
            InetAddress addr;
            if (m4.matches()) {
                byte[] b = new byte[4];
                for (int i = 0; i < 4; i++) {
                    int octet = Integer.parseInt(m4.group(i + 1));
                    if (octet < 0 || octet > 255) {
                        return null;
                    }
                    b[i] = (byte) octet;
                }
                addr = InetAddress.getByAddress(b);
            } else if (s.contains(":") && IPV6_LITERAL.matcher(s).matches()) {
                addr = InetAddress.getByName(s);
            } else {
                // 拒绝域名与非法地址，防止 SSRF 与 DNS 延迟
                return null;
            }
            if (addr.isAnyLocalAddress() || addr.isMulticastAddress() || addr.isLinkLocalAddress()) {
                return null;
            }
            if (!allowLoopbackForTest && addr.isLoopbackAddress()) {
                return null;
            }
            return addr;
        } catch (Exception e) {
            return null;
        }
    }

    private String resolveUsername(String sn, Map<String, String> liveValues,
                                   Map<String, CpeParam> tree, String userPath) {
        String u = valueFirst(liveValues, userPath);
        if (u != null && !u.isBlank() && !isMasked(u)) {
            return u.trim();
        }
        String cached = ownCachedPlaintext(sn, userPath);
        if (cached != null) {
            return cached;
        }
        if (userPath != null) {
            CpeParam p = tree.get(userPath);
            if (p != null && p.value() != null && !p.value().isBlank() && !isMasked(p.value())) {
                return p.value().trim();
            }
        }
        String cfg = props == null ? null : props.getZteTelnetUsername();
        return (cfg == null || cfg.isBlank()) ? "root" : cfg.trim();
    }

    private List<String> resolvePasswordCandidates(String sn, Map<String, String> liveValues, String passPath) {
        LinkedHashSet<String> cands = new LinkedHashSet<>();
        String live = valueFirst(liveValues, passPath);
        if (live != null && !live.isBlank() && !isMasked(live)) {
            cands.add(live);
        }
        String cached = ownCachedPlaintext(sn, passPath);
        if (cached != null) {
            cands.add(cached);
        }
        String cfg = props == null ? "Zte521" : props.getZteTelnetPassword();
        if (cfg != null && !cfg.isBlank()) {
            for (String part : cfg.split(",")) {
                String t = part.trim();
                if (!t.isEmpty()) {
                    cands.add(t);
                }
            }
        }
        return new ArrayList<>(cands);
    }

    private int resolvePort(Map<String, String> liveValues, Map<String, CpeParam> tree, String portPath) {
        String raw = valueFirst(liveValues, portPath);
        if ((raw == null || raw.isBlank()) && portPath != null) {
            CpeParam p = tree.get(portPath);
            if (p != null) {
                raw = p.value();
            }
        }
        if (raw != null && !raw.isBlank()) {
            try {
                int p = Integer.parseInt(raw.trim());
                if (p >= 1 && p <= 65535) {
                    return p;
                }
            } catch (NumberFormatException ignore) {
            }
        }
        return 23;
    }

    private String ownCachedPlaintext(String sn, String path) {
        if (path == null || path.isBlank() || store == null) {
            return null;
        }
        try {
            Map<String, CpeParam> own = store.loadParams(sn);
            if (own == null) {
                return null;
            }
            CpeParam p = own.get(path);
            if (p != null && p.ts() > 0 && p.value() != null && !p.value().isBlank() && !isMasked(p.value())) {
                return p.value().trim();
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    private static Boolean readBool(Map<String, String> liveValues, Map<String, CpeParam> tree, String path) {
        if (path == null) {
            return null;
        }
        String raw = valueFirst(liveValues, path);
        if ((raw == null || raw.isBlank()) && tree != null) {
            CpeParam p = tree.get(path);
            if (p != null && p.ts() > 0) {
                raw = p.value();
            }
        }
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String t = raw.trim().toLowerCase(Locale.ROOT);
        if ("1".equals(t) || "true".equals(t) || "yes".equals(t) || "on".equals(t) || "enabled".equals(t)) {
            return Boolean.TRUE;
        }
        if ("0".equals(t) || "false".equals(t) || "no".equals(t) || "off".equals(t) || "disabled".equals(t)) {
            return Boolean.FALSE;
        }
        return null;
    }

    private static boolean isTr098Tree(Map<String, Object> device, Map<String, CpeParam> tree) {
        if (device != null) {
            String root = str(device.get("root_node"));
            if (root != null && root.startsWith("Device.")) {
                return false;
            }
            if (root != null && root.startsWith("InternetGatewayDevice.")) {
                return true;
            }
        }
        for (String k : tree.keySet()) {
            if (k.startsWith("Device.")) {
                return false;
            }
            if (k.startsWith("InternetGatewayDevice.")) {
                return true;
            }
        }
        return true;
    }

    private static String resolveTelnetEnablePath(Map<String, CpeParam> tree) {
        Set<String> exact = Set.of("telnetenable", "x_cmcc_telnetenable", "x_ct-com_telnetenable",
                "x_cu_telnetenable", "telnetlanenable");
        for (String p : tree.keySet()) {
            if (!p.endsWith(".") && exact.contains(leafOf(p).toLowerCase(Locale.ROOT))) {
                return p;
            }
        }
        return null;
    }

    private static String resolveWanAccessPath(Map<String, CpeParam> tree) {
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

    private static String resolveLeafPath(Map<String, CpeParam> tree, Set<String> targetLeavesLower) {
        for (String p : tree.keySet()) {
            if (p.endsWith(".")) {
                continue;
            }
            String leaf = leafOf(p).toLowerCase(Locale.ROOT);
            if (!targetLeavesLower.contains(leaf)) {
                continue;
            }
            String low = p.toLowerCase(Locale.ROOT);
            if (leaf.startsWith("telnet") || low.contains("telnet") || low.contains("servicemanage")) {
                return p;
            }
        }
        return null;
    }

    private static String leafOf(String path) {
        if (path == null) return "";
        int idx = path.lastIndexOf('.');
        return idx < 0 ? path : path.substring(idx + 1);
    }

    private static String valueFirst(Map<String, String> values, String key) {
        if (values == null || key == null) return null;
        return values.get(key);
    }

    private static boolean isMasked(String value) {
        if (value == null || value.isBlank()) return false;
        String t = value.trim();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c != '*' && c != '•' && c != '●') {
                return false;
            }
        }
        return true;
    }

    private static String normalizeAddrHost(String addr) {
        if (addr == null || addr.isBlank()) return null;
        String s = addr.trim();
        if (s.startsWith("/")) {
            s = s.substring(1);
        }
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            return end > 1 ? s.substring(1, end) : null;
        }
        int colon = s.indexOf(':');
        if (colon > 0 && s.indexOf(':', colon + 1) < 0) {
            return s.substring(0, colon);
        }
        return s;
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() > 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) return;
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private enum LoginOutcome {
        OK, AUTH_FAILED, TIMEOUT
    }

    /** 极简 RFC 854 Telnet 会话封装，仅用于受控短会话读取与写入 WLANCfg 前缀 */
    private static final class TelnetSession {
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;
        private final long deadlineMs;
        private final int readTimeoutMs;

        private int iacState = 0; // 0=data, 1=IAC, 2=cmd, 3=SB, 4=SB_IAC
        private int iacCmd = 0;

        TelnetSession(Socket socket, long deadlineMs, int readTimeoutMs) throws IOException {
            this.socket = socket;
            this.in = socket.getInputStream();
            this.out = socket.getOutputStream();
            this.deadlineMs = deadlineMs;
            this.readTimeoutMs = readTimeoutMs;
        }

        LoginOutcome login(String username, String password) throws IOException {
            String banner = readUntil(LOGIN_PROMPT, SHELL_PROMPT, true);
            if (SHELL_PROMPT.matcher(banner).find() && !LOGIN_PROMPT.matcher(banner).find()) {
                return LoginOutcome.OK;
            }
            if (!LOGIN_PROMPT.matcher(banner).find()) {
                return LoginOutcome.TIMEOUT;
            }
            sendLine(username);
            String afterUser = readUntil(PASSWORD_PROMPT, SHELL_PROMPT, false);
            if (SHELL_PROMPT.matcher(afterUser).find() && !PASSWORD_PROMPT.matcher(afterUser).find()) {
                return LoginOutcome.OK;
            }
            if (!PASSWORD_PROMPT.matcher(afterUser).find()) {
                return LoginOutcome.TIMEOUT;
            }
            sendLine(password);
            String afterPass = readUntil(SHELL_PROMPT, AUTH_FAIL, LOGIN_PROMPT);
            if (AUTH_FAIL.matcher(afterPass).find() || LOGIN_PROMPT.matcher(afterPass).find()) {
                return LoginOutcome.AUTH_FAILED;
            }
            return SHELL_PROMPT.matcher(afterPass).find() ? LoginOutcome.OK : LoginOutcome.TIMEOUT;
        }

        String execCommand(String cmd) throws IOException {
            sendLine(cmd);
            return readUntil(SHELL_PROMPT, null, false);
        }

        void sendQuietly(String cmd) {
            try {
                sendLine(cmd);
            } catch (IOException ignore) {
            }
        }

        private void sendLine(String line) throws IOException {
            out.write((line + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        private String readUntil(Pattern primary, Pattern secondary, boolean nudgeOnceOnTimeout) throws IOException {
            return readUntil(primary, secondary, null, nudgeOnceOnTimeout);
        }

        private String readUntil(Pattern p1, Pattern p2, Pattern p3) throws IOException {
            return readUntil(p1, p2, p3, false);
        }

        private String readUntil(Pattern p1, Pattern p2, Pattern p3, boolean nudgeOnceOnTimeout) throws IOException {
            ByteArrayOutputStream textBuf = new ByteArrayOutputStream(1024);
            byte[] raw = new byte[1024];
            boolean nudged = false;
            while (System.currentTimeMillis() < deadlineMs && textBuf.size() < MAX_BUFFER_BYTES) {
                int remain = (int) Math.max(100L, Math.min(readTimeoutMs, deadlineMs - System.currentTimeMillis()));
                socket.setSoTimeout(remain);
                int n;
                try {
                    n = in.read(raw);
                } catch (SocketTimeoutException te) {
                    if (nudgeOnceOnTimeout && !nudged && textBuf.size() == 0) {
                        nudged = true;
                        out.write("\r\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        continue;
                    }
                    break;
                }
                if (n < 0) {
                    break;
                }
                processBytes(raw, n, textBuf);
                String text = textBuf.toString(StandardCharsets.UTF_8);
                if (matchesAny(text, p1, p2, p3)) {
                    return text;
                }
            }
            return textBuf.toString(StandardCharsets.UTF_8);
        }

        private static boolean matchesAny(String text, Pattern p1, Pattern p2, Pattern p3) {
            return (p1 != null && p1.matcher(text).find())
                    || (p2 != null && p2.matcher(text).find())
                    || (p3 != null && p3.matcher(text).find());
        }

        private void processBytes(byte[] raw, int len, ByteArrayOutputStream textBuf) throws IOException {
            ByteArrayOutputStream iacReply = null;
            for (int i = 0; i < len; i++) {
                int b = raw[i] & 0xFF;
                switch (iacState) {
                    case 0 -> {
                        if (b == IAC) {
                            iacState = 1;
                        } else if (b != 0) {
                            textBuf.write(b);
                        }
                    }
                    case 1 -> {
                        if (b == IAC) {
                            textBuf.write(IAC);
                            iacState = 0;
                        } else if (b == DO || b == DONT || b == WILL || b == WONT) {
                            iacCmd = b;
                            iacState = 2;
                        } else if (b == SB) {
                            iacState = 3;
                        } else {
                            iacState = 0;
                        }
                    }
                    case 2 -> {
                        if (iacCmd == DO) {
                            if (iacReply == null) iacReply = new ByteArrayOutputStream(16);
                            iacReply.write(IAC);
                            iacReply.write(WONT);
                            iacReply.write(b);
                        } else if (iacCmd == WILL) {
                            if (iacReply == null) iacReply = new ByteArrayOutputStream(16);
                            iacReply.write(IAC);
                            iacReply.write(DONT);
                            iacReply.write(b);
                        }
                        iacState = 0;
                    }
                    case 3 -> {
                        if (b == IAC) {
                            iacState = 4;
                        }
                    }
                    case 4 -> {
                        if (b == SE) {
                            iacState = 0;
                        } else if (b != IAC) {
                            iacState = 3;
                        }
                    }
                    default -> iacState = 0;
                }
            }
            if (iacReply != null && iacReply.size() > 0) {
                out.write(iacReply.toByteArray());
                out.flush();
            }
        }
    }
}
