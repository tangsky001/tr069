/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.model.DeviceData;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 机型能力探测：实测网口数/网口速率/WIFI 频段/SIP 路数 */
@Component
public class CapabilityDetector {

    private static final Pattern LAN_IF_TR098 =
            Pattern.compile("\\.LANDevice\\.(\\d+)\\.LANEthernetInterface(?:Config)?\\.(\\d+)\\.");
    private static final Pattern LAN_IF_TR181 = Pattern.compile("\\.Ethernet\\.Interface\\.(\\d+)\\.");
    private static final Pattern WIFI_TR098 =
            Pattern.compile("\\.LANDevice\\.(\\d+)\\.(?:LAN)?WLANConfiguration\\.(\\d+)\\.");
    private static final Pattern WIFI_RADIO_TR181 = Pattern.compile("\\.WiFi\\.Radio\\.(\\d+)\\.");
    private static final Pattern SIP_LINE =
            Pattern.compile("\\.VoiceService\\.(\\d+)\\.VoiceProfile\\.(\\d+)\\.Line\\.(\\d+)\\.");
    /** WiFi 证据叶子白名单（频段读不出来时给前端反馈的采样范围，避免把密码类叶子带出来） */
    private static final Set<String> SAFE_WIFI_HINT_LEAVES = Set.of("standard", "operatingstandards",
            "supportedstandards", "channel", "possiblechannels", "frequencyband", "operatingfrequencyband",
            "supportedfrequencybands", "rfband", "x_hw_rfband", "x_cmcc_rfband", "x_ct-com_rfband",
            "x_cu_rfband", "wifiband", "wirelessmode", "wifimode", "ssid", "enable", "status");

    /** 实测能力 */
    public Map<String, Object> detect(DeviceData data, String root) {
        Map<String, Object> detected = new LinkedHashMap<>();
        detected.put("lanPortCount", detectLanPorts(data, root));
        int[] speedMeta = detectLanSpeedMeta(data, root);
        detected.put("lanSpeedMbps", speedMeta[0]);
        detected.put("lanSpeedAuto", speedMeta[1] == 1);
        detected.put("wifiBands", detectWifiBands(data, root));
        detected.put("sipCount", detectSipLines(data));
        return detected;
    }

    /** 申报网口数：统一走 LanPortCatalog 口径（TR-098 两套子树并集 / TR-181 排除上联） */
    private int detectLanPorts(DeviceData data, String root) {
        return LanPortCatalog.declaredCount(data, root);
    }

    /** 网口速率实测：MaxBitRate 各厂商写法 + CurrentBitRate/EthernetLinkStatus，顺带记录自协商证据 */
    private int[] detectLanSpeedMeta(DeviceData data, String root) {
        int max = 0;
        boolean sawAuto = false;
        for (String p : data.allPaths("")) {
            Matcher m181;
            boolean isTr098 = LAN_IF_TR098.matcher(p).find();
            m181 = isTr098 ? null : LAN_IF_TR181.matcher(p);
            String up;
            if (!isTr098 && (m181 == null || !m181.find()
                    || (up = data.value(p.substring(0, m181.end()) + "Upstream")) != null
                    && up.matches("(?i)1|true"))) {
                continue;
            }
            String leaf = p.substring(p.lastIndexOf('.') + 1);
            if (!leaf.equals("MaxBitRate") && !leaf.equals("X_HW_MaxBitRate")
                    && !leaf.equals("CurrentBitRate") && !leaf.equals("EthernetLinkStatus")) {
                continue;
            }
            String v = data.value(p);
            if (v == null || v.isBlank()) {
                continue;
            }
            if (v.trim().equalsIgnoreCase("Auto") || v.trim().toLowerCase().contains("auto")) {
                sawAuto = true;
            }
            max = Math.max(max, parseMbps(v));
        }
        return new int[]{max, sawAuto ? 1 : 0};
    }

    /** 口径换算为 Mbps */
    private int parseMbps(String v) {
        String up = v.trim().toUpperCase();
        try {
            Matcher g = Pattern.compile("([0-9.]+)\\s*G(BPS|BIT)?").matcher(up);
            if (g.find()) {
                return (int) Math.round(Double.parseDouble(g.group(1)) * 1000);
            }
            Matcher m = Pattern.compile("([0-9.]+)\\s*(K(BPS|BIT)?|MBPS|M(BIT)?)?").matcher(up);
            if (m.find()) {
                double n = Double.parseDouble(m.group(1));
                String unit = m.group(2);
                if (unit != null && unit.startsWith("K")) {
                    n /= 1000;
                }
                return (int) Math.round(n);
            }
        } catch (NumberFormatException ignore) {
        }
        return 0;
    }

    /** 实测 WIFI 频段 */
    private List<String> detectWifiBands(DeviceData data, String root) {
        Map<String, Set<String>> clear = new LinkedHashMap<>();
        Map<String, Set<String>> ambiguous = new LinkedHashMap<>();
        Set<String> radios = new LinkedHashSet<>();
        for (String p : data.allPaths("")) {
            String radio = wifiRadioId(p);
            if (radio == null) {
                continue;
            }
            radios.add(radio);
            String leaf = p.substring(p.lastIndexOf('.') + 1);
            String v = data.value(p);
            if (v == null || v.isBlank()) {
                continue;
            }
            if (leaf.endsWith("FrequencyBand") || leaf.endsWith("FrequencyBands")
                    || leaf.toLowerCase().endsWith("wifiband")) {
                String s = v.toLowerCase();
                if (s.contains("2.4") || (s.contains("2") && !s.contains("5"))) {
                    bands(clear, radio).add("2.4G");
                }
                if (s.contains("5")) {
                    bands(clear, radio).add("5G");
                }
            } else if (leaf.endsWith("RFBand")) {
                String s = v.trim().toLowerCase();
                if (s.startsWith("2.4") || "0".equals(s)) {
                    bands(clear, radio).add("2.4G");
                } else if (s.startsWith("5") || "1".equals(s)) {
                    bands(clear, radio).add("5G");
                }
            } else if (leaf.endsWith("Standard") || leaf.endsWith("Standards")
                    || leaf.equals("WirelessMode") || leaf.equals("WiFiMode")) {
                for (String raw : v.toLowerCase().split("[,;/、\\s]+")) {
                    parseStandard(raw, radio, clear, ambiguous);
                }
            } else if (leaf.equals("Channel")) {
                try {
                    int ch = Integer.parseInt(v.trim());
                    if (ch > 14) {
                        bands(clear, radio).add("5G");
                    } else if (ch >= 1) {
                        bands(clear, radio).add("2.4G");
                    }
                } catch (NumberFormatException ignore) {
                }
            } else if (leaf.equals("SSID")) {
                if (v.trim().toLowerCase().endsWith("5g")) {
                    bands(clear, radio).add("5G");
                }
            }
        }

        Set<String> physicalRadios = new LinkedHashSet<>();
        for (String r : radios) {
            if (r.startsWith("t181:")) {
                physicalRadios.add(r);
            }
        }
        int n = physicalRadios.size();
        Set<String> bands = new LinkedHashSet<>();
        clear.values().forEach(bands::addAll);
        boolean has2 = bands.contains("2.4G");
        boolean has5 = bands.contains("5G");
        // 模糊证据（ax/n/be 双频通用）只在 TR-181 双射频机型上按对侧证据归并，
        // 单射频/其它口径不下结论，避免把双频报成单频
        for (Map.Entry<String, Set<String>> e : ambiguous.entrySet()) {
            if (clear.containsKey(e.getKey()) || !e.getKey().startsWith("t181:")) {
                continue;
            }
            if (has2 && !has5 && n >= 2) {
                bands.add("5G");
                has5 = true;
            } else if (has5 && !has2 && n >= 2) {
                bands.add("2.4G");
                has2 = true;
            }
        }
        return new ArrayList<>(bands);
    }

    private Set<String> bands(Map<String, Set<String>> map, String radio) {
        return map.computeIfAbsent(radio, k -> new LinkedHashSet<>());
    }

    /** 解析 802.11 标准 token，收集频段证据 */
    private void parseStandard(String token, String radio,
                               Map<String, Set<String>> clear, Map<String, Set<String>> ambiguous) {
        String t = token.replace("802.11", "").trim().toLowerCase();
        // auto/mixed 等含混 token 不作频段证据（"auto" 里的 a 不是 5G 证据）
        if (t.isEmpty() || "auto".equals(t) || "mixed".equals(t)
                || "none".equals(t) || "off".equals(t) || "disabled".equals(t)) {
            return;
        }
        boolean fuzzy = false;
        for (int i = 0; i < t.length(); ) {
            if (t.startsWith("ax", i)) {
                fuzzy = true;
                i += 2;
            } else if (t.startsWith("be", i)) {
                fuzzy = true;
                i += 2;
            } else if (t.startsWith("ac", i)) {
                bands(clear, radio).add("5G");
                i += 2;
            } else {
                switch (t.charAt(i)) {
                    case 'b', 'g', 'd' -> bands(clear, radio).add("2.4G");
                    case 'a' -> bands(clear, radio).add("5G");
                    case 'n' -> fuzzy = true;
                    default -> {
                    }
                }
                i++;
            }
        }
        if (fuzzy) {
            bands(ambiguous, radio).add("2.4G");
            bands(ambiguous, radio).add("5G");
        }
    }

    /** 参数路径所属的射频实例标识 */
    private String wifiRadioId(String path) {
        if (path.contains("NeighborAP")) {
            return null;
        }
        Matcher m = WIFI_TR098.matcher(path);
        if (m.find()) {
            return "t98:" + m.group(1) + '.' + m.group(2);
        }
        m = WIFI_RADIO_TR181.matcher(path);
        if (m.find()) {
            return "t181:" + m.group(1);
        }
        if (BusinessPaths.wifiHintPath(path)) {
            int cut = path.lastIndexOf('.');
            return "x:" + (cut > 0 ? path.substring(0, cut) : path);
        }
        return null;
    }

    private int detectSipLines(DeviceData data) {
        Set<String> lines = new LinkedHashSet<>();
        for (String p : data.allPaths("")) {
            Matcher m = SIP_LINE.matcher(p);
            if (m.find()) {
                lines.add(m.group(1) + '.' + m.group(2) + '.' + m.group(3));
            }
        }
        return lines.size();
    }

    /** 实测 vs 申报 逐项比对。 */
    public Map<String, Object> check(Map<String, Object> declared, Map<String, Object> detected,
                                     DeviceData data, String root) {
        List<Map<String, Object>> checks = new ArrayList<>();
        List<Map<String, Object>> probes = new ArrayList<>();
        List<String> reasons = new ArrayList<>();

        int dLan = num(detected.get("lanPortCount"));
        int dSpeed = num(detected.get("lanSpeedMbps"));
        int dSip = num(detected.get("sipCount"));
        List<String> dBands = (List<String>) detected.getOrDefault("wifiBands", List.of());

        Integer lanPorts = intOf(declared.get("lanPorts"));
        if (lanPorts != null) {
            addCheck(checks, reasons, "网口数量", String.valueOf(dLan), dLan >= lanPorts,
                    lanPorts + " 口");
        }
        // 网口速率（申报口径如 10/100 或 10/100/1000，取最大值比对；申报自动不强制比对）
        boolean lanSpeedAuto = Boolean.TRUE.equals(detected.get("lanSpeedAuto"));
        String lanSpeed = str(declared.get("lanSpeed"));
        if (lanSpeed != null && !lanSpeed.isBlank()) {
            if (lanSpeed.contains("自动") || "auto".equalsIgnoreCase(lanSpeed.trim())) {
                addSkip(checks, "网口速率", "申报自动，不强制比对");
            } else {
                int declaredMax = maxNum(lanSpeed);
                if (dSpeed == 0 && lanSpeedAuto) {
                    addCheck(checks, reasons, "网口速率", "自动协商(Auto)", true, speedText(declaredMax));
                } else if (dSpeed == 0) {
                    addCheck(checks, reasons, "网口速率", "未采集到速率", false, speedText(declaredMax));
                } else {
                    addCheck(checks, reasons, "网口速率", speedText(dSpeed), dSpeed >= declaredMax,
                            speedText(declaredMax));
                }
            }
        }
        String wifiSpec = str(declared.get("wifiSpec"));
        if (wifiSpec != null && !wifiSpec.isBlank()) {
            Set<String> declaredBands = bandsOf(wifiSpec);
            String actual = dBands.isEmpty() ? "无" : String.join("+", dBands);
            if (declaredBands.isEmpty()) {
                addSkip(checks, "WIFI 频段", "申报无，不比对");
            } else {
                List<String> missing = declaredBands.stream().filter(b -> !dBands.contains(b)).toList();
                addCheck(checks, reasons, "WIFI 频段", actual, missing.isEmpty(),
                        String.join("+", declaredBands));
                if (!missing.isEmpty() && dBands.isEmpty()) {
                    List<String> hints = findWifiHintPaths(data, 5);
                    if (!hints.isEmpty()) {
                        reasons.add("WIFI 频段：设备参数树里有 WiFi 相关节点但读不出频段（"
                                + String.join("；", hints) + "），请重新测试；仍为空请把参数名反馈给开发补判据");
                    }
                }
            }
        }
        String sipStr = str(declared.get("sipCount"));
        if (sipStr != null && !sipStr.isBlank()) {
            boolean none = sipStr.contains("无");
            Integer sipCount = none ? null : intOf(sipStr);
            if (none) {
                addSkip(checks, "SIP 路数", "申报无，不比对");
            } else if (sipCount != null) {
                addCheck(checks, reasons, "SIP 路数", String.valueOf(dSip), dSip >= sipCount,
                        sipCount + " 路");
            }
        }

        // 探测路径：优先本数据模型根下的实例，本根没有时用另一根兜底（TR-098/TR-181 模板混采场景）
        String lanProbePath = findProbePath(data,
                BusinessPaths.isTr181(root) ? LAN_IF_TR181 : LAN_IF_TR098, root);
        if (lanProbePath == null) {
            lanProbePath = findProbePath(data,
                    BusinessPaths.isTr181(root) ? LAN_IF_TR098 : LAN_IF_TR181, root);
        }
        addProbe(probes, "lanPortCount", lanProbePath, String.valueOf(dLan));
        addProbe(probes, "lanSpeedMbps", findNamed(data, "MaxBitRate"), String.valueOf(dSpeed));
        addProbe(probes, "wifiBands", findNamed(data,
                "OperatingFrequencyBand", "RFBand", "OperatingStandards", "Standard",
                "FrequencyBand", "WiFiBand"),
                String.join("+", dBands));
        addProbe(probes, "sipCount", findProbePath(data, SIP_LINE, root), String.valueOf(dSip));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("checks", checks);
        out.put("probes", probes);
        out.put("reasons", reasons);
        out.put("detected", detected);
        out.put("supported", reasons.isEmpty());
        return out;
    }

    private void addCheck(List<Map<String, Object>> checks, List<String> reasons,
                          String label, String detectedText, boolean pass, String declaredText) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("label", label);
        c.put("checked", true);
        c.put("pass", pass);
        c.put("detail", "实测 " + detectedText + "，申报 " + declaredText);
        checks.add(c);
        if (!pass) {
            reasons.add(label + "不达标：实测 " + detectedText + "，低于申报 " + declaredText);
        }
    }

    /** 申报「无」的能力项占位 */
    private void addSkip(List<Map<String, Object>> checks, String label, String detail) {
        Map<String, Object> c = new LinkedHashMap<>();
        c.put("label", label);
        c.put("checked", false);
        c.put("pass", false);
        c.put("detail", detail);
        checks.add(c);
    }

    private void addProbe(List<Map<String, Object>> probes, String capability,
                          String path, String value) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("capability", capability);
        p.put("path", path);
        p.put("value", value);
        p.put("failed", path == null);
        p.put("status", path == null ? "miss" : "ok");
        probes.add(p);
    }

    /** 找匹配实例模式的代表参数路径 */
    private String findProbePath(DeviceData data, Pattern pat, String root) {
        for (String p : new TreeMap<>(data.all()).keySet()) {
            if (pat.matcher(p).find()) {
                return p;
            }
        }
        return null;
    }

    private String findNamed(DeviceData data, String... names) {
        for (String n : names) {
            for (String p : data.allPaths("")) {
                if (p.endsWith("." + n) && data.value(p) != null) {
                    return p;
                }
            }
        }
        return null;
    }

    /** WiFi 相关节点采样（诊断用）：只采白名单叶子，避免把密码类叶子带出来 */
    private List<String> findWifiHintPaths(DeviceData data, int limit) {
        List<String> out = new ArrayList<>();
        List<String> raw = new ArrayList<>();
        for (String p : data.allPaths("")) {
            if (p.endsWith(".") || !BusinessPaths.wifiHintPath(p)
                    || com.PilotACS.cpe.store.CpeStore.isSecretLeaf(p)) {
                continue;
            }
            String lower = p.toLowerCase(java.util.Locale.ROOT);
            boolean noise = lower.contains("wmmparameter") || lower.contains("associateddevice")
                    || lower.contains("stats.") || lower.contains("blocked");
            if (noise) {
                continue;
            }
            int dot = lower.lastIndexOf('.');
            String leafLower = dot < 0 ? lower : lower.substring(dot + 1);
            boolean safeLeaf = SAFE_WIFI_HINT_LEAVES.contains(leafLower)
                    || leafLower.endsWith("rfband") || leafLower.endsWith("frequencyband")
                    || leafLower.endsWith("standard") || leafLower.endsWith("standards");
            if (!safeLeaf) {
                continue;
            }
            String v = data.value(p);
            if (v != null && !v.isBlank()) {
                v = v.trim();
                out.add(p + " = " + (v.length() > 40 ? v.substring(0, 40) + "…" : v));
                if (out.size() >= limit) {
                    return out;
                }
            } else {
                raw.add(p + " = (无值)");
            }
        }
        if (out.isEmpty()) {
            return raw.subList(0, Math.min(raw.size(), limit));
        }
        return out;
    }

    /** 树里是否有 WiFi 相关节点 */
    public boolean hasWifiNodes(DeviceData data) {
        for (String p : data.allPaths("")) {
            if (!p.endsWith(".") && BusinessPaths.wifiHintPath(p)) {
                return true;
            }
        }
        return false;
    }

    /** 频段文案 → 频段集合 */
    private Set<String> bandsOf(String spec) {
        Set<String> out = new LinkedHashSet<>();
        String s = spec.toLowerCase();
        if (s.contains("无") || s.contains("none")) {
            return out;
        }
        for (String token : s.split("[+/、,，\\s]+")) {
            if (token.isEmpty()) {
                continue;
            }
            if (token.contains("2.4")) {
                out.add("2.4G");
            }
            if (token.contains("5")) {
                out.add("5G");
            }
        }
        if (s.contains("单频")) {
            out.add("2.4G");
        }
        if (s.contains("双频")) {
            out.add("2.4G");
            out.add("5G");
        }
        if (out.isEmpty()) {
            out.add(s.toUpperCase());
        }
        return out;
    }

    public String speedText(int mbps) {
        return switch (mbps) {
            case 0 -> "未知";
            case 100 -> "百兆";
            case 1000 -> "千兆";
            case 2500 -> "2.5G";
            case 10000 -> "万兆";
            default -> mbps + "M";
        };
    }

    private int num(Object o) {
        return o instanceof Number n ? n.intValue() : 0;
    }

    private Integer intOf(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private int maxNum(String s) {
        Matcher m = Pattern.compile("(\\d+)").matcher(s);
        int max = 0;
        while (m.find()) {
            max = Math.max(max, Integer.parseInt(m.group(1)));
        }
        return max;
    }
}
