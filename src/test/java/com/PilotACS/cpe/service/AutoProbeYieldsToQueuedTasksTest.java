package com.PilotACS.cpe.service;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.rpc.TaskPlanner;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.store.CpeStore;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 后台自动探测只在设备空闲时插入：有人工排队任务时不得排到队首挡住下发。 */
class AutoProbeYieldsToQueuedTasksTest {

    private static final String SN = "SKYWA874C621";

    private static CpeStore store(int activeTasks) {
        return new CpeStore(null, null, null, null, null, null) {
            @Override public Map<String, CpeParam> loadParams(String sn) { return Map.of(); }
            @Override public int countActiveTasks(String sn) { return activeTasks; }
        };
    }

    private static ModelProfileService service(CpeStore store) {
        CpeProperties props = new CpeProperties();
        return new ModelProfileService(store, null, props, new TaskPlanner(props), null);
    }

    @Test
    void skipsAutoProbeWhenDeviceHasQueuedTasks() {
        CwmpSession s = new CwmpSession("sid", SN);
        service(store(1)).probeInSession(s);
        assertTrue(s.getQueue().isEmpty(), "有排队的人工任务时不应插入后台自动探测");
    }

    @Test
    void stillProbesIncompleteTreeWhenDeviceIsIdle() {
        CwmpSession s = new CwmpSession("sid", SN);
        service(store(0)).probeInSession(s);
        assertEquals(1, s.getQueue().size());
        assertEquals(TaskPlanner.TYPE_ADAPT_PROBE, s.getQueue().peekFirst().getType());
    }
}
