/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 业务快照派生 */
@Service
public class BusinessSnapshotService {

    private static final ObjectMapper JSON = new ObjectMapper();

    public Map<String, Object> snapshot(Map<String, Object> deviceRow, Map<String, CpeParam> params,
                                        String collectStatus, String message) {
        DeviceData data = new DeviceData();
        data.loadAll(params);
        String root = BusinessPaths.detectRoot(data, null);
        return snapshot(deviceRow, data, root, collectStatus, message);
    }

    /** 快照序列化为 JSON（落库用）；失败返回 null */
    public String toJson(Map<String, Object> snap) {
        try {
            return JSON.writeValueAsString(snap);
        } catch (Exception e) {
            return null;
        }
    }

    /** 反序列化落库的快照 JSON（并自动补齐旧快照中缺失的 WAN 端口绑定文本） */
    @SuppressWarnings("unchecked")
    public Map<String, Object> readSnapshot(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> snap = JSON.readValue(json, Map.class);
            hydrateBindPorts(snap);
            hydrateClientStats(snap);
            return snap;
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static void hydrateBindPorts(Map<String, Object> snap) {
        if (snap == null || !(snap.get("wan") instanceof List<?> wans)) {
            return;
        }
        for (Object item : wans) {
            if (!(item instanceof Map<?, ?> rawMap)) {
                continue;
            }
            Map<String, Object> wan = (Map<String, Object>) rawMap;
            Object bp = wan.get("bindPorts");
            if (bp != null && !String.valueOf(bp).isBlank()) {
                continue;
            }
            if (wan.get("params") instanceof Map<?, ?> params) {
                String derived = extractWanBindPorts((Map<String, Object>) params);
                if (!derived.isEmpty()) {
                    wan.put("bindPorts", derived);
                }
            }
        }
    }

    /** 用台账最新时间覆盖快照时间（UpTime 严格按采集锚点外推，设备离线或已重启时停止外推） */
    public void refreshTimes(Map<String, Object> snapshot, Map<String, Object> deviceRow) {
        if (snapshot == null) {
            return;
        }
        Long bootMs = longOf(deviceRow.get("last_boot_ms"));
        Long informMs = longOf(deviceRow.get("last_inform_ms"));
        snapshot.put("registerTime", fmt(bootMs));
        snapshot.put("lastContactTime", fmt(informMs));
        boolean online = "online".equals(deviceRow.get("status"));
        Long capturedMs = longOf(snapshot.get("upTimeCapturedAtMs"));
        if (capturedMs == null) {
            capturedMs = informMs;
        }
        if (online && capturedMs != null && snapshot.get("upTimeSeconds") instanceof Number n) {
            if (bootMs == null || capturedMs >= bootMs) {
                long up = n.longValue() + Math.max(0, (System.currentTimeMillis() - capturedMs) / 1000);
                snapshot.put("uptimeText", uptimeText(String.valueOf(up)));
            }
        }
    }

    public Map<String, Object> snapshot(Map<String, Object> deviceRow, DeviceData data, String root,
                                        String collectStatus, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        String sn = str(deviceRow.get("sn"));
        String oui = str(deviceRow.get("oui"));
        out.put("title", (oui == null || oui.isBlank() ? "" : oui + "-") + sn);
        out.put("mac", deviceMac(data, root));
        out.put("ip", firstValue(data, "ExternalIPAddress"));
        out.put("ponType", ponType(data));
        out.put("opticText", opticText(data));
        String upTimePath = root + "DeviceInfo.UpTime";
        String upTime = data.value(upTimePath);
        if (upTime == null || upTime.isBlank()) {
            upTimePath = firstPathWithValue(data, "DeviceInfo.UpTime");
            upTime = upTimePath == null ? null : data.value(upTimePath);
        }
        if (upTime == null || upTime.isBlank()) {
            upTimePath = firstPathWithValue(data, "UpTime");
            upTime = upTimePath == null ? null : data.value(upTimePath);
        }
        out.put("uptimeText", uptimeText(upTime));
        out.put("upTimeSeconds", secondsOf(upTime));
        CpeParam upParam = upTimePath == null ? null : data.get(upTimePath);
        long capturedAt = (upParam != null && upParam.ts() > 0) ? upParam.ts() : System.currentTimeMillis();
        out.put("upTimeCapturedAtMs", upTime == null || upTime.isBlank() ? null : capturedAt);
        Long bootMs = longOf(deviceRow.get("last_boot_ms"));
        out.put("registerTime", fmt(bootMs));
        out.put("lastContactTime", fmt(longOf(deviceRow.get("last_inform_ms"))));
        out.put("collectStatus", collectStatus == null ? "success" : collectStatus);
        out.put("message", message);

        out.put("wan", wanList(data, root));
        List<Map<String, Object>> lan = lanList(data, root);
        out.put("lan", lan);
        Map<String, Object> lanConfig = lanHostConfig(data, root);
        if (!lanConfig.isEmpty()) {
            out.put("lanConfig", lanConfig);
        }
        HostParseResult hostResult = parseHosts(data, root);
        List<Map<String, Object>> wifi = wifiList(data, root, hostResult.wifiCountBySsid);
        out.put("wifi", wifi);
        out.put("hosts", hostResult.hosts);
        out.put("clientStats", buildClientStats(lan, wifi, hostResult.wifiHostTotal,
                hostResult.lanHostTotal, hostResult.tableAvailable));
        out.put("sip", sipList(data, root));
        return out;
    }

    private static final String[] WAN_LINK_CONFIG_OBJECTS = {
            "X_CT-COM_WANGponLinkConfig", "X_CT-COM_WANEponLinkConfig",
            "X_CU-COM_WANGponLinkConfig", "X_CU-COM_WANEponLinkConfig",
            "X_CTC_WANGponLinkConfig", "X_CTC_WANEponLinkConfig",
            "X_CU_WANGponLinkConfig", "X_CU_WANEponLinkConfig",
            "X_CUC_WANGponLinkConfig", "X_CUC_WANEponLinkConfig",
            "X_ZTE-COM_WANGponLinkConfig", "X_ZTE-COM_WANEponLinkConfig",
            "X_CMCC_WANGponLinkConfig", "X_CMCC_WANEponLinkConfig",
            "WANGponLinkConfig", "WANEponLinkConfig", "WANEthernetLinkConfig", "WANDSLLinkConfig"
    };

    private static final String[] WAN_LINK_VLAN_LEAVES = {
            "VLANIDMark", "X_CT-COM_VLANIDMark", "X_CT-COM_VLAN",
            "X_CU-COM_VLANIDMark", "X_CU-COM_VLAN", "X_CU-COM_VLANID",
            "X_CTC_VLANIDMark", "X_CU_VLANIDMark", "X_CU_VLAN", "X_CU_VLANID",
            "X_CUC_VLANIDMark", "X_ZTE-COM_VLANID", "VLANID"
    };

    private List<Map<String, Object>> wanList(DeviceData data, String root) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int wanDev : data.instances(root + "WANDevice.")) {
            String connBase = root + "WANDevice." + wanDev + ".WANConnectionDevice.";
            for (int connDev : data.instances(connBase)) {
                String base = connBase + connDev + ".";
                for (String kind : List.of("WANIPConnection", "WANPPPConnection")) {
                    String obj = base + kind + ".";
                    for (int i : data.instances(obj)) {
                        String prefix = obj + i + ".";
                        String ctype = data.value(prefix + "ConnectionType");
                        String cstat = data.value(prefix + "ConnectionStatus");
                        if ((ctype == null || ctype.isBlank()) && (cstat == null || cstat.isBlank())) {
                            continue;
                        }
                        out.add(wanEntry(data, base, prefix, kind.equals("WANIPConnection") ? "IP" : "PPP", i));
                    }
                }
            }
        }
        return out;
    }

    private Map<String, Object> wanEntry(DeviceData data, String connDevBase, String prefix, String connMode, int instance) {
        Map<String, Object> out = new LinkedHashMap<>();
        String name = data.value(prefix + "Name");
        Map<String, Object> params = compactSubtreeParams(data, prefix);
        String serviceList = extractWanServiceList(data, prefix, params);
        String connType = orElse(data.value(prefix + "ConnectionType"), vendorParam(params, "connectiontype"));
        String addrType = orElse(data.value(prefix + "AddressingType"), vendorParam(params, "addresstype"));
        boolean bridge = (addrType != null && addrType.toLowerCase(java.util.Locale.ROOT).contains("bridge"))
                || (connType != null && connType.toLowerCase(java.util.Locale.ROOT).contains("bridge"));
        Boolean up = boolValue(data, prefix + "Enable", true);
        out.put("path", prefix);
        out.put("instance", instance);
        out.put("connMode", connMode);
        out.put("ipProtocol", orElse(ipProtocolOf(params), connType));
        out.put("addrType", addrType);
        out.put("up", up);
        out.put("bridge", bridge);
        out.put("healthy", bridge ? "bridge" : (Boolean.TRUE.equals(up) ? "ok" : "down"));
        out.put("statusText", data.value(prefix + "ConnectionStatus"));
        out.put("uptimeText", uptimeText(data.value(prefix + "Uptime")));
        out.put("natEnabled", boolValue(data, prefix + "NATEnabled", null));
        out.put("mtu", data.value(prefix + "MaxMTUSize"));
        out.put("title", orElse(name, orElse(serviceList, connMode + " " + instance)));
        out.put("service", orElse(serviceList, orElse(name, connMode)));
        out.put("bindPorts", extractWanBindPorts(params));
        out.put("vlanId", extractWanVlanId(data, connDevBase, params));
        out.put("params", params);
        return out;
    }

    private static final java.util.regex.Pattern BIND_LAN_PATH =
            java.util.regex.Pattern.compile("(?i)(?:lanethernetinterface(?:config)?|ethernet\\.interface)\\.(\\d+)\\.?$");
    private static final java.util.regex.Pattern BIND_SSID_PATH =
            java.util.regex.Pattern.compile("(?i)(?:(?:lan)?wlanconfiguration|wifi\\.ssid)\\.(\\d+)\\.?$");
    private static final java.util.regex.Pattern BIND_HW_LAN_KEY =
            java.util.regex.Pattern.compile("(?i)^x_hw_lanbind\\.lan(\\d+)enable$");
    private static final java.util.regex.Pattern BIND_HW_SSID_KEY =
            java.util.regex.Pattern.compile("(?i)^x_hw_lanbind\\.ssid(\\d+)enable$");
    private static final java.util.regex.Pattern BIND_SHORT_PORT =
            java.util.regex.Pattern.compile("(?i)^(lan|ssid)(\\d+)$");

    /** 提取 WAN 端口绑定文本（如 "LAN3, LAN4" / "LAN1, SSID1"），兼容三网 *LanInterface 与华为 X_HW_LANBIND */
    static String extractWanBindPorts(Map<String, Object> params) {
        if (params == null || params.isEmpty()) {
            return "";
        }
        java.util.Set<String> ports = new java.util.LinkedHashSet<>();
        java.util.TreeMap<Integer, String> hwLans = new java.util.TreeMap<>();
        java.util.TreeMap<Integer, String> hwSsids = new java.util.TreeMap<>();
        boolean hwPon = false;
        for (Map.Entry<String, Object> e : params.entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            if (k == null || v == null) {
                continue;
            }
            String low = k.toLowerCase(java.util.Locale.ROOT);
            if (!low.startsWith("x_hw_lanbind.") || !isTruthyVal(String.valueOf(v))) {
                continue;
            }
            java.util.regex.Matcher ml = BIND_HW_LAN_KEY.matcher(k);
            if (ml.matches()) {
                int idx = Integer.parseInt(ml.group(1));
                hwLans.put(idx, "LAN" + idx);
                continue;
            }
            java.util.regex.Matcher ms = BIND_HW_SSID_KEY.matcher(k);
            if (ms.matches()) {
                int idx = Integer.parseInt(ms.group(1));
                hwSsids.put(idx, "SSID" + idx);
                continue;
            }
            if (low.contains("pon") && low.endsWith("enable")) {
                hwPon = true;
            }
        }
        ports.addAll(hwLans.values());
        ports.addAll(hwSsids.values());
        if (hwPon) {
            ports.add("PON");
        }

        for (Map.Entry<String, Object> e : params.entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            if (k == null || v == null || k.contains(".")) {
                continue;
            }
            String low = k.toLowerCase(java.util.Locale.ROOT);
            if (low.contains("dhcp") || low.endsWith("enable") || low.endsWith("enabled") || low.contains("backup")) {
                continue;
            }
            if (!(low.endsWith("laninterface") || low.endsWith("laninterfacebind")
                    || low.endsWith("bindphyport") || low.endsWith("bindphyportinfo")
                    || low.endsWith("bindlanport"))) {
                continue;
            }
            String raw = String.valueOf(v).trim();
            if (raw.isEmpty() || "0".equals(raw) || "-1".equals(raw) || "none".equalsIgnoreCase(raw)) {
                continue;
            }
            for (String part : raw.split("[,;\\s]+")) {
                String token = part.trim();
                while (token.endsWith(".")) {
                    token = token.substring(0, token.length() - 1);
                }
                if (token.isEmpty()) {
                    continue;
                }
                java.util.regex.Matcher ml = BIND_LAN_PATH.matcher(token);
                if (ml.find()) {
                    ports.add("LAN" + ml.group(1));
                    continue;
                }
                java.util.regex.Matcher ms = BIND_SSID_PATH.matcher(token);
                if (ms.find()) {
                    ports.add("SSID" + ms.group(1));
                    continue;
                }
                java.util.regex.Matcher mp = BIND_SHORT_PORT.matcher(token);
                if (mp.matches()) {
                    ports.add(mp.group(1).toUpperCase(java.util.Locale.ROOT) + mp.group(2));
                    continue;
                }
                if (token.equalsIgnoreCase("PON") || token.toUpperCase(java.util.Locale.ROOT).contains("PONPORT")) {
                    ports.add("PON");
                } else {
                    ports.add(token);
                }
            }
        }
        return String.join(", ", ports);
    }

    private static boolean isTruthyVal(String raw) {
        if (raw == null) {
            return false;
        }
        String s = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return "1".equals(s) || "true".equals(s) || "yes".equals(s) || "on".equals(s) || "enabled".equals(s);
    }

    /** 提取 WAN VLAN ID：依次兼容连接层（CMCC/华为/联通/通用）与电信/联通 E8-C 链路层（*LinkConfig），严格排除组播/模式/开关/统计叶子 */
    private String extractWanVlanId(DeviceData data, String connDevBase, Map<String, Object> params) {
        String v = findSafeWanVlanParam(params, "vlanidmark");
        if (v == null) {
            v = findSafeWanVlanParam(params, "vlanid");
        }
        if (v == null) {
            for (Map.Entry<String, Object> e : params.entrySet()) {
                String rawKey = e.getKey();
                if (rawKey == null || rawKey.contains(".") || !isSafeWanVlanLeafName(rawKey)) {
                    continue;
                }
                String k = rawKey.toLowerCase(java.util.Locale.ROOT);
                if ((k.equals("x_hw_vlan") || k.equals("x_cu_vlan") || k.equals("x_cu-com_vlan")
                        || k.equals("x_cuc_vlan") || k.equals("x_ct-com_vlan") || k.equals("x_ctc_vlan")
                        || k.endsWith("vlanmuxid") || k.endsWith("vlan_id") || k.endsWith("vlanmark")
                        || k.endsWith("vlantag") || k.equals("vid") || k.endsWith("_vid") || k.endsWith("-vid")
                        || k.endsWith("vlan"))
                        && e.getValue() != null && !String.valueOf(e.getValue()).isBlank()) {
                    v = String.valueOf(e.getValue());
                    break;
                }
            }
        }
        if (v != null && !"-1".equals(v.trim())) {
            return v.trim();
        }
        if (connDevBase != null) {
            for (String linkObj : WAN_LINK_CONFIG_OBJECTS) {
                String linkPrefix = connDevBase + linkObj + ".";
                for (String leaf : WAN_LINK_VLAN_LEAVES) {
                    String lv = data.value(linkPrefix + leaf);
                    if (lv != null && !lv.isBlank() && !"-1".equals(lv.trim())) {
                        return lv.trim();
                    }
                }
            }
            for (String p : data.leaves(connDevBase)) {
                String rel = p.substring(connDevBase.length());
                int dot = rel.indexOf('.');
                if (dot <= 0 || rel.indexOf('.', dot + 1) >= 0) {
                    continue;
                }
                String obj = rel.substring(0, dot);
                String leaf = rel.substring(dot + 1);
                if (isSafeWanLinkOrVlanObject(obj) && isSafeWanVlanLeafName(leaf)) {
                    String lv = data.value(p);
                    if (lv != null && !lv.isBlank() && !"-1".equals(lv.trim())) {
                        return lv.trim();
                    }
                }
            }
            for (String leaf : WAN_LINK_VLAN_LEAVES) {
                String lv = data.value(connDevBase + leaf);
                if (lv != null && !lv.isBlank() && !"-1".equals(lv.trim())) {
                    return lv.trim();
                }
            }
            for (String p : data.leaves(connDevBase)) {
                String rel = p.substring(connDevBase.length());
                if (rel.indexOf('.') >= 0) {
                    continue;
                }
                if (isSafeWanVlanLeafName(rel)) {
                    String lv = data.value(p);
                    if (lv != null && !lv.isBlank() && !"-1".equals(lv.trim())) {
                        return lv.trim();
                    }
                }
            }
        }
        return null;
    }

    /** 判断 WANConnectionDevice 直接子对象名是否为安全的 WAN 链路/VLAN 配置对象（严格排除组播/IPTV/IGMP/语音/WiFi/LAN口/统计对象） */
    public static boolean isSafeWanLinkOrVlanObject(String objName) {
        if (objName == null || objName.isBlank() || objName.contains(".")) {
            return false;
        }
        String objLow = objName.toLowerCase(java.util.Locale.ROOT);
        if (!objLow.endsWith("linkconfig") && !objLow.endsWith("vlanconfig")) {
            return false;
        }
        if (objLow.replace("vlan", "").contains("lan")) {
            return false;
        }
        for (String forbid : new String[]{
                "multicast", "mcast", "iptv", "igmp", "voip", "voice", "sip",
                "wifi", "wlan", "ssid", "stats", "untag", "group", "policy",
                "rule", "map", "port", "bridge", "switch"}) {
            if (objLow.contains(forbid)) {
                return false;
            }
        }
        return true;
    }

    private static String findSafeWanVlanParam(Map<String, Object> params, String suffixLower) {
        for (Map.Entry<String, Object> e : params.entrySet()) {
            String rawKey = e.getKey();
            if (rawKey == null || rawKey.contains(".") || !isSafeWanVlanLeafName(rawKey)) {
                continue;
            }
            if (rawKey.toLowerCase(java.util.Locale.ROOT).endsWith(suffixLower)
                    && e.getValue() != null && !String.valueOf(e.getValue()).isBlank()) {
                return String.valueOf(e.getValue());
            }
        }
        return null;
    }

    private static boolean isSafeWanVlanLeafName(String leafName) {
        if (leafName == null || leafName.isBlank() || leafName.contains(".")) {
            return false;
        }
        String low = leafName.toLowerCase(java.util.Locale.ROOT);
        boolean isVidLeaf = low.equals("vid") || low.endsWith("_vid") || low.endsWith("-vid");
        if ((!low.contains("vlan") && !isVidLeaf) || low.replace("vlan", "").contains("lan")) {
            return false;
        }
        for (String forbid : new String[]{
                "multicast", "mcast", "iptv", "igmp", "mode", "enable", "disable",
                "prio", "802", "pbit", "cos", "bind", "untag", "status", "type",
                "stats", "list", "num", "count", "max", "min", "eth", "ssid", "port",
                "bridge", "switch", "trans", "policy", "range", "map", "group", "remark", "dscp", "rule"}) {
            if (low.contains(forbid)) {
                return false;
            }
        }
        return low.endsWith("vlan") || low.endsWith("vlanid") || low.endsWith("vlanidmark")
                || low.endsWith("vlan_id") || low.endsWith("vlanmuxid") || low.endsWith("vlanmark")
                || low.endsWith("vlantag") || isVidLeaf;
    }

    /** 精简业务快照内嵌参数表：剔除高频噪声子树（Stats/AssociatedDevice/WMM/NeighborAP/PortMapping/Codec）、空值与密码重复项，防止 MySQL 快照膨胀 */
    private static Map<String, Object> compactSubtreeParams(DeviceData data, String prefix) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (String p : data.leaves(prefix)) {
            String rel = p.substring(prefix.length());
            if (rel.isEmpty()
                    || rel.startsWith("Stats.") || rel.contains(".Stats.")
                    || rel.startsWith("AssociatedDevice.") || rel.contains(".AssociatedDevice.")
                    || rel.startsWith("WMMParameter.") || rel.contains(".WMMParameter.")
                    || rel.startsWith("NeighborAP.") || rel.contains(".NeighborAP.")
                    || rel.startsWith("PortMapping.") || rel.contains(".PortMapping.")
                    || rel.startsWith("PreSharedKey.") || rel.startsWith("WEPKey.")
                    || rel.startsWith("Codec.") || rel.startsWith("VoiceProcessing.")
                    || com.PilotACS.cpe.store.CpeStore.isSecretLeaf(p)) {
                continue;
            }
            String v = data.value(p);
            if (v != null && !v.isBlank()) {
                params.put(rel, sanitizeSipUri(v));
            }
        }
        return params;
    }

    /** 提取 WAN 主业务类型（优先标准/厂商主 ServiceList，严禁被华为扩展叶子 X_HW_ExServiceList 抢占） */
    private String extractWanServiceList(DeviceData data, String prefix, Map<String, Object> params) {
        for (String leaf : new String[]{
                "ServiceList", "X_CT-COM_ServiceList", "X_CMCC_ServiceList",
                "X_HW_SERVICELIST", "X_CTC_ServiceList", "X_CU-COM_ServiceList",
                "X_CU_ServiceList", "X_CUC_ServiceList", "X_UNICOM_ServiceList",
                "X_ZTE-COM_ServiceList", "X_CBN_ServiceList"}) {
            String v = data.value(prefix + leaf);
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        for (Map.Entry<String, Object> e : params.entrySet()) {
            String rawKey = e.getKey();
            if (rawKey == null || rawKey.contains(".")) {
                continue;
            }
            String k = rawKey.toLowerCase(java.util.Locale.ROOT);
            if (k.endsWith("servicelist") && !k.contains("exservice") && !k.contains("specialservice")
                    && e.getValue() != null && !String.valueOf(e.getValue()).isBlank()) {
                return String.valueOf(e.getValue()).trim();
            }
        }
        return null;
    }

    /** 在连接参数里找厂商自定义参数（键名后缀匹配，不区分大小写），取第一个非空值 */
    private String vendorParam(Map<String, Object> params, String suffix) {
        for (Map.Entry<String, Object> e : params.entrySet()) {
            String k = e.getKey().toLowerCase();
            if (k.endsWith(suffix) && e.getValue() != null && !String.valueOf(e.getValue()).isBlank()) {
                return String.valueOf(e.getValue());
            }
        }
        return null;
    }

    /** 地址协议类型：IPv4 / IPv6 / IPv4+IPv6（仅识别标准 IPMode 或实测地址，识别不出返回 null） */
    private static String ipProtocolOf(Map<String, Object> params) {
        String mode = firstIpMode(params);
        String declared = normalizeIpMode(mode);
        if (declared != null) {
            return declared;
        }
        boolean v4 = hasIpv4(params);
        boolean v6 = hasIpv6(params);
        if (v4 && v6) {
            return "IPv4+IPv6";
        }
        if (v4) {
            return "IPv4";
        }
        if (v6) {
            return "IPv6";
        }
        return null;
    }

    private static String firstIpMode(Map<String, Object> params) {
        for (Map.Entry<String, Object> e : params.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().toLowerCase(java.util.Locale.ROOT);
            if (!k.contains("ipmode") && !k.contains("ipprotocol") && !k.contains("ipversion")) {
                continue;
            }
            String val = e.getValue() == null ? "" : String.valueOf(e.getValue()).trim();
            if (!val.isEmpty()) {
                return val;
            }
        }
        return null;
    }

    private static String normalizeIpMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.trim();
        switch (v) {
            case "1" -> { return "IPv4"; }
            case "2" -> { return "IPv6"; }
            case "3" -> { return "IPv4+IPv6"; }
            default -> { }
        }
        String low = v.toLowerCase(java.util.Locale.ROOT);
        boolean v4 = low.contains("ipv4");
        boolean v6 = low.contains("ipv6");
        if ((v4 && v6) || low.contains("dual") || low.contains("both")) {
            return "IPv4+IPv6";
        }
        if (v6) {
            return "IPv6";
        }
        if (v4) {
            return "IPv4";
        }
        return null;
    }

    private static boolean hasIpv4(Map<String, Object> params) {
        for (Map.Entry<String, Object> e : params.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().toLowerCase(java.util.Locale.ROOT);
            if (!k.endsWith("externalipaddress") && !k.endsWith("ipaddress")) {
                continue;
            }
            String val = e.getValue() == null ? "" : String.valueOf(e.getValue()).trim();
            if (!val.isEmpty() && !"0.0.0.0".equals(val) && !val.contains(":")) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasIpv6(Map<String, Object> params) {
        for (Map.Entry<String, Object> e : params.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().toLowerCase(java.util.Locale.ROOT);
            if (!k.contains("ipv6")) {
                continue;
            }
            String val = e.getValue() == null ? "" : String.valueOf(e.getValue()).trim();
            if (val.isEmpty()) {
                continue;
            }
            if ((k.contains("status") || k.contains("connectionstatus"))
                    && ("connected".equalsIgnoreCase(val) || "up".equalsIgnoreCase(val))) {
                return true;
            }
            if ((k.contains("address") || k.contains("prefix")) && looksLikeIpv6(val)) {
                return true;
            }
        }
        return false;
    }

    private static boolean looksLikeIpv6(String val) {
        if (val == null || !val.contains(":") || "::".equals(val)) {
            return false;
        }
        String[] parts = val.split(":", -1);
        boolean mac = parts.length == 6;
        if (mac) {
            for (String p : parts) {
                if (!p.matches("[0-9a-fA-F]{2}")) {
                    mac = false;
                    break;
                }
            }
        }
        return !mac && (parts.length >= 3 || val.contains("::"));
    }

    /** LAN 口清单：统一走 LanPortCatalog（设备申报口径） */
    private List<Map<String, Object>> lanList(DeviceData data, String root) {
        return LanPortCatalog.enumerate(data, root);
    }

    /** LAN 局域网网关 IP / DHCP 配置快照（TR-098 LANHostConfigManagement / TR-181 DHCPv4.Server.Pool） */
    private Map<String, Object> lanHostConfig(DeviceData data, String root) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (BusinessPaths.isTr181(root)) {
            for (int pool : data.instances("Device.DHCPv4.Server.Pool.")) {
                String p = "Device.DHCPv4.Server.Pool." + pool + ".";
                putIfNonBlank(out, "dhcpEnable", boolValue(data, p + "Enable", null));
                putIfNonBlank(out, "dnsServers", data.value(p + "DNSServers"));
                putIfNonBlank(out, "leaseTime", data.value(p + "LeaseTime"));
                putIfNonBlank(out, "minAddress", data.value(p + "MinAddress"));
                putIfNonBlank(out, "maxAddress", data.value(p + "MaxAddress"));
                putIfNonBlank(out, "subnetMask", data.value(p + "SubnetMask"));
                putIfNonBlank(out, "ip", data.value(p + "IPRouters"));
                if (!out.isEmpty()) {
                    break;
                }
            }
            return out;
        }
        for (int lanDev : data.instances(root + "LANDevice.")) {
            String base = root + "LANDevice." + lanDev + ".LANHostConfigManagement.";
            String ip = orElse(data.value(base + "IPInterface.1.IPInterfaceIPAddress"), data.value(base + "IPRouters"));
            String mask = orElse(data.value(base + "IPInterface.1.IPInterfaceSubnetMask"), data.value(base + "SubnetMask"));
            Boolean dhcpEn = boolValue(data, base + "DHCPServerEnable", null);
            String dns = orElse(data.value(base + "DNSServers"), data.value(base + "X_HW_DNSList"));
            String lease = data.value(base + "DHCPLeaseTime");
            String minAddr = data.value(base + "MinAddress");
            String maxAddr = data.value(base + "MaxAddress");
            putIfNonBlank(out, "ip", ip);
            putIfNonBlank(out, "subnetMask", mask);
            putIfNonBlank(out, "dhcpEnable", dhcpEn);
            putIfNonBlank(out, "dnsServers", dns);
            putIfNonBlank(out, "leaseTime", lease);
            putIfNonBlank(out, "minAddress", minAddr);
            putIfNonBlank(out, "maxAddress", maxAddr);
            if (!out.isEmpty()) {
                break;
            }
        }
        return out;
    }

    private static void putIfNonBlank(Map<String, Object> out, String key, Object val) {
        if (val == null) {
            return;
        }
        if (val instanceof String s && s.isBlank()) {
            return;
        }
        out.put(key, val);
    }

    private List<Map<String, Object>> wifiList(DeviceData data, String root, Map<Integer, Integer> wifiHostBySsid) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (BusinessPaths.isTr181(root)) {
            String ssidBase = "Device.WiFi.SSID.";
            for (int i : data.instances(ssidBase)) {
                String ssidPath = ssidBase + i + ".";
                String apPath = findApForSsid(data, i);
                String radioBand = bandOfTr181(data, ssidPath);
                Boolean en = boolValue(data, ssidPath + "Enable", null);
                String st = data.value(ssidPath + "Status");
                boolean up = st != null && !st.isBlank() ? "Up".equalsIgnoreCase(st) : Boolean.TRUE.equals(en);
                String statusText = st != null && !st.isBlank() ? st : (up ? "Up" : "Down");
                String rawAssoc = orElse(apPath == null ? null : data.value(apPath + "AssociatedDeviceNumberOfEntries"),
                        data.value(ssidPath + "TotalAssociations"));
                out.add(wifiEntry(ssidPath, i,
                        data.value(ssidPath + "SSID"),
                        en,
                        up,
                        statusText,
                        radioBand,
                        apPath == null ? null : data.value(apPath + "Security.ModeEnabled"),
                        apPath == null ? null : orElse(data.value(apPath + "Security.KeyPassphrase"),
                                data.value(apPath + "Security.PreSharedKey")),
                        data,
                        null,
                        rawAssoc,
                        wifiHostBySsid.getOrDefault(i, 0)));
            }
            return out;
        }
        for (int lanDev : data.instances(root + "LANDevice.")) {
            String base = root + "LANDevice." + lanDev + ".LANWLANConfiguration.";
            java.util.List<Integer> ids = data.instances(base);
            if (ids.isEmpty()) {
                base = root + "LANDevice." + lanDev + ".WLANConfiguration.";
                ids = data.instances(base);
            }
            for (int i : ids) {
                String p = base + i + ".";
                String rfBand = orElse(data.value(p + "X_CMCC_RFBand"),
                        orElse(data.value(p + "X_HW_RFBand"),
                                orElse(data.value(p + "X_CT-COM_RFBand"),
                                        orElse(data.value(p + "X_CU-COM_RFBand"),
                                                orElse(data.value(p + "X_CTC_RFBand"),
                                                        orElse(data.value(p + "X_CU_RFBand"),
                                                                orElse(data.value(p + "RFBand"), data.value(p + "OperatingFrequencyBand"))))))));
                String band = bandOfRfBand(rfBand);
                if (band == null) {
                    band = bandOfChannel(data.value(p + "Channel"));
                }
                if (band == null) {
                    band = bandOfTr098(orElse(data.value(p + "Standard"), data.value(p + "OperatingStandards")));
                }
                String beacon = data.value(p + "BeaconType");
                String basicEnc = data.value(p + "BasicEncryptionModes");
                Boolean explicitEncrypted = null;
                if (beacon != null && !beacon.isBlank()) {
                    if ("None".equalsIgnoreCase(beacon.trim())) {
                        explicitEncrypted = false;
                    } else if ("Basic".equalsIgnoreCase(beacon.trim())) {
                        explicitEncrypted = basicEnc != null && !basicEnc.isBlank()
                                && !"None".equalsIgnoreCase(basicEnc.trim());
                    }
                }
                String encVal = orElse(data.value(p + "X_HW_WPAand11iEncryptionModes"),
                        orElse(data.value(p + "IEEE11iEncryptionModes"),
                                orElse(data.value(p + "WPAEncryptionModes"),
                                        Boolean.FALSE.equals(explicitEncrypted) ? "None" : data.value(p + "WEPKeyIndex"))));
                if (Boolean.FALSE.equals(explicitEncrypted)) {
                    encVal = "None";
                }
                String rawAssoc = orElse(data.value(p + "TotalAssociations"),
                        orElse(data.value(p + "X_HW_TotalAssociations"),
                                data.value(p + "AssociatedDeviceNumberOfEntries")));
                out.add(wifiEntry(p, i,
                        data.value(p + "SSID"),
                        boolValue(data, p + "Enable", null),
                        "Up".equalsIgnoreCase(data.value(p + "Status")),
                        data.value(p + "Status"),
                        band,
                        encVal,
                        orElse(data.value(p + "PreSharedKey.1.KeyPassphrase"),
                                orElse(data.value(p + "KeyPassphrase"),
                                        orElse(data.value(p + "PreSharedKey.1.PreSharedKey"),
                                                data.value(p + "PreSharedKey")))),
                        data,
                        explicitEncrypted,
                        rawAssoc,
                        wifiHostBySsid.getOrDefault(i, 0)));
            }
        }
        return out;
    }

    private Map<String, Object> wifiEntry(String path, int instance, String ssid, Boolean enabled,
                                          boolean up, String statusText, String band, String encryptionValue,
                                          String keyValue, DeviceData data, Boolean explicitEncrypted,
                                          String rawAssociations, int fallbackHostCount) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", path);
        out.put("instance", instance);
        out.put("band", band);
        out.put("enabled", Boolean.TRUE.equals(enabled));
        out.put("up", up);
        out.put("statusText", statusText);
        out.put("ssid", ssid);
        out.put("encryptionValue", encryptionValue);
        boolean encrypted = explicitEncrypted != null ? explicitEncrypted
                : (encryptionValue != null && !encryptionValue.isBlank()
                        && !"NONE".equalsIgnoreCase(encryptionValue.trim())
                        && !"Open".equalsIgnoreCase(encryptionValue.trim()));
        out.put("encrypted", encrypted);
        out.put("keyValue", keyValue);
        Map<String, Object> params = compactSubtreeParams(data, path);
        if (rawAssociations != null && !rawAssociations.isBlank() && !params.containsKey("TotalAssociations")) {
            params.put("TotalAssociations", rawAssociations.trim());
        }
        int assocCount = nonNegativeInt(rawAssociations);
        out.put("clientCount", Math.max(assocCount, Math.max(0, fallbackHostCount)));
        out.put("params", params);
        return out;
    }

    private static final int MAX_SNAPSHOT_HOSTS = 200;
    private static final long HOST_STALE_WINDOW_MS = 120_000L;
    private static final java.util.regex.Pattern HOST_SSID_REF =
            java.util.regex.Pattern.compile("(?i)(?:(?:lan)?wlanconfiguration|wifi\\.ssid|wifi\\.accesspoint)\\.(\\d+)(?:\\.|$)|\\bssid[-_]?(\\d+)\\b");
    private static final java.util.regex.Pattern HOST_LAN_REF =
            java.util.regex.Pattern.compile("(?i)(?:lanethernetinterface(?:config)?|ethernet\\.interface)\\.(\\d+)(?:\\.|$)|\\blan[-_]?(\\d+)\\b");

    private static final class HostParseResult {
        final List<Map<String, Object>> hosts = new ArrayList<>();
        final Map<Integer, Integer> wifiCountBySsid = new LinkedHashMap<>();
        int wifiHostTotal = 0;
        int lanHostTotal = 0;
        boolean tableAvailable = false;
    }

    /** 解析 TR-098 LANDevice.{i}.Hosts.Host.* 与 TR-181 Device.Hosts.Host.* 活跃终端清单，过滤离线项与旧快照残留 */
    private HostParseResult parseHosts(DeviceData data, String root) {
        HostParseResult res = new HostParseResult();
        List<String> hostsBases = new ArrayList<>();
        if (BusinessPaths.isTr181(root)) {
            hostsBases.add("Device.Hosts.");
        } else {
            List<Integer> lds = data.instances(root + "LANDevice.");
            if (lds.isEmpty()) {
                hostsBases.add(root + "LANDevice.1.Hosts.");
            } else {
                for (int ld : lds) {
                    hostsBases.add(root + "LANDevice." + ld + ".Hosts.");
                }
            }
        }
        for (String hostsBase : hostsBases) {
            String hostObjBase = hostsBase + "Host.";
            CpeParam countParam = data.get(hostsBase + "HostNumberOfEntries");
            List<Integer> ids = data.instances(hostObjBase);
            if (countParam != null || !ids.isEmpty()) {
                res.tableAvailable = true;
            }
            long maxHostTs = countParam != null && countParam.ts() > 0 ? countParam.ts() : 0L;
            for (String p : data.allPaths(hostObjBase)) {
                CpeParam cp = data.get(p);
                if (cp != null && cp.ts() > maxHostTs) {
                    maxHostTs = cp.ts();
                }
            }
            if (countParam != null && countParam.value() != null
                    && "0".equals(countParam.value().trim())
                    && (countParam.ts() <= 0 || countParam.ts() >= maxHostTs)) {
                continue;
            }
            for (int id : ids) {
                String p = hostObjBase + id + ".";
                long entryMaxTs = 0L;
                for (String leaf : data.leaves(p)) {
                    CpeParam cp = data.get(leaf);
                    if (cp != null && cp.ts() > entryMaxTs) {
                        entryMaxTs = cp.ts();
                    }
                }
                if (maxHostTs > 0 && entryMaxTs > 0 && (maxHostTs - entryMaxTs) > HOST_STALE_WINDOW_MS) {
                    continue;
                }
                String activeRaw = data.value(p + "Active");
                String ip = trimOrEmpty(data.value(p + "IPAddress"));
                String mac = trimOrEmpty(orElse(data.value(p + "MACAddress"), data.value(p + "PhysAddress")));
                String hostName = trimOrEmpty(data.value(p + "HostName"));
                if (activeRaw != null && !activeRaw.isBlank()) {
                    if (!isTruthyVal(activeRaw) && !"active".equalsIgnoreCase(activeRaw.trim())) {
                        continue;
                    }
                } else if ((ip.isEmpty() || "0.0.0.0".equals(ip)) && mac.isEmpty()) {
                    continue;
                }
                String ifType = trimOrEmpty(data.value(p + "InterfaceType"));
                String l2 = trimOrEmpty(data.value(p + "Layer2Interface"));
                String portHint = trimOrEmpty(orElse(data.value(p + "X_HW_Port"),
                        orElse(data.value(p + "X_CT-COM_Port"),
                                orElse(data.value(p + "X_CMCC_Port"),
                                        orElse(data.value(p + "X_ZTE-COM_Port"),
                                                orElse(data.value(p + "Port"), data.value(p + "PortID")))))));
                String kind = classifyHostType(ifType, l2, portHint);
                Integer ssidIdx = extractRefNumber(HOST_SSID_REF, l2, portHint);
                Integer lanIdx = extractRefNumber(HOST_LAN_REF, l2, portHint);
                if ("unknown".equals(kind)) {
                    if (ssidIdx != null) {
                        kind = "wifi";
                    } else if (lanIdx != null) {
                        kind = "lan";
                    }
                }
                String portLabel;
                if ("wifi".equals(kind)) {
                    res.wifiHostTotal++;
                    if (ssidIdx != null) {
                        res.wifiCountBySsid.merge(ssidIdx, 1, Integer::sum);
                        portLabel = "SSID" + ssidIdx;
                    } else {
                        portLabel = "WiFi";
                    }
                } else if ("lan".equals(kind)) {
                    res.lanHostTotal++;
                    portLabel = lanIdx != null ? "LAN" + lanIdx : "LAN";
                } else {
                    portLabel = !portHint.isEmpty() ? portHint : "-";
                }
                if (res.hosts.size() < MAX_SNAPSHOT_HOSTS) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("path", p);
                    item.put("instance", id);
                    item.put("hostName", hostName);
                    item.put("ip", ip);
                    item.put("mac", mac);
                    item.put("type", kind);
                    item.put("interfaceType", ifType);
                    item.put("layer2Interface", l2);
                    item.put("portLabel", portLabel);
                    res.hosts.add(item);
                }
            }
        }
        return res;
    }

    private static String classifyHostType(String interfaceType, String layer2Interface, String portHint) {
        String it = interfaceType == null ? "" : interfaceType.toLowerCase(java.util.Locale.ROOT);
        if (it.contains("802.11") || it.contains("wifi") || it.contains("wlan") || it.contains("wireless")) {
            return "wifi";
        }
        if (it.contains("ethernet") || it.contains("lan") || it.equals("eth")) {
            return "lan";
        }
        String combined = ((layer2Interface == null ? "" : layer2Interface) + " "
                + (portHint == null ? "" : portHint)).toLowerCase(java.util.Locale.ROOT);
        if (combined.contains("wlan") || combined.contains("wifi") || combined.contains("ssid")) {
            return "wifi";
        }
        if (combined.contains("ethernet") || combined.contains("lan") || combined.contains("eth")) {
            return "lan";
        }
        return "unknown";
    }

    private static Integer extractRefNumber(java.util.regex.Pattern pattern, String primary, String secondary) {
        for (String src : new String[]{primary, secondary}) {
            if (src == null || src.isBlank()) {
                continue;
            }
            java.util.regex.Matcher m = pattern.matcher(src);
            if (m.find()) {
                String digits = m.group(1) != null ? m.group(1) : m.group(2);
                if (digits != null) {
                    try {
                        return Integer.parseInt(digits);
                    } catch (NumberFormatException ignore) {
                    }
                }
            }
        }
        return null;
    }

    private static int nonNegativeInt(Object raw) {
        if (raw == null) {
            return 0;
        }
        if (raw instanceof Number n) {
            return Math.max(0, n.intValue());
        }
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(s));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String trimOrEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    private static Map<String, Object> buildClientStats(List<?> lan, List<?> wifi,
                                                        int wifiHostTotal, int lanHostTotal,
                                                        boolean hostTableAvailable) {
        int wifiAssocSum = 0;
        if (wifi != null) {
            for (Object item : wifi) {
                if (!(item instanceof Map<?, ?> w)) {
                    continue;
                }
                int c = nonNegativeInt(w.get("clientCount"));
                if (c == 0 && w.get("params") instanceof Map<?, ?> wp) {
                    c = nonNegativeInt(wp.get("TotalAssociations"));
                }
                wifiAssocSum += c;
            }
        }
        int lanPortCount = 0;
        int lanTotalPorts = lan == null ? 0 : lan.size();
        if (lan != null) {
            for (Object item : lan) {
                if (item instanceof Map<?, ?> l && Boolean.TRUE.equals(l.get("connected"))) {
                    lanPortCount++;
                }
            }
        }
        int wifiCount = Math.max(wifiAssocSum, Math.max(0, wifiHostTotal));
        int lanHostCount = Math.max(0, lanHostTotal);
        int lanCount = Math.max(lanHostCount, lanPortCount);
        String lanModeHint = lanHostCount > 0 ? "hosts" : (lanPortCount > 0 ? "ports" : (hostTableAvailable ? "hosts" : "ports"));
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("wifiCount", wifiCount);
        stats.put("lanHostCount", lanHostCount);
        stats.put("lanPortCount", lanPortCount);
        stats.put("lanTotalPorts", lanTotalPorts);
        stats.put("lanCount", lanCount);
        stats.put("totalClients", wifiCount + lanCount);
        stats.put("hostTableAvailable", hostTableAvailable);
        stats.put("lanModeHint", lanModeHint);
        return stats;
    }

    /** 兼容 MySQL 存量旧快照：读取时若缺少 clientStats/hosts，按既有 lan/wifi 字段实时补算 */
    @SuppressWarnings("unchecked")
    private static void hydrateClientStats(Map<String, Object> snap) {
        if (snap == null || snap.get("clientStats") instanceof Map<?, ?>) {
            return;
        }
        List<?> lan = snap.get("lan") instanceof List<?> l ? l : List.of();
        List<?> wifi = snap.get("wifi") instanceof List<?> w ? w : List.of();
        List<?> hosts = snap.get("hosts") instanceof List<?> h ? h : List.of();
        int wifiHosts = 0;
        int lanHosts = 0;
        for (Object item : hosts) {
            if (item instanceof Map<?, ?> m) {
                String t = m.get("type") == null ? "" : String.valueOf(m.get("type"));
                if ("wifi".equals(t)) {
                    wifiHosts++;
                } else if ("lan".equals(t)) {
                    lanHosts++;
                }
            }
        }
        if (!snap.containsKey("hosts")) {
            snap.put("hosts", List.of());
        }
        snap.put("clientStats", buildClientStats(lan, wifi, wifiHosts, lanHosts, !hosts.isEmpty()));
    }

    private String findApForSsid(DeviceData data, int ssidInstance) {
        String suffix = "SSID." + ssidInstance + ".";
        for (String p : data.allPaths("Device.WiFi.AccessPoint.")) {
            if (p.endsWith(".SSIDReference")) {
                String ref = data.value(p);
                if (ref != null && !ref.isBlank()) {
                    String norm = ref.trim();
                    if (!norm.endsWith(".")) {
                        norm += ".";
                    }
                    if (norm.endsWith(suffix)) {
                        return p.substring(0, p.lastIndexOf('.') + 1);
                    }
                }
            }
        }
        return null;
    }

    private String bandOfTr181(DeviceData data, String ssidPath) {
        String lower = data.value(ssidPath + "LowerLayers");
        if (lower != null) {
            for (String ref : lower.split(",")) {
                String r = ref.trim();
                if (r.isEmpty()) {
                    continue;
                }
                String radio = r.startsWith("Device.") ? r : "Device." + r;
                if (!radio.endsWith(".")) {
                    radio += ".";
                }
                String band = data.value(radio + "OperatingFrequencyBand");
                if (band != null && !band.isBlank()) {
                    return band.contains("2.4") ? "2.4G" : band.contains("5") ? "5.8G" : band;
                }
            }
        }
        return null;
    }

    private String bandOfTr098(String standard) {
        if (standard == null || standard.isBlank()) {
            return null;
        }
        String cleaned = standard.toLowerCase(java.util.Locale.ROOT).replace("802.11", "");
        boolean b5 = false;
        boolean b24 = false;
        for (String raw : cleaned.split("[,;/\\s]+")) {
            String t = raw.trim();
            if (t.isEmpty() || "auto".equals(t) || "mixed".equals(t)) {
                continue;
            }
            for (int i = 0; i < t.length(); ) {
                if (t.startsWith("ax", i) || t.startsWith("be", i)) {
                    i += 2;
                } else if (t.startsWith("ac", i)) {
                    b5 = true;
                    i += 2;
                } else {
                    char c = t.charAt(i++);
                    if (c == 'a') {
                        b5 = true;
                    } else if (c == 'b' || c == 'g') {
                        b24 = true;
                    }
                    // 'n' 同时用于 2.4G 和 5G，不能单独判 2.4G
                }
            }
        }
        if (b5 && !b24) {
            return "5.8G";
        }
        if (b24 && !b5) {
            return "2.4G";
        }
        return null;
    }

    /** 运营商/厂商私有 RFBand 换算频段 */
    private String bandOfRfBand(String rfBand) {
        if (rfBand == null || rfBand.isBlank()) {
            return null;
        }
        String low = rfBand.trim().toLowerCase(java.util.Locale.ROOT);
        if (low.contains("2.4")) {
            return "2.4G";
        }
        if (low.contains("5g") || low.contains("5.8")) {
            return "5.8G";
        }
        try {
            int v = (int) Double.parseDouble(low);
            return switch (v) {
                case 0 -> "2.4G";
                case 1 -> "5.8G";
                default -> null;
            };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 按工作信道推断频段 */
    private String bandOfChannel(String channel) {
        if (channel == null || channel.isBlank()) {
            return null;
        }
        try {
            int ch = (int) Double.parseDouble(channel.trim());
            if (ch <= 0) {
                return null;
            }
            return ch <= 14 ? "2.4G" : "5.8G";
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private List<Map<String, Object>> sipList(DeviceData data, String root) {
        List<Map<String, Object>> out = new ArrayList<>();
        String base = BusinessPaths.voiceRoot(root);
        for (int svc : data.instances(base)) {
            String profileBase = base + svc + ".VoiceProfile.";
            for (int profile : data.instances(profileBase)) {
                String profilePrefix = profileBase + profile + ".";
                String lineBase = profilePrefix + "Line.";
                for (int line : data.instances(lineBase)) {
                    Map<String, Object> entry = sipEntry(data, lineBase + line + ".", profilePrefix, line);
                    if (entry != null) {
                        out.add(entry);
                    }
                }
            }
        }
        return out;
    }

    private Map<String, Object> sipEntry(DeviceData data, String prefix, String profilePrefix, int line) {
        Map<String, Object> params = compactSubtreeParams(data, prefix);
        boolean hasData = params.values().stream().anyMatch(v -> v != null && !String.valueOf(v).isBlank());
        if (!hasData) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", prefix);
        out.put("line", line);
        String number = cleanSipNumber(orElse(data.value(prefix + "DirectoryNumber"),
                orElse(data.value(prefix + "SIP.URI"),
                        orElse(data.value(prefix + "SIP.AuthUserName"),
                                orElse(vendorParam(params, "uri"), vendorParam(params, "authusername"))))));
        out.put("number", number);
        String server = orElse(data.value(prefix + "ProxyServer"), data.value(prefix + "SIPProxyServer"));
        server = orElse(server, data.value(prefix + "RegistrarServer"));
        server = orElse(server, data.value(profilePrefix + "SIP.ProxyServer"));
        server = orElse(server, data.value(profilePrefix + "ProxyServer"));
        server = orElse(server, data.value(profilePrefix + "SIP.RegistrarServer"));
        server = orElse(server, data.value(profilePrefix + "RegistrarServer"));
        out.put("server", server);
        String status = orElse(data.value(prefix + "Status"), data.value(prefix + "SIPRegisterStatus"));
        status = orElse(status, data.value(prefix + "RegisterStatus"));
        out.put("statusText", sipStatusText(status));
        out.put("registered", isSipRegistered(status));
        out.put("params", params);
        return out;
    }

    /** 统一判定 SIP 线路是否已注册（与 sipStatusText 严格同源，杜绝 Error_Registered 亮绿灯） */
    public static boolean isSipRegistered(String status) {
        return "已注册".equals(sipStatusText(status));
    }

    /**
     * 清洗 SIP 号码/URI（完整兼容 RFC 3261 name-addr 与 userinfo 密码剥离）：
     * - `"Display" <sip:1111:secret@host:5060;user=phone>` → `1111`
     * - `<sip:1111@1.2.3.4>` → `1111`
     * - `sips:8888@host` / `tel:+86108888` → `8888` / `+86108888`
     * - `<>` / `<sip:@host>` → `null`
     */
    public static String cleanSipNumber(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        int lt = s.indexOf('<');
        int gt = lt >= 0 ? s.indexOf('>', lt + 1) : -1;
        if (lt >= 0) {
            s = gt > lt ? s.substring(lt + 1, gt).trim() : s.substring(lt + 1).trim();
        }
        if (s.isEmpty()) {
            return null;
        }
        String low = s.toLowerCase(java.util.Locale.ROOT);
        boolean hasScheme = false;
        if (low.startsWith("sips:")) {
            s = s.substring(5).trim();
            hasScheme = true;
        } else if (low.startsWith("sip:")) {
            s = s.substring(4).trim();
            hasScheme = true;
        } else if (low.startsWith("tel:")) {
            s = s.substring(4).trim();
            hasScheme = true;
        }
        int at = s.indexOf('@');
        if (at >= 0) {
            s = s.substring(0, at).trim();
        }
        int semi = s.indexOf(';');
        if (semi >= 0) {
            s = s.substring(0, semi).trim();
        }
        // RFC 3261 userinfo 允许 user:password@host，必须剥离密码段防明文外泄
        int colon = s.indexOf(':');
        if (colon >= 0 && (hasScheme || at >= 0)) {
            s = s.substring(0, colon).trim();
        }
        return s.isEmpty() ? null : s;
    }

    /** 脱敏 SIP/SIPS URI 中的 userinfo 密码段（如 `sip:1111:secret@host` → `sip:1111:******@host`），普通值原样返回 */
    public static String sanitizeSipUri(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        String low = raw.toLowerCase(java.util.Locale.ROOT);
        int schemeIdx = low.indexOf("sips:");
        int schemeLen = 5;
        if (schemeIdx < 0) {
            schemeIdx = low.indexOf("sip:");
            schemeLen = 4;
        }
        if (schemeIdx < 0) {
            return raw;
        }
        int afterScheme = schemeIdx + schemeLen;
        int at = raw.indexOf('@', afterScheme);
        if (at < 0) {
            return raw;
        }
        int colon = raw.indexOf(':', afterScheme);
        if (colon < 0 || colon >= at) {
            return raw;
        }
        return raw.substring(0, colon + 1) + "******" + raw.substring(at);
    }

    /** SIP 注册状态归一成中文文案（错误/注销状态优先，防止 Error_Registered 误判已注册） */
    public static String sipStatusText(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String low = status.trim().toLowerCase(java.util.Locale.ROOT);
        if (low.contains("error") || low.contains("fail")) {
            return "注册失败";
        }
        if (low.contains("unregistering")) {
            return "注销中";
        }
        if (low.contains("unregistered") || low.equals("down")) {
            return "未注册";
        }
        if (low.contains("registering")) {
            return "注册中";
        }
        if (low.contains("initializing") || low.equals("quiescent")) {
            return "初始化中";
        }
        if (low.contains("disabled")) {
            return "未启用";
        }
        if (low.equals("up") || low.equals("ok") || low.contains("registered")) {
            return "已注册";
        }
        return status.trim();
    }

    private String ponType(DeviceData data) {
        if (data == null || data.all().isEmpty()) {
            return null;
        }
        Map<String, String> subset = new LinkedHashMap<>();
        for (Map.Entry<String, CpeParam> e : data.all().entrySet()) {
            String p = e.getKey();
            CpeParam cp = e.getValue();
            if (p == null || cp == null || cp.value() == null || cp.value().isBlank()) {
                continue;
            }
            String low = p.toLowerCase(java.util.Locale.ROOT);
            if (low.endsWith(".wanaccesstype")
                    || low.endsWith(".deviceinfo.accesstype")
                    || low.endsWith(".x_hw_upportmode")
                    || low.endsWith("ponmode")
                    || low.endsWith("pontype")
                    || (low.contains("pon") && low.endsWith(".mode"))
                    || isRxPowerPath(p)) {
                subset.put(p, cp.value());
            }
        }
        return resolvePonType(subset);
    }

    /**
     * 统一识别终端上行/PON 类型（支持 GE / GPON / EPON / XGPON / XGSPON / SXGPON / 10GEPON）：
     * 1) 显式 PON Mode 叶子（*.PON*.Mode / *PonMode / *PonType）
     * 2) WANCommonInterfaceConfig.WANAccessType（兼容 X_CMCC_GPON / X_CU_GPON / GPON / EPON / XGPON / XGSPON / 10GEPON / GE / Ethernet）
     * 3) DeviceInfo.AccessType
     * 4) 华为 DeviceInfo.X_HW_UpPortMode（1=GPON, 2=EPON, 3=GE, 4=XGPON, 5=10GEPON, 6=XGSPON）
     * 5) 活跃光功率所在接口子树名兜底（如 X_CMCC_GponInterfaceConfig.RXPower → GPON；有有效收光但无具体子类型则返回 PON，绝不误判 GE）
     * 6) 仅在无任何 PON 信号与光功率时回退 GE。
     */
    public static String resolvePonType(Map<String, String> params) {
        if (params == null || params.isEmpty()) {
            return "GE";
        }
        // 1. 显式 PON Mode / PonType 节点
        for (Map.Entry<String, String> e : params.entrySet()) {
            String p = e.getKey();
            String v = e.getValue();
            if (p == null || v == null || v.isBlank()) {
                continue;
            }
            String low = p.toLowerCase(java.util.Locale.ROOT);
            if ((low.contains("pon") && low.endsWith(".mode"))
                    || low.endsWith("ponmode")
                    || low.endsWith("pontype")) {
                String norm = normalizePonType(v);
                if (norm != null) {
                    return norm;
                }
            }
        }
        // 2. WANCommonInterfaceConfig.WANAccessType（标准 TR-098 上行介质）
        String wanAccessFallback = null;
        for (Map.Entry<String, String> e : params.entrySet()) {
            String p = e.getKey();
            String v = e.getValue();
            if (p == null || v == null || v.isBlank()) {
                continue;
            }
            if (p.toLowerCase(java.util.Locale.ROOT).endsWith(".wanaccesstype")) {
                String norm = normalizePonType(v);
                if (norm != null) {
                    if (!"GE".equals(norm)) {
                        return norm;
                    }
                    wanAccessFallback = norm;
                }
            }
        }
        // 3. DeviceInfo.AccessType
        String accessTypeFallback = null;
        for (Map.Entry<String, String> e : params.entrySet()) {
            String p = e.getKey();
            String v = e.getValue();
            if (p == null || v == null || v.isBlank()) {
                continue;
            }
            if (p.toLowerCase(java.util.Locale.ROOT).endsWith(".deviceinfo.accesstype")) {
                String norm = normalizePonType(v);
                if (norm != null) {
                    if (!"GE".equals(norm)) {
                        return norm;
                    }
                    accessTypeFallback = norm;
                }
            }
        }
        // 4. 华为 X_HW_UpPortMode 数值枚举
        for (Map.Entry<String, String> e : params.entrySet()) {
            String p = e.getKey();
            String v = e.getValue();
            if (p == null || v == null || v.isBlank()) {
                continue;
            }
            if (p.toLowerCase(java.util.Locale.ROOT).endsWith(".x_hw_upportmode")) {
                String mapped = mapHuaweiUpPortMode(v.trim());
                if (mapped != null) {
                    if (!"GE".equals(mapped)) {
                        return mapped;
                    }
                    if (wanAccessFallback == null) {
                        wanAccessFallback = mapped;
                    }
                }
            }
        }
        // 5. 活跃光功率所在接口路径推断（如 CIOT/CMDC/CMHI 的 X_CMCC_GponInterfaceConfig.RXPower）
        Map.Entry<String, String> rxEntry = pickRxPowerEntry(params);
        if (rxEntry != null && formatRxPowerText(rxEntry.getKey(), rxEntry.getValue()) != null) {
            String inferred = inferPonFromPath(rxEntry.getKey());
            if (inferred != null) {
                return inferred;
            }
            return "PON";
        }
        if (wanAccessFallback != null) {
            return wanAccessFallback;
        }
        if (accessTypeFallback != null) {
            return accessTypeFallback;
        }
        return "GE";
    }

    static String normalizePonType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String u = raw.trim().toUpperCase(java.util.Locale.ROOT);
        String compact = u.replaceAll("[\\s_-]+", "");
        if (compact.contains("SXGPON")) {
            return "SXGPON";
        }
        if (compact.contains("XGSPON") || compact.contains("XGS10G")) {
            return "XGSPON";
        }
        if (compact.contains("10GEPON") || compact.contains("EPON10G")) {
            return "10GEPON";
        }
        if (compact.contains("XGPON") || compact.contains("10GGPON")) {
            return "XGPON";
        }
        if (compact.contains("GPON")) {
            return "GPON";
        }
        if (compact.contains("EPON")) {
            return "EPON";
        }
        if (compact.equals("GE") || compact.equals("FE") || compact.equals("ETH")
                || compact.equals("ETHERNET") || compact.equals("WANETH") || compact.equals("ETHERNETWAN")
                || compact.equals("LAN") || compact.equals("10GE") || compact.equals("25GE")) {
            return compact.equals("10GE") ? "10GE" : "GE";
        }
        return null;
    }

    private static String mapHuaweiUpPortMode(String raw) {
        String norm = normalizePonType(raw);
        if (norm != null) {
            return norm;
        }
        return switch (raw) {
            case "1" -> "GPON";
            case "2" -> "EPON";
            case "3" -> "GE";
            case "4" -> "XGPON";
            case "5" -> "10GEPON";
            case "6", "7" -> "XGSPON";
            default -> null;
        };
    }

    private static String inferPonFromPath(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        String compact = path.toUpperCase(java.util.Locale.ROOT).replaceAll("[\\s_-]+", "");
        if (compact.contains("SXGPON")) {
            return "SXGPON";
        }
        if (compact.contains("XGSPON")) {
            return "XGSPON";
        }
        if (compact.contains("10GEPON") || compact.contains("EPON10G")) {
            return "10GEPON";
        }
        if (compact.contains("XGPON") || compact.contains("10GGPON")) {
            return "XGPON";
        }
        if (compact.contains("GPON")) {
            return "GPON";
        }
        if (compact.contains("EPON")) {
            return "EPON";
        }
        return null;
    }

    private String opticText(DeviceData data) {
        Map<String, String> candidates = new LinkedHashMap<>();
        for (String p : data.allPaths("")) {
            if (!isRxPowerPath(p)) {
                continue;
            }
            String v = data.value(p);
            if (v != null && !v.isBlank()) {
                candidates.put(p, v);
            }
        }
        Map.Entry<String, String> picked = pickRxPowerEntry(candidates);
        return picked == null ? null : formatRxPowerText(picked.getKey(), picked.getValue());
    }

    /** 从批量业务参数 Map 中挑选最优有效收光功率键值对（先校验可格式化再择优，杜绝 65535 等无效首项遮蔽后续有效光口） */
    public static Map.Entry<String, String> pickRxPowerEntry(Map<String, String> bizParams) {
        if (bizParams == null || bizParams.isEmpty()) {
            return null;
        }
        Map.Entry<String, String> fallback = null;
        for (Map.Entry<String, String> e : bizParams.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (k == null || v == null || v.isBlank() || !isRxPowerPath(k)) {
                continue;
            }
            if (formatRxPowerText(k, v) == null) {
                continue;
            }
            String leaf = k.substring(k.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT);
            if ("rxpower".equals(leaf)) {
                return e;
            }
            if (fallback == null) {
                fallback = e;
            }
        }
        return fallback;
    }

    /** 兼容旧调用：仅返回收光功率原值 */
    public static String pickRxPowerValue(Map<String, String> bizParams) {
        Map.Entry<String, String> e = pickRxPowerEntry(bizParams);
        return e == null ? null : e.getValue();
    }

    private static boolean isRxPowerPath(String fullPath) {
        if (fullPath == null || fullPath.isBlank()) {
            return false;
        }
        String lower = fullPath.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("threshold") || lower.contains("alarm") || lower.contains("warn")) {
            return false;
        }
        int dot = lower.lastIndexOf('.');
        String leaf = dot < 0 ? lower : lower.substring(dot + 1);
        if (leaf.contains("high") || leaf.contains("low") || leaf.contains("min") || leaf.contains("max")) {
            return false;
        }
        if (leaf.endsWith("rxpower") || "opticalsignallevel".equals(leaf)) {
            return true;
        }
        if ("signallevel".equals(leaf)) {
            return lower.contains("optic") || lower.contains("pon") || lower.contains("transceiver");
        }
        return false;
    }

    public static String formatRxPowerText(String raw) {
        return formatRxPowerText(null, raw);
    }

    /**
     * 光猫收光功率统一换算为 dBm 展示文案（显式单位优先于路径规则，路径规则优先于无单位数值推断）：
     * 1. 显式带 dBm（如 `5 dBm` / `0 dBm` / `-18.5 dBm` / `-100 dBm`）：按 dBm 原值处理，不再猜缩放
     * 2. 显式带 mW / uW / µW：直接按对数换算为 dBm（如 `0.1 mW` → `-10.00 dBm`）
     * 3. TR-181 `Device.XPON.ONU.ANI.*.Transceiver.RxPower`：规范明确为 0.1 dBm（`-185` → `-18.50 dBm`）
     * 4. 无单位传统光猫节点：
     *    - 精确哨兵 `0`/`0.0`/`-inf`/`-infinity`/`-2147483648` → `收光 无光`；`65534`/`65535` → `null`
     *    - 负值 `(-50, 0)` 直接 dBm；`[-4000, -50]` 按 0.01 dBm；`< -4000` 按 0.001 dBm（`-5000` → `-5.00 dBm`）
     *    - 正值 `(0, 1)` 按 mW；`[1, 65534)` 按 SFF-8472 0.1 µW（`197`→`-17.06`，`2072`→`-6.84`，`267`→`-15.73`，`5`→`-33.01`）
     */
    public static String formatRxPowerText(String path, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        String low = s.toLowerCase(java.util.Locale.ROOT);
        if (low.equals("--") || low.equals("n/a") || low.equals("null") || low.equals("nan")) {
            return null;
        }
        if (low.equals("-inf") || low.equals("-infinity") || low.equals("inf") || low.equals("infinity")
                || low.equals("-2147483648")) {
            return "收光 无光";
        }
        String explicitUnit = null;
        if (low.endsWith("dbm")) {
            explicitUnit = "dbm";
            s = s.substring(0, s.length() - 3).trim();
        } else if (low.endsWith("mw")) {
            explicitUnit = "mw";
            s = s.substring(0, s.length() - 2).trim();
        } else if (low.endsWith("uw") || low.endsWith("µw") || low.endsWith("μw")) {
            explicitUnit = "uw";
            s = s.substring(0, s.length() - 2).trim();
        }
        double v;
        try {
            v = Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return null;
        }
        if (Double.isNaN(v)) {
            return null;
        }
        if (Double.isInfinite(v)) {
            return "收光 无光";
        }
        double dbm;
        if ("dbm".equals(explicitUnit)) {
            dbm = v;
        } else if ("mw".equals(explicitUnit)) {
            if (v <= 0.0) {
                return "收光 无光";
            }
            dbm = 10.0 * Math.log10(v);
        } else if ("uw".equals(explicitUnit)) {
            if (v <= 0.0) {
                return "收光 无光";
            }
            dbm = 10.0 * Math.log10(v / 1000.0);
        } else {
            // 无单位数值：先识别 0 / 65534 / 65535 哨兵与 TR-181 XPON 0.1 dBm 规范节点
            if (v == 0.0) {
                return "收光 无光";
            }
            if (path != null && path.contains(".XPON.") && path.toLowerCase(java.util.Locale.ROOT).endsWith(".transceiver.rxpower")) {
                dbm = v / 10.0;
            } else if (v < 0.0) {
                if (v > -50.0) {
                    dbm = v;
                } else if (v >= -4000.0) {
                    dbm = v / 100.0;
                } else {
                    dbm = v / 1000.0;
                }
            } else {
                if (v >= 65534.0) {
                    return null;
                }
                dbm = v < 1.0 ? 10.0 * Math.log10(v) : 10.0 * Math.log10(v / 10000.0);
            }
        }
        if (Double.isNaN(dbm) || Double.isInfinite(dbm) || dbm <= -40.0) {
            return "收光 无光";
        }
        return String.format(java.util.Locale.ROOT, "收光 %.2f dBm", dbm);
    }

    /** 读取设备自身 MAC，排除下挂主机/关联终端/邻区 AP 的 MAC */
    private String deviceMac(DeviceData data, String root) {
        String fallback = null;
        for (String p : data.allPaths("")) {
            if (!p.endsWith(".MACAddress") && !p.endsWith(".BaseMACAddress") && !p.endsWith(".MacAddress")) {
                continue;
            }
            if (p.contains(".Hosts.") || p.contains(".AssociatedDevice.") || p.contains(".NeighborAP.")) {
                continue;
            }
            String v = data.value(p);
            if (v == null || v.isBlank()) {
                continue;
            }
            if (p.contains("DeviceInfo.") || p.contains("WANConnectionDevice.")
                    || p.contains("LANEthernetInterfaceConfig.") || p.contains("Ethernet.Interface.")) {
                return v.trim();
            }
            if (fallback == null) {
                fallback = v.trim();
            }
        }
        return fallback;
    }

    private String firstPathWithValue(DeviceData data, String suffix) {
        for (String p : data.allPaths("")) {
            if (p.endsWith(suffix)) {
                String v = data.value(p);
                if (v != null && !v.isBlank()) {
                    return p;
                }
            }
        }
        return null;
    }

    private String firstValue(DeviceData data, String suffix) {
        for (String p : data.allPaths("")) {
            if (p.endsWith(suffix)) {
                String v = data.value(p);
                if (v != null && !v.isBlank()) {
                    return v;
                }
            }
        }
        return null;
    }

    private Boolean boolValue(DeviceData data, String path, Boolean def) {
        String v = data.value(path);
        if (v == null) {
            return def;
        }
        if (v.matches("(?i)1|true|enabled")) {
            return true;
        }
        if (v.matches("(?i)0|false|disabled")) {
            return false;
        }
        return def;
    }

    private String uptimeText(String seconds) {
        if (seconds == null || seconds.isBlank()) {
            return null;
        }
        try {
            long s = (long) Double.parseDouble(seconds.trim());
            long d = s / 86400;
            long h = s % 86400 / 3600;
            long m = s % 3600 / 60;
            if (d > 0) {
                return d + "天" + h + "小时" + m + "分";
            }
            if (h > 0) {
                return h + "小时" + m + "分";
            }
            return m + "分钟";
        } catch (NumberFormatException e) {
            return seconds;
        }
    }

    private String orElse(String a, String b) {
        return a != null && !a.isBlank() ? a : b;
    }

    private Long secondsOf(String seconds) {
        if (seconds == null || seconds.isBlank()) {
            return null;
        }
        try {
            return (long) Double.parseDouble(seconds.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Long longOf(Object o) {
        return o instanceof Number n ? n.longValue() : null;
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private String fmt(Long ms) {
        if (ms == null) {
            return null;
        }
        return new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date(ms));
    }
}
