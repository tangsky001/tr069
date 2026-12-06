package com.PilotACS.cpe.cloud;

import com.PilotACS.cpe.model.CpeParam;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 云端机型库响应解析（信任边界入口）：按《光猫参数树云端审核与同步契约》校验并二次脱敏，
 * 只产出已定型的 {@link CloudModel} / {@link CatalogPage}，内部逻辑不再接触原始 JSON。
 */
public final class CloudModelParser {

    public static final int MAX_PARAMS = 3000;
    private static final int MAX_PATH_LEN = 512;
    private static final int MAX_SAFE_VALUE_LEN = 128;
    private static final int MAX_CAPABILITY_LEN = 64 * 1024;
    private static final Set<String> ROOT_NODES = Set.of("InternetGatewayDevice.", "Device.");
    private static final List<String> DECLARED_KEYS = List.of("lanPorts", "lanSpeed", "wifiSpec", "sipCount");
    private static final List<String> DETECTED_COUNTS = List.of("lanPortCount", "lanSpeedMbps", "sipCount");
    private static final Pattern IPMODE_VALUE = Pattern.compile("(?i)^([123]|IPv4|IPv6|Both)$");
    private static final Pattern BAD_CHARS = Pattern.compile("[\\s\\p{Cntrl}]");
    private static final ObjectMapper JSON = new ObjectMapper();

    private CloudModelParser() {
    }

    /** 机型身份（品牌小写、运营商大写，空运营商归一为 COMMON） */
    public record ModelIdentity(String brand, String model, String version, String isp) {
        public static ModelIdentity of(String brand, String model, String version, String isp) {
            return new ModelIdentity(
                    brand == null ? "" : brand.trim().toLowerCase(Locale.ROOT),
                    model == null ? "" : model.trim(),
                    version == null ? "" : version.trim(),
                    isp == null || isp.isBlank() ? "COMMON" : isp.trim().toUpperCase(Locale.ROOT));
        }

        public boolean complete() {
            return !model.isEmpty() && !version.isEmpty();
        }

        public String cooldownKey() {
            return (brand + "|" + model + "|" + version + "|" + isp).toLowerCase(Locale.ROOT);
        }
    }

    /** 已校验的云端正式库机型参数树 */
    public record CloudModel(long id, String brand, String model, String version, String isp, String ispVersion,
                             String rootNode, String capabilityJson, String treeHash,
                             Map<String, CpeParam> params) {
    }

    public record CatalogItem(long id, String modelKey, String brand, String model, String version, String isp,
                              String rootNode, int paramCount, String treeHash, String approvedAt) {
    }

    public record CatalogPage(List<CatalogItem> records, long total, int page, int pageSize) {
    }

    /** 云端返回内容不符合契约（拒绝写入本地） */
    public static final class InvalidCloudDataException extends Exception {
        public InvalidCloudDataException(String msg) {
            super(msg);
        }
    }

    /** 解析 /api/model-lib/download 响应；未命中返回 null */
    public static CloudModel parseDownload(String body, ModelIdentity req) throws InvalidCloudDataException {
        JsonNode data = dataNode(body);
        if (!data.path("found").asBoolean(false)) {
            return null;
        }
        String model = text(data, "model");
        String version = text(data, "version");
        if (model == null || version == null) {
            throw new InvalidCloudDataException("云端记录缺少型号或固件版本");
        }
        if (!model.equalsIgnoreCase(req.model()) || !version.equalsIgnoreCase(req.version())) {
            throw new InvalidCloudDataException("云端返回机型与请求不一致：" + model + "_" + version);
        }
        String rootNode = text(data, "rootNode");
        if (rootNode == null) {
            rootNode = "InternetGatewayDevice.";
        }
        if (!ROOT_NODES.contains(rootNode)) {
            throw new InvalidCloudDataException("云端根节点非法：" + rootNode);
        }
        JsonNode params = data.path("params");
        if (!params.isArray() || params.isEmpty()) {
            throw new InvalidCloudDataException("云端参数树为空");
        }
        if (params.size() > MAX_PARAMS) {
            throw new InvalidCloudDataException("云端参数树超过 " + MAX_PARAMS + " 条");
        }
        Map<String, CpeParam> out = new LinkedHashMap<>();
        for (JsonNode p : params) {
            CpeParam param = parseParam(p, rootNode);
            out.putIfAbsent(param.path(), param);
        }
        JsonNode paramCount = data.path("paramCount");
        if (!paramCount.isIntegralNumber() || !paramCount.canConvertToInt()
                || paramCount.intValue() != params.size() || paramCount.intValue() != out.size()) {
            throw new InvalidCloudDataException("云端 paramCount 与参数条数不一致");
        }
        String treeHash = data.path("treeHash").textValue();
        if (treeHash == null || !treeHash.equals(treeHash(out))) {
            throw new InvalidCloudDataException("云端 treeHash 缺失或与参数树不一致");
        }
        String brand = text(data, "brand");
        String isp = text(data, "isp");
        return new CloudModel(data.path("id").asLong(0),
                brand == null ? "" : brand.toLowerCase(Locale.ROOT),
                model, version,
                isp == null ? "COMMON" : isp.toUpperCase(Locale.ROOT),
                limit(text(data, "ispVersion"), 64),
                rootNode,
                sanitizeCapability(text(data, "capabilityJson")),
                treeHash,
                out);
    }

    private static String treeHash(Map<String, CpeParam> params) {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
        params.values().stream().sorted((a, b) -> Arrays.compareUnsigned(
                        a.path().getBytes(StandardCharsets.UTF_8), b.path().getBytes(StandardCharsets.UTF_8)))
                .forEach(p -> {
                    String line = p.path() + "|" + (p.type() == null ? "" : p.type()) + "|"
                            + (p.object() ? "1" : "0") + "|" + (p.writable() ? "1" : "0") + "|"
                            + (p.value() == null ? "" : p.value()) + "\n";
                    digest.update(line.getBytes(StandardCharsets.UTF_8));
                });
        return HexFormat.of().formatHex(digest.digest());
    }

    /** 解析 /api/model-lib/catalog 响应（PageResult：records/total/page/pageSize） */
    public static CatalogPage parseCatalog(String body) throws InvalidCloudDataException {
        JsonNode data = dataNode(body);
        List<CatalogItem> items = new ArrayList<>();
        for (JsonNode r : data.path("records")) {
            if (!r.isObject()) {
                continue;
            }
            items.add(new CatalogItem(r.path("id").asLong(0), text(r, "modelKey"), text(r, "brand"),
                    text(r, "model"), text(r, "version"), text(r, "isp"), text(r, "rootNode"),
                    r.path("paramCount").asInt(0), text(r, "treeHash"), text(r, "approvedAt")));
        }
        return new CatalogPage(items, data.path("total").asLong(items.size()),
                data.path("page").asInt(1), data.path("pageSize").asInt(items.size()));
    }

    /** 契约第 2 节 value 白名单脱敏：仅保留 TR069 ServiceList 与 IPMode 枚举，其余一律置空 */
    public static String safeValue(String path, String value) {
        if (path == null || value == null || path.endsWith(".")) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int dot = path.lastIndexOf('.');
        String leaf = (dot < 0 ? path : path.substring(dot + 1)).toLowerCase(Locale.ROOT);
        if (leaf.contains("servicelist") && trimmed.toUpperCase(Locale.ROOT).contains("TR069")) {
            return limit(trimmed, MAX_SAFE_VALUE_LEN);
        }
        if (leaf.endsWith("ipmode") && IPMODE_VALUE.matcher(trimmed).matches()) {
            return trimmed;
        }
        return null;
    }

    private static CpeParam parseParam(JsonNode p, String rootNode) throws InvalidCloudDataException {
        if (!p.isObject()) {
            throw new InvalidCloudDataException("云端参数条目格式非法");
        }
        String path = p.path("path").isTextual() ? p.path("path").asText() : null;
        if (path == null || path.isEmpty() || path.codePointCount(0, path.length()) > MAX_PATH_LEN
                || path.codePoints().anyMatch(c -> Character.isWhitespace(c) || Character.isSpaceChar(c)
                        || Character.isISOControl(c) || c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)) {
            throw new InvalidCloudDataException("云端参数路径非法：" + limit(path, 80));
        }
        if (!path.startsWith(rootNode)) {
            throw new InvalidCloudDataException("云端参数路径不在根节点 " + rootNode + " 下：" + limit(path, 80));
        }
        JsonNode type = p.path("valueType");
        String valueType = type.textValue();
        if (valueType == null ? !type.isMissingNode() && !type.isNull()
                : valueType.length() > 64 || BAD_CHARS.matcher(valueType).find()) {
            throw new InvalidCloudDataException("云端参数类型非法：" + limit(path, 80));
        }
        boolean object = p.path("object").booleanValue();
        String value = object ? null : safeValue(path, p.path("value").textValue());
        return new CpeParam(path, value, valueType, object, p.path("writable").booleanValue(), CpeParam.TS_UNKNOWN);
    }

    /** capability_json 仅保留 modelKey/declared/detected/savedAt，杜绝 SN/MAC/账密落库 */
    private static String sanitizeCapability(String raw) {
        if (raw == null || raw.length() > MAX_CAPABILITY_LEN) {
            return null;
        }
        try {
            JsonNode node = JSON.readTree(raw);
            if (node == null || !node.isObject()) {
                return null;
            }
            ObjectNode clean = JSON.createObjectNode();
            JsonNode modelKey = node.path("modelKey");
            if (modelKey.isTextual()) {
                clean.set("modelKey", modelKey);
            }
            JsonNode declared = node.path("declared");
            if (declared.isObject()) {
                ObjectNode safe = clean.putObject("declared");
                for (String key : DECLARED_KEYS) {
                    JsonNode value = declared.path(key);
                    if (value.isTextual() || value.isIntegralNumber()) {
                        safe.set(key, value);
                    }
                }
            }
            JsonNode detected = node.path("detected");
            if (detected.isObject()) {
                ObjectNode safe = clean.putObject("detected");
                for (String key : DETECTED_COUNTS) {
                    JsonNode value = detected.path(key);
                    if (value.isIntegralNumber()) {
                        safe.set(key, value);
                    }
                }
                JsonNode speedAuto = detected.path("lanSpeedAuto");
                if (speedAuto.isBoolean()) {
                    safe.set("lanSpeedAuto", speedAuto);
                }
                JsonNode bands = detected.path("wifiBands");
                if (bands.isArray()) {
                    var safeBands = safe.putArray("wifiBands");
                    for (JsonNode band : bands) {
                        if (band.isTextual()) {
                            safeBands.add(band);
                        }
                    }
                }
            }
            JsonNode savedAt = node.path("savedAt");
            if (savedAt.isNumber() || savedAt.isTextual()) {
                clean.set("savedAt", savedAt);
            }
            return clean.toString();
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    private static JsonNode dataNode(String body) throws InvalidCloudDataException {
        JsonNode root;
        try {
            root = JSON.readTree(body == null ? "" : body);
        } catch (Exception e) {
            throw new InvalidCloudDataException("云端响应不是合法 JSON");
        }
        if (root == null || !root.isObject()) {
            throw new InvalidCloudDataException("云端响应格式非法");
        }
        int code = root.path("code").asInt(-1);
        if (code != 200) {
            throw new InvalidCloudDataException("云端返回错误：code=" + code + " " + limit(text(root, "message"), 120));
        }
        JsonNode data = root.path("data");
        if (!data.isObject()) {
            throw new InvalidCloudDataException("云端响应缺少 data");
        }
        return data;
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.path(field);
        if (!v.isValueNode() || v.isNull()) {
            return null;
        }
        String s = v.asText().trim();
        return s.isEmpty() ? null : s;
    }

    private static String limit(String s, int max) {
        return s == null || s.codePointCount(0, s.length()) <= max
                ? s : s.substring(0, s.offsetByCodePoints(0, max));
    }
}
