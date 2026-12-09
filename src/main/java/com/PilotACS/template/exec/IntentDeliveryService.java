package com.PilotACS.template.exec;

import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.PilotACS.cpe.model.BrandName;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.model.IspVariant;
import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.cpe.service.BusinessPaths;
import com.PilotACS.cpe.service.ModelProfileService;
import com.PilotACS.cpe.service.TaskService;
import com.PilotACS.cpe.service.TaskWaitRegistry;
import com.PilotACS.cpe.service.ZteWifiPrefixCleaner;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.worklist.service.WorklistVariables;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 意图下发服务：把配置模板的意图字段按 SQLite 机型参数树与实时设备参数树翻译成真实 CWMP RPC 并单会话编排执行。 */
@Service
public class IntentDeliveryService {

    public enum WanRole { MANAGEMENT, NON_MANAGEMENT_VERIFIED, UNKNOWN }
    public record WanPreflight(boolean complete, Set<String> verifiedInstances, long sessionGen) {
        public WanPreflight {
            verifiedInstances = Set.copyOf(verifiedInstances);
        }
    }
    public enum Observation { NOT_OBSERVED, OBSERVED_MATCH, OBSERVED_MISMATCH }

    private record WanContext(String sn, DeviceData live, DeviceData merged, WanPreflight preflight,
                              Set<String> created) { }
    private record VerifiedLanContext(String sn, String lanIfBase, long sessionGen) { }
    private final ThreadLocal<WanContext> wanContext = new ThreadLocal<>();
    private final ThreadLocal<VerifiedLanContext> verifiedLanContext = new ThreadLocal<>();

    /** SPV 等待上限：普通参数包几十秒内应答 */
    private static final long SPV_TIMEOUT_MS = 120_000L;
    /** AddObject / DeleteObject 等待上限：光猫重建 WAN 对象会慢一些 */
    private static final long OBJECT_TIMEOUT_MS = 180_000L;
    /** Reboot 等待上限 */
    private static final long REBOOT_TIMEOUT_MS = 180_000L;

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String[] SERVICE_LIST_LEAVES = {
            "X_HW_SERVICELIST",
            "X_CMCC_ServiceList", "X_CT-COM_ServiceList", "X_CTC_ServiceList",
            "X_CU-COM_ServiceList", "X_CU_ServiceList", "X_CUC_ServiceList",
            "X_UNICOM_ServiceList", "X_ZTE-COM_ServiceList", "X_CBN_ServiceList",
            "ServiceList"
    };

    private static final String[] VLAN_ID_LEAVES = {
            "X_HW_VLAN", "X_CMCC_VLANIDMark", "X_CT-COM_VLANIDMark", "X_CTC_VLANIDMark",
            "X_CU-COM_VLANIDMark", "X_CU-COM_VLANID", "X_CU-COM_VLAN",
            "X_CU_VLAN", "X_CU_VLANIDMark", "X_CU_VLANID",
            "X_CUC_VLANIDMark", "X_CUC_VLANID", "X_UNICOM_VLANIDMark",
            "X_ZTE-COM_VLANID", "X_CBN_VLANIDMark", "VLANIDMark"
    };

    private static final String[] VLAN_PRIO_LEAVES = {
            "X_HW_PRI", "X_CMCC_802-1pMark", "X_CT-COM_802-1pMark", "X_CT-COM_Priority",
            "X_CU-COM_802-1pMark", "X_CU-COM_802_1p", "X_CU-COM_Priority",
            "X_CTC_802-1pMark", "X_CU_802_1p", "X_CU_802-1pMark", "X_CUC_802-1pMark",
            "X_ZTE-COM_8021p", "802-1pMark"
    };

    /** 电信 E8-C / 联通 / 中兴等 WANConnectionDevice 链路层 VLAN 对象候选（仅在无连接层可写 VLAN 叶子时启用） */
    private static final String[] LINK_CONFIG_OBJECTS = {
            "X_CT-COM_WANGponLinkConfig", "X_CT-COM_WANEponLinkConfig",
            "X_CU-COM_WANGponLinkConfig", "X_CU-COM_WANEponLinkConfig",
            "X_CTC_WANGponLinkConfig", "X_CTC_WANEponLinkConfig",
            "X_CU_WANGponLinkConfig", "X_CU_WANEponLinkConfig",
            "X_CUC_WANGponLinkConfig", "X_CUC_WANEponLinkConfig",
            "X_UNICOM_WANGponLinkConfig", "X_UNICOM_WANEponLinkConfig",
            "X_ZTE-COM_WANGponLinkConfig", "X_ZTE-COM_WANEponLinkConfig",
            "WANGponLinkConfig", "WANEponLinkConfig", "WANEthernetLinkConfig",
            "WANDSLLinkConfig"
    };

    private static final String[] LINK_VLAN_LEAVES = {
            "VLANIDMark", "X_CT-COM_VLANIDMark", "X_CT-COM_VLAN",
            "X_CU-COM_VLANIDMark", "X_CU-COM_VLAN", "X_CU-COM_VLANID",
            "X_CTC_VLANIDMark", "X_CU_VLANIDMark", "X_CU_VLAN", "X_CU_VLANID",
            "X_CUC_VLANIDMark", "X_ZTE-COM_VLANID", "VLANID"
    };

    private static final String[] LINK_MODE_LEAVES = {
            "Mode", "X_CT-COM_Mode", "X_CU-COM_Mode", "X_CU_Mode",
            "VLANMode", "X_CT-COM_VLANMode", "X_CU-COM_VLANMode", "X_CU_VLANMode"
    };

    private static final String[] LINK_PRIO_LEAVES = {
            "802-1pMark", "X_CT-COM_802-1pMark", "X_CU-COM_802-1pMark", "X_CU-COM_802_1p",
            "X_CU_802-1pMark", "X_CU_802_1p", "X_CTC_802-1pMark", "VLANPriority", "Priority"
    };

    private static final String[] LINK_VLAN_ENABLE_LEAVES = {
            "X_CU_VLANEnabled", "X_CU_VLANEnable",
            "X_CU-COM_VLANEnabled", "X_CU-COM_VLANEnable",
            "X_CUC_VLANEnabled", "X_CUC_VLANEnable",
            "X_CT-COM_VLANEnabled", "X_CT-COM_VLANEnable",
            "X_CTC_VLANEnabled", "X_CTC_VLANEnable",
            "X_HW_VLANEnable", "X_ZTE-COM_VLANEnable",
            "VLANEnabled", "VLANEnable"
    };

    record LinkConfigRef(String objName, String refLinkBase, String vlanLeaf,
                                 String modeLeaf, String enableLeaf, String prioLeaf,
                                 String taggedMode) {
    }

    private final CpeStore store;
    private final TaskService taskService;
    private final ModelProfileService modelProfileService;
    private final CwmpService cwmpService;
    private final TaskWaitRegistry waitRegistry;
    private final ZteWifiPrefixCleaner zteWifiPrefixCleaner;

    public IntentDeliveryService(CpeStore store, TaskService taskService, ModelProfileService modelProfileService,
                                 CwmpService cwmpService, TaskWaitRegistry waitRegistry) {
        this(store, taskService, modelProfileService, cwmpService, waitRegistry, null);
    }

    @Autowired
    public IntentDeliveryService(CpeStore store, TaskService taskService, ModelProfileService modelProfileService,
                                 CwmpService cwmpService, TaskWaitRegistry waitRegistry,
                                 @Autowired(required = false) ZteWifiPrefixCleaner zteWifiPrefixCleaner) {
        this.store = store;
        this.taskService = taskService;
        this.modelProfileService = modelProfileService;
        this.cwmpService = cwmpService;
        this.waitRegistry = waitRegistry;
        this.zteWifiPrefixCleaner = zteWifiPrefixCleaner;
    }

    /** 单条删除指定 WAN 连接（强制 TR069 保护、单会话执行并按需清理空壳 WANConnectionDevice） */
    public Map<String, Object> deleteWanConnection(String sn, String wanPath, String username) {
        if (wanPath == null || wanPath.isBlank()) {
            throw new BusinessException(400, "缺少要删除的 WAN 连接路径");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("wan_path", wanPath.trim());
        return deliver(sn, "WAN_DELETE", fields, true, username);
    }

    /** 单条就地修改指定 WAN 连接（VLAN / 业务模式 / 端口绑定含跨 WAN 自动互斥解绑 / NAT / MTU / 账密 / 启停，强制 TR069 保护） */
    public Map<String, Object> updateWanConnection(String sn, Map<String, Object> body, String username) {
        if (body == null || body.get("path") == null || String.valueOf(body.get("path")).isBlank()) {
            throw new BusinessException(400, "缺少要修改的 WAN 连接路径(path)");
        }
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("wan_path", String.valueOf(body.get("path")).trim());
        if (body.containsKey("vlanId")) {
            fields.put("vlan_id", body.get("vlanId") == null ? "" : String.valueOf(body.get("vlanId")).trim());
        }
        if (body.containsKey("vlanPriority")) {
            fields.put("vlan_priority", body.get("vlanPriority") == null ? "" : String.valueOf(body.get("vlanPriority")).trim());
        }
        if (body.containsKey("serviceList")) {
            fields.put("service_list", body.get("serviceList") == null ? "" : String.valueOf(body.get("serviceList")).trim());
        }
        if (body.containsKey("ipProtocol")) {
            fields.put("ip_protocol", body.get("ipProtocol") == null ? "" : String.valueOf(body.get("ipProtocol")).trim());
        }
        if (body.containsKey("natEnabled") && body.get("natEnabled") != null) {
            fields.put("nat_enabled", String.valueOf(body.get("natEnabled")));
        }
        if (body.containsKey("mtu")) {
            fields.put("mtu", body.get("mtu") == null ? "" : String.valueOf(body.get("mtu")).trim());
        }
        if (body.containsKey("multicastVlan")) {
            fields.put("multicast_vlan", body.get("multicastVlan") == null ? "" : String.valueOf(body.get("multicastVlan")).trim());
        }
        if (body.containsKey("username")) {
            fields.put("username", body.get("username") == null ? "" : String.valueOf(body.get("username")).trim());
        }
        if (body.containsKey("password")) {
            fields.put("password", body.get("password") == null ? "" : String.valueOf(body.get("password")));
        }
        if (body.containsKey("externalIp")) {
            fields.put("external_ip", body.get("externalIp") == null ? "" : String.valueOf(body.get("externalIp")).trim());
        }
        if (body.containsKey("subnetMask")) {
            fields.put("subnet_mask", body.get("subnetMask") == null ? "" : String.valueOf(body.get("subnetMask")).trim());
        }
        if (body.containsKey("defaultGateway")) {
            fields.put("default_gateway", body.get("defaultGateway") == null ? "" : String.valueOf(body.get("defaultGateway")).trim());
        }
        if (body.containsKey("dnsServers")) {
            fields.put("dns_servers", body.get("dnsServers") == null ? "" : String.valueOf(body.get("dnsServers")).trim());
        }
        if (body.containsKey("enabled") && body.get("enabled") != null) {
            fields.put("enable", String.valueOf(body.get("enabled")));
        }
        if (body.containsKey("bindPorts")) {
            fields.put("bind_ports", body.get("bindPorts"));
            fields.put("__has_bind_ports", true);
        }
        return deliver(sn, "WAN_UPDATE", fields, true, username);
    }

    /** 下发单个意图（同 SN 编排互斥、单会话串行、失败自动撤销排队任务） */
    public Map<String, Object> deliver(String sn, String category, Map<String, Object> fields,
                                       boolean incremental, String username) {
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, String>> detail = new ArrayList<>();
        out.put("detail", detail);
        ReentrantLock orchLock = waitRegistry.orchestrationLock(sn);
        boolean locked = false;
        try {
            locked = orchLock.tryLock(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!locked) {
            String msg = "设备 " + sn + " 正在执行另一项业务下发，请等待完成后重试";
            detail.add(row("并发互斥", "", "fail", msg));
            out.put("success", false);
            out.put("busy", true);
            out.put("error", msg);
            return out;
        }
        waitRegistry.beginOrchestration(sn);
        try {
            Map<String, Object> deviceRow = null;
            try {
                deviceRow = store.findDevice(sn);
            } catch (Exception ignore) {
            }
            DeviceTreePair trees = loadMergedAndLive(sn, deviceRow);
            DeviceData data = trees.merged();
            DeviceData liveData = trees.live();
            if (data.all() == null || data.all().isEmpty()) {
                throw new BusinessException("设备 " + sn + " 无存量参数树且未命中 SQLite 适配机型库，请先完成机型适配或参数同步");
            }
            String root = BusinessPaths.detectRoot(data, null);
            if (root == null) {
                throw new BusinessException("无法识别设备数据模型（TR-098 / TR-181）");
            }

            String upperCat = category == null ? "" : category.trim().toUpperCase(Locale.ROOT);
            Map<String, Object> resolvedFields = resolvePlaceholdersInFields(sn, deviceRow, fields);
            WanPreflight wanPreflight = new WanPreflight(false, Set.of(), 0);
            if (upperCat.startsWith("WAN_")) {
                wanPreflight = refreshWanPreflight(sn, root, data, liveData);
                wanContext.set(new WanContext(sn, liveData, data, wanPreflight, new LinkedHashSet<>()));
            } else if ("LAN".equals(upperCat) && !isLegacyLanPortsOnly(resolvedFields)) {
                preflightRefreshLanHostConfig(sn, root, data, liveData);
            }

            List<Map.Entry<String, String>> plan = new ArrayList<>();
            switch (upperCat) {
                case "WAN_DHCP", "WAN_PPPOE", "WAN_STATIC", "WAN_BRIDGE" ->
                        renderWan(sn, root, data, liveData, wanPreflight, upperCat, resolvedFields, incremental, plan, detail);
                case "WAN_DELETE" ->
                        renderWanDelete(sn, root, data, liveData, wanPreflight, resolvedFields, plan, detail);
                case "WAN_UPDATE" ->
                        renderWanUpdate(sn, root, data, liveData, wanPreflight, resolvedFields, plan, detail);
                case "WIFI_24G", "WIFI_58G" ->
                        renderWifi(root, data, upperCat, resolvedFields, plan, detail);
                case "SIP" ->
                        renderSip(root, data, resolvedFields, plan, detail);
                case "LAN" ->
                        renderLan(sn, root, data, liveData, resolvedFields, plan, detail);
                case "OTHER" ->
                        renderOther(root, data, resolvedFields, plan, detail);
                default -> throw new BusinessException("未知模板类型: " + category);
            }
            Logs.info(Logs.Module.CPE_PUSH, "计划生成 sn={} 类别={} 增量={} 步骤={} 条: {}", sn, upperCat, incremental,
                    plan.size(), plan.stream().map(Map.Entry::getKey).toList());

            boolean allOk = true;
            String firstFailureReason = null;
            String newCdInstance = null;
            String newInstance = null;
            String createdCdPath = null;
            String createdConnPath = null;
            // 本次是否已删除（或禁用）存量上网连接；回读失败时据此决定是否保留新建连接，避免光猫断网
            boolean legacyWanRemoved = false;
            Map<String, String> expected = new LinkedHashMap<>();
            Map<String, Map<String, String>> expectedSpecs = new LinkedHashMap<>();
            Set<String> softVerifyPaths = new LinkedHashSet<>();
            for (Map.Entry<String, String> step : plan) {
                String desc = step.getKey();
                Map<String, Object> taskParams = parseParams(step.getValue());
                String type = String.valueOf(taskParams.remove("__type"));
                String path = String.valueOf(taskParams.remove("__path"));
                Object rawFallback = taskParams.remove("__fallback");
                String fallback = rawFallback == null ? null : String.valueOf(rawFallback);
                boolean optionalDelete = Boolean.TRUE.equals(taskParams.remove("__optional"));
                boolean cleanupDelete = Boolean.TRUE.equals(taskParams.remove("__cleanup"));
                boolean legacyWanDelete = Boolean.TRUE.equals(taskParams.remove("__legacyWan"));
                Object rawRole = taskParams.remove("__role");
                String role = rawRole == null ? "" : String.valueOf(rawRole);
                taskParams.putIfAbsent("__summary", desc);

                final String curCd = newCdInstance;
                final String curInst = newInstance;
                String realPath = resolvePlaceholders(path, curCd, curInst, fallback);
                Object values = taskParams.get("values");
                Set<String> stepSoftVerify = new LinkedHashSet<>();
                if (values instanceof List<?> list) {
                    List<Map<String, String>> fixed = new ArrayList<>();
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> mv) {
                            Map<String, String> nv = new LinkedHashMap<>();
                            boolean soft = "true".equalsIgnoreCase(String.valueOf(mv.get("__softVerify")));
                            mv.forEach((k, v) -> {
                                String ks = String.valueOf(k);
                                if (!"__softVerify".equals(ks)) {
                                    nv.put(ks, resolvePlaceholders(String.valueOf(v), curCd, curInst, fallback));
                                }
                            });
                            if (soft && nv.get("name") != null) {
                                stepSoftVerify.add(nv.get("name"));
                            }
                            fixed.add(nv);
                        }
                    }
                    taskParams.put("values", fixed);
                }
                List<Map<String, String>> effective = null;
                if ("SetParameterValues".equals(type)
                        && taskParams.get("values") instanceof List<?> vlist) {
                    effective = new ArrayList<>();
                    for (Object item : vlist) {
                        if (item instanceof Map<?, ?> mv) {
                            Map<String, String> one = new LinkedHashMap<>();
                            mv.forEach((k, v) -> one.put(String.valueOf(k), String.valueOf(v)));
                            effective.add(one);
                        }
                    }
                }

                // 复合模板（配置 + 重启）：在发送 Reboot 前先对已下发的 SPV 参数做回读校验，校验不通过则中止不重启
                if ("Reboot".equals(type) && !expected.isEmpty()) {
                    verify(sn, expected, expectedSpecs, softVerifyPaths,
                            createdConnPath != null || createdCdPath != null, detail, out);
                    expected.clear();
                    expectedSpecs.clear();
                    softVerifyPaths.clear();
                    if (Boolean.FALSE.equals(out.get("success"))) {
                        firstFailureReason = String.valueOf(out.getOrDefault("error", "重启前回读校验失败"));
                        allOk = false;
                        break;
                    }
                }

                Map<String, Object> stepResult = runTask(sn, type, realPath, taskParams, username);
                boolean ok = stepResult != null && Boolean.TRUE.equals(stepResult.get("ok"));
                String fault = stepResult == null ? "无结果"
                        : String.valueOf(stepResult.getOrDefault("fault", ""));
                Logs.info(Logs.Module.CPE_PUSH, "步骤 sn={} 任务={} 类型={} 路径={} 结果={}", sn, desc, type, realPath,
                        ok ? "成功" : "失败(" + fault + ")");

                if ("DeleteObject".equals(type)) {
                    boolean notExist = fault.contains("9005");
                    boolean firmwareRejectDelete = Pattern.compile("\\b900[1238]\\b").matcher(fault).find();
                    if (ok) {
                        persistDeletedSubtree(sn, data, liveData, realPath);
                        if (legacyWanDelete) {
                            legacyWanRemoved = true;
                        }
                    } else if (notExist) {
                        persistDeletedSubtree(sn, data, liveData, realPath);
                        detail.add(row("跳过: " + desc, realPath, "skip", fault));
                        continue;
                    } else if (optionalDelete || (cleanupDelete && firmwareRejectDelete)) {
                        // 创维/Realtek 等部分固件对内置/锁定存量 WAN 返回 9002 Internal g_error 等错误：
                        // 尽力禁用该存量连接并跳过继续新建目标 WAN，绝不把光猫删成半残后中断整包下发！
                        boolean disabled = false;
                        boolean triedDisable = false;
                        if (cleanupDelete && (realPath.contains(".WANIPConnection.") || realPath.contains(".WANPPPConnection."))) {
                            triedDisable = true;
                            disabled = tryDisableLegacyWan(sn, liveData, realPath, username);
                            if (disabled && legacyWanDelete) {
                                legacyWanRemoved = true;
                            }
                        }
                        String disableNote = !triedDisable ? "，已跳过继续"
                                : (disabled ? "，已成功禁用旧连接并继续新建目标连接"
                                        : "，尝试禁用旧连接未成功，已跳过继续新建目标连接（请注意排查旧连接端口冲突）");
                        Logs.warn(Logs.Module.CPE_PUSH, "设备拒绝删除存量连接 sn={} path={} fault={} disabled={}",
                                sn, realPath, fault, disabled);
                        detail.add(row("跳过: " + desc, realPath, "skip",
                                "设备固件拒绝删除存量连接(" + fault + ")" + disableNote));
                        continue;
                    }
                }
                if ("AddObject".equals(type) && ok) {
                    String result = String.valueOf(stepResult.getOrDefault("result_content", ""));
                    String parsedInst = parsePositiveInstanceNumber(result, fallback);
                    if (parsedInst == null) {
                        ok = false;
                        fault = "AddObject 未返回有效正整数实例号: " + result;
                    } else if ("conn_device".equals(role)) {
                        newCdInstance = parsedInst;
                        String baseObj = realPath.endsWith(".") ? realPath : realPath + ".";
                        createdCdPath = baseObj + newCdInstance + ".";
                        Logs.info(Logs.Module.CPE_PUSH, "AddObject 新 WANConnectionDevice 实例号={}（设备返回={}，兜底={}）",
                                newCdInstance, result, fallback);
                    } else {
                        newInstance = parsedInst;
                        String baseObj = realPath.endsWith(".") ? realPath : realPath + ".";
                        createdConnPath = baseObj + newInstance + ".";
                        Logs.info(Logs.Module.CPE_PUSH, "AddObject 新连接实例号={}（设备返回={}，兜底={}）",
                                newInstance, result, fallback);
                    }
                }
                // 整批 SPV 参数级被拒时：若 Fault 明确点名可选/次要叶子（如 NATEnabled / Name / DHCPEnable / WPS.Enable / DirectoryNumber），
                // 先剔除被点名的可选叶子并保持其余核心参数原子整批重发（最多 2 轮），避免 CMHI/Realtek/ZTE 等跨字段强校验固件拆单连环被拒；
                // 其余情况再回退逐条定位 locateRejected。
                if (!ok && effective != null && effective.size() > 1 && SPV_REJECT.matcher(fault).find()) {
                    for (int pruneRound = 0; pruneRound < 2 && !ok && effective.size() > 1 && SPV_REJECT.matcher(fault).find(); pruneRound++) {
                        Set<String> faultOptional = extractFaultNamedOptionalPaths(fault, effective, stepSoftVerify);
                        if (faultOptional.isEmpty()) {
                            break;
                        }
                        List<Map<String, String>> pruned = new ArrayList<>(effective.size());
                        for (Map<String, String> mv : effective) {
                            String nm = mv.get("name");
                            if (nm != null && faultOptional.contains(nm)) {
                                Logs.warn(Logs.Module.CPE_PUSH, "整批 SPV 被拒且 Fault 明确点名可选/次要参数，剔除后原子重发: {}", nm);
                                detail.add(row("跳过参数", nm, "skip",
                                        "设备整批拒绝该次要/自动派生参数，剔除后保持其余核心参数原子整批下发"));
                            } else {
                                pruned.add(mv);
                            }
                        }
                        if (pruned.isEmpty() || pruned.size() == effective.size()) {
                            break;
                        }
                        Map<String, Object> retryTaskParams = new LinkedHashMap<>(taskParams);
                        retryTaskParams.put("values", pruned);
                        Map<String, Object> retryResult = runTask(sn, type, realPath, retryTaskParams, username);
                        boolean retryOk = retryResult != null && Boolean.TRUE.equals(retryResult.get("ok"));
                        String retryFault = retryResult == null ? "无结果"
                                : String.valueOf(retryResult.getOrDefault("fault", ""));
                        Logs.info(Logs.Module.CPE_PUSH, "剔除可选参数后原子整批重发 sn={} 任务={} 剩余参数={} 结果={}",
                                sn, desc, pruned.size(), retryOk ? "成功" : "失败(" + retryFault + ")");
                        effective = pruned;
                        ok = retryOk;
                        fault = retryFault;
                    }
                }
                // 整批 SPV 参数级被拒时逐条重发定位
                if (!ok && effective != null && SPV_REJECT.matcher(fault).find()) {
                    LocateResult located = new LocateResult();
                    locateRejected(sn, effective, stepSoftVerify, detail, located);
                    if (located.abortedReason != null) {
                        detail.add(row("执行: " + desc, realPath, "fail", located.abortedReason));
                        if (firstFailureReason == null) {
                            firstFailureReason = located.abortedReason;
                        }
                        allOk = false;
                        rollbackCreatedWan(sn, createdConnPath, createdCdPath, detail, username);
                        break;
                    }
                    String prefixDiag = null;
                    if (!located.rejectedItems.isEmpty()
                            && isWifiSsidOnlyReject(upperCat, located.rejectedItems)) {
                        if (isZteDevice(sn, deviceRow, data)) {
                            prefixDiag = tryRecoverZteWifiPrefixRejection(
                                    sn, deviceRow, data, stepSoftVerify, detail, located);
                        }
                        if (!located.rejectedItems.isEmpty()) {
                            // 固件拒收无前缀 SSID 时一律自动补运营商前缀重试（不再由模板开关控制）
                            String fbDiag = tryRecoverWithCarrierSsidPrefix(
                                    sn, deviceRow, liveData, data, stepSoftVerify, detail, located);
                            if (fbDiag != null && !fbDiag.isBlank()) {
                                prefixDiag = (prefixDiag == null || prefixDiag.isBlank() || located.rejected.isEmpty())
                                        ? fbDiag : (prefixDiag + "；" + fbDiag);
                            }
                        }
                    }
                    if (!located.rejected.isEmpty() || located.accepted.isEmpty()) {
                        String reason = located.rejected.isEmpty()
                                ? "整批被拒且逐条重发无一参数被设备接受"
                                : "整批被拒，逐条重发（含换写法）后仍有 " + located.rejected.size()
                                        + " 个参数被拒: " + String.join("; ", located.rejected);
                        if (prefixDiag != null && !prefixDiag.isBlank()) {
                            reason = reason + "；" + prefixDiag;
                        }
                        detail.add(row("执行: " + desc, realPath, "fail", reason));
                        if (firstFailureReason == null) {
                            firstFailureReason = reason;
                        }
                        allOk = false;
                        rollbackCreatedWan(sn, createdConnPath, createdCdPath, detail, username);
                        break;
                    }
                    ok = true;
                    fault = "";
                    effective = located.accepted;
                    detail.add(row("执行: " + desc, realPath, "ok",
                            prefixDiag != null && !prefixDiag.isBlank()
                                    ? prefixDiag
                                    : "整批被拒，逐条定位后全部落定（含换写法重试）"));
                }
                // LAN 局域网改 IP/DHCP 时（如 CIOT P22g / CMDC H3-2s），光猫落盘生效后会立即重置网桥/DHCP 引发当前 CWMP 会话断开（interrupted）；
                // 主动只读回读一次目标 LAN 参数：若实测值已全部生效则直接判成功，避免误判失败并保证紧随其后的收尾重启一次到位。
                if (!ok && "LAN".equals(upperCat) && effective != null && !effective.isEmpty()
                        && fault != null && fault.contains("interrupted")) {
                    Map<String, String> lanExpected = new LinkedHashMap<>();
                    for (Map<String, String> mv : effective) {
                        String name = String.valueOf(mv.get("name"));
                        String val = String.valueOf(mv.get("value"));
                        if (!isSecretLeaf(name)) {
                            lanExpected.put(name, val);
                        }
                    }
                    if (!lanExpected.isEmpty()) {
                        Map<String, Object> probeOut = new LinkedHashMap<>();
                        List<Map<String, String>> probeDetail = new ArrayList<>();
                        Map<String, String> liveLan = fetchVerifyValues(sn, lanExpected.keySet(), probeDetail, probeOut);
                        if (liveLan != null && collectHardMismatches(lanExpected, liveLan, stepSoftVerify).isEmpty()) {
                            ok = true;
                            fault = "";
                            Logs.info(Logs.Module.CPE_PUSH, "LAN 参数下发引发会话中断，但回读确认全部 {} 项已生效 sn={}",
                                    lanExpected.size(), sn);
                            detail.add(row("中断回读复核", realPath, "ok",
                                    "改 LAN IP/DHCP 导致会话重建，回读确认 " + lanExpected.size() + " 项已生效"));
                        }
                    }
                }
                detail.add(row("执行: " + desc, realPath, ok ? "ok" : "fail", ok ? "" : fault));
                if (ok && effective != null) {
                    for (Map<String, String> mv : effective) {
                        String name = String.valueOf(mv.get("name"));
                        String val = String.valueOf(mv.get("value"));
                        if (isSecretLeaf(name) || isAutoNamedWanLeaf(name)) {
                            continue;
                        }
                        expected.put(name, val);
                        expectedSpecs.put(name, new LinkedHashMap<>(mv));
                        if (stepSoftVerify.contains(name)) {
                            softVerifyPaths.add(name);
                        }
                    }
                }
                if (!ok) {
                    if (firstFailureReason == null) {
                        firstFailureReason = (fault != null && !fault.isBlank()) ? (desc + " 失败: " + fault) : "存在失败步骤，详见 detail";
                    }
                    allOk = false;
                    rollbackCreatedWan(sn, createdConnPath, createdCdPath, detail, username);
                    break;
                }
            }
            out.put("success", allOk);
            out.put("error", allOk ? "" : (firstFailureReason != null ? firstFailureReason : "存在失败步骤，详见 detail"));
            if (allOk) {
                boolean hasReboot = plan.stream().anyMatch(e -> e.getValue().contains("\"__type\":\"Reboot\""));
                if (hasReboot && expected.isEmpty()) {
                    if (!out.containsKey("verified")) {
                        out.put("verified", "skip");
                    }
                } else if (!expected.isEmpty()) {
                    verify(sn, expected, expectedSpecs, softVerifyPaths,
                            createdConnPath != null || createdCdPath != null, detail, out);
                    if (Boolean.FALSE.equals(out.get("success"))) {
                        if (keepCreatedWanOnVerifyFailure(legacyWanRemoved, createdConnPath)) {
                            // 参数已被光猫受理、仅回读不一致：存量上网连接已删，再回滚新连接会让光猫只剩 TR069 管理通道而断网
                            String keepNote = "原有上网连接已在本次下发中删除或禁用，为避免光猫断网已保留新建连接 "
                                    + createdConnPath + "，请人工核对回读不一致的参数";
                            Logs.warn(Logs.Module.CPE_PUSH, "回读校验未通过但存量上网连接已删除，保留新建连接不回滚 sn={} path={}",
                                    sn, createdConnPath);
                            detail.add(row("保留新建连接", createdConnPath, "skip", keepNote));
                            out.put("keptCreatedWan", createdConnPath);
                            String err = String.valueOf(out.getOrDefault("error", ""));
                            out.put("error", err.isBlank() ? keepNote : err + "；" + keepNote);
                        } else {
                            rollbackCreatedWan(sn, createdConnPath, createdCdPath, detail, username);
                        }
                    }
                } else if (!out.containsKey("verified")) {
                    out.put("verified", "yes");
                }
            }
            Logs.info(Logs.Module.CPE_PUSH, "结束 sn={} 类别={} 成功={} verified={} 步骤={} 条",
                    sn, upperCat, out.get("success"), out.get("verified"), detail.size());
            return out;
        } catch (BusinessException e) {
            Logs.warn(Logs.Module.CPE_PUSH, "计划失败 sn={} 类别={} 原因={}", sn, category, e.getMessage());
            detail.add(row("计划", "", "fail", e.getMessage()));
            out.put("success", false);
            out.put("error", e.getMessage());
            return out;
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "意图下发异常", e, "sn", sn, "类别", category);
            detail.add(row("计划", "", "fail", e.getMessage()));
            out.put("success", false);
            out.put("error", e.getMessage());
            return out;
        } finally {
            wanContext.remove();
            verifiedLanContext.remove();
            waitRegistry.endOrchestration(sn);
            orchLock.unlock();
        }
    }

    private record DeviceTreePair(DeviceData merged, DeviceData live) {
    }

    private Map<String, Object> resolvePlaceholdersInFields(String sn, Map<String, Object> preloadedDevice,
                                                            Map<String, Object> fields) {
        if (fields == null || fields.isEmpty()) {
            return Map.of();
        }
        String room = null;
        String desc = null;
        try {
            Map<String, Object> dev = preloadedDevice != null ? preloadedDevice : store.findDevice(sn);
            if (dev != null) {
                room = dev.get("room_no") == null ? null : String.valueOf(dev.get("room_no"));
                desc = dev.get("remark") == null ? null : String.valueOf(dev.get("remark"));
            }
        } catch (Exception ignore) {
        }
        final String rRoom = room;
        final String rDesc = desc;
        Map<String, Object> out = new LinkedHashMap<>(fields);
        out.replaceAll((k, v) -> v instanceof String s ? WorklistVariables.resolveField(k, s, rRoom, rDesc) : v);
        return out;
    }

    /** 单次读取设备存量参数树并同时构建合并树（含机型骨架）与实测树（过滤 TS_UNKNOWN），消除重复读库与反序列化 */
    private DeviceTreePair loadMergedAndLive(String sn, Map<String, Object> preloadedDevice) {
        Map<String, CpeParam> stored = store.loadParams(sn);
        DeviceData data = new DeviceData();
        Map<String, CpeParam> merged = modelProfileService.effectiveTree(sn, preloadedDevice, stored);
        if (merged != null && !merged.isEmpty()) {
            data.loadAll(merged);
        } else if (stored != null && !stored.isEmpty()) {
            data.loadAll(stored);
        }
        DeviceData live = new DeviceData();
        if (stored != null) {
            stored.forEach((k, v) -> {
                if (v != null && v.ts() != CpeParam.TS_UNKNOWN) {
                    live.all().put(k, v);
                }
            });
        }
        CwmpSession session = cwmpService.findSessionBySn(sn);
        if (session != null && !session.isEnded()) {
            Map<String, CpeParam> sessAll = session.getData().all();
            data.loadAll(sessAll);
            preserveManagementMarkers(data, session.getModelParams());
            sessAll.forEach((k, v) -> {
                if (v != null && v.ts() != CpeParam.TS_UNKNOWN) {
                    live.all().put(k, v);
                }
            });
        }
        preserveManagementMarkers(data, stored);
        return new DeviceTreePair(data, live);
    }

    private static void preserveManagementMarkers(DeviceData data, Map<String, CpeParam> source) {
        if (source == null) {
            return;
        }
        source.forEach((path, param) -> {
            String lower = path.toLowerCase(Locale.ROOT);
            if (WAN_INSTANCE.matcher(path).find() && (lower.endsWith("servicelist") || lower.endsWith(".name"))
                    && param.value() != null && param.value().toUpperCase(Locale.ROOT).contains("TR069")) {
                data.all().put(path, param);
            }
        });
    }

    /**
     * 下发 WAN 前刷新设备真实存量 WAN 实例与 ServiceList/Name：
     * 使用 TR-069 Partial Path GPV（WANDevice.{wd}.WANConnectionDevice.），1 次 RPC 拿回全部真实实例，
     * 既彻底消除模板幽灵实例引发的 9005 拆分风暴，又为 TR069 管理通道提供 fail-closed 强保护。
     */
    WanPreflight refreshWanPreflight(String sn, String root, DeviceData data, DeviceData liveData) {
        long generation = 0;
        String prefix = root + "WANDevice.";
        try {
            long gpnId = taskService.createTask(sn, "GetParameterNames",
                    Map.of("path", prefix, "nextLevel", false, "wanPreflight", true, "__summary", "WAN实例完整性预检"),
                    "wan-preflight");
            Map<String, Object> gpn = awaitBusinessTask(gpnId, Duration.ofSeconds(30));
            Set<String> discoveredLeaves = waitRegistry.takeGpnLeaves(gpnId);
            Object gpnGeneration = gpn == null ? null : taskService.resultOf(gpn).get("sessionGen");
            generation = gpnGeneration instanceof Number n ? n.longValue() : 0;
            long taskId = taskService.createTask(sn, "GetParameterValues",
                    Map.of("names", List.of(prefix), "perPrefix", true, "noResultValues", true, "__summary", "WAN存量预检刷新"),
                    "wan-preflight");
            Map<String, Object> task = awaitBusinessTask(taskId, Duration.ofSeconds(30));
            Map<String, String> returned = waitRegistry.takeGpvResult(taskId);
            if (returned == null) {
                returned = new LinkedHashMap<>();
                Object values = task == null ? null : taskService.resultOf(task).get("values");
                if (values instanceof Map<?, ?> map) {
                    for (var entry : map.entrySet()) {
                        if (entry.getKey() instanceof String key && entry.getValue() instanceof String value) {
                            returned.put(key, value);
                        }
                    }
                }
            }
            reloadMergedAndLive(sn, data, liveData);
            CwmpSession current = cwmpService.findSessionBySn(sn);
            Object gpvGeneration = task == null ? null : taskService.resultOf(task).get("sessionGen");
            if (current == null || current.isEnded() || generation == 0 || current.getGeneration() != generation
                    || !(gpvGeneration instanceof Number n) || n.longValue() != generation
                    || !"success".equals(task.get("status"))) {
                return new WanPreflight(false, Set.of(), generation);
            }
            boolean complete = completeRead(gpn) && completeRead(task) && !returned.isEmpty()
                    && wanInventoryComplete(discoveredLeaves, returned.keySet());
            String crHost = extractConnectionRequestHost(sn, root, data);
            Set<String> verified = collectVerifiedWanInstances(
                    returned, discoveredLeaves, liveData, data, crHost, complete);
            return new WanPreflight(complete, verified, generation);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "WAN 预检读取异常 sn={}: {}", sn, e.getMessage());
            return new WanPreflight(false, Set.of(), generation);
        }
    }

    static Set<String> collectVerifiedWanInstances(Map<String, String> returned,
                                                   Set<String> discoveredLeaves,
                                                   DeviceData liveData,
                                                   DeviceData mergedData,
                                                   String crHost,
                                                   boolean complete) {
        Set<String> verified = new LinkedHashSet<>();
        if (returned == null || returned.isEmpty()) {
            return verified;
        }
        Set<String> observedBases = new LinkedHashSet<>();
        for (String key : returned.keySet()) {
            Matcher m = WAN_INSTANCE.matcher(key);
            if (m.find()) {
                observedBases.add(m.group(1));
            }
        }
        for (String base : observedBases) {
            boolean extIpSatisfied = returned.containsKey(base + ".ExternalIPAddress")
                    || (discoveredLeaves != null && !discoveredLeaves.contains(base + ".ExternalIPAddress"));
            if (!extIpSatisfied) {
                continue;
            }
            String connType = returned.get(base + ".ConnectionType");
            boolean serviceObserved = returned.entrySet().stream().anyMatch(e ->
                    e.getKey().startsWith(base + ".")
                            && e.getKey().toLowerCase(Locale.ROOT).endsWith("servicelist")
                            && !e.getValue().isBlank());
            if (connType != null && !connType.isBlank() && serviceObserved) {
                verified.add(base);
                continue;
            }
            if (complete && liveData != null
                    && !isTr069Connection(liveData, base, crHost)
                    && (mergedData == null || !isTr069Connection(mergedData, base, crHost))) {
                String cdBaseNoDot = base.replaceFirst("\\.WAN(?:IP|PPP)Connection\\.\\d+$", "");
                String connVlan = normalizeVlanVal(findConnVlanValue(liveData, base));
                String effectiveVlan = connVlan != null ? connVlan : readLinkConfigVlan(liveData, cdBaseNoDot);
                if (isEmptyOrphanWan(liveData, base, effectiveVlan)) {
                    verified.add(base);
                }
            }
        }
        return verified;
    }

    /**
     * 校验 WAN 存量清单一一对应完整性：仅核对 GPN 发现的每个 WAN 连接实例的核心身份/状态叶
     * （ConnectionType / *ServiceList / ExternalIPAddress / Name / Enable）是否均已被 GPV 回传，
     * 避免因真实光猫 GPN 包含只写密码、WANCommonInterfaceConfig 或统计类叶子被 GPV 省略而误判清单不完整。
     */
    private static boolean wanInventoryComplete(Set<String> discoveredLeaves, Set<String> returnedKeys) {
        if (discoveredLeaves == null || discoveredLeaves.isEmpty() || returnedKeys == null || returnedKeys.isEmpty()) {
            return false;
        }
        for (String leafPath : discoveredLeaves) {
            if (!isWanCoreIdentityLeaf(leafPath)) {
                continue;
            }
            if (!returnedKeys.contains(leafPath)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isWanCoreIdentityLeaf(String path) {
        if (path == null || path.endsWith(".")) {
            return false;
        }
        Matcher m = WAN_INSTANCE.matcher(path);
        if (!m.find()) {
            return false;
        }
        String base = m.group(1) + ".";
        if (!path.startsWith(base)) {
            return false;
        }
        String rel = path.substring(base.length());
        if (rel.contains(".")) {
            return false;
        }
        String low = rel.toLowerCase(Locale.ROOT);
        return "connectiontype".equals(low) || "externalipaddress".equals(low)
                || "name".equals(low) || "enable".equals(low)
                || (low.endsWith("servicelist") && !low.contains("exservice") && !low.contains("specialservice"));
    }

    private boolean completeRead(Map<String, Object> task) {
        if (task == null || !"success".equals(task.get("status"))) {
            return false;
        }
        Map<String, Object> result = taskService.resultOf(task);
        return !Boolean.TRUE.equals(result.get("partial"))
                && !Boolean.TRUE.equals(result.get("readbackInterrupted"))
                && !"empty".equals(result.get("collectStatus"))
                && !result.containsKey("failedPaths") && !result.containsKey("skippedPaths");
    }

    /** LAN 局域网预检刷新：兼容旧版 SQLite 未缓存 LANHostConfigManagement / DHCPv4 的存量设备，按需自动探测一次 */
    private void preflightRefreshLanHostConfig(String sn, String root, DeviceData data, DeviceData liveData) {
        if (BusinessPaths.isTr181(root)) {
            if (!data.instances(root + "DHCPv4.Server.Pool.").isEmpty()) {
                return;
            }
            try {
                long taskId = taskService.createTask(sn, "GetParameterValues",
                        Map.of("names", List.of(root + "DHCPv4.Server.Pool.", root + "IP.Interface."),
                                "perPrefix", true, "noResultValues", true, "__summary", "LAN局域网预检刷新"),
                        "lan-preflight");
                TaskService.WaitResult wait = awaitWithCapacityFallback(taskId, Duration.ofSeconds(25));
                Map<String, Object> task = wait.task();
                if (task != null && "queued".equals(String.valueOf(task.get("status")))) {
                    if (wait.outcome() == TaskService.WaitOutcome.TIMEOUT) {
                        taskService.cancelQueuedTask(taskId, sn, "LAN预检等待超时取消排队");
                    }
                    return;
                }
                reloadMergedAndLive(sn, data, liveData);
            } catch (Exception e) {
                Logs.debug(Logs.Module.CPE_PUSH, "TR-181 LAN 预检跳过 sn={}: {}", sn, e.getMessage());
            }
            return;
        }
        String lanBase = root + "LANDevice.1.LANHostConfigManagement.";
        boolean hasIp = data.has(lanBase + "IPInterface.1.IPInterfaceIPAddress");
        boolean hasDhcp = data.has(lanBase + "DHCPServerEnable");
        if (hasIp && hasDhcp) {
            return;
        }
        try {
            long taskId = taskService.createTask(sn, "GetParameterValues",
                    Map.of("names", List.of(lanBase, lanBase + "IPInterface.1."),
                            "perPrefix", true, "noResultValues", true, "__summary", "LAN局域网预检刷新"),
                    "lan-preflight");
            TaskService.WaitResult wait = awaitWithCapacityFallback(taskId, Duration.ofSeconds(25));
            Map<String, Object> task = wait.task();
            String status = task == null ? null : String.valueOf(task.get("status"));
            if ("queued".equals(status)) {
                if (wait.outcome() == TaskService.WaitOutcome.TIMEOUT) {
                    taskService.cancelQueuedTask(taskId, sn, "LAN预检等待超时取消排队");
                }
                return;
            }
            reloadMergedAndLive(sn, data, liveData);
            if (data.has(lanBase + "DHCPServerEnable") || data.has(lanBase + "IPInterface.1.IPInterfaceIPAddress")) {
                return;
            }
            // 部分固件拒绝整棵 LANHostConfigManagement. 部分路径 GPV 时，改用 GPN 发现真实叶子后再精准 GPV
            long gpnId = taskService.createTask(sn, "GetParameterNames",
                    Map.of("path", lanBase, "nextLevel", false, "__summary", "LAN局域网节点探测"),
                    "lan-preflight");
            TaskService.WaitResult gpnWait = awaitWithCapacityFallback(gpnId, Duration.ofSeconds(25));
            Map<String, Object> gpnTask = gpnWait.task();
            if (gpnTask != null && "queued".equals(String.valueOf(gpnTask.get("status")))) {
                if (gpnWait.outcome() == TaskService.WaitOutcome.TIMEOUT) {
                    taskService.cancelQueuedTask(gpnId, sn, "LAN节点探测超时取消排队");
                }
                return;
            }
            reloadMergedAndLive(sn, data, liveData);
            List<String> probeLeaves = new ArrayList<>();
            for (String p : data.leaves(lanBase)) {
                if (com.PilotACS.cpe.store.ParamTreeFilter.keep(p)) {
                    probeLeaves.add(p);
                }
            }
            if (!probeLeaves.contains(lanBase + "IPInterface.1.IPInterfaceIPAddress")) {
                probeLeaves.add(lanBase + "IPInterface.1.IPInterfaceIPAddress");
            }
            if (!probeLeaves.contains(lanBase + "IPInterface.1.IPInterfaceSubnetMask")) {
                probeLeaves.add(lanBase + "IPInterface.1.IPInterfaceSubnetMask");
            }
            if (!probeLeaves.isEmpty()) {
                long gpv2 = taskService.createTask(sn, "GetParameterValues",
                        Map.of("names", probeLeaves, "noResultValues", true, "__summary", "LAN局域网核心叶读取"),
                        "lan-preflight");
                TaskService.WaitResult gpvWait = awaitWithCapacityFallback(gpv2, Duration.ofSeconds(25));
                Map<String, Object> gpv2Task = gpvWait.task();
                if (gpv2Task != null && "queued".equals(String.valueOf(gpv2Task.get("status")))) {
                    if (gpvWait.outcome() == TaskService.WaitOutcome.TIMEOUT) {
                        taskService.cancelQueuedTask(gpv2, sn, "LAN核心叶读取超时取消排队");
                    }
                    return;
                }
                reloadMergedAndLive(sn, data, liveData);
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "LAN 局域网预检异常 sn={}: {}", sn, e.getMessage());
        }
    }

    private void reloadMergedAndLive(String sn, DeviceData data, DeviceData liveData) {
        DeviceTreePair refreshed = loadMergedAndLive(sn, null);
        data.loadAll(refreshed.merged().all());
        liveData.all().clear();
        liveData.loadAll(refreshed.live().all());
    }

    private static boolean isLegacyLanPortsOnly(Map<String, Object> fields) {
        if (fields == null || fields.isEmpty()) {
            return false;
        }
        boolean hasHostCfg = text(fields, "lan_ip") != null
                || text(fields, "lan_subnet_mask") != null
                || text(fields, "dhcp_enable") != null
                || text(fields, "dhcp_dns") != null
                || text(fields, "dhcp_lease_time") != null;
        return !hasHostCfg && !parsePortTokens(fields.get("lan_ports")).isEmpty();
    }

    private static String parsePositiveInstanceNumber(String resultJson, String fallback) {
        if (resultJson != null && !resultJson.isBlank()) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> parsed = JSON.readValue(resultJson, Map.class);
                Object inst = parsed.get("instanceNumber");
                if (inst instanceof Number n && n.longValue() > 0) {
                    return String.valueOf(n.longValue());
                }
                if (inst instanceof String s && s.trim().matches("[1-9]\\d*")) {
                    return s.trim();
                }
            } catch (Exception ignore) {
            }
            Matcher m = Pattern.compile("(?i)instance[^0-9]{0,16}([1-9]\\d*)").matcher(resultJson);
            if (m.find()) {
                return m.group(1);
            }
        }
        if (fallback != null && fallback.trim().matches("[1-9]\\d*")) {
            return fallback.trim();
        }
        return null;
    }

    private static String resolvePlaceholders(String text, String newCd, String newConn, String fallback) {
        if (text == null) {
            return "";
        }
        String fb = fallback == null ? "" : fallback;
        String out = text;
        if (out.contains("__NEW_CD__")) {
            out = out.replace("__NEW_CD__", newCd != null ? newCd : fb);
        }
        if (out.contains("__NEW__")) {
            out = out.replace("__NEW__", newConn != null ? newConn : fb);
        }
        return out;
    }

    private static boolean isSecretLeaf(String name) {
        return CpeStore.isSecretLeaf(name);
    }

    /** 运营商光猫（华为/移动/电信/中兴）会自动改写 WAN.Name 为 {idx}_{SVC}_{R|B}_VID_{vlan}，不纳入回读严苛比对 */
    private static boolean isAutoNamedWanLeaf(String path) {
        return path != null && path.endsWith(".Name")
                && (path.contains(".WANIPConnection.") || path.contains(".WANPPPConnection."));
    }

    /** 设备拒绝删除内置/锁定存量 WAN 时尽力将其 Enable 置 0，避免与新 WAN 抢端口或默认路由 */
    private boolean tryDisableLegacyWan(String sn, DeviceData liveData, String realPath, String username) {
        try {
            String enablePath = (realPath.endsWith(".") ? realPath : realPath + ".") + "Enable";
            String cur = liveData.value(enablePath);
            if ("0".equals(cur) || "false".equalsIgnoreCase(cur)) {
                return true;
            }
            Map<String, Object> spvParams = new LinkedHashMap<>();
            spvParams.put("values", List.of(item(enablePath, "0", "xsd:boolean")));
            spvParams.put("readback", false);
            spvParams.put("__summary", "禁用不可删除的存量WAN");
            Map<String, Object> r = runTask(sn, "SetParameterValues", "", spvParams, username);
            return r != null && Boolean.TRUE.equals(r.get("ok"));
        } catch (Exception e) {
            Logs.debug(Logs.Module.CPE_PUSH, "尝试禁用存量 WAN 跳过 sn={} path={}: {}", sn, realPath, e.getMessage());
            return false;
        }
    }

    /** 删除对象成功或确认 9005 不存在后，把子树删除墓碑同步落盘到 SQLite 并清理当前活跃会话缓存，避免下次加载复活 */
    private void persistDeletedSubtree(String sn, DeviceData data, DeviceData liveData, String realPath) {
        if (realPath == null || realPath.isBlank()) {
            return;
        }
        String prefix = normalizeObjectPath(realPath);
        if (data != null) {
            data.removeSubtree(prefix);
        }
        if (liveData != null) {
            liveData.removeSubtree(prefix);
            liveData.tombstones().clear();
        }
        Set<String> tombstones = new LinkedHashSet<>();
        if (data != null && !data.tombstones().isEmpty()) {
            tombstones.addAll(data.tombstones());
            data.tombstones().clear();
        } else {
            tombstones.add(prefix);
        }
        try {
            if (store != null && data != null) {
                store.saveDeviceParams(sn, data.all(), Set.of(), false, tombstones);
            }
            if (cwmpService != null) {
                CwmpSession live = cwmpService.findSessionBySn(sn);
                if (live != null && !live.isEnded()) {
                    live.getData().removeSubtree(prefix);
                    live.getData().tombstones().clear();
                    live.getData().dirtyPaths().removeIf(p -> p.startsWith(prefix));
                }
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "删除对象后同步清理本地参数树失败 sn={} path={}: {}",
                    sn, prefix, e.getMessage());
        }
    }

    private static String normalizeObjectPath(String path) {
        return path.endsWith(".") ? path : path + ".";
    }

    /**
     * 回读校验未通过时是否保留新建连接：本次已删除/禁用存量上网连接、且新连接已建好时保留，
     * 否则回滚会让光猫只剩 TR069 管理通道而断网。参数写入阶段失败不走此判断，照旧回滚。
     */
    static boolean keepCreatedWanOnVerifyFailure(boolean legacyWanRemoved, String createdConnPath) {
        return legacyWanRemoved && createdConnPath != null && !createdConnPath.isBlank();
    }

    /** 新建 WAN 后后续 SPV 失败时尽力回滚删除空壳 WAN 实例，避免泄漏孤儿连接占满光猫 WAN 上限 */
    private void rollbackCreatedWan(String sn, String createdConnPath, String createdCdPath,
                                    List<Map<String, String>> detail, String username) {
        WanContext ctx = wanContext.get();
        if (createdConnPath != null) {
            try {
                Map<String, Object> rb = runTask(sn, "DeleteObject", createdConnPath, Map.of(), username);
                boolean rbOk = rb != null && Boolean.TRUE.equals(rb.get("ok"));
                if (rbOk && ctx != null) {
                    persistDeletedSubtree(sn, ctx.merged(), ctx.live(), createdConnPath);
                }
                detail.add(row("失败回滚", createdConnPath, rbOk ? "ok" : "skip",
                        rbOk ? "已清理失败残留的新建 WAN 实例" : "回滚清理未成功: " + (rb == null ? "" : rb.get("fault"))));
            } catch (Exception e) {
                Logs.warn(Logs.Module.CPE_PUSH, "回滚清理新建 WAN 实例异常 sn={} path={}: {}", sn, createdConnPath, e.getMessage());
            }
        }
        if (createdCdPath != null) {
            try {
                Map<String, Object> rb = runTask(sn, "DeleteObject", createdCdPath, Map.of(), username);
                boolean rbOk = rb != null && Boolean.TRUE.equals(rb.get("ok"));
                if (rbOk && ctx != null) {
                    persistDeletedSubtree(sn, ctx.merged(), ctx.live(), createdCdPath);
                }
                detail.add(row("失败回滚", createdCdPath, rbOk ? "ok" : "skip",
                        rbOk ? "已清理失败残留的新建 WANConnectionDevice" : "回滚清理未成功: " + (rb == null ? "" : rb.get("fault"))));
            } catch (Exception e) {
                Logs.warn(Logs.Module.CPE_PUSH, "回滚清理新建 WANConnectionDevice 异常 sn={} path={}: {}", sn, createdCdPath, e.getMessage());
            }
        }
    }

    /** 同步执行一条 RPC 任务；超时且仍在排队时 CAS 撤销任务，杜绝事后无人监督误执行 */
    private Map<String, Object> runTask(String sn, String type, String path,
                                        Map<String, Object> taskParams, String username) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (path != null && !path.isBlank()) {
            params.put("path", path.endsWith(".") || "Reboot".equals(type) || "SetParameterValues".equals(type)
                    ? path : path + ".");
        }
        if (taskParams != null) {
            params.putAll(taskParams);
        }
        // 编排引擎在整套计划结束后会做统一 GPV verify，关闭单步重复回读减半 CWMP 往返
        if ("SetParameterValues".equals(type) || "SPV".equals(type)) {
            params.putIfAbsent("readback", false);
        }
        long timeoutMs = switch (type) {
            case "SPV", "SetParameterValues" -> SPV_TIMEOUT_MS;
            case "Reboot" -> REBOOT_TIMEOUT_MS;
            default -> OBJECT_TIMEOUT_MS;
        };
        assertWanTaskSafe(sn, type, path, params);
        long taskId = taskService.createTask(sn, type, params, username);
        TaskService.WaitResult wait = awaitWithCapacityFallback(taskId, Duration.ofMillis(timeoutMs));
        Map<String, Object> task = wait.task();
        if (task != null) {
            String st = String.valueOf(task.get("status"));
            if ("queued".equals(st) && wait.outcome() == TaskService.WaitOutcome.TIMEOUT) {
                boolean cancelled = taskService.cancelQueuedTask(taskId, sn, "编排等待超时取消排队任务");
                if (cancelled) {
                    return Map.of("ok", false, "fault", "任务等待超时（已自动撤销排队任务，不会事后误执行）", "result_content", "");
                }
                // 取消失败说明设备刚领走任务进入 running，追加 15 秒宽限等待回执
                task = awaitBusinessTask(taskId, Duration.ofSeconds(15));
            } else if ("running".equals(st) && wait.outcome() == TaskService.WaitOutcome.TIMEOUT) {
                task = awaitBusinessTask(taskId, Duration.ofSeconds(15));
            }
        }
        if (task == null) {
            return Map.of("ok", false, "fault", "任务超时", "result_content", "");
        }
        String status = String.valueOf(task.get("status"));
        boolean ok = "success".equals(status);
        String faultString = task.get("fault_string") == null ? "" : String.valueOf(task.get("fault_string"));
        String faultCode = task.get("fault_code") == null ? "" : String.valueOf(task.get("fault_code"));
        String resultContent = task.get("result_content") == null ? "" : String.valueOf(task.get("result_content"));
        String fault = "";
        if (!ok) {
            if ("queued".equals(status) || "running".equals(status)) {
                fault = "任务超时未完成(" + status + ")";
            } else if (!faultCode.isBlank() && !"null".equals(faultCode)) {
                fault = faultCode + (faultString.isBlank() || "null".equals(faultString) ? "" : " " + faultString);
            } else if (!faultString.isBlank() && !"null".equals(faultString)) {
                fault = faultString;
            } else {
                fault = resultContent;
            }
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", ok);
        res.put("fault", fault);
        res.put("result_content", resultContent);
        WanContext context = wanContext.get();
        if (ok && "AddObject".equals(type) && context != null) {
            String instance = parsePositiveInstanceNumber(resultContent, null);
            if (instance != null && path != null) {
                context.created().add((path.endsWith(".") ? path : path + ".") + instance + ".");
            }
        }
        return res;
    }

    private Map<String, Object> awaitBusinessTask(long taskId, Duration timeout) {
        return awaitWithCapacityFallback(taskId, timeout).task();
    }

    TaskService.WaitResult awaitWithCapacityFallback(long taskId, Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        TaskService.WaitResult result = taskService.awaitTerminal(taskId, timeout);
        if (result.outcome() != TaskService.WaitOutcome.CAPACITY_REJECTED) {
            return result;
        }
        long delayMs = 1000;
        Map<String, Object> status = result.task();
        while (System.nanoTime() < deadline) {
            if (status != null && TaskService.isTerminalStatus(status.get("status"))) {
                return new TaskService.WaitResult(TaskService.WaitOutcome.TERMINAL, store.getTask(taskId));
            }
            long remain = (deadline - System.nanoTime()) / 1_000_000;
            if (remain <= 0) {
                break;
            }
            try {
                waitForTaskPoll(Math.min(delayMs, remain));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new TaskService.WaitResult(TaskService.WaitOutcome.INTERRUPTED, status);
            }
            delayMs = 2000;
            status = store.getTaskStatus(taskId);
        }
        return new TaskService.WaitResult(TaskService.WaitOutcome.CAPACITY_REJECTED, status);
    }

    void waitForTaskPoll(long millis) throws InterruptedException {
        Thread.sleep(millis);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseParams(String json) {
        try {
            return JSON.readValue(json, Map.class);
        } catch (Exception e) {
            throw new BusinessException("任务参数解析失败: " + e.getMessage());
        }
    }

    /** 下发成功后回读比对确认生效；遇瑞斯康达/Realtek 等首包联动丢参时自动做一次精准补偿下发并复核，GPV 失败/异常或复核仍不一致均严格判失败 */
    @SuppressWarnings("unchecked")
    private void verify(String sn, Map<String, String> expected,
                        Map<String, Map<String, String>> expectedSpecs,
                        Set<String> softVerifyPaths, boolean newlyCreatedWan,
                        List<Map<String, String>> detail, Map<String, Object> out) {
        if (expected.isEmpty()) {
            out.put("verified", "skip");
            return;
        }
        try {
            Map<String, String> liveReturned = fetchVerifyValues(sn, expected.keySet(), detail, out);
            if (liveReturned == null) {
                return;
            }
            List<String> hardMismatches = collectHardMismatches(expected, liveReturned, softVerifyPaths);
            if (!hardMismatches.isEmpty() && isOnlyTransientWifiRadioMismatch(hardMismatches, expected, liveReturned)) {
                Map<String, String> settledFirst = waitWifiRadioSettle(sn, expected, softVerifyPaths, detail, out,
                        "WiFi 射频重载中");
                if (settledFirst == null) {
                    return;
                }
                liveReturned = settledFirst;
                hardMismatches = collectHardMismatches(expected, liveReturned, softVerifyPaths);
                if (hardMismatches.isEmpty()) {
                    Logs.info(Logs.Module.CPE_PUSH, "WiFi 射频重载落稳后回读全部一致 sn={}", sn);
                    detail.add(row("回读确认", "WiFi 射频重载落稳后全部参数已一致", "ok", ""));
                }
            }
            if (!hardMismatches.isEmpty() && expectedSpecs != null && !expectedSpecs.isEmpty()) {
                boolean retried = compensateMismatchedParams(sn, hardMismatches, expectedSpecs, newlyCreatedWan, detail);
                if (retried) {
                    Map<String, String> secondReturned = fetchVerifyValues(sn, expected.keySet(), detail, out);
                    if (secondReturned == null) {
                        return;
                    }
                    liveReturned = secondReturned;
                    List<String> afterRetry = collectHardMismatches(expected, liveReturned, softVerifyPaths);
                    if (afterRetry.isEmpty()) {
                        Logs.info(Logs.Module.CPE_PUSH, "回读差异二次补偿下发成功 sn={} 补偿参数数={}", sn, hardMismatches.size());
                        detail.add(row("回读补偿", hardMismatches.size() + " 个差异参数补偿重发后已生效", "ok", ""));
                    } else if (isOnlyTransientWifiRadioMismatch(afterRetry, expected, liveReturned)) {
                        Map<String, String> settled = waitWifiRadioSettle(sn, expected, softVerifyPaths, detail, out,
                                "补偿后 WiFi 射频重载中");
                        if (settled == null) {
                            return;
                        }
                        liveReturned = settled;
                        if (collectHardMismatches(expected, liveReturned, softVerifyPaths).isEmpty()) {
                            Logs.info(Logs.Module.CPE_PUSH, "WiFi 射频重载落稳后回读全部一致 sn={}", sn);
                            detail.add(row("回读补偿", "WiFi 射频重载落稳后全部参数已一致", "ok", ""));
                        }
                    }
                }
            }
            int diff = 0;
            List<String> diffSummary = new ArrayList<>();
            for (Map.Entry<String, String> e : expected.entrySet()) {
                // 严格仅以本次回读 GPV 真实返回值为准，禁止回退到 SPV 写入前的本地乐观缓存！
                String path = e.getKey();
                String actual = liveReturned.get(path);
                boolean soft = softVerifyPaths != null && softVerifyPaths.contains(path);
                if (actual == null) {
                    if (soft) {
                        detail.add(row("回读确认", path, "skip", "非核心自动派生参数未返回，跳过校验"));
                        continue;
                    }
                    detail.add(row("回读确认", path, "fail", "设备回读 GPV 未返回该参数"));
                    if (diffSummary.size() < 3) {
                        diffSummary.add(path + "(未返回)");
                    }
                    diff++;
                } else if (!same(path, actual, e.getValue())) {
                    String safeExp = com.PilotACS.cpe.service.BusinessSnapshotService.sanitizeSipUri(e.getValue());
                    String safeAct = com.PilotACS.cpe.service.BusinessSnapshotService.sanitizeSipUri(actual);
                    if (soft) {
                        detail.add(row("回读确认", path, "skip",
                                "固件按业务策略保持为 " + safeAct + "（期望 " + safeExp + "），不影响下发生效"));
                        continue;
                    }
                    detail.add(row("回读确认", path, "fail",
                            "期望 " + safeExp + "，设备实际 " + safeAct));
                    if (diffSummary.size() < 3) {
                        diffSummary.add(path + "(期望=" + safeExp + ", 实际=" + safeAct + ")");
                    }
                    diff++;
                }
            }
            out.put("verified", diff == 0 ? "yes" : "partial");
            out.put("verifyTotal", expected.size());
            out.put("verifyDiff", diff);
            Logs.info(Logs.Module.CPE_PUSH, "回读确认 sn={} 比对={} 个 差异={} 个{}", sn, expected.size(), diff,
                    diff == 0 ? "" : " 差异项=" + diffSummary);
            if (diff == 0) {
                detail.add(row("回读确认", expected.size() + " 个参数全部一致", "ok", ""));
            } else {
                out.put("success", false);
                out.put("error", "下发参数回读校验存在 " + diff + "/" + expected.size() + " 个参数不一致: "
                        + String.join("; ", diffSummary));
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "回读确认失败", e, "sn", sn);
            out.put("verified", "unknown");
            out.put("success", false);
            out.put("error", "下发参数回读校验异常: " + e.getMessage());
            detail.add(row("回读确认", "", "fail", "回读失败: " + e.getMessage()));
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> fetchVerifyValues(String sn, Collection<String> keys,
                                                  List<Map<String, String>> detail, Map<String, Object> out) {
        long taskId = taskService.createTask(sn, "GetParameterValues",
                Map.of("names", List.copyOf(keys), "noResultValues", true, "__summary", "参数回读校验"),
                "verify");
        TaskService.WaitResult wait = awaitWithCapacityFallback(taskId, Duration.ofSeconds(60));
        Map<String, Object> task = wait.task();
        String st = task == null ? null : String.valueOf(task.get("status"));
        if ("queued".equals(st) && wait.outcome() == TaskService.WaitOutcome.TIMEOUT) {
            taskService.cancelQueuedTask(taskId, sn, "回读校验超时取消排队");
        }
        if (!"success".equals(st)) {
            waitRegistry.takeGpvResult(taskId);
            String err = "回读 GPV 未成功完成(" + st + ")";
            out.put("verified", "unknown");
            out.put("success", false);
            out.put("error", err);
            detail.add(row("回读确认", "", "fail", err));
            return null;
        }
        Map<String, String> liveReturned = new LinkedHashMap<>();
        Map<String, String> memVals = waitRegistry.takeGpvResult(taskId);
        if (memVals != null) {
            liveReturned.putAll(memVals);
        } else {
            Object rc = task.get("result_content");
            if (rc instanceof String json && !json.isBlank()) {
                try {
                    Map<String, Object> parsed = JSON.readValue(json, Map.class);
                    Object gv = parsed.get("values");
                    if (gv instanceof Map<?, ?> mv) {
                        mv.forEach((k, v) -> {
                            if (k != null && v != null) {
                                liveReturned.put(String.valueOf(k), String.valueOf(v));
                            }
                        });
                    }
                } catch (Exception ignore) {
                }
            }
        }
        return liveReturned;
    }

    private static List<String> collectHardMismatches(Map<String, String> expected,
                                                      Map<String, String> liveReturned,
                                                      Set<String> softVerifyPaths) {
        List<String> mismatched = new ArrayList<>();
        for (Map.Entry<String, String> e : expected.entrySet()) {
            String path = e.getKey();
            if (softVerifyPaths != null && softVerifyPaths.contains(path)) {
                continue;
            }
            String actual = liveReturned.get(path);
            if (observation(path, actual, e.getValue()) == Observation.OBSERVED_MISMATCH) {
                mismatched.add(path);
            }
        }
        return mismatched;
    }

    static Observation observation(String path, String actual, String expected) {
        return actual == null ? Observation.NOT_OBSERVED
                : same(path, actual, expected) ? Observation.OBSERVED_MATCH : Observation.OBSERVED_MISMATCH;
    }

    private static final Pattern WLAN_INSTANCE_BASE = Pattern.compile("^(.*\\.(?:WLANConfiguration|LANWLANConfiguration)\\.\\d+\\.)");

    private static String extractWlanInstanceBase(String path) {
        if (path == null) {
            return null;
        }
        Matcher m = WLAN_INSTANCE_BASE.matcher(path);
        return m.find() ? m.group(1) : null;
    }

    private static boolean isWifiRadioLeaf(String wlanBase, String path) {
        if (wlanBase == null || path == null || !path.startsWith(wlanBase)) {
            return false;
        }
        String rel = path.substring(wlanBase.length());
        return "RadioEnabled".equals(rel)
                || "X_HW_RadioEnable".equals(rel)
                || "X_CMCC_RadioEnable".equals(rel)
                || "X_CMCC_APModuleEnable".equals(rel)
                || "X_CT-COM_APModuleEnable".equals(rel)
                || "X_CU-COM_APModuleEnable".equals(rel)
                || "X_CU_APModuleEnable".equals(rel)
                || "X_CTC_APModuleEnable".equals(rel);
    }

    /** 是否仅剩 WiFi 射频开启状态瞬态回读为 0（且同实例 Enable=1 已回读生效，允许短暂等待无线驱动重载后复核一次） */
    private static boolean isOnlyTransientWifiRadioMismatch(List<String> mismatches,
                                                            Map<String, String> expected,
                                                            Map<String, String> liveReturned) {
        if (mismatches == null || mismatches.isEmpty()) {
            return false;
        }
        for (String path : mismatches) {
            String wlanBase = extractWlanInstanceBase(path);
            if (!isWifiRadioLeaf(wlanBase, path)) {
                return false;
            }
            String exp = expected.get(path);
            if (!"1".equals(exp) && !"true".equalsIgnoreCase(exp)) {
                return false;
            }
            String actualRadio = liveReturned.get(path);
            if (actualRadio == null || (!"0".equals(actualRadio.trim()) && !"false".equalsIgnoreCase(actualRadio.trim()))) {
                return false;
            }
            String enablePath = wlanBase + "Enable";
            String expectedEnable = expected.get(enablePath);
            if (expectedEnable == null || (!"1".equals(expectedEnable) && !"true".equalsIgnoreCase(expectedEnable))) {
                return false;
            }
            String actualEnable = liveReturned.get(enablePath);
            if (actualEnable == null || !same(enablePath, actualEnable, expectedEnable)) {
                return false;
            }
        }
        return true;
    }

    /** 等待无线驱动短暂重载落稳（最多 2 轮 * 1500ms = 3s，提前恢复立即返回；仍为 0 时由调用方严格 fail-closed） */
    private Map<String, String> waitWifiRadioSettle(String sn, Map<String, String> expected,
                                                    Set<String> softVerifyPaths,
                                                    List<Map<String, String>> detail,
                                                    Map<String, Object> out, String stageLabel) {
        Map<String, String> latest = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            Logs.info(Logs.Module.CPE_PUSH, "{}，第 {}/2 次等待 1500ms 后复核 RadioEnabled sn={}", stageLabel, attempt, sn);
            try {
                Thread.sleep(1500L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            latest = fetchVerifyValues(sn, expected.keySet(), detail, out);
            if (latest == null) {
                return null;
            }
            List<String> rem = collectHardMismatches(expected, latest, softVerifyPaths);
            if (rem.isEmpty() || !isOnlyTransientWifiRadioMismatch(rem, expected, latest)) {
                return latest;
            }
        }
        return latest;
    }

    /** 对首次回读不一致的参数做精准补偿 SPV：先原子直发（WAN 保留 VLANMode/Mode 先于 VLANIDMark 与 ServiceList；WiFi 仅精准重发差异叶子，绝不额外附带未失配的 RadioEnabled/Enable 以免反冲覆盖 X_CT-COM_SSIDHide），仅在 WAN 直发被固件 Fault 拒绝时才短时 Enable=0 解锁并在 finally 恢复存量连接 */
    private boolean compensateMismatchedParams(String sn, List<String> hardMismatches,
                                               Map<String, Map<String, String>> expectedSpecs,
                                               boolean newlyCreatedWan,
                                               List<Map<String, String>> detail) {
        Set<String> mismatchSet = new LinkedHashSet<>(hardMismatches);
        boolean touchesWanVlan = hardMismatches.stream().anyMatch(p -> {
            String low = p.toLowerCase(Locale.ROOT);
            return low.contains("vlan") || low.contains("servicelist");
        });
        boolean touchesWanObj = hardMismatches.stream().anyMatch(p -> {
            String low = p.toLowerCase(Locale.ROOT);
            return p.contains(".WANIPConnection.") || p.contains(".WANPPPConnection.")
                    || p.contains(".WANConnectionDevice.")
                    || low.contains("linkconfig.") || low.contains("vlanconfig.");
        });
        List<Map<String, String>> retryValues = new ArrayList<>();
        Map<String, String> wanEnableSpec = null;
        for (Map.Entry<String, Map<String, String>> e : expectedSpecs.entrySet()) {
            String path = e.getKey();
            Map<String, String> spec = e.getValue();
            if (touchesWanObj && path.endsWith(".Enable")
                    && (path.contains(".WANIPConnection.") || path.contains(".WANPPPConnection."))
                    && ("1".equals(spec.get("value")) || "true".equalsIgnoreCase(spec.get("value")))) {
                wanEnableSpec = spec;
                continue;
            }
            String pathLow = path.toLowerCase(Locale.ROOT);
            boolean includeSiblingMode = touchesWanVlan && (
                    pathLow.endsWith("vlanmode")
                            || pathLow.endsWith("vlanenable")
                            || pathLow.endsWith("vlanenabled")
                            || ((pathLow.contains("linkconfig.") || pathLow.contains("vlanconfig.")) && path.endsWith(".Mode")));
            if (mismatchSet.contains(path) || includeSiblingMode) {
                retryValues.add(new LinkedHashMap<>(spec));
            }
        }
        boolean wanEnableItselfMismatched = wanEnableSpec != null && mismatchSet.contains(wanEnableSpec.get("name"));
        boolean onlyWanEnableMismatched = wanEnableItselfMismatched && retryValues.isEmpty();
        if (retryValues.isEmpty() && !wanEnableItselfMismatched) {
            return false;
        }
        if (wanEnableSpec != null) {
            retryValues.add(new LinkedHashMap<>(wanEnableSpec));
        }
        Logs.info(Logs.Module.CPE_PUSH, "首次回读存在 {} 个差异参数，执行 1 次补偿重发 sn={} 项={}",
                hardMismatches.size(), sn, hardMismatches);
        Map<String, Object> directParams = new LinkedHashMap<>();
        directParams.put("values", retryValues);
        directParams.put("readback", false);
        directParams.put("__summary", "回读差异补偿下发");
        Map<String, Object> directRes = runTask(sn, "SetParameterValues", "", directParams, "verify-retry");
        boolean directOk = directRes != null && Boolean.TRUE.equals(directRes.get("ok"));
        if (directOk) {
            return true;
        }
        String directFault = directRes == null ? "" : String.valueOf(directRes.getOrDefault("fault", ""));
        boolean wanFaultNeedsUnlock = wanEnableSpec != null && !onlyWanEnableMismatched
                && (SPV_REJECT.matcher(directFault).find() || Pattern.compile("\\b9002\\b").matcher(directFault).find());
        if (!wanFaultNeedsUnlock) {
            detail.add(row("回读补偿", "", "skip",
                    "差异参数补偿重发未成功: " + (directFault.isBlank() ? "无结果" : directFault)));
            return true;
        }
        WanContext context = wanContext.get();
        Matcher target = WAN_INSTANCE.matcher(wanEnableSpec.get("name"));
        CwmpSession session = cwmpService.findSessionBySn(sn);
        if (context == null || session == null || session.isEnded()
                || session.getGeneration() != context.preflight().sessionGen() || !target.find()
                || classifyWan(context.live(), context.merged(), target.group(1),
                        extractConnectionRequestHost(sn, BusinessPaths.detectRoot(context.merged(), null), context.merged()),
                        context.preflight()) != WanRole.NON_MANAGEMENT_VERIFIED) {
            detail.add(row("回读补偿", wanEnableSpec.get("name"), "skip", "WAN 未通过本会话非管理通道预检，禁止暂关"));
            return true;
        }
        // 仅在原子直发被固件拒绝（需先关闭 WAN 才能改 VLAN/ServiceList）时才走 Enable=0 解锁，并用 try/finally 包裹暂关与补偿两步，保证存量连接在任何超时/失败/异常下必恢复 Enable=1
        Map<String, Object> disableParams = new LinkedHashMap<>();
        disableParams.put("values", List.of(item(wanEnableSpec.get("name"), "0",
                wanEnableSpec.getOrDefault("type", "xsd:boolean"))));
        disableParams.put("readback", false);
        disableParams.put("__summary", "回读补偿前暂关WAN连接");
        boolean compensatedOk = false;
        boolean disableMayHaveApplied = false;
        try {
            disableMayHaveApplied = true;
            Map<String, Object> disableRes = runTask(sn, "SetParameterValues", "", disableParams, "verify-retry");
            if (disableRes == null || !Boolean.TRUE.equals(disableRes.get("ok"))) {
                String disFault = disableRes == null ? "" : String.valueOf(disableRes.getOrDefault("fault", ""));
                boolean explicitFaultRejected = SPV_REJECT.matcher(disFault).find()
                        || Pattern.compile("\\b900[12]\\b").matcher(disFault).find();
                if (explicitFaultRejected) {
                    disableMayHaveApplied = false;
                }
                detail.add(row("回读补偿", "", "skip",
                        "差异参数补偿暂关 WAN 未成功: " + (disFault.isBlank() ? "无结果" : disFault)));
                return true;
            }
            Map<String, Object> retryParams = new LinkedHashMap<>();
            retryParams.put("values", retryValues);
            retryParams.put("readback", false);
            retryParams.put("__summary", "回读差异解锁补偿下发");
            Map<String, Object> res = runTask(sn, "SetParameterValues", "", retryParams, "verify-retry");
            compensatedOk = res != null && Boolean.TRUE.equals(res.get("ok"));
            if (!compensatedOk) {
                detail.add(row("回读补偿", "", "skip",
                        "差异参数解锁补偿重发未成功: " + (res == null ? "无结果" : res.get("fault"))));
            }
        } finally {
            if (disableMayHaveApplied && !compensatedOk && !newlyCreatedWan) {
                try {
                    Map<String, Object> restoreParams = new LinkedHashMap<>();
                    restoreParams.put("values", List.of(new LinkedHashMap<>(wanEnableSpec)));
                    restoreParams.put("readback", false);
                    restoreParams.put("__summary", "补偿失败恢复存量WAN使能");
                    Map<String, Object> restoreRes = runTask(sn, "SetParameterValues", "", restoreParams, "verify-restore");
                    boolean restored = restoreRes != null && Boolean.TRUE.equals(restoreRes.get("ok"));
                    detail.add(row("恢复存量WAN使能", wanEnableSpec.get("name"), restored ? "ok" : "fail",
                            restored ? "补偿失败后已独立恢复存量连接 Enable=1" : "恢复存量连接 Enable=1 失败"));
                } catch (Exception restoreEx) {
                    Logs.warn(Logs.Module.CPE_PUSH, "补偿失败后恢复存量 WAN Enable=1 异常 sn={} path={}: {}",
                            sn, wanEnableSpec.get("name"), restoreEx.getMessage());
                    detail.add(row("恢复存量WAN使能", wanEnableSpec.get("name"), "fail",
                            "恢复存量连接 Enable=1 异常: " + restoreEx.getMessage()));
                }
            }
        }
        return true;
    }

    private static boolean isPppRoutedType(String value) {
        String v = value == null ? "" : value.trim();
        return "IP_Routed".equalsIgnoreCase(v) || "PPPoE_Routed".equalsIgnoreCase(v);
    }

    private static boolean same(String path, String a, String b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a.equals(b)) {
            return true;
        }
        // WANPPPConnection.ConnectionType：TR-098 标准值为 IP_Routed，移动等定制固件受理后回读为 PPPoE_Routed，
        // 二者同为 PPPoE 路由拨号。若判为不一致，会触发回滚删掉刚建好的拨号连接，而存量 WAN 此前已被删除。
        if (path != null && path.endsWith(".ConnectionType") && path.contains(".WANPPPConnection.")
                && isPppRoutedType(a) && isPppRoutedType(b)) {
            return true;
        }
        // SIP.URI 允许固件在回读时自动补全或剥离 sip:/@domain，但号码/用户部分必须严格大小写精确一致
        if (path != null && (path.endsWith(".SIP.URI") || path.endsWith(".URI") || path.endsWith(".SIP_URI"))) {
            String u1 = extractSipUser(a);
            String u2 = extractSipUser(b);
            return !u1.isEmpty() && u1.equals(u2);
        }
        // 运营商 ServiceList 兼容 VOIP <-> VOICE 与逗号/下划线分隔等价
        if (path != null && path.toLowerCase(Locale.ROOT).endsWith("servicelist")) {
            return normalizeServiceTokensForCompare(a).equals(normalizeServiceTokensForCompare(b));
        }
        // 端口绑定列表兼容部分固件回读自动补/去尾点及逗号空格差异
        if (path != null && (path.toLowerCase(Locale.ROOT).endsWith("laninterface")
                || path.toLowerCase(Locale.ROOT).endsWith("bindphyportinfo")
                || path.toLowerCase(Locale.ROOT).endsWith("bindlanport")
                || path.toLowerCase(Locale.ROOT).endsWith("laninterfacebind"))) {
            return normalizeBindListForCompare(a).equals(normalizeBindListForCompare(b));
        }
        // SSID、账号、号码等大小写敏感值必须严格精确匹配，不得忽略大小写
        if (path != null && (path.endsWith(".SSID") || path.endsWith(".Username")
                || path.endsWith(".UserName") || path.endsWith(".AuthUserName")
                || path.endsWith(".DirectoryNumber"))) {
            return false;
        }
        String x = a.trim();
        String y = b.trim();
        if (x.equalsIgnoreCase(y)) {
            return true;
        }
        Boolean bx = parseBoolLoose(x);
        Boolean by = parseBoolLoose(y);
        if (bx != null && by != null) {
            return bx.equals(by);
        }
        if (("WPAand11i".equalsIgnoreCase(x) && "WPA/WPA2".equalsIgnoreCase(y))
                || ("WPA/WPA2".equalsIgnoreCase(x) && "WPAand11i".equalsIgnoreCase(y))) {
            return true;
        }
        if (("11i".equalsIgnoreCase(x) && "WPA2".equalsIgnoreCase(y))
                || ("WPA2".equalsIgnoreCase(x) && "11i".equalsIgnoreCase(y))) {
            return true;
        }
        if (("Basic".equalsIgnoreCase(x) && "None".equalsIgnoreCase(y))
                || ("None".equalsIgnoreCase(x) && "Basic".equalsIgnoreCase(y))) {
            return true;
        }
        return false;
    }

    private static Set<String> normalizeServiceTokensForCompare(String raw) {
        Set<String> set = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return set;
        }
        for (String t : raw.split("[,_\\s/]+")) {
            String u = t.trim().toUpperCase(Locale.ROOT);
            if (u.isEmpty()) {
                continue;
            }
            if ("VOICE".equals(u)) {
                u = "VOIP";
            }
            set.add(u);
        }
        return set;
    }

    /** 提取 SIP URI 的用户/号码主体（完整支持 RFC3261 name-addr 与 user:password@host 密码剥离） */
    private static String extractSipUser(String raw) {
        String clean = com.PilotACS.cpe.service.BusinessSnapshotService.cleanSipNumber(raw);
        return clean == null ? "" : clean;
    }

    private static Boolean parseBoolLoose(String s) {
        if ("1".equals(s) || "true".equalsIgnoreCase(s)) {
            return Boolean.TRUE;
        }
        if ("0".equals(s) || "false".equalsIgnoreCase(s)) {
            return Boolean.FALSE;
        }
        return null;
    }

    private static Map<String, String> row(String step, String path, String status, String message) {
        Map<String, String> row = new LinkedHashMap<>();
        row.put("step", step);
        row.put("path", path == null ? "" : path);
        row.put("status", status);
        row.put("message", message == null ? "" : message);
        return row;
    }

    private record ExistingWan(int wd, int cd, String connType, int inst, String base,
                               boolean tr069, boolean identityKnown, boolean emptyOrphan,
                               String serviceList, String vlanId, Map<String, String> currentLinks) {
    }

    public static WanRole classifyWan(DeviceData live, DeviceData merged, String instNoDot,
                                       String crHost, WanPreflight preflight) {
        if (isTr069Connection(live, instNoDot, crHost) || isTr069Connection(merged, instNoDot, crHost)) {
            return WanRole.MANAGEMENT;
        }
        return preflight != null && preflight.sessionGen() > 0 && preflight.verifiedInstances().contains(instNoDot)
                ? WanRole.NON_MANAGEMENT_VERIFIED : WanRole.UNKNOWN;
    }

    private static void requireNonManagement(WanRole role) {
        if (role != WanRole.NON_MANAGEMENT_VERIFIED) {
            throw new BusinessException(400, role == WanRole.MANAGEMENT
                    ? "目标承载 TR069 管理通道，禁止修改或删除" : "WAN 身份未知，请先刷新业务信息");
        }
    }

    private static final Pattern WAN_INSTANCE = Pattern.compile(
            "^(.*\\.WAN(?:IP|PPP)Connection\\.\\d+)(?:\\.|$)");

    static boolean isAllowedCreatedTarget(String type, String target, Set<String> created) {
        if (target == null || created == null || created.isEmpty()) {
            return false;
        }
        if ("DeleteObject".equals(type)) {
            String normalized = normalizeObjectPath(target);
            return created.stream().anyMatch(normalized::equals);
        }
        return created.stream().anyMatch(target::startsWith);
    }

    private static boolean wanPath(String path) {
        return path.contains(".WANDevice.") || path.contains(".WANConnectionDevice.")
                || path.startsWith("Device.IP.Interface.") || path.startsWith("Device.PPP.Interface.");
    }

    private static Map<String, String> rpcValues(Map<String, Object> params) {
        Map<String, String> paths = new LinkedHashMap<>();
        Object raw = params.getOrDefault("values", params.get("items"));
        if (raw instanceof Map<?, ?> map) {
            map.forEach((key, value) -> paths.put(String.valueOf(key), value == null ? "" : String.valueOf(value)));
        } else if (raw instanceof List<?> list) {
            for (Object value : list) {
                if (value instanceof Map<?, ?> item && item.get("name") instanceof String name) {
                    paths.put(name, item.get("value") == null ? "" : String.valueOf(item.get("value")));
                }
            }
        }
        return paths;
    }

    public boolean requiresManagementAdmin(String sn, String rpcName, Map<String, Object> params) {
        if (!Set.of("SetParameterValues", "AddObject", "DeleteObject").contains(rpcName)) {
            return false;
        }
        List<String> paths = new ArrayList<>(rpcValues(params).keySet());
        if (params.get("path") instanceof String path) {
            paths.add(path);
        }
        for (String path : paths) {
            if (path.contains("ManagementServer.") || wanPath(path)) {
                // 原始 RPC 入口没有同代次预检证据，WAN 至少为 UNKNOWN。
                return true;
            }
        }
        return false;
    }

    private void assertWanTaskSafe(String sn, String type, String path, Map<String, Object> params) {
        if (!Set.of("SetParameterValues", "SPV", "DeleteObject", "AddObject").contains(type)) {
            return;
        }
        Map<String, String> values = rpcValues(params);
        List<String> paths = new ArrayList<>(values.keySet());
        if (path != null && !path.isBlank()) {
            paths.add(path);
        }
        WanContext context = wanContext.get();
        VerifiedLanContext lanCtx = verifiedLanContext.get();
        for (String target : paths) {
            if (!wanPath(target)) {
                continue;
            }
            CwmpSession current = cwmpService.findSessionBySn(sn);
            if (target.startsWith("Device.IP.Interface.")
                    && ("SetParameterValues".equals(type) || "SPV".equals(type))
                    && lanCtx != null && sn.equals(lanCtx.sn())
                    && target.startsWith(lanCtx.lanIfBase())
                    && (lanCtx.sessionGen() == 0L
                    || (current != null && !current.isEnded() && current.getGeneration() == lanCtx.sessionGen()))) {
                continue;
            }
            if (context == null || !sn.equals(context.sn()) || current == null || current.isEnded()
                    || current.getGeneration() != context.preflight().sessionGen()) {
                requireNonManagement(WanRole.UNKNOWN);
            }
            if ("AddObject".equals(type)) {
                continue;
            }
            if (isAllowedCreatedTarget(type, target, context.created())) {
                continue;
            }
            Matcher instance = WAN_INSTANCE.matcher(target);
            String root = BusinessPaths.detectRoot(context.merged(), null);
            String crHost = extractConnectionRequestHost(sn, root, context.merged());
            if (instance.find()) {
                requireNonManagement(classifyWan(context.live(), context.merged(), instance.group(1),
                        crHost, context.preflight()));
                continue;
            }
            Matcher cd = Pattern.compile("^(.*\\.WANConnectionDevice\\.\\d+\\.)(.*)$").matcher(target);
            if (!cd.matches()) {
                requireNonManagement(WanRole.UNKNOWN);
            }
            String cdBase = cd.group(1);
            boolean hasConnection = false;
            for (String conn : List.of("WANIPConnection", "WANPPPConnection")) {
                for (Integer number : context.merged().instances(cdBase + conn + ".")) {
                    hasConnection = true;
                    WanRole role = classifyWan(context.live(), context.merged(), cdBase + conn + "." + number,
                            crHost, context.preflight());
                    if (role != WanRole.NON_MANAGEMENT_VERIFIED) {
                        if ("DeleteObject".equals(type)
                                || !java.util.Objects.equals(context.live().value(target), values.get(target))) {
                            requireNonManagement(role);
                        }
                    }
                }
            }
            if ("DeleteObject".equals(type) && !context.preflight().complete()) {
                requireNonManagement(WanRole.UNKNOWN);
            }
            if (!hasConnection && !"DeleteObject".equals(type)) {
                requireNonManagement(WanRole.UNKNOWN);
            }
        }
    }

    private static Map<String, String> linkSnapshot(DeviceData live, String cdBase) {
        Map<String, String> values = new LinkedHashMap<>();
        live.all().forEach((path, param) -> {
            if (path.startsWith(cdBase) && param.ts() != CpeParam.TS_UNKNOWN && param.value() != null) {
                values.put(path, param.value());
            }
        });
        return values;
    }

    private static void assertLinkWriteSafe(int cd, List<ExistingWan> all, Map<String, String> linkValues) {
        for (ExistingWan wan : all) {
            if (wan.cd != cd || (!wan.tr069 && wan.identityKnown)) {
                continue;
            }
            for (var entry : linkValues.entrySet()) {
                if (!java.util.Objects.equals(wan.currentLinks.get(entry.getKey()), entry.getValue())) {
                    throw new BusinessException(400, "共享 WANConnectionDevice 存在管理或未知连接，禁止修改链路层");
                }
            }
        }
    }

    private static Map<String, String> plainValues(Map<String, TypedVal> values) {
        Map<String, String> result = new LinkedHashMap<>();
        values.forEach((path, value) -> result.put(path, value.value));
        return result;
    }

    /** 渲染 WAN 类意图：仅以实测 liveData 枚举存量 WAN（彻底杜绝模板幽灵复活），TR069 保护失败关闭 */
    private void renderWan(String sn, String root, DeviceData data, DeviceData liveData, WanPreflight preflight,
                           String category, Map<String, Object> fields, boolean incremental,
                           List<Map.Entry<String, String>> plan, List<Map<String, String>> detail) {
        if ("WAN_PPPOE".equals(category)) {
            if (text(fields, "username") == null || text(fields, "password") == null) {
                throw new BusinessException(400, "WAN PPPoE 模板缺少必需的拨号账号或拨号口令");
            }
        } else if ("WAN_STATIC".equals(category)) {
            if (text(fields, "external_ip") == null || text(fields, "subnet_mask") == null
                    || text(fields, "default_gateway") == null) {
                throw new BusinessException(400, "WAN 静态 IP 模板缺少必需的静态 IP、子网掩码或默认网关");
            }
        }
        String wanDevicePrefix = root + "WANDevice.";
        List<Integer> liveWds = liveData.instances(wanDevicePrefix);
        List<Integer> schemaWds = data.instances(wanDevicePrefix);
        List<Integer> wanDevices = new ArrayList<>(new LinkedHashSet<>(liveWds));
        for (Integer wd : schemaWds) {
            if (!wanDevices.contains(wd)) {
                wanDevices.add(wd);
            }
        }
        if (wanDevices.isEmpty()) {
            throw new BusinessException("设备参数树无 WANDevice 实例，无法下发 WAN 业务");
        }
        int targetWd = pickTargetWanDevice(wanDevices, wanDevicePrefix, data, liveData);
        String cdPrefix = wanDevicePrefix + targetWd + ".WANConnectionDevice.";
        List<Integer> liveCdInstances = liveData.instances(cdPrefix);
        List<Integer> schemaCdInstances = data.instances(cdPrefix);
        List<Integer> cdInstances = new ArrayList<>(new LinkedHashSet<>(liveCdInstances));
        for (Integer cd : schemaCdInstances) {
            if (!cdInstances.contains(cd)) {
                cdInstances.add(cd);
            }
        }
        if (cdInstances.isEmpty()) {
            throw new BusinessException("设备参数树无 WANConnectionDevice 实例，无法下发 WAN 业务");
        }

        String crHost = extractConnectionRequestHost(sn, root, data);
        List<ExistingWan> allExisting = new ArrayList<>();
        for (Integer cd : new LinkedHashSet<>(cdInstances)) {
            String cdBaseNoDot = cdPrefix + cd;
            String linkVlan = readLinkConfigVlan(liveData, cdBaseNoDot);
            for (String ct : List.of("WANIPConnection", "WANPPPConnection")) {
                String pfx = cdPrefix + cd + "." + ct + ".";
                Set<Integer> instances = new LinkedHashSet<>(data.instances(pfx));
                instances.addAll(liveData.instances(pfx));
                for (Integer i : instances) {
                    String instNoDot = pfx + i;
                    WanRole role = classifyWan(liveData, data, instNoDot, crHost, preflight);
                    boolean isTr069 = role == WanRole.MANAGEMENT;
                    boolean known = role != WanRole.UNKNOWN;
                    String svc = findServiceListValue(liveData, instNoDot);
                    String connVlan = normalizeVlanVal(findConnVlanValue(liveData, instNoDot));
                    String vlan = connVlan != null ? connVlan : linkVlan;
                    boolean emptyOrphan = preflight.complete() && role == WanRole.NON_MANAGEMENT_VERIFIED
                            && isEmptyOrphanWan(liveData, instNoDot, vlan);
                    allExisting.add(new ExistingWan(targetWd, cd, ct, i, instNoDot + ".",
                            isTr069, known, emptyOrphan, svc, vlan, linkSnapshot(liveData, cdPrefix + cd + ".")));
                }
            }
        }

        boolean pppoe = "WAN_PPPOE".equals(category)
                || ("WAN_BRIDGE".equals(category) && "PPPoE".equalsIgnoreCase(text(fields, "bridge_type")));
        boolean bridge = "WAN_BRIDGE".equals(category);
        String wantConnType = pppoe ? "WANPPPConnection" : "WANIPConnection";
        String serviceList = normalizeServiceList(text(fields, "service_list"), bridge);
        String vlanId = text(fields, "vlan_id");

        // 查找同模型参考实例前缀（优先实测同类型 WAN，兜底模板库参考实例），用于精准识别厂商私有叶子与类型
        String refWanBase = findReferenceWanBase(allExisting, data, cdPrefix, schemaCdInstances, wantConnType);

        // 先探测连接层是否存在可写 VLAN 叶子：若连接层 VLAN 可写（移动 CMCC / 华为 / 联通连接层机型），绝不误启用链路层 LinkConfig（彻底避免 Raisecom/NBEL 等移动光猫被误判多 CD 建 WANConnectionDevice.2）
        String probeBase = cdPrefix + "__NEW_CD__." + wantConnType + ".__NEW__.";
        String probeConnVlan = resolveConnVlanLeaf(data, probeBase, refWanBase);
        CpeParam probeConnVlanParam = probeConnVlan == null ? null : findTemplateParam(data, refWanBase, probeConnVlan);
        boolean hasWritableConnVlan = probeConnVlan != null && (probeConnVlanParam == null || probeConnVlanParam.writable());
        List<Integer> allScanCds = new ArrayList<>(new LinkedHashSet<>(liveCdInstances));
        for (Integer scd : schemaCdInstances) {
            if (!allScanCds.contains(scd)) {
                allScanCds.add(scd);
            }
        }
        boolean allowReadOnlyPonSchema = probeConnVlan == null;
        LinkConfigRef linkCfg = hasWritableConnVlan ? null
                : findLinkConfigRef(data, cdPrefix, allScanCds, allowReadOnlyPonSchema);
        logVlanTarget(sn, data, cdPrefix, linkCfg, hasWritableConnVlan ? probeConnVlan : null);

        // 判断是否为多 WANConnectionDevice 拓扑：链路层 LinkConfig（电信/联通 E8-C）或华为 X_HW_*；移动 CMCC 连接层固定单 WANConnectionDevice.1
        boolean multiCdTopology = (linkCfg != null && isCdTableWritable(data, cdPrefix))
                || isMultiCdTopology(data, cdPrefix, liveCdInstances, hasWritableConnVlan);

        if (!incremental && !preflight.complete()) {
            throw new BusinessException("WAN 清单不完整，请先刷新业务信息");
        }

        Set<Integer> keptCds = new LinkedHashSet<>();
        for (ExistingWan w : allExisting) {
            if (w.tr069 || (!w.identityKnown && !w.emptyOrphan) || incremental) {
                keptCds.add(w.cd);
            }
        }

        // 增量模式下：仅当已有非 TR069 同类型连接的 VLAN 与业务类型完全一致时才原地复用（幂等重放），否则一律新建实例，绝不覆盖前序 WAN！
        ExistingWan reusable = null;
        if (incremental) {
            boolean reqUntagged = vlanId == null || vlanId.isBlank() || "0".equals(vlanId.trim());
            for (ExistingWan w : allExisting) {
                if (w.tr069 || !w.identityKnown || !w.connType.equals(wantConnType)) {
                    continue;
                }
                boolean existUntagged = w.vlanId == null || w.vlanId.isBlank() || "0".equals(w.vlanId.trim());
                boolean sameVlan = reqUntagged
                        ? existUntagged
                        : (!existUntagged && vlanId.trim().equals(w.vlanId.trim()));
                boolean sameSvc = w.serviceList != null && !w.serviceList.isBlank()
                        && normalizeServiceList(w.serviceList, bridge).equalsIgnoreCase(serviceList);
                if (sameVlan && sameSvc) {
                    reusable = w;
                    break;
                }
            }
        }

        // 先构造目标实例路径与完整 SPV 参数包并做核心意图映射预校验，确认无缺失后再生成破坏性 DeleteObject / AddObject，
        // 彻底避免关键字段（VLAN / ServiceList / PPPoE账密 / 静态IP / 显式端口绑定）缺映射却删掉旧 WAN 并误报成功！
        String base;
        String targetCdPath;
        int fallbackCd = -1;
        int fallbackInst = -1;
        int singleTargetCd = cdInstances.get(0);
        for (ExistingWan w : allExisting) {
            if (w.tr069) {
                singleTargetCd = w.cd;
                break;
            }
        }
        String connObj = null;
        if (reusable != null) {
            base = reusable.base;
            targetCdPath = cdPrefix + reusable.cd + ".";
        } else if (multiCdTopology) {
            int maxCd = liveCdInstances.stream().mapToInt(Integer::intValue).max()
                    .orElse(cdInstances.stream().mapToInt(Integer::intValue).max().orElse(1));
            fallbackCd = maxCd + 1;
            targetCdPath = cdPrefix + "__NEW_CD__.";
            connObj = targetCdPath + wantConnType + ".";
            base = connObj + "__NEW__.";
        } else {
            targetCdPath = cdPrefix + singleTargetCd + ".";
            connObj = targetCdPath + wantConnType + ".";
            int maxInst = liveData.instances(connObj).stream().mapToInt(Integer::intValue).max().orElse(0);
            fallbackInst = maxInst + 1;
            base = connObj + "__NEW__.";
        }

        boolean untagged = vlanId == null || vlanId.isBlank() || "0".equals(vlanId.trim());
        String connVlanLeaf = resolveConnVlanLeaf(data, base, refWanBase);
        if (!untagged && connVlanLeaf == null && linkCfg == null) {
            logMissingWanVlanDiagnostics(sn, wanDevices, targetWd, cdPrefix, liveCdInstances, schemaCdInstances, refWanBase, data);
            throw new BusinessException("当前机型参数树缺少 VLAN ID 映射节点（目标 VLAN=" + vlanId.trim() + "），已中止 WAN 下发以防误删旧连接");
        }

        // 电信 E8-C / 联通 / 中兴等链路层 VLAN 参数包（位于 WANConnectionDevice.{cd}.*LinkConfig. 或直挂 WANConnectionDevice.{cd}.）
        if (linkCfg != null && !multiCdTopology && reusable == null) {
            for (ExistingWan w : allExisting) {
                if (w.cd == singleTargetCd && w.tr069) {
                    boolean trUntagged = w.vlanId == null || w.vlanId.isBlank() || "0".equals(w.vlanId.trim());
                    boolean sameVlan = untagged ? trUntagged : (!trUntagged && vlanId.trim().equals(w.vlanId.trim()));
                    if (!sameVlan) {
                        throw new BusinessException("当前机型 WANConnectionDevice 不可新增且 TR069 占用 WANConnectionDevice."
                                + singleTargetCd + "（VLAN=" + (trUntagged ? "无" : w.vlanId.trim())
                                + "），为防覆盖管理通道 VLAN 已中止下发");
                    }
                }
            }
        }
        Map<String, TypedVal> linkValues = new LinkedHashMap<>();
        if (linkCfg != null) {
            String linkBase = linkCfg.objName.isEmpty() ? targetCdPath : (targetCdPath + linkCfg.objName + ".");
            if (linkCfg.enableLeaf != null) {
                CpeParam ep = data.get(linkCfg.refLinkBase + linkCfg.enableLeaf);
                boolean isVlanEnableLeaf = linkCfg.enableLeaf.toLowerCase(Locale.ROOT).contains("vlan");
                String enableVal = (isVlanEnableLeaf && untagged) ? "0" : "1";
                if (reusable == null || ep == null || ep.writable()) {
                    putDirect(linkValues, data, linkCfg.refLinkBase, linkBase + linkCfg.enableLeaf, enableVal);
                }
            }
            if (!untagged) {
                if (linkCfg.modeLeaf != null) {
                    putDirect(linkValues, data, linkCfg.refLinkBase, linkBase + linkCfg.modeLeaf, linkCfg.taggedMode);
                }
                putDirect(linkValues, data, linkCfg.refLinkBase, linkBase + linkCfg.vlanLeaf, vlanId.trim());
                String prio = text(fields, "vlan_priority");
                if (prio != null && !prio.isBlank() && linkCfg.prioLeaf != null) {
                    putDirect(linkValues, data, linkCfg.refLinkBase, linkBase + linkCfg.prioLeaf, prio.trim());
                }
            } else if (linkCfg.modeLeaf != null) {
                String untagMode = "TAG".equalsIgnoreCase(linkCfg.taggedMode) ? "UNTAG"
                        : ("2".equals(linkCfg.taggedMode) ? "1" : "0");
                putDirect(linkValues, data, linkCfg.refLinkBase, linkBase + linkCfg.modeLeaf, untagMode);
            }
        }

        // 严格按 TR-069/CMCC 固件依赖顺序组装 WAN 连接参数包：
        // ConnectionType -> AddressingType -> VLANMode/VLANEnable -> VLANIDMark/802-1p -> ServiceList -> IPMode -> NATEnabled -> Name -> 其他 -> Enable=1
        Map<String, TypedVal> values = new LinkedHashMap<>();
        boolean routed = !bridge;
        putValue(values, data, base, refWanBase, detail, "ConnectionType",
                routed ? "IP_Routed" : (pppoe ? "PPPoE_Bridged" : "IP_Bridged"),
                "ConnectionType");
        if (routed && !pppoe) {
            String addrType = text(fields, "addr_type");
            if (addrType == null || addrType.isBlank()) {
                addrType = "WAN_STATIC".equals(category) ? "Static" : "DHCP";
            } else if ("dhcp".equalsIgnoreCase(addrType) || "ipoe".equalsIgnoreCase(addrType)) {
                addrType = "DHCP";
            } else if ("static".equalsIgnoreCase(addrType)) {
                addrType = "Static";
            }
            putOptionalValue(values, data, base, refWanBase, "寻址方式", addrType, "AddressingType", "IPAddressingType");
        }

        // 若该机型同时有链路层 LinkConfig VLAN 与连接层只读 VLAN 影子叶子，跳过只读影子叶子防 9008
        boolean writeConnVlan = connVlanLeaf != null && linkCfg == null;
        if (!untagged) {
            if (writeConnVlan) {
                // 必须先写 VLANMode=2 / VLANEnable=1 再写 VLANIDMark，防止瑞斯康达/Realtek 顺序校验把 VLANIDMark 清零！
                String vlanModeLeaf = resolveConnLeafOrSuffix(data, base, refWanBase, "vlanmode",
                        "X_CMCC_VLANMode", "X_CT-COM_VLANMode", "X_CTC_VLANMode",
                        "X_CU-COM_VLANMode", "X_CU_VLANMode", "X_CUC_VLANMode", "VLANMode");
                if (vlanModeLeaf != null) {
                    putDirect(values, data, refWanBase, vlanModeLeaf, "2");
                }
                String vlanEnLeaf = resolveConnLeafOrSuffix(data, base, refWanBase, "vlanenable",
                        "X_HW_VLANEnable", "X_CU-COM_VLANEnabled", "X_CU-COM_VLANEnable",
                        "X_CU_VLANEnabled", "X_CU_VLANEnable", "X_CUC_VLANEnabled",
                        "X_ZTE-COM_VLANEnable", "VLANEnabled", "VLANEnable");
                if (vlanEnLeaf != null) {
                    putDirect(values, data, refWanBase, vlanEnLeaf, "1");
                }
                // 所有厂商（含移动 X_CMCC_VLANIDMark）VLAN ID 均为整数，严禁拼空格优先级！
                putDirect(values, data, refWanBase, connVlanLeaf, vlanId.trim());
                String prio = text(fields, "vlan_priority");
                if (prio != null && !prio.isBlank()) {
                    putOptionalValue(values, data, base, refWanBase, "802.1p 优先级策略", "Specified", "X_HW_PriPolicy");
                    putOptionalValue(values, data, base, refWanBase, "802.1p 优先级", prio.trim(), VLAN_PRIO_LEAVES);
                }
            }
        } else if (connVlanLeaf != null || linkCfg == null) {
            // 无 VLAN / 透明模式：移动/电信/联通 VLANMode=0(UNTAG)，华为 X_HW_VLANEnable=0，不写无效的 VLANIDMark=0
            String vlanModeLeaf = resolveConnLeafOrSuffix(data, base, refWanBase, "vlanmode",
                    "X_CMCC_VLANMode", "X_CT-COM_VLANMode", "X_CTC_VLANMode",
                    "X_CU-COM_VLANMode", "X_CU_VLANMode", "X_CUC_VLANMode", "VLANMode");
            if (vlanModeLeaf != null) {
                putDirect(values, data, refWanBase, vlanModeLeaf, "0");
            }
            String vlanEnLeaf = resolveConnLeafOrSuffix(data, base, refWanBase, "vlanenable",
                    "X_HW_VLANEnable", "X_CU-COM_VLANEnabled", "X_CU-COM_VLANEnable",
                    "X_CU_VLANEnabled", "X_CU_VLANEnable", "X_CUC_VLANEnabled",
                    "X_ZTE-COM_VLANEnable", "VLANEnabled", "VLANEnable");
            if (vlanEnLeaf != null) {
                putDirect(values, data, refWanBase, vlanEnLeaf, "0");
            }
        }

        String svcLeaf = resolveConnLeafOrSuffix(data, base, refWanBase, "servicelist", SERVICE_LIST_LEAVES);
        if (svcLeaf != null) {
            String formattedSvc = svcLeaf.endsWith("X_HW_SERVICELIST")
                    ? serviceList.replace(',', '_') : serviceList;
            putDirect(values, data, refWanBase, svcLeaf, formattedSvc);
        } else if (text(fields, "service_list") != null && !text(fields, "service_list").isBlank()) {
            throw new BusinessException("当前机型参数树缺少业务类型(ServiceList)映射节点，已中止 WAN 下发以防误删旧连接");
        } else {
            detail.add(row("跳过参数", "业务绑定(ServiceList)", "skip", "未匹配到 ServiceList 节点"));
        }

        renderWanIpProtocol(values, data, base, refWanBase, text(fields, "ip_protocol"));

        // NATEnabled 严格遵循运营商规范：INTERNET 路由开 NAT；纯 VOIP/VOICE/TR069 与复用连接关 NAT 且软校验；
        // 新建纯二层桥接（WAN_BRIDGE）不发送 NATEnabled，避免 CMHI GS2101 等严格固件报 9003 NATEnabled: Invalid parameter value 阻断原子整包
        Set<String> svcTokens = normalizeServiceTokensForCompare(serviceList);
        boolean hasInternet = svcTokens.contains("INTERNET");
        boolean pureVoiceOrMgmt = !hasInternet && (svcTokens.contains("VOIP") || svcTokens.contains("TR069"));
        boolean wantNat = routed && !pureVoiceOrMgmt;
        if (routed && hasInternet) {
            putOptionalValue(values, data, base, refWanBase, "NATEnabled", "1", "NATEnabled");
        } else if (routed || reusable != null) {
            putOptionalSoftValue(values, data, base, refWanBase, "NATEnabled", wantNat ? "1" : "0", "NATEnabled");
        }

        String nameSuffix = bridge ? "_BRIDGE" : "_" + category.replace("WAN_", "");
        String name = "WAN_" + (vlanId == null ? "" : vlanId) + nameSuffix;
        putValue(values, data, base, refWanBase, detail, "连接名称(Name)", name, "Name");

        String mtu = text(fields, "mtu");
        if (mtu != null && !mtu.isBlank()) {
            // TR-098 规范：WANPPPConnection 仅使用 MaxMRUSize，WANIPConnection 仅使用 MaxMTUSize（严禁跨连接类型误借参考名）
            if (pppoe) {
                putValue(values, data, base, null, detail, "MaxMRUSize", mtu.trim(), "MaxMRUSize");
            } else {
                putValue(values, data, base, null, detail, "MaxMTUSize", mtu.trim(), "MaxMTUSize");
            }
        }

        String multicastVlan = text(fields, "multicast_vlan");
        if (multicastVlan != null && !multicastVlan.isBlank() && !"0".equals(multicastVlan.trim())) {
            putValue(values, data, base, refWanBase, detail, "组播 VLAN", multicastVlan.trim(),
                    "X_HW_MultiCastVLAN", "X_CMCC_MulticastVlan", "X_CT-COM_MulticastVlan",
                    "X_CTC_MulticastVlan", "X_CU-COM_MulticastVlan", "X_CU_MulticastVlan",
                    "X_CUC_MulticastVlan", "X_ZTE-COM_MulticastVlan", "MulticastVlan");
        }

        if ("WAN_PPPOE".equals(category)) {
            String pppUser = text(fields, "username");
            String pppPass = text(fields, "password");
            if (pppUser != null && !pppUser.isBlank() && !hasWanRequiredLeaf(data, base, refWanBase, wantConnType, "Username")) {
                throw new BusinessException("当前机型参数树缺少 PPPoE 账号(Username)映射节点，已中止 WAN 下发以防误删旧连接");
            }
            if (pppPass != null && !pppPass.isBlank() && !hasWanRequiredLeaf(data, base, refWanBase, wantConnType, "Password")) {
                throw new BusinessException("当前机型参数树缺少 PPPoE 密码(Password)映射节点，已中止 WAN 下发以防误删旧连接");
            }
            putValue(values, data, base, refWanBase, detail, "PPPoE 账号", pppUser, "Username");
            putValue(values, data, base, refWanBase, detail, "PPPoE 密码", pppPass, "Password");
            putOptionalValue(values, data, base, refWanBase, "连接触发", "AlwaysOn", "ConnectionTrigger");
        } else if ("WAN_STATIC".equals(category)) {
            String extIp = text(fields, "external_ip");
            String mask = text(fields, "subnet_mask");
            String gw = text(fields, "default_gateway");
            if (extIp != null && !extIp.isBlank() && !hasWanRequiredLeaf(data, base, refWanBase, wantConnType, "ExternalIPAddress")) {
                throw new BusinessException("当前机型参数树缺少静态 IP(ExternalIPAddress)映射节点，已中止 WAN 下发以防误删旧连接");
            }
            if (mask != null && !mask.isBlank() && !hasWanRequiredLeaf(data, base, refWanBase, wantConnType, "SubnetMask")) {
                throw new BusinessException("当前机型参数树缺少子网掩码(SubnetMask)映射节点，已中止 WAN 下发以防误删旧连接");
            }
            if (gw != null && !gw.isBlank() && !hasWanRequiredLeaf(data, base, refWanBase, wantConnType, "DefaultGateway")) {
                throw new BusinessException("当前机型参数树缺少默认网关(DefaultGateway)映射节点，已中止 WAN 下发以防误删旧连接");
            }
            putValue(values, data, base, refWanBase, detail, "静态 IP", extIp, "ExternalIPAddress");
            putValue(values, data, base, refWanBase, detail, "子网掩码", mask, "SubnetMask");
            putValue(values, data, base, refWanBase, detail, "默认网关", gw, "DefaultGateway");
            String dns = text(fields, "dns_servers");
            if (dns != null && !dns.isBlank()) {
                putOptionalValue(values, data, base, refWanBase, "DNS", dns, "DNSServers");
            }
        }

        List<String> bindTokens = parsePortTokens(fields == null ? null : fields.get("bind_ports"));
        if (!bindTokens.isEmpty()) {
            List<String> unmapped = renderWanPortBinding(root, data, base, refWanBase, bridge, reusable != null, bindTokens, values, detail);
            if (!unmapped.isEmpty()) {
                throw new BusinessException("当前机型参数树缺少以下目标端口的绑定映射："
                        + String.join(",", unmapped) + "，已中止 WAN 下发以防业务断开或暴露到非预期端口");
            }
        }

        putValue(values, data, base, refWanBase, detail, "连接使能(Enable)", "1", "Enable");
        if (values.isEmpty()) {
            throw new BusinessException("当前机型参数树未匹配到可下发的 WAN 参数节点，已中止下发");
        }

        // 删旧 WAN 前确认新连接核心叶子可写：机型库里这些叶子在所有同类连接上都只读时，新建后也写不进去，
        // 先删再失败会把设备原有业务 WAN 全部删掉（模拟器复现：OfficeTen1800-G8S8 WANIPConnection 全只读）
        if (!incremental && reusable == null) {
            Set<String> coreLeaves = new LinkedHashSet<>(List.of("ConnectionType", "AddressingType"));
            if (svcLeaf != null) {
                coreLeaves.add(svcLeaf.substring(svcLeaf.lastIndexOf('.') + 1));
            }
            if (writeConnVlan) {
                coreLeaves.add(connVlanLeaf.substring(connVlanLeaf.lastIndexOf('.') + 1));
            }
            List<String> readOnly = new ArrayList<>();
            for (String leaf : coreLeaves) {
                if (values.containsKey(base + leaf) && readOnlyOnAllConnections(data, cdPrefix, wantConnType, leaf)) {
                    readOnly.add(leaf);
                }
            }
            if (!readOnly.isEmpty()) {
                throw new BusinessException("当前机型 " + wantConnType + " 的 " + String.join("/", readOnly)
                        + " 在所有已有连接上均为只读，新建连接无法写入，已中止下发以保留原有 WAN");
            }
        }

        // 所有核心意图字段均验证可映射后，再正式排入 DeleteObject / AddObject / 解绑冲突端口 / SPV 计划
        Set<String> deletingWanBases = new LinkedHashSet<>();
        if (!incremental) {
            Set<Integer> cdsToClean = new LinkedHashSet<>();
            for (ExistingWan w : allExisting) {
                if (w.tr069) {
                    detail.add(row("跳过存量连接", w.base, "skip", "承载 TR069 管理通道，予以保护"));
                    continue;
                }
                if (!w.identityKnown && !w.emptyOrphan) {
                    detail.add(row("跳过存量连接", w.base, "skip", "存量连接 ServiceList/Name 未知，为防误删 TR069 管理通道予以保护"));
                    continue;
                }
                deletingWanBases.add(w.base);
                // 空壳残留不承载上网，删除它不算删掉存量上网连接
                Map<String, Object> cleanupFlags = w.emptyOrphan
                        ? Map.of("__cleanup", true)
                        : Map.of("__cleanup", true, "__legacyWan", true);
                plan.add(step((w.emptyOrphan ? "清理空壳残留连接 " : "删除存量连接 ")
                                + "WANConnectionDevice." + w.cd + "." + w.connType + "." + w.inst,
                        taskJson("DeleteObject", w.base, cleanupFlags)));
                if ((multiCdTopology || w.cd != singleTargetCd) && !keptCds.contains(w.cd)) {
                    cdsToClean.add(w.cd);
                }
            }
            for (Integer cd : cdsToClean) {
                String cdObj = cdPrefix + cd + ".";
                plan.add(step("清理空 WANConnectionDevice." + cd,
                        taskJson("DeleteObject", cdObj, Map.of("__optional", true))));
            }
        }
        String linkSummary = "配置链路层 VLAN" + (untagged ? "（透明/无VLAN）" : "（VLAN：" + vlanId.trim() + "）");
        if (!linkValues.isEmpty() && !targetCdPath.contains("__NEW_CD__")) {
            assertLinkWriteSafe(reusable == null ? singleTargetCd : reusable.cd, allExisting, plainValues(linkValues));
        }
        if (reusable != null) {
            detail.add(row("复用同特征增量连接", base, "ok", ""));
            if (!linkValues.isEmpty()) {
                emitSpv(plan, linkSummary, linkValues, detail, null);
            }
        } else if (multiCdTopology) {
            plan.add(step("新增 WANConnectionDevice 实例",
                    taskJson("AddObject", cdPrefix, Map.of("__fallback", fallbackCd, "__role", "conn_device"))));
            // 按中国电信/联通 E8-C 规范：先落定 WANConnectionDevice.{cd}.*LinkConfig VLAN，再创建 WANIPConnection/WANPPPConnection
            if (!linkValues.isEmpty()) {
                emitSpv(plan, linkSummary, linkValues, detail, String.valueOf(fallbackCd));
            }
            plan.add(step("新增 " + wantConnType + " 实例",
                    taskJson("AddObject", connObj, Map.of("__fallback", 1, "__role", "conn"))));
            detail.add(row("新建独立 WAN 通道", base, "ok", "多连接设备拓扑，动态分配 WANConnectionDevice 与连接实例"));
        } else {
            if (!linkValues.isEmpty()) {
                emitSpv(plan, linkSummary, linkValues, detail, null);
            }
            plan.add(step("新增实例 " + connObj,
                    taskJson("AddObject", connObj, Map.of("__fallback", fallbackInst, "__role", "conn"))));
            detail.add(row("新实例号", connObj, "ok",
                    "以 AddObject 返回为准，兜底为 " + fallbackInst));
        }

        // 端口绑定互斥保护：在向目标 WAN 绑定 LAN/SSID 前，自动将同一物理口/SSID 从其他保留的存量 WAN 上解绑（防止双 WAN 同绑冲突或被严格固件 9003/9007 拒绝）
        if (!bindTokens.isEmpty()) {
            emitUnbindConflictingWanPorts(allExisting, deletingWanBases, reusable, liveData, data, bindTokens, plan, detail);
        }

        String wanSummary = "下发WAN连接（" + category + "），业务类型：" + serviceList
                + (untagged ? "" : "，VLAN：" + vlanId.trim());
        emitSpv(plan, wanSummary, values, detail);
    }

    private static final Pattern PAT_WAN_CONN_PATH = Pattern.compile(
            "^InternetGatewayDevice\\.WANDevice\\.(\\d+)\\.WANConnectionDevice\\.(\\d+)\\.(WAN(?:IP|PPP)Connection)\\.(\\d+)\\.?$");

    /** 单条删除指定 WAN 连接（TR069 管理通道失败关闭；多 CD 且无兄弟连接时顺手清理空 WANConnectionDevice） */
    private void renderWanDelete(String sn, String root, DeviceData data, DeviceData liveData, WanPreflight preflight,
                                 Map<String, Object> fields,
                                 List<Map.Entry<String, String>> plan, List<Map<String, String>> detail) {
        String rawPath = text(fields, "wan_path");
        Matcher m = rawPath == null ? null : PAT_WAN_CONN_PATH.matcher(rawPath.trim());
        if (m == null || !m.matches()) {
            throw new BusinessException(400, "非法 WAN 连接路径: " + rawPath);
        }
        int wd = Integer.parseInt(m.group(1));
        int cd = Integer.parseInt(m.group(2));
        String connType = m.group(3);
        int inst = Integer.parseInt(m.group(4));
        String cdPrefix = root + "WANDevice." + wd + ".WANConnectionDevice.";
        String cdObj = cdPrefix + cd + ".";
        String instNoDot = cdObj + connType + "." + inst;
        String wanBase = instNoDot + ".";

        String crHost = extractConnectionRequestHost(sn, root, data);
        requireNonManagement(classifyWan(liveData, data, instNoDot, crHost, preflight));
        boolean existsOnDevice = liveData.instances(cdObj + connType + ".").contains(inst);
        if (!existsOnDevice) {
            if (!preflight.complete()) {
                throw new BusinessException("WAN 清单不完整，请先刷新业务信息");
            }
            detail.add(row("跳过不存在的连接", wanBase, "skip", "不以缺席写入缓存墓碑"));
            return;
        }
        plan.add(step("删除单条 WAN 连接 " + "WANConnectionDevice." + cd + "." + connType + "." + inst,
                taskJson("DeleteObject", wanBase, Map.of())));

        // 统计同一 WANConnectionDevice 下除目标连接外的其他兄弟连接数；若已无兄弟连接且设备上存在其他 WANConnectionDevice，顺手清理空 CD
        int remainingSiblings = 0;
        for (String ct : List.of("WANIPConnection", "WANPPPConnection")) {
            for (Integer i : liveData.instances(cdObj + ct + ".")) {
                if (ct.equals(connType) && i == inst) {
                    continue;
                }
                remainingSiblings++;
            }
        }
        List<Integer> liveCds = liveData.instances(cdPrefix);
        if (preflight.complete() && remainingSiblings == 0 && liveCds.size() > 1) {
            plan.add(step("清理空 WANConnectionDevice." + cd,
                    taskJson("DeleteObject", cdObj, Map.of("__optional", true))));
        }
    }

    /** 单条就地修改指定 WAN 连接（支持 VLAN / 业务模式 / 端口绑定含跨 WAN 互斥解绑与清空 / IP协议 / NAT / MTU / 组播VLAN / 账密 / 静态IP / 启停） */
    private void renderWanUpdate(String sn, String root, DeviceData data, DeviceData liveData, WanPreflight preflight,
                                 Map<String, Object> fields,
                                 List<Map.Entry<String, String>> plan, List<Map<String, String>> detail) {
        String rawPath = text(fields, "wan_path");
        Matcher m = rawPath == null ? null : PAT_WAN_CONN_PATH.matcher(rawPath.trim());
        if (m == null || !m.matches()) {
            throw new BusinessException(400, "非法 WAN 连接路径: " + rawPath);
        }
        int wd = Integer.parseInt(m.group(1));
        int cd = Integer.parseInt(m.group(2));
        String connType = m.group(3);
        int inst = Integer.parseInt(m.group(4));
        String cdPrefix = root + "WANDevice." + wd + ".WANConnectionDevice.";
        String targetCdPath = cdPrefix + cd + ".";
        String instNoDot = targetCdPath + connType + "." + inst;
        String base = instNoDot + ".";

        String crHost = extractConnectionRequestHost(sn, root, data);
        requireNonManagement(classifyWan(liveData, data, instNoDot, crHost, preflight));
        if (!liveData.instances(targetCdPath + connType + ".").contains(inst)) {
            throw new BusinessException(404, "目标 WAN 连接不存在于设备，请先刷新业务信息后重试");
        }

        List<Integer> liveCdInstances = liveData.instances(cdPrefix);
        List<Integer> schemaCdInstances = data.instances(cdPrefix);
        List<Integer> allScanCds = new ArrayList<>(new LinkedHashSet<>(liveCdInstances));
        for (Integer scd : schemaCdInstances) {
            if (!allScanCds.contains(scd)) {
                allScanCds.add(scd);
            }
        }
        List<ExistingWan> allExisting = new ArrayList<>();
        ExistingWan targetWan = null;
        for (Integer c : allScanCds) {
            String linkVlan = readLinkConfigVlan(liveData, cdPrefix + c);
            for (String ct : List.of("WANIPConnection", "WANPPPConnection")) {
                String pfx = cdPrefix + c + "." + ct + ".";
                Set<Integer> instances = new LinkedHashSet<>(data.instances(pfx));
                instances.addAll(liveData.instances(pfx));
                for (Integer i : instances) {
                    String iNoDot = pfx + i;
                    WanRole role = classifyWan(liveData, data, iNoDot, crHost, preflight);
                    boolean isTr = role == WanRole.MANAGEMENT;
                    boolean known = role != WanRole.UNKNOWN;
                    String svc = findServiceListValue(liveData, iNoDot);
                    String connV = normalizeVlanVal(findConnVlanValue(liveData, iNoDot));
                    String v = connV != null ? connV : linkVlan;
                    ExistingWan ew = new ExistingWan(wd, c, ct, i, iNoDot + ".", isTr, known, false, svc, v,
                            linkSnapshot(liveData, cdPrefix + c + "."));
                    allExisting.add(ew);
                    if (ew.base.equals(base)) {
                        targetWan = ew;
                    }
                }
            }
        }

        String curConnType = liveData.value(base + "ConnectionType");
        boolean bridge = curConnType != null && curConnType.toLowerCase(Locale.ROOT).contains("bridged");
        boolean pppoe = "WANPPPConnection".equals(connType);

        String connVlanLeaf = resolveConnVlanLeaf(data, base, base);
        CpeParam connVlanParam = connVlanLeaf == null ? null : findTemplateParam(data, base, connVlanLeaf);
        boolean hasWritableConnVlan = connVlanLeaf != null && (connVlanParam == null || connVlanParam.writable());
        LinkConfigRef linkCfg = hasWritableConnVlan ? null
                : findLinkConfigRef(data, cdPrefix, allScanCds, connVlanLeaf == null);
        logVlanTarget(sn, data, cdPrefix, linkCfg, hasWritableConnVlan ? connVlanLeaf : null);

        Map<String, TypedVal> linkValues = new LinkedHashMap<>();
        Map<String, TypedVal> values = new LinkedHashMap<>();

        // 1) VLAN ID & 802.1p 修改（仅在入参显式携带 vlan_id / vlan_priority 时修改）
        boolean hasVlanField = fields.containsKey("vlan_id");
        String vlanId = text(fields, "vlan_id");
        String prio = text(fields, "vlan_priority");
        if (hasVlanField) {
            boolean untagged = vlanId == null || vlanId.isBlank() || "0".equals(vlanId.trim());
            if (!untagged) {
                try {
                    int vn = Integer.parseInt(vlanId.trim());
                    if (vn < 1 || vn > 4094) {
                        throw new BusinessException(400, "VLAN ID 必须在 1~4094 之间（或填 0/留空表示无 VLAN）");
                    }
                } catch (NumberFormatException e) {
                    throw new BusinessException(400, "VLAN ID 格式非法: " + vlanId);
                }
            }
            if (!untagged && connVlanLeaf == null && linkCfg == null) {
                throw new BusinessException("当前机型参数树缺少可写 VLAN 节点，无法修改 VLAN ID");
            }
            if (linkCfg != null) {
                // 防止共享同一 WANConnectionDevice 时覆盖同 CD 下 TR069 连接的链路层 VLAN
                for (ExistingWan w : allExisting) {
                    if (w.cd == cd && w.tr069) {
                        boolean trUntagged = w.vlanId == null || w.vlanId.isBlank() || "0".equals(w.vlanId.trim());
                        boolean sameVlan = untagged ? trUntagged : (!trUntagged && vlanId.trim().equals(w.vlanId.trim()));
                        if (!sameVlan) {
                            throw new BusinessException(400, "该连接与 TR069 共用 WANConnectionDevice." + cd
                                    + "，禁止修改链路层 VLAN 以防管理通道中断");
                        }
                    }
                }
                String linkBase = linkCfg.objName.isEmpty() ? targetCdPath : (targetCdPath + linkCfg.objName + ".");
                if (linkCfg.enableLeaf != null) {
                    CpeParam ep = data.get(linkCfg.refLinkBase + linkCfg.enableLeaf);
                    boolean isVlanEnableLeaf = linkCfg.enableLeaf.toLowerCase(Locale.ROOT).contains("vlan");
                    String enableVal = (isVlanEnableLeaf && untagged) ? "0" : "1";
                    if (ep == null || ep.writable()) {
                        putDirect(linkValues, data, linkCfg.refLinkBase, linkBase + linkCfg.enableLeaf, enableVal);
                    }
                }
                if (!untagged) {
                    if (linkCfg.modeLeaf != null) {
                        putDirect(linkValues, data, linkCfg.refLinkBase, linkBase + linkCfg.modeLeaf, linkCfg.taggedMode);
                    }
                    putDirect(linkValues, data, linkCfg.refLinkBase, linkBase + linkCfg.vlanLeaf, vlanId.trim());
                    if (prio != null && !prio.isBlank() && linkCfg.prioLeaf != null) {
                        putDirect(linkValues, data, linkCfg.refLinkBase, linkBase + linkCfg.prioLeaf, prio.trim());
                    }
                } else if (linkCfg.modeLeaf != null) {
                    String untagMode = "TAG".equalsIgnoreCase(linkCfg.taggedMode) ? "UNTAG"
                            : ("2".equals(linkCfg.taggedMode) ? "1" : "0");
                    putDirect(linkValues, data, linkCfg.refLinkBase, linkBase + linkCfg.modeLeaf, untagMode);
                }
            } else if (connVlanLeaf != null) {
                String vlanModeLeaf = resolveConnLeafOrSuffix(data, base, base, "vlanmode",
                        "X_CMCC_VLANMode", "X_CT-COM_VLANMode", "X_CTC_VLANMode",
                        "X_CU-COM_VLANMode", "X_CU_VLANMode", "X_CUC_VLANMode", "VLANMode");
                String vlanEnLeaf = resolveConnLeafOrSuffix(data, base, base, "vlanenable",
                        "X_HW_VLANEnable", "X_CU-COM_VLANEnabled", "X_CU-COM_VLANEnable",
                        "X_CU_VLANEnabled", "X_CU_VLANEnable", "X_CUC_VLANEnabled",
                        "X_ZTE-COM_VLANEnable", "VLANEnabled", "VLANEnable");
                if (!untagged) {
                    if (vlanModeLeaf != null) {
                        putDirect(values, data, base, vlanModeLeaf, "2");
                    }
                    if (vlanEnLeaf != null) {
                        putDirect(values, data, base, vlanEnLeaf, "1");
                    }
                    putDirect(values, data, base, connVlanLeaf, vlanId.trim());
                } else {
                    if (vlanModeLeaf != null) {
                        putDirect(values, data, base, vlanModeLeaf, "0");
                    }
                    if (vlanEnLeaf != null) {
                        putDirect(values, data, base, vlanEnLeaf, "0");
                    }
                }
            }
        }
        if (prio != null && !prio.isBlank() && linkCfg == null) {
            putOptionalValue(values, data, base, base, "802.1p 优先级策略", "Specified", "X_HW_PriPolicy");
            putOptionalValue(values, data, base, base, "802.1p 优先级", prio.trim(), VLAN_PRIO_LEAVES);
        } else if (prio != null && !prio.isBlank() && linkCfg != null && !hasVlanField && linkCfg.prioLeaf != null) {
            String linkBase = linkCfg.objName.isEmpty() ? targetCdPath : (targetCdPath + linkCfg.objName + ".");
            putDirect(linkValues, data, linkCfg.refLinkBase, linkBase + linkCfg.prioLeaf, prio.trim());
        }

        // 2) 业务模式 ServiceList
        String rawSvc = text(fields, "service_list");
        if (rawSvc != null && !rawSvc.isBlank()) {
            String normalizedSvc = normalizeServiceList(rawSvc, bridge);
            if (normalizeServiceTokensForCompare(normalizedSvc).contains("TR069")) {
                throw new BusinessException(400, "不允许通过普通 WAN 修改把业务模式改成 TR069");
            }
            String svcLeaf = resolveConnLeafOrSuffix(data, base, base, "servicelist", SERVICE_LIST_LEAVES);
            if (svcLeaf == null) {
                throw new BusinessException("当前机型参数树缺少业务模式(ServiceList)节点");
            }
            putDirect(values, data, base, svcLeaf,
                    svcLeaf.endsWith("X_HW_SERVICELIST") ? normalizedSvc.replace(',', '_') : normalizedSvc);
        }

        // 3) IP 协议 / NAT / MTU / 组播 VLAN
        String ipProto = text(fields, "ip_protocol");
        if (ipProto != null && !ipProto.isBlank()) {
            renderWanIpProtocol(values, data, base, base, ipProto);
        }
        String natRaw = text(fields, "nat_enabled");
        if (natRaw != null && !natRaw.isBlank() && !bridge) {
            Boolean natBool = parseBoolLoose(natRaw.trim());
            if (natBool != null) {
                putOptionalSoftValue(values, data, base, base, "NATEnabled", natBool ? "1" : "0", "NATEnabled");
            }
        }
        String mtu = text(fields, "mtu");
        if (mtu != null && !mtu.isBlank()) {
            if (pppoe) {
                putValue(values, data, base, null, detail, "MaxMRUSize", mtu.trim(), "MaxMRUSize");
            } else {
                putValue(values, data, base, null, detail, "MaxMTUSize", mtu.trim(), "MaxMTUSize");
            }
        }
        if (fields.containsKey("multicast_vlan")) {
            String mv = text(fields, "multicast_vlan");
            String targetMv = (mv == null || mv.isBlank() || "0".equals(mv.trim())) ? "-1" : mv.trim();
            putOptionalValue(values, data, base, base, "组播 VLAN", targetMv,
                    "X_HW_MultiCastVLAN", "X_CMCC_MulticastVlan", "X_CT-COM_MulticastVlan",
                    "X_CTC_MulticastVlan", "X_CU-COM_MulticastVlan", "X_CU_MulticastVlan",
                    "X_CUC_MulticastVlan", "X_ZTE-COM_MulticastVlan", "MulticastVlan");
        }

        // 4) PPPoE 账密 / 静态 IP 参数 / 使能开关
        if (pppoe) {
            String u = text(fields, "username");
            if (u != null && !u.isBlank()) {
                putValue(values, data, base, base, detail, "PPPoE 账号", u, "Username");
            }
            String pw = fields.get("password") == null ? null : String.valueOf(fields.get("password"));
            if (pw != null && !pw.isBlank()) {
                putValue(values, data, base, base, detail, "PPPoE 密码", pw, "Password");
            }
        } else if (!bridge) {
            String extIp = text(fields, "external_ip");
            if (extIp != null && !extIp.isBlank()) {
                putValue(values, data, base, base, detail, "静态 IP", extIp, "ExternalIPAddress");
            }
            String mask = text(fields, "subnet_mask");
            if (mask != null && !mask.isBlank()) {
                putValue(values, data, base, base, detail, "子网掩码", mask, "SubnetMask");
            }
            String gw = text(fields, "default_gateway");
            if (gw != null && !gw.isBlank()) {
                putValue(values, data, base, base, detail, "默认网关", gw, "DefaultGateway");
            }
            String dns = text(fields, "dns_servers");
            if (dns != null && !dns.isBlank()) {
                putOptionalValue(values, data, base, base, "DNS", dns, "DNSServers");
            }
        }
        String enRaw = text(fields, "enable");
        if (enRaw != null && !enRaw.isBlank()) {
            Boolean enBool = parseBoolLoose(enRaw.trim());
            if (enBool != null) {
                putValue(values, data, base, base, detail, "连接使能(Enable)", enBool ? "1" : "0", "Enable");
            }
        }

        // 5) 端口绑定修改（有选端口时先从其他存量 WAN 互斥解绑；显式空列表时清空当前 WAN 全部绑定）
        List<String> bindTokens = List.of();
        if (Boolean.TRUE.equals(fields.get("__has_bind_ports"))) {
            bindTokens = parsePortTokens(fields.get("bind_ports"));
            if (!bindTokens.isEmpty()) {
                List<String> unmapped = renderWanPortBinding(root, data, base, base, bridge, true, bindTokens, values, detail);
                if (!unmapped.isEmpty()) {
                    throw new BusinessException("当前机型参数树缺少以下目标端口的绑定映射：" + String.join(",", unmapped));
                }
            } else {
                renderClearWanPortBinding(data, liveData, base, values, detail);
            }
        }

        if (linkValues.isEmpty() && values.isEmpty()) {
            throw new BusinessException(400, "未检测到需要下发的修改项");
        }
        if (!linkValues.isEmpty()) {
            assertLinkWriteSafe(cd, allExisting, plainValues(linkValues));
            emitSpv(plan, "修改 WAN 链路层 VLAN", linkValues, detail);
        }
        if (!bindTokens.isEmpty()) {
            emitUnbindConflictingWanPorts(allExisting, Set.of(), targetWan, liveData, data, bindTokens, plan, detail);
        }
        if (!values.isEmpty()) {
            String curName = liveData.value(base + "Name");
            String label = (curName != null && !curName.isBlank()) ? curName.trim() : ("WANConnectionDevice." + cd + "." + connType + "." + inst);
            emitSpv(plan, "修改单条 WAN 连接(" + label + ")", values, detail);
        }
    }

    /** 清空单条 WAN 的全部端口绑定（华为 X_HW_LANBIND 逐口清 0 / 三网 *LanInterface 或短列表写空串） */
    private static void renderClearWanPortBinding(DeviceData data, DeviceData liveData, String base,
                                                  Map<String, TypedVal> values, List<Map<String, String>> detail) {
        String hwProbe = leafStrict(data, base, base, "X_HW_LANBIND.Lan1Enable");
        if (hwProbe != null) {
            for (int i = 1; i <= 8; i++) {
                String lanLeaf = leafStrict(data, base, base, "X_HW_LANBIND.Lan" + i + "Enable");
                if (lanLeaf != null) {
                    String cur = liveData.value(lanLeaf);
                    if (cur != null && ("1".equals(cur.trim()) || "true".equalsIgnoreCase(cur.trim()))) {
                        putDirect(values, data, base, lanLeaf, "0");
                    }
                }
                String ssidLeaf = leafStrict(data, base, base, "X_HW_LANBIND.SSID" + i + "Enable");
                if (ssidLeaf != null) {
                    String cur = liveData.value(ssidLeaf);
                    if (cur != null && ("1".equals(cur.trim()) || "true".equalsIgnoreCase(cur.trim()))) {
                        putDirect(values, data, base, ssidLeaf, "0");
                    }
                }
            }
            detail.add(row("清空端口绑定", base + "X_HW_LANBIND.", "ok", "已取消该 WAN 的全部端口绑定"));
            return;
        }
        for (String leafName : WAN_FULL_PATH_BIND_LEAVES) {
            String p = leafStrict(data, base, base, leafName);
            if (p != null) {
                putDirectAllowEmpty(values, data, base, p, "", true);
                detail.add(row("清空端口绑定", p, "ok", "已清空该 WAN 的端口绑定列表"));
                return;
            }
        }
        for (String leafName : WAN_SHORT_BIND_LEAVES) {
            String p = leafStrict(data, base, base, leafName);
            if (p != null) {
                putDirectAllowEmpty(values, data, base, p, "", true);
                detail.add(row("清空端口绑定", p, "ok", "已清空该 WAN 的端口绑定列表"));
                return;
            }
        }
    }

    /** 预检已刷新后确认该实例是上次失败残留的空壳 WAN（无业务/无名称/无有效VLAN/无IP且未连上），允许清理 */
    private static boolean isEmptyOrphanWan(DeviceData data, String instNoDot, String effectiveVlan) {
        String svc = findServiceListValue(data, instNoDot);
        String name = data.value(instNoDot + ".Name");
        String extIp = data.value(instNoDot + ".ExternalIPAddress");
        String status = data.value(instNoDot + ".ConnectionStatus");
        String en = data.value(instNoDot + ".Enable");
        boolean disabled = en == null || en.isBlank() || "0".equals(en.trim()) || "false".equalsIgnoreCase(en.trim());
        boolean notConnected = status == null || !"Connected".equalsIgnoreCase(status.trim());
        boolean noIp = extIp == null || extIp.isBlank() || "0.0.0.0".equals(extIp.trim());
        return (disabled || notConnected) && noIp
                && (svc == null || svc.isBlank())
                && (name == null || name.isBlank())
                && (effectiveVlan == null || effectiveVlan.isBlank() || "0".equals(effectiveVlan.trim()));
    }

    private static String normalizeVlanVal(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        return "-1".equals(s) ? null : s;
    }

    /** 多 WANDevice 机型（如企业多上行口光猫）优先选择实际承载存量 WAN/GPON/EPON 链路或可写 VLAN 的 WANDevice 实例 */
    private static int pickTargetWanDevice(List<Integer> wanDevices, String wanDevicePrefix,
                                           DeviceData data, DeviceData liveData) {
        if (wanDevices.size() == 1) {
            return wanDevices.get(0);
        }
        int bestWd = wanDevices.get(0);
        int bestScore = Integer.MIN_VALUE;
        for (Integer wd : wanDevices) {
            int score = 0;
            String cdPrefix = wanDevicePrefix + wd + ".WANConnectionDevice.";
            List<Integer> cds = new ArrayList<>(new LinkedHashSet<>(liveData.instances(cdPrefix)));
            for (Integer scd : data.instances(cdPrefix)) {
                if (!cds.contains(scd)) {
                    cds.add(scd);
                }
            }
            if (!cds.isEmpty()) {
                score += 10;
            }
            for (Integer cd : cds) {
                String cdBase = cdPrefix + cd + ".";
                for (String ct : List.of("WANIPConnection", "WANPPPConnection")) {
                    if (!liveData.instances(cdBase + ct + ".").isEmpty()) {
                        score += 50;
                    } else if (!data.instances(cdBase + ct + ".").isEmpty()) {
                        score += 15;
                    }
                }
                for (String p : data.allPaths(cdBase)) {
                    String low = p.toLowerCase(Locale.ROOT);
                    if (low.contains("wangponlinkconfig.") || low.contains("waneponlinkconfig.")) {
                        score += 30;
                        break;
                    }
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestWd = wd;
            }
        }
        return bestWd;
    }

    /** 缺少 VLAN 映射时输出精简非敏感结构诊断，便于快速定位未适配私有节点命名 */
    private void logMissingWanVlanDiagnostics(String sn, List<Integer> wanDevices, int targetWd, String cdPrefix,
                                              List<Integer> liveCds, List<Integer> schemaCds,
                                              String refWanBase, DeviceData data) {
        try {
            Set<String> cdObjects = new LinkedHashSet<>();
            List<String> priorityLeaves = new ArrayList<>();
            List<String> otherLeaves = new ArrayList<>();
            Set<Integer> scanCds = new LinkedHashSet<>(liveCds);
            scanCds.addAll(schemaCds);
            for (Integer cd : scanCds) {
                String pfx = cdPrefix + cd + ".";
                for (String p : data.allPaths(pfx)) {
                    String rel = p.substring(pfx.length());
                    int dot = rel.indexOf('.');
                    if (dot > 0 && cdObjects.size() < 30) {
                        cdObjects.add(rel.substring(0, dot));
                    }
                }
                for (String p : data.leaves(pfx)) {
                    if (isSecretLeaf(p)) {
                        continue;
                    }
                    String rel = p.substring(pfx.length());
                    String low = rel.toLowerCase(Locale.ROOT);
                    if (low.contains("vlan") || low.contains("vid") || low.contains("tag")
                            || low.contains("link") || low.contains("802") || low.contains("mux")
                            || low.contains("service")) {
                        if (priorityLeaves.size() < 40) {
                            priorityLeaves.add("CD" + cd + "." + rel);
                        }
                    } else if (otherLeaves.size() < 25) {
                        otherLeaves.add("CD" + cd + "." + rel);
                    }
                }
            }
            Logs.warn(Logs.Module.CPE_PUSH, "WAN 缺少 VLAN 映射诊断 sn={} wanDevices={} targetWd={} liveCds={} schemaCds={} refWanBase={} cdObjects={} keyLeaves={} sampleLeaves={}",
                    sn, wanDevices, targetWd, liveCds, schemaCds, refWanBase, cdObjects, priorityLeaves, otherLeaves);
        } catch (Exception ignore) {
        }
    }

    /** 判断某直接子叶子名是否为安全的 WAN VLAN ID 叶子（严格排除组播/模式/开关/优先级/绑定/LAN口/统计等非 VLAN ID 叶子） */
    private static boolean isSafeDirectVlanIdLeaf(String relLeaf) {
        if (relLeaf == null || relLeaf.isBlank() || relLeaf.contains(".")) {
            return false;
        }
        String low = relLeaf.toLowerCase(Locale.ROOT);
        boolean isVidLeaf = low.equals("vid") || low.endsWith("_vid") || low.endsWith("-vid");
        if (!low.contains("vlan") && !isVidLeaf) {
            return false;
        }
        String withoutVlan = low.replace("vlan", "");
        if (withoutVlan.contains("lan")) {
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

    /** 解析 WAN 连接层 VLAN ID 叶子（优先静态白名单，兜底同实例/参考实例直接子叶子动态识别，覆盖联通/厂商私有名） */
    private static String resolveConnVlanLeaf(DeviceData data, String base, String refBase) {
        String matched = leafStrict(data, base, refBase, VLAN_ID_LEAVES);
        if (matched != null) {
            return matched;
        }
        for (String rb : collectRefBases(data, base, refBase)) {
            for (String p : data.leaves(rb)) {
                String rel = p.substring(rb.length());
                if (isSafeDirectVlanIdLeaf(rel)) {
                    return base + rel;
                }
            }
        }
        return null;
    }

    /** 解析 WAN 连接层候选叶子（优先静态候选，兜底同实例/参考实例直接子叶子大小写无关后缀匹配，排除组播/端口控制叶子） */
    private static String resolveConnLeafOrSuffix(DeviceData data, String base, String refBase,
                                                  String suffixLower, String... candidates) {
        String matched = leafStrict(data, base, refBase, candidates);
        if (matched != null) {
            return matched;
        }
        if (suffixLower == null || suffixLower.isBlank()) {
            return null;
        }
        boolean isVlanControlSuffix = "vlanmode".equals(suffixLower) || "vlanenable".equals(suffixLower);
        boolean isServiceListSuffix = "servicelist".equals(suffixLower);
        for (String rb : collectRefBases(data, base, refBase)) {
            for (String p : data.leaves(rb)) {
                String rel = p.substring(rb.length());
                if (rel.contains(".")) {
                    continue;
                }
                String low = rel.toLowerCase(Locale.ROOT);
                if (isVlanControlSuffix) {
                    if (low.contains("multicast") || low.contains("mcast") || low.contains("iptv")
                            || low.contains("igmp") || low.contains("ssid") || low.contains("port")
                            || low.contains("eth") || low.replace("vlan", "").contains("lan")) {
                        continue;
                    }
                }
                if (isServiceListSuffix && (low.contains("exservice") || low.contains("specialservice"))) {
                    continue;
                }
                if (low.endsWith(suffixLower)
                        || ("vlanenable".equals(suffixLower) && low.endsWith("vlanenabled"))) {
                    return base + rel;
                }
            }
        }
        return null;
    }

    private static String findServiceListValue(DeviceData data, String instNoDot) {
        String v = findLeafValue(data, instNoDot, SERVICE_LIST_LEAVES);
        if (v != null) {
            return v;
        }
        String prefix = instNoDot + ".";
        for (String p : data.leaves(prefix)) {
            String rel = p.substring(prefix.length());
            String low = rel.toLowerCase(Locale.ROOT);
            if (!rel.contains(".") && low.endsWith("servicelist")
                    && !low.contains("exservice") && !low.contains("specialservice")) {
                return data.value(p);
            }
        }
        return null;
    }

    private static String findConnVlanValue(DeviceData data, String instNoDot) {
        String v = findLeafValue(data, instNoDot, VLAN_ID_LEAVES);
        if (v != null) {
            return v;
        }
        String prefix = instNoDot + ".";
        for (String p : data.leaves(prefix)) {
            String rel = p.substring(prefix.length());
            if (isSafeDirectVlanIdLeaf(rel)) {
                return data.value(p);
            }
        }
        return null;
    }

    /** 枚举指定 WANConnectionDevice.{cd} 下所有链路层 *LinkConfig / *VlanConfig 对象名（优先静态表，追加实树动态发现） */
    private static List<String> collectLinkConfigObjectNames(DeviceData data, String cdBaseNoDot) {
        Set<String> names = new LinkedHashSet<>(List.of(LINK_CONFIG_OBJECTS));
        String prefix = cdBaseNoDot + ".";
        for (String p : data.allPaths(prefix)) {
            String rel = p.substring(prefix.length());
            int dot = rel.indexOf('.');
            if (dot <= 0) {
                continue;
            }
            String obj = rel.substring(0, dot);
            if (com.PilotACS.cpe.service.BusinessSnapshotService.isSafeWanLinkOrVlanObject(obj)) {
                names.add(obj);
            }
        }
        return preferUplinkLinkObjects(data, cdBaseNoDot, names);
    }

    /** 记录 WAN VLAN 写入位置（连接层叶子或选中的链路层对象）及判定依据，便于现场按日志定位 VLAN 不生效问题 */
    private static void logVlanTarget(String sn, DeviceData data, String cdPrefix, LinkConfigRef linkCfg, String connVlanLeaf) {
        int idx = cdPrefix.indexOf("WANConnectionDevice.");
        String access = idx < 0 ? null
                : data.value(cdPrefix.substring(0, idx) + "WANCommonInterfaceConfig.WANAccessType");
        if (linkCfg != null) {
            Logs.info(Logs.Module.CPE_PUSH, "WAN VLAN 写入链路层 sn={} 上行类型={} 对象={} VLAN叶子={} 模式叶子={} 模式值={} 启用叶子={} 优先级叶子={} 样本={}",
                    sn, access, linkCfg.objName.isEmpty() ? "(直挂CD)" : linkCfg.objName, linkCfg.vlanLeaf,
                    linkCfg.modeLeaf, linkCfg.taggedMode, linkCfg.enableLeaf, linkCfg.prioLeaf, linkCfg.refLinkBase);
        } else {
            Logs.info(Logs.Module.CPE_PUSH, "WAN VLAN 写入连接层 sn={} 上行类型={} VLAN叶子={}", sn, access,
                    connVlanLeaf == null ? "(未找到可写 VLAN 叶子)" : connVlanLeaf);
        }
    }

    /** 按 WANDevice 实际上行类型（WANAccessType）把对应链路对象排到最前：GPON 光猫写 *GPONLinkConfig，
     *  不写对 PON 上行不生效的 WANEthernetLinkConfig；对象名大小写因厂商而异（Gpon/GPON），按小写比对，其余保持原顺序 */
    private static List<String> preferUplinkLinkObjects(DeviceData data, String cdPath, Collection<String> names) {
        List<String> ordered = new ArrayList<>(names);
        int idx = cdPath.indexOf("WANConnectionDevice.");
        String access = idx < 0 ? null
                : data.value(cdPath.substring(0, idx) + "WANCommonInterfaceConfig.WANAccessType");
        if (access == null || access.isBlank()) {
            return ordered;
        }
        String a = access.trim().toLowerCase(Locale.ROOT);
        String suffix = a.contains("gpon") ? "gponlinkconfig"
                : a.contains("epon") ? "eponlinkconfig"
                : a.contains("pon") ? "ponlinkconfig"
                : a.contains("ethernet") ? "ethernetlinkconfig" : null;
        if (suffix != null) {
            ordered.sort(Comparator.comparingInt(n -> n.toLowerCase(Locale.ROOT).endsWith(suffix) ? 0 : 1));
        }
        return ordered;
    }

    /** 读取指定 WANConnectionDevice.{cd} 下链路层对象（*LinkConfig / *VlanConfig）或直挂 CD 叶子（如联通 X_CU_VLAN）的 VLAN 值 */
    private static String readLinkConfigVlan(DeviceData data, String cdBaseNoDot) {
        for (String linkObj : collectLinkConfigObjectNames(data, cdBaseNoDot)) {
            String objNoDot = cdBaseNoDot + "." + linkObj;
            String v = normalizeVlanVal(findLeafValue(data, objNoDot, LINK_VLAN_LEAVES));
            if (v != null) {
                return v;
            }
            String objPfx = objNoDot + ".";
            for (String p : data.leaves(objPfx)) {
                String rel = p.substring(objPfx.length());
                if (isSafeDirectVlanIdLeaf(rel)) {
                    String dv = normalizeVlanVal(data.value(p));
                    if (dv != null) {
                        return dv;
                    }
                }
            }
        }
        String directStatic = normalizeVlanVal(findLeafValue(data, cdBaseNoDot, LINK_VLAN_LEAVES));
        if (directStatic != null) {
            return directStatic;
        }
        String cdPfx = cdBaseNoDot + ".";
        for (String p : data.leaves(cdPfx)) {
            String rel = p.substring(cdPfx.length());
            if (isSafeDirectVlanIdLeaf(rel)) {
                String dv = normalizeVlanVal(data.value(p));
                if (dv != null) {
                    return dv;
                }
            }
        }
        return null;
    }

    /** 校验直接子叶子是否为安全的 WAN VLAN 附属叶子（如 *VLANEnabled / *VLANMode），严格排除组播/IPTV/IGMP/LAN/端口/无线等叶子 */
    private static boolean isSafeDirectVlanAuxLeaf(String relLeaf, String... allowedSuffixes) {
        if (relLeaf == null || relLeaf.isBlank() || relLeaf.contains(".")) {
            return false;
        }
        String low = relLeaf.toLowerCase(Locale.ROOT);
        if (!low.contains("vlan") || low.replace("vlan", "").contains("lan")) {
            return false;
        }
        for (String forbid : new String[]{
                "multicast", "mcast", "iptv", "igmp", "voip", "voice", "sip",
                "wifi", "wlan", "ssid", "port", "eth", "bridge", "switch"}) {
            if (low.contains(forbid)) {
                return false;
            }
        }
        for (String suffix : allowedSuffixes) {
            if (low.endsWith(suffix)) {
                return true;
            }
        }
        return false;
    }

    /** 探测设备 WANConnectionDevice 链路层 VLAN 对象与固件实际 Tag Mode：
     *  1) 优先可写 PON/Ethernet LinkConfig，其次直挂 WANConnectionDevice.{cd}. 的可写 VLAN 叶子（如联通 ITIBIA X_CU_VLAN）；
     *  2) 若无连接层 VLAN 且全树仅存只读 PON/Ethernet LinkConfig 或直挂只读 CD VLAN（如锁定 CD1），二轮优先取之作为新建 CD 模板，绝不被闲置可写 WANDSLLinkConfig 抢占；
     *  3) 仅当无任何 PON/Ethernet/直挂 CD VLAN 时，三轮才兜底可写 WANDSLLinkConfig。 */
    static LinkConfigRef findLinkConfigRef(DeviceData data, String cdPrefix,
                                                   List<Integer> cdInstances,
                                                   boolean allowReadOnlyPonSchema) {
        LinkConfigRef writablePon = scanLinkConfigRef(data, cdPrefix, cdInstances, true, false);
        if (writablePon != null) {
            return writablePon;
        }
        if (allowReadOnlyPonSchema) {
            LinkConfigRef readOnlyPon = scanLinkConfigRef(data, cdPrefix, cdInstances, false, false);
            if (readOnlyPon != null) {
                return readOnlyPon;
            }
        }
        return scanLinkConfigRef(data, cdPrefix, cdInstances, true, true);
    }

    private static LinkConfigRef scanLinkConfigRef(DeviceData data, String cdPrefix,
                                                   List<Integer> cdInstances,
                                                   boolean requireWritable, boolean dslOnly) {
        LinkConfigRef fallback = null;
        Set<String> scanned = new LinkedHashSet<>(List.of(LINK_CONFIG_OBJECTS));
        for (Integer cd : cdInstances) {
            scanned.addAll(collectLinkConfigObjectNames(data, cdPrefix + cd));
        }
        Set<String> allObjNames = new LinkedHashSet<>(preferUplinkLinkObjects(data, cdPrefix, scanned));
        if (!dslOnly) {
            // 空串代表直挂在 WANConnectionDevice.{cd}. 下的 VLAN 叶子（放在所有 *LinkConfig / *VlanConfig 子对象之后）
            allObjNames.add("");
        }
        for (String linkObj : allObjNames) {
            boolean directCd = linkObj.isEmpty();
            if (directCd && fallback != null) {
                // 已存在可用 *LinkConfig / *VlanConfig 子对象时，直挂 CD 叶子绝不抢占，保持与 readLinkConfigVlan / BusinessSnapshotService 一致
                return fallback;
            }
            boolean isDsl = !directCd && linkObj.toLowerCase(Locale.ROOT).endsWith("wandsllinkconfig");
            if (dslOnly != isDsl) {
                continue;
            }
            if (!requireWritable && isDsl) {
                continue;
            }
            for (Integer cd : cdInstances) {
                String refLinkBase = directCd ? (cdPrefix + cd + ".") : (cdPrefix + cd + "." + linkObj + ".");
                String vlanLeaf = null;
                for (String cand : LINK_VLAN_LEAVES) {
                    CpeParam vp = data.get(refLinkBase + cand);
                    if (vp != null && (!requireWritable || vp.writable())) {
                        vlanLeaf = cand;
                        break;
                    }
                }
                if (vlanLeaf == null) {
                    for (String p : data.leaves(refLinkBase)) {
                        String rel = p.substring(refLinkBase.length());
                        if (!isSafeDirectVlanIdLeaf(rel)) {
                            continue;
                        }
                        CpeParam vp = data.get(p);
                        if (vp != null && (!requireWritable || vp.writable())) {
                            vlanLeaf = rel;
                            break;
                        }
                    }
                }
                if (vlanLeaf == null) {
                    continue;
                }
                String modeLeaf = null;
                for (String cand : LINK_MODE_LEAVES) {
                    if (directCd && !cand.toLowerCase(Locale.ROOT).endsWith("vlanmode")) {
                        continue;
                    }
                    if (data.has(refLinkBase + cand)) {
                        modeLeaf = cand;
                        break;
                    }
                }
                if (modeLeaf == null) {
                    for (String p : data.leaves(refLinkBase)) {
                        String rel = p.substring(refLinkBase.length());
                        if (rel.contains(".")) {
                            continue;
                        }
                        if (directCd) {
                            if (isSafeDirectVlanAuxLeaf(rel, "vlanmode")) {
                                modeLeaf = rel;
                                break;
                            }
                        } else {
                            String low = rel.toLowerCase(Locale.ROOT);
                            if (low.contains("multicast") || low.contains("mcast") || low.contains("iptv")
                                    || low.contains("igmp")) {
                                continue;
                            }
                            if (low.equals("mode") || low.endsWith("_mode") || low.endsWith("vlanmode")) {
                                modeLeaf = rel;
                                break;
                            }
                        }
                    }
                }
                String enableLeaf = null;
                if (!directCd && data.has(refLinkBase + "Enable")) {
                    enableLeaf = "Enable";
                }
                if (enableLeaf == null) {
                    for (String cand : LINK_VLAN_ENABLE_LEAVES) {
                        if (data.has(refLinkBase + cand)) {
                            enableLeaf = cand;
                            break;
                        }
                    }
                }
                if (enableLeaf == null) {
                    for (String p : data.leaves(refLinkBase)) {
                        String rel = p.substring(refLinkBase.length());
                        if (isSafeDirectVlanAuxLeaf(rel, "vlanenable", "vlanenabled")) {
                            enableLeaf = rel;
                            break;
                        }
                    }
                }
                String prioLeaf = null;
                for (String cand : LINK_PRIO_LEAVES) {
                    if (directCd && "Priority".equals(cand)) {
                        continue;
                    }
                    if (data.has(refLinkBase + cand)) {
                        prioLeaf = cand;
                        break;
                    }
                }
                String curVlan = normalizeVlanVal(data.value(refLinkBase + vlanLeaf));
                String curMode = modeLeaf == null ? null : data.value(refLinkBase + modeLeaf);
                boolean hasValidTaggedSample = curVlan != null && curVlan.matches("[1-9]\\d*")
                        && curMode != null && !curMode.isBlank() && !"0".equals(curMode.trim());
                String taggedMode = hasValidTaggedSample ? curMode.trim() : "2";
                if (hasValidTaggedSample && enableLeaf != null) {
                    String curEnable = data.value(refLinkBase + enableLeaf);
                    if (curEnable == null || curEnable.isBlank()) {
                        // 已生效的 tagged 样本里启用叶子为空（如 Raisecom X_CT-COM_WANGPONLinkConfig.Enable 恒回读空串）：
                        // 固件不实现该叶子，写 1 必然回读不一致导致整包失败，不下发
                        enableLeaf = null;
                    }
                }
                LinkConfigRef ref = new LinkConfigRef(linkObj, refLinkBase, vlanLeaf, modeLeaf, enableLeaf, prioLeaf, taggedMode);
                if (hasValidTaggedSample) {
                    return ref;
                }
                if (fallback == null) {
                    fallback = ref;
                }
            }
        }
        return fallback;
    }

    /** 该叶子在参数树里至少出现一次且每个 WANConnectionDevice.{n}.{connType}.{m} 实例上都只读（只看 TR069 一条会误伤锁管理通道的固件） */
    static boolean readOnlyOnAllConnections(DeviceData data, String cdPrefix, String connType, String leaf) {
        Pattern p = Pattern.compile(Pattern.quote(cdPrefix) + "\\d+\\." + Pattern.quote(connType) + "\\.\\d+\\." + Pattern.quote(leaf));
        boolean seen = false;
        for (Map.Entry<String, CpeParam> e : data.all().entrySet()) {
            if (p.matcher(e.getKey()).matches()) {
                if (e.getValue().writable()) {
                    return false;
                }
                seen = true;
            }
        }
        return seen;
    }

    private static boolean isCdTableWritable(DeviceData data, String cdPrefix) {
        CpeParam cdObj = data.get(cdPrefix);
        return cdObj == null || cdObj.writable();
    }

    private static boolean isMultiCdTopology(DeviceData data, String cdPrefix,
                                             List<Integer> liveCdInstances, boolean hasWritableConnVlan) {
        if (!isCdTableWritable(data, cdPrefix)) {
            return false;
        }
        boolean isHuawei = false;
        boolean isCmcc = false;
        for (String p : data.all().keySet()) {
            if (p.contains(".X_HW_SERVICELIST") || p.contains(".X_HW_VLAN")) {
                isHuawei = true;
            }
            if (p.contains(".X_CMCC_VLANIDMark") || p.contains(".X_CMCC_ServiceList")) {
                isCmcc = true;
            }
        }
        if (isHuawei) {
            return true;
        }
        // 中国移动 CMCC（Q/CMCC）规范下连接层带可写 VLAN 时，全部业务 WAN 挂在 WANConnectionDevice.1 下，严禁因旧模板残留 CD2 触发 AddObject(WANConnectionDevice.)
        if (isCmcc && hasWritableConnVlan) {
            return false;
        }
        if (liveCdInstances.size() > 1) {
            return true;
        }
        if (!hasWritableConnVlan) {
            for (String p : data.all().keySet()) {
                if (p.contains("WANGponLinkConfig.") || p.contains("WANEponLinkConfig.")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String findReferenceWanBase(List<ExistingWan> allExisting, DeviceData data,
                                               String cdPrefix, List<Integer> schemaCds, String wantConnType) {
        for (ExistingWan w : allExisting) {
            if (w.connType.equals(wantConnType) && !w.tr069) {
                return w.base;
            }
        }
        for (ExistingWan w : allExisting) {
            if (w.connType.equals(wantConnType)) {
                return w.base;
            }
        }
        for (Integer cd : schemaCds) {
            String pfx = cdPrefix + cd + "." + wantConnType + ".";
            List<Integer> insts = data.instances(pfx);
            if (!insts.isEmpty()) {
                return pfx + insts.get(0) + ".";
            }
        }
        if (!allExisting.isEmpty()) {
            return allExisting.get(0).base;
        }
        for (Integer cd : schemaCds) {
            for (String ct : List.of("WANIPConnection", "WANPPPConnection")) {
                String pfx = cdPrefix + cd + "." + ct + ".";
                List<Integer> insts = data.instances(pfx);
                if (!insts.isEmpty()) {
                    return pfx + insts.get(0) + ".";
                }
            }
        }
        return null;
    }

    private String extractConnectionRequestHost(String sn, String root, DeviceData data) {
        String url = data.value(root + "ManagementServer.ConnectionRequestURL");
        if (url == null || url.isBlank()) {
            try {
                Map<String, Object> dev = store.findDevice(sn);
                if (dev != null && dev.get("connection_request_url") != null) {
                    url = String.valueOf(dev.get("connection_request_url"));
                }
            } catch (Exception ignore) {
            }
        }
        if (url == null || url.isBlank()) {
            return null;
        }
        try {
            return URI.create(url.trim()).getHost();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isTr069Connection(DeviceData data, String instNoDot, String crHost) {
        boolean marked = data.all().entrySet().stream().anyMatch(e -> {
            String path = e.getKey().toLowerCase(Locale.ROOT);
            return e.getKey().startsWith(instNoDot + ".")
                    && (path.endsWith("servicelist") || path.endsWith(".name"))
                    && e.getValue().value() != null
                    && e.getValue().value().toUpperCase(Locale.ROOT).contains("TR069");
        });
        if (marked) {
            return true;
        }
        if (crHost != null && !crHost.isBlank()) {
            String extIp = data.value(instNoDot + ".ExternalIPAddress");
            if (extIp != null && extIp.trim().equals(crHost.trim())) {
                return true;
            }
        }
        return false;
    }

    private static void renderWanIpProtocol(Map<String, TypedVal> values, DeviceData data,
                                            String base, String refBase, String rawProto) {
        String proto = (rawProto == null || rawProto.isBlank()) ? "IPv4" : rawProto.trim();
        boolean wantV4 = !proto.equalsIgnoreCase("IPv6");
        boolean wantV6 = proto.toUpperCase(Locale.ROOT).contains("IPV6");

        String hwV4 = leaf(data, base, refBase, "X_HW_IPv4Enable");
        String hwV6 = leaf(data, base, refBase, "X_HW_IPv6Enable");
        if (hwV4 != null || hwV6 != null) {
            if (hwV4 != null) {
                putDirect(values, data, refBase, hwV4, wantV4 ? "1" : "0");
            }
            if (hwV6 != null) {
                putDirect(values, data, refBase, hwV6, wantV6 ? "1" : "0");
            }
            return;
        }

        String ipModeLeaf = resolveConnLeafOrSuffix(data, base, refBase, "ipmode",
                "X_CMCC_IPMode", "X_CT-COM_IPMode", "X_CTC_IPMode",
                "X_CU-COM_IPMode", "X_CU_IPMode", "X_CUC_IPMode",
                "X_UNICOM_IPMode", "X_ZTE-COM_IPMode", "X_CBN_IPMode", "IPMode");
        if (ipModeLeaf != null) {
            CpeParam refParam = findTemplateParam(data, refBase, ipModeLeaf);
            String refType = refParam == null ? "int" : baseType(refParam.type());
            String refVal = refParam == null ? null : refParam.value();
            boolean carrierVendorLeaf = ipModeLeaf.contains(".X_");
            boolean numericEnum = !"string".equalsIgnoreCase(refType)
                    || (refVal != null && refVal.trim().matches("[123]"))
                    || (carrierVendorLeaf && (refVal == null || refVal.isBlank()));
            String modeVal;
            if (numericEnum) {
                modeVal = (wantV4 && wantV6) ? "3" : (wantV6 ? "2" : "1");
            } else {
                modeVal = (wantV4 && wantV6) ? "Both" : (wantV6 ? "IPv6" : "IPv4");
            }
            putDirect(values, data, refBase, ipModeLeaf, modeVal);
        }
    }

    private static List<String> parsePortTokens(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        if (raw instanceof Collection<?> col) {
            for (Object item : col) {
                if (item != null && !String.valueOf(item).isBlank()) {
                    out.add(String.valueOf(item).trim());
                }
            }
            return out;
        }
        String s = String.valueOf(raw).trim();
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1);
        }
        for (String part : s.split("[,;\\s\"']+")) {
            if (!part.isBlank()) {
                out.add(part.trim());
            }
        }
        return out;
    }

    /** 严格检查核心 WAN 标准叶子是否存在（同类型连接已有实测实例时必须实存在；仅在全新表且 0 个同类型实例但表对象存在时允许放行 TR-098 标准必选叶子） */
    private static boolean hasWanRequiredLeaf(DeviceData data, String base, String refBase,
                                              String wantConnType, String leafName) {
        if (leafStrict(data, base, refBase, leafName) != null) {
            return true;
        }
        if (!base.contains("__NEW")) {
            return false;
        }
        // 检查参数树中是否存在该连接类型的任意实测实例；若已存在同类型实例却缺该叶子，直接判为缺失
        String typeSegment = "." + wantConnType + ".";
        boolean tableExists = false;
        boolean anySameTypeInstance = false;
        for (String p : data.allPaths("")) {
            int idx = p.indexOf(typeSegment);
            if (idx < 0) {
                continue;
            }
            tableExists = true;
            String rest = p.substring(idx + typeSegment.length());
            if (!rest.isEmpty() && Character.isDigit(rest.charAt(0))) {
                anySameTypeInstance = true;
                break;
            }
        }
        return tableExists && !anySameTypeInstance;
    }

    private static List<String> renderWanPortBinding(String root, DeviceData data, String base, String refBase,
                                                     boolean bridge, boolean reusingExisting, List<String> bindTokens,
                                                     Map<String, TypedVal> values, List<Map<String, String>> detail) {
        List<String> downstreamTokens = new ArrayList<>();
        Set<String> upperTokens = new LinkedHashSet<>();
        for (String t : bindTokens) {
            String upper = t.toUpperCase(Locale.ROOT);
            if ("PON".equals(upper)) {
                detail.add(row("跳过端口绑定", "PON", "skip", "PON 为上行口，不纳入下行口绑定"));
                continue;
            }
            downstreamTokens.add(t);
            upperTokens.add(upper);
        }
        if (downstreamTokens.isEmpty()) {
            return List.of();
        }

        // 1) 华为 X_HW_LANBIND.Lan{n}Enable / SSID{n}Enable 逐口绑定（先校验全部请求端口均存在，全部通过后再写 0/1）
        String hwProbe = leafStrict(data, base, refBase, "X_HW_LANBIND.Lan1Enable");
        if (hwProbe != null) {
            Map<String, String> resolvedHw = new LinkedHashMap<>();
            List<String> missingHw = new ArrayList<>();
            for (String token : downstreamTokens) {
                String upper = token.toUpperCase(Locale.ROOT);
                String hwLeaf = null;
                if (upper.matches("LAN\\d+")) {
                    hwLeaf = leafStrict(data, base, refBase, "X_HW_LANBIND.Lan" + upper.substring(3) + "Enable");
                } else if (upper.matches("SSID\\d+")) {
                    hwLeaf = leafStrict(data, base, refBase, "X_HW_LANBIND.SSID" + upper.substring(4) + "Enable");
                }
                if (hwLeaf != null) {
                    resolvedHw.put(token, hwLeaf);
                } else {
                    missingHw.add(token);
                }
            }
            if (!missingHw.isEmpty()) {
                return missingHw;
            }
            if (reusingExisting) {
                for (int i = 1; i <= 8; i++) {
                    String lanLeaf = leafStrict(data, base, refBase, "X_HW_LANBIND.Lan" + i + "Enable");
                    if (lanLeaf != null && !upperTokens.contains("LAN" + i)) {
                        putDirect(values, data, refBase, lanLeaf, "0");
                    }
                    String ssidLeaf = leafStrict(data, base, refBase, "X_HW_LANBIND.SSID" + i + "Enable");
                    if (ssidLeaf != null && !upperTokens.contains("SSID" + i)) {
                        putDirect(values, data, refBase, ssidLeaf, "0");
                    }
                }
            }
            for (String hwLeaf : resolvedHw.values()) {
                putDirect(values, data, refBase, hwLeaf, "1");
            }
            return List.of();
        }

        // 2) 全路径列表叶子（移动/电信/联通/中兴 X_*_LanInterface）— 必须全部请求端口都能映射到真实对象路径
        String fullPathLeaf = leafStrict(data, base, refBase,
                "X_CMCC_LanInterface", "X_CT-COM_LanInterface", "X_CTC_LanInterface",
                "X_CU-COM_LanInterface", "X_CU_LanInterface", "X_CUC_LanInterface",
                "X_ZTE-COM_LanInterface", "LanInterface");
        if (fullPathLeaf != null) {
            List<String> fullPaths = new ArrayList<>();
            List<String> missingFull = new ArrayList<>();
            for (String token : downstreamTokens) {
                String mapped = mapPortFullPath(root, data, token);
                if (mapped != null) {
                    fullPaths.add(mapped);
                } else {
                    missingFull.add(token);
                }
            }
            if (!missingFull.isEmpty()) {
                return missingFull;
            }
            putDirect(values, data, refBase, fullPathLeaf, String.join(",", fullPaths));
            if (bridge) {
                putOptionalValue(values, data, base, refBase, "桥接端口关本地DHCP", "0",
                        "X_CMCC_LanInterface-DHCPEnable", "X_CT-COM_LanInterface-DHCPEnable",
                        "X_CU-COM_LanInterface-DHCPEnable", "X_CU_LanInterface-DHCPEnable",
                        "LanInterface-DHCPEnable");
            }
            return List.of();
        }

        // 3) 短标识列表叶子（X_HW_BindPhyPortInfo / X_CMCC_BindLANPort / X_CT-COM_LANInterfaceBind / X_CU-COM_LANInterfaceBind）
        String shortLeaf = leafStrict(data, base, refBase,
                "X_HW_BindPhyPortInfo", "X_CMCC_BindLANPort",
                "X_CT-COM_LANInterfaceBind", "X_CU-COM_LANInterfaceBind", "BindLANPort");
        if (shortLeaf != null) {
            List<String> missingShort = new ArrayList<>();
            for (String token : downstreamTokens) {
                if (mapPortFullPath(root, data, token) == null) {
                    missingShort.add(token);
                }
            }
            if (!missingShort.isEmpty()) {
                return missingShort;
            }
            putDirect(values, data, refBase, shortLeaf, String.join(",", downstreamTokens));
            return List.of();
        }

        detail.add(row("跳过参数", "绑定端口(" + String.join(",", downstreamTokens) + ")", "skip",
                "设备参数树未匹配到端口绑定节点或所选物理口不存在"));
        return downstreamTokens;
    }

    private static final List<String> WAN_FULL_PATH_BIND_LEAVES = List.of(
            "X_CMCC_LanInterface", "X_CT-COM_LanInterface", "X_CTC_LanInterface",
            "X_CU-COM_LanInterface", "X_CU_LanInterface", "X_CUC_LanInterface",
            "X_ZTE-COM_LanInterface", "LanInterface");

    private static final List<String> WAN_SHORT_BIND_LEAVES = List.of(
            "X_HW_BindPhyPortInfo", "X_CMCC_BindLANPort",
            "X_CT-COM_LANInterfaceBind", "X_CU-COM_LANInterfaceBind", "BindLANPort");

    private static final Pattern PAT_LAN_PORT_PATH = Pattern.compile(
            "(?:LANEthernetInterfaceConfig|Ethernet\\.Interface)\\.(\\d+)\\.?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern PAT_SSID_PORT_PATH = Pattern.compile(
            "(?:WLANConfiguration|LANWLANConfiguration|WiFi\\.SSID)\\.(\\d+)\\.?$", Pattern.CASE_INSENSITIVE);

    /**
     * 端口绑定互斥解绑：一个 LAN 口或 SSID 同时只能归属一条 WAN 连接。
     * 在向目标 WAN 下发端口绑定前，扫描所有保留的存量 WAN，把目标端口从其绑定列表中移除，
     * 既防止严格固件（华为/中兴/瑞斯康达等）因端口冲突回 9003/9007，也杜绝宽松固件（如 CMHI GS2101）出现双 WAN 同绑同一端口。
     */
    private static void emitUnbindConflictingWanPorts(List<ExistingWan> allExisting,
                                                      Set<String> deletingWanBases,
                                                      ExistingWan reusable,
                                                      DeviceData liveData,
                                                      DeviceData data,
                                                      List<String> bindTokens,
                                                      List<Map.Entry<String, String>> plan,
                                                      List<Map<String, String>> detail) {
        Set<String> targetPorts = new LinkedHashSet<>();
        for (String tok : bindTokens) {
            if (tok == null || tok.isBlank()) {
                continue;
            }
            if ("PON".equalsIgnoreCase(tok.trim())) {
                continue;
            }
            String canonical = canonicalPortTokenFromPath(tok);
            if (canonical != null) {
                targetPorts.add(canonical);
            }
        }
        if (targetPorts.isEmpty() || allExisting == null || allExisting.isEmpty()) {
            return;
        }

        for (ExistingWan w : allExisting) {
            if (w == null || w.tr069 || !w.identityKnown
                    || (reusable != null && w.base.equals(reusable.base)) || deletingWanBases.contains(w.base)) {
                continue;
            }
            Map<String, TypedVal> unbindMap = new LinkedHashMap<>();
            Set<String> removedTokens = new LinkedHashSet<>();

            // 1) 华为 X_HW_LANBIND.Lan{n}Enable / SSID{n}Enable
            for (String tok : targetPorts) {
                String relLeaf = null;
                if (tok.startsWith("LAN") && tok.substring(3).matches("\\d+")) {
                    relLeaf = "X_HW_LANBIND.Lan" + tok.substring(3) + "Enable";
                } else if (tok.startsWith("SSID") && tok.substring(4).matches("\\d+")) {
                    relLeaf = "X_HW_LANBIND.SSID" + tok.substring(4) + "Enable";
                }
                if (relLeaf == null) {
                    continue;
                }
                String fullPath = w.base + relLeaf;
                String cur = liveData.value(fullPath);
                if (cur == null || !("1".equals(cur.trim()) || "true".equalsIgnoreCase(cur.trim()))) {
                    continue;
                }
                CpeParam meta = liveData.get(fullPath) != null ? liveData.get(fullPath) : data.get(fullPath);
                if (meta != null && !meta.writable()) {
                    continue;
                }
                putDirectAllowEmpty(unbindMap, data, w.base, fullPath, "0", false);
                removedTokens.add(tok);
            }

            // 2) 全路径列表叶子（三网 / 中兴 *LanInterface）
            for (String leafName : WAN_FULL_PATH_BIND_LEAVES) {
                String fullPath = w.base + leafName;
                String cur = liveData.value(fullPath);
                if (cur == null || cur.isBlank()) {
                    continue;
                }
                CpeParam meta = liveData.get(fullPath) != null ? liveData.get(fullPath) : data.get(fullPath);
                if (meta != null && !meta.writable()) {
                    continue;
                }
                List<String> kept = new ArrayList<>();
                boolean changed = false;
                for (String raw : cur.split(",")) {
                    String item = raw.trim();
                    if (item.isEmpty()) {
                        continue;
                    }
                    String tok = canonicalPortTokenFromPath(item);
                    if (tok != null && targetPorts.contains(tok)) {
                        removedTokens.add(tok);
                        changed = true;
                    } else {
                        kept.add(item);
                    }
                }
                if (changed) {
                    putDirectAllowEmpty(unbindMap, data, w.base, fullPath, String.join(",", kept), true);
                }
            }

            // 3) 短标识列表叶子（X_HW_BindPhyPortInfo / BindLANPort / LANInterfaceBind）
            for (String leafName : WAN_SHORT_BIND_LEAVES) {
                String fullPath = w.base + leafName;
                String cur = liveData.value(fullPath);
                if (cur == null || cur.isBlank()) {
                    continue;
                }
                CpeParam meta = liveData.get(fullPath) != null ? liveData.get(fullPath) : data.get(fullPath);
                if (meta != null && !meta.writable()) {
                    continue;
                }
                List<String> kept = new ArrayList<>();
                boolean changed = false;
                for (String raw : cur.split("[,;\\s]+")) {
                    String item = raw.trim();
                    if (item.isEmpty()) {
                        continue;
                    }
                    String tok = canonicalPortTokenFromPath(item);
                    if (tok != null && targetPorts.contains(tok)) {
                        removedTokens.add(tok);
                        changed = true;
                    } else {
                        kept.add(item);
                    }
                }
                if (changed) {
                    putDirectAllowEmpty(unbindMap, data, w.base, fullPath, String.join(",", kept), true);
                }
            }

            if (!unbindMap.isEmpty()) {
                String wanName = liveData.value(w.base + "Name");
                String label = (wanName != null && !wanName.isBlank())
                        ? wanName.trim()
                        : ("WANConnectionDevice." + w.cd + "." + w.connType + "." + w.inst);
                String portList = String.join(",", removedTokens);
                emitSpv(plan, "解绑存量WAN(" + label + ")冲突端口：" + portList, unbindMap, detail);
                detail.add(row("解绑冲突端口", w.base, "ok",
                        "已从存量连接(" + label + ")移除 " + portList + "，确保端口仅绑定到目标 WAN"));
            }
        }
    }

    /** 将端口全路径或短标识归一化为标准端口令牌（LAN1..8 / SSID1..8），无法识别时返回 null */
    private static String canonicalPortTokenFromPath(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim();
        String up = s.toUpperCase(Locale.ROOT);
        if (up.matches("LAN\\d+")) {
            return up;
        }
        if (up.matches("SSID\\d+")) {
            return up;
        }
        if (up.matches("ETH\\d+")) {
            return "LAN" + up.substring(3);
        }
        Matcher ml = PAT_LAN_PORT_PATH.matcher(s);
        if (ml.find()) {
            return "LAN" + ml.group(1);
        }
        Matcher ms = PAT_SSID_PORT_PATH.matcher(s);
        if (ms.find()) {
            return "SSID" + ms.group(1);
        }
        return null;
    }

    /** 归一化端口绑定逗号列表以便回读比对（兼容尾点与逗号前后空格） */
    private static List<String> normalizeBindListForCompare(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isBlank()) {
            return out;
        }
        for (String part : raw.split(",")) {
            String t = part.trim();
            if (t.isEmpty()) {
                continue;
            }
            if (t.endsWith(".")) {
                t = t.substring(0, t.length() - 1);
            }
            out.add(t.toLowerCase(Locale.ROOT));
        }
        return out;
    }

    /** 将 LAN1..8 / SSID1..8 或以 root 开头的下行端口全路径映射为设备参数树真实存在的对象全路径（不带尾点，不存在或非下行口返回 null） */
    private static String mapPortFullPath(String root, DeviceData data, String port) {
        String p = port.trim();
        if (p.startsWith(root)) {
            String normalized = p.endsWith(".") ? p.substring(0, p.length() - 1) : p;
            String rel = normalized.substring(root.length());
            boolean isDownstreamPortPath =
                    rel.matches("LANDevice\\.\\d+\\.(?:LANEthernetInterfaceConfig|WLANConfiguration|LANWLANConfiguration)\\.\\d+")
                            || rel.matches("WiFi\\.SSID\\.\\d+");
            if (!isDownstreamPortPath && rel.matches("Ethernet\\.Interface\\.\\d+")) {
                String upstream = findLeafValue(data, normalized, "Upstream");
                isDownstreamPortPath = !("true".equalsIgnoreCase(upstream) || "1".equals(upstream));
            }
            return (isDownstreamPortPath && hasObjectOrLeaves(data, normalized)) ? normalized : null;
        }
        String upper = p.toUpperCase(Locale.ROOT);
        if (upper.matches("LAN\\d+")) {
            int no = Integer.parseInt(upper.substring(3));
            for (Integer ld : data.instances(root + "LANDevice.")) {
                String prefix = root + "LANDevice." + ld + ".LANEthernetInterfaceConfig." + no;
                if (hasObjectOrLeaves(data, prefix)) {
                    return prefix;
                }
            }
            int idx = 0;
            for (Integer i : data.instances(root + "Ethernet.Interface.")) {
                String base = root + "Ethernet.Interface." + i;
                String upstream = findLeafValue(data, base, "Upstream");
                if ("true".equalsIgnoreCase(upstream) || "1".equals(upstream)) {
                    continue;
                }
                if (++idx == no) {
                    return base;
                }
            }
        } else if (upper.matches("SSID\\d+")) {
            int no = Integer.parseInt(upper.substring(4));
            for (Integer ld : data.instances(root + "LANDevice.")) {
                for (String seg : new String[]{"WLANConfiguration", "LANWLANConfiguration"}) {
                    String prefix = root + "LANDevice." + ld + "." + seg + "." + no;
                    if (hasObjectOrLeaves(data, prefix)) {
                        return prefix;
                    }
                }
            }
            String tr181Ssid = root + "WiFi.SSID." + no;
            if (hasObjectOrLeaves(data, tr181Ssid)) {
                return tr181Ssid;
            }
        }
        return null;
    }

    private static boolean hasObjectOrLeaves(DeviceData data, String pathNoDot) {
        return data.has(pathNoDot) || data.has(pathNoDot + ".") || !data.leaves(pathNoDot + ".").isEmpty();
    }

    private record WifiTarget(String base, String refBase, int instance, boolean createNew,
                              boolean skipDone, int bandCapacity) {
    }

    /** 渲染 WiFi 类意图（同时支持 TR-098 与 TR-181，按业务模板顺序分配多 SSID 槽位、校验 SSID 槽位数与信道支持范围） */
    private void renderWifi(String root, DeviceData data, String category, Map<String, Object> fields,
                            List<Map.Entry<String, String>> plan, List<Map<String, String>> detail) {
        boolean band5 = "WIFI_58G".equals(category);
        if (BusinessPaths.isTr181(root)) {
            renderWifiTr181(root, data, band5, fields, plan, detail);
            return;
        }
        String cfgBase = root + "LANDevice.1.WLANConfiguration.";
        if (data.instances(cfgBase).isEmpty()) {
            cfgBase = root + "LANDevice.1.LANWLANConfiguration.";
        }
        List<Integer> instances = data.instances(cfgBase);
        if (instances.isEmpty()) {
            throw new BusinessException("设备参数树无 WLAN 配置实例，无法下发 WiFi");
        }
        int bandSlot = parseBandSlot(fields);
        boolean disableSsid = "false".equalsIgnoreCase(text(fields, "radio_enable"));
        boolean hasEnabledSibling = "true".equalsIgnoreCase(text(fields, "__band_has_enabled_sibling"));

        WifiTarget target = resolveTr098WifiTarget(data, cfgBase, instances, band5, bandSlot, disableSsid, fields, plan, detail);
        if (target.skipDone()) {
            return;
        }
        String base = target.base();
        String refBase = target.refBase();
        String readBase = refBase != null ? refBase : base;

        String radioLeaf = leaf(data, base, refBase,
                "X_CT-COM_APModuleEnable", "X_CMCC_APModuleEnable",
                "X_CU-COM_APModuleEnable", "X_CU_APModuleEnable", "X_CTC_APModuleEnable",
                "X_HW_RadioEnable", "X_CMCC_RadioEnable", "RadioEnabled");
        boolean fallbackToGenericRadio = radioLeaf != null && radioLeaf.endsWith(".RadioEnabled");

        Map<String, TypedVal> values = new LinkedHashMap<>();

        // 关闭指定 SSID（如 WIFI_2.4_off）：仅关闭目标槽位的 Enable=0，不覆写 SSID/密码/加密/信道，且当同频段仍有后续启用的 SSID 时绝不关闭共享射频总开关
        if (disableSsid && !target.createNew()) {
            String curSsid = data.value(base + "SSID");
            Set<String> sibSsids = parseNewlineSet(text(fields, "__band_sibling_ssids"));
            if (curSsid != null && !curSsid.isBlank() && sibSsids.contains(curSsid.trim())
                    && !hasCarrierSsidPrefix(curSsid.trim())) {
                String renamed = buildDisabledSsidName(curSsid.trim(), target.instance());
                putDirect(values, data, refBase, base + "SSID", renamed);
                detail.add(row("释放同名 SSID", base + "SSID", "ok",
                        "关闭前检测到与后续启用 SSID 重名(" + curSsid.trim() + ")，临时改名为 " + renamed + " 以避免 9003 重名冲突"));
            }
            String hw = text(fields, "radio_hardware_enable");
            if ("false".equalsIgnoreCase(hw) && !hasEnabledSibling && radioLeaf != null) {
                putDirect(values, data, refBase, radioLeaf, "0");
            }
            putValue(values, data, base, refBase, detail, "关闭无线 SSID(Enable)", "0", "Enable");
            detail.add(row("关闭指定 SSID", base + "Enable", "ok",
                    "仅关闭第 " + (bandSlot + 1) + " 路 " + (band5 ? "5.8G" : "2.4G")
                            + " SSID（SSID" + target.instance() + "）"
                            + (hasEnabledSibling ? "，保持同频段射频开启供后续 SSID 使用" : "")));
            emitSpv(plan, "关闭 WiFi SSID [" + (band5 ? "5.8G" : "2.4G") + " #" + (bandSlot + 1) + "]", values, detail);
            return;
        }

        if (target.createNew() && band5 && refBase != null) {
            String rfLeaf = leaf(data, base, refBase,
                    "X_HW_RFBand", "X_CMCC_RFBand", "X_CT-COM_RFBand", "X_CU-COM_RFBand",
                    "X_CTC_RFBand", "X_CU_RFBand", "X_ZTE-COM_RFBand", "RFBand", "OperatingFrequencyBand");
            if (rfLeaf != null) {
                String rel = rfLeaf.substring(base.length());
                String refVal = data.value(refBase + rel);
                if (refVal != null && !refVal.isBlank()) {
                    putDirect(values, data, refBase, rfLeaf, refVal);
                }
            }
        }

        putValue(values, data, base, refBase, detail, "SSID", text(fields, "ssid"), "SSID");

        String channel = text(fields, "channel");
        if (channel != null && !channel.isBlank()) {
            if ("auto".equalsIgnoreCase(channel)) {
                putOptionalValue(values, data, base, refBase, "自动信道", "1", "AutoChannelEnable");
            } else {
                String possibleRaw = data.value(readBase + "PossibleChannels");
                Set<Integer> supportedCh = parseSupportedChannels(possibleRaw, band5);
                Integer reqCh = parseIntOrNull(channel);
                if (!supportedCh.isEmpty() && reqCh != null && !supportedCh.contains(reqCh)) {
                    detail.add(row("信道能力校验", base + "Channel", "skip",
                            "设备 " + (band5 ? "5.8G" : "2.4G") + " 仅支持 " + supportedCh.size() + " 个信道("
                                    + summarizeChannels(supportedCh) + ")，不支持信道 " + reqCh + "，已自动切换为自动信道"));
                    putOptionalValue(values, data, base, refBase, "自动信道(不支持指定信道回退)", "1", "AutoChannelEnable");
                } else {
                    if (!supportedCh.isEmpty() && reqCh != null) {
                        detail.add(row("信道能力校验", base + "Channel", "ok",
                                "设备 " + (band5 ? "5.8G" : "2.4G") + " 支持信道 " + reqCh
                                        + "（共支持 " + supportedCh.size() + " 个信道）"));
                    }
                    putOptionalValue(values, data, base, refBase, "关闭自动信道", "0", "AutoChannelEnable");
                    putValue(values, data, base, refBase, detail, "信道(Channel)", channel, "Channel");
                }
            }
        }

        String hidden = text(fields, "hidden");
        boolean wantHide = "true".equalsIgnoreCase(hidden);
        if (hidden != null && !hidden.isBlank()) {
            String advLeaf = leaf(data, base, refBase, "SSIDAdvertisementEnabled");
            if (advLeaf != null) {
                putDirect(values, data, refBase, advLeaf, wantHide ? "0" : "1");
            } else if (wantHide) {
                putOptionalValue(values, data, base, refBase, "隐藏 SSID", "1",
                        "X_CMCC_HideSSID", "X_CMCC_SSIDHide", "X_CT-COM_SSIDHide", "X_CU-COM_SSIDHide",
                        "X_CU_SSIDHide", "X_CTC_SSIDHide", "HideSSID");
            } else if (!fallbackToGenericRadio) {
                // 硬件总开关已走运营商标准 X_*_APModuleEnable（不再误写与 X_CT-COM_SSIDHide 串位的 RadioEnabled），
                // 严格写入并校验隐藏开关=0，彻底杜绝 ITIBIA SDG440/SDG880-G 勾选“隐藏AP”导致搜不到 WiFi
                putOptionalValue(values, data, base, refBase, "隐藏 SSID", "0",
                        "X_CMCC_HideSSID", "X_CMCC_SSIDHide", "X_CT-COM_SSIDHide", "X_CU-COM_SSIDHide",
                        "X_CU_SSIDHide", "X_CTC_SSIDHide", "HideSSID");
            } else {
                // 仅当设备无任何厂商 APModuleEnable 而被迫回退标准 RadioEnabled 时，保留软校验避免耦合固件回读误阻断
                putOptionalSoftValue(values, data, base, refBase, "隐藏 SSID", "0",
                        "X_CMCC_HideSSID", "X_CMCC_SSIDHide", "X_CT-COM_SSIDHide", "X_CU-COM_SSIDHide",
                        "X_CU_SSIDHide", "X_CTC_SSIDHide", "HideSSID");
            }
        }

        String encryption = text(fields, "encryption");
        String wps = text(fields, "wps_disable");
        if (wps != null && !wps.isBlank()) {
            boolean disableWps = "true".equalsIgnoreCase(wps);
            boolean wpsBlockedByPolicy = !disableWps && ("Basic".equalsIgnoreCase(encryption) || wantHide);
            if (!wpsBlockedByPolicy) {
                String wpsEnableLeaf = leaf(data, base, refBase, "WPS.Enable");
                if (wpsEnableLeaf != null) {
                    putDirect(values, data, refBase, wpsEnableLeaf, disableWps ? "0" : "1");
                } else if (disableWps) {
                    putOptionalValue(values, data, base, refBase, "禁用 WPS", "1",
                            "X_CMCC_WpsDisable", "X_CT-COM_WPSDisable",
                            "X_CU-COM_WPSDisable", "X_CU_WPSDisable");
                }
            }
        }

        String tx = text(fields, "tx_power");
        if (tx != null && !tx.isBlank() && !"auto".equalsIgnoreCase(tx)) {
            putOptionalValue(values, data, base, refBase, "发射功率", tx,
                    "TransmitPower", "X_CMCC_TransmitPower",
                    "X_CT-COM_Powerlevel", "X_CU-COM_Powerlevel", "X_CU_Powerlevel");
        }

        if (encryption != null && !encryption.isBlank()) {
            renderTr098WifiSecurity(values, data, base, refBase, encryption, text(fields, "wpa_algorithm"), detail);
        }

        String key = text(fields, "wpa_key");
        if (key != null && !key.isBlank() && !"Basic".equalsIgnoreCase(encryption)) {
            if (leaf(data, base, refBase, "PreSharedKey.1.KeyPassphrase", "KeyPassphrase",
                    "PreSharedKey.1.PreSharedKey", "PreSharedKey") == null) {
                throw new BusinessException("当前机型 WiFi 实例 " + base + " 缺少密码映射节点，已中止下发");
            }
            putValue(values, data, base, refBase, detail, "WiFi 密码", key,
                    "PreSharedKey.1.KeyPassphrase", "KeyPassphrase",
                    "PreSharedKey.1.PreSharedKey", "PreSharedKey");
        }

        String bandwidth = text(fields, "bandwidth");
        if (bandwidth != null && !bandwidth.isBlank()) {
            renderTr098WifiBandwidth(values, data, base, refBase, bandwidth);
        }

        // 射频总开关与无线使能置于末尾；优先使用运营商标准 X_*_APModuleEnable，杜绝在 ITIBIA SDG440/SDG880-G 上误写串位的 RadioEnabled=1 把“隐藏AP”点开
        String hw = text(fields, "radio_hardware_enable");
        if (hw != null && !hw.isBlank()) {
            String hwVal = "true".equalsIgnoreCase(hw) ? "1" : "0";
            if (radioLeaf != null) {
                putDirect(values, data, refBase, radioLeaf, hwVal);
            } else if (text(fields, "radio_enable") == null) {
                putOptionalValue(values, data, base, refBase, "射频开关", hwVal, "Enable");
            }
        }
        String radioEnable = text(fields, "radio_enable");
        if (radioEnable != null && !radioEnable.isBlank()) {
            putValue(values, data, base, refBase, detail, "无线开关(Enable)",
                    "true".equalsIgnoreCase(radioEnable) ? "1" : "0", "Enable");
        }

        String slotLabel = target.createNew() ? ("#" + (bandSlot + 1) + "/新建") : ("SSID" + target.instance());
        emitSpv(plan, "WiFi 参数包 [" + (band5 ? "5.8G" : "2.4G") + " " + slotLabel + "]", values, detail);
    }

    private static WifiTarget resolveTr098WifiTarget(DeviceData data, String cfgBase, List<Integer> instances,
                                                     boolean want5, int bandSlot, boolean disableSsid,
                                                     Map<String, Object> fields,
                                                     List<Map.Entry<String, String>> plan,
                                                     List<Map<String, String>> detail) {
        String bandLabel = want5 ? "5.8G" : "2.4G";
        String explicit = text(fields, "wifi_instance");
        if (explicit != null) {
            try {
                int n = Integer.parseInt(explicit.trim());
                if (instances.contains(n)) {
                    detail.add(row("频段实例匹配", cfgBase + n + ".", "ok", "模板显式指定 SSID 实例 " + n));
                    return new WifiTarget(cfgBase + n + ".", null, n, false, false, instances.size());
                }
                detail.add(row("频段实例匹配", "SSID." + n, "skip", "设备参数树无此实例，改按频段与顺序识别"));
            } catch (NumberFormatException ignore) {
            }
        }
        List<Integer> matchedBand = new ArrayList<>();
        List<Integer> unknownBand = new ArrayList<>();
        for (Integer i : instances) {
            Boolean is5 = detectInstanceIs5G(data, cfgBase + i);
            if (is5 == null) {
                unknownBand.add(i);
            } else if (is5 == want5) {
                matchedBand.add(i);
            }
        }
        List<Integer> candidates;
        if (want5) {
            candidates = matchedBand;
        } else {
            candidates = !matchedBand.isEmpty() ? matchedBand : unknownBand;
        }
        if (candidates.isEmpty()) {
            if (disableSsid) {
                detail.add(row("跳过关闭", bandLabel + " WiFi", "skip",
                        "设备不支持或未检测到 " + bandLabel + " WiFi 实例，无需关闭"));
                return new WifiTarget(null, null, -1, false, true, 0);
            }
            if (want5) {
                throw new BusinessException(unknownBand.isEmpty()
                        ? "设备不支持 5.8G WiFi（仅检测到 2.4G 实例），已阻止覆盖 2.4G 配置"
                        : "设备未上报明确的 5.8G 频段判据，无法确认目标 5G 实例，已阻止覆盖现有 WiFi 配置");
            }
            throw new BusinessException("设备不支持 2.4G WiFi（仅检测到 5.8G 实例），已阻止覆盖 5.8G 配置");
        }
        if (bandSlot < candidates.size()) {
            int picked = candidates.get(bandSlot);
            String note = (!want5 && matchedBand.isEmpty())
                    ? "未显式标记 2.4G 频段，第 " + (bandSlot + 1) + " 路选用非 5G 实例 SSID" + picked
                    : "第 " + (bandSlot + 1) + " 路 " + bandLabel + " WiFi → SSID" + picked
                            + "（设备该频段共 " + candidates.size() + " 个 SSID 槽位）";
            detail.add(row("频段槽位匹配", cfgBase + picked + ".", "ok", note));
            return new WifiTarget(cfgBase + picked + ".", null, picked, false, false, candidates.size());
        }
        // 请求槽位超出当前已有实例数
        if (disableSsid) {
            detail.add(row("跳过关闭", cfgBase, "skip",
                    "设备 " + bandLabel + " 当前仅支持 " + candidates.size() + " 个 SSID 槽位，第 "
                            + (bandSlot + 1) + " 个 SSID 不存在，无需关闭"));
            return new WifiTarget(null, null, -1, false, true, candidates.size());
        }
        String refBase = cfgBase + candidates.get(0) + ".";
        CpeParam tbl = data.get(cfgBase);
        boolean canAddTable = tbl != null && tbl.writable();
        boolean canAddBand = !want5 || hasWritableRfBand(data, refBase);
        if (canAddTable && canAddBand) {
            int fallbackInst = instances.stream().mapToInt(Integer::intValue).max().orElse(0) + 1;
            plan.add(step("新增 " + bandLabel + " WiFi 实例 (第 " + (bandSlot + 1) + " 路)",
                    taskJson("AddObject", cfgBase, Map.of("__fallback", fallbackInst, "__role", "wifi"))));
            detail.add(row("新建 SSID 槽位", cfgBase, "ok",
                    "设备 " + bandLabel + " 当前仅有 " + candidates.size() + " 个 SSID 实例，通过 AddObject 创建第 "
                            + (bandSlot + 1) + " 个 SSID"));
            return new WifiTarget(cfgBase + "__NEW__.", refBase, fallbackInst, true, false, candidates.size());
        }
        throw new BusinessException("设备 " + bandLabel + " 仅支持 " + candidates.size()
                + " 个 SSID 槽位，不支持下发第 " + (bandSlot + 1) + " 个 WiFi 模板（已阻止覆盖前序 SSID）");
    }

    private static boolean hasWritableRfBand(DeviceData data, String refBase) {
        for (String leaf : new String[]{
                "X_HW_RFBand", "X_CMCC_RFBand", "X_CT-COM_RFBand", "X_CU-COM_RFBand",
                "X_CTC_RFBand", "X_CU_RFBand", "X_ZTE-COM_RFBand", "RFBand", "OperatingFrequencyBand"}) {
            CpeParam p = data.get(refBase + leaf);
            if (p != null && p.writable()) {
                return true;
            }
        }
        return false;
    }

    private static int parseBandSlot(Map<String, Object> fields) {
        String raw = text(fields, "__band_slot");
        if (raw == null) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Set<String> parseNewlineSet(String raw) {
        Set<String> set = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return set;
        }
        for (String line : raw.split("\\r?\\n")) {
            String t = line.trim();
            if (!t.isEmpty()) {
                set.add(t);
            }
        }
        return set;
    }

    private static boolean hasCarrierSsidPrefix(String ssid) {
        String up = ssid.toUpperCase(Locale.ROOT);
        return up.startsWith("CMCC-") || up.startsWith("CHINANET-") || up.startsWith("CU_") || up.startsWith("UNICOM-");
    }

    private static String buildDisabledSsidName(String curSsid, int inst) {
        String suffix = "_off" + inst;
        int maxPrefix = Math.max(1, 32 - suffix.length());
        String prefix = curSsid.length() > maxPrefix ? curSsid.substring(0, maxPrefix) : curSsid;
        return prefix + suffix;
    }

    private static Integer parseIntOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 解析设备 PossibleChannels（兼容 "1-13"、"1,2,...,13"、"36 40 44..." 与分号分组格式），并按目标频段过滤固件脏值 */
    static Set<Integer> parseSupportedChannels(String raw, boolean band5) {
        Set<Integer> channels = new java.util.TreeSet<>();
        if (raw == null || raw.isBlank()) {
            return channels;
        }
        for (String token : raw.split("[,;\\s]+")) {
            String t = token.trim();
            if (t.isEmpty()) {
                continue;
            }
            Matcher range = Pattern.compile("^(\\d+)-(\\d+)$").matcher(t);
            if (range.matches()) {
                int lo = Integer.parseInt(range.group(1));
                int hi = Integer.parseInt(range.group(2));
                if (lo <= hi && hi - lo <= 200) {
                    for (int c = lo; c <= hi; c++) {
                        if (channelMatchesBand(c, band5)) {
                            channels.add(c);
                        }
                    }
                }
                continue;
            }
            if (t.matches("\\d+")) {
                int c = Integer.parseInt(t);
                if (channelMatchesBand(c, band5)) {
                    channels.add(c);
                }
            }
        }
        return channels;
    }

    private static boolean channelMatchesBand(int ch, boolean band5) {
        return band5 ? (ch >= 34 && ch <= 196) : (ch >= 1 && ch <= 14);
    }

    private static String summarizeChannels(Set<Integer> channels) {
        List<String> parts = new ArrayList<>();
        int count = 0;
        for (Integer c : channels) {
            if (count++ >= 14) {
                parts.add("...");
                break;
            }
            parts.add(String.valueOf(c));
        }
        return String.join(",", parts);
    }

    private static Boolean detectInstanceIs5G(DeviceData data, String instNoDot) {
        String rfBand = findLeafValue(data, instNoDot,
                "X_HW_RFBand", "X_CMCC_RFBand", "X_CT-COM_RFBand", "X_CU-COM_RFBand",
                "X_CTC_RFBand", "X_CU_RFBand", "X_ZTE-COM_RFBand",
                "RFBand", "OperatingFrequencyBand");
        if (rfBand != null && !rfBand.isBlank()) {
            String v = rfBand.trim().toLowerCase(Locale.ROOT);
            if (v.contains("5g") || v.contains("5.8") || "1".equals(v) || "5".equals(v) || v.startsWith("5.")) {
                return Boolean.TRUE;
            }
            if (v.contains("2.4") || v.contains("2g") || "0".equals(v) || "2".equals(v)) {
                return Boolean.FALSE;
            }
        }
        String chStr = findLeafValue(data, instNoDot, "Channel");
        if (chStr != null && !chStr.isBlank()) {
            try {
                int ch = (int) Double.parseDouble(chStr.trim());
                if (ch > 14) {
                    return Boolean.TRUE;
                }
                if (ch >= 1) {
                    return Boolean.FALSE;
                }
            } catch (NumberFormatException ignore) {
            }
        }
        String std = findLeafValue(data, instNoDot,
                "Standard", "X_HW_Standard", "X_CMCC_Standard", "X_CT-COM_Standard",
                "X_CU-COM_Standard", "X_CU_Standard", "OperatingStandards", "SupportedStandards");
        if (std != null && !std.isBlank()) {
            String cleaned = std.toLowerCase(Locale.ROOT).replace("802.11", "");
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
                    }
                }
            }
            if (b5 && !b24) {
                return Boolean.TRUE;
            }
            if (b24 && !b5) {
                return Boolean.FALSE;
            }
        }
        String poss = findLeafValue(data, instNoDot, "PossibleChannels");
        if (poss != null && !poss.isBlank()) {
            int maxCh = -1;
            Matcher m = Pattern.compile("\\d+").matcher(poss);
            while (m.find()) {
                try {
                    int n = Integer.parseInt(m.group());
                    if (n > maxCh) {
                        maxCh = n;
                    }
                } catch (NumberFormatException ignore) {
                }
            }
            if (maxCh >= 34) {
                return Boolean.TRUE;
            }
            if (maxCh >= 1 && maxCh <= 14) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    private static void renderTr098WifiSecurity(Map<String, TypedVal> values, DeviceData data,
                                                String base, String refBase, String encryption, String wpaAlgorithm,
                                                List<Map<String, String>> detail) {
        String readBase = refBase != null ? refBase : base;
        String curBeacon = data.value(readBase + "BeaconType");
        String curUpper = curBeacon == null ? "" : curBeacon.trim().toUpperCase(Locale.ROOT);
        String beaconVal = switch (encryption) {
            case "Basic" -> "NONE".equals(curUpper) ? "None" : "Basic";
            case "WPA" -> "WPA";
            // 电信/联通部分光猫（如 ITIBIA SDG880-G）仅接受 WPA2 而拒绝 11i；若设备当前值已呈现 WPA2 风格则首包直接发 WPA2，避免整批 9003 触发逐参重载
            case "11i" -> (curUpper.contains("WPA2") && !curUpper.contains("11I")) ? "WPA2" : "11i";
            case "WPAand11i" -> curUpper.contains("/") ? "WPA/WPA2" : "WPAand11i";
            default -> encryption;
        };
        putValue(values, data, base, refBase, detail, "加密方式(BeaconType)", beaconVal, "BeaconType");
        if ("Basic".equalsIgnoreCase(encryption)) {
            putOptionalValue(values, data, base, refBase, "开放认证", "None", "BasicAuthenticationMode");
            putOptionalValue(values, data, base, refBase, "开放加密", "None", "BasicEncryptionModes");
            return;
        }
        if ("WPAand11i".equalsIgnoreCase(encryption)) {
            putOptionalValue(values, data, base, refBase, "混合认证模式", "PSKAuthentication",
                    "X_HW_WPAand11iAuthenticationMode", "IEEE11iAuthenticationMode", "WPAAuthenticationMode");
        } else if ("11i".equalsIgnoreCase(encryption)) {
            putOptionalValue(values, data, base, refBase, "WPA2 认证模式", "PSKAuthentication",
                    "IEEE11iAuthenticationMode", "WPAAuthenticationMode");
        } else {
            putOptionalValue(values, data, base, refBase, "WPA 认证模式", "PSKAuthentication",
                    "WPAAuthenticationMode", "IEEE11iAuthenticationMode");
        }
        if (wpaAlgorithm != null && !wpaAlgorithm.isBlank()) {
            String encMode = switch (wpaAlgorithm.toUpperCase(Locale.ROOT)) {
                case "AES" -> "AESEncryption";
                case "TKIP" -> "TKIPEncryption";
                default -> "TKIPandAESEncryption";
            };
            if ("WPAand11i".equalsIgnoreCase(encryption)) {
                putOptionalValue(values, data, base, refBase, "混合加密算法", encMode,
                        "X_HW_WPAand11iEncryptionModes", "IEEE11iEncryptionModes", "WPAEncryptionModes");
            } else if ("11i".equalsIgnoreCase(encryption)) {
                putOptionalValue(values, data, base, refBase, "WPA2 加密算法", encMode,
                        "IEEE11iEncryptionModes", "WPAEncryptionModes");
            } else {
                putOptionalValue(values, data, base, refBase, "WPA 加密算法", encMode,
                        "WPAEncryptionModes", "IEEE11iEncryptionModes");
            }
        }
    }

    private static void renderTr098WifiBandwidth(Map<String, TypedVal> values, DeviceData data,
                                                 String base, String refBase, String bandwidth) {
        String bwLeaf = leaf(data, base, refBase,
                "X_HW_HT20", "X_CMCC_ChannelWidth", "X_CT-COM_ChannelWidth",
                "X_CTC_ChannelWidth", "X_CU-COM_ChannelWidth", "X_CU_ChannelWidth",
                "OperatingChannelBandwidth", "ChannelWidth");
        if (bwLeaf == null) {
            return;
        }
        CpeParam p = findTemplateParam(data, refBase, bwLeaf);
        String type = p == null ? "unsignedInt" : baseType(p.type());
        String bw = bandwidth.trim().toLowerCase(Locale.ROOT);
        if (bwLeaf.endsWith("X_HW_HT20") || !"string".equalsIgnoreCase(type)) {
            String code = switch (bw) {
                case "20mhz" -> "1";
                case "40mhz" -> "2";
                case "80mhz" -> "3";
                default -> "0";
            };
            putDirect(values, data, refBase, bwLeaf, code);
        } else if (!"auto".equals(bw)) {
            putDirect(values, data, refBase, bwLeaf, bandwidth.trim());
        }
    }

    private static void renderWifiTr181(String root, DeviceData data, boolean band5, Map<String, Object> fields,
                                        List<Map.Entry<String, String>> plan, List<Map<String, String>> detail) {
        List<Integer> radios = data.instances(root + "WiFi.Radio.");
        List<Integer> ssidInstances = data.instances(root + "WiFi.SSID.");
        int bandSlot = parseBandSlot(fields);
        boolean disableSsid = "false".equalsIgnoreCase(text(fields, "radio_enable"));
        boolean hasEnabledSibling = "true".equalsIgnoreCase(text(fields, "__band_has_enabled_sibling"));
        int ssidIdx = -1;
        int radioIdx = -1;
        String explicit = text(fields, "wifi_instance");
        if (explicit != null) {
            try {
                int want = Integer.parseInt(explicit.trim());
                if (ssidInstances.contains(want)) {
                    ssidIdx = want;
                    String lower = data.value(root + "WiFi.SSID." + ssidIdx + ".LowerLayers");
                    if (lower != null) {
                        Matcher m = Pattern.compile("Radio\\.(\\d+)").matcher(lower);
                        if (m.find()) {
                            radioIdx = Integer.parseInt(m.group(1));
                        }
                    }
                }
            } catch (NumberFormatException ignore) {
            }
        }
        if (ssidIdx <= 0) {
            Integer matchedRadio = null;
            for (Integer r : radios) {
                String f = data.value(root + "WiFi.Radio." + r + ".OperatingFrequencyBand");
                if (f != null && !f.isBlank() && f.contains("5") == band5) {
                    matchedRadio = r;
                    break;
                }
            }
            if (matchedRadio != null) {
                radioIdx = matchedRadio;
            } else if (band5) {
                if (disableSsid) {
                    detail.add(row("跳过关闭", "5.8G WiFi", "skip", "TR-181 设备无 5G 射频实例，无需关闭"));
                    return;
                }
                // TR-181 5G 严格遵循 fail-closed：未识别到明确声明 5G 的 Radio 时绝不盲猜最后一个 Radio
                throw new BusinessException("当前 TR-181 设备未识别到明确的 5G 射频实例（OperatingFrequencyBand 未声明 5G），已阻止盲猜以免误覆写 2.4G SSID");
            } else {
                radioIdx = radios.isEmpty() ? -1 : radios.get(0);
            }
        }
        String radioBase = radioIdx > 0 ? (root + "WiFi.Radio." + radioIdx + ".") : null;

        // 按 TR-181 LowerLayers / SSIDReference 真实引用链定位同频段全部 SSID 槽位并按顺序选择第 bandSlot 个
        if (ssidIdx <= 0) {
            String radioSuffix = radioIdx > 0 ? ("Radio." + radioIdx + ".") : null;
            boolean anyLowerDeclared = false;
            List<Integer> bandSsids = new ArrayList<>();
            for (Integer i : ssidInstances) {
                String lower = data.value(root + "WiFi.SSID." + i + ".LowerLayers");
                if (lower != null && !lower.isBlank()) {
                    anyLowerDeclared = true;
                    if (radioSuffix != null) {
                        for (String ref : lower.split(",")) {
                            String norm = ref.trim();
                            if (!norm.endsWith(".")) {
                                norm += ".";
                            }
                            if (norm.endsWith(radioSuffix)) {
                                bandSsids.add(i);
                                break;
                            }
                        }
                    }
                }
            }
            if (bandSsids.isEmpty()) {
                if (ssidInstances.isEmpty()) {
                    throw new BusinessException("当前 TR-181 设备缺少 WiFi.SSID 实例");
                }
                if (anyLowerDeclared) {
                    if (disableSsid) {
                        detail.add(row("跳过关闭", (band5 ? "5.8G" : "2.4G") + " WiFi", "skip",
                                "TR-181 设备未找到绑定到 Radio." + radioIdx + " 的 SSID 实例，无需关闭"));
                        return;
                    }
                    throw new BusinessException("当前 TR-181 设备未找到绑定到 " + (band5 ? "5G" : "2.4G")
                            + " 射频 Radio." + radioIdx + " 的 SSID 实例，已阻止盲猜其他 SSID");
                }
                if (band5) {
                    for (Integer i : ssidInstances) {
                        String curSsid = data.value(root + "WiFi.SSID." + i + ".SSID");
                        if (curSsid != null && curSsid.toLowerCase(Locale.ROOT).contains("5g")) {
                            bandSsids.add(i);
                        }
                    }
                    if (bandSsids.isEmpty()) {
                        if (disableSsid) {
                            detail.add(row("跳过关闭", "5.8G WiFi", "skip", "TR-181 设备未识别到 5G SSID 实例，无需关闭"));
                            return;
                        }
                        throw new BusinessException("当前 TR-181 设备缺少 5G SSID 的 LowerLayers/名称证据，已阻止按序号盲猜（可显式指定 wifi_instance）");
                    }
                } else {
                    bandSsids.addAll(ssidInstances);
                }
            }
            if (bandSlot < bandSsids.size()) {
                ssidIdx = bandSsids.get(bandSlot);
                detail.add(row("频段槽位匹配", root + "WiFi.SSID." + ssidIdx + ".", "ok",
                        "第 " + (bandSlot + 1) + " 路 " + (band5 ? "5.8G" : "2.4G") + " WiFi → SSID." + ssidIdx
                                + "（该频段共 " + bandSsids.size() + " 个 SSID 槽位）"));
            } else if (disableSsid) {
                detail.add(row("跳过关闭", root + "WiFi.SSID.", "skip",
                        "TR-181 设备 " + (band5 ? "5.8G" : "2.4G") + " 仅支持 " + bandSsids.size()
                                + " 个 SSID 槽位，第 " + (bandSlot + 1) + " 个 SSID 不存在，无需关闭"));
                return;
            } else {
                throw new BusinessException("TR-181 设备 " + (band5 ? "5.8G" : "2.4G") + " 仅支持 "
                        + bandSsids.size() + " 个 SSID 槽位，不支持下发第 " + (bandSlot + 1) + " 个 WiFi 模板");
            }
        }
        String ssidBase = root + "WiFi.SSID." + ssidIdx + ".";

        int apIdx = -1;
        String ssidSuffix = "SSID." + ssidIdx + ".";
        for (Integer i : data.instances(root + "WiFi.AccessPoint.")) {
            String ref = data.value(root + "WiFi.AccessPoint." + i + ".SSIDReference");
            if (ref != null && !ref.isBlank()) {
                String norm = ref.trim();
                if (!norm.endsWith(".")) {
                    norm += ".";
                }
                if (norm.endsWith(ssidSuffix)) {
                    apIdx = i;
                    break;
                }
            }
        }
        if (apIdx <= 0) {
            apIdx = ssidIdx;
        }
        String apBase = root + "WiFi.AccessPoint." + apIdx + ".";

        Map<String, TypedVal> values = new LinkedHashMap<>();
        if (disableSsid) {
            String hw = text(fields, "radio_hardware_enable");
            if ("false".equalsIgnoreCase(hw) && !hasEnabledSibling && radioBase != null) {
                putOptionalValue(values, data, radioBase, null, "射频开关", "0", "Enable");
            }
            putOptionalValue(values, data, ssidBase, null, "关闭 SSID", "0", "Enable");
            emitSpv(plan, "关闭 WiFi SSID [TR-181 " + (band5 ? "5.8G" : "2.4G") + " #" + (bandSlot + 1) + "]", values, detail);
            return;
        }
        String hw = text(fields, "radio_hardware_enable");
        if (hw != null && radioBase != null) {
            putOptionalValue(values, data, radioBase, null, "射频开关",
                    "true".equalsIgnoreCase(hw) ? "1" : "0", "Enable");
        }
        String en = text(fields, "radio_enable");
        if (en != null) {
            putOptionalValue(values, data, ssidBase, null, "SSID 开关",
                    "true".equalsIgnoreCase(en) ? "1" : "0", "Enable");
        }
        putValue(values, data, ssidBase, null, detail, "SSID", text(fields, "ssid"), "SSID");
        String channel = text(fields, "channel");
        if (channel != null && !channel.isBlank() && radioBase != null) {
            if ("auto".equalsIgnoreCase(channel)) {
                putOptionalValue(values, data, radioBase, null, "自动信道", "1", "AutoChannelEnable");
            } else {
                Set<Integer> supportedCh = parseSupportedChannels(data.value(radioBase + "PossibleChannels"), band5);
                Integer reqCh = parseIntOrNull(channel);
                if (!supportedCh.isEmpty() && reqCh != null && !supportedCh.contains(reqCh)) {
                    detail.add(row("信道能力校验", radioBase + "Channel", "skip",
                            "设备 " + (band5 ? "5.8G" : "2.4G") + " 仅支持 " + supportedCh.size() + " 个信道("
                                    + summarizeChannels(supportedCh) + ")，不支持信道 " + reqCh + "，已自动切换为自动信道"));
                    putOptionalValue(values, data, radioBase, null, "自动信道(不支持指定信道回退)", "1", "AutoChannelEnable");
                } else {
                    putOptionalValue(values, data, radioBase, null, "自动信道", "0", "AutoChannelEnable");
                    putOptionalValue(values, data, radioBase, null, "信道", channel, "Channel");
                }
            }
        }
        String hidden = text(fields, "hidden");
        if (hidden != null) {
            putOptionalValue(values, data, apBase, null, "广播 SSID",
                    "true".equalsIgnoreCase(hidden) ? "0" : "1", "SSIDAdvertisementEnabled");
        }
        String enc = text(fields, "encryption");
        if (enc != null) {
            String mode = switch (enc) {
                case "Basic" -> "None";
                case "WPA" -> "WPA-Personal";
                case "WPAand11i" -> "WPA-WPA2-Personal";
                default -> "WPA2-Personal";
            };
            putOptionalValue(values, data, apBase, null, "加密模式", mode, "Security.ModeEnabled");
        }
        String key = text(fields, "wpa_key");
        if (key != null && !key.isBlank() && !"Basic".equalsIgnoreCase(enc)) {
            putValue(values, data, apBase, null, detail, "WiFi 密码", key,
                    "Security.KeyPassphrase", "Security.PreSharedKey");
        }
        emitSpv(plan, "WiFi 参数包 [TR-181 " + (band5 ? "5.8G" : "2.4G") + " SSID" + ssidIdx + "]", values, detail);
    }

    /** 渲染 SIP 类意图（兼容 TR-104 VoiceProfile.1.SIP.* 与 Line.{i}.SIP.* 层级） */
    private void renderSip(String root, DeviceData data, Map<String, Object> fields,
                           List<Map.Entry<String, String>> plan, List<Map<String, String>> detail) {
        String protocol = text(fields, "protocol");
        if (protocol != null && "H248".equalsIgnoreCase(protocol)) {
            throw new BusinessException("H.248 协议下发未适配，请使用 SIP 模板");
        }
        List<Integer> services = data.instances(root + "Services.VoiceService.");
        if (services.isEmpty()) {
            throw new BusinessException("设备参数树无 VoiceService 实例（不支持语音业务）");
        }
        String svcBase = root + "Services.VoiceService." + services.get(0) + ".";
        List<Integer> profiles = data.instances(svcBase + "VoiceProfile.");
        if (profiles.isEmpty()) {
            throw new BusinessException("设备参数树无 VoiceProfile 实例");
        }
        String base = svcBase + "VoiceProfile." + profiles.get(0) + ".";

        Map<String, TypedVal> values = new LinkedHashMap<>();
        String serverTypeLeaf = leafStrict(data, base, null,
                "X_CMCC_ServerType", "X_CT-COM_ServerType", "X_CU-COM_ServerType",
                "X_CU_ServerType", "X_HW_ServerType");
        if (serverTypeLeaf == null) {
            serverTypeLeaf = leafStrict(data, svcBase, null,
                    "X_HW_ServerType", "X_CMCC_ServerType", "X_CT-COM_ServerType",
                    "X_CU-COM_ServerType", "X_CU_ServerType");
        }
        if (serverTypeLeaf != null) {
            CpeParam stParam = data.get(serverTypeLeaf);
            boolean writable = stParam == null || stParam.writable();
            String curSt = stParam == null || stParam.value() == null ? "" : stParam.value().trim();
            boolean alreadySip = "SIP".equalsIgnoreCase(curSt) || "IMS".equalsIgnoreCase(curSt)
                    || "0".equals(curSt) || "1".equals(curSt);
            if (writable && !alreadySip) {
                String stType = stParam == null ? "string" : baseType(stParam.type());
                // 移动/电信部分光猫 X_*_ServerType 为只读或整型枚举(0/1=IMS/SIP)，仅在可写且非 SIP/IMS 态时以软校验尝试切换，避免 9003 阻断 SIP 与后续重启
                String stVal = ("int".equalsIgnoreCase(stType) || "unsignedInt".equalsIgnoreCase(stType)) ? "0" : "SIP";
                putDirectSoft(values, data, null, serverTypeLeaf, stVal);
            }
        }

        String registrar = text(fields, "registrar");
        if (registrar != null && !registrar.isBlank()) {
            putValue(values, data, base, null, detail, "注册服务器", registrar,
                    "SIP.RegistrarServer", "RegistrarServer");
        }
        putNumber(values, data, base, detail, "注册服务器端口", fields, "registrar_port",
                "SIP.RegistrarServerPort", "RegistrarServerPort");

        String proxy = text(fields, "proxy");
        // 模板未单配代理时按注册服务器补写 ProxyServer，只作软校验：部分固件（如 Raisecom MSG2100E）接受写入但恒回读空串，
        // 注册实际走 RegistrarServer/OutboundProxy，不能因这个派生值回读不一致判整包失败
        boolean proxyDerived = proxy == null || proxy.isBlank();
        if (proxyDerived) {
            proxy = registrar;
        }
        if (proxy != null && !proxy.isBlank()) {
            if (proxyDerived) {
                putOptionalSoftValue(values, data, base, null, "代理服务器", proxy,
                        "SIP.ProxyServer", "ProxyServer");
            } else {
                putValue(values, data, base, null, detail, "代理服务器", proxy,
                        "SIP.ProxyServer", "ProxyServer");
            }
        }
        putNumber(values, data, base, detail, "代理服务器端口", fields, "proxy_port",
                "SIP.ProxyServerPort", "ProxyServerPort");

        String outbound = text(fields, "outbound_proxy");
        if (outbound != null && !outbound.isBlank()) {
            putValue(values, data, base, null, detail, "Outbound 服务器", outbound,
                    "SIP.OutboundProxy", "OutboundProxy");
        }
        putNumber(values, data, base, detail, "Outbound 端口", fields, "outbound_proxy_port",
                "SIP.OutboundProxyPort", "OutboundProxyPort");

        String backup = text(fields, "backup_registrar");
        if (backup != null && !backup.isBlank()) {
            putValue(values, data, base, null, detail, "备用注册服务器", backup,
                    "SIP.X_CMCC_Standby-RegistrarServer", "SIP.X_HW_SecondaryRegistrarServer",
                    "SIP.X_CT-COM_Standby-RegistrarServer", "SIP.X_CU-COM_Standby-RegistrarServer",
                    "SIP.X_CU_SecondRegistrarServer", "SIP.X_CU_Standby-RegistrarServer",
                    "SIP.StandbyRegistrarServer", "X_CMCC_RegistrarServer2",
                    "X_CT-COM_RegistrarServer2", "X_CU-COM_RegistrarServer2");
        }
        putNumber(values, data, base, detail, "备用注册端口", fields, "backup_registrar_port",
                "SIP.X_CMCC_Standby-RegistrarServerPort", "SIP.X_HW_SecondaryRegistrarServerPort",
                "SIP.X_CT-COM_Standby-RegistrarServerPort", "SIP.X_CU-COM_Standby-RegistrarServerPort",
                "SIP.X_CU_SecondRegistrarServerPort", "SIP.X_CU_Standby-RegistrarServerPort",
                "X_CMCC_RegistrarServerPort2");

        putNumber(values, data, base, detail, "最小拨号长度", fields, "min_digits",
                "X_CMCC_MinDigits", "SIP.X_CMCC_MinDigits", "NumberingPlan.MinimumNumberOfDigits");

        String uaDomain = text(fields, "user_agent_domain");
        if (uaDomain != null && !uaDomain.isBlank()) {
            putValue(values, data, base, null, detail, "UserAgent 域", uaDomain,
                    "SIP.UserAgentDomain", "UserAgentDomain", "X_CMCC_UserAgentDomain");
        }

        String dmEnable = text(fields, "digitmap_enable");
        String dmRule = text(fields, "digitmap_rule");
        if ("enable".equalsIgnoreCase(dmEnable) || "disable".equalsIgnoreCase(dmEnable)) {
            putOptionalValue(values, data, base, null, "数图开关",
                    "enable".equalsIgnoreCase(dmEnable) ? "1" : "0", "DigitMapEnable");
        }
        if ("enable".equalsIgnoreCase(dmEnable) && dmRule != null && !dmRule.isBlank()) {
            putValue(values, data, base, null, detail, "数图规则(DigitMap)", dmRule,
                    "DigitMap", "SIP.X_HW_DigitMap", "SIP.DigitMap");
        }
        if ("true".equalsIgnoreCase(text(fields, "disable_special_dial"))) {
            putOptionalValue(values, data, base, null, "禁用特殊拨号", "1",
                    "X_CMCC_DisableSpecialDial", "SIP.X_CMCC_DisableSpecialDial");
        }

        boolean preferExisting = "true".equalsIgnoreCase(text(fields, "prefer_existing_account"));
        String userLines = text(fields, "sip_user_info");
        if (userLines != null && !userLines.isBlank()) {
            // 与 DeviceSipService 统一：按 VoiceService -> VoiceProfile -> Line 确定性枚举全设备所有语音线路槽位
            record SipSlot(String profileBase, String lineBase) {}
            List<SipSlot> allSlots = new ArrayList<>();
            for (Integer svc : services) {
                String sb = root + "Services.VoiceService." + svc + ".";
                for (Integer prof : data.instances(sb + "VoiceProfile.")) {
                    String pb = sb + "VoiceProfile." + prof + ".";
                    for (Integer ln : data.instances(pb + "Line.")) {
                        String lb = pb + "Line." + ln + ".";
                        if (!data.leaves(lb).isEmpty()) {
                            allSlots.add(new SipSlot(pb, lb));
                        }
                    }
                }
            }
            List<String[]> parsedAccounts = new ArrayList<>();
            for (String line : userLines.split("\\r?\\n")) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 2 && !parts[0].isBlank()) {
                    parsedAccounts.add(parts);
                }
            }
            if (parsedAccounts.size() > allSlots.size()) {
                throw new BusinessException("设备仅暴露 " + allSlots.size() + " 路语音线路，不足以写入模板配置的 "
                        + parsedAccounts.size() + " 个 SIP 账号");
            }
            Set<String> configuredProfiles = new LinkedHashSet<>();
            configuredProfiles.add(base);
            int written = 0;
            for (String[] parts : parsedAccounts) {
                SipSlot slot = allSlots.get(written++);
                String profileBase = slot.profileBase();
                String lineBase = slot.lineBase();
                // 多 VoiceProfile 场景下，给新增触达的 Profile 同步补写注册/代理服务器参数
                if (configuredProfiles.add(profileBase)) {
                    if (registrar != null && !registrar.isBlank()) {
                        putOptionalValue(values, data, profileBase, null, "注册服务器", registrar,
                                "SIP.RegistrarServer", "RegistrarServer");
                    }
                    putNumber(values, data, profileBase, detail, "注册服务器端口", fields, "registrar_port",
                            "SIP.RegistrarServerPort", "RegistrarServerPort");
                    if (proxy != null && !proxy.isBlank()) {
                        if (proxyDerived) {
                            putOptionalSoftValue(values, data, profileBase, null, "代理服务器", proxy,
                                    "SIP.ProxyServer", "ProxyServer");
                        } else {
                            putOptionalValue(values, data, profileBase, null, "代理服务器", proxy,
                                    "SIP.ProxyServer", "ProxyServer");
                        }
                    }
                    putNumber(values, data, profileBase, detail, "代理服务器端口", fields, "proxy_port",
                            "SIP.ProxyServerPort", "ProxyServerPort");
                }
                if (preferExisting) {
                    String existUser = findLeafValue(data, lineBase.substring(0, lineBase.length() - 1),
                            "SIP.AuthUserName", "AuthUserName", "DirectoryNumber");
                    if (existUser != null && !existUser.isBlank()) {
                        detail.add(row("保留存量 SIP 账号", lineBase, "skip", "已存在账号 " + existUser));
                        continue;
                    }
                }
                String bareUser = extractSipUser(parts[0]);
                if (bareUser.isEmpty()) {
                    bareUser = parts[0].trim();
                }
                String enableLeaf = leaf(data, lineBase, null, "Enable");
                if (enableLeaf != null) {
                    CpeParam ep = data.get(enableLeaf);
                    String enableVal = (ep != null && "boolean".equalsIgnoreCase(baseType(ep.type())))
                            ? "1" : "Enabled";
                    putDirect(values, data, null, enableLeaf, enableVal);
                }
                String uriLeaf = leaf(data, lineBase, null, "SIP.URI", "URI", "SIP_URI");
                if (uriLeaf != null) {
                    String existingUri = data.value(uriLeaf);
                    String existingReg = findLeafValue(data, profileBase.substring(0, profileBase.length() - 1),
                            "SIP.RegistrarServer", "RegistrarServer");
                    String domain = (uaDomain != null && !uaDomain.isBlank()) ? uaDomain
                            : ((registrar != null && !registrar.isBlank()) ? registrar : existingReg);
                    String uriVal;
                    String p0Low = parts[0].toLowerCase(Locale.ROOT);
                    if (parts[0].contains("@") || p0Low.startsWith("sip:") || p0Low.startsWith("<sip:")) {
                        uriVal = parts[0];
                    } else if (existingUri != null && existingUri.trim().toLowerCase(Locale.ROOT).startsWith("<sip:")) {
                        uriVal = (domain != null && !domain.isBlank()) ? "<sip:" + bareUser + "@" + domain + ">" : "<sip:" + bareUser + ">";
                    } else if (existingUri != null && existingUri.trim().toLowerCase(Locale.ROOT).startsWith("sip:")) {
                        uriVal = (domain != null && !domain.isBlank()) ? "sip:" + bareUser + "@" + domain : "sip:" + bareUser;
                    } else if (existingUri != null && existingUri.contains("@")) {
                        uriVal = (domain != null && !domain.isBlank()) ? bareUser + "@" + domain : bareUser;
                    } else {
                        // 国内主流光猫（创维/移动/电信/联通/华为/中兴）TR-104 SIP.URI 默认接受纯号码（如 8888），
                        // 直接写 sip:user@ip 会触发 9003 Invalid parameter value；若遇严格 RFC3261 固件由 alternates 自动尝试 sip:user@domain
                        uriVal = bareUser;
                    }
                    putDirect(values, data, null, uriLeaf, uriVal);
                }
                if (leaf(data, lineBase, null, "SIP.AuthUserName", "AuthUserName") == null) {
                    throw new BusinessException("当前机型语音线路 " + lineBase + " 缺少 SIP 鉴权账号节点");
                }
                if (leaf(data, lineBase, null, "SIP.AuthPassword", "AuthPassword") == null) {
                    throw new BusinessException("当前机型语音线路 " + lineBase + " 缺少 SIP 鉴权密码节点");
                }
                putValue(values, data, lineBase, null, detail, "SIP 鉴权账号(" + bareUser + ")", bareUser,
                        "SIP.AuthUserName", "AuthUserName");
                putValue(values, data, lineBase, null, detail, "SIP 鉴权密码(" + bareUser + ")", parts[1],
                        "SIP.AuthPassword", "AuthPassword");
                // DirectoryNumber 排在 SIP.URI / AuthUserName / AuthPassword 之后：部分光猫（如瑞斯康达 MSG2200C）仅用 URI+鉴权账号注册并可能对短号/前导0的 DirectoryNumber 返 9003
                putOptionalValue(values, data, lineBase, null, "电话号码", bareUser, "DirectoryNumber");
            }
        }
        emitSpv(plan, "SIP 参数包", values, detail);
    }

    /** 渲染 LAN 局域网意图（LAN 口 IP / 子网掩码 / DHCP 开关 / DNS / 租约时长；向后兼容旧版物理网口控制模板） */
    private void renderLan(String sn, String root, DeviceData data, DeviceData liveData, Map<String, Object> fields,
                           List<Map.Entry<String, String>> plan, List<Map<String, String>> detail) {
        if (isLegacyLanPortsOnly(fields)) {
            renderLanPorts(root, data, fields, plan, detail);
            return;
        }
        if (BusinessPaths.isTr181(root)) {
            renderLanHostConfigTr181(sn, root, data, liveData, fields, plan, detail);
            return;
        }
        renderLanHostConfigTr098(root, data, fields, plan, detail);
    }

    private void renderLanHostConfigTr098(String root, DeviceData data, Map<String, Object> fields,
                                          List<Map.Entry<String, String>> plan, List<Map<String, String>> detail) {
        String lanIp = text(fields, "lan_ip");
        String subnetMask = text(fields, "lan_subnet_mask");
        String dhcpEnable = text(fields, "dhcp_enable");
        String dhcpDns = normalizeDnsList(text(fields, "dhcp_dns"));
        String dhcpLease = text(fields, "dhcp_lease_time");
        if (lanIp == null && subnetMask == null && dhcpEnable == null && dhcpDns == null && dhcpLease == null) {
            throw new BusinessException("LAN 局域网模板未配置任何有效字段（LAN IP / DHCP 开关 / DNS / 租约时长）");
        }
        List<Integer> lanDevs = data.instances(root + "LANDevice.");
        int ld = lanDevs.isEmpty() ? 1 : lanDevs.get(0);
        String base = root + "LANDevice." + ld + ".LANHostConfigManagement.";
        String ipIfBase = base + "IPInterface.1.";
        Map<String, TypedVal> values = new LinkedHashMap<>();

        if (lanIp != null) {
            if (!isIpv4Literal(lanIp)) {
                throw new BusinessException("LAN 口IP地址格式非法: " + lanIp);
            }
            String ipLeaf = leaf(data, ipIfBase, null, "IPInterfaceIPAddress");
            if (ipLeaf != null) {
                putDirect(values, data, null, ipLeaf, lanIp);
            } else {
                // 部分华为/电信固件 GPN 隐藏 IPInterface.1. 子树但标准 TR-098 路径可直接读写
                putDirect(values, data, null, ipIfBase + "IPInterfaceIPAddress", lanIp);
            }
            putOptionalValue(values, data, base, null, "LAN 网关(IPRouters)", lanIp, "IPRouters");

            // 若修改了 LAN /24 网段且设备存在 DHCP 地址池起止 IP，则同步把地址池迁移到新网段，避免设备因地址池跨网段返回 9003
            String curMin = data.value(base + "MinAddress");
            String curMax = data.value(base + "MaxAddress");
            String curLan = data.value(ipIfBase + "IPInterfaceIPAddress");
            String newPrefix = ipv4Prefix24(lanIp);
            String refPrefix = ipv4Prefix24(curMin != null && isIpv4Literal(curMin) ? curMin : curLan);
            if (newPrefix != null && refPrefix != null && !newPrefix.equals(refPrefix)) {
                String[] range = deriveDhcpPoolRange24(lanIp);
                if (range != null) {
                    if (data.has(base + "MinAddress")) {
                        putDirect(values, data, null, base + "MinAddress", range[0]);
                    }
                    if (data.has(base + "MaxAddress")) {
                        putDirect(values, data, null, base + "MaxAddress", range[1]);
                    }
                    detail.add(row("DHCP 地址池联动", base, "ok",
                            "LAN 网段已变更为 " + newPrefix + "0/24，同步调整地址池为 " + range[0] + " ~ " + range[1]));
                }
            }
        }
        if (subnetMask != null) {
            if (!isIpv4Literal(subnetMask)) {
                throw new BusinessException("LAN 子网掩码格式非法: " + subnetMask);
            }
            String maskLeaf = leaf(data, ipIfBase, null, "IPInterfaceSubnetMask");
            if (maskLeaf != null) {
                putDirect(values, data, null, maskLeaf, subnetMask);
            } else {
                putDirect(values, data, null, ipIfBase + "IPInterfaceSubnetMask", subnetMask);
            }
            putOptionalValue(values, data, base, null, "DHCP 子网掩码", subnetMask, "SubnetMask");
        }
        if (dhcpEnable != null) {
            boolean wantDhcp = "true".equalsIgnoreCase(dhcpEnable) || "1".equals(dhcpEnable);
            String cfgLeaf = leaf(data, base, null, "DHCPServerConfigurable");
            if (wantDhcp && cfgLeaf != null) {
                String curCfg = data.value(cfgLeaf);
                if ("0".equals(curCfg) || "false".equalsIgnoreCase(curCfg)) {
                    putDirect(values, data, null, cfgLeaf, "1");
                }
            }
            String enLeaf = leaf(data, base, null, "DHCPServerEnable");
            if (enLeaf != null) {
                putDirect(values, data, null, enLeaf, wantDhcp ? "1" : "0");
            } else {
                putDirect(values, data, null, base + "DHCPServerEnable", wantDhcp ? "1" : "0");
            }
        }
        if (dhcpDns != null) {
            String dnsLeaf = leaf(data, base, null, "DNSServers", "X_HW_DNSList");
            if (dnsLeaf != null) {
                putDirect(values, data, null, dnsLeaf, dhcpDns);
            } else {
                detail.add(row("跳过参数", "DHCP 分配的DNS", "skip",
                        "设备 LANHostConfigManagement 未提供 DNSServers 节点（常见于部分移动光猫固件）"));
            }
        }
        if (dhcpLease != null) {
            String leaseLeaf = leaf(data, base, null, "DHCPLeaseTime");
            if (leaseLeaf != null) {
                putDirect(values, data, null, leaseLeaf, dhcpLease);
            } else {
                detail.add(row("跳过参数", "DHCP 分配IP租约时长", "skip",
                        "设备 LANHostConfigManagement 未提供 DHCPLeaseTime 节点"));
            }
        }
        if (values.isEmpty()) {
            throw new BusinessException("LAN 局域网模板未匹配到任何可写参数");
        }
        emitSpv(plan, "LAN 局域网参数包", values, detail);
    }

    private void renderLanHostConfigTr181(String sn, String root, DeviceData data, DeviceData liveData,
                                          Map<String, Object> fields,
                                          List<Map.Entry<String, String>> plan, List<Map<String, String>> detail) {
        String lanIp = text(fields, "lan_ip");
        String subnetMask = text(fields, "lan_subnet_mask");
        String dhcpEnable = text(fields, "dhcp_enable");
        String dhcpDns = normalizeDnsList(text(fields, "dhcp_dns"));
        String dhcpLease = text(fields, "dhcp_lease_time");
        if (lanIp == null && subnetMask == null && dhcpEnable == null && dhcpDns == null && dhcpLease == null) {
            throw new BusinessException("LAN 局域网模板未配置任何有效字段");
        }
        Map<String, TypedVal> values = new LinkedHashMap<>();
        List<Integer> pools = data.instances(root + "DHCPv4.Server.Pool.");
        String poolBase = pools.isEmpty() ? null : (root + "DHCPv4.Server.Pool." + pools.get(0) + ".");

        String crHost = extractConnectionRequestHost(sn, root, data);
        String lanIfBase = null;
        List<String> candidates = new ArrayList<>();
        for (Integer pool : liveData.instances(root + "DHCPv4.Server.Pool.")) {
            String observedPool = root + "DHCPv4.Server.Pool." + pool + ".";
            String refIf = liveData.value(observedPool + "Interface");
            if (refIf != null && !refIf.isBlank()) {
                String norm = refIf.trim();
                if (!norm.startsWith(root)) {
                    norm = root + norm;
                }
                if (!norm.endsWith(".")) {
                    norm += ".";
                }
                String upstream = liveData.value(norm + "Upstream");
                String ifIp = liveData.value(norm + "IPv4Address.1.IPAddress");
                boolean matchesCr = crHost != null && !crHost.isBlank()
                        && ifIp != null && crHost.equalsIgnoreCase(ifIp.trim());
                if (norm.startsWith(root + "IP.Interface.")
                        && ("0".equals(upstream) || "false".equalsIgnoreCase(upstream))
                        && ifIp != null && !matchesCr) {
                    candidates.add(observedPool);
                    lanIfBase = norm;
                }
            }
        }
        if (lanIp != null || subnetMask != null) {
            if (candidates.size() != 1) {
                throw new BusinessException("无唯一且已实测的下联 LAN 接口，请先刷新业务信息");
            }
            poolBase = candidates.get(0);
            CwmpSession curSession = cwmpService.findSessionBySn(sn);
            long sessionGen = (curSession != null && !curSession.isEnded()) ? curSession.getGeneration() : 0L;
            verifiedLanContext.set(new VerifiedLanContext(sn, lanIfBase, sessionGen));
        }
        if (lanIp != null) {
            if (!isIpv4Literal(lanIp)) {
                throw new BusinessException("LAN 口IP地址格式非法: " + lanIp);
            }
            if (lanIfBase != null) {
                putValue(values, data, lanIfBase + "IPv4Address.1.", null, detail, "LAN 口IP地址", lanIp, "IPAddress");
            }
            if (poolBase != null) {
                putOptionalValue(values, data, poolBase, null, "LAN 网关(IPRouters)", lanIp, "IPRouters");
                String curMin = data.value(poolBase + "MinAddress");
                String newPrefix = ipv4Prefix24(lanIp);
                String refPrefix = ipv4Prefix24(curMin);
                if (newPrefix != null && refPrefix != null && !newPrefix.equals(refPrefix)) {
                    String[] range = deriveDhcpPoolRange24(lanIp);
                    if (range != null) {
                        putOptionalValue(values, data, poolBase, null, "DHCP 起始IP", range[0], "MinAddress");
                        putOptionalValue(values, data, poolBase, null, "DHCP 结束IP", range[1], "MaxAddress");
                    }
                }
            }
        }
        if (subnetMask != null) {
            if (!isIpv4Literal(subnetMask)) {
                throw new BusinessException("LAN 子网掩码格式非法: " + subnetMask);
            }
            if (lanIfBase != null) {
                putOptionalValue(values, data, lanIfBase + "IPv4Address.1.", null, "LAN 子网掩码", subnetMask, "SubnetMask");
            }
            if (poolBase != null) {
                putOptionalValue(values, data, poolBase, null, "DHCP 子网掩码", subnetMask, "SubnetMask");
            }
        }
        if (poolBase != null) {
            if (dhcpEnable != null) {
                boolean wantDhcp = "true".equalsIgnoreCase(dhcpEnable) || "1".equals(dhcpEnable);
                putValue(values, data, poolBase, null, detail, "开启 DHCP 服务", wantDhcp ? "1" : "0", "Enable");
            }
            if (dhcpDns != null) {
                putOptionalValue(values, data, poolBase, null, "DHCP 分配的DNS", dhcpDns, "DNSServers");
            }
            if (dhcpLease != null) {
                putOptionalValue(values, data, poolBase, null, "DHCP 分配IP租约时长", dhcpLease, "LeaseTime");
            }
        }
        if (values.isEmpty()) {
            throw new BusinessException("TR-181 设备未匹配到可写的 LAN IP / DHCPv4 节点");
        }
        emitSpv(plan, "LAN 局域网参数包 [TR-181]", values, detail);
    }

    private static String normalizeDnsList(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        List<String> out = new ArrayList<>();
        for (String part : raw.split("[,，;；\\s]+")) {
            String ip = part.trim();
            if (ip.isEmpty()) {
                continue;
            }
            if (!isIpv4Literal(ip)) {
                throw new BusinessException("DHCP 分配的DNS 格式非法: " + ip);
            }
            out.add(ip);
        }
        return out.isEmpty() ? null : String.join(",", out);
    }

    private static boolean isIpv4Literal(String ip) {
        if (ip == null) {
            return false;
        }
        String[] parts = ip.trim().split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String p : parts) {
            if (!p.matches("\\d{1,3}")) {
                return false;
            }
            int n = Integer.parseInt(p);
            if (n < 0 || n > 255) {
                return false;
            }
        }
        return true;
    }

    private static String ipv4Prefix24(String ip) {
        if (!isIpv4Literal(ip)) {
            return null;
        }
        int lastDot = ip.trim().lastIndexOf('.');
        return lastDot > 0 ? ip.trim().substring(0, lastDot + 1) : null;
    }

    private static String[] deriveDhcpPoolRange24(String lanIp) {
        if (!isIpv4Literal(lanIp)) {
            return null;
        }
        String[] p = lanIp.trim().split("\\.");
        int host = Integer.parseInt(p[3]);
        String prefix = p[0] + "." + p[1] + "." + p[2] + ".";
        if (host <= 1) {
            return new String[]{prefix + "2", prefix + "254"};
        }
        if (host >= 200) {
            return new String[]{prefix + "2", prefix + (host - 1)};
        }
        return new String[]{prefix + (host + 1), prefix + "254"};
    }

    /** 向后兼容旧版物理网口控制意图（Enable / AutoNegotiate / DuplexMode / MaxSpeed） */
    private void renderLanPorts(String root, DeviceData data, Map<String, Object> fields,
                                List<Map.Entry<String, String>> plan, List<Map<String, String>> detail) {
        List<String> ports = parsePortTokens(fields.get("lan_ports"));
        if (ports.isEmpty()) {
            throw new BusinessException("LAN 模板未勾选网口");
        }
        String enable = text(fields, "lan_enable");
        String duplex = text(fields, "lan_duplex");
        String speed = text(fields, "lan_speed");
        boolean autoMode = "Auto".equalsIgnoreCase(duplex) || "Auto".equalsIgnoreCase(speed);
        Map<String, TypedVal> values = new LinkedHashMap<>();
        List<String> okPorts = new ArrayList<>();
        for (String p : ports) {
            String base = mapLanPortObject(root, data, p);
            if (base == null) {
                detail.add(row("跳过网口", p, "skip", "设备参数树上找不到该网口"));
                continue;
            }
            if (enable != null && !enable.isBlank()) {
                putValue(values, data, base + ".", null, detail, "网口启停(" + p + ")",
                        "true".equalsIgnoreCase(enable) || "1".equals(enable) ? "1" : "0", "Enable");
            }
            if (autoMode) {
                putOptionalValue(values, data, base + ".", null, "自协商(" + p + ")", "1", "AutoNegotiate");
            }
            if (duplex != null && !duplex.isBlank() && !"Auto".equalsIgnoreCase(duplex)) {
                String d = duplex.substring(0, 1).toUpperCase(Locale.ROOT)
                        + duplex.substring(1).toLowerCase(Locale.ROOT);
                putValue(values, data, base + ".", null, detail, "双工模式(" + p + ")", d, "DuplexMode");
            }
            if (speed != null && !speed.isBlank() && !"Auto".equalsIgnoreCase(speed)) {
                putValue(values, data, base + ".", null, detail, "端口速率(" + p + ")", speed.trim(), "MaxBitRate", "MaxSpeed");
            }
            okPorts.add(p);
        }
        if (okPorts.isEmpty()) {
            throw new BusinessException("勾选的网口在设备参数树上都不存在: " + String.join(",", ports));
        }
        if (values.isEmpty()) {
            throw new BusinessException("LAN 模板未匹配到任何可写网口参数");
        }
        emitSpv(plan, "LAN 网口参数包 [" + String.join(",", okPorts) + "]", values, detail);
    }

    private static String mapLanPortObject(String root, DeviceData data, String port) {
        if (port == null || port.isBlank()) {
            return null;
        }
        String direct = mapPortFullPath(root, data, port);
        if (direct != null) {
            return direct;
        }
        String upper = port.trim().toUpperCase(Locale.ROOT);
        if (upper.matches("LAN\\d+")) {
            int no = Integer.parseInt(upper.substring(3));
            for (Integer ld : data.instances(root + "LANDevice.")) {
                String alt = root + "LANDevice." + ld + ".LANEthernetInterface." + no;
                if (hasObjectOrLeaves(data, alt)) {
                    return alt;
                }
            }
        }
        return null;
    }

    /** 渲染设备管理类意图（按整棵参数树深度匹配华为/移动/电信/联通/中兴私有节点） */
    private void renderOther(String root, DeviceData data, Map<String, Object> fields,
                             List<Map.Entry<String, String>> plan, List<Map<String, String>> detail) {
        Map<String, TypedVal> values = new LinkedHashMap<>();
        String rawReboot = text(fields, "reboot_after");
        boolean reboot = "true".equalsIgnoreCase(rawReboot) || "1".equals(rawReboot) || "yes".equalsIgnoreCase(rawReboot);
        boolean requestedConfig = false;

        if ("true".equalsIgnoreCase(text(fields, "unlock_limit"))) {
            requestedConfig = true;
            putDeepAny(values, data, root, detail, "解除上网会话/终端数限制", "0",
                    "Services.X_CMCC_MWBAND.Mode",
                    "DeviceInfo.X_CT-COM_MWband.Enable", "DeviceInfo.X_CMCC_MWband.Enable",
                    "DeviceInfo.X_CU-COM_MWband.Enable", "DeviceInfo.X_CU_MWband.Enable",
                    "X_CT-COM_MWband.Enable", "X_CMCC_MWband.Enable",
                    "X_CU-COM_MWband.Enable", "X_CU_MWband.Enable");
        }

        if ("true".equalsIgnoreCase(text(fields, "telnet_enable"))) {
            requestedConfig = true;
            putDeepFirst(values, data, root, detail, "开启 Telnet", "1",
                    "DeviceInfo.X_CMCC_ServiceManage.TelnetEnable",
                    "DeviceInfo.X_CT-COM_ServiceManage.TelnetEnable",
                    "DeviceInfo.X_CU-COM_ServiceManage.TelnetEnable",
                    "DeviceInfo.X_CU_ServiceManage.TelnetEnable",
                    "X_CU_Function.Telnet.Enable",
                    "X_CU-COM_Function.Telnet.Enable",
                    "X_HW_Security.AclServices.TELNETLanEnable",
                    "UserInterface.X_HW_CLITelnetAccess.Access",
                    "X_CMCC_TelnetEnable", "X_CT-COM_TelnetEnable", "X_CU-COM_TelnetEnable", "TelnetEnable");
        }
        String telnetUser = text(fields, "telnet_username");
        if (telnetUser != null) {
            requestedConfig = true;
            putDeepFirst(values, data, root, detail, "Telnet 用户名", telnetUser,
                    "DeviceInfo.X_CMCC_ServiceManage.TelnetUserName",
                    "DeviceInfo.X_CT-COM_ServiceManage.TelnetUserName",
                    "DeviceInfo.X_CU-COM_ServiceManage.TelnetUserName",
                    "DeviceInfo.X_CU_ServiceManage.TelnetUserName",
                    "X_CU_Function.Telnet.UserName",
                    "X_CU-COM_Function.Telnet.UserName",
                    "UserInterface.X_HW_CLIUserInfo.1.Username",
                    "X_CMCC_TelnetUserName", "TelnetUserName");
        }
        String telnetPass = text(fields, "telnet_password");
        if (telnetPass != null) {
            requestedConfig = true;
            putDeepFirst(values, data, root, detail, "Telnet 密码", telnetPass,
                    "DeviceInfo.X_CMCC_ServiceManage.TelnetPassword",
                    "DeviceInfo.X_CT-COM_ServiceManage.TelnetPassword",
                    "DeviceInfo.X_CU-COM_ServiceManage.TelnetPassword",
                    "DeviceInfo.X_CU_ServiceManage.TelnetPassword",
                    "X_CU_Function.Telnet.Password",
                    "X_CU-COM_Function.Telnet.Password",
                    "UserInterface.X_HW_CLIUserInfo.1.Userpassword",
                    "UserInterface.X_HW_CLIUserInfo.1.Password",
                    "X_CMCC_TelnetPassword", "TelnetPassword");
        }
        if ("true".equalsIgnoreCase(text(fields, "wan_access"))) {
            requestedConfig = true;
            putDeepAny(values, data, root, detail, "开启 WAN 侧远程访问", "1",
                    "DeviceInfo.X_CMCC_ServiceManage.TelnetWANEnable",
                    "X_HW_Security.AclServices.TELNETWanEnable",
                    "X_HW_Security.AclServices.HTTPWanEnable",
                    "UserInterface.RemoteAccess.Enable");
        }

        String igmp = text(fields, "igmp_support");
        boolean igmpEnabled = "enable".equalsIgnoreCase(igmp);
        boolean igmpDisabled = "disable".equalsIgnoreCase(igmp);
        if (igmpEnabled || igmpDisabled) {
            requestedConfig = true;
            String igmpVal = igmpDisabled ? "0" : "1";
            putDeepFirst(values, data, root, detail, "IGMP 组播开关", igmpVal,
                    "Services.X_HW_IPTV.IGMPEnable",
                    "Services.X_CMCC_IPTV.IGMPEnable",
                    "Services.X_CMCC_IPTV.SnoopingEnable",
                    "X_CT-COM_Multicast.IGMPSnoopingEnable",
                    "LANDevice.1.X_CT-COM_Multicast.IGMPSnoopingEnable",
                    "X_CU-COM_Multicast.IGMPSnoopingEnable",
                    "LANDevice.1.X_CU-COM_Multicast.IGMPSnoopingEnable",
                    "X_CMCC_IGMPEnable", "X_CT-COM_IGMPEnable", "X_CU-COM_IGMPEnable", "IGMPEnabled");
            if (igmpDisabled) {
                putDeepFirst(values, data, root, detail, "关闭 IGMP Snooping", "0",
                        "Services.X_CMCC_IPTV.SnoopingEnable", "Services.X_HW_IPTV.SnoopingEnable");
                putDeepFirst(values, data, root, detail, "关闭 IGMP Proxy", "0",
                        "Services.X_CMCC_IPTV.ProxyEnable", "Services.X_HW_IPTV.BridgeWanProxyEnable");
            }
        }
        String mode = text(fields, "multicast_mode");
        if (igmpEnabled && mode != null && !"auto".equalsIgnoreCase(mode) && !mode.isBlank()) {
            requestedConfig = true;
            boolean isProxy = "proxy".equalsIgnoreCase(mode);
            if (isWritableParam(data, root + "Services.X_CMCC_IPTV.SnoopingEnable")
                    || isWritableParam(data, root + "Services.X_CMCC_IPTV.ProxyEnable")) {
                putDirectIfWritable(values, data, root + "Services.X_CMCC_IPTV.SnoopingEnable", isProxy ? "0" : "1");
                putDirectIfWritable(values, data, root + "Services.X_CMCC_IPTV.ProxyEnable", isProxy ? "1" : "0");
            } else if (isWritableParam(data, root + "Services.X_HW_IPTV.SnoopingEnable")
                    || isWritableParam(data, root + "Services.X_HW_IPTV.BridgeWanProxyEnable")) {
                putDirectIfWritable(values, data, root + "Services.X_HW_IPTV.SnoopingEnable", isProxy ? "0" : "1");
                putDirectIfWritable(values, data, root + "Services.X_HW_IPTV.BridgeWanProxyEnable", isProxy ? "1" : "0");
            } else {
                putDeepFirst(values, data, root, detail, "组播模式", mode.toLowerCase(Locale.ROOT),
                        "X_CMCC_IGMPMode", "X_CT-COM_IGMPMode", "X_CU-COM_IGMPMode", "IGMPMode");
            }
        }

        if ("true".equalsIgnoreCase(text(fields, "clear_loid"))) {
            requestedConfig = true;
            putDeepFirst(values, data, root, detail, "清除逻辑ID(LOID)", "",
                    "DeviceInfo.X_HW_Loid", "X_CT-COM_UserInfo.UserName",
                    "X_CMCC_UserInfo.UserName", "X_CMCC_UserInfo.LOID",
                    "X_HW_UserInfo.UserName", "X_CU-COM_UserInfo.UserName", "X_CU_UserInfo.UserName");
        }

        String superUser = text(fields, "super_account");
        if (superUser != null) {
            requestedConfig = true;
            putDeepFirst(values, data, root, detail, "超管账号", superUser,
                    "DeviceInfo.X_CMCC_TeleComAccount.Username",
                    "DeviceInfo.X_CT-COM_TeleComAccount.Username",
                    "DeviceInfo.X_CT-COM_TeleComAccount.UserAccount.1.UserName",
                    "X_CU_Function.Web.AdminName",
                    "X_CU-COM_Function.Web.AdminName",
                    "DeviceInfo.X_CU-COM_TeleComAccount.Username",
                    "DeviceInfo.X_CU_TeleComAccount.Username",
                    "UserInterface.X_HW_WebUserInfo.2.UserName",
                    "User.1.Username", "X_CMCC_AdminUserName", "SuperUserName", "AdminUserName");
        }
        String superPass = text(fields, "super_password");
        if (superPass != null) {
            requestedConfig = true;
            putDeepFirst(values, data, root, detail, "超管密码", superPass,
                    "DeviceInfo.X_CMCC_TeleComAccount.Password",
                    "DeviceInfo.X_CT-COM_TeleComAccount.Password",
                    "DeviceInfo.X_CT-COM_TeleComAccount.UserAccount.1.Password",
                    "X_CU_Function.Web.AdminPassword",
                    "X_CU-COM_Function.Web.AdminPassword",
                    "DeviceInfo.X_CU-COM_TeleComAccount.Password",
                    "DeviceInfo.X_CU_TeleComAccount.Password",
                    "UserInterface.X_HW_WebUserInfo.2.Password",
                    "User.1.Password", "X_CMCC_AdminPassword", "SuperPassword", "AdminPassword");
        }

        if ("true".equalsIgnoreCase(text(fields, "firewall_disable"))) {
            requestedConfig = true;
            if (isWritableParam(data, root + "X_HW_Security.X_HW_FirewallLevel")) {
                putDirect(values, data, null, root + "X_HW_Security.X_HW_FirewallLevel", "Disable");
            } else {
                putDeepFirst(values, data, root, detail, "关闭防火墙", "0",
                        "X_CMCC_Security.FirewallEnable", "X_CT-COM_Firewall.Enable",
                        "X_CU-COM_Firewall.Enable", "X_CU_Firewall.Enable",
                        "X_CMCC_FirewallEnable", "FirewallEnabled");
            }
        }

        if ("true".equalsIgnoreCase(text(fields, "log_disable"))) {
            requestedConfig = true;
            putDeepFirst(values, data, root, detail, "禁用光猫日志", "0",
                    "DeviceInfo.X_HW_Syslog.Enable", "DeviceInfo.X_CMCC_Syslog.Enable",
                    "DeviceInfo.X_CT-COM_Syslog.Enable", "DeviceInfo.X_CU-COM_Syslog.Enable",
                    "DeviceInfo.X_CU_Syslog.Enable");
        }

        if ("true".equalsIgnoreCase(text(fields, "wifi_isolation_disable"))) {
            requestedConfig = true;
            putDeepAny(values, data, root, detail, "关闭 WiFi 共享/AP 隔离", "0",
                    "LANDevice.1.X_CMCC_WLANShare.1.STAIsolation",
                    "LANDevice.1.X_CMCC_WLANShare.1.PortIsolation",
                    "LANDevice.1.WLANConfiguration.1.IsolationEnable",
                    "LANDevice.1.WLANConfiguration.5.IsolationEnable");
        }

        String led = text(fields, "led_control");
        if ("on".equalsIgnoreCase(led) || "off".equalsIgnoreCase(led)) {
            requestedConfig = true;
            putDeepFirst(values, data, root, detail, "面板指示灯", "on".equalsIgnoreCase(led) ? "1" : "0",
                    "DeviceInfo.X_CMCC_LedControl.Switch", "X_HW_SSMPPDT.Deviceinfo.X_HW_LedState",
                    "X_CMCC_LedEnable", "X_CT-COM_LedControl", "X_CU-COM_LedControl", "LEDControl");
        }

        String roaming = text(fields, "wifi_roaming");
        boolean roamingEnabled = "enable".equalsIgnoreCase(roaming);
        if (roamingEnabled || "disable".equalsIgnoreCase(roaming)) {
            requestedConfig = true;
            putDeepFirst(values, data, root, detail, "WiFi 漫游",
                    roamingEnabled ? "1" : "0",
                    "LANDevice.1.X_HW_Roaming.Enable", "CMCC_WIFI_SIGNALTHR.Switch",
                    "X_CMCC_WiFiRoamingEnable", "X_CT-COM_WiFiRoamingEnable", "X_CU-COM_WiFiRoamingEnable");
        }
        if (roamingEnabled) {
            String r24 = text(fields, "roaming_threshold_24g");
            if (r24 != null) {
                requestedConfig = true;
                putDeepFirst(values, data, root, detail, "2.4G 漫游阈值", r24,
                        "X_CMCC_RoamingThreshold24G", "LANDevice.1.X_HW_Roaming.Threshold24G");
            }
            String r58 = text(fields, "roaming_threshold_58g");
            if (r58 != null) {
                requestedConfig = true;
                putDeepFirst(values, data, root, detail, "5.8G 漫游阈值", r58,
                        "X_CMCC_RoamingThreshold58G", "LANDevice.1.X_HW_Roaming.Threshold5G");
            }
        }

        if (!values.isEmpty()) {
            emitSpv(plan, "设备管理参数包", values, detail);
        } else if (requestedConfig) {
            throw new BusinessException("所选设备管理项在当前机型参数树中均无对应可写节点，无法下发");
        } else if (!reboot) {
            detail.add(row("渲染 设备管理参数包", "", "skip", "未勾选任何需下发的设备管理项"));
        }
        if (reboot) {
            plan.add(step("重启光猫", taskJson("Reboot", "", Map.of())));
        }
    }

    private record TypedVal(String value, String xsdType, boolean allowEmpty, boolean softVerify) {
        TypedVal(String value, String xsdType, boolean allowEmpty) {
            this(value, xsdType, allowEmpty, false);
        }
    }

    /** 拼 SPV 步骤，全空不发，自动携带准确 XSD 类型 */
    private static void emitSpv(List<Map.Entry<String, String>> plan, String desc,
                                Map<String, TypedVal> values, List<Map<String, String>> detail) {
        emitSpv(plan, desc, values, detail, null);
    }

    private static void emitSpv(List<Map.Entry<String, String>> plan, String desc,
                                Map<String, TypedVal> values, List<Map<String, String>> detail,
                                String fallback) {
        List<Map<String, String>> valid = new ArrayList<>();
        for (Map.Entry<String, TypedVal> e : values.entrySet()) {
            if (e.getKey() == null || e.getKey().isBlank() || e.getValue() == null) {
                continue;
            }
            TypedVal tv = e.getValue();
            if (tv.value == null || (!tv.allowEmpty && tv.value.isBlank())) {
                continue;
            }
            Map<String, String> one = new LinkedHashMap<>();
            one.put("name", e.getKey());
            one.put("value", tv.value);
            one.put("type", tv.xsdType);
            if (tv.softVerify) {
                one.put("__softVerify", "true");
            }
            valid.add(one);
        }
        if (valid.isEmpty()) {
            detail.add(row("渲染 " + desc, "", "skip", "没有可下发的参数（叶子未匹配到，机型未适配？）"));
            return;
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("values", valid);
        if (fallback != null && !fallback.isBlank()) {
            params.put("__fallback", fallback);
        }
        plan.add(step(desc, taskJson("SetParameterValues", "", params)));
    }

    private static void putValue(Map<String, TypedVal> values, DeviceData data, String base, String refBase,
                                 List<Map<String, String>> detail, String fieldDesc,
                                 String value, String... candidates) {
        if (value == null || value.isBlank()) {
            return;
        }
        String path = leaf(data, base, refBase, candidates);
        if (path == null) {
            detail.add(row("跳过参数", fieldDesc, "skip",
                    "设备参数树上没有叶子 " + String.join(" / ", candidates)));
            return;
        }
        putDirect(values, data, refBase, path, value);
    }

    private static void putOptionalValue(Map<String, TypedVal> values, DeviceData data, String base, String refBase,
                                         String fieldDesc, String value, String... candidates) {
        if (value == null || value.isBlank()) {
            return;
        }
        String path = leafStrict(data, base, refBase, candidates);
        if (path != null) {
            putDirect(values, data, refBase, path, value);
        }
    }

    private static void putOptionalSoftValue(Map<String, TypedVal> values, DeviceData data, String base, String refBase,
                                             String fieldDesc, String value, String... candidates) {
        if (value == null || value.isBlank()) {
            return;
        }
        String path = leafStrict(data, base, refBase, candidates);
        if (path != null) {
            CpeParam tpl = findTemplateParam(data, refBase, path);
            String xsd = inferXsdType(tpl, path, value);
            String normalizedVal = normalizeValueForType(value, xsd);
            values.put(path, new TypedVal(normalizedVal, xsd, false, true));
        }
    }

    /** 禁止单段后缀模糊匹配的通用叶子名（防止误写 WANIPConnection.1.Enable / ManagementServer.Password 等无关节点） */
    private static final Set<String> GENERIC_LEAF_NAMES = Set.of(
            "enable", "enabled", "disable", "disabled",
            "username", "password", "userpassword",
            "switch", "access", "mode", "level", "status", "name", "value");

    private static boolean isWritableParam(DeviceData data, String path) {
        CpeParam p = data.get(path);
        return p != null && p.writable();
    }

    private static void putDirectIfWritable(Map<String, TypedVal> values, DeviceData data,
                                            String path, String value) {
        if (isWritableParam(data, path)) {
            putDirect(values, data, null, path, value);
        }
    }

    private static void putDeepFirst(Map<String, TypedVal> values, DeviceData data, String root,
                                     List<Map<String, String>> detail, String fieldDesc,
                                     String value, String... relativeCandidates) {
        boolean allowEmpty = "".equals(value);
        if (value == null || (!allowEmpty && value.isBlank())) {
            return;
        }
        for (String rel : relativeCandidates) {
            String full = root + rel;
            if (isWritableParam(data, full)) {
                putDirectAllowEmpty(values, data, null, full, value, allowEmpty);
                return;
            }
        }
        // 安全后缀搜索兜底：含点路径按两段（Parent.Leaf）匹配；单段仅允许非通用且具唯一语义的叶子名
        for (String rel : relativeCandidates) {
            String suffix = null;
            if (rel.contains(".")) {
                String[] segs = rel.split("\\.");
                if (segs.length >= 2) {
                    String parent = segs[segs.length - 2];
                    String leaf = segs[segs.length - 1];
                    if (!parent.matches("\\d+")) {
                        suffix = "." + parent + "." + leaf;
                    } else if (segs.length >= 3) {
                        suffix = "." + segs[segs.length - 3] + "." + parent + "." + leaf;
                    }
                }
            } else if (!GENERIC_LEAF_NAMES.contains(rel.toLowerCase(Locale.ROOT))) {
                suffix = "." + rel;
            }
            if (suffix == null) {
                continue;
            }
            for (Map.Entry<String, CpeParam> e : new java.util.TreeMap<>(data.all()).entrySet()) {
                String p = e.getKey();
                if (!p.endsWith(".") && p.endsWith(suffix) && e.getValue().writable()) {
                    putDirectAllowEmpty(values, data, null, p, value, allowEmpty);
                    return;
                }
            }
        }
        detail.add(row("跳过参数", fieldDesc, "skip", "当前机型未暴露可写的 " + relativeCandidates[0] + " 等节点"));
    }

    private static void putDeepAny(Map<String, TypedVal> values, DeviceData data, String root,
                                   List<Map<String, String>> detail, String fieldDesc,
                                   String value, String... relativeCandidates) {
        int hit = 0;
        for (String rel : relativeCandidates) {
            String full = root + rel;
            if (isWritableParam(data, full)) {
                putDirect(values, data, null, full, value);
                hit++;
            }
        }
        if (hit == 0) {
            detail.add(row("跳过参数", fieldDesc, "skip", "当前机型未暴露对应可写管理节点"));
        }
    }

    private static void putDirect(Map<String, TypedVal> values, DeviceData data,
                                  String refBase, String path, String rawValue) {
        putDirectAllowEmpty(values, data, refBase, path, rawValue, false);
    }

    private static void putDirectSoft(Map<String, TypedVal> values, DeviceData data,
                                      String refBase, String path, String rawValue) {
        CpeParam tpl = findTemplateParam(data, refBase, path);
        String xsd = inferXsdType(tpl, path, rawValue);
        String normalizedVal = normalizeValueForType(rawValue, xsd);
        values.put(path, new TypedVal(normalizedVal, xsd, false, true));
    }

    private static void putDirectAllowEmpty(Map<String, TypedVal> values, DeviceData data,
                                            String refBase, String path, String rawValue, boolean allowEmpty) {
        CpeParam tpl = findTemplateParam(data, refBase, path);
        String xsd = inferXsdType(tpl, path, rawValue);
        String normalizedVal = normalizeValueForType(rawValue, xsd);
        values.put(path, new TypedVal(normalizedVal, xsd, allowEmpty));
    }

    private static CpeParam findTemplateParam(DeviceData data, String refBase, String path) {
        CpeParam direct = data.get(path);
        if (direct != null && direct.type() != null && !direct.type().isBlank()) {
            return direct;
        }
        String leafSuffix = extractRelativeLeaf(path);
        if (refBase != null && leafSuffix != null) {
            CpeParam ref = data.get(refBase + leafSuffix);
            if (ref != null && ref.type() != null && !ref.type().isBlank()) {
                return ref;
            }
        }
        if (leafSuffix != null) {
            for (Map.Entry<String, CpeParam> e : new java.util.TreeMap<>(data.all()).entrySet()) {
                if (e.getKey().endsWith("." + leafSuffix) && e.getValue().type() != null
                        && !e.getValue().type().isBlank() && !"any".equalsIgnoreCase(e.getValue().type())) {
                    return e.getValue();
                }
            }
        }
        return direct;
    }

    private static String extractRelativeLeaf(String path) {
        Matcher m = Pattern.compile("WAN(?:IP|PPP)Connection\\.(?:\\d+|__NEW__)\\.(.+)$").matcher(path);
        if (m.find()) {
            return m.group(1);
        }
        int dot = path.lastIndexOf('.');
        return dot < 0 ? path : path.substring(dot + 1);
    }

    private static String inferXsdType(CpeParam tpl, String path, String value) {
        if (tpl != null && tpl.type() != null && !tpl.type().isBlank() && !"any".equalsIgnoreCase(tpl.type())) {
            String base = baseType(tpl.type());
            if ("boolean".equalsIgnoreCase(base)) {
                return "xsd:boolean";
            }
            if ("unsignedInt".equalsIgnoreCase(base)) {
                return "xsd:unsignedInt";
            }
            if ("int".equalsIgnoreCase(base)) {
                return "xsd:int";
            }
            return "xsd:" + base;
        }
        int dot = path.lastIndexOf('.');
        String leaf = dot < 0 ? path : path.substring(dot + 1);
        if (leaf.matches("(?i).*(Enable|Enabled|Disable|Disabled)$") && ("0".equals(value) || "1".equals(value))) {
            return "xsd:boolean";
        }
        if (leaf.matches("(?i).*(LeaseTime)$") && value != null && value.matches("-?\\d+")) {
            return "xsd:int";
        }
        if (leaf.matches("(?i).*(Port|MTU|MRU|Channel|VLAN|PRI|Priority).*") && value != null && value.matches("\\d+")) {
            return "xsd:unsignedInt";
        }
        return "xsd:string";
    }

    private static String normalizeValueForType(String value, String xsdType) {
        return com.PilotACS.cpe.rpc.TaskPlanner.normalizeValueForType(value, xsdType);
    }

    /** 严格探测候选叶子路径（必须存在于当前或参考实例中，不盲目兜底 candidates[0]） */
    private static String leafStrict(DeviceData data, String base, String refBase, String... candidates) {
        List<String> refBases = collectRefBases(data, base, refBase);
        for (String c : candidates) {
            if (!base.contains("__NEW") && data.has(base + c)) {
                return base + c;
            }
            for (String rb : refBases) {
                if (data.has(rb + c)) {
                    return base + c;
                }
            }
        }
        return null;
    }

    /** 探测候选叶子路径，兼容跨 WANIPConnection / WANPPPConnection 参考实例匹配 */
    private static String leaf(DeviceData data, String base, String refBase, String... candidates) {
        String strict = leafStrict(data, base, refBase, candidates);
        if (strict != null) {
            return strict;
        }
        // 对于 TR-098 标准必选叶子（如 Username/Password/Enable/ConnectionType/AddressingType），在全新 WANPPPConnection 上无同类型存量实例时允许放行标准名
        if (base.contains("__NEW") && candidates.length == 1 && !candidates[0].startsWith("X_")) {
            return base + candidates[0];
        }
        return null;
    }

    private static List<String> collectRefBases(DeviceData data, String base, String explicitRefBase) {
        List<String> refs = new ArrayList<>();
        if (explicitRefBase != null && !explicitRefBase.isBlank()) {
            refs.add(explicitRefBase.endsWith(".") ? explicitRefBase : explicitRefBase + ".");
        }
        if (base.contains("__NEW__") && !base.contains("__NEW_CD__")) {
            String parent = base.substring(0, base.indexOf("__NEW__"));
            for (Integer idx : data.instances(parent)) {
                String cand = parent + idx + ".";
                if (!refs.contains(cand)) {
                    refs.add(cand);
                }
            }
        }
        // 跨全部 WANConnectionDevice 搜索任意已有 WANPPPConnection / WANIPConnection 作为厂商私有叶子参照
        if (base.contains(".WANConnectionDevice.")) {
            String wdPrefix = base.substring(0, base.indexOf(".WANConnectionDevice.") + ".WANConnectionDevice.".length());
            for (Integer cd : data.instances(wdPrefix)) {
                for (String ct : List.of("WANPPPConnection", "WANIPConnection")) {
                    String pfx = wdPrefix + cd + "." + ct + ".";
                    for (Integer i : data.instances(pfx)) {
                        String cand = pfx + i + ".";
                        if (!refs.contains(cand)) {
                            refs.add(cand);
                        }
                    }
                }
            }
        }
        return refs;
    }

    private static String existingLeafDot(DeviceData data, String instanceBaseNoDot, String... candidates) {
        for (String c : candidates) {
            String path = instanceBaseNoDot + "." + c;
            if (data.has(path)) {
                return path;
            }
        }
        return null;
    }

    private static String findLeafValue(DeviceData data, String instanceBaseNoDot, String... candidates) {
        for (String c : candidates) {
            String path = instanceBaseNoDot + "." + c;
            if (data.has(path)) {
                return data.value(path);
            }
        }
        return null;
    }

    private static void putNumber(Map<String, TypedVal> values, DeviceData data, String base,
                                  List<Map<String, String>> detail, String fieldDesc,
                                  Map<String, Object> fields, String key, String... leafNames) {
        String v = text(fields, key);
        if (v == null || v.isBlank()) {
            return;
        }
        putValue(values, data, base, null, detail, fieldDesc, v, leafNames);
    }

    /** SPV 参数级被拒的错误码 */
    private static final Pattern SPV_REJECT = Pattern.compile("\\b900[3-8]\\b");

    /** 逐条定位总预算：最多 4 分钟且最多 30 次单参 RPC，超时/离线立即熔断 */
    private static final long LOCATE_WALL_BUDGET_MS = 240_000L;
    private static final int LOCATE_MAX_RPCS = 30;

    private static class LocateResult {
        final List<Map<String, String>> accepted = new ArrayList<>();
        final List<String> rejected = new ArrayList<>();
        final List<Map<String, String>> rejectedItems = new ArrayList<>();
        final List<Map<String, String>> skippedEnableItems = new ArrayList<>();
        String abortedReason;
    }

    private static boolean isZteDevice(String sn, Map<String, Object> deviceRow, DeviceData data) {
        if (deviceRow != null) {
            Object m = deviceRow.get("manufacturer");
            if (m != null && "中兴".equals(BrandName.label(String.valueOf(m)))) {
                return true;
            }
        }
        if (sn != null && sn.trim().toUpperCase(Locale.ROOT).startsWith("ZTEG")) {
            return true;
        }
        if (data != null && data.all() != null) {
            for (String k : data.all().keySet()) {
                if (k != null && k.contains("X_ZTE-COM_")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isWifiSsidPath(String path) {
        return path != null && path.endsWith(".SSID")
                && (path.contains(".WLANConfiguration.")
                || path.contains(".LANWLANConfiguration.")
                || path.contains(".WiFi.SSID."));
    }

    private static boolean isWifiSsidOnlyReject(String upperCat, List<Map<String, String>> rejectedItems) {
        if ((!"WIFI_24G".equals(upperCat) && !"WIFI_58G".equals(upperCat))
                || rejectedItems == null || rejectedItems.isEmpty()) {
            return false;
        }
        for (Map<String, String> item : rejectedItems) {
            if (!isWifiSsidPath(item.get("name"))) {
                return false;
            }
        }
        return true;
    }

    /** 公共复放：SSID 恢复落定后，把前面因核心参数被拒而延后的 Enable/RadioEnabled 开关补写回去 */
    private void replaySkippedEnableItems(String sn, Set<String> stepSoftVerify,
                                          List<Map<String, String>> detail, LocateResult located,
                                          List<String> stillRejected,
                                          List<Map<String, String>> stillRejectedItems,
                                          String stageLabel) {
        if (!stillRejected.isEmpty() || located.skippedEnableItems.isEmpty()) {
            return;
        }
        for (Map<String, String> enItem : located.skippedEnableItems) {
            String name = String.valueOf(enItem.get("name"));
            String raw = enItem.get("value") == null ? "" : enItem.get("value");
            WriteAttempt retry = tryWriteOne(sn, enItem);
            if (retry.ok) {
                located.accepted.add(enItem);
                continue;
            }
            Map<String, String> acceptedAlt = null;
            if (retry.parameterReject) {
                for (Map<String, String> alt : alternates(enItem, null)) {
                    WriteAttempt altAttempt = tryWriteOne(sn, alt);
                    if (altAttempt.ok) {
                        acceptedAlt = alt;
                        break;
                    }
                }
            }
            if (acceptedAlt != null) {
                located.accepted.add(acceptedAlt);
            } else if (isOptionalSecondaryLeaf(name)
                    || (stepSoftVerify != null && stepSoftVerify.contains(name))) {
                detail.add(row("跳过参数", name, "skip", stageLabel + "后次要启用参数设备不接受，已跳过"));
            } else {
                stillRejected.add(name + "=" + raw + "（type=" + enItem.get("type") + "）");
                stillRejectedItems.add(enItem);
                detail.add(row(stageLabel + "后重发", name, "fail", "启用开关重发失败: " + retry.fault));
            }
        }
    }

    /** 解析该设备/实例对应的运营商强制 SSID 前缀候选（优先复用设备当前实测前缀，再按 ISP 与厂商节点推导） */
    static List<String> resolveCarrierSsidPrefixes(String ssidPath, String rawSsid,
                                                   DeviceData liveData, DeviceData data,
                                                   Map<String, Object> deviceRow) {
        LinkedHashSet<String> cands = new LinkedHashSet<>();
        String curLive = liveData == null ? null : liveData.value(ssidPath);
        String curMerged = data == null ? null : data.value(ssidPath);
        String detectedCur = extractCarrierSsidPrefix(curLive);
        if (detectedCur == null) {
            detectedCur = extractCarrierSsidPrefix(curMerged);
        }
        if (detectedCur != null) {
            cands.add(detectedCur);
        }
        if (deviceRow != null && deviceRow.get("isp") != null) {
            IspVariant isp = IspVariant.of(String.valueOf(deviceRow.get("isp")));
            if (isp == IspVariant.CM) {
                cands.add("CMCC-");
            } else if (isp == IspVariant.CT) {
                cands.add("ChinaNet-");
            } else if (isp == IspVariant.CU) {
                cands.add("CU_");
                cands.add("UNICOM-");
            }
        }
        if (data != null && data.all() != null) {
            boolean hasCm = false;
            boolean hasCt = false;
            boolean hasCu = false;
            for (String k : data.all().keySet()) {
                if (k == null) continue;
                if (k.contains("X_CMCC_")) hasCm = true;
                else if (k.contains("X_CT-COM_") || k.contains("X_CTC_")) hasCt = true;
                else if (k.contains("X_CU-COM_") || k.contains("X_CU_")) hasCu = true;
                if (hasCm && hasCt && hasCu) break;
            }
            if (hasCm) cands.add("CMCC-");
            if (hasCt) cands.add("ChinaNet-");
            if (hasCu) {
                cands.add("CU_");
                cands.add("UNICOM-");
            }
        }
        String target = rawSsid == null ? "" : rawSsid;
        String targetUpper = target.toUpperCase(Locale.ROOT);
        List<String> valid = new ArrayList<>();
        for (String pfx : cands) {
            if (targetUpper.startsWith(pfx.toUpperCase(Locale.ROOT))) {
                continue;
            }
            String candidate = pfx + target;
            if (candidate.getBytes(StandardCharsets.UTF_8).length <= 32) {
                valid.add(pfx);
            }
        }
        return valid;
    }

    private static String extractCarrierSsidPrefix(String curSsid) {
        if (curSsid == null || curSsid.isBlank()) {
            return null;
        }
        String trimmed = curSsid.trim();
        String up = trimmed.toUpperCase(Locale.ROOT);
        if (up.startsWith("CMCC-")) return "CMCC-";
        if (up.startsWith("CMCC_")) return "CMCC_";
        if (up.startsWith("CHINANET-")) return "ChinaNet-";
        if (up.startsWith("CU_")) return "CU_";
        if (up.startsWith("UNICOM-")) return "UNICOM-";
        return null;
    }

    /** 运营商强制前缀兼容模式：当无前缀 SSID 被拒时自动补 CMCC-/ChinaNet-/CU_ 前缀重发，并补发延后的启用开关 */
    private String tryRecoverWithCarrierSsidPrefix(String sn, Map<String, Object> deviceRow,
                                                   DeviceData liveData, DeviceData data,
                                                   Set<String> stepSoftVerify,
                                                   List<Map<String, String>> detail,
                                                   LocateResult located) {
        List<String> stillRejected = new ArrayList<>();
        List<Map<String, String>> stillRejectedItems = new ArrayList<>();
        List<String> rewrittenSummary = new ArrayList<>();

        for (Map<String, String> item : located.rejectedItems) {
            String name = String.valueOf(item.get("name"));
            String raw = item.get("value") == null ? "" : item.get("value");
            List<String> prefixes = resolveCarrierSsidPrefixes(name, raw, liveData, data, deviceRow);
            Map<String, String> acceptedPrefixed = null;
            String lastFault = "";
            for (String pfx : prefixes) {
                String candidateVal = pfx + raw;
                Map<String, String> candidateItem = new LinkedHashMap<>(item);
                candidateItem.put("value", candidateVal);
                WriteAttempt attempt = tryWriteOne(sn, candidateItem);
                if (attempt.ok) {
                    acceptedPrefixed = candidateItem;
                    break;
                }
                lastFault = attempt.fault;
                if (!attempt.parameterReject) {
                    break;
                }
            }
            if (acceptedPrefixed != null) {
                String written = acceptedPrefixed.get("value");
                located.accepted.add(acceptedPrefixed);
                rewrittenSummary.add(raw + "→" + written);
                Logs.warn(Logs.Module.CPE_PUSH,
                        "无前缀 SSID 被固件拒绝，已启用前缀兼容模式自动补前缀下发 sn={} path={} {} -> {}",
                        sn, name, raw, written);
                detail.add(row("运营商前缀兼容", name, "ok",
                        "无前缀 SSID(" + raw + ") 被固件拒绝，已自动补前缀下发为 " + written));
            } else {
                stillRejected.add(name + "=" + raw + "（type=" + item.get("type") + "）");
                stillRejectedItems.add(item);
                detail.add(row("运营商前缀兼容", name, "fail",
                        prefixes.isEmpty()
                                ? "未推导出合法运营商前缀（或补前缀后超过 32 字节上限）"
                                : "补前缀 " + prefixes + " 重试后仍被设备拒绝: " + lastFault));
            }
        }

        replaySkippedEnableItems(sn, stepSoftVerify, detail, located, stillRejected, stillRejectedItems, "补前缀");

        located.rejected.clear();
        located.rejected.addAll(stillRejected);
        located.rejectedItems.clear();
        located.rejectedItems.addAll(stillRejectedItems);
        if (stillRejected.isEmpty()) {
            return "固件强制要求运营商前缀，已自动补前缀下发并生效（"
                    + String.join("，", rewrittenSummary) + "）";
        }
        return "已尝试运营商前缀兼容重发，但仍被设备拒绝";
    }

    /** 中兴光猫 WiFi SSID 被 9003/9007 拒写时：通过 Telnet 清理 WLANCfg.ESSIDPrefix 后重发 SSID 及被延后的启用开关 */
    private String tryRecoverZteWifiPrefixRejection(String sn, Map<String, Object> deviceRow, DeviceData data,
                                                    Set<String> stepSoftVerify, List<Map<String, String>> detail,
                                                    LocateResult located) {
        if (zteWifiPrefixCleaner == null) {
            return "检测到中兴光猫拒绝无前缀 SSID（常见原因为出厂或重置后 WLANCfg.ESSIDPrefix 锁定为 CMCC-），请先清理前缀后重试";
        }
        ZteWifiPrefixCleaner.CleanResult clean = zteWifiPrefixCleaner.tryClearPrefixes(
                sn, deviceRow, data == null ? Map.of() : data.all());
        if (clean.status() == ZteWifiPrefixCleaner.Status.SKIPPED) {
            detail.add(row("中兴WiFi前缀清理", "", "skip", clean.message()));
            return clean.message();
        }
        if (clean.status() != ZteWifiPrefixCleaner.Status.CLEARED) {
            detail.add(row("中兴WiFi前缀清理", "", "fail", clean.message()));
            return clean.message();
        }

        detail.add(row("中兴WiFi前缀清理", "WLANCfg " + clean.clearedRows(), "ok", clean.message()));

        List<String> stillRejected = new ArrayList<>();
        List<Map<String, String>> stillRejectedItems = new ArrayList<>();
        for (Map<String, String> item : located.rejectedItems) {
            String name = String.valueOf(item.get("name"));
            String raw = item.get("value") == null ? "" : item.get("value");
            String safeVal = isSecretLeaf(name) ? "******" : raw;
            WriteAttempt retry = tryWriteOne(sn, item);
            if (retry.ok) {
                located.accepted.add(item);
                detail.add(row("清前缀后重发", name, "ok", "已成功写入 SSID=" + safeVal));
            } else {
                stillRejected.add(name + "=" + safeVal + "（type=" + item.get("type") + "）");
                stillRejectedItems.add(item);
                detail.add(row("清前缀后重发", name, "fail", "清理前缀后仍被设备拒绝: " + retry.fault));
            }
        }

        replaySkippedEnableItems(sn, stepSoftVerify, detail, located, stillRejected, stillRejectedItems, "清前缀");

        located.rejected.clear();
        located.rejected.addAll(stillRejected);
        located.rejectedItems.clear();
        located.rejectedItems.addAll(stillRejectedItems);
        if (stillRejected.isEmpty()) {
            return "已通过 Telnet 清理中兴 WiFi ESSIDPrefix 并重发 SSID 成功";
        }
        return "已通过 Telnet 清理中兴 WiFi ESSIDPrefix，但重发仍被拒绝";
    }

    private record WriteAttempt(boolean ok, boolean parameterReject, String fault) {
    }

    /** 是否属于“启用开关”叶子（逐条定位时延后到所有核心参数落定后再写，防止半成品被启用） */
    private static boolean isEnableTurnOnLeaf(String name, String raw) {
        if (name == null || raw == null) {
            return false;
        }
        String trimmed = raw.trim();
        if (!"1".equals(trimmed) && !"true".equalsIgnoreCase(trimmed) && !"Enabled".equalsIgnoreCase(trimmed)) {
            return false;
        }
        return name.endsWith(".Enable") || name.endsWith(".RadioEnabled")
                || name.endsWith("RadioEnable") || name.endsWith("WLANEnable")
                || name.endsWith("APModuleEnable");
    }

    /** 从整批 SPV 参数中提取 SIP 域名/注册服务器（供 SIP.URI 换写法自动补齐 @domain） */
    private static String extractSipDomainFromBatch(List<Map<String, String>> values) {
        String fallback = null;
        for (Map<String, String> v : values) {
            String n = v.get("name");
            String val = v.get("value");
            if (n == null || val == null || val.isBlank()) {
                continue;
            }
            if (n.endsWith("UserAgentDomain")) {
                return val.trim();
            }
            if (fallback == null && (n.endsWith(".RegistrarServer") || n.endsWith(".ProxyServer"))) {
                fallback = val.trim();
            }
        }
        return fallback;
    }

    /** 整批 SPV 被拒时逐条重发定位（非 Enable 参数先跑、Enable/RadioEnabled 最后落定，防止半成品被启用及私有 Hide=0 关断射频；敏感密码脱敏；带时长/RPC 上限与非参数错误熔断） */
    private void locateRejected(String sn, List<Map<String, String>> values,
                                Set<String> softVerifyPaths,
                                List<Map<String, String>> detail, LocateResult out) {
        long deadlineMs = System.currentTimeMillis() + LOCATE_WALL_BUDGET_MS;
        int maxRpcs = Math.min(Math.max(values.size() * 2, 10), LOCATE_MAX_RPCS);
        int usedRpcs = 0;
        String sipDomain = extractSipDomainFromBatch(values);

        // 将“启用类 Enable=1/Enabled”叶子统一排到末尾，确保任何核心参数（SSID/密码/VLAN/拨号/SIP）被拒时绝不启用半成品，且射频最终保持开启
        List<Map<String, String>> ordered = new ArrayList<>(values.size());
        List<Map<String, String>> deferredEnables = new ArrayList<>();
        for (Map<String, String> v : values) {
            String name = String.valueOf(v.get("name"));
            String raw = v.get("value") == null ? "" : v.get("value");
            if (isEnableTurnOnLeaf(name, raw)) {
                deferredEnables.add(v);
            } else {
                ordered.add(v);
            }
        }
        ordered.addAll(deferredEnables);

        for (Map<String, String> v : ordered) {
            String name = String.valueOf(v.get("name"));
            String raw = v.get("value") == null ? "" : v.get("value");
            String safeVal = isSecretLeaf(name) ? "******"
                    : com.PilotACS.cpe.service.BusinessSnapshotService.sanitizeSipUri(raw);

            // 若核心参数已被设备拒绝，严禁继续写入 Enable/RadioEnable=1 启用半成品 WAN/WiFi/SIP 配置
            if (!out.rejected.isEmpty() && isEnableTurnOnLeaf(name, raw)) {
                out.skippedEnableItems.add(v);
                detail.add(row("跳过启用", name, "skip", "核心参数被拒，禁止启用半成品配置"));
                continue;
            }
            if (System.currentTimeMillis() >= deadlineMs || usedRpcs >= maxRpcs) {
                out.abortedReason = "逐条定位超出预算（耗时或 RPC 次数达上限 " + usedRpcs + "/" + maxRpcs + "），已中止";
                return;
            }

            if (values.size() > 1) {
                usedRpcs++;
                WriteAttempt first = tryWriteOne(sn, v);
                if (first.ok) {
                    out.accepted.add(v);
                    continue;
                }
                if (!first.parameterReject) {
                    out.abortedReason = "逐条定位期间设备超时或离线（非参数错误），已熔断中止: " + first.fault;
                    return;
                }
            }
            Map<String, String> accepted = null;
            for (Map<String, String> alt : alternates(v, sipDomain)) {
                if (System.currentTimeMillis() >= deadlineMs || usedRpcs >= maxRpcs) {
                    out.abortedReason = "逐条定位超出预算（耗时或 RPC 次数达上限 " + usedRpcs + "/" + maxRpcs + "），已中止";
                    return;
                }
                usedRpcs++;
                WriteAttempt attempt = tryWriteOne(sn, alt);
                if (attempt.ok) {
                    accepted = alt;
                    break;
                }
                if (!attempt.parameterReject) {
                    out.abortedReason = "逐条定位期间设备超时或离线（非参数错误），已熔断中止: " + attempt.fault;
                    return;
                }
            }
            if (accepted != null) {
                String safeAcc = isSecretLeaf(name) ? "******"
                        : com.PilotACS.cpe.service.BusinessSnapshotService.sanitizeSipUri(accepted.get("value"));
                Logs.info(Logs.Module.CPE_PUSH, "参数换写法后被设备接受: {}={}（type {} -> {}）",
                        name, safeAcc, v.get("type"), accepted.get("type"));
                out.accepted.add(accepted);
                continue;
            }
            if (isOptionalSecondaryLeaf(name)
                    || (softVerifyPaths != null && softVerifyPaths.contains(name))
                    || isSkippableRejectedSipDirectoryNumber(name, out.accepted)) {
                Logs.warn(Logs.Module.CPE_PUSH, "次要调优/冗余显示参数设备不接受，跳过不下发: {}", name);
                detail.add(row("跳过参数", name, "skip",
                        "次要或冗余显示参数设备不接受（核心鉴权/业务参数已写进去），不影响本次下发"));
                continue;
            }
            out.rejected.add(name + "=" + safeVal + "（type=" + v.get("type") + "）");
            out.rejectedItems.add(v);
            detail.add(row("参数被拒", name, "fail", "逐条重发（含换写法）仍被设备拒绝，值=" + safeVal));
        }
    }

    /** 单参数 SPV 试写（strictType=true 保留探测用的显式类型，区分参数级 Fault 与超时/离线异常） */
    private WriteAttempt tryWriteOne(String sn, Map<String, String> item) {
        try {
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("values", List.of(new LinkedHashMap<>(item)));
            params.put("strictType", true);
            params.put("readback", false);
            Map<String, Object> r = runTask(sn, "SetParameterValues", "", params, "locate");
            boolean ok = r != null && Boolean.TRUE.equals(r.get("ok"));
            String fault = ok ? "" : (r == null ? "无结果" : String.valueOf(r.getOrDefault("fault", "")));
            String name = item.get("name");
            Logs.info(Logs.Module.CPE_PUSH, "逐条定位试写 sn={} 参数={} 值={} 类型={} 结果={}", sn, name,
                    isSecretLeaf(name) ? "******"
                            : com.PilotACS.cpe.service.BusinessSnapshotService.sanitizeSipUri(item.get("value")),
                    item.get("type"), ok ? "接受" : "拒绝(" + fault + ")");
            if (ok) {
                return new WriteAttempt(true, false, "");
            }
            boolean paramReject = SPV_REJECT.matcher(fault).find();
            return new WriteAttempt(false, paramReject, fault);
        } catch (IllegalArgumentException e) {
            Logs.debug(Logs.Module.CPE_PUSH, "单参数试写本地校验跳过 {}: {}", item.get("name"), e.getMessage());
            return new WriteAttempt(false, true, e.getMessage());
        } catch (RuntimeException e) {
            Logs.debug(Logs.Module.CPE_PUSH, "单参数试写执行异常 {}: {}", item.get("name"), e.getMessage());
            return new WriteAttempt(false, false, e.getMessage());
        }
    }

    /** 仅当同一语音线路的 AuthUserName 与 AuthPassword 均已成功写入时，才允许跳过被固件 9003 拒绝的冗余显示字段 DirectoryNumber */
    private static boolean isSkippableRejectedSipDirectoryNumber(String name, List<Map<String, String>> accepted) {
        if (name == null || !name.endsWith(".DirectoryNumber") || accepted == null || accepted.isEmpty()) {
            return false;
        }
        String lineBase = name.substring(0, name.length() - "DirectoryNumber".length());
        boolean hasAuthUser = false;
        boolean hasAuthPass = false;
        for (Map<String, String> item : accepted) {
            String n = item.get("name");
            if (n == null || !n.startsWith(lineBase)) {
                continue;
            }
            if (n.equals(lineBase + "SIP.AuthUserName") || n.equals(lineBase + "AuthUserName")) {
                hasAuthUser = true;
            } else if (n.equals(lineBase + "SIP.AuthPassword") || n.equals(lineBase + "AuthPassword")) {
                hasAuthPass = true;
            }
        }
        return hasAuthUser && hasAuthPass;
    }

    /** 生成同一参数的多种写法备选（类型互转 + 厂商枚举别名互转 + SIP.URI/DirectoryNumber 多格式兼容；严禁跨连接互换 MTU/MRU） */
    private static List<Map<String, String>> alternates(Map<String, String> v, String sipDomain) {
        List<Map<String, String>> alts = new ArrayList<>();
        String name = String.valueOf(v.get("name"));
        String raw = v.get("value") == null ? "" : v.get("value");
        String origType = baseType(v.get("type"));
        if (name.endsWith(".DirectoryNumber")) {
            String bareUser = extractSipUser(raw);
            if (!bareUser.isEmpty() && sipDomain != null && !sipDomain.isBlank()) {
                for (String cand : List.of("sip:" + bareUser + "@" + sipDomain, "<sip:" + bareUser + "@" + sipDomain + ">")) {
                    if (!cand.equals(raw)) {
                        alts.add(item(name, cand, "xsd:string"));
                    }
                }
            }
            return alts;
        }
        if (name.endsWith(".SIP.URI") || name.endsWith(".URI") || name.endsWith(".SIP_URI")) {
            String bareUser = extractSipUser(raw);
            String host = sipDomain;
            int atIdx = raw.indexOf('@');
            if ((host == null || host.isBlank()) && atIdx > 0 && atIdx < raw.length() - 1) {
                host = raw.substring(atIdx + 1).replace(">", "").trim();
            }
            Set<String> cands = new LinkedHashSet<>();
            if (!bareUser.isEmpty()) {
                cands.add(bareUser);
                if (host != null && !host.isBlank()) {
                    cands.add(bareUser + "@" + host);
                    cands.add("sip:" + bareUser + "@" + host);
                    cands.add("<sip:" + bareUser + "@" + host + ">");
                }
                cands.add("sip:" + bareUser);
                cands.add("tel:" + bareUser);
            }
            for (String cand : cands) {
                if (!cand.equals(raw)) {
                    alts.add(item(name, cand, "xsd:string"));
                }
            }
        }
        if (name.endsWith("ServerType") && "SIP".equalsIgnoreCase(raw)) {
            alts.add(item(name, "1", "xsd:string"));
            alts.add(item(name, "0", "xsd:string"));
            alts.add(item(name, "0", "xsd:unsignedInt"));
        }
        if ("WPAand11i".equalsIgnoreCase(raw)) {
            alts.add(item(name, "WPA/WPA2", "xsd:string"));
        } else if ("WPA/WPA2".equalsIgnoreCase(raw)) {
            alts.add(item(name, "WPAand11i", "xsd:string"));
        } else if ("11i".equalsIgnoreCase(raw) && name.endsWith(".BeaconType")) {
            alts.add(item(name, "WPA2", "xsd:string"));
        } else if ("WPA2".equalsIgnoreCase(raw) && name.endsWith(".BeaconType")) {
            alts.add(item(name, "11i", "xsd:string"));
        } else if ("Basic".equalsIgnoreCase(raw) && name.endsWith(".BeaconType")) {
            alts.add(item(name, "None", "xsd:string"));
        } else if ("None".equalsIgnoreCase(raw) && name.endsWith(".BeaconType")) {
            alts.add(item(name, "Basic", "xsd:string"));
        }
        if (name.endsWith("EncryptionModes")) {
            if ("TKIPandAESEncryption".equalsIgnoreCase(raw)) {
                alts.add(item(name, "AESEncryption", "xsd:string"));
                alts.add(item(name, "TKIP+AES", "xsd:string"));
                alts.add(item(name, "AES", "xsd:string"));
            } else if ("AESEncryption".equalsIgnoreCase(raw)) {
                alts.add(item(name, "TKIPandAESEncryption", "xsd:string"));
                alts.add(item(name, "AES", "xsd:string"));
            } else if ("TKIPEncryption".equalsIgnoreCase(raw)) {
                alts.add(item(name, "TKIPandAESEncryption", "xsd:string"));
                alts.add(item(name, "TKIP", "xsd:string"));
            }
        }
        String nameLow = name.toLowerCase(Locale.ROOT);
        if (nameLow.endsWith("servicelist") && !nameLow.contains("exservice") && !raw.isBlank()) {
            Set<String> svcAlts = new LinkedHashSet<>();
            String swapped = raw.matches("(?i).*(?:^|[,_\\s])VOIP(?:$|[,_\\s]).*")
                    ? raw.replaceAll("(?i)(^|[,_\\s])VOIP(?=$|[,_\\s])", "$1VOICE")
                    : (raw.matches("(?i).*(?:^|[,_\\s])VOICE(?:$|[,_\\s]).*")
                    ? raw.replaceAll("(?i)(^|[,_\\s])VOICE(?=$|[,_\\s])", "$1VOIP")
                    : raw);
            if (!swapped.equals(raw)) {
                svcAlts.add(swapped);
            }
            if (raw.contains(",")) {
                svcAlts.add(raw.replace(',', '_'));
                if (!swapped.equals(raw)) {
                    svcAlts.add(swapped.replace(',', '_'));
                }
            } else if (raw.contains("_")) {
                svcAlts.add(raw.replace('_', ','));
                if (!swapped.equals(raw)) {
                    svcAlts.add(swapped.replace('_', ','));
                }
            }
            for (String cand : svcAlts) {
                if (!cand.equals(raw)) {
                    alts.add(item(name, cand, "xsd:string"));
                }
            }
        }
        if (((nameLow.contains("linkconfig.") || nameLow.contains("vlanconfig.")) && name.endsWith(".Mode"))
                || nameLow.endsWith("vlanmode")) {
            if ("2".equals(raw)) {
                alts.add(item(name, "1", "xsd:unsignedInt"));
                alts.add(item(name, "TAG", "xsd:string"));
            } else if ("1".equals(raw)) {
                alts.add(item(name, "2", "xsd:unsignedInt"));
                alts.add(item(name, "TAG", "xsd:string"));
            } else if ("TAG".equalsIgnoreCase(raw)) {
                alts.add(item(name, "2", "xsd:unsignedInt"));
                alts.add(item(name, "1", "xsd:unsignedInt"));
            } else if ("0".equals(raw)) {
                alts.add(item(name, "UNTAG", "xsd:string"));
            }
        }
        if (name.toLowerCase(Locale.ROOT).endsWith("ipmode")) {
            if ("1".equals(raw)) {
                alts.add(item(name, "IPv4", "xsd:string"));
            } else if ("2".equals(raw)) {
                alts.add(item(name, "IPv6", "xsd:string"));
            } else if ("3".equals(raw)) {
                alts.add(item(name, "Both", "xsd:string"));
            } else if ("IPv4".equalsIgnoreCase(raw)) {
                alts.add(item(name, "1", "xsd:int"));
                alts.add(item(name, "1", "xsd:string"));
            } else if ("IPv6".equalsIgnoreCase(raw)) {
                alts.add(item(name, "2", "xsd:int"));
                alts.add(item(name, "2", "xsd:string"));
            } else if ("Both".equalsIgnoreCase(raw)) {
                alts.add(item(name, "3", "xsd:int"));
                alts.add(item(name, "3", "xsd:string"));
            }
        }
        boolean boolLikeLeaf = "boolean".equalsIgnoreCase(origType)
                || name.matches("(?i).*\\.(.*enable|.*enabled|.*disable|.*disabled|natenabled)$");
        if (boolLikeLeaf) {
            String boolWord = booleanWordValue(raw);
            if (!boolWord.equals(raw)) {
                alts.add(item(name, boolWord, "xsd:boolean"));
            }
        }
        if (raw.matches("-?\\d+")) {
            if (!"int".equalsIgnoreCase(origType)) {
                alts.add(item(name, raw, "xsd:int"));
            }
            if (!raw.startsWith("-") && !"unsignedInt".equalsIgnoreCase(origType)) {
                alts.add(item(name, raw, "xsd:unsignedInt"));
            }
        }
        if (!"string".equalsIgnoreCase(origType)) {
            alts.add(item(name, raw, "xsd:string"));
        }
        return alts;
    }

    private static String baseType(String t) {
        if (t == null || t.isBlank()) {
            return "string";
        }
        String s = t.trim();
        int i = s.indexOf(':');
        return i < 0 ? s : s.substring(i + 1);
    }

    private static Map<String, String> item(String name, String value, String type) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("value", value);
        m.put("type", type);
        return m;
    }

    private static String booleanWordValue(String raw) {
        String value = raw == null ? "" : raw.trim();
        if ("1".equals(value)) {
            return "true";
        }
        if ("0".equals(value)) {
            return "false";
        }
        if ("true".equalsIgnoreCase(value)) {
            return "1";
        }
        if ("false".equalsIgnoreCase(value)) {
            return "0";
        }
        return raw;
    }

    /** 从整批 SPV Fault 文本中提取被精确点名的可选/次要参数路径（绝不剔除核心业务/安全开关） */
    private static Set<String> extractFaultNamedOptionalPaths(String fault, List<Map<String, String>> effective,
                                                              Set<String> stepSoftVerify) {
        Set<String> out = new LinkedHashSet<>();
        if (fault == null || fault.isBlank() || effective == null || effective.isEmpty()) {
            return out;
        }
        for (Map<String, String> mv : effective) {
            String nm = mv.get("name");
            if (nm == null || nm.isBlank() || !faultContainsExactParamPath(fault, nm)) {
                continue;
            }
            if (isOptionalSecondaryLeaf(nm)
                    || (stepSoftVerify != null && stepSoftVerify.contains(nm))
                    || isSkippableRejectedSipDirectoryNumber(nm, effective)) {
                out.add(nm);
            }
        }
        return out;
    }

    private static boolean faultContainsExactParamPath(String fault, String paramPath) {
        String hay = fault.toLowerCase(Locale.ROOT);
        String needle = paramPath.toLowerCase(Locale.ROOT);
        int from = 0;
        while (true) {
            int idx = hay.indexOf(needle, from);
            if (idx < 0) {
                return false;
            }
            boolean leftOk = idx == 0 || !isParamPathChar(hay.charAt(idx - 1));
            int end = idx + needle.length();
            boolean rightOk = end >= hay.length() || !isParamPathChar(hay.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            from = idx + 1;
        }
    }

    private static boolean isParamPathChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '.' || c == '-';
    }

    /** 仅允许明确白名单内的次要调优/兼容叶子被跳过（绝不泛化跳过 WAN/WLAN/Telnet 等核心开关） */
    private static boolean isOptionalSecondaryLeaf(String path) {
        if (path == null) {
            return false;
        }
        if (isAutoNamedWanLeaf(path)) {
            return true;
        }
        int idx = path.lastIndexOf('.');
        String leaf = (idx < 0 ? path : path.substring(idx + 1)).toLowerCase(Locale.ROOT);
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".wps.enable")
                || (lower.contains("linkconfig.") && leaf.equals("enable"))
                || leaf.equals("autochannelenable")
                || leaf.equals("connectiontrigger")
                || leaf.equals("transmitpower")
                || leaf.contains("channelwidth")
                || leaf.equals("x_hw_ht20")
                || leaf.equals("x_hw_pripolicy")
                || leaf.endsWith("laninterface-dhcpenable")
                || leaf.endsWith("authenticationmode")
                || (lower.contains(".voiceservice.") && leaf.endsWith("servertype"));
    }

    private static final String SERVICE_INTERNET = "INTERNET";
    private static final List<String> SERVICE_TOKENS =
            List.of("INTERNET", "TR069", "VOIP", "IPTV", "OTHER", "OTT");

    private static String normalizeServiceList(String raw, boolean bridge) {
        String def = bridge ? "OTHER" : SERVICE_INTERNET;
        if (raw == null || raw.isBlank()) {
            return def;
        }
        List<String> out = new ArrayList<>();
        for (String token : raw.split("[,，、+/\\s_]+")) {
            String v = token.trim().toUpperCase(Locale.ROOT);
            if (v.isEmpty()) {
                continue;
            }
            if (!SERVICE_TOKENS.contains(v)) {
                v = def;
            }
            if (!out.contains(v)) {
                out.add(v);
            }
        }
        return out.isEmpty() ? def : String.join(",", out);
    }

    private static String text(Map<String, Object> fields, String key) {
        if (fields == null) {
            return null;
        }
        Object v = fields.get(key);
        if (v == null) {
            return null;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? null : s;
    }

    private static Map.Entry<String, String> step(String desc, String json) {
        return Map.entry(desc, json);
    }

    private static String taskJson(String type, String path, Map<String, Object> params) {
        Map<String, Object> all = new LinkedHashMap<>();
        all.put("__type", type);
        all.put("__path", path == null ? "" : path);
        if (params != null) {
            all.putAll(params);
        }
        try {
            return JSON.writeValueAsString(all);
        } catch (Exception e) {
            throw new BusinessException("任务参数序列化失败: " + e.getMessage());
        }
    }
}
