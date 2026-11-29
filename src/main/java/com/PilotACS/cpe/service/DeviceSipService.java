/**
 * @author: tangsky001
 * @date:   2026年11月18日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.PilotACS.common.security.LoginUser;
import com.PilotACS.common.security.UserContext;
import com.PilotACS.worklist.service.WorklistVariables;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** SIP 语音线路清单与按路直发 */
@Service
@RequiredArgsConstructor
public class DeviceSipService {

    /** SIP 默认端口 */
    public static final String DEFAULT_SIP_PORT = "5060";

    /** 申报能力文案里的语音路数 */
    private static final Pattern DECLARED_SIP = Pattern.compile("(\\d+)路SIP");

    /** 服务器参数候选叶子（TR104 的 SIP. 前缀形态优先） */
    private static final String[] REGISTRAR_LEAVES = {"SIP.RegistrarServer", "RegistrarServer", "SIPRegistrarServer"};
    private static final String[] REGISTRAR_PORT_LEAVES = {"SIP.RegistrarServerPort", "RegistrarServerPort",
            "SIPRegistrarServerPort", "RegistrarPort"};
    private static final String[] PROXY_LEAVES = {"SIP.ProxyServer", "ProxyServer", "SIPProxyServer", "OutboundProxy"};
    private static final String[] PROXY_PORT_LEAVES = {"SIP.ProxyServerPort", "ProxyServerPort",
            "SIPProxyServerPort", "ProxyPort"};

    private final CpeStore store;
    private final TaskService taskService;
    private final CwmpService cwmpService;
    private final CpeProperties props;
    private final ModelProfileService modelProfileService;

    /** 一个可下发的语音线路槽位：slot 是对用户展示的连续路号（设备 Line 实例号可能跳号） */
    private record LineSlot(int slot, String linePrefix, String profilePrefix) {
    }

    /** 扫参数树收集全部语音线路，按遍历顺序编号成连续槽位 */
    private Map<Integer, LineSlot> collectLineSlots(DeviceData data, String root) {
        Map<Integer, LineSlot> slots = new LinkedHashMap<>();
        String base = BusinessPaths.voiceRoot(root);
        int seq = 0;
        for (int svc : data.instances(base)) {
            String profileBase = base + svc + ".VoiceProfile.";
            for (int profile : data.instances(profileBase)) {
                String profilePrefix = profileBase + profile + ".";
                String lineBase = profilePrefix + "Line.";
                for (int line : data.instances(lineBase)) {
                    String prefix = lineBase + line + ".";
                    if (data.leaves(prefix).isEmpty()) {
                        continue;
                    }
                    slots.put(++seq, new LineSlot(seq, prefix, profilePrefix));
                }
            }
        }
        return slots;
    }

    /** 可编辑的语音线路清单 */
    public List<Map<String, Object>> lines(String sn) {
        Map<String, Object> device = requireDevice(sn);
        DeviceData data = deviceData(sn);
        String root = BusinessPaths.detectRoot(data,
                props.getDefaultRootNode());

        Map<Integer, LineSlot> slots = collectLineSlots(data, root);
        Map<Integer, Map<String, Object>> actual = new LinkedHashMap<>();
        for (LineSlot s : slots.values()) {
            actual.put(s.slot(), lineRow(data, s.linePrefix(), s.profilePrefix(), s.slot()));
        }

        int max = actual.keySet().stream().mapToInt(Integer::intValue).max().orElse(0);
        int total = Math.max(Math.max(declaredSipCount(sn), max), 1);
        List<Map<String, Object>> result = new ArrayList<>(total);
        for (int line = 1; line <= total; line++) {
            Map<String, Object> option = actual.get(line);
            if (option != null) {
                result.add(option);
                continue;
            }
            Map<String, Object> blank = new LinkedHashMap<>();
            blank.put("line", line);
            blank.put("number", "");
            blank.put("statusText", "未配置");
            blank.put("registered", false);
            blank.put("authUser", "");
            blank.put("password", "");
            blank.put("registrar", "");
            blank.put("registrarPort", DEFAULT_SIP_PORT);
            blank.put("proxy", "");
            blank.put("proxyPort", DEFAULT_SIP_PORT);
            result.add(blank);
        }
        return result;
    }

    /** 一条线路的可编辑字段 */
    private Map<String, Object> lineRow(DeviceData data, String prefix, String profilePrefix, int line) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", prefix);
        out.put("line", line);
        String number = BusinessSnapshotService.cleanSipNumber(
                orElse(data.value(prefix + "DirectoryNumber"),
                        orElse(data.value(prefix + "SIP.URI"),
                                orElse(data.value(prefix + "SIP.AuthUserName"),
                                        orElse(vendorLeafValue(data, prefix, "uri"),
                                                vendorLeafValue(data, prefix, "authusername"))))));
        out.put("number", number);
        String status = orElse(data.value(prefix + "Status"), data.value(prefix + "SIPRegisterStatus"));
        status = orElse(status, data.value(prefix + "RegisterStatus"));
        out.put("statusText", BusinessSnapshotService.sipStatusText(status));
        out.put("registered", BusinessSnapshotService.isSipRegistered(status));
        // 鉴权账号可能带 @域，展示时脱掉 URI 壳只留用户名
        out.put("authUser", BusinessSnapshotService.sanitizeSipUri(
                orElse(data.value(prefix + "SIP.AuthUserName"), data.value(prefix + "AuthUserName"))));
        out.put("password", orElse(data.value(prefix + "SIP.AuthPassword"),
                data.value(prefix + "AuthPassword")));
        out.put("registrar", serverValue(data, profilePrefix, prefix, REGISTRAR_LEAVES));
        out.put("registrarPort", orElse(serverValue(data, profilePrefix, prefix, REGISTRAR_PORT_LEAVES),
                DEFAULT_SIP_PORT));
        out.put("proxy", serverValue(data, profilePrefix, prefix, PROXY_LEAVES));
        out.put("proxyPort", orElse(serverValue(data, profilePrefix, prefix, PROXY_PORT_LEAVES),
                DEFAULT_SIP_PORT));
        return out;
    }

    /** 按路下发 SIP 配置 */
    public Map<String, Object> submit(String sn, Map<String, Object> body) {
        Map<String, Object> device = requireDevice(sn);
        String room = str(device.get("room_no"));
        String desc = str(device.get("remark"));
        DeviceData data = deviceData(sn);
        String root = BusinessPaths.detectRoot(data, str(device.get("root_node")));

        // 号码/账号支持工单变量（{room} 等），下发前先解析
        String number = WorklistVariables.resolve(str(body.get("number")), room, desc);
        if (number == null || number.isBlank()) {
            throw new BusinessException(400, "电话号码 / URI 不能为空");
        }
        Map<String, Object> resolvedBody = new LinkedHashMap<>(body);
        if (resolvedBody.get("authUser") != null) {
            resolvedBody.put("authUser",
                    WorklistVariables.resolve(str(resolvedBody.get("authUser")), room, desc));
        }
        if (resolvedBody.get("password") != null) {
            String rawPwd = str(resolvedBody.get("password"));
            if ("******".equals(rawPwd == null ? null : rawPwd.trim())) {
                // 前端回显的掩码密码：不下发，保持设备原密码不变
                resolvedBody.remove("password");
            } else {
                resolvedBody.put("password", WorklistVariables.resolve(rawPwd, room, desc, true));
            }
        }
        validatePortIfPresent(str(resolvedBody.get("registrarPort")), "注册服务器端口");
        validatePortIfPresent(str(resolvedBody.get("proxyPort")), "代理服务器端口");

        List<Integer> lines = normalizedLines(body.get("lines"));
        LoginUser u = UserContext.get();
        String operator = u != null && u.getUsername() != null && !u.getUsername().isBlank()
                ? u.getUsername() : str(body.get("username"));

        Map<Integer, LineSlot> slots = collectLineSlots(data, root);
        // 同一 VoiceProfile 的服务器参数只随第一路线下发一次，多路重复写同一路径会互相覆盖
        Set<String> appliedProfiles = new LinkedHashSet<>();
        List<Map<String, Object>> tasks = new ArrayList<>();
        List<Map<String, Object>> failures = new ArrayList<>();
        for (Integer line : lines) {
            LineSlot slot = slots.get(line);
            if (slot == null) {
                failures.add(failRow(line, "设备参数树中没有第 " + line + " 路语音线路，请先完成机型适配"));
                continue;
            }
            try {
                boolean writeProfileServer = appliedProfiles.add(slot.profilePrefix());
                List<Map<String, Object>> values =
                        valuesOf(data, slot.linePrefix(), slot.profilePrefix(), resolvedBody, number,
                                writeProfileServer);
                if (values.isEmpty()) {
                    failures.add(failRow(line, "设备参数树中没有可下发的语音参数节点，请先完成机型适配"));
                    continue;
                }
                long taskId = taskService.createTask(sn, "SetParameterValues",
                        Map.of("values", values),
                        operator == null || operator.isBlank() ? "console" : operator);
                Map<String, Object> ok = new LinkedHashMap<>();
                ok.put("line", line);
                ok.put("taskId", taskId);
                ok.put("status", "queued");
                tasks.add(ok);
            } catch (Exception e) {
                failures.add(failRow(line, e.getMessage()));
                Logs.warn(Logs.Module.CPE_PUSH, "SIP 下发受理失败", "sn", sn, "线路", line, "原因", e.getMessage());
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("lines", lines);
        result.put("submitted", tasks.size());
        result.put("failed", failures.size());
        result.put("tasks", tasks);
        result.put("failures", failures);
        return result;
    }

    /** 端口入参校验：填了就必须是 1-65535 的整数 */
    private static void validatePortIfPresent(String raw, String label) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        try {
            int port = Integer.parseInt(raw.trim());
            if (port < 1 || port > 65535) {
                throw new BusinessException(400, label + "必须在 1-65535 之间");
            }
        } catch (NumberFormatException e) {
            throw new BusinessException(400, label + "必须为有效整数");
        }
    }

    /** 业务字段 → 参数三元组；writeProfileServer=false 时跳过 VoiceProfile 层服务器参数 */
    private List<Map<String, Object>> valuesOf(DeviceData data, String prefix, String profilePrefix,
                                               Map<String, Object> body, String number,
                                               boolean writeProfileServer) {
        List<Map<String, Object>> out = new ArrayList<>();
        // 线路使能：布尔型参数发 1，字符串型发 Enabled（部分机型 Enable 是枚举）
        String enableLeaf = existingLeaf(data, prefix, "Enable");
        if (enableLeaf != null) {
            CpeParam ep = data.get(enableLeaf);
            String curVal = ep == null || ep.value() == null ? "" : ep.value().trim();
            boolean isBool = ep != null && ep.type() != null && ep.type().toLowerCase().contains("boolean")
                    || "0".equals(curVal) || "1".equals(curVal)
                    || "true".equalsIgnoreCase(curVal) || "false".equalsIgnoreCase(curVal);
            out.add(nv(enableLeaf, isBool ? "1" : "Enabled", isBool ? "boolean" : "string"));
        }
        // 纯号码（去 URI 壳）：DirectoryNumber / AuthUserName 用裸号，SIP.URI 可保留域名
        String bareUser = BusinessSnapshotService.cleanSipNumber(number);
        if (bareUser == null || bareUser.isBlank()) {
            bareUser = number.trim();
        }
        String uriLeaf = existingLeaf(data, prefix, "SIP.URI", "URI", "PhoneNumber");
        String dnLeaf = existingLeaf(data, prefix, "DirectoryNumber");
        if (uriLeaf != null) {
            String existingUri = data.value(uriLeaf);
            // 域名优先级：本次填的注册服务器 > 设备现有注册服务器 > 设备现有 URI 里的域
            String domain = orElse(str(body.get("registrar")),
                    orElse(serverValue(data, profilePrefix, prefix, REGISTRAR_LEAVES),
                            extractUriHost(existingUri)));
            String uriVal = number;
            String numLow = number.toLowerCase(Locale.ROOT);
            if (!(number.contains("@") || numLow.startsWith("sip:") || numLow.startsWith("<sip:")
                    || existingUri == null || existingUri.isBlank() || domain == null || domain.isBlank())) {
                String ex = existingUri.trim();
                String exLow = ex.toLowerCase(Locale.ROOT);
                if (exLow.startsWith("<sip:")) {
                    uriVal = "<sip:" + bareUser + "@" + domain + ">";
                } else if (exLow.startsWith("sip:")) {
                    uriVal = "sip:" + bareUser + "@" + domain;
                } else if (ex.contains("@")) {
                    uriVal = bareUser + "@" + domain;
                }
            }
            out.add(nv(uriLeaf, uriVal, "string"));
        }
        if (dnLeaf != null) {
            out.add(nv(dnLeaf, bareUser, "string"));
        }
        String authUser = text(str(body.get("authUser")), bareUser);
        putIfPresent(out, data, prefix, authUser, "string", "SIP.AuthUserName", "AuthUserName");
        putIfPresent(out, data, prefix, str(body.get("password")), "string", "SIP.AuthPassword", "AuthPassword");
        putServerParam(out, data, profilePrefix, prefix, writeProfileServer,
                str(body.get("registrar")), "string", REGISTRAR_LEAVES);
        putServerPort(out, data, profilePrefix, prefix, writeProfileServer,
                str(body.get("registrarPort")), REGISTRAR_PORT_LEAVES);
        putServerParam(out, data, profilePrefix, prefix, writeProfileServer,
                str(body.get("proxy")), "string", PROXY_LEAVES);
        putServerPort(out, data, profilePrefix, prefix, writeProfileServer,
                str(body.get("proxyPort")), PROXY_PORT_LEAVES);
        return out;
    }

    /** 从 URI 里取 host（剥 <sip:…> 壳、;参数、:端口） */
    private static String extractUriHost(String uri) {
        if (uri == null || uri.isBlank()) {
            return null;
        }
        String s = uri.trim();
        int lt = s.indexOf('<');
        if (lt >= 0) {
            int gt = s.indexOf('>', lt + 1);
            s = gt > lt ? s.substring(lt + 1, gt).trim() : s.substring(lt + 1).trim();
        }
        int at = s.indexOf('@');
        if (at < 0 || at >= s.length() - 1) {
            return null;
        }
        String host = s.substring(at + 1);
        int semi = host.indexOf(';');
        if (semi >= 0) {
            host = host.substring(0, semi);
        }
        int colon = host.indexOf(':');
        if (colon >= 0) {
            host = host.substring(0, colon);
        }
        return host.trim().isEmpty() ? null : host.trim();
    }

    /** 服务器参数只写 VoiceProfile 层（存在时），否则写 Line 层；writeProfileServer 控制去重 */
    private static void putServerParam(List<Map<String, Object>> out, DeviceData data,
                                       String profilePrefix, String linePrefix, boolean writeProfileServer,
                                       String value, String fallbackType, String... candidates) {
        if (value == null || value.isBlank()) {
            return;
        }
        String profileLeaf = existingLeaf(data, profilePrefix, candidates);
        if (profileLeaf != null) {
            if (writeProfileServer) {
                putIfPresent(out, data, profilePrefix, value, fallbackType, candidates);
            }
            return;
        }
        putIfPresent(out, data, linePrefix, value, fallbackType, candidates);
    }

    /** 服务器端口没填按默认值下发，类型 unsignedInt */
    private static void putServerPort(List<Map<String, Object>> out, DeviceData data,
                                      String profilePrefix, String linePrefix, boolean writeProfileServer,
                                      String value, String... candidates) {
        String effective = value == null || value.isBlank() ? DEFAULT_SIP_PORT : value;
        putServerParam(out, data, profilePrefix, linePrefix, writeProfileServer, effective,
                "unsignedInt", candidates);
    }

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

    /** 合并参数树：落库树打底，活跃会话的内存树覆盖 */
    private DeviceData deviceData(String sn) {
        DeviceData data = new DeviceData();
        try {
            data.loadAll(store.loadParams(sn));
        } catch (Exception ignore) {
        }
        CwmpSession session = cwmpService.findSessionBySn(sn);
        if (session != null && !session.isEnded()) {
            data.loadAll(session.getData().all());
        }
        return data;
    }

    /** 申报的语音路数 */
    private int declaredSipCount(String sn) {
        try {
            Object st = modelProfileService.adaptStatus(List.of(sn)).get(sn);
            if (!(st instanceof Map<?, ?> status)) {
                return 0;
            }
            Object text = status.get("capabilityText");
            if (text == null) {
                return 0;
            }
            Matcher m = DECLARED_SIP.matcher(String.valueOf(text));
            int max = 0;
            while (m.find()) {
                // group(1) 取数字部分；group() 含"路SIP"后缀 parseInt 必抛异常被吞
                max = Math.max(max, Integer.parseInt(m.group(1)));
            }
            return max;
        } catch (Exception e) {
            return 0;
        }
    }

    private List<Integer> normalizedLines(Object o) {
        if (!(o instanceof List<?> list) || list.isEmpty()) {
            return List.of(1);
        }
        LinkedHashSet<Integer> out = new LinkedHashSet<>();
        for (Object x : list) {
            try {
                int line = Integer.parseInt(String.valueOf(x));
                if (line > 0) {
                    out.add(line);
                }
            } catch (NumberFormatException ignore) {
            }
        }
        return out.isEmpty() ? List.of(1) : new ArrayList<>(out.stream().sorted().toList());
    }

    private static Map<String, Object> failRow(int line, String message) {
        Map<String, Object> fail = new LinkedHashMap<>();
        fail.put("line", line);
        fail.put("message", message);
        return fail;
    }

    /** prefix 下第一个真实存在的候选叶子全路径，都没有返回 null */
    private static String existingLeaf(DeviceData data, String prefix, String... candidates) {
        for (String c : candidates) {
            String path = prefix + c;
            if (data.has(path)) {
                return path;
            }
        }
        return null;
    }

    /** 按叶子名匹配厂商私有叶子，返回参数值（不是路径） */
    private static String vendorLeafValue(DeviceData data, String prefix, String nameLower) {
        for (String p : data.leaves(prefix)) {
            String leaf = p.substring(p.lastIndexOf('.') + 1);
            if (leaf.equalsIgnoreCase(nameLower)
                    || leaf.toLowerCase(Locale.ROOT).endsWith(nameLower.toLowerCase(Locale.ROOT))) {
                String v = data.value(p);
                if (v != null && !v.isBlank()) {
                    return v;
                }
            }
        }
        return null;
    }

    /** 服务器参数：VoiceProfile 层候选优先，Line 层兜底，最后扫厂商私有叶子 */
    private static String serverValue(DeviceData data, String profilePrefix, String linePrefix,
                                      String... candidates) {
        String v = firstValue(data, profilePrefix, candidates);
        if (v != null) {
            return v;
        }
        v = firstValue(data, linePrefix, candidates);
        if (v != null) {
            return v;
        }
        for (String c : candidates) {
            String key = c.toLowerCase(Locale.ROOT);
            String found = vendorLeafContains(data, profilePrefix, key);
            if (found == null) {
                found = vendorLeafContains(data, linePrefix, key);
            }
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** 叶子名包含关键字（如 RegistrarServer / X_CMCC_SIPRegistrarServer）时返回其值 */
    private static String vendorLeafContains(DeviceData data, String prefix, String keyword) {
        if (prefix == null) {
            return null;
        }
        for (String p : data.leaves(prefix)) {
            String leaf = p.substring(p.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
            if (!leaf.contains(keyword)) {
                continue;
            }
            // 服务器地址不能拿端口值顶替，端口也不能拿地址顶替
            if (keyword.contains("port") != leaf.contains("port")) {
                continue;
            }
            String v = data.value(p);
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    private static String firstValue(DeviceData data, String prefix, String... candidates) {
        for (String c : candidates) {
            String v = data.value(prefix + c);
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    /** 只在叶子存在且值非空时才写入下发清单；type 取参数树登记类型，缺失按 fallbackType */
    private static void putIfPresent(List<Map<String, Object>> out, DeviceData data,
                                     String prefix, String value, String fallbackType, String... candidates) {
        if (value == null || value.isBlank()) {
            return;
        }
        String leaf = existingLeaf(data, prefix, candidates);
        if (leaf != null) {
            CpeParam p = data.get(leaf);
            String type = p != null && p.type() != null && !p.type().isBlank() && !"any".equalsIgnoreCase(p.type())
                    ? p.type() : fallbackType;
            out.add(nv(leaf, value.trim(), type));
        }
    }

    private static Map<String, Object> nv(String name, String value, String type) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("value", value);
        m.put("type", type);
        return m;
    }

    private static String orElse(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c;
            }
        }
        return null;
    }

    private static String text(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return "";
    }

    private static String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
