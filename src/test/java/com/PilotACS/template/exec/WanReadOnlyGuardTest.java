package com.PilotACS.template.exec;

import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 删旧 WAN 前的只读守卫：只有所有同类连接上都只读才判定新建写不进去。 */
class WanReadOnlyGuardTest {

    private static final String CD_PREFIX = "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.";

    private static void leaf(DeviceData d, int cd, String leaf, boolean writable) {
        d.put(new CpeParam(CD_PREFIX + cd + ".WANIPConnection.1." + leaf, "x", "string", false, writable, 1L));
    }

    @Test
    void allConnectionsReadOnlyBlocks() {
        DeviceData d = new DeviceData();
        for (int cd = 1; cd <= 5; cd++) {
            leaf(d, cd, "ConnectionType", false);
        }
        assertTrue(IntentDeliveryService.readOnlyOnAllConnections(d, CD_PREFIX, "WANIPConnection", "ConnectionType"));
    }

    @Test
    void lockedTr069ConnectionAloneDoesNotBlock() {
        DeviceData d = new DeviceData();
        leaf(d, 1, "ConnectionType", false);
        leaf(d, 2, "ConnectionType", true);
        assertFalse(IntentDeliveryService.readOnlyOnAllConnections(d, CD_PREFIX, "WANIPConnection", "ConnectionType"));
    }

    @Test
    void absentLeafDoesNotBlock() {
        DeviceData d = new DeviceData();
        leaf(d, 1, "Name", false);
        assertFalse(IntentDeliveryService.readOnlyOnAllConnections(d, CD_PREFIX, "WANIPConnection", "ConnectionType"));
        assertFalse(IntentDeliveryService.readOnlyOnAllConnections(d, CD_PREFIX, "WANPPPConnection", "Name"));
    }
}
