package com.PilotACS.template.exec;

import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 同一 WANConnectionDevice 下同时存在以太网与 PON 链路对象时（如 Raisecom MSG2100E-UPON），按 WANAccessType 选生效的那一套。 */
class LinkConfigUplinkSelectionTest {

    private static final String WAN_DEV = "InternetGatewayDevice.WANDevice.1.";
    private static final String CD_PREFIX = WAN_DEV + "WANConnectionDevice.";

    private static void leaf(DeviceData d, String path, String value, String type) {
        d.put(new CpeParam(path, value, type, false, true, 1L));
    }

    /** 取自现场设备 001681S17513S0080 的参数树：CD.1 管理 VLAN 46，CD.2 上网 VLAN 41 */
    private static DeviceData raisecomTree(String accessType) {
        DeviceData d = new DeviceData();
        leaf(d, WAN_DEV + "WANCommonInterfaceConfig.WANAccessType", accessType, "string");
        String[][] cds = {{"1", "46", "7"}, {"2", "41", "1"}};
        for (String[] cd : cds) {
            String base = CD_PREFIX + cd[0] + ".";
            leaf(d, base + "WANEthernetLinkConfig.X_CT-COM_VLANIDMark", cd[1], "unsignedInt");
            leaf(d, base + "WANEthernetLinkConfig.X_CT-COM_Mode", "True", "bool");
            leaf(d, base + "WANEthernetLinkConfig.X_CT-COM_802-1pMark", cd[2], "unsignedInt");
            leaf(d, base + "X_CT-COM_WANGPONLinkConfig.VLANIDMark", cd[1], "unsignedInt");
            leaf(d, base + "X_CT-COM_WANGPONLinkConfig.Mode", "2", "unsignedInt");
            leaf(d, base + "X_CT-COM_WANGPONLinkConfig.802-1pMark", cd[2], "unsignedInt");
            leaf(d, base + "X_CT-COM_WANGPONLinkConfig.Enable", "", "string");
            leaf(d, base + "X_CT-COM_WANPONLinkConfig.Enable", "1", "boolean");
        }
        return d;
    }

    @Test
    void gponUplinkUsesGponLinkConfigEvenWithUppercaseName() {
        IntentDeliveryService.LinkConfigRef ref = IntentDeliveryService.findLinkConfigRef(
                raisecomTree("GPON"), CD_PREFIX, List.of(1, 2), true);
        assertEquals("X_CT-COM_WANGPONLinkConfig", ref.objName());
        assertEquals("VLANIDMark", ref.vlanLeaf());
        assertEquals("Mode", ref.modeLeaf());
        assertEquals("2", ref.taggedMode());
        assertNull(ref.enableLeaf(), "样本里 Enable 恒为空串的固件不应下发 Enable");
    }

    @Test
    void keepsEnableLeafWhenSampleReportsValue() {
        DeviceData d = raisecomTree("GPON");
        for (String cd : new String[]{"1", "2"}) {
            d.put(new CpeParam(CD_PREFIX + cd + ".X_CT-COM_WANGPONLinkConfig.Enable", "1", "boolean", false, true, 1L));
        }
        IntentDeliveryService.LinkConfigRef ref = IntentDeliveryService.findLinkConfigRef(d, CD_PREFIX, List.of(1, 2), true);
        assertEquals("Enable", ref.enableLeaf());
    }

    @Test
    void ethernetUplinkKeepsEthernetLinkConfig() {
        IntentDeliveryService.LinkConfigRef ref = IntentDeliveryService.findLinkConfigRef(
                raisecomTree("Ethernet"), CD_PREFIX, List.of(1, 2), true);
        assertEquals("WANEthernetLinkConfig", ref.objName());
        assertEquals("X_CT-COM_Mode", ref.modeLeaf());
        assertEquals("True", ref.taggedMode());
    }
}
