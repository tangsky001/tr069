/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.model.IspVariant;
import com.PilotACS.cpe.rpc.TaskPlanner;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 机型模板库：品牌+型号+版本号+运营商 唯一绑定一份设备参数树。 */
@Service
@RequiredArgsConstructor
public class ModelProfileService {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 参数树低于该值视为没采全 */
    private static final int FULL_TREE_MIN_PARAMS = 100;

    /** 已自动排过探测的 sn */
    private final Set<String> ispProbeDone = ConcurrentHashMap.newKeySet();
    /** 每台设备上次业务参数轻量刷新时间：每次 Inform 全量 GPV 会白耗会话 RPC 预算 */
    private final Map<String, Long> lastBizRefreshAt = new ConcurrentHashMap<>();
    private static final long BIZ_REFRESH_INTERVAL_MS = 5 * 60_000L;

    private final CpeStore store;
    private final CapabilityDetector capabilityDetector;
    private final CpeProperties props;
    private final TaskPlanner planner;

    /** 从参数树私有节点识别运营商并回填 */
    public String detectIsp(String sn) {
        try {
            Map<String, Object> device = store.findDevice(sn);
            if (device == null) {
                Logs.warn(Logs.Module.CPE_PUSH, "运营商识别跳过：设备台账不存在", "sn", sn);
                return null;
            }
            String isp = str(device.get("isp"));
            // 台账里的运营商只有是明确的运营商定制码才直接采信；
            // 厂商通用版/乱值（HW/ZX/未知串）不能当运营商结论，继续从参数识别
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

    /** 从参数值识别运营商：华为/中兴的 OperatorID 值字段是实锤，优先于路径猜测 */
    public String detectIspFromParams(String sn, Map<String, CpeParam> params) {
        if (params == null || params.isEmpty()) {
            return null;
        }
        for (Map.Entry<String, CpeParam> e : params.entrySet()) {
            CpeParam v = e.getValue();
            if (v == null || v.value() == null || v.value().isBlank()) {
                continue;
            }
            String p = e.getKey();
            if (!p.endsWith(".X_HW_OperatorID") && !p.endsWith(".X_ZTE-COM_OperatorID")) {
                continue;
            }
            IspVariant hit = IspVariant.of(v.value().trim());
            if (hit != null && hit.isCarrier()) {
                store.updateDeviceColumns(sn, Map.of("isp", hit.code()));
                return hit.code();
            }
        }
        return detectIspFromPaths(sn, params.keySet());
    }

    /** 从参数路径识别运营商并回填（多命中投票，避免单条误判；已确认运营商时通用版不覆盖） */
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
            Map<IspVariant, Integer> carrierVotes = new EnumMap<>(IspVariant.class);
            Map<IspVariant, Integer> vendorVotes = new EnumMap<>(IspVariant.class);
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
            // 运营商定制票优先于厂商通用版票；票数相同偏向电信（存量最多）
            IspVariant hit = pickWinner(carrierVotes);
            if (hit == null) {
                hit = pickWinner(vendorVotes);
            }
            if (hit == null) {
                return known == null || known.isBlank() ? null : IspVariant.canonical(known);
            }
            // 台账已确认运营商时，通用版识别结果不覆盖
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

    /** 投票选胜者：票数最多者当选，平票偏电信 */
    private static IspVariant pickWinner(Map<IspVariant, Integer> votes) {
        if (votes.isEmpty()) {
            return null;
        }
        IspVariant best = null;
        int bestCount = -1;
        for (Map.Entry<IspVariant, Integer> e : votes.entrySet()) {
            IspVariant cand = e.getKey();
            int count = e.getValue();
            if (count <= bestCount && (count != bestCount || best != IspVariant.CT || cand == IspVariant.CT)) {
                continue;
            }
            best = cand;
            bestCount = count;
        }
        return best;
    }

    /** 会话结束调用：识别运营商，必要时排探测任务 */
    public String detectIspAfterSession(String sn) {
        String isp = detectIsp(sn);
        if (isp == null) {
            maybeProbeTree(sn, store.loadParams(sn).size());
        }
        return isp;
    }

    /** 树不完整时把全树探测任务插进当前会话队列 */
    private void probeInSession(CwmpSession s) {
        String sn = s.getSn();
        if (ispProbeDone.contains(sn)) {
            return;
        }
        Map<String, CpeParam> stored = store.loadParams(sn);
        int count = Math.max(stored.size(), s.getData().all().size());
        // 全量探测只留给"首次适配"（树不完整，或树大但业务域全是空壳）。
        // 树已采全且业务域有值后：
        // 全树 GPN + 几十批 GPV 会打满会话 255 个 RPC 预算，把同会话业务下发挤成排队；
        // 空值叶子由 refreshBizInSession 的白名单内 GPV 补齐，不再为此重启全量探测。
        if (count >= FULL_TREE_MIN_PARAMS && !hasBizShell(stored)) {
            ispProbeDone.add(sn);
            Logs.debug(Logs.Module.CPE_PUSH, "参数树已采全且业务域无空壳，跳过全量探测（仅首次适配做）",
                    "sn", sn, "参数数", count);
            return;
        }
        // 有待下发的业务任务时探测让路：探测排队在业务前面会把业务饿死
        boolean deliveryPending = store.loadQueuedTasks(sn).stream().anyMatch(row -> {
            String t = row.get("type") == null ? "" : String.valueOf(row.get("type"));
            return !"AdaptProbe".equals(t) && !"GetParameterValues".equals(t);
        });
        if (deliveryPending) {
            Logs.debug(Logs.Module.CPE_PUSH, "有业务下发任务排队，全树探测让路", "sn", sn);
            return;
        }
        if (store.countActiveTasks(sn, "AdaptProbe") > 0) {
            return;
        }
        long id = store.insertTask(sn, "AdaptProbe", Map.of(), "system-isp-detect");
        Map<String, Object> row = store.getTask(id);
        String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
        s.getQueue().add(planner.build(row, s.getData(), root, s.getModelParams()));
        ispProbeDone.add(sn);
        Logs.info(Logs.Module.CPE_PUSH, "参数树不完整/业务域大面积空壳，本会话立即全树探测",
                "sn", sn, "参数数", count, "任务", id);
    }

    /** 系统业务刷新任务创建人标识 */
    public static final String BIZ_REFRESH_BY = "system-biz-refresh";

    /** Inform 时排一条轻量 GPV 刷 WAN/WIFI/SIP 最新值 */
    public void refreshBizInSession(CwmpSession s) {
        try {
            // 5 分钟内只刷一次：设备每次 Inform 都全量 GPV 业务叶子会白耗 26~32 个 RPC，
            // 且排在业务下发任务前面，把并发会话预算吃光
            long now = System.currentTimeMillis();
            Long last = lastBizRefreshAt.get(s.getSn());
            if (last != null && now - last < BIZ_REFRESH_INTERVAL_MS) {
                return;
            }
            java.util.List<String> leaves = bizRefreshNames(s.getSn());
            if (leaves.isEmpty()) {
                return;
            }
            if (store.countActiveTasks(s.getSn(), TaskPlanner.TYPE_GPV, BIZ_REFRESH_BY) > 0) {
                return;
            }
            lastBizRefreshAt.put(s.getSn(), now);
            long id = store.insertTask(s.getSn(), TaskPlanner.TYPE_GPV,
                    Map.of("names", leaves, "bizRefresh", true), BIZ_REFRESH_BY);
            Map<String, Object> row = store.getTask(id);
            String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
            s.getQueue().add(planner.build(row, s.getData(), root, s.getModelParams()));
            Logs.debug(Logs.Module.CPE_PUSH, "本会话排业务参数轻量刷新",
                    "sn", s.getSn(), "参数数", leaves.size(), "任务", id);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "业务参数刷新排程失败", "sn", s.getSn(), "原因", e.toString());
        }
    }

    /** 业务域内白名单叶子路径：只刷业务真正消费的参数（WAN连接/WiFi/SIP/LAN/telnet/账号密码），不刷全树 */
    public java.util.List<String> bizRefreshNames(String sn) {
        Map<String, CpeParam> params = store.loadParams(sn);
        if (params.isEmpty()) {
            return java.util.List.of();
        }
        com.PilotACS.cpe.model.DeviceData data = new com.PilotACS.cpe.model.DeviceData();
        data.loadAll(params);
        String root = BusinessPaths.detectRoot(data, props.getDefaultRootNode());
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        java.util.Set<String> bad = badParamsOf(sn);
        for (String br : BusinessPaths.businessRoots(root)) {
            for (Map.Entry<String, CpeParam> e : params.entrySet()) {
                String p = e.getKey();
                if (!p.startsWith(br) || p.endsWith(".")) {
                    continue;
                }
                CpeParam v = e.getValue();
                if (v == null || v.value() == null || v.value().isBlank() || bad.contains(p)) {
                    continue;
                }
                // 白名单收敛：落库都不要的参数，刷新也不值得花 RPC
                if (!com.PilotACS.cpe.store.ParamTreeFilter.keep(p)) {
                    continue;
                }
                out.add(p);
            }
        }
        java.util.List<String> list = new java.util.ArrayList<>(out);
        // 硬上限：gpv-batch-size=32 时最多 16 个 RPC，防白名单意外膨胀吃掉会话预算
        return list.size() > 512 ? list.subList(0, 512) : list;
    }

    /** 设备不认的参数名集合（带过期时间，TTL 到期自动放行重新尝试） */
    private final Map<String, java.util.Map<String, Long>> badParamNames = new java.util.concurrent.ConcurrentHashMap<>();
    /** 普通不认（9005 类）：一天后放行重试 */
    private static final long BAD_PARAM_PERM_TTL_MS = 24 * 3600_000L;
    /** 瞬时不认（资源/内部错误 9001/9002/9004）：十分钟后放行重试 */
    private static final long BAD_PARAM_TRANSIENT_TTL_MS = 10 * 60_000L;

    /** 记住设备不认的参数名 */
    public void rememberBadParam(String sn, String name) {
        if (sn == null || name == null || name.endsWith(".")) {
            return;
        }
        if (badParamNames.size() >= 50_000 && !badParamNames.containsKey(sn)) {
            // 粗粒度淘汰防膨胀
            java.util.Iterator<String> it = badParamNames.keySet().iterator();
            for (int i = 0; i < 1000 && it.hasNext(); i++) {
                it.next();
                it.remove();
            }
        }
        badParamNames.computeIfAbsent(sn, k -> new java.util.concurrent.ConcurrentHashMap<String, Long>())
                .put(name, System.currentTimeMillis() + BAD_PARAM_PERM_TTL_MS);
    }

    /** 记住设备不认的参数名（按故障码区分 TTL：资源类故障短 TTL） */
    public void rememberBadParam(String sn, String name, int faultCode) {
        if (sn == null || name == null || name.endsWith(".")) {
            return;
        }
        long ttl = faultCode == 9001 || faultCode == 9002 || faultCode == 9004
                ? BAD_PARAM_TRANSIENT_TTL_MS : BAD_PARAM_PERM_TTL_MS;
        if (badParamNames.size() >= 50_000 && !badParamNames.containsKey(sn)) {
            java.util.Iterator<String> it = badParamNames.keySet().iterator();
            for (int i = 0; i < 1000 && it.hasNext(); i++) {
                it.next();
                it.remove();
            }
        }
        badParamNames.computeIfAbsent(sn, k -> new java.util.concurrent.ConcurrentHashMap<String, Long>())
                .put(name, System.currentTimeMillis() + ttl);
    }

    /** 单独放行某个参数名（参数其实支持、之前误判时用） */
    public void clearBadParam(String sn, String name) {
        if (sn == null || name == null) {
            return;
        }
        java.util.Map<String, Long> m = badParamNames.get(sn);
        if (m != null) {
            m.remove(name);
        }
    }

    /** 清空设备的全部不认参数记录（重新探测前调用，给所有参数一次重试机会） */
    public void clearBadParams(String sn) {
        if (sn != null) {
            badParamNames.remove(sn);
        }
    }

    /** 过滤设备不认的参数名（过期的自动剔除放行） */
    public java.util.Set<String> badParamsOf(String sn) {
        if (sn == null) {
            return java.util.Set.of();
        }
        java.util.Map<String, Long> m = badParamNames.get(sn);
        if (m == null || m.isEmpty()) {
            return java.util.Set.of();
        }
        long now = System.currentTimeMillis();
        m.entrySet().removeIf(e -> e.getValue() == null || e.getValue() <= now);
        return m.isEmpty() ? java.util.Set.of() : java.util.Set.copyOf(m.keySet());
    }

    /**
     * 业务域是否还是"空壳"：业务根下有叶子但没有任何真实观测过（ts&gt;0）的值。
     * true = 只有结构没值，不能算采集完整。
     */
    public boolean hasBizShell(Map<String, CpeParam> stored) {
        if (stored == null || stored.isEmpty()) {
            return true;
        }
        DeviceData data = new DeviceData();
        data.loadAll(stored);
        String root = BusinessPaths.detectRoot(data, props.getDefaultRootNode());
        int totalBiz = 0;
        int valuedBiz = 0;
        for (String br : BusinessPaths.dataBusinessRoots(root)) {
            for (String p : data.leaves(br)) {
                if (BusinessPaths.isNoiseSubtree(p)) {
                    continue;
                }
                totalBiz++;
                CpeParam v = stored.get(p);
                if (v == null || v.value() == null || v.ts() == 0) {
                    continue;
                }
                valuedBiz++;
            }
        }
        return totalBiz == 0 || valuedBiz == 0;
    }

    /** 参数树缺私有节点时自动排全树探测 */
    private void maybeProbeTree(String sn, int paramCount) {
        if (ispProbeDone.contains(sn)) {
            return;
        }
        ispProbeDone.add(sn);
        if (paramCount >= FULL_TREE_MIN_PARAMS) {
            Logs.info(Logs.Module.CPE_PUSH, "参数树已采全且无私有节点，不再探测", "sn", sn, "参数数", paramCount);
            return;
        }
        if (store.countActiveTasks(sn, "AdaptProbe") > 0) {
            return;
        }
        store.insertTask(sn, "AdaptProbe", Map.of(), "system-isp-detect");
        Logs.info(Logs.Module.CPE_PUSH, "参数树不完整，自动排全树探测", "sn", sn,
                "参数数", paramCount, "任务类型", "AdaptProbe");
    }

    /** 按设备身份匹配模板并挂到会话 */
    public void attachModel(CwmpSession s) {
        try {
            String brand = normalizeBrand(s.getManufacturer());
            String model = str(s.getProductClass());
            String version = str(s.getSoftwareVersion());
            Map<String, Object> device = store.findDevice(s.getSn());
            String isp = str(device.get("isp"));
            if (isp == null || isp.isBlank()) {
                String detected = detectIspFromPaths(s.getSn(), s.getData().all().keySet());
                if (detected == null) {
                    detected = detectIsp(s.getSn());
                }
                isp = detected == null ? "" : detected;
            }
            Map<String, Object> row = null;
            if (!isp.isBlank()) {
                for (String ispCode : IspVariant.candidateCodes(isp)) {
                    row = store.findModelExact(brand, model, version, ispCode);
                    if (row != null) {
                        break;
                    }
                }
                if (row == null) {
                    for (String ispCode : IspVariant.candidateCodes(isp)) {
                        row = store.findModelLoose(brand, model, ispCode);
                        if (row != null) {
                            break;
                        }
                    }
                }
            }
            boolean ispAgnostic = false;
            if (row == null) {
                // isp 未识别，或库内模板的 isp 口径与识别结果不一致：按品牌+型号兜底（不校验运营商），
                // 否则库里有同型号模板也永远"机型模板=无"
                row = store.findModelAnyIsp(brand, model, version);
                ispAgnostic = row != null;
            }
            if (row == null) {
                Logs.warn(Logs.Module.CPE_PUSH, "机型模板未匹配到（库内共 " + store.countModels() + " 条）",
                        "sn", s.getSn(), "品牌", brand, "型号", model, "版本", version,
                        "运营商", isp.isBlank() ? "未识别" : isp);
                probeInSession(s);
                return;
            }
            if (ispAgnostic) {
                Logs.info(Logs.Module.CPE_PUSH, "机型模板兜底匹配（未校验运营商）", "sn", s.getSn(),
                        "模板", row.get("id"), "模板运营商", row.get("isp"),
                        "设备运营商", isp.isBlank() ? "未识别" : isp);
            }
            s.setModelRow(row);
            s.setModelParams(store.loadModelParams(((Number) row.get("id")).longValue()));
            probeInSession(s);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "机型模板匹配异常", "sn", s.getSn(), "原因", e.toString());
        }
    }

    /** 适配入库：把设备参数树存为模板 */
    public long saveTemplate(String sn, Map<String, Object> declared, Map<String, Object> detected) {
        return saveTemplate(sn, declared, detected, null);
    }

    /**
     * 适配入库（带会话参数合并）：设备参数树 + 活跃会话数据一起入库，
     * 避免刚探测完的参数还在会话内存里、落库丢一半。
     */
    public long saveTemplate(String sn, Map<String, Object> declared, Map<String, Object> detected,
                             Map<String, CpeParam> sessionParams) {
        Map<String, Object> device = store.findDevice(sn);
        // 申报 isp 优先，其次台账；都识别不出归 COMMON，避免 NULL isp 的模板永远匹配不上
        String rawIsp = declared == null ? null : str(declared.get("isp"));
        if (rawIsp == null || rawIsp.isBlank()) {
            rawIsp = str(device.get("isp"));
        }
        String isp = IspVariant.canonical(rawIsp);
        if (isp == null || isp.isBlank()) {
            isp = IspVariant.COMMON.code();
        }
        String brand = normalizeBrand(str(device.get("manufacturer")));
        String model = str(device.get("product_class"));
        String version = str(device.get("software_version"));
        String modelKey = CpeStore.buildModelKey(model, version);

        Map<String, CpeParam> params = new LinkedHashMap<>(store.loadParams(sn));
        if (sessionParams != null && !sessionParams.isEmpty()) {
            params.putAll(sessionParams);
        }
        Map<String, Object> capability = new LinkedHashMap<>();
        capability.put("modelKey", modelKey);
        capability.put("declared", declared);
        capability.put("detected", detected);
        capability.put("savedAt", System.currentTimeMillis());
        String capabilityJson;
        try {
            capabilityJson = JSON.writeValueAsString(capability);
        } catch (Exception e) {
            capabilityJson = "{}";
        }

        String rootNode = str(device.get("root_node"));
        if (rootNode == null || rootNode.isBlank()) {
            DeviceData dd = new DeviceData();
            dd.loadAll(params);
            rootNode = BusinessPaths.detectRoot(dd, props.getDefaultRootNode());
        }
        long id = store.saveModel(brand, model, version, isp, null,
                rootNode, capabilityJson, sn, params);
        // 适配状态与参数树都落在 SQLite 机型库，MySQL 台账只留 model_id 指针与设备事实字段
        store.updateDeviceColumns(sn, Map.of(
                "model_id", id, "isp", isp, "root_node", rootNode));
        // 入库即命中机型库，排队中的全树探测没有意义，自动撤销
        store.cancelQueuedTasksByType(sn, "AdaptProbe", "机型已适配入库，自动取消排队探测");
        Logs.info(Logs.Module.CPE_PUSH, "机型适配入库", "sn", sn,
                "modelKey", modelKey, "品牌", brand, "型号", model, "版本", version, "运营商", isp,
                "模板id", id, "参数数", params.size());
        return id;
    }

    /** sn → 机型适配状态 */
    public Map<String, Object> adaptStatus(List<String> sns) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (sns == null) {
            return out;
        }
        for (String sn : sns) {
            try {
                Map<String, Object> device = store.findDevice(sn);
                out.put(sn, statusOf(device, store));
            } catch (Exception e) {
                Map<String, Object> empty = new LinkedHashMap<>();
                empty.put("adapted", false);
                out.put(sn, empty);
            }
        }
        return out;
    }

    private Map<String, Object> statusOf(Map<String, Object> device, CpeStore store) {
        Map<String, Object> st = new LinkedHashMap<>();
        st.put("productClass", device.get("product_class"));
        st.put("isp", device.get("isp"));
        st.put("ispText", IspText.of(str(device.get("isp"))));
        // 适配状态与参数树全部落在 SQLite 机型库：能匹配到机型模板即已适配（与 attachModel 同口径），
        // MySQL 台账不保存适配状态，删库/重建 SQLite 后展示自动回落为未适配
        Map<String, Object> model = matchModel(
                normalizeBrand(str(device.get("manufacturer"))),
                str(device.get("product_class")),
                str(device.get("software_version")),
                str(device.get("isp")));
        st.put("adapted", model != null);
        if (model != null) {
            st.put("adaptedFrom", model.get("source_sn"));
            st.put("templateLibId", model.get("id"));
            st.put("configPath", model.get("root_node"));
            st.put("capabilityText", capabilityText(model.get("capability_json")));
        } else {
            st.put("adaptedFrom", null);
            st.put("templateLibId", null);
            st.put("configPath", device.get("root_node"));
            st.put("capabilityText", null);
        }
        return st;
    }

    /** 机型库匹配（与 attachModel 同口径）：精确（品牌+型号+版本+运营商）→ 宽松（不比版本）→ 不限运营商兜底 */
    private Map<String, Object> matchModel(String brand, String model, String version, String isp) {
        try {
            if (isp != null && !isp.isBlank()) {
                for (String ispCode : IspVariant.candidateCodes(isp)) {
                    Map<String, Object> row = store.findModelExact(brand, model, version, ispCode);
                    if (row != null) {
                        return row;
                    }
                }
                for (String ispCode : IspVariant.candidateCodes(isp)) {
                    Map<String, Object> row = store.findModelLoose(brand, model, ispCode);
                    if (row != null) {
                        return row;
                    }
                }
            }
            return store.findModelAnyIsp(brand, model, version);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "机型库匹配异常，按未适配展示",
                    "productClass", model, "原因", e.toString());
            return null;
        }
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

    /** 运营商编码 → 文案 */
    public static final class IspText {
        private IspText() {
        }

        public static String of(String isp) {
            return IspVariant.text(isp);
        }
    }
}
