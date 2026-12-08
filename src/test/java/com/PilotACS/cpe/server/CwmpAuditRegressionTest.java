package com.PilotACS.cpe.server;

import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.model.TaskRun;
import com.PilotACS.cpe.rpc.TaskPlanner;
import com.PilotACS.cpe.service.BusinessSnapshotService;
import com.PilotACS.cpe.service.DispatchService;
import com.PilotACS.cpe.service.ModelProfileService;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CwmpAuditRegressionTest {

    @Test
    void concurrencyPropertiesAllowScalingDownAndClampOutOfRange() {
        assertEquals(128, CpeProperties.resolveDeliveryConcurrency(null, "test"));
        assertEquals(128, CpeProperties.resolveCrConcurrency(null, "test"));

        CpeProperties small = new CpeProperties();
        small.setDeliveryThreads(10);
        small.setCrThreads(16);
        assertEquals(10, CpeProperties.resolveDeliveryConcurrency(small, "test"));
        assertEquals(16, CpeProperties.resolveCrConcurrency(small, "test"));

        CpeProperties tooLow = new CpeProperties();
        tooLow.setDeliveryThreads(0);
        tooLow.setCrThreads(-5);
        assertEquals(1, CpeProperties.resolveDeliveryConcurrency(tooLow, "test"));
        assertEquals(1, CpeProperties.resolveCrConcurrency(tooLow, "test"));

        CpeProperties tooHigh = new CpeProperties();
        tooHigh.setDeliveryThreads(999);
        tooHigh.setCrThreads(999);
        assertEquals(512, CpeProperties.resolveDeliveryConcurrency(tooHigh, "test"));
        assertEquals(512, CpeProperties.resolveCrConcurrency(tooHigh, "test"));
    }

    @Test
    void normalizeValueForTypeHandlesBareAndPrefixedBooleanConsistently() {
        assertEquals("1", TaskPlanner.normalizeValueForType("true", "boolean"));
        assertEquals("1", TaskPlanner.normalizeValueForType(" TRUE ", "xsd:boolean"));
        assertEquals("0", TaskPlanner.normalizeValueForType("false", "boolean"));
        assertEquals("0", TaskPlanner.normalizeValueForType(" false ", "xsd:boolean"));
        assertEquals("1", TaskPlanner.normalizeValueForType(" 1 ", "boolean"));
        assertEquals("0", TaskPlanner.normalizeValueForType(" 0 ", "xsd:boolean"));
        assertNull(TaskPlanner.normalizeValueForType(null, "xsd:boolean"));
        assertEquals("true", TaskPlanner.normalizeValueForType("true", "xsd:string"));
    }

    @Test
    void isSafeWanLinkOrVlanObjectFiltersForbiddenSubtrees() {
        assertTrue(BusinessSnapshotService.isSafeWanLinkOrVlanObject("WANEthernetLinkConfig"));
        assertTrue(BusinessSnapshotService.isSafeWanLinkOrVlanObject("X_CT-COM_WANGponLinkConfig"));
        assertFalse(BusinessSnapshotService.isSafeWanLinkOrVlanObject("X_CT-COM_MulticastVlanConfig"));
        assertFalse(BusinessSnapshotService.isSafeWanLinkOrVlanObject("VoIPLinkConfig"));
        assertFalse(BusinessSnapshotService.isSafeWanLinkOrVlanObject("LANPortVlanConfig"));
        assertFalse(BusinessSnapshotService.isSafeWanLinkOrVlanObject("WANEthernetLinkConfig.1"));
    }

    @Test
    void adaptationResumeSkipsSubtreeThatTimedOut() {
        String sn = "SN-PROBE-TIMEOUT";
        String root = "InternetGatewayDevice.";
        String wlan = root + "LANDevice.1.WLANConfiguration.";
        String deviceInfo = root + "DeviceInfo.";
        DeviceData data = new DeviceData();
        data.putValue(wlan + "1.Enable", "1", "boolean", 1L);
        data.putValue(deviceInfo + "SoftwareVersion", "V1", "string", 1L);
        ModelProfileService profiles = new ModelProfileService(null, null, null, null, null);
        profiles.rememberTimedOutProbeSubtree(sn, wlan);
        Map<String, Object> row = Map.of("id", 99L, "type", TaskPlanner.TYPE_ADAPT_PROBE,
                "exec_params_json", Map.of("resume", true));

        TaskRun resumed = new TaskPlanner(new CpeProperties()).build(row, data, root, Map.of(), profiles.badParamsOf(sn));
        var names = resumed.getSteps().stream().flatMap(step -> step.request().getNames().stream()).toList();

        assertFalse(names.contains(wlan), "续跑不应重发导致空闲超时的子树");
        assertTrue(names.contains(deviceInfo), "其他子树应继续采集");
    }

    @Test
    void parseWifiInstanceAcceptsAutoAndRejectsInvalidWith400() {
        assertNull(DispatchService.parseWifiInstance(null));
        assertNull(DispatchService.parseWifiInstance(""));
        assertNull(DispatchService.parseWifiInstance("auto"));
        assertNull(DispatchService.parseWifiInstance(" AUTO "));
        assertEquals(2, DispatchService.parseWifiInstance("2"));
        assertEquals(5, DispatchService.parseWifiInstance(5));
        BusinessException badText = assertThrows(BusinessException.class,
                () -> DispatchService.parseWifiInstance("invalid"));
        assertEquals(400, badText.getCode());
        BusinessException nonPositive = assertThrows(BusinessException.class,
                () -> DispatchService.parseWifiInstance("0"));
        assertEquals(400, nonPositive.getCode());
    }
}
