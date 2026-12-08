package com.PilotACS.cpe.cloud;

import com.PilotACS.cpe.cloud.CloudModelParser.InvalidCloudDataException;
import com.PilotACS.cpe.cloud.CloudModelParser.ModelIdentity;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CloudModelParserTest {
    private static final ModelIdentity DEVICE = ModelIdentity.of("huawei", "HS8145V5", "V5R019C10S115", "CT");
    private static final String ROOT = "InternetGatewayDevice.";

    @Test
    void hashesUnicodeInUtf8OrderAndAllowsNullValueType() throws Exception {
        var response = CloudModelResponses.foundBody(0);
        var data = CloudModelResponses.data(response);
        var params = data.putArray("params");
        String supplementary = "🧪";
        String bmpPath = ROOT + "\uE000.";
        String longPath = ROOT + supplementary.repeat(512 - ROOT.length() - "ServiceList".length()) + "ServiceList";
        String longValue = "TR069" + supplementary.repeat(123);
        params.addObject().put("path", longPath).put("value", longValue + supplementary).putNull("valueType")
                .put("object", false).put("writable", true);
        params.addObject().put("path", bmpPath).putNull("value").put("valueType", "xsd:string")
                .put("object", true).put("writable", false);
        // U+E000 必须排在补充平面码点前（Java String 自然排序则相反）。
        String expected = CloudModelResponses.sha256(bmpPath + "|xsd:string|1|0|\n" + longPath + "||0|1|" + longValue + "\n");
        data.put("paramCount", 2).put("treeHash", expected);
        var parsed = CloudModelParser.parseDownload(response.toString(), DEVICE);
        assertEquals(expected, parsed.treeHash());
        assertEquals(longValue, parsed.params().get(longPath).value());
        assertNull(parsed.params().get(longPath).type());
        params.remove(0);
        params.addObject().put("path", longPath + supplementary);
        assertThrows(InvalidCloudDataException.class, () -> CloudModelParser.parseDownload(response.toString(), DEVICE));
    }

    @Test
    void capabilityKeepsOnlyAllowedTypedFieldsWithoutNestedObjects() throws Exception {
        var response = CloudModelResponses.foundBody(25);
        CloudModelResponses.data(response).put("capabilityJson", """
                {"modelKey":"MODEL","savedAt":1,"sn":"secret-1", "declared":{
                  "lanPorts":4,"lanSpeed":"1Gbps","wifiSpec":{"password":"secret-2"},"sipCount":"2",
                  "username":"secret-3"
                },"detected":{
                  "lanPortCount":4,"lanSpeedMbps":1000,"sipCount":2,"lanSpeedAuto":true,
                  "wifiBands":["2.4G",{"mac":"secret-4"},"5G",["secret-5"]],"serialNumber":"secret-6"
                }}
                """);
        var parsed = CloudModelParser.parseDownload(response.toString(), DEVICE);
        assertEquals(CloudModelResponses.JSON.readTree("""
                {"modelKey":"MODEL","savedAt":1,"declared":{"lanPorts":4,"lanSpeed":"1Gbps","sipCount":"2"},
                 "detected":{"lanPortCount":4,"lanSpeedMbps":1000,"sipCount":2,"lanSpeedAuto":true,"wifiBands":["2.4G","5G"]}}
                """), CloudModelResponses.JSON.readTree(parsed.capabilityJson()));
    }
}
