package com.PilotACS.cpe.server;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.model.RpcRequest;
import com.PilotACS.cpe.model.TaskRun;
import com.PilotACS.cpe.redis.RedisSessionLifecycle;
import com.PilotACS.cpe.rpc.TaskPlanner;
import com.PilotACS.cpe.service.ModelProfileService;
import com.PilotACS.cpe.service.TaskWaitRegistry;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.session.SessionRegistry;
import com.PilotACS.cpe.store.CpeStore;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CwmpOnRpcRunningMismatchTest {

    private static final String MISMATCH_GPV_RESPONSE = """
            <?xml version="1.0" encoding="UTF-8"?>
            <soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/" xmlns:cwmp="urn:dslforum-org:cwmp-1-0">
              <soap:Header><cwmp:ID soap:mustUnderstand="1">999</cwmp:ID></soap:Header>
              <soap:Body><cwmp:GetParameterValuesResponse><ParameterList/></cwmp:GetParameterValuesResponse></soap:Body>
            </soap:Envelope>
            """;

    private static final class RecordingStore extends CpeStore {
        final List<String> updates = new ArrayList<>();

        RecordingStore() {
            super(null, null, null, null, null, null);
        }

        @Override
        public void updateTask(long id, String status, String faultCode, String faultString, String resultJson) {
            updates.add(id + ":" + status + ":" + faultCode);
        }

        @Override
        public List<Map<String, Object>> loadQueuedTasks(String sn) {
            return List.of();
        }
    }

    private static final class NoopLifecycle extends RedisSessionLifecycle {
        NoopLifecycle(CpeProperties props) {
            super(null, props);
        }

        @Override
        public void renew(CwmpSession session) {
        }

        @Override
        public void rpcIdle(CwmpSession s, long taskId) {
        }

        @Override
        public void remove(String sn, String sessionId) {
        }
    }

    @Test
    void deviceDataHandlesNullPathWithoutNpe() {
        DeviceData data = new DeviceData();
        assertFalse(data.has(null));
        assertNull(data.get(null));
        assertNull(data.value(null));
    }

    @Test
    void cookieBoundMismatchedResponseEndsSessionAndFailsWriteTaskImmediately() {
        CpeProperties props = new CpeProperties();
        SessionRegistry registry = new SessionRegistry();
        RecordingStore store = new RecordingStore();
        TaskWaitRegistry waitRegistry = new TaskWaitRegistry(registry);
        CwmpService svc = new CwmpService(
                null, null, new NoopLifecycle(props), null, null, waitRegistry, null,
                props, registry, store, null, null, null, null, null);

        CwmpSession s = registry.create("SN-MISMATCH-1").session();
        s.setState(CwmpSession.STATE_RPC_RUNNING);
        s.setRemoteAddr("10.0.0.10");
        s.setModelRow(Map.of("id", 1L));
        TaskRun cur = new TaskRun();
        cur.setTaskId(101L);
        cur.setType(TaskPlanner.TYPE_SPV);
        s.setCurrent(cur);
        RpcRequest inFlight = RpcRequest.spv(List.of(), "task-101");
        inFlight.setCwmpId("1");
        s.setPending(inFlight);

        CompletableFuture<Void> waiter = waitRegistry.register(101L);

        CwmpService.Reply reply = svc.processRequest(MISMATCH_GPV_RESPONSE, s.getSessionId(), "10.0.0.10");

        assertEquals(204, reply.httpStatus());
        assertTrue(s.isEnded(), "Cookie 绑定会话回 204 时必须立即结束会话");
        assertNull(s.getPending(), "结束会话后 pending 必须清零");
        assertNull(s.getCurrent(), "结束会话后 current 必须清零");
        assertTrue(waiter.isDone(), "写操作任务应立即唤醒等待方，避免转圈超时");
        assertEquals(List.of("101:fail:interrupted"), store.updates);
    }

    @Test
    void ipFallbackMismatchedResponseKeepsLegitimateSessionAlive() {
        CpeProperties props = new CpeProperties();
        SessionRegistry registry = new SessionRegistry();
        RecordingStore store = new RecordingStore();
        TaskWaitRegistry waitRegistry = new TaskWaitRegistry(registry);
        CwmpService svc = new CwmpService(
                null, null, new NoopLifecycle(props), null, null, waitRegistry, null,
                props, registry, store, null, null, null, null, null);

        CwmpSession s = registry.create("SN-NAT-1").session();
        s.setState(CwmpSession.STATE_RPC_RUNNING);
        s.setRemoteAddr("10.0.0.20");
        s.setModelRow(Map.of("id", 1L));
        TaskRun cur = new TaskRun();
        cur.setTaskId(202L);
        cur.setType(TaskPlanner.TYPE_SPV);
        s.setCurrent(cur);
        RpcRequest inFlight = RpcRequest.spv(List.of(), "task-202");
        inFlight.setCwmpId("1");
        s.setPending(inFlight);

        // 无 Cookie 走 IP 回落：模拟同 NAT 下另一台光猫串包
        CwmpService.Reply reply = svc.processRequest(MISMATCH_GPV_RESPONSE, null, "10.0.0.20");

        assertEquals(204, reply.httpStatus());
        assertFalse(s.isEnded(), "IP 回落串包不得误杀原在飞会话");
        assertSame(inFlight, s.getPending(), "原在飞 RPC 应保留");
        assertNotNull(s.getCurrent());
        assertTrue(store.updates.isEmpty(), "原任务不应被误判失败");
    }

    @Test
    void ipFallbackLeavesBlockedWriteQueuedEvenWhenSessionEnds() {
        CpeProperties props = new CpeProperties();
        SessionRegistry registry = new SessionRegistry();
        RecordingStore store = new RecordingStore();
        TaskWaitRegistry waitRegistry = new TaskWaitRegistry(registry);
        CwmpService svc = new CwmpService(
                null, null, new NoopLifecycle(props), null, null, waitRegistry, null,
                props, registry, store, null, null, null, null, null);

        CwmpSession s = registry.create("SN-IP-BLOCKED").session();
        s.setState(CwmpSession.STATE_INFORMED);
        s.setRemoteAddr("10.0.0.22");
        s.setModelRow(Map.of("id", 1L));
        TaskRun write = new TaskRun();
        write.setTaskId(203L);
        write.setType(TaskPlanner.TYPE_SPV);
        write.getSteps().add(new TaskRun.RpcStep(RpcRequest.spv(List.of(), "task-203"), "spv"));
        s.getQueue().add(write);

        CwmpService.Reply reply = svc.processRequest("", null, "10.0.0.22");

        assertEquals(204, reply.httpStatus());
        assertNull(s.getPending());
        assertNull(s.getCurrent());
        assertSame(write, s.getQueue().peek(), "未发出的写任务继续排队");
        props.setSessionTimeoutSeconds(-1);
        svc.endSessionBySn(s.getSn(), "测试空闲超时");
        assertTrue(s.isEnded());
        assertTrue(store.updates.isEmpty(), "会话结束时不得把未发送的写任务判成中断失败");
    }

    @Test
    void gpvResponseIgnoresNullAndBlankRequestNamesWithoutNpe() {
        CpeProperties props = new CpeProperties();
        SessionRegistry registry = new SessionRegistry();
        RecordingStore store = new RecordingStore();
        TaskWaitRegistry waitRegistry = new TaskWaitRegistry(registry);
        CwmpService svc = new CwmpService(
                null, null, new NoopLifecycle(props), null, null, waitRegistry, null,
                props, registry, store, null, null, null, null, null);

        CwmpSession s = registry.create("SN-GPV-NULL").session();
        s.setState(CwmpSession.STATE_RPC_RUNNING);
        s.setRemoteAddr("10.0.0.30");
        s.setModelRow(Map.of("id", 1L));
        TaskRun cur = new TaskRun();
        cur.setTaskId(303L);
        cur.setType(TaskPlanner.TYPE_GPV);
        s.setCurrent(cur);
        List<String> dirtyNames = new ArrayList<>();
        dirtyNames.add(null);
        dirtyNames.add("");
        dirtyNames.add("   ");
        dirtyNames.add("InternetGatewayDevice.DeviceInfo.SoftwareVersion");
        RpcRequest inFlight = RpcRequest.gpv(dirtyNames, "task-303");
        inFlight.setCwmpId("999");
        s.setPending(inFlight);

        CwmpService.Reply reply = svc.processRequest(MISMATCH_GPV_RESPONSE, s.getSessionId(), "10.0.0.30");

        assertEquals(204, reply.httpStatus());
        @SuppressWarnings("unchecked")
        java.util.Set<String> completed = (java.util.Set<String>) cur.getCollected().get("completedNames");
        assertTrue(completed.isEmpty(), "设备返回空列表时，不应将请求路径算作已完成");
    }

    @Test
    void collectBatchGpvBackoffsOmittedConcreteLeavesWhenBatchPartiallySucceeds() {
        CpeProperties props = new CpeProperties();
        SessionRegistry registry = new SessionRegistry();
        RecordingStore store = new RecordingStore();
        TaskWaitRegistry waitRegistry = new TaskWaitRegistry(registry);
        ModelProfileService modelProfile = new ModelProfileService(null, null, null, null, null);
        CwmpService svc = new CwmpService(
                null, null, new NoopLifecycle(props), null, null, waitRegistry, null,
                props, registry, store, null, null, modelProfile, null, null);

        CwmpSession s = registry.create("SN-GPV-BATCH").session();
        s.setState(CwmpSession.STATE_RPC_RUNNING);
        s.setRemoteAddr("10.0.0.31");
        s.setModelRow(Map.of("id", 1L));
        TaskRun cur = new TaskRun();
        cur.setTaskId(404L);
        cur.setType(TaskPlanner.TYPE_REFRESH_BIZ);
        s.setCurrent(cur);
        s.setPendingPurpose("collect");
        s.getData().loadAll(Map.of("InternetGatewayDevice.DeviceInfo.X_UNSUPPORTED_LEAF",
                new CpeParam("InternetGatewayDevice.DeviceInfo.X_UNSUPPORTED_LEAF", "历史值", "string", false, true, 1L)));
        RpcRequest inFlight = RpcRequest.gpv(List.of(
                "InternetGatewayDevice.DeviceInfo.SoftwareVersion",
                "InternetGatewayDevice.DeviceInfo.X_UNSUPPORTED_LEAF"
        ), "collect");
        inFlight.setCwmpId("777");
        s.setPending(inFlight);

        String partialGpvResp = """
                <?xml version="1.0" encoding="UTF-8"?>
                <soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/" xmlns:cwmp="urn:dslforum-org:cwmp-1-0">
                  <soap:Header><cwmp:ID soap:mustUnderstand="1">777</cwmp:ID></soap:Header>
                  <soap:Body>
                    <cwmp:GetParameterValuesResponse>
                      <ParameterList>
                        <ParameterValueStruct>
                          <Name>InternetGatewayDevice.DeviceInfo.SoftwareVersion</Name>
                          <Value>V1.0</Value>
                        </ParameterValueStruct>
                      </ParameterList>
                    </cwmp:GetParameterValuesResponse>
                  </soap:Body>
                </soap:Envelope>
                """;

        CwmpService.Reply reply = svc.processRequest(partialGpvResp, s.getSessionId(), "10.0.0.31");

        assertEquals(204, reply.httpStatus());
        assertTrue(modelProfile.badParamsOf("SN-GPV-BATCH")
                .contains("InternetGatewayDevice.DeviceInfo.X_UNSUPPORTED_LEAF"));
        assertFalse(modelProfile.badParamsOf("SN-GPV-BATCH")
                .contains("InternetGatewayDevice.DeviceInfo.SoftwareVersion"));
        assertEquals(Set.of("InternetGatewayDevice.DeviceInfo.SoftwareVersion"), cur.getCollected().get("completedNames"));
        assertEquals(Boolean.TRUE, cur.getCollected().get("partial"));
    }

    @Test
    void gpvResumeWithoutCheckpointRefetchesCachedLeavesAndSubtreePrefixes() {
        String root = "InternetGatewayDevice.";
        String cached = root + "DeviceInfo.SoftwareVersion";
        String prefix = root + "ManagementServer.";
        DeviceData data = new DeviceData();
        data.loadAll(Map.of(cached, new CpeParam(cached, "旧版本", "string", false, true, 1L)));
        Map<String, Object> row = Map.of("id", 99L, "type", TaskPlanner.TYPE_GPV,
                "exec_params_json", Map.of("names", List.of(cached, prefix), "resume", true));

        TaskRun resumed = new TaskPlanner(new CpeProperties()).build(row, data, root, Map.of());

        assertEquals(List.of(cached, prefix), resumed.getSteps().stream()
                .flatMap(step -> step.request().getNames().stream()).toList());
    }
}
