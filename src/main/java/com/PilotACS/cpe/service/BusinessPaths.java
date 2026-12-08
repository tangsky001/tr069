/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.model.DeviceData;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** TR-098 / TR-181 数据模型路径差异收口 */
public final class BusinessPaths {

    public static final String ROOT_TR098 = "InternetGatewayDevice.";
    public static final String ROOT_TR181 = "Device.";

    /** 必探的管理路径 */
    private static final String[] KEY_PARAM_SUFFIXES = {
            "ManagementServer.ConnectionRequestURL",
            "DeviceInfo.SoftwareVersion",
            "DeviceInfo.HardwareVersion",
            "DeviceInfo.ModelName"
    };

    private BusinessPaths() {
    }

    /** 从参数树推断数据模型根节点（支持首次 TR-181 Inform 仅携带 Device.DeviceInfo.* 叶子路径） */
    public static String detectRoot(DeviceData data, String fallback) {
        if (data.has(ROOT_TR098)) {
            return ROOT_TR098;
        }
        if (data.has(ROOT_TR181)) {
            return ROOT_TR181;
        }
        for (String p : data.all().keySet()) {
            if (p.startsWith(ROOT_TR098)) {
                return ROOT_TR098;
            }
            if (p.startsWith(ROOT_TR181)) {
                return ROOT_TR181;
            }
        }
        return fallback == null || fallback.isBlank() ? ROOT_TR098 : fallback;
    }

    /** 会话 Inform 后必 GPV 的关键叶子 */
    public static List<String> keyPaths(String root) {
        List<String> out = new ArrayList<>();
        for (String suffix : KEY_PARAM_SUFFIXES) {
            out.add(root + suffix);
        }
        return out;
    }

    /** 业务域根路径（能力测试/业务采集扫描用，TR-181 与细粒度前缀严格对齐） */
    public static List<String> businessRoots(String root) {
        List<String> out = new ArrayList<>();
        out.add(root + "DeviceInfo.");
        out.add(root + "ManagementServer.");
        boolean tr181 = ROOT_TR181.equals(root);
        if (tr181) {
            out.add(ROOT_TR181 + "IP.Interface.");
            out.add(ROOT_TR181 + "PPP.Interface.");
            out.add(ROOT_TR181 + "Ethernet.Interface.");
            out.add(ROOT_TR181 + "Optical.Interface.");
            out.add(ROOT_TR181 + "XPON.");
            out.add(ROOT_TR181 + "WiFi.");
        } else {
            out.add(root + "WANDevice.");
            out.add(root + "LANDevice.");
        }
        out.add(root + "Services.VoiceService.");
        return out;
    }

    /** 纯业务数据域根路径（不含 Inform 默认携带的 DeviceInfo / ManagementServer，用于空壳判定） */
    public static List<String> dataBusinessRoots(String root) {
        List<String> out = new ArrayList<>();
        boolean tr181 = ROOT_TR181.equals(root);
        if (tr181) {
            out.add(ROOT_TR181 + "IP.Interface.");
            out.add(ROOT_TR181 + "PPP.Interface.");
            out.add(ROOT_TR181 + "Ethernet.Interface.");
            out.add(ROOT_TR181 + "Optical.Interface.");
            out.add(ROOT_TR181 + "XPON.");
            out.add(ROOT_TR181 + "WiFi.");
        } else {
            out.add(root + "WANDevice.");
            out.add(root + "LANDevice.");
        }
        out.add(root + "Services.VoiceService.");
        return out;
    }

    /** 路径是否属于高频噪声/统计/邻区/下挂主机/语音诊断子树（采集与断点续跑时跳过，避免触发数百次无意义 GPV 与 9002/9007 风暴） */
    public static boolean isNoiseSubtree(String path) {
        if (path == null || path.isEmpty()) {
            return false;
        }
        String low = path.toLowerCase(java.util.Locale.ROOT);
        return low.contains(".stats.") || low.endsWith(".stats.")
                || low.contains("_stats.") || low.endsWith("_stats.")
                || low.contains("-stats.") || low.endsWith("-stats.")
                || low.contains(".associateddevice.") || low.endsWith(".associateddevice.")
                || low.contains(".wmmparameter.") || low.endsWith(".wmmparameter.")
                || low.contains(".neighborap.") || low.endsWith(".neighborap.")
                || low.contains(".hosts.") || low.endsWith(".hosts.")
                || low.contains(".portmapping.") || low.endsWith(".portmapping.")
                || low.contains(".codec.") || low.endsWith(".codec.")
                || low.contains(".voiceprocessing.") || low.endsWith(".voiceprocessing.")
                || low.contains(".callingfeatures.") || low.endsWith(".callingfeatures.")
                || low.contains(".phyinterface.") || low.endsWith(".phyinterface.")
                || low.contains(".eventsubscribe.") || low.endsWith(".eventsubscribe.")
                || low.contains(".wepkey.") || low.endsWith(".wepkey.")
                || low.contains(".faxt38.") || low.contains(".g711fax.")
                || low.contains("_h248.") || low.contains("_ims.")
                || (low.contains(".voiceservice.") && (low.contains(".capabilities.") || low.contains(".tests.")))
                || low.contains(".diagnostics.") || low.endsWith(".diagnostics.");
    }

    /** 路径是否带 WiFi/射频词汇 */
    public static boolean wifiHintPath(String path) {
        if (path == null) {
            return false;
        }
        String lower = path.toLowerCase();
        return (lower.contains("wlan") || lower.contains("wifi") || lower.contains("radio"))
                && !lower.contains("neighborap");
    }

    /** 厂商私有 WiFi 子树叶子兜底 */
    public static List<String> vendorWifiLeaves(DeviceData data) {
        List<String> out = new ArrayList<>();
        for (String p : data.allPaths("")) {
            if (!p.endsWith(".") && wifiHintPath(p) && !isNoiseSubtree(p) && data.value(p) == null) {
                out.add(p);
            }
        }
        return out;
    }

    private static final String[] WIFI_BLIND_LEAVES = {"SSID", "Channel", "Standard", "WirelessMode"};

    /** 按实例盲探标准 WLAN 判据叶 */
    public static List<String> blindWifiLeaves(DeviceData data) {
        Set<String> out = new LinkedHashSet<>();
        Pattern obj = Pattern.compile("\\.WLANConfiguration\\.\\d+\\.");
        for (String p : data.allPaths("")) {
            Matcher m = obj.matcher(p);
            if (m.find()) {
                String base = p.substring(0, m.end());
                for (String leaf : WIFI_BLIND_LEAVES) {
                    out.add(base + leaf);
                }
            }
        }
        return new ArrayList<>(out);
    }

    public static String infoRoot(String root) {
        return root + "DeviceInfo.";
    }

    public static String voiceRoot(String root) {
        return root + "Services.VoiceService.";
    }

    public static boolean isTr181(String root) {
        return ROOT_TR181.equals(root);
    }

    /** 枚举 objectPrefix 下的实例 */
    public static List<Integer> instances(DeviceData data, String objectPrefix) {
        return data.instances(objectPrefix);
    }

    /** 匹配正则实例路径：把 {i} 段转成 (\d+) */
    public static Pattern patternOf(String template) {
        String regex = Pattern.quote(template).replace("{i}", "\\E\\d+\\Q")
                .replace("\\Q\\E", "");
        return Pattern.compile(regex);
    }

    /** 找第一个匹配前缀下指定后缀参数的值，如 find(data, "…LANWLANConfiguration.", "{i}.SSID") */
    public static String firstValue(DeviceData data, String prefix, String suffix) {
        for (String p : data.leaves(prefix)) {
            if (p.endsWith(suffix)) {
                return data.value(p);
            }
        }
        return null;
    }
}
