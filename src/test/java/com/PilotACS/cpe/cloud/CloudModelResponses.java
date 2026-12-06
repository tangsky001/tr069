package com.PilotACS.cpe.cloud;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;

final class CloudModelResponses {
    static final ObjectMapper JSON = new ObjectMapper();

    private CloudModelResponses() {
    }

    static ObjectNode foundBody(int count) {
        ObjectNode response = JSON.createObjectNode().put("code", 200);
        ObjectNode data = response.putObject("data").put("found", true).put("id", 7)
                .put("brand", "huawei").put("model", "HS8145V5").put("version", "V5R019C10S115").put("isp", "CT")
                .put("rootNode", "InternetGatewayDevice.").put("paramCount", count);
        data.put("capabilityJson", JSON.createObjectNode().put("modelKey", "HS8145V5_V5R019C10S115")
                .put("sn", "LEAK").toString());
        var params = data.putArray("params");
        String[] leaves = {"Enable", "Name", "ConnectionType", "X_CT-COM_ServiceList", "Username"};
        for (int i = 0; i < count; i++) {
            String leaf = leaves[i % leaves.length];
            String value = switch (leaf) {
                case "X_CT-COM_ServiceList" -> i < leaves.length ? "TR069" : "INTERNET";
                case "Username" -> "secret-account";
                default -> "1";
            };
            params.addObject().put("path", "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.1.WANIPConnection."
                            + (i / leaves.length + 1) + "." + leaf)
                    .put("value", value).put("valueType", "xsd:string").put("object", false).put("writable", true);
        }
        hash(data);
        return response;
    }

    static ObjectNode data(ObjectNode response) {
        return (ObjectNode) response.path("data");
    }

    // 这些测试树使用 ASCII 路径；按字符串排序即可得到独立的 UTF-8 规范顺序。
    static void hash(ObjectNode data) {
        TreeMap<String, String> lines = new TreeMap<>();
        for (var param : data.path("params")) {
            String path = param.path("path").asText();
            String safeValue = path.endsWith("ServiceList") && param.path("value").asText().equals("TR069") ? "TR069" : "";
            lines.put(path, path + "|xsd:string|0|1|" + safeValue + "\n");
        }
        data.put("treeHash", sha256(String.join("", lines.values())));
    }

    static String sha256(String lines) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(lines.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    static CloudModelSyncService.CloudHttp.Reply notFound() {
        return new CloudModelSyncService.CloudHttp.Reply(200, "{\"code\":200,\"data\":{\"found\":false}}");
    }
}
