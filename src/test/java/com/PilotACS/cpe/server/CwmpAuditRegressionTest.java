package com.PilotACS.cpe.server;

import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.rpc.TaskPlanner;
import com.PilotACS.cpe.service.BusinessSnapshotService;
import com.PilotACS.cpe.service.DispatchService;
import org.junit.jupiter.api.Test;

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
