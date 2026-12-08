package com.PilotACS.cpe.service;

import com.PilotACS.cpe.util.BatchSnUtils;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.PilotACS.common.security.LoginUser;
import com.PilotACS.common.security.UserContext;
import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.template.exec.IntentDeliveryService;
import com.PilotACS.template.service.ConfigTemplateService;
import com.PilotACS.worklist.service.WorklistVariables;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/** 前端直连下发 → 合并 SQLite 机型参数树组装 SetParameterValues 或异步执行配置模板 */
@Service
@RequiredArgsConstructor
public class DispatchService {

    private static final int MAX_PENDING_TASKS = 2048;

    private final CpeStore store;
    private final TaskService taskService;
    private final ModelProfileService modelProfileService;
    private final CwmpService cwmpService;
    private final ConfigTemplateService configTemplateService;
    private final IntentDeliveryService intentDeliveryService;
    private final CpeProperties cpeProps;

    private final AtomicInteger pendingAndActive = new AtomicInteger();
    private volatile ExecutorService tplExecutor;
    private volatile Semaphore tplPermits;

    @PostConstruct
    void initExecutor() {
        ensureExecutor();
    }

    private synchronized void ensureExecutor() {
        if (tplExecutor != null && !tplExecutor.isShutdown()) {
            return;
        }
        int concurrency = CpeProperties.resolveDeliveryConcurrency(cpeProps, "DispatchService");
        tplPermits = new Semaphore(concurrency);
        tplExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("dispatch-template-", 1).factory());
    }

    private void submitTemplateTask(Runnable task) {
        ensureExecutor();
        if (pendingAndActive.incrementAndGet() > MAX_PENDING_TASKS) {
            pendingAndActive.decrementAndGet();
            throw new RejectedExecutionException("直连模板下发队列已满: " + MAX_PENDING_TASKS);
        }
        Semaphore permits = tplPermits;
        try {
            tplExecutor.execute(() -> {
                boolean acquired = false;
                try {
                    if (permits != null) {
                        permits.acquire();
                        acquired = true;
                    }
                    task.run();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    if (acquired && permits != null) {
                        permits.release();
                    }
                    pendingAndActive.decrementAndGet();
                }
            });
        } catch (RuntimeException e) {
            pendingAndActive.decrementAndGet();
            throw e;
        }
    }

    @PreDestroy
    public void shutdown() {
        if (tplExecutor != null) {
            tplExecutor.shutdownNow();
        }
    }

    public Map<String, Object> dispatch(Map<String, Object> req) {
        List<String> sns = snsOf(req.get("sns"));
        LoginUser loginUser = UserContext.get();
        String username = (loginUser != null && loginUser.getUsername() != null && !loginUser.getUsername().isBlank())
                ? loginUser.getUsername() : str(req.get("username"));
        Map<String, Object> wifi = castMap(req.get("wifi"));
        List<Map<String, Object>> rawValues = plainValues(req.get("values"));
        Object tplIdObj = req.get("templateId");

        // 模板只查询一次，避免批量下发 N 次查库
        Long resolvedTplId = null;
        String tplCategory = null;
        Map<String, Object> tplBaseFields = null;
        boolean tplIncremental = false;
        String tplResolveErr = null;
        if ((wifi == null || wifi.isEmpty()) && rawValues.isEmpty()
                && tplIdObj != null && !String.valueOf(tplIdObj).isBlank()) {
            try {
                resolvedTplId = Long.parseLong(String.valueOf(tplIdObj).trim());
                Map<String, Object> view = configTemplateService.findView(resolvedTplId);
                if (view == null) {
                    tplResolveErr = "配置模板不存在: " + resolvedTplId;
                } else {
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
                if (wifi != null && !wifi.isEmpty()) {
                    long taskId = taskService.createTask(sn, "SetParameterValues",
                            Map.of("values", wifiValues(sn, wifi)), username);
                    row.put("taskId", taskId);
                    row.put("status", "queued");
                    row.put("errorMsg", null);
                    submitted++;
                } else if (!rawValues.isEmpty()) {
                    long taskId = taskService.createTask(sn, "SetParameterValues",
                            Map.of("values", enrichValueTypes(sn, rawValues)), username);
                    row.put("taskId", taskId);
                    row.put("status", "queued");
                    row.put("errorMsg", null);
                    submitted++;
                } else if (tplIdObj != null && !String.valueOf(tplIdObj).isBlank()) {
                    if (tplResolveErr != null) {
                        throw new IllegalArgumentException(tplResolveErr);
                    }
                    final long tplId = resolvedTplId;
                    final String category = tplCategory;
                    final Map<String, Object> fields = new LinkedHashMap<>(tplBaseFields);
                    final boolean incremental = tplIncremental;
                    final String op = (username == null || username.isBlank()) ? "console" : username;
                    try {
                        submitTemplateTask(() -> {
                            try {
                                Map<String, Object> r = intentDeliveryService.deliver(sn, category, fields, incremental, op);
                                if (!Boolean.TRUE.equals(r.get("success"))) {
                                    Logs.warn(Logs.Module.CPE_PUSH, "直连模板下发失败", "sn", sn,
                                            "模板", tplId, "类别", category, "原因", r.get("error"));
                                }
                            } catch (Exception ex) {
                                Logs.warn(Logs.Module.CPE_PUSH, "直连模板下发异常", "sn", sn,
                                        "模板", tplId, "类别", category, "原因", ex.getMessage());
                            }
                        });
                    } catch (RejectedExecutionException ree) {
                        throw new IllegalStateException("直连模板下发队列繁忙，请稍后重试");
                    }
                    row.put("taskId", null);
                    row.put("status", "queued");
                    row.put("errorMsg", null);
                    submitted++;
                } else {
                    row.put("taskId", null);
                    row.put("status", "fail");
                    row.put("errorMsg", "无可下发内容");
                    failed++;
                    rows.add(row);
                    continue;
                }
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

    private DeviceData mergedDeviceData(String sn) {
        DeviceData data = new DeviceData();
        Map<String, CpeParam> merged = modelProfileService.effectiveTree(sn);
        if (merged != null && !merged.isEmpty()) {
            data.loadAll(merged);
        } else {
            data.loadAll(store.loadParams(sn));
        }
        CwmpSession s = cwmpService.findSessionBySn(sn);
        if (s != null && !s.isEnded()) {
            data.loadAll(s.getData().all());
        }
        return data;
    }

    private List<Map<String, Object>> enrichValueTypes(String sn, List<Map<String, Object>> rawValues) {
        DeviceData data = mergedDeviceData(sn);
        List<Map<String, Object>> out = new ArrayList<>(rawValues.size());
        for (Map<String, Object> item : rawValues) {
            String name = str(item.get("name"));
            String val = item.get("value") == null ? "" : str(item.get("value"));
            String type = str(item.get("type"));
            if (type == null || type.isBlank()) {
                CpeParam p = name == null ? null : data.get(name);
                type = (p != null && p.type() != null && !p.type().isBlank() && !"any".equalsIgnoreCase(p.type()))
                        ? p.type() : "string";
            }
            out.add(nv(name, val, type));
        }
        return out;
    }

    /** WiFi 业务字段拼成 SPV 值对（优先合并 SQLite 已适配机型树） */
    public List<Map<String, Object>> wifiValues(String sn, Map<String, Object> wifi) {
        Map<String, Object> device = store.findDevice(sn);
        String room = device == null ? null : str(device.get("room_no"));
        String desc = device == null ? null : str(device.get("remark"));
        DeviceData data = mergedDeviceData(sn);
        String root = BusinessPaths.detectRoot(data, device == null ? null : str(device.get("root_node")));
        String ssid = WorklistVariables.resolve(str(wifi.get("ssid")), room, desc);
        String rawPwd = str(wifi.get("password"));
        String password = (rawPwd != null && "******".equals(rawPwd.trim()))
                ? null : WorklistVariables.resolve(rawPwd, room, desc, true);
        String encryption = str(wifi.get("encryption"));
        Boolean enabled = wifi.get("enabled") == null ? null : Boolean.parseBoolean(str(wifi.get("enabled")));
        String band = str(wifi.get("band"));
        Integer instance = parseWifiInstance(wifi.get("instance"));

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
            if (password != null && !password.isBlank()) {
                for (String k : new String[]{"PreSharedKey.1.KeyPassphrase", "KeyPassphrase",
                        "PreSharedKey.1.PreSharedKey", "PreSharedKey"}) {
                    if (data.has(prefix + k)) {
                        out.add(nv(prefix + k, password, "string"));
                        break;
                    }
                }
            }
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
                    for (String m : new String[]{"X_HW_WPAand11iEncryptionModes", "IEEE11iEncryptionModes", "WPAEncryptionModes"}) {
                        if (data.has(prefix + m)) {
                            out.add(nv(prefix + m, encMode, "string"));
                            break;
                        }
                    }
                    for (String a : new String[]{"X_HW_WPAand11iAuthenticationMode", "IEEE11iAuthenticationMode", "WPAAuthenticationMode"}) {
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

    private int findWifiInstance(DeviceData data, String band, int def) {
        if (band == null || band.isBlank()) {
            return def;
        }
        boolean want5 = band.contains("5");
        for (String p : data.allPaths("Device.WiFi.Radio.")) {
            if (p.endsWith(".OperatingFrequencyBand")) {
                String v = data.value(p);
                if (v != null && v.contains("5") == want5) {
                    int radioIdx = instanceOf(p, "Radio.");
                    int ssidIdx = findSsidForRadio(data, radioIdx);
                    return ssidIdx > 0 ? ssidIdx : radioIdx;
                }
            }
        }
        var pat = java.util.regex.Pattern.compile("\\.LANDevice\\.(\\d+)\\.(?:LAN)?WLANConfiguration\\.(\\d+)\\.");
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
            if (p.endsWith(".X_HW_RFBand") || p.endsWith(".X_CMCC_RFBand")
                    || p.endsWith(".X_CT-COM_RFBand") || p.endsWith(".X_CU_RFBand") || p.endsWith(".RFBand")) {
                String v = data.value(p);
                if (v != null && !v.isBlank()) {
                    String low = v.trim().toLowerCase(Locale.ROOT);
                    boolean is5 = low.contains("5g") || low.contains("5.8") || "1".equals(low);
                    detectedBand.put(inst, is5);
                    if (is5 == want5) {
                        return inst;
                    }
                }
            }
            if (p.endsWith(".Standard") || p.endsWith(".OperatingStandards")) {
                String std = data.value(p);
                if (std != null && !std.isBlank()) {
                    String s = std.toLowerCase(Locale.ROOT);
                    boolean is5 = s.contains("ac") || s.contains("11a") || s.matches(".*(^|[ ,/])a($|[ ,/]).*");
                    boolean is24 = s.contains("b") || s.contains("g");
                    if (is5 || is24) {
                        detectedBand.putIfAbsent(inst, is5);
                        if (is5 == want5) {
                            return inst;
                        }
                    }
                }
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

    private int findSsidForRadio(DeviceData data, int radioInstance) {
        String suffix = "Radio." + radioInstance + ".";
        for (int i : data.instances("Device.WiFi.SSID.")) {
            String lower = data.value("Device.WiFi.SSID." + i + ".LowerLayers");
            if (lower != null) {
                for (String ref : lower.split(",")) {
                    String r = ref.trim();
                    if (!r.endsWith(".")) {
                        r += ".";
                    }
                    if (r.endsWith(suffix)) {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    private String findApForSsid(DeviceData data, int ssidInstance) {
        String suffix = "SSID." + ssidInstance + ".";
        for (String p : data.allPaths("Device.WiFi.AccessPoint.")) {
            if (p.endsWith(".SSIDReference") && data.value(p) != null) {
                String ref = data.value(p).trim();
                if (!ref.endsWith(".")) {
                    ref += ".";
                }
                if (ref.endsWith(suffix)) {
                    return p.substring(0, p.lastIndexOf('.'));
                }
            }
        }
        return null;
    }

    private String tr098Beacon(String encryption, String currentBeacon) {
        String e = encryption == null ? "" : encryption.trim().toLowerCase(Locale.ROOT);
        String curUpper = currentBeacon == null ? "" : currentBeacon.trim().toUpperCase(Locale.ROOT);
        return switch (e) {
            case "", "none", "open", "basic" -> "NONE".equals(curUpper) ? "None" : "Basic";
            case "wep", "wepencryption" -> "Basic";
            case "wpa" -> "WPA";
            case "wpa/wpa2", "wpawpa2", "wpaand11i" -> curUpper.contains("/") ? "WPA/WPA2" : "WPAand11i";
            default -> (curUpper.contains("WPA2") && !curUpper.contains("11I")) ? "WPA2" : "11i";
        };
    }

    private String tr181Mode(String encryption) {
        String e = encryption == null ? "" : encryption.trim().toLowerCase(Locale.ROOT);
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

    private List<String> snsOf(Object o) {
        return BatchSnUtils.batchSns(o);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> castMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    public static Integer parseWifiInstance(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Number n) {
            int v = n.intValue();
            if (v <= 0) {
                throw new BusinessException(400, "WiFi 实例编号必须为正整数: " + raw);
            }
            return v;
        }
        String text = String.valueOf(raw).trim();
        if (text.isEmpty() || "auto".equalsIgnoreCase(text)) {
            return null;
        }
        try {
            int v = Integer.parseInt(text);
            if (v <= 0) {
                throw new BusinessException(400, "WiFi 实例编号必须为正整数: " + raw);
            }
            return v;
        } catch (NumberFormatException e) {
            throw new BusinessException(400, "WiFi 实例编号无效: " + raw);
        }
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
