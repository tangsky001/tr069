/**
 * @author: tangsky001
 * @date:   2026年11月26日
 *
 */

package com.PilotACS.cpe.store;

import com.PilotACS.cpe.model.CpeParam;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * SQLite 参数树落库白名单：cpe_device_param / cpe_model_param 仅保留 6 大核心业务参数树
 * （WAN 连接、WiFi、SIP、LAN 网口、Telnet LAN/WAN 侧、超级管理员）及少量运行必需基础节点
 * （ManagementServer、DeviceInfo 身份/运行时间、PON 上行与收光功率、LOID、OTHER 轻量管理开关），
 * 彻底剔除统计、邻区、主机表、编解码、软件模块、诊断等全量噪声，将单台光猫落库体积从 ~1MB 压缩至 ~30–45KB。
 */
public final class ParamTreeFilter {

    private ParamTreeFilter() {
    }

    /** 全局噪声/高频遥测/无关大表子串（小写匹配，一票否决；.hosts. 单独按白名单精细放行核心终端叶） */
    private static final String[] NOISE_SUBSTRINGS = {
            ".stats.", ".associateddevice.", ".wmmparameter.", ".neighborap.",
            ".portmapping.", ".porttriggering.",
            ".codec.", ".voiceprocessing.", ".callingfeatures.",
            ".phyinterface.", ".eventsubscribe.", ".tone.", ".buttonmap.", ".ringer.", ".session.",
            ".wepkey.", ".diagnostics.", "ippingdiagnostics", "traceroutediagnostics",
            "downloaddiagnostics", "uploaddiagnostics", "iaddiagnostics",
            ".softwaremodules.", ".laninterfaces.", ".uplinkqos.", ".queuemanagement.",
            ".layer3forwarding.", ".dhcpconditionalservingpool.", ".dhcpstaticaddress.",
            ".usb.", ".upnp.", ".dlna.", ".storageservice.", ".time.",
            ".parentalctrl.", ".macfilter", ".ipfilter", ".portalmanagement.", ".algability.",
            ".loopbackdetection.", ".routeradvertisement.", ".dhcpv6server.", ".ipv6config.",
            ".dataspeedlimit", ".hostcustomise", ".autoresetconfig", ".ddnsconfiguration",
            ".dhcpoption", ".dslite", ".aftr", ".nptv6", ".monitor.", ".alarm.",
            ".memorystatus.", ".flashstatus.", ".processstatus.",
            ".faxt38.", ".g711fax.", ".rtp.", "_h248.", "_ims.", "lastregistererror",
            ".tests.", ".capabilities."
    };

    private static final Pattern EXTRA_PSK_INSTANCE = Pattern.compile("\\.presharedkey\\.(?:[2-9]|[1-9]\\d+)\\.");
    private static final Pattern USER_INSTANCE = Pattern.compile("\\.(?:users\\.)?user\\.\\d+\\.");

    private static final Pattern OBJ_DEV_INST = Pattern.compile("\\.(wandevice|landevice|voiceservice)\\.\\d+\\.$");
    private static final Pattern OBJ_WAN_CD = Pattern.compile("\\.wanconnectiondevice\\.(\\d+\\.)?$");
    private static final Pattern OBJ_WAN_CONN = Pattern.compile("\\.wanconnectiondevice\\.\\d+\\.(wanipconnection|wanpppconnection)\\.(\\d+\\.)?$");
    private static final Pattern OBJ_WAN_LINK = Pattern.compile("\\.wanconnectiondevice\\.\\d+\\.[^.]+(linkconfig|vlanconfig)\\.$");
    private static final Pattern OBJ_WAN_OPTIC = Pattern.compile("\\.wandevice\\.\\d+\\.(wancommoninterfaceconfig|[^.]*(gpon|epon|pon|optic)[^.]*)\\.$");
    private static final Pattern OBJ_WIFI = Pattern.compile("\\.(lan)?wlanconfiguration\\.(\\d+\\.((presharedkey\\.1\\.|wps\\.)?))?$");
    private static final Pattern OBJ_LAN = Pattern.compile("\\.lanethernetinterface(config)?\\.(\\d+\\.)?$");
    private static final Pattern OBJ_LAN_HOST = Pattern.compile("\\.lanhostconfigmanagement\\.((ipinterface\\.(\\d+\\.)?)?)$");
    private static final Pattern OBJ_SIP = Pattern.compile("\\.voiceprofile\\.(\\d+\\.(sip\\.|numberingplan\\.|line\\.(\\d+\\.(sip\\.)?)?)?)?$");
    private static final Pattern OBJ_TR181_IF = Pattern.compile("\\.(ip|ppp|ethernet|optical)\\.interface\\.\\d+\\.(ipv4address\\.(\\d+\\.)?)?$");
    private static final Pattern OBJ_TR181_DHCPV4 = Pattern.compile("^device\\.dhcpv4\\.(server\\.(pool\\.(\\d+\\.)?)?)?$");
    private static final Pattern OBJ_TR181_WIFI = Pattern.compile("\\.wifi\\.(radio|ssid|accesspoint)\\.\\d+\\.(security\\.)?$");
    private static final Pattern OBJ_TR098_HOSTS = Pattern.compile("^internetgatewaydevice\\.landevice\\.\\d+\\.hosts\\.(host\\.(\\d+\\.)?)?$");
    private static final Pattern OBJ_TR181_HOSTS = Pattern.compile("^device\\.hosts\\.(host\\.(\\d+\\.)?)?$");
    private static final Pattern LEAF_TR098_HOST = Pattern.compile("^internetgatewaydevice\\.landevice\\.\\d+\\.hosts\\.host\\.\\d+\\.([^.]+)$");
    private static final Pattern LEAF_TR181_HOST = Pattern.compile("^device\\.hosts\\.host\\.\\d+\\.([^.]+)$");
    private static final Pattern OBJ_ADMIN_TELNET = Pattern.compile(
            "(telecomaccount|[._]useraccount(\\.\\d+)?|x_cu(-com)?_function(\\.web|\\.telnet)?|"
                    + "webuserinfo(\\.\\d+)?|cliuserinfo(\\.\\d+)?|clitelnetaccess|servicemanage|"
                    + "x_hw_security(\\.aclservices)?|userinterface\\.remoteaccess|\\.user(\\.\\d+)?)\\.$");

    private static final Set<String> ROOT_OBJECTS = Set.of(
            "internetgatewaydevice.", "device.",
            "internetgatewaydevice.deviceinfo.", "device.deviceinfo.",
            "internetgatewaydevice.managementserver.", "device.managementserver.",
            "internetgatewaydevice.wandevice.", "internetgatewaydevice.landevice.",
            "internetgatewaydevice.services.", "internetgatewaydevice.services.voiceservice.",
            "device.services.", "device.services.voiceservice.",
            "internetgatewaydevice.userinterface.", "device.userinterface.",
            "device.ip.", "device.ip.interface.", "device.ppp.", "device.ppp.interface.",
            "device.ethernet.", "device.ethernet.interface.",
            "device.optical.", "device.optical.interface.",
            "device.wifi.", "device.wifi.radio.", "device.wifi.ssid.", "device.wifi.accesspoint.");

    private static final Set<String> WAN_EXACT_LEAVES = Set.of(
            "enable", "name", "connectiontype", "possibleconnectiontypes",
            "addressingtype", "ipaddressingtype", "connectionstatus",
            "externalipaddress", "subnetmask", "defaultgateway", "dnsservers",
            "macaddress", "natenabled", "maxmtusize", "maxmrusize", "uptime",
            "username", "password", "connectiontrigger", "remoteipaddress",
            "lowerlayers", "upstream", "status", "mode", "linktype", "destinationaddress",
            "x_hw_ipv4enable", "x_hw_ipv6enable", "x_hw_pri", "x_hw_pripolicy",
            "x_hw_vlan", "x_hw_vlanenable", "x_hw_multicastvlan",
            "ipv6address", "ipaddress");

    private static final Set<String> WIFI_EXACT_LEAVES = Set.of(
            "enable", "status", "ssid", "bssid", "macaddress", "name", "lowerlayers",
            "channel", "autochannelenable", "possiblechannels",
            "standard", "operatingstandards", "supportedstandards",
            "wirelessmode", "wifimode", "beacontype",
            "basicencryptionmodes", "basicauthenticationmode",
            "wpaencryptionmodes", "wpaauthenticationmode",
            "ieee11iencryptionmodes", "ieee11iauthenticationmode",
            "ssidadvertisementenabled", "radioenabled", "transmitpower",
            "operatingfrequencyband", "supportedfrequencybands", "rfband", "wifiband",
            "operatingchannelbandwidth", "channelwidth", "isolationenable",
            "keypassphrase", "presharedkey", "ssidreference", "modeenabled",
            "hidessid", "x_hw_ht20", "x_hw_wlanforguest",
            "totalassociations", "associateddevicenumberofentries", "x_hw_totalassociations");

    /** 光猫下挂终端 Hosts 表轻量白名单（仅保留识别 WiFi/LAN 终端数量与明细所需的紧凑字段，避免噪声膨胀） */
    private static final Set<String> HOST_CLIENT_LEAVES = Set.of(
            "active", "interfacetype", "layer2interface", "ipaddress",
            "macaddress", "physaddress", "hostname", "addresssource",
            "x_hw_port", "x_ct-com_port", "x_cmcc_port", "x_zte-com_port",
            "port", "portid");

    private static final Set<String> LAN_EXACT_LEAVES = Set.of(
            "enable", "status", "ethernetlinkstatus", "macaddress",
            "maxbitrate", "x_hw_maxbitrate", "currentbitrate",
            "duplexmode", "autonegotiate", "maxspeed", "name", "upstream");

    private static final Set<String> LAN_HOST_EXACT_LEAVES = Set.of(
            "dhcpserverconfigurable", "dhcpserverenable", "dhcpleasetime", "leasetime",
            "minaddress", "maxaddress", "subnetmask", "dnsservers", "x_hw_dnslist",
            "iprouters", "domainname", "enable", "macaddress", "interface",
            "ipinterfaceipaddress", "ipinterfacesubnetmask", "ipinterfaceaddressingtype",
            "ipaddress");

    private static final Set<String> SIP_EXACT_LEAVES = Set.of(
            "enable", "name", "digitmap", "digitmapenable", "minimumnumberofdigits",
            "directorynumber", "phonenumber", "status", "sipregisterstatus", "registerstatus",
            "uri", "sip_uri", "authusername", "authpassword",
            "registrarserver", "registrarserverport",
            "proxyserver", "proxyserverport",
            "outboundproxy", "outboundproxyport",
            "useragentdomain", "useragentport",
            "standbyregistrarserver", "standbyregistrarserverport");

    private static final Set<String> MGMT_LEAVES = Set.of(
            "url", "username", "password",
            "connectionrequesturl", "connectionrequestusername", "connectionrequestpassword",
            "periodicinformenable", "periodicinforminterval", "parameterkey");

    private static final Set<String> DEVINFO_LEAVES = Set.of(
            "manufacturer", "manufactureroui", "productclass", "modelname",
            "serialnumber", "hardwareversion", "softwareversion", "uptime",
            "accesstype", "x_hw_upportmode", "x_hw_operatorid", "x_zte-com_operatorid",
            "x_hw_loid", "basemacaddress", "macaddress", "devicesummary");

    private static final Set<String> GLOBAL_ADMIN_TELNET_LEAVES = Set.of(
            "telnetenable", "telnetlanenable", "telnetwanenable", "telnetusername",
            "telnetpassword", "telnetport", "telnetwanaccess", "wanaccess",
            "remoteaccess", "wanremoteaccess", "httpwanenable",
            "adminname", "adminusername", "superusername", "supername",
            "adminpassword", "superpassword", "loid", "logicalid", "loidpassword");

    private static final Set<String> USER_INST_LEAVES = Set.of(
            "username", "password", "userpassword", "enable", "level", "privilege",
            "adminname", "adminusername", "adminpassword",
            "superusername", "supername", "superpassword");

    /** 属于噪声/统计/无关大表子树 */
    public static boolean isNoise(String path) {
        if (path == null || path.isBlank()) {
            return true;
        }
        String low = path.toLowerCase(Locale.ROOT);
        for (String s : NOISE_SUBSTRINGS) {
            if (low.contains(s)) {
                return true;
            }
        }
        String trimmed = low.endsWith(".") ? low.substring(0, low.length() - 1) : low;
        int start = 0;
        while (start < trimmed.length()) {
            int dot = trimmed.indexOf('.', start);
            String seg = dot < 0 ? trimmed.substring(start) : trimmed.substring(start, dot);
            if ("stats".equals(seg) || seg.endsWith("_stats") || seg.endsWith("-stats")) {
                return true;
            }
            if (dot < 0) {
                break;
            }
            start = dot + 1;
        }
        if (low.contains(".presharedkey.") && EXTRA_PSK_INSTANCE.matcher(low).find()) {
            return true;
        }
        if (low.contains(".wps.") && !low.endsWith(".wps.") && !low.endsWith(".wps.enable")) {
            return true;
        }
        if (low.contains(".hosts.") && !isAllowedHostPath(low)) {
            return true;
        }
        return false;
    }

    /** 仅放行 TR-098 / TR-181 Hosts 表的核心对象与终端识别叶 */
    private static boolean isAllowedHostPath(String low) {
        if (low.endsWith(".")) {
            return OBJ_TR098_HOSTS.matcher(low).matches() || OBJ_TR181_HOSTS.matcher(low).matches();
        }
        if (low.endsWith(".hosts.hostnumberofentries")
                && (low.startsWith("internetgatewaydevice.landevice.") || low.equals("device.hosts.hostnumberofentries"))) {
            return true;
        }
        java.util.regex.Matcher m98 = LEAF_TR098_HOST.matcher(low);
        if (m98.matches()) {
            return HOST_CLIENT_LEAVES.contains(m98.group(1));
        }
        java.util.regex.Matcher m181 = LEAF_TR181_HOST.matcher(low);
        if (m181.matches()) {
            return HOST_CLIENT_LEAVES.contains(m181.group(1));
        }
        return false;
    }

    /** 判断一条参数（对象或叶子）是否属于白名单允许落库范围 */
    public static boolean keep(String path) {
        if (path == null || path.isBlank() || isNoise(path)) {
            return false;
        }
        String low = path.toLowerCase(Locale.ROOT);
        if (path.endsWith(".")) {
            return keepObject(low);
        }
        int lastDot = low.lastIndexOf('.');
        String leaf = lastDot < 0 ? low : low.substring(lastDot + 1);

        // 1. WAN 连接参数树（TR-098 WANConnectionDevice / TR-181 IP/PPP Interface）
        if (low.contains(".wanconnectiondevice.")) {
            return keepWanLeaf(low, leaf);
        }
        if (low.startsWith("device.ip.interface.") || low.startsWith("device.ppp.interface.")) {
            return WAN_EXACT_LEAVES.contains(leaf) || leaf.contains("vlan") || leaf.endsWith("servicelist");
        }

        // 2. WiFi 参数树（TR-098 WLANConfiguration / TR-181 WiFi）
        if (low.contains(".wlanconfiguration.") || low.contains(".lanwlanconfiguration.")) {
            return keepWifiLeaf(leaf);
        }
        if (low.startsWith("device.wifi.")) {
            return WIFI_EXACT_LEAVES.contains(leaf);
        }

        // 3. LAN 网口与 LAN 局域网 DHCP/IP 参数树（TR-098 LANEthernetInterface(Config) & LANHostConfigManagement / TR-181 Ethernet & DHCPv4）
        if (low.contains(".lanethernetinterfaceconfig.") || low.contains(".lanethernetinterface.")
                || low.startsWith("device.ethernet.interface.")) {
            return LAN_EXACT_LEAVES.contains(leaf);
        }
        if (low.contains(".lanhostconfigmanagement.")) {
            if (low.contains(".ipinterface.") && !low.contains(".ipinterface.1.")) {
                return false;
            }
            return LAN_HOST_EXACT_LEAVES.contains(leaf);
        }
        if (low.startsWith("device.dhcpv4.server.pool.")) {
            return LAN_HOST_EXACT_LEAVES.contains(leaf);
        }
        if (low.contains(".hosts.")) {
            return isAllowedHostPath(low);
        }

        // 4. SIP 语音参数树（Services.VoiceService）
        if (low.contains(".voiceservice.")) {
            return keepSipLeaf(leaf);
        }

        // 5. Telnet（LAN/WAN 侧）与超级管理员参数树
        if (low.contains("telecomaccount.") || low.contains(".x_cu_function.web.")
                || low.contains(".x_cu-com_function.web.") || low.contains(".x_cu_function.telnet.")
                || low.contains(".x_cu-com_function.telnet.")
                || low.contains("webuserinfo.") || low.contains("cliuserinfo.")
                || low.contains("clitelnetaccess.") || low.contains("servicemanage.")
                || low.contains(".x_hw_security.aclservices.") || low.contains(".userinterface.remoteaccess.")) {
            return true;
        }
        if (low.contains("useraccount.")) {
            return USER_INST_LEAVES.contains(leaf) || GLOBAL_ADMIN_TELNET_LEAVES.contains(leaf);
        }
        if (USER_INSTANCE.matcher(low).find()) {
            return USER_INST_LEAVES.contains(leaf);
        }
        if (GLOBAL_ADMIN_TELNET_LEAVES.contains(leaf)
                || leaf.endsWith("adminname") || leaf.endsWith("adminusername") || leaf.endsWith("adminpassword")
                || leaf.endsWith("superusername") || leaf.endsWith("superpassword")
                || leaf.endsWith("telnetenable") || leaf.endsWith("telnetusername")
                || leaf.endsWith("telnetpassword") || leaf.endsWith("telnetport")
                || leaf.endsWith("telnetwanenable") || leaf.endsWith("telnetlanenable")) {
            return true;
        }

        // 6. CWMP 管理通道（反向唤醒与初始化必需，仅 9 个核心叶）
        if (low.contains(".managementserver.")) {
            return MGMT_LEAVES.contains(leaf) && low.endsWith(".managementserver." + leaf);
        }

        // 7. DeviceInfo 身份/运行时间/上行模式/运营商标识 + 轻量管理开关
        if (low.contains(".deviceinfo.")) {
            if (low.endsWith(".deviceinfo." + leaf) && DEVINFO_LEAVES.contains(leaf)) {
                return true;
            }
            if (low.contains("syslog.") && "enable".equals(leaf)) {
                return true;
            }
            if (low.contains("mwband.") && ("enable".equals(leaf) || "mode".equals(leaf))) {
                return true;
            }
            if (low.contains("ledcontrol.") || "x_hw_ledstate".equals(leaf) || "x_cmcc_ledenable".equals(leaf)) {
                return true;
            }
        }

        // 8. PON 上行类型与光功率（台账列表/筛选必需）
        if (low.endsWith(".wancommoninterfaceconfig.wanaccesstype")) {
            return true;
        }
        if (low.contains("gponinterfaceconfig.") || low.contains("eponinterfaceconfig.")
                || low.contains("opticalinterfaceconfig.") || low.contains("poninterfaceconfig.")
                || low.startsWith("device.optical.interface.") || low.startsWith("device.xpon.")) {
            if (!low.contains("threshold") && !low.contains("alarm") && !low.contains("warn")
                    && !leaf.contains("high") && !leaf.contains("low")
                    && !leaf.contains("min") && !leaf.contains("max")) {
                if (leaf.endsWith("rxpower") || "signallevel".equals(leaf) || "opticalsignallevel".equals(leaf)
                        || "txpower".equals(leaf) || "mode".equals(leaf) || "status".equals(leaf)
                        || leaf.endsWith("ponmode") || leaf.endsWith("pontype")) {
                    return true;
                }
            }
        }
        if (leaf.endsWith("ponmode") || leaf.endsWith("pontype") || ("mode".equals(leaf) && low.contains("pon"))) {
            return true;
        }

        // 9. LOID 认证叶子 & OTHER 模板轻量开关
        if (low.contains("userinfo.") && ("username".equals(leaf) || "userid".equals(leaf)
                || "loid".equals(leaf) || "logicalid".equals(leaf) || "password".equals(leaf))) {
            return true;
        }
        if ((low.contains("mwband.") && ("enable".equals(leaf) || "mode".equals(leaf)))
                || (low.contains("iptv.") && ("igmpenable".equals(leaf) || "snoopingenable".equals(leaf)
                        || "proxyenable".equals(leaf) || "bridgewanproxyenable".equals(leaf)))
                || (low.contains("multicast.") && ("igmpsnoopingenable".equals(leaf) || "igmpenable".equals(leaf)))
                || leaf.endsWith("igmpenable") || leaf.endsWith("igmpenabled") || leaf.endsWith("igmpmode")
                || low.contains("x_hw_security.x_hw_firewalllevel")
                || (low.contains("firewall") && ("enable".equals(leaf)
                        || leaf.endsWith("firewallenable") || leaf.endsWith("firewallenabled")))
                || (low.contains("wlanshare.") && ("staisolation".equals(leaf) || "portisolation".equals(leaf)))
                || low.contains("ledcontrol") || leaf.contains("ledstate") || leaf.contains("ledenable")
                || (low.contains("roaming") && ("enable".equals(leaf) || "threshold24g".equals(leaf)
                        || "threshold5g".equals(leaf) || "threshold58g".equals(leaf) || leaf.contains("roaming")))
                || low.contains("cmcc_wifi_signalthr.switch")) {
            return true;
        }
        return false;
    }

    private static boolean keepObject(String low) {
        if (ROOT_OBJECTS.contains(low)) {
            return true;
        }
        return OBJ_DEV_INST.matcher(low).find()
                || OBJ_WAN_CD.matcher(low).find()
                || OBJ_WAN_CONN.matcher(low).find()
                || OBJ_WAN_LINK.matcher(low).find()
                || OBJ_WAN_OPTIC.matcher(low).find()
                || OBJ_WIFI.matcher(low).find()
                || OBJ_LAN.matcher(low).find()
                || OBJ_LAN_HOST.matcher(low).find()
                || OBJ_SIP.matcher(low).find()
                || OBJ_TR181_IF.matcher(low).find()
                || OBJ_TR181_DHCPV4.matcher(low).find()
                || OBJ_TR181_WIFI.matcher(low).find()
                || OBJ_TR098_HOSTS.matcher(low).matches()
                || OBJ_TR181_HOSTS.matcher(low).matches()
                || OBJ_ADMIN_TELNET.matcher(low).find();
    }

    private static boolean keepWanLeaf(String low, String leaf) {
        if (WAN_EXACT_LEAVES.contains(leaf)) {
            return true;
        }
        if (leaf.endsWith("servicelist") && !leaf.contains("exservice") && !leaf.contains("specialservice")) {
            return true;
        }
        if (leaf.contains("vlan") || leaf.contains("802-1p") || leaf.contains("802_1p") || leaf.contains("8021p")
                || leaf.contains("pripolicy") || leaf.contains("ipmode") || leaf.contains("ipprotocol")
                || leaf.contains("ipversion") || leaf.contains("laninterface") || leaf.contains("bindphyport")
                || leaf.contains("bindlanport") || leaf.contains("laninterfacebind") || leaf.contains("multicastvlan")) {
            return true;
        }
        if (low.contains(".x_hw_lanbind.")) {
            return true;
        }
        if ("vid".equals(leaf) || leaf.endsWith("_vid") || leaf.endsWith("-vid")
                || leaf.endsWith("_pri") || leaf.endsWith("priority")
                || leaf.endsWith("_mode") || leaf.endsWith("vlanmode")) {
            return true;
        }
        if (leaf.contains("ipv6") && (leaf.endsWith("status") || leaf.endsWith("address")
                || leaf.endsWith("enable") || leaf.endsWith("prefix") || leaf.endsWith("prefixlist"))) {
            return !leaf.contains("alias") && !leaf.contains("origin") && !leaf.contains("gateway")
                    && !leaf.contains("dns") && !leaf.contains("domain")
                    && !leaf.contains("pltime") && !leaf.contains("vltime")
                    && !leaf.contains("delegation") && !leaf.contains("length");
        }
        return false;
    }

    private static boolean keepWifiLeaf(String leaf) {
        if (WIFI_EXACT_LEAVES.contains(leaf)) {
            return true;
        }
        return leaf.endsWith("apmoduleenable") || leaf.endsWith("radioenable") || leaf.endsWith("radioenabled")
                || leaf.endsWith("rfband") || leaf.endsWith("wifiband")
                || leaf.endsWith("frequencyband") || leaf.endsWith("frequencybands")
                || leaf.endsWith("standard") || leaf.endsWith("standards")
                || leaf.endsWith("wirelessmode") || leaf.endsWith("wifimode")
                || leaf.endsWith("ssidhide") || leaf.endsWith("hidessid") || leaf.endsWith("wpsdisable")
                || leaf.endsWith("powerlevel") || leaf.endsWith("transmitpower") || leaf.endsWith("txpower")
                || leaf.endsWith("channelwidth") || leaf.endsWith("bandwidth")
                || leaf.endsWith("isolationenable")
                || leaf.endsWith("encryptionmodes") || leaf.endsWith("authenticationmode");
    }

    private static boolean keepSipLeaf(String leaf) {
        if (SIP_EXACT_LEAVES.contains(leaf)) {
            return true;
        }
        return leaf.endsWith("servertype") || leaf.endsWith("mindigits")
                || leaf.endsWith("disablespecialdial") || leaf.endsWith("useragentdomain")
                || leaf.endsWith("registrarserver") || leaf.endsWith("registrarserverport")
                || leaf.endsWith("registrarserver2") || leaf.endsWith("registrarserverport2")
                || leaf.endsWith("proxyserver") || leaf.endsWith("proxyserverport")
                || leaf.endsWith("outboundproxy") || leaf.endsWith("outboundproxyport")
                || leaf.endsWith("digitmap");
    }

    /** 必须保留的语义对象行（可写表头与根标记，即使已有子叶也不可省略） */
    private static boolean isEssentialObject(String path) {
        return "InternetGatewayDevice.".equals(path) || "Device.".equals(path)
                || path.endsWith(".WANConnectionDevice.")
                || path.endsWith(".WANIPConnection.")
                || path.endsWith(".WANPPPConnection.")
                || path.endsWith(".WLANConfiguration.")
                || path.endsWith(".LANWLANConfiguration.")
                || path.endsWith("TeleComAccount.")
                || path.endsWith("X_CU_Function.Web.")
                || path.endsWith("X_CU-COM_Function.Web.");
    }

    /**
     * 过滤设备落库参数（fullSync / 存量迁移）：
     * 仅保留实测（ts != TS_UNKNOWN）且命中白名单的参数，并省略已被子叶覆盖的冗余非表对象行，进一步压减单台体积。
     */
    public static List<CpeParam> filterDeviceParams(Collection<CpeParam> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<CpeParam> candidates = new ArrayList<>();
        Set<String> coveredPrefixes = new HashSet<>();
        for (CpeParam p : raw) {
            if (p == null || p.path() == null || p.ts() == CpeParam.TS_UNKNOWN || !keep(p.path())) {
                continue;
            }
            candidates.add(p);
            if (!p.path().endsWith(".")) {
                addAncestorPrefixes(p.path(), coveredPrefixes);
            }
        }
        List<CpeParam> out = new ArrayList<>(candidates.size());
        for (CpeParam p : candidates) {
            if (p.path().endsWith(".") && !isEssentialObject(p.path()) && coveredPrefixes.contains(p.path())) {
                continue;
            }
            out.add(p);
        }
        return out;
    }

    /** 过滤增量脏路径落库参数（跳过 TS_UNKNOWN、非白名单与已被同设备子叶覆盖的冗余非表对象行） */
    public static List<CpeParam> filterDirtyDeviceParams(Map<String, CpeParam> all, Set<String> dirty) {
        if (all == null || all.isEmpty() || dirty == null || dirty.isEmpty()) {
            return List.of();
        }
        Set<String> coveredPrefixes = null;
        List<CpeParam> out = new ArrayList<>();
        for (String path : dirty) {
            CpeParam p = all.get(path);
            if (p == null || p.path() == null || p.ts() == CpeParam.TS_UNKNOWN || !keep(p.path())) {
                continue;
            }
            if (p.path().endsWith(".") && !isEssentialObject(p.path())) {
                if (coveredPrefixes == null) {
                    coveredPrefixes = new HashSet<>();
                    for (CpeParam item : all.values()) {
                        if (item != null && item.path() != null && !item.path().endsWith(".")
                                && item.ts() != CpeParam.TS_UNKNOWN && keep(item.path())) {
                            addAncestorPrefixes(item.path(), coveredPrefixes);
                        }
                    }
                }
                if (coveredPrefixes.contains(p.path())) {
                    continue;
                }
            }
            out.add(p);
        }
        return out;
    }

    /** 计算本批实测叶子所覆盖的非必需对象祖先路径（供增量写顺手清理早前 AddObject 留下的空壳对象行） */
    public static Set<String> coveredNonEssentialAncestors(Collection<CpeParam> inserted) {
        if (inserted == null || inserted.isEmpty()) {
            return Set.of();
        }
        Set<String> prefixes = new HashSet<>();
        for (CpeParam p : inserted) {
            if (p != null && p.path() != null && !p.path().endsWith(".")
                    && p.ts() != CpeParam.TS_UNKNOWN && keep(p.path())) {
                addAncestorPrefixes(p.path(), prefixes);
            }
        }
        prefixes.removeIf(ParamTreeFilter::isEssentialObject);
        return prefixes;
    }

    private static void addAncestorPrefixes(String leafPath, Set<String> prefixes) {
        int idx = leafPath.indexOf('.');
        while (idx >= 0) {
            prefixes.add(leafPath.substring(0, idx + 1));
            idx = leafPath.indexOf('.', idx + 1);
        }
    }
}
