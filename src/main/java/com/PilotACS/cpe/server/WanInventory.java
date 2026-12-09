package com.PilotACS.cpe.server;

import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.model.RpcRequest;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 只有同一会话的 WAN 回参与实例枚举一致时，才能从缓存移除缺失的实例。 */
final class WanInventory {
    static final String PURPOSE = "wan-inventory";

    private static final Pattern SCOPE = Pattern.compile(
            "InternetGatewayDevice\\.WANDevice\\.[1-9][0-9]*\\.WANConnectionDevice\\.");
    private static final Pattern INSTANCE = Pattern.compile(
            "([1-9][0-9]*\\.WAN(?:IP|PPP)Connection\\.)([1-9][0-9]{0,8}\\.)");
    private static final Pattern INSTANCE_NUMBER = Pattern.compile("[1-9][0-9]{0,8}\\.");

    private WanInventory() {
    }

    static List<RpcRequest> confirmations(DeviceData data, List<String> requested, Set<String> returned, String key) {
        if (requested == null || requested.size() != 1 || !SCOPE.matcher(requested.getFirst()).matches()
                || returned.isEmpty()) {
            return List.of();
        }
        String scope = requested.getFirst();
        Map<String, Set<String>> freshByTable = new LinkedHashMap<>();
        Set<String> freshConnectionDevices = new LinkedHashSet<>();
        boolean inScope = false;
        for (String path : returned) {
            if (!path.startsWith(scope)) {
                continue;
            }
            inScope = true;
            String relative = path.substring(scope.length());
            int separator = relative.indexOf('.');
            if (separator > 0 && INSTANCE_NUMBER.matcher(relative.substring(0, separator + 1)).matches()) {
                freshConnectionDevices.add(scope + relative.substring(0, separator + 1));
            }
            var match = INSTANCE.matcher(path).region(scope.length(), path.length());
            if (match.lookingAt()) {
                String table = scope + match.group(1);
                freshByTable.computeIfAbsent(table, ignored -> new LinkedHashSet<>()).add(table + match.group(2));
            }
        }
        if (!inScope) {
            // GPV 在请求前缀下没有任何回参，不能证明实例状态，也不能借确认流程把前缀记为完成。
            return List.of();
        }
        // 整张 IP/PPP 表或整个 WANConnectionDevice 消失时，返回路径中没有新表可供上面的循环发现。
        // 从已有缓存补出候选表，再用同会话 GPN 证明空表后才允许清理。
        for (String path : data.all().keySet()) {
            if (!path.startsWith(scope)) {
                continue;
            }
            var match = INSTANCE.matcher(path).region(scope.length(), path.length());
            if (match.lookingAt()) {
                String table = scope + match.group(1);
                freshByTable.computeIfAbsent(table, ignored -> new LinkedHashSet<>());
            }
        }
        List<RpcRequest> confirmations = new ArrayList<>();
        Set<String> absentConnectionDevices = new LinkedHashSet<>();
        freshByTable.forEach((table, fresh) -> {
            boolean stale = data.instances(table).stream().map(id -> table + id + ".")
                    .anyMatch(instance -> !fresh.contains(instance)
                            && (observed(data.get(instance + "ConnectionType"))
                                || observed(data.get(instance + "ConnectionStatus"))));
            if (stale) {
                String connectionDevice = table.substring(0, table.indexOf('.', scope.length()) + 1);
                if (!freshConnectionDevices.contains(connectionDevice)) {
                    absentConnectionDevices.add(connectionDevice);
                } else {
                    RpcRequest confirmation = RpcRequest.gpn(table, true, key);
                    confirmation.setExpectedWanInstances(Set.copyOf(fresh));
                    confirmation.setWanSourceName(scope);
                    confirmations.add(confirmation);
                }
            }
        });
        if (!absentConnectionDevices.isEmpty()) {
            // 已消失的父对象不可再查询其子表，应枚举仍有效的父表确认。
            RpcRequest confirmation = RpcRequest.gpn(scope, true, key);
            confirmation.setExpectedWanInstances(Set.copyOf(freshConnectionDevices));
            confirmation.setWanSourceName(scope);
            confirmations.add(confirmation);
        }
        return confirmations;
    }

    private static boolean observed(CpeParam param) {
        return param != null && param.ts() != CpeParam.TS_UNKNOWN && param.value() != null && !param.value().isBlank();
    }

    /** 核对结果：applied 表示两份清单一致并已按实例清理；removed 为本次移除的实例对象路径。 */
    record Result(boolean applied, String reason, Set<String> enumerated, List<String> removed) {
    }

    static Result reconcile(DeviceData data, RpcRequest request, List<CpeParam> results) {
        String table = request.getPath();
        Set<String> enumerated = new LinkedHashSet<>();
        for (CpeParam param : results) {
            String path = param.path();
            if (path == null || path.equals(table)) {
                // 部分固件在 NextLevel=true 回执中附带被查询对象自身，它不是实例，跳过即可。
                continue;
            }
            if (!param.object() || !path.startsWith(table)
                    || !INSTANCE_NUMBER.matcher(path).region(table.length(), path.length()).matches()) {
                return new Result(false, "枚举含非实例条目 " + path, enumerated, List.of());
            }
            if (!enumerated.add(path)) {
                return new Result(false, "枚举含重复实例 " + path, enumerated, List.of());
            }
        }
        if (!enumerated.equals(request.getExpectedWanInstances())) {
            return new Result(false, "与同会话 GPV 回参实例不一致", enumerated, List.of());
        }
        List<String> removed = new ArrayList<>();
        for (int id : data.instances(table)) {
            String instance = table + id + ".";
            if (!enumerated.contains(instance)) {
                data.removeSubtree(instance);
                removed.add(instance);
            }
        }
        return new Result(true, null, enumerated, removed);
    }
}
