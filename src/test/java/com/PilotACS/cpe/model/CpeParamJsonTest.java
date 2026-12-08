package com.PilotACS.cpe.model;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/** 参数树 Redis 缓存按 JSON 往返：派生的 leaf 不得写出，存量缓存里的 leaf 字段也必须能读回。 */
class CpeParamJsonTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, CpeParam>> TREE = new TypeReference<>() { };

    @Test
    void roundTripKeepsParamsAndDoesNotWriteLeaf() throws Exception {
        Map<String, CpeParam> tree = new LinkedHashMap<>();
        tree.put("A.B", new CpeParam("A.B", "1", "xsd:string", false, true, 5L));
        tree.put("A.", new CpeParam("A.", null, null, true, false, 0L));

        String json = JSON.writeValueAsString(tree);

        assertFalse(json.contains("\"leaf\""), json);
        assertEquals(tree, JSON.readValue(json, TREE));
    }

    @Test
    void readsLegacyCacheThatContainsLeaf() throws Exception {
        String legacy = "{\"A.B\":{\"path\":\"A.B\",\"value\":\"1\",\"type\":\"xsd:string\","
                + "\"object\":false,\"writable\":true,\"ts\":5,\"leaf\":true}}";

        Map<String, CpeParam> tree = JSON.readValue(legacy, TREE);

        assertEquals(new CpeParam("A.B", "1", "xsd:string", false, true, 5L), tree.get("A.B"));
    }
}
