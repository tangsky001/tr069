package com.PilotACS.template.exec;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 回读校验的值等价规则：避免把固件受理后的厂商写法判为不一致，进而触发回滚删除新建 WAN。 */
class IntentVerifyEquivalenceTest {

    private static final String PPP_TYPE =
            "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.1.WANPPPConnection.1.ConnectionType";
    private static final String IP_TYPE =
            "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.1.WANIPConnection.2.ConnectionType";

    private static boolean same(String path, String actual, String expected) throws Exception {
        Method m = IntentDeliveryService.class.getDeclaredMethod("same", String.class, String.class, String.class);
        m.setAccessible(true);
        return (Boolean) m.invoke(null, path, actual, expected);
    }

    @Test
    void pppRoutedConnectionTypeAcceptsCmccFirmwareSpelling() throws Exception {
        // NBELB1BEF969 / RCOM7006936A：写入 IP_Routed，回读 PPPoE_Routed。
        assertTrue(same(PPP_TYPE, "PPPoE_Routed", "IP_Routed"));
        assertTrue(same(PPP_TYPE, "IP_Routed", "PPPoE_Routed"));
        assertTrue(same(PPP_TYPE, " pppoe_routed ", "IP_Routed"));
    }

    @Test
    void pppRoutedAndBridgedStayDifferent() throws Exception {
        assertFalse(same(PPP_TYPE, "PPPoE_Bridged", "IP_Routed"));
        assertFalse(same(PPP_TYPE, "PPPoE_Routed", "PPPoE_Bridged"));
        assertFalse(same(PPP_TYPE, "Unconfigured", "IP_Routed"));
    }

    @Test
    void ipConnectionDoesNotTreatPppoeRoutedAsIpRouted() throws Exception {
        assertFalse(same(IP_TYPE, "PPPoE_Routed", "IP_Routed"));
        assertTrue(same(IP_TYPE, "ip_routed", "IP_Routed"), "原有大小写不敏感比较不受影响");
    }
}
