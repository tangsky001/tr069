package com.PilotACS.template.exec;

import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IntentWanSafetyRegressionTest {

    @Test
    void rollbackDeleteAllowedOnlyForExactCreatedPaths() {
        Set<String> created = Set.of(
                "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.2.",
                "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.2.WANIPConnection.1."
        );
        assertTrue(IntentDeliveryService.isAllowedCreatedTarget(
                "DeleteObject",
                "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.2.WANIPConnection.1.",
                created));
        assertTrue(IntentDeliveryService.isAllowedCreatedTarget(
                "DeleteObject",
                "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.2",
                created));
        assertFalse(IntentDeliveryService.isAllowedCreatedTarget(
                "DeleteObject",
                "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.1.WANIPConnection.1.",
                created));
        assertTrue(IntentDeliveryService.isAllowedCreatedTarget(
                "SetParameterValues",
                "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.2.WANIPConnection.1.Enable",
                created));
    }

    @Test
    void preflightVerifiesEmptyOrphanWanWhenCompleteAndNotManagement() {
        String orphanBase = "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.2.WANIPConnection.1";
        String mgmtBase = "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.1.WANIPConnection.1";

        DeviceData live = new DeviceData();
        live.put(new CpeParam(orphanBase + ".ConnectionType", "IP_Routed", "xsd:string", false, true, 1L));
        live.put(new CpeParam(orphanBase + ".X_CT-COM_ServiceList", "", "xsd:string", false, true, 1L));
        live.put(new CpeParam(orphanBase + ".Name", "", "xsd:string", false, true, 1L));
        live.put(new CpeParam(orphanBase + ".Enable", "0", "xsd:boolean", false, true, 1L));
        live.put(new CpeParam(orphanBase + ".ConnectionStatus", "Unconfigured", "xsd:string", false, false, 1L));
        live.put(new CpeParam(orphanBase + ".ExternalIPAddress", "0.0.0.0", "xsd:string", false, false, 1L));

        live.put(new CpeParam(mgmtBase + ".ConnectionType", "IP_Routed", "xsd:string", false, true, 1L));
        live.put(new CpeParam(mgmtBase + ".X_CT-COM_ServiceList", "TR069", "xsd:string", false, true, 1L));
        live.put(new CpeParam(mgmtBase + ".ExternalIPAddress", "10.10.10.2", "xsd:string", false, false, 1L));

        Map<String, String> returned = new LinkedHashMap<>();
        returned.put(orphanBase + ".ConnectionType", "IP_Routed");
        returned.put(orphanBase + ".X_CT-COM_ServiceList", "");
        returned.put(orphanBase + ".ExternalIPAddress", "0.0.0.0");
        returned.put(mgmtBase + ".ConnectionType", "IP_Routed");
        returned.put(mgmtBase + ".X_CT-COM_ServiceList", "TR069");
        returned.put(mgmtBase + ".ExternalIPAddress", "10.10.10.2");

        Set<String> verifiedIncomplete = IntentDeliveryService.collectVerifiedWanInstances(
                returned, returned.keySet(), live, live, "10.10.10.2", false);
        assertFalse(verifiedIncomplete.contains(orphanBase), "预检不完整时不得把空壳实例判定为可清理");

        Set<String> verifiedComplete = IntentDeliveryService.collectVerifiedWanInstances(
                returned, returned.keySet(), live, live, "10.10.10.2", true);
        assertTrue(verifiedComplete.contains(orphanBase), "完整预检下确认非管理空壳实例应纳入可清理集合");

        IntentDeliveryService.WanPreflight pf = new IntentDeliveryService.WanPreflight(true, verifiedComplete, 1L);
        assertEquals(IntentDeliveryService.WanRole.NON_MANAGEMENT_VERIFIED,
                IntentDeliveryService.classifyWan(live, live, orphanBase, "10.10.10.2", pf));
        assertEquals(IntentDeliveryService.WanRole.MANAGEMENT,
                IntentDeliveryService.classifyWan(live, live, mgmtBase, "10.10.10.2", pf));
    }

    @Test
    void verifyFailureKeepsCreatedWanOnlyWhenLegacyWanAlreadyRemoved() {
        String created = "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.1.WANPPPConnection.1.";
        // NBELB1BEF969 / RCOM7006936A：存量 IP 连接已删，回读不一致时不得再删新建拨号连接
        assertTrue(IntentDeliveryService.keepCreatedWanOnVerifyFailure(true, created));
        // 存量连接未删（或只清理了空壳）：照旧回滚，避免残留孤儿连接
        assertFalse(IntentDeliveryService.keepCreatedWanOnVerifyFailure(false, created));
        // 没有新建连接（如只建了 WANConnectionDevice）：没有可保留的上网连接，照旧回滚
        assertFalse(IntentDeliveryService.keepCreatedWanOnVerifyFailure(true, null));
        assertFalse(IntentDeliveryService.keepCreatedWanOnVerifyFailure(true, " "));
    }
}
