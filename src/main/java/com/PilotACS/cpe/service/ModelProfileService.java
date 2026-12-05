/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.IspVariant;
import com.PilotACS.cpe.rpc.TaskPlanner;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 机型模板库：品牌+型号+版本号+运营商 唯一绑定一份设备参数树。 */
@Service
@RequiredArgsConstructor
public class ModelProfileService {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 参数树低于该值视为没采全（精简 6 域白名单后，纯有线 4 口单 WAN 光猫约 50~70 条） */
    public static final int FULL_TREE_MIN_PARAMS = 30;

    /** 后台自动瞬态探测状态（区分 IN_PROGRESS 与 COMPLETED，失败/中断带指数退避自动恢复，杜绝一次断线永久失联） */
    private static final class ProbeState {
        final boolean inProgress;
        final boolean completed;
        final int failures;
        final long retryAfterMs;

        ProbeState(boolean inProgress, boolean completed, int failures, long retryAfterMs) {
            this.inProgress = inProgress;
            this.completed = completed;
            this.failures = failures;
            this.retryAfterMs = retryAfterMs;
        }
    }

    private final Map<String, ProbeState> probeStates = new ConcurrentHashMap<>();
    private static final int MAX_PROBE_TRACKED = 50_000;
    private static final long PROBE_BASE_BACKOFF_MS = 30_000L;
    private static final long PROBE_MAX_BACKOFF_MS = 10 * 60_000L;

    public void clearProbeState(String sn) {
        if (sn != null) {
            probeStates.remove(sn);
        }
    }

    private boolean tryBeginAutoProbe(String sn) {
        long now = System.currentTimeMillis();
        if (probeStates.size() >= MAX_PROBE_TRACKED && !probeStates.containsKey(sn)) {
            evictOldestProbeEntry();
        }
        boolean[] started = {false};
        probeStates.compute(sn, (k, prev) -> {
            if (prev != null) {
                if (prev.completed || prev.inProgress || now < prev.retryAfterMs) {
                    return prev;
                }
                started[0] = true;
                return new ProbeState(true, false, prev.failures, 0L);
            }
            started[0] = true;
            return new ProbeState(true, false, 0, 0L);
        });
        return started[0];
    }

    /** 瞬态自动探测正常完成（完成根 GPN 且非业务空壳）时登记完成 */
    public void markAutoProbeCompleted(String sn) {
        if (sn != null) {
            probeStates.put(sn, new ProbeState(false, true, 0, 0L));
        }
    }

    /** 瞬态自动探测因断线/GPN失败/RPC超限/报文构建失败未完成时解除 inProgress 并设置指数退避允许后续自动恢复 */
    public void markAutoProbeIncomplete(String sn) {
        if (sn == null) {
            return;
        }
        long now = System.currentTimeMillis();
        probeStates.compute(sn, (k, prev) -> {
            if (prev != null && prev.completed) {
                return prev;
            }
            int nextFail = prev == null ? 1 : prev.failures + 1;
            long delay = Math.min(PROBE_MAX_BACKOFF_MS, PROBE_BASE_BACKOFF_MS << Math.min(nextFail - 1, 5));
            return new ProbeState(false, false, nextFail, now + delay);
        });
    }

    private void evictOldestProbeEntry() {
        var it = probeStates.keySet().iterator();
        for (int i = 0; i < 1000 && it.hasNext(); i++) {
            it.next();
            it.remove();
        }
    }

    private final CpeStore store;
    private final CapabilityDetector capabilityDetector;
    private final CpeProperties props;
    private final TaskPlanner planner;

    /** 从参数树私有节点识别运营商并回填（运营商定制前缀优先于厂商通用前缀） */
    public String detectIsp(String sn) {
        try {
            Map<String, Object> device = store.findDevice(sn);
            if (device == null) {
                Logs.warn(Logs.Module.CPE_PUSH, "运营商识别跳过：设备台账不存在", "sn", sn);
                return null;
            }
            String isp = str(device.get("isp"));
            IspVariant knownVar = IspVariant.of(isp);
            if (knownVar != null && knownVar.isCarrier()) {
                return knownVar.code();
            }
            Map<String, CpeParam> params = store.loadParams(sn);
            String hit = detectIspFromParams(sn, params);
            if (hit == null && isp != null && !isp.isBlank()) {
                return IspVariant.canonical(isp);
            }
            if (hit == null) {
                Set<String> samples = new LinkedHashSet<>();
                for (String path : params.keySet()) {
                    int i = path.indexOf(".X_");
                    if (i < 0) {
                        continue;
                    }
                    int end = path.indexOf('.', i + 1);
                    samples.add(end < 0 ? path.substring(i + 1) : path.substring(i + 1, end));
                    if (samples.size() >= 5) {
                        break;
                    }
                }
                Logs.info(Logs.Module.CPE_PUSH, "运营商识别未命中", "sn", sn,
                        "参数数", params.size(), "私有节点样本", samples);
            }
            return hit;
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "运营商识别异常", "sn", sn, "原因", e.toString());
            return null;
        }
    }

    /** 从参数集合（含节点值与路径）识别运营商并回填 */
    public String detectIspFromParams(String sn, Map<String, CpeParam> params) {
        if (params == null || params.isEmpty()) {
            return null;
        }
        // 优先从明确的运营商标识字段读取（如华为 X_HW_OperatorID / X_HW_CfgWord）
        for (Map.Entry<String, CpeParam> e : params.entrySet()) {
            if (e.getValue() == null || e.getValue().value() == null || e.getValue().value().isBlank()) {
                continue;
            }
            String p = e.getKey();
            String val = e.getValue().value().trim();
            if (p.endsWith(".X_HW_OperatorID") || p.endsWith(".X_ZTE-COM_OperatorID")) {
                IspVariant v = IspVariant.of(val);
                if (v != null && v.isCarrier()) {
                    store.updateDeviceColumns(sn, Map.of("isp", v.code()));
                    return v.code();
                }
            }
        }
        return detectIspFromPaths(sn, params.keySet());
    }

    /** 从参数路径识别运营商并回填（全量投票：CM/CT/CU/CNB 优先于 HW/ZX 厂商通用头，避免残余 CT 节点误判） */
    public String detectIspFromPaths(String sn, java.util.Collection<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return null;
        }
        try {
            Map<String, Object> device = store.findDevice(sn);
            String known = device == null ? null : str(device.get("isp"));
            IspVariant knownVar = IspVariant.of(known);
            if (knownVar != null && knownVar.isCarrier()) {
                return knownVar.code();
            }
            Map<IspVariant, Integer> carrierVotes = new java.util.EnumMap<>(IspVariant.class);
            Map<IspVariant, Integer> vendorVotes = new java.util.EnumMap<>(IspVariant.class);
            for (String path : paths) {
                IspVariant candidate = IspVariant.ofPath(path);
                if (candidate == null) {
                    continue;
                }
                if (candidate.isCarrier()) {
                    carrierVotes.merge(candidate, 1, Integer::sum);
                } else {
                    vendorVotes.merge(candidate, 1, Integer::sum);
                }
            }
            IspVariant hit = pickWinner(carrierVotes);
            if (hit == null) {
                hit = pickWinner(vendorVotes);
            }
            if (hit == null) {
                return known == null || known.isBlank() ? null : IspVariant.canonical(known);
            }
            if (knownVar != null && !hit.isCarrier()) {
                return knownVar.code();
            }
            store.updateDeviceColumns(sn, Map.of("isp", hit.code()));
            Logs.info(Logs.Module.CPE_PUSH, "按私有节点识别运营商", "sn", sn,
                    "运营商", hit.code(), "参数数", paths.size());
            return hit.code();
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "运营商识别回填失败", "sn", sn, "原因", e.toString());
            return null;
        }
    }

    private static IspVariant pickWinner(Map<IspVariant, Integer> votes) {
        if (votes.isEmpty()) {
            return null;
        }
        IspVariant best = null;
        int bestCount = -1;
        for (Map.Entry<IspVariant, Integer> e : votes.entrySet()) {
            IspVariant cand = e.getKey();
            int count = e.getValue();
            if (count > bestCount || (count == bestCount && best == IspVariant.CT && cand != IspVariant.CT)) {
                best = cand;
                bestCount = count;
            }
        }
        return best;
    }

    /** 会话结束调用：仅基于已落库参数树识别运营商（后台探测一律在 Inform 会话内瞬态完成，绝不事后向 MySQL 插 AdaptProbe 排队） */
    public String detectIspAfterSession(String sn) {
        return detectIsp(sn);
    }

    /** 树不完整时把全树探测以纯会话内瞬态任务（taskId=0，不写 MySQL cpe_task）插进当前会话队列 */
    private void probeInSession(CwmpSession s) {
        String sn = s.getSn();
        Map<String, CpeParam> stored = store.loadParams(sn);
        int count = Math.max(stored.size(), s.getData().all().size());
        if (count >= FULL_TREE_MIN_PARAMS && !hasBizShell(stored)) {
            markAutoProbeCompleted(sn);
            Logs.debug(Logs.Module.CPE_PUSH, "参数树已采全且业务域无空壳，不再探测", "sn", sn, "参数数", count);
            return;
        }
        boolean alreadyQueued = s.getQueue().stream()
                .anyMatch(r -> TaskPlanner.TYPE_ADAPT_PROBE.equals(r.getType()));
        if (alreadyQueued || store.countActiveTasks(sn, "AdaptProbe") > 0) {
            return;
        }
        if (!tryBeginAutoProbe(sn)) {
            return;
        }
        try {
            Map<String, Object> virtualRow = new LinkedHashMap<>();
            virtualRow.put("id", 0L);
            virtualRow.put("task_no", "SESSION-AUTO-PROBE");
            virtualRow.put("type", TaskPlanner.TYPE_ADAPT_PROBE);
            Map<String, Object> probeParams = new LinkedHashMap<>();
            probeParams.put("autoProbe", true);
            if (isFullGpnUnsupported(sn)) {
                probeParams.put("skipFullGpn", true);
            }
            virtualRow.put("exec_params_json", probeParams);
            String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
            s.getQueue().add(planner.build(virtualRow, s.getData(), root, s.getModelParams(), badParamsOf(sn)));
            Logs.info(Logs.Module.CPE_PUSH, "参数树不完整，本会话瞬态执行轻量全树探测（不写MySQL cpe_task）",
                    "sn", sn, "参数数", count);
        } catch (Exception e) {
            markAutoProbeIncomplete(sn);
            throw e;
        }
    }

    /**
     * 业务域是否仍是未采值的空壳骨架或残缺半树：
     * 仅检查真正的业务域（WAN/LAN/WiFi/Voice/TR-181 IP/PPP/Ethernet/Optical/WiFi），
     * 不把 Inform 默认自带的 DeviceInfo/ManagementServer 算作业务已采，也不把模板骨架（TS_UNKNOWN）算作本机实测值；
     * 同时对 TR-098 额外要求 LANDevice 下存在已观测值（TR-181 要求 Ethernet 或 WiFi 存在已观测值），
     * 杜绝仅采到 WANDevice（如 SDG440 的 4 条 WAN）却漏掉 LAN/WiFi/SIP 时被误判为「已采全」。
     */
    public boolean hasBizShell(Map<String, CpeParam> stored) {
        if (stored == null || stored.isEmpty()) {
            return true;
        }
        com.PilotACS.cpe.model.DeviceData data = new com.PilotACS.cpe.model.DeviceData();
        data.loadAll(stored);
        String root = BusinessPaths.detectRoot(data, props.getDefaultRootNode());
        boolean tr181 = BusinessPaths.isTr181(root);
        int totalBiz = 0;
        int valuedBiz = 0;
        boolean hasLanOrWifiValued = false;
        String tr098LanPrefix = root + "LANDevice.";
        String tr181EthPrefix = BusinessPaths.ROOT_TR181 + "Ethernet.Interface.";
        String tr181WifiPrefix = BusinessPaths.ROOT_TR181 + "WiFi.";
        for (String br : BusinessPaths.dataBusinessRoots(root)) {
            for (String p : data.leaves(br)) {
                if (BusinessPaths.isNoiseSubtree(p)) {
                    continue;
                }
                totalBiz++;
                CpeParam v = stored.get(p);
                if (v != null && v.value() != null && v.ts() != CpeParam.TS_UNKNOWN) {
                    valuedBiz++;
                    if (!tr181) {
                        if (p.startsWith(tr098LanPrefix)) {
                            hasLanOrWifiValued = true;
                        }
                    } else if (p.startsWith(tr181EthPrefix) || p.startsWith(tr181WifiPrefix)) {
                        hasLanOrWifiValued = true;
                    }
                }
            }
        }
        return totalBiz == 0 || valuedBiz == 0 || !hasLanOrWifiValued;
    }

    /** 系统业务刷新任务创建人标识 */
    public static final String BIZ_REFRESH_BY = "system-biz-refresh";

    /** Inform 时排一条纯会话内轻量 GPV 刷 WAN/WIFI/SIP 最新值（不写 MySQL cpe_task，直落 SQLite，杜绝万台光猫周期上报撑爆 MySQL） */
    public void refreshBizInSession(CwmpSession s) {
        try {
            java.util.List<String> leaves = bizRefreshNames(s.getSn());
            if (leaves.isEmpty()) {
                return;
            }
            boolean alreadyQueued = s.getQueue().stream()
                    .anyMatch(r -> Boolean.TRUE.equals(r.getParams().get("bizRefresh")));
            if (alreadyQueued) {
                return;
            }
            Map<String, Object> virtualRow = new LinkedHashMap<>();
            virtualRow.put("id", 0L);
            virtualRow.put("task_no", "SESSION-BIZ-REFRESH");
            virtualRow.put("type", TaskPlanner.TYPE_GPV);
            virtualRow.put("exec_params_json", Map.of("names", leaves, "bizRefresh", true, "perPrefix", true));
            String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
            s.getQueue().add(planner.build(virtualRow, s.getData(), root, s.getModelParams(), badParamsOf(s.getSn())));
            Logs.debug(Logs.Module.CPE_PUSH, "本会话排纯内存业务参数轻量刷新（不写MySQL cpe_task）",
                    "sn", s.getSn(), "前缀数", leaves.size());
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "业务参数刷新排程失败", "sn", s.getSn(), "原因", e.toString());
        }
    }

    /**
     * 业务域轻量刷新路径：使用细粒度 TR-069 业务子树前缀（每步单独发 1 个子前缀，避开 LANDevice.Hosts / NeighborAP / Stats），
     * 既彻底避免拿模板库幽灵实例逐条 GPV 触发 9005 风暴，也避免单包拉全量 LANDevice 触发光猫 9004 Resources exceeded 或超 Netty 1MB 缓冲。
     */
    public java.util.List<String> bizRefreshNames(String sn) {
        Map<String, CpeParam> params = effectiveTree(sn);
        if (params.isEmpty()) {
            return java.util.List.of();
        }
        com.PilotACS.cpe.model.DeviceData data = new com.PilotACS.cpe.model.DeviceData();
        data.loadAll(params);
        String root = BusinessPaths.detectRoot(data, props.getDefaultRootNode());
        return bizSubtreePrefixes(data, root, badParamsOf(sn), false);
    }

    /**
     * 基于参数树计算细粒度业务子树 GPV 前缀清单（通常仅 6~12 个前缀，单会话 2~5 秒采全业务值，彻底取代上千条逐叶 GPV）：
     * 覆盖 DeviceInfo / ManagementServer / WANConnectionDevice / 光模块 PON 接口 / LAN 端口 / WLAN / VoiceProfile / 可选厂商私有 WiFi 子树。
     */
    public java.util.List<String> bizSubtreePrefixes(com.PilotACS.cpe.model.DeviceData data, String root,
                                                     java.util.Set<String> bad, boolean includeVendorWifi) {
        return computeBizSubtreePrefixes(data, root, bad, includeVendorWifi);
    }

    public static java.util.List<String> computeBizSubtreePrefixes(com.PilotACS.cpe.model.DeviceData data, String root,
                                                                   java.util.Set<String> bad, boolean includeVendorWifi) {
        if (data == null || data.all().isEmpty()) {
            return java.util.List.of();
        }
        java.util.Set<String> badSet = bad == null ? java.util.Set.of() : bad;
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        addIfTreePresent(out, data, badSet, root + "DeviceInfo.");
        addIfTreePresent(out, data, badSet, root + "ManagementServer.");
        if (BusinessPaths.isTr181(root)) {
            addIfTreePresent(out, data, badSet, root + "IP.Interface.");
            addIfTreePresent(out, data, badSet, root + "PPP.Interface.");
            addIfTreePresent(out, data, badSet, root + "Ethernet.Interface.");
            addIfTreePresent(out, data, badSet, root + "Optical.Interface.");
            addTr181XponOpticalSubtrees(out, data, badSet, root);
            addIfTreePresent(out, data, badSet, root + "WiFi.Radio.");
            addIfTreePresent(out, data, badSet, root + "WiFi.SSID.");
            addIfTreePresent(out, data, badSet, root + "WiFi.AccessPoint.");
            if (!badSet.contains(root + "Hosts.")) {
                out.add(root + "Hosts.");
            }
        } else {
            List<Integer> wds = data.instances(root + "WANDevice.");
            if (wds.isEmpty()) {
                addIfTreePresent(out, data, badSet, root + "WANDevice.");
            } else {
                for (Integer wd : wds) {
                    String wdBase = root + "WANDevice." + wd + ".";
                    addIfTreePresent(out, data, badSet, wdBase + "WANConnectionDevice.");
                    addIfTreePresent(out, data, badSet, wdBase + "WANCommonInterfaceConfig.");
                    // 动态补充光模块/PON 接口子树（如 X_CT-COM_GponInterfaceConfig / X_CMCC_OpticalInterfaceConfig / X_HW_GponInterfaceConfig 等），保证收光功率与 PON 模式实时刷新
                    addOpticalSubtrees(out, data, badSet, wdBase);
                }
            }
            List<Integer> lds = data.instances(root + "LANDevice.");
            if (lds.isEmpty()) {
                addIfTreePresent(out, data, badSet, root + "LANDevice.");
                // 能力探测模式下即使 GPN 漏报 LANDevice，仍盲探标准网口与 WiFi 子树兜底（设备若不支持单次 9005 跳过）
                if (includeVendorWifi) {
                    if (!badSet.contains(root + "LANDevice.1.LANEthernetInterfaceConfig.")) {
                        out.add(root + "LANDevice.1.LANEthernetInterfaceConfig.");
                    }
                    if (!badSet.contains(root + "LANDevice.1.LANEthernetInterface.")) {
                        out.add(root + "LANDevice.1.LANEthernetInterface.");
                    }
                    if (!badSet.contains(root + "LANDevice.1.WLANConfiguration.")) {
                        out.add(root + "LANDevice.1.WLANConfiguration.");
                    }
                    if (!badSet.contains(root + "LANDevice.1.Hosts.")) {
                        out.add(root + "LANDevice.1.Hosts.");
                    }
                }
            } else {
                for (Integer ld : lds) {
                    String ldBase = root + "LANDevice." + ld + ".";
                    boolean hasWlan = data.has(ldBase + "WLANConfiguration.") || !data.leaves(ldBase + "WLANConfiguration.").isEmpty();
                    boolean hasLanWlan = data.has(ldBase + "LANWLANConfiguration.") || !data.leaves(ldBase + "LANWLANConfiguration.").isEmpty();
                    if (hasWlan) {
                        addIfTreePresent(out, data, badSet, ldBase + "WLANConfiguration.");
                    } else if (hasLanWlan) {
                        addIfTreePresent(out, data, badSet, ldBase + "LANWLANConfiguration.");
                    } else if (includeVendorWifi && !badSet.contains(ldBase + "WLANConfiguration.")) {
                        out.add(ldBase + "WLANConfiguration.");
                    }
                    boolean hasEthCfg = data.has(ldBase + "LANEthernetInterfaceConfig.")
                            || !data.leaves(ldBase + "LANEthernetInterfaceConfig.").isEmpty();
                    boolean hasEthIf = data.has(ldBase + "LANEthernetInterface.")
                            || !data.leaves(ldBase + "LANEthernetInterface.").isEmpty();
                    addIfTreePresent(out, data, badSet, ldBase + "LANEthernetInterfaceConfig.");
                    addIfTreePresent(out, data, badSet, ldBase + "LANEthernetInterface.");
                    if (!badSet.contains(ldBase + "Hosts.")) {
                        out.add(ldBase + "Hosts.");
                    }
                    if (includeVendorWifi) {
                        if (!hasEthCfg && !badSet.contains(ldBase + "LANEthernetInterfaceConfig.")) {
                            out.add(ldBase + "LANEthernetInterfaceConfig.");
                        }
                        if (!hasEthIf && !badSet.contains(ldBase + "LANEthernetInterface.")) {
                            out.add(ldBase + "LANEthernetInterface.");
                        }
                    }
                }
            }
        }
        List<Integer> vss = data.instances(root + "Services.VoiceService.");
        if (vss.isEmpty()) {
            addIfTreePresent(out, data, badSet, root + "Services.VoiceService.");
            if (includeVendorWifi && !badSet.contains(root + "Services.VoiceService.1.VoiceProfile.")) {
                out.add(root + "Services.VoiceService.1.VoiceProfile.");
            }
        } else {
            for (Integer vs : vss) {
                String vpPrefix = root + "Services.VoiceService." + vs + ".VoiceProfile.";
                boolean hasVp = data.has(vpPrefix) || !data.leaves(vpPrefix).isEmpty();
                if (hasVp) {
                    addIfTreePresent(out, data, badSet, vpPrefix);
                } else if (includeVendorWifi && !badSet.contains(vpPrefix)) {
                    out.add(vpPrefix);
                }
            }
        }
        if (includeVendorWifi) {
            int added = 0;
            for (String p : BusinessPaths.vendorWifiLeaves(data)) {
                boolean covered = false;
                for (String existing : out) {
                    if (p.startsWith(existing)) {
                        covered = true;
                        break;
                    }
                }
                if (covered) {
                    continue;
                }
                int dot = p.lastIndexOf('.');
                if (dot > 0) {
                    String parent = p.substring(0, dot + 1);
                    if (!parent.equals(root) && !BusinessPaths.isNoiseSubtree(parent)
                            && !badSet.contains(parent) && out.add(parent)) {
                        added++;
                        if (added >= 6) {
                            break;
                        }
                    }
                }
            }
        }
        return new java.util.ArrayList<>(out);
    }

    /** TR-181 Device.XPON. 仅定向采集已发现的 Transceiver / 光学子前缀（绝不盲拉庞大的整棵 XPON 子树） */
    private static void addTr181XponOpticalSubtrees(java.util.Set<String> out, com.PilotACS.cpe.model.DeviceData data,
                                                    java.util.Set<String> bad, String root) {
        String xponRoot = root + "XPON.";
        java.util.Set<String> prefixes = new java.util.LinkedHashSet<>();
        for (String p : data.allPaths(xponRoot)) {
            if (BusinessPaths.isNoiseSubtree(p)) {
                continue;
            }
            String low = p.toLowerCase(java.util.Locale.ROOT);
            int trIdx = low.indexOf(".transceiver.");
            if (trIdx > 0) {
                prefixes.add(p.substring(0, trIdx + ".transceiver.".length()));
                if (prefixes.size() >= 4) {
                    break;
                }
                continue;
            }
            if (!p.endsWith(".")) {
                int dot = p.lastIndexOf('.');
                String leaf = dot < 0 ? low : low.substring(dot + 1);
                if ((leaf.endsWith("rxpower") || "opticalsignallevel".equals(leaf) || "signallevel".equals(leaf))
                        && dot > 0) {
                    prefixes.add(p.substring(0, dot + 1));
                    if (prefixes.size() >= 4) {
                        break;
                    }
                }
            }
        }
        for (String prefix : prefixes) {
            addIfTreePresent(out, data, bad, prefix);
        }
    }

    private static void addOpticalSubtrees(java.util.Set<String> out, com.PilotACS.cpe.model.DeviceData data,
                                           java.util.Set<String> bad, String wdBase) {
        java.util.Set<String> children = new java.util.LinkedHashSet<>();
        for (String p : data.allPaths(wdBase)) {
            if (p.length() <= wdBase.length()) {
                continue;
            }
            String rest = p.substring(wdBase.length());
            int dot = rest.indexOf('.');
            if (dot <= 0) {
                continue;
            }
            String child = rest.substring(0, dot);
            String low = child.toLowerCase(java.util.Locale.ROOT);
            if ((low.contains("gpon") || low.contains("epon") || low.contains("pon") || low.contains("optic"))
                    && !low.contains("stats") && !low.contains("performance")) {
                children.add(wdBase + child + ".");
            }
        }
        for (String childPrefix : children) {
            addIfTreePresent(out, data, bad, childPrefix);
        }
    }

    private static void addIfTreePresent(java.util.Set<String> out, com.PilotACS.cpe.model.DeviceData data,
                                         java.util.Set<String> bad, String prefix) {
        String norm = prefix.endsWith(".") ? prefix : prefix + ".";
        if (bad.contains(norm)) {
            return;
        }
        if (data.has(norm) || !data.leaves(norm).isEmpty()) {
            out.add(norm);
        }
    }

    /**
     * 获取设备的有效参数树（SQLite 已适配机型模板树打底 + 设备自身已采集参数树覆盖）。
     * 用于 RPC 模板路径组装、WiFi/SIP/Telnet 下发等场景：即使同型号新光猫刚上线尚未跑全树扫描，也能直接按 SQLite 机型库拼装下发。
     */
    public Map<String, CpeParam> effectiveTree(String sn) {
        return effectiveTree(sn, null, null);
    }

    /**
     * 使用调用方已预读的设备台账与存量参数树组装有效参数树，消除高频意图下发时的重复 MySQL/SQLite/Redis 读取。
     */
    public Map<String, CpeParam> effectiveTree(String sn, Map<String, Object> preloadedDevice,
                                               Map<String, CpeParam> preloadedStored) {
        Map<String, CpeParam> merged = new LinkedHashMap<>();
        try {
            Map<String, Object> device = preloadedDevice != null ? preloadedDevice : store.findDevice(sn);
            if (device != null) {
                Map<String, Object> model = resolveMatchedModel(device);
                if (model != null && model.get("id") instanceof Number mid) {
                    Map<String, CpeParam> modelParams = store.loadModelParams(mid.longValue(), model.get("updated_at"));
                    for (CpeParam mp : modelParams.values()) {
                        String val = CpeStore.seededModelValue(mp);
                        merged.put(mp.path(), new CpeParam(mp.path(), val, mp.type(), mp.object(), mp.writable(), mp.ts()));
                    }
                }
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "加载机型打底参数树异常", "sn", sn, "原因", e.toString());
        }
        try {
            Map<String, CpeParam> stored = preloadedStored != null ? preloadedStored : store.loadParams(sn);
            if (stored != null && !stored.isEmpty()) {
                merged.putAll(stored);
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "加载设备参数树异常", "sn", sn, "原因", e.toString());
        }
        return merged;
    }

    /** 设备不认/临时报错的参数名带 TTL 缓存（区分持久性 9003/9005/9006/9007 与临时性 9001/9002/9004，支持成功响应解除与手工测试清空） */
    private final Map<String, Map<String, Long>> badParamNames = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long BAD_PARAM_PERM_TTL_MS = 24L * 60 * 60 * 1000L;
    private static final long BAD_PARAM_TRANSIENT_TTL_MS = 10L * 60 * 1000L;

    /** 记住设备不认的参数名（绝不拉黑以 '.' 结尾的子树前缀） */
    public void rememberBadParam(String sn, String name) {
        rememberBadParam(sn, name, 9005);
    }

    /** 按错误码分类记住不可读单叶：9001/9002/9004 临时错误短退避 10 分钟，9003/9005/9006/9007 持续 24 小时 */
    public void rememberBadParam(String sn, String name, int faultCode) {
        if (sn == null || name == null || name.endsWith(".")) {
            return;
        }
        if (badParamNames.size() >= 50_000 && !badParamNames.containsKey(sn)) {
            var it = badParamNames.keySet().iterator();
            for (int i = 0; i < 1000 && it.hasNext(); i++) {
                it.next();
                it.remove();
            }
        }
        long ttl = (faultCode == 9001 || faultCode == 9002 || faultCode == 9004)
                ? BAD_PARAM_TRANSIENT_TTL_MS : BAD_PARAM_PERM_TTL_MS;
        long exp = System.currentTimeMillis() + ttl;
        badParamNames.computeIfAbsent(sn, k -> new java.util.concurrent.ConcurrentHashMap<>()).put(name, exp);
    }

    /** 设备成功返回某参数值时立即解除其黑名单 */
    public void clearBadParam(String sn, String name) {
        if (sn == null || name == null) {
            return;
        }
        Map<String, Long> m = badParamNames.get(sn);
        if (m != null) {
            m.remove(name);
        }
    }

    /** 全树单包 GPN(root, false) 曾报 9004/9002 或断连的设备（24h 内直接走分层探测，避免反复撞墙） */
    private final Map<String, Long> fullGpnUnsupported = new ConcurrentHashMap<>();

    public void markFullGpnUnsupported(String sn) {
        if (sn == null) {
            return;
        }
        if (fullGpnUnsupported.size() >= MAX_PROBE_TRACKED && !fullGpnUnsupported.containsKey(sn)) {
            var it = fullGpnUnsupported.keySet().iterator();
            for (int i = 0; i < 1000 && it.hasNext(); i++) {
                it.next();
                it.remove();
            }
        }
        fullGpnUnsupported.put(sn, System.currentTimeMillis() + BAD_PARAM_PERM_TTL_MS);
    }

    public boolean isFullGpnUnsupported(String sn) {
        if (sn == null) {
            return false;
        }
        Long exp = fullGpnUnsupported.get(sn);
        if (exp == null) {
            return false;
        }
        if (exp <= System.currentTimeMillis()) {
            fullGpnUnsupported.remove(sn, exp);
            return false;
        }
        return true;
    }

    public void clearFullGpnUnsupported(String sn) {
        if (sn != null) {
            fullGpnUnsupported.remove(sn);
        }
    }

    /** 清除指定设备的参数黑名单（BOOTSTRAP 或人工重新发起能力测试时调用） */
    public void clearBadParams(String sn) {
        if (sn != null) {
            badParamNames.remove(sn);
        }
    }

    /** 过滤设备当前未过期的不可读参数名集合 */
    public java.util.Set<String> badParamsOf(String sn) {
        if (sn == null) {
            return java.util.Set.of();
        }
        Map<String, Long> m = badParamNames.get(sn);
        if (m == null || m.isEmpty()) {
            return java.util.Set.of();
        }
        long now = System.currentTimeMillis();
        m.entrySet().removeIf(e -> e.getValue() == null || e.getValue() <= now);
        return m.isEmpty() ? java.util.Set.of() : java.util.Set.copyOf(m.keySet());
    }

    /**
     * 按设备身份（型号 + 固件版本 model_key，如 HS814V6_2.0.0.0）纯 SQLite 匹配模板库并挂到会话（不向 MySQL 写任何适配关联字段）。
     * 精确命中 SQLite 模板库即补齐参数骨架并取消遗留探测，前端直接按 SQLite 判定「已适配」。
     */
    public void attachModel(CwmpSession s) {
        try {
            Map<String, Object> device = store.findDevice(s.getSn());
            String isp = device == null ? null : str(device.get("isp"));
            if (isp == null || isp.isBlank()) {
                String detected = detectIspFromParams(s.getSn(), s.getData().all());
                if (detected == null) {
                    detected = detectIsp(s.getSn());
                }
                isp = detected;
            }
            String brand = normalizeBrand(s.getManufacturer());
            String model = str(s.getProductClass());
            String version = str(s.getSoftwareVersion());

            Map<String, Object> exactRow = findExactAdaptedModel(brand, model, version, isp);
            if (exactRow != null) {
                long modelId = ((Number) exactRow.get("id")).longValue();
                Map<String, CpeParam> modelParams = store.loadModelParams(modelId, exactRow.get("updated_at"));
                s.setModelRow(exactRow);
                s.setModelParams(modelParams);
                // 将模板参数骨架批量注入当前会话与设备参数库（保留设备自身真实值与 TR069 管理标记）
                Map<String, CpeParam> seedBatch = new LinkedHashMap<>();
                for (CpeParam mp : modelParams.values()) {
                    if (!s.getData().has(mp.path())) {
                        String val = CpeStore.seededModelValue(mp);
                        seedBatch.put(mp.path(), new CpeParam(mp.path(), val, mp.type(), mp.object(), mp.writable(), mp.ts()));
                    }
                }
                if (!seedBatch.isEmpty()) {
                    s.getData().loadAll(seedBatch);
                }
                // 模板骨架仅注入当前会话内存与 effectiveTree(sn)，不再向 cpe_device_param 重复复制落盘，
                // 避免每台同型号光猫把整份机型参数树重复写入 SQLite 导致体积线性膨胀。
                syncInventoryFromModel(s.getSn(), device, exactRow);
                boolean routinePeriodic = s.getEvents() != null && !s.getEvents().isEmpty()
                        && s.getEvents().stream().allMatch(ev -> ev.startsWith("2 PERIODIC"));
                if (routinePeriodic) {
                    Logs.debug(Logs.Module.CPE_ONLINE, "光猫上线命中已适配 SQLite 机型库（周期）",
                            "sn", s.getSn(), "modelKey", CpeStore.buildModelKey(model, version),
                            "模板id", modelId, "参数数", modelParams.size());
                } else {
                    Logs.info(Logs.Module.CPE_ONLINE, "光猫上线命中已适配 SQLite 机型库",
                            "sn", s.getSn(), "modelKey", CpeStore.buildModelKey(model, version),
                            "模板id", modelId, "参数数", modelParams.size());
                }
                return;
            }

            // 未精确命中同版本模板：不跨版本伪装已适配，仅在同品牌同型号同运营商存在参考树时挂会话辅助采集，并触发探测
            if (isp != null && !isp.isBlank()) {
                for (String ispCode : IspVariant.candidateCodes(isp)) {
                    Map<String, Object> loose = store.findModelLoose(brand, model, ispCode);
                    if (loose != null) {
                        s.setModelParams(store.loadModelParams(((Number) loose.get("id")).longValue(), loose.get("updated_at")));
                        break;
                    }
                }
            }
            probeInSession(s);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "机型模板匹配异常", "sn", s.getSn(), "原因", e.toString());
        }
    }

    /** 会话结束识别出运营商后，纯 SQLite 二次匹配机型模板（仅回补台账 isp/root_node 与取消探测，不写 MySQL 适配关联字段） */
    public void tryBindModelAfterIspDetected(String sn) {
        try {
            Map<String, Object> device = store.findDevice(sn);
            if (device == null) {
                return;
            }
            Map<String, Object> row = resolveMatchedModel(device);
            if (row != null) {
                syncInventoryFromModel(sn, device, row);
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "会话后补绑机型模板失败", "sn", sn, "原因", e.toString());
        }
    }

    private Map<String, Object> findExactAdaptedModel(String brand, String model, String version, String isp) {
        if (model == null || model.isBlank() || version == null || version.isBlank()) {
            return null;
        }
        if (isp != null && !isp.isBlank()) {
            for (String ispCode : IspVariant.candidateCodes(isp)) {
                Map<String, Object> row = store.findModelExact(brand, model, version, ispCode);
                if (row != null) {
                    return row;
                }
            }
        }
        List<Map<String, Object>> candidates = store.findModelsByModelAndVersion(brand, model, version);
        if (candidates.isEmpty()) {
            return null;
        }
        if (isp != null && !isp.isBlank()) {
            String canon = IspVariant.canonical(isp);
            for (Map<String, Object> c : candidates) {
                if (canon.equalsIgnoreCase(IspVariant.canonical(str(c.get("isp"))))) {
                    return c;
                }
            }
            // 同型号同版本仅有一条已适配模板时：若设备运营商已明确为三大运营商，禁止跨运营商误绑（仅允许复用通用/非运营商模板）
            if (candidates.size() == 1) {
                IspVariant devVar = IspVariant.of(isp);
                IspVariant candVar = IspVariant.of(str(candidates.get(0).get("isp")));
                if (devVar != null && devVar.isCarrier() && candVar != null && candVar.isCarrier() && devVar != candVar) {
                    return null;
                }
                return candidates.get(0);
            }
            return null;
        }
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        String firstIsp = IspVariant.canonical(str(candidates.get(0).get("isp")));
        boolean sameIsp = firstIsp != null && candidates.stream()
                .allMatch(c -> firstIsp.equalsIgnoreCase(IspVariant.canonical(str(c.get("isp")))));
        return sameIsp ? candidates.get(0) : null;
    }

    /** 纯 SQLite 实时匹配机型模板：严格按品牌+型号+固件版本+运营商查 SQLite cpe_model，绝不读取 MySQL model_id/adapted */
    public Map<String, Object> resolveMatchedModel(Map<String, Object> device) {
        if (device == null) {
            return null;
        }
        String brand = normalizeBrand(str(device.get("manufacturer")));
        String model = str(device.get("product_class"));
        String version = str(device.get("software_version"));
        String isp = str(device.get("isp"));
        return findExactAdaptedModel(brand, model, version, isp);
    }

    /** 仅将模板中的基础台账属性（isp/root_node）补全到 MySQL 台账并取消遗留探测，不向 MySQL 写入任何 model_id/adapted 关联字段 */
    private void syncInventoryFromModel(String sn, Map<String, Object> device, Map<String, Object> modelRow) {
        String curIsp = device == null ? null : str(device.get("isp"));
        String curRoot = device == null ? null : str(device.get("root_node"));
        String modelIsp = IspVariant.canonical(str(modelRow.get("isp")));
        String modelRoot = str(modelRow.get("root_node"));

        Map<String, Object> updates = new LinkedHashMap<>();
        IspVariant curVar = IspVariant.of(curIsp);
        IspVariant modVar = IspVariant.of(modelIsp);
        boolean upgradeToCarrier = modVar != null && modVar.isCarrier() && (curVar == null || !curVar.isCarrier());
        if (((curIsp == null || curIsp.isBlank()) || upgradeToCarrier) && modelIsp != null && !modelIsp.isBlank()) {
            updates.put("isp", modelIsp);
        }
        if ((curRoot == null || curRoot.isBlank()) && modelRoot != null && !modelRoot.isBlank()) {
            updates.put("root_node", modelRoot);
        }
        if (!updates.isEmpty()) {
            store.updateDeviceColumns(sn, updates);
        }
        store.cancelQueuedSystemTasksByType(sn, TaskPlanner.TYPE_ADAPT_PROBE, "设备已命中内置机型库，自动取消系统排队探测");
    }

    /** 申报能力 → 展示文案 */
    public String capabilityText(Object capabilityJson) {
        if (!(capabilityJson instanceof String s) || s.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> cap = JSON.readValue(s, Map.class);
            Map<String, Object> declared = (Map<String, Object>) cap.get("declared");
            if (declared == null) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            Object lanPorts = declared.get("lanPorts");
            if (lanPorts != null) {
                sb.append(lanPorts).append("网口");
            }
            Object speed = declared.get("lanSpeed");
            if (speed != null && !String.valueOf(speed).isBlank()) {
                sb.append('/').append(speed);
            }
            Object wifi = declared.get("wifiSpec");
            if (wifi != null && !String.valueOf(wifi).isBlank()) {
                if (!sb.isEmpty()) {
                    sb.append('|');
                }
                sb.append(wifi);
            }
            Object sip = declared.get("sipCount");
            if (sip != null) {
                if (!sb.isEmpty()) {
                    sb.append('|');
                }
                sb.append(sip).append("路SIP");
            }
            return sb.isEmpty() ? null : sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** 厂商名归一化（小写去空白，作模板品牌键） */
    public String normalizeBrand(String manufacturer) {
        return manufacturer == null ? "" : manufacturer.trim().toLowerCase();
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }
}
