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
        for (String path : returned) {
            if (!path.startsWith(scope)) {
                continue;
            }
            var match = INSTANCE.matcher(path).region(scope.length(), path.length());
            if (match.lookingAt()) {
                String table = scope + match.group(1);
                freshByTable.computeIfAbsent(table, ignored -> new LinkedHashSet<>()).add(table + match.group(2));
            }
        }
        List<RpcRequest> confirmations = new ArrayList<>();
        freshByTable.forEach((table, fresh) -> {
            boolean stale = data.instances(table).stream().map(id -> table + id + ".")
                    .anyMatch(instance -> !fresh.contains(instance)
                            && (observed(data.get(instance + "ConnectionType"))
                                || observed(data.get(instance + "ConnectionStatus"))));
            if (stale) {
                RpcRequest confirmation = RpcRequest.gpn(table, true, key);
                confirmation.setExpectedWanInstances(Set.copyOf(fresh));
                confirmations.add(confirmation);
            }
        });
        return confirmations;
    }

    private static boolean observed(CpeParam param) {
        return param != null && param.ts() != CpeParam.TS_UNKNOWN && param.value() != null && !param.value().isBlank();
    }

    static void reconcile(DeviceData data, RpcRequest request, List<CpeParam> results) {
        String table = request.getPath();
        Set<String> enumerated = new LinkedHashSet<>();
        for (CpeParam param : results) {
            String path = param.path();
            if (!param.object() || !path.startsWith(table)
                    || !INSTANCE_NUMBER.matcher(path).region(table.length(), path.length()).matches()
                    || !enumerated.add(path)) {
                return;
            }
        }
        if (!enumerated.equals(request.getExpectedWanInstances())) {
            return;
        }
        for (int id : data.instances(table)) {
            String instance = table + id + ".";
            if (!enumerated.contains(instance)) {
                data.removeSubtree(instance);
            }
        }
    }
}
