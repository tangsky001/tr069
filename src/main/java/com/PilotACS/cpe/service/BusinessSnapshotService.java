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
import java.util.Locale;
import java.util.Map;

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

    /** 反序列化落库的快照 JSON */
    @SuppressWarnings("unchecked")
    public Map<String, Object> readSnapshot(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return JSON.readValue(json, Map.class);
        } catch (Exception e) {
            return null;
        }
    }

    /** 用台账最新时间覆盖快照时间 */
    public void refreshTimes(Map<String, Object> snapshot, Map<String, Object> deviceRow) {
        if (snapshot == null) {
            return;
        }
        Long bootMs = longOf(deviceRow.get("last_boot_ms"));
        Long informMs = longOf(deviceRow.get("last_inform_ms"));
        snapshot.put("registerTime", fmt(bootMs));
        snapshot.put("lastContactTime", fmt(informMs));
        // 外推 uptime 要用采样时刻（采集时记录的 upTimeCapturedAtMs，兜底 last_inform_ms），
        // 且只在设备在线、采样点不早于本次开机时才外推——设备重启后老采样值外推出来是错的
        boolean online = "online".equals(deviceRow.get("status"));
        Long capturedMs = longOf(snapshot.get("upTimeCapturedAtMs"));
        if (capturedMs == null) {
            capturedMs = informMs;
        }
        if (online && capturedMs != null && snapshot.get("upTimeSeconds") instanceof Number n
                && (bootMs == null || capturedMs >= bootMs)) {
            long up = n.longValue() + Math.max(0, (System.currentTimeMillis() - capturedMs) / 1000);
            snapshot.put("uptimeText", uptimeText(String.valueOf(up)));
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
        // 记录 uptime 的采样时刻，refreshTimes 外推时用它而不是 last_inform_ms
        CpeParam upParam = upTimePath == null ? null : data.get(upTimePath);
        long capturedAt = upParam != null && upParam.ts() > 0 ? upParam.ts() : System.currentTimeMillis();
        out.put("upTimeCapturedAtMs", upTime == null || upTime.isBlank() ? null : capturedAt);
        Long bootMs = longOf(deviceRow.get("last_boot_ms"));
        out.put("registerTime", fmt(bootMs));
        out.put("lastContactTime", fmt(longOf(deviceRow.get("last_inform_ms"))));
        out.put("collectStatus", collectStatus == null ? "success" : collectStatus);
        out.put("message", message);

        out.put("wan", wanList(data, root));
        out.put("lan", lanList(data, root));
        out.put("wifi", wifiList(data, root));
        out.put("sip", sipList(data, root));
        return out;
    }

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

    /** WAN 连接挂接的厂商 WAN 链路配置对象名（VLAN 从这里兜底取） */
    private static final String[] WAN_LINK_CONFIG_OBJECTS = {
            "X_CT-COM_WANGponLinkConfig", "X_CT-COM_WANEponLinkConfig",
            "X_CU-COM_WANGponLinkConfig", "X_CU-COM_WANEponLinkConfig",
            "X_CTC_WANGponLinkConfig", "X_CTC_WANEponLinkConfig",
            "X_CU_WANGponLinkConfig", "X_CU_WANEponLinkConfig",
            "X_CUC_WANGponLinkConfig", "X_CUC_WANEponLinkConfig",
            "X_ZTE-COM_WANGponLinkConfig", "X_ZTE-COM_WANEponLinkConfig",
            "X_CMCC_WANGponLinkConfig", "X_CMCC_WANEponLinkConfig",
            "WANGponLinkConfig", "WANEponLinkConfig", "WANEthernetLinkConfig", "WANDSLLinkConfig"};
    /** WAN 链路配置对象上的 VLAN 叶子名 */
    private static final String[] WAN_LINK_VLAN_LEAVES = {
            "VLANIDMark", "X_CT-COM_VLANIDMark", "X_CT-COM_VLAN",
            "X_CU-COM_VLANIDMark", "X_CU-COM_VLAN", "X_CU-COM_VLANID",
            "X_CTC_VLANIDMark", "X_CU_VLANIDMark", "X_CU_VLAN", "X_CU_VLANID",
            "X_CUC_VLANIDMark", "X_ZTE-COM_VLANID", "VLANID"};

    private Map<String, Object> wanEntry(DeviceData data, String connDevBase, String prefix, String connMode, int instance) {
        Map<String, Object> out = new LinkedHashMap<>();
        String name = data.value(prefix + "Name");
        Map<String, Object> params = compactSubtreeParams(data, prefix);
        String serviceList = extractWanServiceList(data, prefix, params);
        out.put("path", prefix);
        out.put("instance", instance);
        out.put("connMode", connMode);
        out.put("ipProtocol", ipProtocolOf(params));
        String addrType = orElse(data.value(prefix + "AddressingType"), vendorParam(params, "addresstype"));
        out.put("addrType", addrType);
        out.put("up", boolValue(data, prefix + "Enable", true));
        out.put("statusText", data.value(prefix + "ConnectionStatus"));
        // 桥接 WAN（IPTV/监控透传）不建立三层连接，ConnectionStatus 不会 Up——
        // 不能拿 Up/Disconnected 判健康（master 口径：桥接以是否透传/拿专网地址为准）
        String connType = orElse(data.value(prefix + "ConnectionType"), vendorParam(params, "connectiontype"));
        boolean bridge = (addrType != null && addrType.toLowerCase(Locale.ROOT).contains("bridge"))
                || (connType != null && connType.toLowerCase(Locale.ROOT).contains("bridge"));
        out.put("bridge", bridge);
        out.put("healthy", bridge
                ? "bridge"                       // 桥接：健康与否看业务侧（机顶盒/专网地址），不看 ConnectionStatus
                : Boolean.TRUE.equals(out.get("up")) ? "ok" : "down");
        out.put("uptimeText", uptimeText(data.value(prefix + "Uptime")));
        out.put("natEnabled", boolValue(data, prefix + "NATEnabled", null));
        out.put("mtu", data.value(prefix + "MaxMTUSize"));
        out.put("title", orElse(name, orElse(serviceList, connMode + " " + instance)));
        out.put("service", orElse(serviceList, orElse(name, connMode)));
        out.put("bindPorts", "");
        out.put("vlanId", extractWanVlanId(data, connDevBase, params));
        out.put("params", params);
        return out;
    }

    /** WAN VLAN 提取：连接参数安全叶子 → 厂商 WAN 链路配置对象 → 链路叶子名模糊匹配 */
    private static String extractWanVlanId(DeviceData data, String connDevBase, Map<String, Object> params) {
        String v = findSafeWanVlanParam(params, "vlanidmark");
        if (v == null) {
            v = findSafeWanVlanParam(params, "vlanid");
        }
        if (v == null) {
            for (Map.Entry<String, Object> entry : params.entrySet()) {
                String rawKey = entry.getKey();
                if (rawKey == null || rawKey.contains(".") || !isSafeWanVlanLeafName(rawKey)) {
                    continue;
                }
                String k = rawKey.toLowerCase(Locale.ROOT);
                boolean hit = k.equals("x_hw_vlan") || k.equals("x_cu_vlan") || k.equals("x_cu-com_vlan")
                        || k.equals("x_cuc_vlan") || k.equals("x_ct-com_vlan") || k.equals("x_ctc_vlan")
                        || k.endsWith("vlanmuxid") || k.endsWith("vlan_id") || k.endsWith("vlanmark")
                        || k.endsWith("vlantag") || k.equals("vid") || k.endsWith("_vid")
                        || k.endsWith("-vid") || k.endsWith("vlan");
                if (hit && entry.getValue() != null && !String.valueOf(entry.getValue()).isBlank()) {
                    v = String.valueOf(entry.getValue());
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
                String lv = isSafeWanLinkOrVlanObject(obj) && isSafeWanVlanLeafName(leaf)
                        ? data.value(p) : null;
                if (lv != null && !lv.isBlank() && !"-1".equals(lv.trim())) {
                    return lv.trim();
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
                if (rel.indexOf('.') >= 0 || !isSafeWanVlanLeafName(rel)) {
                    continue;
                }
                String lv = data.value(p);
                if (lv != null && !lv.isBlank() && !"-1".equals(lv.trim())) {
                    return lv.trim();
                }
            }
        }
        return null;
    }

    /** 是否为安全的 WAN 链路/VLAN 配置对象名（排除组播/IPTV/语音/WiFi 等非 WAN 口对象） */
    private static boolean isSafeWanLinkOrVlanObject(String objName) {
        if (objName == null || objName.isBlank() || objName.contains(".")) {
            return false;
        }
        String objLow = objName.toLowerCase(Locale.ROOT);
        if (!objLow.endsWith("linkconfig") && !objLow.endsWith("vlanconfig")) {
            return false;
        }
        if (objLow.replace("vlan", "").contains("lan")) {
            return false;
        }
        for (String forbid : new String[]{"multicast", "mcast", "iptv", "igmp", "voip", "voice", "sip",
                "wifi", "wlan", "ssid", "stats", "untag", "group", "policy", "rule", "map", "port",
                "bridge", "switch"}) {
            if (objLow.contains(forbid)) {
                return false;
            }
        }
        return true;
    }

    /** 在连接参数里找 VLAN 值（后缀匹配 + 安全叶子名校验） */
    private static String findSafeWanVlanParam(Map<String, Object> params, String suffixLower) {
        for (Map.Entry<String, Object> e : params.entrySet()) {
            String rawKey = e.getKey();
            if (rawKey == null || rawKey.contains(".") || !isSafeWanVlanLeafName(rawKey)
                    || !rawKey.toLowerCase(Locale.ROOT).endsWith(suffixLower)
                    || e.getValue() == null || String.valueOf(e.getValue()).isBlank()) {
                continue;
            }
            return String.valueOf(e.getValue());
        }
        return null;
    }

    /**
     * 是否为安全的 VLAN 叶子名：名字含 vlan（或 vid 形态），排除组播/IPTV/统计/使能等非 VLAN 值叶子，
     * 且后缀必须是 vlan 系（vlan/vlanid/vlanidmark/vlan_id/vlanmuxid/vlanmark/vlantag/vid）。
     */
    private static boolean isSafeWanVlanLeafName(String leafName) {
        if (leafName == null || leafName.isBlank() || leafName.contains(".")) {
            return false;
        }
        String low = leafName.toLowerCase(Locale.ROOT);
        boolean isVidLeaf = low.equals("vid") || low.endsWith("_vid") || low.endsWith("-vid");
        if ((!low.contains("vlan") && !isVidLeaf) || low.replace("vlan", "").contains("lan")) {
            return false;
        }
        for (String forbid : new String[]{"multicast", "mcast", "iptv", "igmp", "mode", "enable",
                "disable", "prio", "802", "pbit", "cos", "bind", "untag", "status", "type", "stats",
                "list", "num", "count", "max", "min", "eth", "ssid", "port", "bridge", "switch",
                "trans", "policy", "range", "map", "group", "remark", "dscp", "rule"}) {
            if (low.contains(forbid)) {
                return false;
            }
        }
        return low.endsWith("vlan") || low.endsWith("vlanid") || low.endsWith("vlanidmark")
                || low.endsWith("vlan_id") || low.endsWith("vlanmuxid") || low.endsWith("vlanmark")
                || low.endsWith("vlantag") || isVidLeaf;
    }

    /** WAN 连接的 ServiceList：先精确叶子名（各厂商私有前缀），再从参数里后缀匹配 */
    private static String extractWanServiceList(DeviceData data, String prefix, Map<String, Object> params) {
        for (String leaf : new String[]{"ServiceList", "X_CT-COM_ServiceList", "X_CMCC_ServiceList",
                "X_HW_SERVICELIST", "X_CTC_ServiceList", "X_CU-COM_ServiceList", "X_CU_ServiceList",
                "X_CUC_ServiceList", "X_UNICOM_ServiceList", "X_ZTE-COM_ServiceList", "X_CBN_ServiceList"}) {
            String v = data.value(prefix + leaf);
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        for (Map.Entry<String, Object> entry : params.entrySet()) {
            String rawKey = entry.getKey();
            if (rawKey == null || rawKey.contains(".")) {
                continue;
            }
            String k = rawKey.toLowerCase(Locale.ROOT);
            if (k.endsWith("servicelist") && !k.contains("exservice") && !k.contains("specialservice")
                    && entry.getValue() != null && !String.valueOf(entry.getValue()).isBlank()) {
                return String.valueOf(entry.getValue()).trim();
            }
        }
        return null;
    }

    /**
     * 子树参数紧凑化（展示用）：剔除统计/关联设备/编解码等噪音子树和密码类叶子，
     * 值做 SIP URI 脱敏（sip:password@host → sip:******@host）。
     */
    public static Map<String, Object> compactSubtreeParams(DeviceData data, String prefix) {
        Map<String, Object> params = new LinkedHashMap<>();
        for (String p : data.leaves(prefix)) {
            String rel = p.substring(prefix.length());
            if (rel.isEmpty() || rel.startsWith("Stats.") || rel.contains(".Stats.")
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
            if (v == null || v.isBlank()) {
                continue;
            }
            params.put(rel, sanitizeSipUri(v));
        }
        return params;
    }

    /**
     * SIP URI 脱敏：userinfo（冒号到 @ 之间的密码）替换为 ******，其余保持原样。
     * 不是 sip(s): URI 或没有 userinfo 时原样返回。
     */
    public static String sanitizeSipUri(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        String low = raw.toLowerCase(Locale.ROOT);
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

    /**
     * 地址协议类型：IPv4 / IPv6 / IPv4+IPv6，判不出来返回 null（master DeviceBusinessService 口径）。
     * 只认设备申报的 IPMode 类字段（各厂商私有名：X_CMCC_IPMode / X_CT-COM_IPMode /
     * IPProtocolVersion / X_HUAWEI_IPMode / X_ZTE_IPMode ...），值 1/2/3 或标准写法；
     * 认不出绝不把 ConnectionType 的 IP_Routed/IP_Bridged 之类原样当协议显示。
     * 没上报 IPMode 时才按实锤证据推断：IPv4 有效外网地址 / IPv6 状态 Connected / IPv6 地址。
     */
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

    /** 取该连接上报的 IPMode 类字段值（键名匹配，覆盖任意厂商私有前缀） */
    private static String firstIpMode(Map<String, Object> params) {
        for (Map.Entry<String, Object> e : params.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().toLowerCase(Locale.ROOT);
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

    /** 协议值归一：1/2/3 → IPv4/IPv6/IPv4+IPv6；其它写法只认标准关键字，认不出返回 null */
    private static String normalizeIpMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String v = raw.trim();
        switch (v) {
            case "1":
                return "IPv4";
            case "2":
                return "IPv6";
            case "3":
                return "IPv4+IPv6";
            default:
                break;
        }
        String low = v.toLowerCase(Locale.ROOT);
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
        return null; // 不回显乱七八糟的原值
    }

    /** 是否拿到了可用的 IPv4 地址（master hasIpv4 口径） */
    private static boolean hasIpv4(Map<String, Object> params) {
        for (Map.Entry<String, Object> e : params.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().toLowerCase(Locale.ROOT);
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

    /** IPv6 侧是否真的起来了：连接状态 Connected/Up，或分配到合法 IPv6 地址（排除 MAC 形态） */
    private static boolean hasIpv6(Map<String, Object> params) {
        for (Map.Entry<String, Object> e : params.entrySet()) {
            String k = e.getKey() == null ? "" : e.getKey().toLowerCase(Locale.ROOT);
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

    /** 值是否为 IPv6 地址形态；MAC（6 段两位十六进制）不算 */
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

    /** LAN 口清单：统一走 LanPortCatalog（设备申报口径），不再各自枚举 */
    private List<Map<String, Object>> lanList(DeviceData data, String root) {
        return LanPortCatalog.enumerate(data, root);
    }

    private List<Map<String, Object>> wifiList(DeviceData data, String root) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (BusinessPaths.isTr181(root)) {
            String ssidBase = "Device.WiFi.SSID.";
            for (int i : data.instances(ssidBase)) {
                String ssidPath = ssidBase + i + ".";
                String apPath = findApForSsid(data, i);
                String radioBand = bandOfTr181(data, ssidPath);
                Boolean en = boolValue(data, ssidPath + "Enable", null);
                String st = data.value(ssidPath + "Status");
                // 有 Status 用 Status，没上报才退回 Enable 推导
                boolean up = st != null && !st.isBlank()
                        ? "Up".equalsIgnoreCase(st) : Boolean.TRUE.equals(en);
                String statusText = st != null && !st.isBlank() ? st : (up ? "Up" : "Down");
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
                        null));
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
                // 频段：各厂商私有 RFBand → OperatingFrequencyBand → Channel → Standard
                String rfBand = orElse(data.value(p + "X_CMCC_RFBand"),
                        orElse(data.value(p + "X_HW_RFBand"),
                                orElse(data.value(p + "X_CT-COM_RFBand"),
                                        orElse(data.value(p + "X_CU-COM_RFBand"),
                                                orElse(data.value(p + "X_CTC_RFBand"),
                                                        orElse(data.value(p + "X_CU_RFBand"),
                                                                orElse(data.value(p + "RFBand"),
                                                                        data.value(p + "OperatingFrequencyBand"))))))));
                String band = bandOfRfBand(rfBand);
                if (band == null) {
                    band = bandOfChannel(data.value(p + "Channel"));
                }
                if (band == null) {
                    band = bandOfTr098(orElse(data.value(p + "Standard"),
                            data.value(p + "OperatingStandards")));
                }
                // 加密：BeaconType=None/Basic 是实锤，先判显式明文/基础加密，再按各厂商 WPA 系叶子取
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
                                        Boolean.FALSE.equals(explicitEncrypted)
                                                ? "None" : data.value(p + "WEPKeyIndex"))));
                if (Boolean.FALSE.equals(explicitEncrypted)) {
                    encVal = "None";
                }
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
                        explicitEncrypted));
            }
        }
        return out;
    }

    private Map<String, Object> wifiEntry(String path, int instance, String ssid, Boolean enabled,
                                          boolean up, String statusText, String band, String encryptionValue,
                                          String keyValue, DeviceData data, Boolean explicitEncrypted) {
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
                : encryptionValue != null && !encryptionValue.isBlank()
                && !"NONE".equalsIgnoreCase(encryptionValue.trim())
                && !"Open".equalsIgnoreCase(encryptionValue.trim());
        out.put("encrypted", encrypted);
        out.put("keyValue", keyValue);
        out.put("params", compactSubtreeParams(data, path));
        return out;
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
                return p.substring(0, p.lastIndexOf('.') + 1);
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
                // LowerLayers 可能已是绝对路径，避免重复拼 Device. 前缀
                String radio = r.startsWith("Device.") ? r : "Device." + r;
                if (!radio.endsWith(".")) {
                    radio += ".";
                }
                String band = data.value(radio + "OperatingFrequencyBand");
                if (band == null || band.isBlank()) {
                    continue;
                }
                return band.contains("2.4") ? "2.4G" : band.contains("5") ? "5.8G" : band;
            }
        }
        return null;
    }

    /**
     * Standard/OperatingStandards 解析频段：逐字符扫描 802.11 代次，
     * ac/a → 5G，b/g → 2.4G，ax/be 两边都有先跳过（双频段判不出返回 null），
     * mixed/auto 这类含混写法不强行判定。
     */
    private String bandOfTr098(String standard) {
        if (standard == null || standard.isBlank()) {
            return null;
        }
        String cleaned = standard.toLowerCase(Locale.ROOT).replace("802.11", "");
        boolean b5 = false;
        boolean b24 = false;
        for (String raw : cleaned.split("[,;/\\s]+")) {
            String t = raw.trim();
            if (t.isEmpty() || "auto".equals(t) || "mixed".equals(t)) {
                continue;
            }
            int i = 0;
            while (i < t.length()) {
                if (t.startsWith("ax", i) || t.startsWith("be", i)) {
                    i += 2;
                    continue;
                }
                if (t.startsWith("ac", i)) {
                    b5 = true;
                    i += 2;
                    continue;
                }
                char c = t.charAt(i++);
                if (c == 'a') {
                    b5 = true;
                    continue;
                }
                if (c == 'b' || c == 'g') {
                    b24 = true;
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

    /** RFBand 换算频段：数字 0/1，也兼容文本 "2.4GHz"/"5G" 写法 */
    private String bandOfRfBand(String rfBand) {
        if (rfBand == null || rfBand.isBlank()) {
            return null;
        }
        String low = rfBand.trim().toLowerCase(Locale.ROOT);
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
                String lineBase = profileBase + profile + ".Line.";
                for (int line : data.instances(lineBase)) {
                    Map<String, Object> entry = sipEntry(data, lineBase + line + ".",
                            profileBase + profile + ".", line);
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
        // 服务器：线路级各写法 → Profile 级各写法，逐级兜底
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

    /** 是否已注册（基于状态文案归一结果） */
    public static boolean isSipRegistered(String status) {
        return "已注册".equals(sipStatusText(status));
    }

    /**
     * 从 SIP 号码原始值里提取纯号码：取 &lt;...&gt; 内部分、剥 sip(s):/tel: 前缀、
     * 截 @ 后域名、截 ; 参数。剥不出有效内容返回 null。
     */
    public static String cleanSipNumber(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        int lt = s.indexOf('<');
        if (lt >= 0) {
            int gt = s.indexOf('>', lt + 1);
            s = gt > lt ? s.substring(lt + 1, gt).trim() : s.substring(lt + 1).trim();
        }
        if (s.isEmpty()) {
            return null;
        }
        String low = s.toLowerCase(Locale.ROOT);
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
        // 有协议前缀或 @ 分隔时，冒号后是端口/密码，去掉
        int colon = s.indexOf(':');
        if (colon >= 0 && (hasScheme || at >= 0)) {
            s = s.substring(0, colon).trim();
        }
        return s.isEmpty() ? null : s;
    }

    /** SIP 注册状态归一成中文文案（覆盖注销中/初始化中等更多设备状态） */
    public static String sipStatusText(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String low = status.trim().toLowerCase(Locale.ROOT);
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
        for (String p : data.allPaths("")) {
            if (p.contains("PON") && p.endsWith(".Mode")) {
                return data.value(p);
            }
        }
        return null;
    }

    private String opticText(DeviceData data) {
        String bestPath = null;
        String bestVal = null;
        String fallbackPath = null;
        String fallbackVal = null;
        for (String p : data.allPaths("")) {
            String v;
            if (!isRxPowerPath(p) || (v = data.value(p)) == null || v.isBlank()) {
                continue;
            }
            String leaf = p.substring(p.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
            if ("rxpower".equals(leaf)) {
                bestPath = p;
                bestVal = v;
                break;
            }
            if (fallbackPath != null) {
                continue;
            }
            fallbackPath = p;
            fallbackVal = v;
        }
        String chosenPath = bestPath != null ? bestPath : fallbackPath;
        String chosenVal = bestVal != null ? bestVal : fallbackVal;
        return formatRxPowerText(chosenPath, chosenVal);
    }

    /** 从台账页 biz 参数里挑收光功率条目：优先叶子名恰为 RxPower 的，否则第一条收光类 */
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
            String leaf = k.substring(k.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
            if ("rxpower".equals(leaf)) {
                return e;
            }
            if (fallback == null) {
                fallback = e;
            }
        }
        return fallback;
    }

    /** 台账页收光值（只取值不带文案） */
    public static String pickRxPowerValue(Map<String, String> bizParams) {
        Map.Entry<String, String> e = pickRxPowerEntry(bizParams);
        return e == null ? null : e.getValue();
    }

    /**
     * 是否收光功率类路径：排除阈值/告警类和 High/Low/Min/Max 修饰叶子；
     * RxPower 叶子直接认，SignalLevel 叶子只在光/PON/收发器路径下认。
     */
    private static boolean isRxPowerPath(String fullPath) {
        if (fullPath == null || fullPath.isBlank()) {
            return false;
        }
        String lower = fullPath.toLowerCase(Locale.ROOT);
        if (lower.contains("threshold") || lower.contains("alarm") || lower.contains("warn")) {
            return false;
        }
        int dot = lower.lastIndexOf('.');
        String leaf = dot < 0 ? lower : lower.substring(dot + 1);
        if (leaf.contains("high") || leaf.contains("low") || leaf.contains("min") || leaf.contains("max")) {
            return false;
        }
        if (leaf.endsWith("rxpower")) {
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
     * 收光功率文案化。各厂商原始值形态不一：裸 dBm 负数、mW/uW、0~65535 的内部整数
     * （XPON TransceiverRxPower 是 0.1dB 步进，其余按量级猜 -x.xx dBm / -x.x dB）、
     * "收光 -18.5dBm" 带单位等。判不出返回 null，无光（-inf/超界）返回"收光 无光"。
     */
    public static String formatRxPowerText(String path, String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        String low = s.toLowerCase(Locale.ROOT);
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
            if (v <= 0) {
                return "收光 无光";
            }
            dbm = 10.0 * Math.log10(v);
        } else if ("uw".equals(explicitUnit)) {
            if (v <= 0) {
                return "收光 无光";
            }
            dbm = 10.0 * Math.log10(v / 1000.0);
        } else {
            // 无单位：正数是内部编码值，负数是裸 dBm 或定标整数
            if (v == 0) {
                return "收光 无光";
            }
            if (path != null && path.contains(".XPON.") && path.toLowerCase(Locale.ROOT).endsWith(".transceiver.rxpower")) {
                // 华为 XPON TransceiverRxPower：0.1dB 步进
                dbm = v / 10.0;
            } else if (v < 0) {
                dbm = v > -50 ? v : (v >= -4000 ? v / 100 : v / 1000);
            } else {
                if (v >= 65534) {
                    return null;
                }
                dbm = v < 1 ? 10.0 * Math.log10(v) : 10.0 * Math.log10(v / 10000.0);
            }
        }
        if (Double.isNaN(dbm) || Double.isInfinite(dbm) || dbm <= -40) {
            return "收光 无光";
        }
        return String.format(Locale.ROOT, "收光 %.2f dBm", dbm);
    }

    /** 设备 MAC：优先设备信息/WAN 连接/以太网配置里的权威 MAC，排除 Hosts/关联设备里的邻居 MAC */
    private String deviceMac(DeviceData data, String root) {
        String fallback = null;
        for (String p : data.allPaths("")) {
            String v;
            if ((!p.endsWith(".MACAddress") && !p.endsWith(".BaseMACAddress") && !p.endsWith(".MacAddress"))
                    || p.contains(".Hosts.") || p.contains(".AssociatedDevice.") || p.contains(".NeighborAP.")
                    || (v = data.value(p)) == null || v.isBlank()) {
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
