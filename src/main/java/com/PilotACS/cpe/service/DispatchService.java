/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.PilotACS.common.security.LoginUser;
import com.PilotACS.common.security.UserContext;
import com.PilotACS.template.exec.IntentDeliveryService;
import com.PilotACS.template.service.ConfigTemplateService;
import com.PilotACS.worklist.service.WorklistVariables;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/** 前端下发 → 独立下发器（意图模板）或直接 SetParameterValues 任务，均不建工单 */
@Service
@RequiredArgsConstructor
public class DispatchService {

    private final CpeStore store;
    private final TaskService taskService;
    private final CwmpService cwmpService;
    private final ConfigTemplateService configTemplateService;
    private final IntentDeliveryService intentDeliveryService;

    private static final AtomicInteger TPL_SEQ = new AtomicInteger();

    /**
     * 意图下发器内部逐步骤 awaitTask，耗时较长；这里异步受理，HTTP 请求不被阻塞。
     * 有界队列 + AbortPolicy：积压过多直接拒绝受理并提示稍后再试，防止无限积压。
     */
    private final ExecutorService intentExecutor = new ThreadPoolExecutor(2, 4, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64), r -> {
        Thread t = new Thread(r, "console-intent-delivery-" + TPL_SEQ.incrementAndGet());
        t.setDaemon(true);
        return t;
    }, new ThreadPoolExecutor.AbortPolicy());

    @PreDestroy
    public void shutdown() {
        intentExecutor.shutdownNow();
    }

    public Map<String, Object> dispatch(Map<String, Object> req) {
        List<String> sns = snsOf(req.get("sns"));
        // 登录态优先，body 里的 username 兜底（内部调用场景）
        LoginUser loginUser = UserContext.get();
        String username = loginUser != null && loginUser.getUsername() != null && !loginUser.getUsername().isBlank()
                ? loginUser.getUsername() : str(req.get("username"));
        Map<String, Object> wifi = castMap(req.get("wifi"));
        List<Map<String, Object>> rawValues = plainValues(req.get("values"));

        // 模板只在受理时解析一次（fields 支持请求覆盖模板字段），循环内不重复查库
        Object tplIdObj = req.get("templateId");
        Long resolvedTplId = null;
        String tplCategory = null;
        LinkedHashMap<String, Object> tplBaseFields = null;
        boolean tplIncremental = false;
        String tplName = null;
        String tplResolveErr = null;
        if ((wifi == null || wifi.isEmpty()) && rawValues.isEmpty()
                && tplIdObj != null && !String.valueOf(tplIdObj).isBlank()) {
            try {
                resolvedTplId = longId(tplIdObj);
                Map<String, Object> view = configTemplateService.findView(resolvedTplId);
                if (view == null) {
                    tplResolveErr = "配置模板不存在: " + resolvedTplId;
                } else {
                    tplName = str(view.get("name"));
                    tplCategory = String.valueOf(view.get("category"));
                    tplBaseFields = new LinkedHashMap<>(configTemplateService.fieldsOf(resolvedTplId));
                    tplBaseFields.putAll(castMap(req.get("fields")));
                    tplIncremental = configTemplateService.incrementalOf(resolvedTplId);
                }
            } catch (Exception e) {
                tplResolveErr = e.getMessage();
            }
        }

        List<Map<String, Object>> rows = new ArrayList<>();
        int submitted = 0;
        int failed = 0;
        for (String sn : sns) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("sn", sn);
            try {
                long taskId;
                if (wifi != null && !wifi.isEmpty()) {
                    taskId = taskService.createTask(sn, "SetParameterValues",
                            Map.of("values", wifiValues(sn, wifi)), username);
                } else if (!rawValues.isEmpty()) {
                    // 裸参数下发：按设备参数树补齐缺失的 value_type
                    taskId = taskService.createTask(sn, "SetParameterValues",
                            Map.of("values", enrichValueTypes(sn, rawValues)), username);
                } else if (tplIdObj != null && !String.valueOf(tplIdObj).isBlank()) {
                    if (tplResolveErr != null) {
                        throw new IllegalArgumentException(tplResolveErr);
                    }
                    // 配置模板：走独立下发器（IntentDeliveryService），不建工单、不写 worklist 表。
                    // 工单只由手动新建工单入口产生并调度。
                    final Long tplId = resolvedTplId;
                    final String category = tplCategory;
                    final LinkedHashMap<String, Object> fields = tplBaseFields;
                    final boolean incremental = tplIncremental;
                    final String tplNameFinal = tplName;
                    final String op = username == null || username.isBlank() ? "console" : username;
                    try {
                        intentExecutor.submit(() -> {
                            try {
                                Map<String, Object> r = intentDeliveryService
                                        .deliver(sn, category, fields, incremental, op);
                                if (!Boolean.TRUE.equals(r.get("success"))) {
                                    Logs.warn(Logs.Module.CPE_PUSH, "配置模板独立下发失败", "sn", sn,
                                            "模板", tplNameFinal, "类别", category, "原因", r.get("error"));
                                }
                            } catch (Exception ex) {
                                Logs.warn(Logs.Module.CPE_PUSH, "配置模板独立下发异常", "sn", sn,
                                        "模板", tplNameFinal, "类别", category, "原因", ex.getMessage());
                            }
                        });
                    } catch (RejectedExecutionException ree) {
                        throw new IllegalStateException("模板下发队列繁忙，请稍后重试");
                    }
                    row.put("taskId", null);
                    row.put("status", "queued");
                    row.put("errorMsg", null);
                    submitted++;
                    rows.add(row);
                    continue;
                } else {
                    row.put("taskId", null);
                    row.put("status", "fail");
                    row.put("errorMsg", "无可下发内容");
                    failed++;
                    rows.add(row);
                    continue;
                }
                row.put("taskId", taskId);
                row.put("status", "queued");
                row.put("errorMsg", null);
                submitted++;
            } catch (Exception e) {
                row.put("taskId", null);
                row.put("status", "fail");
                row.put("errorMsg", e.getMessage());
                failed++;
                Logs.warn(Logs.Module.CPE_PUSH, "下发受理失败", "sn", sn, "原因", e.getMessage());
            }
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("submitted", submitted);
        out.put("failed", failed);
        out.put("rows", rows);
        return out;
    }

    /**
     * 类型推断用的合并参数树：存量树 + 活跃会话数据。
     * 会话里的值比落库新（刚探测完还没落库时尤其重要）。
     */
    private DeviceData mergedDeviceData(String sn) {
        DeviceData data = new DeviceData();
        data.loadAll(store.loadParams(sn));
        CwmpSession s = cwmpService.findSessionBySn(sn);
        if (s != null && !s.isEnded()) {
            data.loadAll(s.getData().all());
        }
        return data;
    }

    /** 裸参数补类型：优先沿用设备树上该参数的真实类型，认不出按 string */
    private List<Map<String, Object>> enrichValueTypes(String sn, List<Map<String, Object>> rawValues) {
        DeviceData data = mergedDeviceData(sn);
        List<Map<String, Object>> out = new ArrayList<>(rawValues.size());
        for (Map<String, Object> item : rawValues) {
            String name = str(item.get("name"));
            String val = item.get("value") == null ? "" : str(item.get("value"));
            String type = str(item.get("type"));
            if (type == null || type.isBlank()) {
                CpeParam p = name == null ? null : data.get(name);
                type = p != null && p.type() != null && !p.type().isBlank()
                        && !"any".equalsIgnoreCase(p.type()) ? p.type() : "string";
            }
            out.add(nv(name, val, type));
        }
        return out;
    }

    /** WiFi 业务字段拼成 SPV 值对 */
    public List<Map<String, Object>> wifiValues(String sn, Map<String, Object> wifi) {
        Map<String, Object> device = store.findDevice(sn);
        String room = device == null ? null : str(device.get("room_no"));
        String desc = device == null ? null : str(device.get("remark"));
        DeviceData data = mergedDeviceData(sn);
        String root = BusinessPaths.detectRoot(data, str(device.get("root_node")));
        // ssid/密码支持工单变量占位（${room} 等）；密码回显值 ****** 视为不修改密码
        String ssid = WorklistVariables.resolve(str(wifi.get("ssid")), room, desc);
        String rawPwd = str(wifi.get("password"));
        String password = rawPwd != null && "******".equals(rawPwd.trim())
                ? null : WorklistVariables.resolve(rawPwd, room, desc, true);
        String encryption = str(wifi.get("encryption"));
        Boolean enabled = wifi.get("enabled") == null ? null : Boolean.parseBoolean(str(wifi.get("enabled")));
        String band = str(wifi.get("band"));
        Integer instance = wifi.get("instance") == null ? null : Integer.parseInt(str(wifi.get("instance")));

        List<Map<String, Object>> out = new ArrayList<>();
        if (BusinessPaths.isTr181(root)) {
            int idx = instance == null ? findWifiInstance(data, band, 1) : instance;
            String ssidPath = "Device.WiFi.SSID." + idx + ".";
            String ap = findApForSsid(data, idx);
            if (ssid != null && data.has(ssidPath + "SSID")) {
                out.add(nv(ssidPath + "SSID", ssid, "string"));
            }
            if (enabled != null && data.has(ssidPath + "Enable")) {
                out.add(nv(ssidPath + "Enable", enabled ? "1" : "0", "boolean"));
            }
            if (ap != null) {
                String keyPath = data.has(ap + ".Security.KeyPassphrase")
                        ? ap + ".Security.KeyPassphrase" : ap + ".Security.PreSharedKey";
                if (password != null && data.has(keyPath)) {
                    out.add(nv(keyPath, password, "string"));
                }
                String modePath = ap + ".Security.ModeEnabled";
                if (encryption != null && data.has(modePath)) {
                    out.add(nv(modePath, tr181Mode(encryption), "string"));
                }
            }
        } else {
            int idx = instance == null ? findWifiInstance(data, band, 1) : instance;
            String prefix = wlanBase(data, idx);
            if (prefix == null) {
                throw new IllegalStateException("设备参数树中未发现 WLAN 配置节点，请先完成机型适配");
            }
            if (ssid != null && data.has(prefix + "SSID")) {
                out.add(nv(prefix + "SSID", ssid, "string"));
            }
            if (enabled != null && data.has(prefix + "Enable")) {
                out.add(nv(prefix + "Enable", enabled ? "1" : "0", "boolean"));
            }
            // 密码叶子按各厂商写法逐级尝试
            if (password != null && !password.isBlank()) {
                for (String k : new String[]{"PreSharedKey.1.KeyPassphrase", "KeyPassphrase",
                        "PreSharedKey.1.PreSharedKey", "PreSharedKey"}) {
                    if (data.has(prefix + k)) {
                        out.add(nv(prefix + k, password, "string"));
                        break;
                    }
                }
            }
            // 加密：BeaconType + 各厂商 WPA 系叶子成套下发，只改 WPAEncryptionModes 会造成状态不一致
            if (encryption != null && !encryption.isBlank()) {
                String encLow = encryption.trim().toLowerCase(Locale.ROOT);
                boolean openMode = "none".equals(encLow) || "open".equals(encLow) || "basic".equals(encLow);
                boolean wepMode = "wep".equals(encLow) || "wepencryption".equals(encLow);
                if (data.has(prefix + "BeaconType")) {
                    String cur = data.value(prefix + "BeaconType");
                    out.add(nv(prefix + "BeaconType", tr098Beacon(encryption, cur), "string"));
                }
                if (openMode) {
                    if (data.has(prefix + "BasicEncryptionModes")) {
                        out.add(nv(prefix + "BasicEncryptionModes", "None", "string"));
                    }
                    if (data.has(prefix + "BasicAuthenticationMode")) {
                        out.add(nv(prefix + "BasicAuthenticationMode", "None", "string"));
                    }
                } else if (wepMode) {
                    if (data.has(prefix + "BasicEncryptionModes")) {
                        out.add(nv(prefix + "BasicEncryptionModes", "WEPEncryption", "string"));
                    }
                } else {
                    String encMode = switch (encLow) {
                        case "aes", "aesencryption" -> "AESEncryption";
                        case "tkip", "tkipencryption" -> "TKIPEncryption";
                        default -> "TKIPandAESEncryption";
                    };
                    for (String m : new String[]{"X_HW_WPAand11iEncryptionModes",
                            "IEEE11iEncryptionModes", "WPAEncryptionModes"}) {
                        if (data.has(prefix + m)) {
                            out.add(nv(prefix + m, encMode, "string"));
                            break;
                        }
                    }
                    for (String a : new String[]{"X_HW_WPAand11iAuthenticationMode",
                            "IEEE11iAuthenticationMode", "WPAAuthenticationMode"}) {
                        if (data.has(prefix + a)) {
                            out.add(nv(prefix + a, "PSKAuthentication", "string"));
                            break;
                        }
                    }
                }
            }
        }
        if (out.isEmpty()) {
            throw new IllegalStateException("未能按机型参数树组装出可下发参数，请先完成机型适配");
        }
        return out;
    }

    /** TR-098 WLAN 配置对象前缀 */
    private String wlanBase(DeviceData data, int idx) {
        for (String seg : new String[]{"WLANConfiguration", "LANWLANConfiguration"}) {
            String marker = "." + seg + "." + idx + ".";
            for (String p : data.allPaths("")) {
                if (p.contains(marker)) {
                    return p.substring(0, p.indexOf(marker) + 1) + seg + "." + idx + ".";
                }
            }
        }
        return null;
    }

    /**
     * 按频段找 WLAN 实例号：TR-181 Radio→SSID 映射优先；
     * TR-098 用 RFBand（含各厂商私有叶子）/Standard 逐实例判；全是 2.4G 实例时明确报不支持 5G。
     */
    private int findWifiInstance(DeviceData data, String band, int def) {
        if (band == null || band.isBlank()) {
            return def;
        }
        boolean want5 = band.contains("5");
        for (String p : data.allPaths("Device.WiFi.Radio.")) {
            if (!p.endsWith(".OperatingFrequencyBand")) {
                continue;
            }
            String v = data.value(p);
            if (v != null && v.contains("5") == want5) {
                int radioIdx = instanceOf(p, "Radio.");
                int ssidIdx = findSsidForRadio(data, radioIdx);
                return ssidIdx > 0 ? ssidIdx : radioIdx;
            }
        }
        var pat = Pattern.compile("\\.LANDevice\\.(\\d+)\\.(?:LAN)?WLANConfiguration\\.(\\d+)\\.");
        List<Integer> allInst = new ArrayList<>();
        Map<Integer, Boolean> detectedBand = new LinkedHashMap<>();
        for (String p : data.allPaths("")) {
            var m = pat.matcher(p);
            if (!m.find()) {
                continue;
            }
            int inst = Integer.parseInt(m.group(2));
            if (!allInst.contains(inst)) {
                allInst.add(inst);
            }
            String v = data.value(p);
            if ((p.endsWith(".X_HW_RFBand") || p.endsWith(".X_CMCC_RFBand") || p.endsWith(".X_CT-COM_RFBand")
                    || p.endsWith(".X_CU_RFBand") || p.endsWith(".RFBand"))
                    && v != null && !v.isBlank()) {
                String low = v.trim().toLowerCase(Locale.ROOT);
                boolean is5 = low.contains("5g") || low.contains("5.8") || "1".equals(low);
                detectedBand.put(inst, is5);
                if (is5 == want5) {
                    return inst;
                }
            }
            if (!p.endsWith(".Standard") && !p.endsWith(".OperatingStandards")) {
                continue;
            }
            String std = v;
            if (std == null || std.isBlank()) {
                continue;
            }
            // ax/be 双频通用不分频段，不作 5G 判据；ac/a 才是实锤
            String s = std.toLowerCase(Locale.ROOT);
            boolean is5 = s.contains("ac") || s.contains("11a") || s.matches(".*(^|[ ,/])a($|[ ,/]).*");
            boolean is24 = s.contains("b") || s.contains("g");
            if (!is5 && !is24) {
                continue;
            }
            detectedBand.putIfAbsent(inst, is5);
            if (is5 == want5) {
                return inst;
            }
        }
        if (want5) {
            boolean allKnown24 = !allInst.isEmpty()
                    && allInst.stream().allMatch(i -> Boolean.FALSE.equals(detectedBand.get(i)));
            if (allKnown24) {
                throw new IllegalStateException("设备不支持 5.8G WiFi（仅检测到 2.4G 实例）");
            }
            if (allInst.contains(5)) {
                return 5;
            }
            if (allInst.size() > 1) {
                return allInst.get(1);
            }
        }
        return def;
    }

    /** TR-181 Radio → SSID 实例映射（LowerLayers 反查） */
    private int findSsidForRadio(DeviceData data, int radioInstance) {
        String suffix = "Radio." + radioInstance + ".";
        for (int i : data.instances("Device.WiFi.SSID.")) {
            String lower = data.value("Device.WiFi.SSID." + i + ".LowerLayers");
            if (lower == null) {
                continue;
            }
            for (String ref : lower.split(",")) {
                String r = ref.trim();
                if (!r.endsWith(".")) {
                    r = r + ".";
                }
                if (r.endsWith(suffix)) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** 从路径里取某一段后的实例号，如 …Radio.2. → 2 */
    private int instanceOf(String path, String segment) {
        int i = path.indexOf(segment);
        if (i < 0) {
            return 1;
        }
        int start = i + segment.length();
        int end = path.indexOf('.', start);
        try {
            return Integer.parseInt(end < 0 ? path.substring(start) : path.substring(start, end));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private String findApForSsid(DeviceData data, int ssidInstance) {
        String suffix = "SSID." + ssidInstance + ".";
        for (String p : data.allPaths("Device.WiFi.AccessPoint.")) {
            String ref = data.value(p);
            if (ref == null || !p.endsWith(".SSIDReference")) {
                continue;
            }
            // SSIDReference 可能不带结尾点，归一再比对
            String norm = ref.trim();
            if (!norm.endsWith(".")) {
                norm = norm + ".";
            }
            if (norm.endsWith(suffix)) {
                return p.substring(0, p.lastIndexOf('.'));
            }
        }
        return null;
    }

    /** TR-098 BeaconType 取值：兼顾设备现有写法（WPA/WPA2 分斜线与连字符两种） */
    private String tr098Beacon(String encryption, String currentBeacon) {
        String e = encryption == null ? "" : encryption.trim().toLowerCase(Locale.ROOT);
        return switch (e) {
            case "", "none", "open", "basic" -> currentBeacon != null && "None".equalsIgnoreCase(currentBeacon)
                    ? "None" : "Basic";
            case "wep", "wepencryption" -> "Basic";
            case "wpa" -> "WPA";
            case "wpa/wpa2", "wpawpa2", "wpaand11i" -> currentBeacon != null && currentBeacon.contains("/")
                    ? "WPA/WPA2" : "WPAand11i";
            default -> "11i";
        };
    }

    private String tr181Mode(String encryption) {
        String e = encryption == null ? "" : encryption.trim().toLowerCase();
        return switch (e) {
            case "", "none", "open" -> "None";
            case "wpa" -> "WPA-Personal";
            case "wpa2", "wpa2psk" -> "WPA2-Personal";
            case "wpa3" -> "WPA3-Personal";
            case "wpa/wpa2", "wpawpa2" -> "WPAWPA2-Personal";
            default -> "WPA2-Personal";
        };
    }

    private Map<String, Object> nv(String name, String value, String type) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("value", value);
        m.put("type", type);
        return m;
    }

    private List<Map<String, Object>> plainValues(Object o) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (o instanceof Map<?, ?> m) {
            // Map 形态不带类型，交给 enrichValueTypes 按参数树推断
            m.forEach((k, v) -> out.add(nv(String.valueOf(k), v == null ? "" : String.valueOf(v), null)));
        } else if (o instanceof List<?> list) {
            for (Object it : list) {
                if (it instanceof Map<?, ?> m) {
                    out.add(nv(str(m.get("name")),
                            m.get("value") == null ? "" : str(m.get("value")),
                            str(m.get("type"))));
                }
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private List<String> snsOf(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) {
            for (Object x : l) {
                out.add(String.valueOf(x));
            }
        } else if (o instanceof String s && !s.isBlank()) {
            for (String x : s.split(",")) {
                out.add(x.trim());
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> castMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private Long longId(Object o) {
        if (o instanceof Number n) {
            return n.longValue();
        }
        if (o == null || String.valueOf(o).isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            throw new BusinessException("模板 ID 非法: " + o);
        }
    }
}
