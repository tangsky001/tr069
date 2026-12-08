/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.rpc;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.model.RpcRequest;
import com.PilotACS.cpe.model.TaskRun;
import com.PilotACS.cpe.service.BusinessPaths;
import com.PilotACS.cpe.soap.SoapBuilder;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.log.Logs;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 任务 → RPC 步骤展开器 */
@Component
@RequiredArgsConstructor
public class TaskPlanner {

    public static final String TYPE_GPV = "GetParameterValues";
    public static final String TYPE_GPN = "GetParameterNames";
    public static final String TYPE_SPV = "SetParameterValues";
    public static final String TYPE_ADD = "AddObject";
    public static final String TYPE_DEL = "DeleteObject";
    public static final String TYPE_REBOOT = "Reboot";
    public static final String TYPE_FACTORY_RESET = "FactoryReset";
    public static final String TYPE_DOWNLOAD = "Download";
    public static final String TYPE_METHODS = "GetRPCMethods";
    public static final String TYPE_CUSTOM = "Custom";
    /** 业务参数刷新 */
    public static final String TYPE_REFRESH_BIZ = "RefreshBusiness";
    /** 机型适配探测 */
    public static final String TYPE_ADAPT_PROBE = "AdaptProbe";

    /** 写操作类任务 */
    public static final java.util.Set<String> WRITE_TYPES = java.util.Set.of(
            TYPE_SPV, TYPE_REBOOT, TYPE_FACTORY_RESET, TYPE_DOWNLOAD, TYPE_ADD, TYPE_DEL, TYPE_CUSTOM);

    private static final ObjectMapper JSON = new ObjectMapper();

    private final CpeProperties props;

    @SuppressWarnings("unchecked")
    public TaskRun build(Map<String, Object> taskRow, DeviceData data, String root,
                         Map<String, CpeParam> modelParams) {
        return build(taskRow, data, root, modelParams, java.util.Set.of());
    }

    @SuppressWarnings("unchecked")
    public TaskRun build(Map<String, Object> taskRow, DeviceData data, String root,
                         Map<String, CpeParam> modelParams, java.util.Set<String> badParams) {
        java.util.Set<String> bad = badParams == null ? java.util.Set.of() : badParams;
        TaskRun run = new TaskRun();
        run.setTaskId(((Number) taskRow.get("id")).longValue());
        Object no = taskRow.get("task_no");
        run.setTaskNo(no == null ? "" : String.valueOf(no));
        run.setType(String.valueOf(taskRow.get("type")));
        Object pj = taskRow.getOrDefault("exec_params_json", taskRow.get("params_json"));
        boolean payloadMissing = CpeStore.PAYLOAD_MISSING.equals(pj);
        if (!payloadMissing && pj instanceof String s && s.trim().startsWith("{")) {
            try {
                Map<String, Object> parsed = new LinkedHashMap<String, Object>(JSON.readValue(s, Map.class));
                parsed.remove("__summary");
                run.setParams(parsed);
            } catch (Exception ignore) {
                run.setParams(new LinkedHashMap<>());
            }
        } else if (pj instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>();
            m.forEach((k, v) -> {
                if (k != null && !"__summary".equals(String.valueOf(k))) {
                    copy.put(String.valueOf(k), v);
                }
            });
            run.setParams(copy);
        }
        String key = "task-" + run.getTaskId();
        Map<String, Object> params = run.getParams();
        if (payloadMissing && requiresPayload(run.getType())) {
            throw new IllegalStateException("任务执行载荷已过期或丢失，已中止下发，请重新发起");
        }
        switch (run.getType()) {
            case TYPE_GPV -> {
                List<String> names = strList(params.get("names"));
                if (names.isEmpty()) {
                    names = strList(params.get("paths"));
                }
                if (names.isEmpty()) {
                    names = strList(params.get("ParameterNames"));
                }
                if (names.isEmpty()) {
                    names = strList(params.get("parameterNames"));
                }
                if (names.isEmpty() && !Boolean.TRUE.equals(params.get("resume"))) {
                    throw new IllegalArgumentException("GetParameterValues 缺少目标参数路径列表");
                }
                if (Boolean.TRUE.equals(params.get("resume")) && !names.isEmpty()) {
                    java.util.Set<String> done = new java.util.HashSet<>(strList(params.get("completedNames")));
                    List<String> remaining = names.stream().filter(n -> {
                        if (n == null || n.isBlank()) {
                            return false;
                        }
                        if (!done.isEmpty()) {
                            return !done.contains(n);
                        }
                        return !n.endsWith(".") && data.value(n) == null;
                    }).toList();
                    Logs.info(Logs.Module.CPE_PUSH, "任务断点续跑", "任务", run.getTaskId(),
                            "总数", names.size(), "已采", names.size() - remaining.size(),
                            "待采", remaining.size());
                    names = new ArrayList<>(remaining);
                }
                if (Boolean.TRUE.equals(params.get("perPrefix")) || names.stream().anyMatch(n -> n != null && n.endsWith("."))) {
                    // 部分路径 GPV 按单子树拆步，防止多个大子树拼单包触发光猫 9004 Resources exceeded 或超 Netty 1MB 上限
                    List<String> leafBuf = new ArrayList<>();
                    for (String n : names) {
                        if (n != null && n.endsWith(".")) {
                            if (!leafBuf.isEmpty()) {
                                appendGpv(run, leafBuf, "collect");
                                leafBuf = new ArrayList<>();
                            }
                            run.getSteps().add(new TaskRun.RpcStep(RpcRequest.gpv(List.of(n), key), "collect"));
                        } else if (n != null && !n.isBlank()) {
                            leafBuf.add(n);
                        }
                    }
                    if (!leafBuf.isEmpty()) {
                        appendGpv(run, leafBuf, "collect");
                    }
                } else {
                    appendGpv(run, names, "collect");
                }
            }
            case TYPE_GPN -> {
                String path = str(params.get("path"));
                if (path == null || path.isBlank()) {
                    path = str(params.get("ParameterPath"));
                }
                if (path == null || path.isBlank()) {
                    path = str(params.get("parameterPath"));
                }
                if (path == null || path.isBlank()) {
                    path = root;
                }
                Object nl = params.get("nextLevel");
                if (nl == null) {
                    nl = params.get("NextLevel");
                }
                boolean nextLevel = Boolean.TRUE.equals(nl) || "1".equals(str(nl)) || "true".equalsIgnoreCase(str(nl));
                run.getSteps().add(new TaskRun.RpcStep(RpcRequest.gpn(path, nextLevel, key), "collect"));
            }
            case TYPE_SPV -> {
                boolean strictType = Boolean.TRUE.equals(params.get("strictType"));
                List<RpcRequest.NameValue> values = nameValues(params, data, modelParams);
                if (values.isEmpty()) {
                    throw new IllegalArgumentException("SetParameterValues 参数列表为空，拒绝空下发");
                }
                validateSpv(values, data, modelParams, strictType);
                run.getSteps().add(new TaskRun.RpcStep(RpcRequest.spv(values, key), "apply"));
                boolean readback = props.isSpvReadback() && !Boolean.FALSE.equals(params.get("readback"));
                if (readback) {
                    // 密码/密钥类参数按 TR-069 规范 GPV 必返空串，跳过回读避免误判偏差、抹空密码及泄露明文
                    List<String> verifyNames = values.stream()
                            .map(RpcRequest.NameValue::name)
                            .filter(n -> !CpeStore.isSecretLeaf(n))
                            .toList();
                    if (!verifyNames.isEmpty()) {
                        appendGpv(run, verifyNames, "verify");
                    }
                }
            }
            case TYPE_ADD -> {
                String path = str(params.get("path"));
                if (path == null || path.isBlank()) {
                    throw new IllegalArgumentException("AddObject 缺少目标对象路径");
                }
                RpcRequest r = RpcRequest.of(RpcRequest.Kind.ADD_OBJECT, key);
                r.setPath(path);
                run.getSteps().add(new TaskRun.RpcStep(r, "apply"));
            }
            case TYPE_DEL -> {
                String path = str(params.get("path"));
                if (path == null || path.isBlank()) {
                    throw new IllegalArgumentException("DeleteObject 缺少目标对象路径");
                }
                RpcRequest r = RpcRequest.of(RpcRequest.Kind.DELETE_OBJECT, key);
                r.setPath(path);
                run.getSteps().add(new TaskRun.RpcStep(r, "apply"));
            }
            case TYPE_REBOOT -> run.getSteps().add(new TaskRun.RpcStep(
                    RpcRequest.of(RpcRequest.Kind.REBOOT, key), "apply"));
            case TYPE_FACTORY_RESET -> run.getSteps().add(new TaskRun.RpcStep(
                    RpcRequest.of(RpcRequest.Kind.FACTORY_RESET, key), "apply"));
            case TYPE_DOWNLOAD -> {
                String url = str(params.get("url"));
                if (url == null || url.isBlank()) {
                    throw new IllegalArgumentException("Download 缺少下载 URL");
                }
                RpcRequest r = RpcRequest.download(key, str(params.get("fileType")), url,
                        str(params.get("fileName")), num(params.get("fileSize")));
                r.setUsername(str(params.get("username")));
                r.setPassword(str(params.get("password")));
                run.getSteps().add(new TaskRun.RpcStep(r, "apply"));
            }
            case TYPE_METHODS -> run.getSteps().add(new TaskRun.RpcStep(
                    RpcRequest.of(RpcRequest.Kind.GET_RPC_METHODS, key), "apply"));
            case TYPE_CUSTOM -> {
                String method = str(params.get("method"));
                Map<String, Object> args = castMap(params.get("args"));
                SoapBuilder.validateCustom(method, args);
                run.getSteps().add(new TaskRun.RpcStep(RpcRequest.custom(method, args, key), "apply"));
            }
            case TYPE_REFRESH_BIZ -> {
                if (Boolean.TRUE.equals(params.get("resume"))) {
                    appendGpv(run, uncollectedBizLeaves(data, root, bad), "collect");
                } else {
                    List<String> leaves = modelLeaves(modelParams, root, bad);
                    if (!leaves.isEmpty()) {
                        appendGpv(run, leaves, "collect");
                    } else {
                        for (String br : BusinessPaths.businessRoots(root)) {
                            run.getSteps().add(new TaskRun.RpcStep(RpcRequest.gpn(br, false, key), "scan"));
                        }
                    }
                }
            }
            case TYPE_ADAPT_PROBE -> {
                if (Boolean.TRUE.equals(params.get("forceRootProbe"))) {
                    // GPN 阶段中断续跑：强制从顶层 NextLevel=true 分域重新展开核心业务子树，绝不退化为仅采空叶
                    run.getSteps().add(new TaskRun.RpcStep(
                            RpcRequest.gpn(root, true, key), "probe-root"));
                } else if (Boolean.TRUE.equals(params.get("resume"))) {
                    // 断点续跑统一走细粒度核心业务子树 GPV（6~12 包），避免退回上千条逐叶 GPV 压垮中移 GS2101 等重参数树光猫
                    List<String> prefixes = com.PilotACS.cpe.service.ModelProfileService
                            .computeBizSubtreePrefixes(data, root, bad, true);
                    if (prefixes.isEmpty()) {
                        // 断连时尚无待补子树，退回顶层分层探测防止空 steps 直接判成功
                        run.getSteps().add(new TaskRun.RpcStep(
                                RpcRequest.gpn(root, true, key), "probe-root"));
                    } else {
                        Logs.info(Logs.Module.CPE_PUSH, "探测任务断点续跑（核心业务子树分批采集）", "任务", run.getTaskId(),
                                "子树数", prefixes.size());
                        appendSubtreeGpv(run, prefixes, "collect");
                    }
                } else if (Boolean.TRUE.equals(params.get("skipFullGpn"))) {
                    // 该设备已记录不支持全树单包 GPN，直接从顶层 NextLevel=true 分域下探
                    run.getSteps().add(new TaskRun.RpcStep(
                            RpcRequest.gpn(root, true, key), "probe-root"));
                } else {
                    // 优先单次全树 GPN 覆盖全部自定义/安全节点；若报 9002/9004 或断连，CwmpService 自动降级为分层拆包探测
                    run.getSteps().add(new TaskRun.RpcStep(
                            RpcRequest.gpn(root, false, key), "probe-full"));
                }
            }
            default -> {
                SoapBuilder.validateCustom(run.getType(), params);
                run.getSteps().add(new TaskRun.RpcStep(RpcRequest.custom(run.getType(), params, key), "apply"));
            }
        }
        return run;
    }

    /** 强依赖执行载荷的 RPC 类型（Redis/内存载荷过期丢失时必须 fail-closed，严禁回退空 {} 误报成功或重置续跑计数） */
    private static boolean requiresPayload(String type) {
        if (type == null) {
            return true;
        }
        return switch (type) {
            case TYPE_REBOOT, TYPE_FACTORY_RESET, TYPE_METHODS, TYPE_GPN -> false;
            default -> true;
        };
    }

    /** GPN 扫描完成后补 GPV 业务叶子 */
    public void appendBizGpv(TaskRun run, DeviceData data, String root) {
        List<String> leaves = new ArrayList<>();
        for (String br : BusinessPaths.businessRoots(root)) {
            leaves.addAll(data.leaves(br));
        }
        leaves.addAll(BusinessPaths.vendorWifiLeaves(data));
        leaves.addAll(BusinessPaths.blindWifiLeaves(data));
        appendGpv(run, leaves, "collect");
    }

    public void appendGpv(TaskRun run, List<String> names, String purpose) {
        List<String> valid = names == null ? List.of() : names.stream()
                .filter(n -> n != null && !n.isBlank()
                        && !"InternetGatewayDevice.".equals(n) && !"Device.".equals(n))
                .distinct()
                .toList();
        if (valid.isEmpty()) {
            return;
        }
        int batch = Math.max(1, props.getGpvBatchSize());
        for (int i = 0; i < valid.size(); i += batch) {
            run.getSteps().add(new TaskRun.RpcStep(
                    RpcRequest.gpv(new ArrayList<>(valid.subList(i, Math.min(i + batch, valid.size()))),
                            "task-" + run.getTaskId()), purpose));
        }
    }

    /** 按细粒度子树前缀追加部分路径 GPV（每个 '.' 前缀单独一包，防止 9004 过载或超 1MB 报文上限；具体叶子按批次打包） */
    public void appendSubtreeGpv(TaskRun run, List<String> names, String purpose) {
        if (names == null || names.isEmpty()) {
            return;
        }
        String key = "task-" + run.getTaskId();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        List<String> leafBuf = new ArrayList<>();
        for (String n : names) {
            if (n == null || n.isBlank() || "InternetGatewayDevice.".equals(n) || "Device.".equals(n)) {
                continue;
            }
            if (!seen.add(n)) {
                continue;
            }
            if (n.endsWith(".")) {
                if (!leafBuf.isEmpty()) {
                    appendGpv(run, leafBuf, purpose);
                    leafBuf = new ArrayList<>();
                }
                run.getSteps().add(new TaskRun.RpcStep(RpcRequest.gpv(List.of(n), key), purpose));
            } else {
                leafBuf.add(n);
            }
        }
        if (!leafBuf.isEmpty()) {
            appendGpv(run, leafBuf, purpose);
        }
    }

    /** 任务队列里是否还有某个用途的步骤 */
    public boolean hasRemainingPurpose(TaskRun run, String purpose) {
        return run.getSteps().stream().anyMatch(s -> s.purpose().equals(purpose));
    }

    /** 模板里业务域下的叶子路径（组装 GPV 用，剔除高频噪声子树与已知不支持参数） */
    private List<String> modelLeaves(Map<String, CpeParam> modelParams, String root, java.util.Set<String> bad) {
        List<String> out = new ArrayList<>();
        if (modelParams == null || modelParams.isEmpty()) {
            return out;
        }
        for (String br : BusinessPaths.businessRoots(root)) {
            for (String p : modelParams.keySet()) {
                if (p.startsWith(br) && !p.endsWith(".") && !BusinessPaths.isNoiseSubtree(p)
                        && (bad == null || !bad.contains(p))) {
                    out.add(p);
                }
            }
        }
        return out;
    }

    /** 业务域里还没取到值的叶子（严格剔除高频噪声子树与设备已拒绝/不认的参数，杜绝无限续跑死循环） */
    private List<String> uncollectedBizLeaves(DeviceData data, String root, java.util.Set<String> bad) {
        java.util.Set<String> badSet = bad == null ? java.util.Set.of() : bad;
        List<String> out = new ArrayList<>();
        for (String br : BusinessPaths.businessRoots(root)) {
            for (String p : data.leaves(br)) {
                if (data.value(p) == null && !BusinessPaths.isNoiseSubtree(p) && !badSet.contains(p)) {
                    out.add(p);
                }
            }
        }
        for (String p : BusinessPaths.vendorWifiLeaves(data)) {
            if (!badSet.contains(p)) {
                out.add(p);
            }
        }
        for (String p : BusinessPaths.blindWifiLeaves(data)) {
            if (data.value(p) == null && !badSet.contains(p)) {
                out.add(p);
            }
        }
        return out;
    }

    /** SPV 下发前置校验（strictType=true 时按调用方显式探测类型校验，避免换写法重试被存量树旧类型误杀） */
    private void validateSpv(List<RpcRequest.NameValue> values, DeviceData data,
                             Map<String, CpeParam> modelParams, boolean strictType) {
        for (RpcRequest.NameValue nv : values) {
            if (nv.name() == null || nv.name().isBlank()) {
                throw new IllegalArgumentException("参数名不能为空");
            }
            if (nv.name().endsWith(".")) {
                throw new IllegalArgumentException("参数路径是对象节点，不可直接赋值: " + nv.name());
            }
            CpeParam known = data.get(nv.name());
            if (known == null && modelParams != null) {
                known = modelParams.get(nv.name());
            }
            if (known == null) {
                if (strictType && nv.type() != null && !nv.type().isBlank()) {
                    String t = nv.type().contains(":") ? nv.type().substring(nv.type().indexOf(':') + 1) : nv.type();
                    checkValueType(nv, t);
                }
                continue;
            }
            if (known.object()) {
                throw new IllegalArgumentException("参数路径是对象节点，不可直接赋值: " + nv.name());
            }
            if (!known.writable()) {
                // 部分固件 GPN 误报 Writable=0 或历史 GPV 入库时 writable=0，仅打调试日志，交由光猫侧真实裁决（9008）
                Logs.debug(Logs.Module.CPE_PUSH, "参数库标记为只读，仍尝试下发交由设备裁决", "参数", nv.name());
            }
            String knownType = known.type();
            boolean knownGeneric = knownType == null || knownType.isBlank()
                    || "string".equalsIgnoreCase(knownType) || "xsd:string".equalsIgnoreCase(knownType);
            String checkType = (strictType || knownGeneric) && nv.type() != null && !nv.type().isBlank()
                    ? (nv.type().contains(":") ? nv.type().substring(nv.type().indexOf(':') + 1) : nv.type())
                    : knownType;
            checkValueType(nv, checkType);
        }
    }

    /** 已知参数的基础类型校验 */
    private void checkValueType(RpcRequest.NameValue nv, String type) {
        if (type == null || nv.value() == null || nv.value().isBlank()) {
            return;
        }
        String t = type.toLowerCase();
        String v = nv.value().trim();
        try {
            switch (t) {
                case "unsignedint" -> {
                    long n = Long.parseLong(v);
                    if (n < 0 || n > 0xFFFFFFFFL) {
                        throw new NumberFormatException();
                    }
                }
                case "int" -> Integer.parseInt(v);
                case "boolean" -> {
                    if (!v.equalsIgnoreCase("true") && !v.equalsIgnoreCase("false")
                            && !"0".equals(v) && !"1".equals(v)) {
                        throw new IllegalArgumentException();
                    }
                }
                default -> {
                }
            }
        } catch (IllegalArgumentException e) {
            String safeVal = CpeStore.isSecretLeaf(nv.name()) ? "******" : v;
            throw new IllegalArgumentException("参数类型不匹配(" + type + "): " + nv.name() + " = " + safeVal);
        }
    }

    @SuppressWarnings("unchecked")
    private List<RpcRequest.NameValue> nameValues(Map<String, Object> params, DeviceData data,
                                                  Map<String, CpeParam> modelParams) {
        boolean strictType = Boolean.TRUE.equals(params.get("strictType"));
        Object rawValues = params.getOrDefault("values", params.getOrDefault("items", List.of()));
        Map<String, RpcRequest.NameValue> dedup = new LinkedHashMap<>();
        if (rawValues instanceof Map<?, ?> map) {
            map.forEach((k, v) -> {
                String name = str(k);
                if (name != null && !name.isBlank()) {
                    String val = v == null ? "" : String.valueOf(v);
                    String resolvedType = resolveParamType(name, null, val, data, modelParams);
                    dedup.put(name, new RpcRequest.NameValue(name, normalizeValueForType(val, resolvedType), resolvedType));
                }
            });
            return new ArrayList<>(dedup.values());
        }
        if (!(rawValues instanceof List<?> rawList)) {
            return List.of();
        }
        for (Object elem : rawList) {
            if (!(elem instanceof Map<?, ?> rawIt)) {
                throw new IllegalArgumentException("参数列表元素格式错误，须为对象");
            }
            Map<String, Object> it = (Map<String, Object>) rawIt;
            String name = str(it.get("name"));
            if (name == null || name.isBlank()) {
                continue;
            }
            String val = it.get("value") == null ? "" : String.valueOf(it.get("value"));
            String explicitType = str(it.get("type"));
            if (strictType && explicitType != null && !explicitType.isBlank()) {
                dedup.put(name, new RpcRequest.NameValue(name, val, explicitType));
                continue;
            }
            String resolvedType = resolveParamType(name, explicitType, val, data, modelParams);
            dedup.put(name, new RpcRequest.NameValue(
                    name,
                    normalizeValueForType(val, resolvedType),
                    resolvedType));
        }
        return new ArrayList<>(dedup.values());
    }

    /** 优先采用参数树/机型模板中记录的真实 XSD 类型，修正泛化的 string 类型避免设备报 9006/9007 */
    private String resolveParamType(String path, String explicitType, String value,
                                    DeviceData data, Map<String, CpeParam> modelParams) {
        CpeParam known = data == null ? null : data.get(path);
        if ((known == null || known.type() == null || known.type().isBlank()) && modelParams != null) {
            known = modelParams.get(path);
        }
        boolean explicitNonString = explicitType != null && !explicitType.isBlank()
                && !"string".equalsIgnoreCase(explicitType)
                && !"xsd:string".equalsIgnoreCase(explicitType);
        if (known != null && known.type() != null && !known.type().isBlank()) {
            boolean knownGeneric = "string".equalsIgnoreCase(known.type())
                    || "xsd:string".equalsIgnoreCase(known.type());
            if (!knownGeneric || !explicitNonString) {
                return known.type();
            }
        }
        if (explicitNonString) {
            return explicitType;
        }
        return explicitType == null || explicitType.isBlank() ? "string" : explicitType;
    }

    public static String normalizeValueForType(String val, String type) {
        if (val == null || type == null) {
            return val;
        }
        String t = type.trim().toLowerCase(java.util.Locale.ROOT);
        if (t.endsWith("boolean")) {
            String v = val.trim();
            if ("true".equalsIgnoreCase(v) || "1".equals(v)) {
                return "1";
            }
            if ("false".equalsIgnoreCase(v) || "0".equals(v)) {
                return "0";
            }
        }
        return val;
    }

    @SuppressWarnings("unchecked")
    private List<String> strList(Object o) {
        if (o instanceof List<?> l) {
            return l.stream().map(x -> x == null ? "" : String.valueOf(x)).toList();
        }
        return List.of();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> castMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private String str(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private long num(Object o) {
        if (o instanceof Number n) {
            return n.longValue();
        }
        if (o instanceof String s && !s.isBlank()) {
            try {
                return (long) Double.parseDouble(s.trim());
            } catch (NumberFormatException ignore) {
            }
        }
        return 0;
    }
}
