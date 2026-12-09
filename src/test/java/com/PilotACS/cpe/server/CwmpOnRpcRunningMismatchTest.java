package com.PilotACS.cpe.server;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.model.RpcRequest;
import com.PilotACS.cpe.model.TaskRun;
import com.PilotACS.cpe.redis.DeviceInfoCache;
import com.PilotACS.cpe.redis.RedisSessionLifecycle;
import com.PilotACS.cpe.rpc.TaskPlanner;
import com.PilotACS.cpe.service.BusinessSnapshotService;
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
        final List<String> deletedPaths = new ArrayList<>();
        String snapshot;

        @Override
        public String findSnapshot(String sn) {
            return snapshot;
        }

        @Override
        public void saveSnapshot(String sn, String json) {
            snapshot = json;
        }

        @Override
        public void saveDeviceParams(String sn, Map<String, CpeParam> all, Set<String> dirty,
                                     boolean fullSync, Set<String> tombstones) {
            deletedPaths.addAll(tombstones);
        }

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
    void businessRefreshPrunesOnlyAbsentWanPathsAfterTwoAgreeingReads() {
        WanRefreshFixture fixture = new WanRefreshFixture();
        assertEquals(4, fixture.wanCount());

        assertEquals(200, fixture.readValues(1, 2, 30).httpStatus());
        assertEquals(4, fixture.wanCount(), "GPV 缺项不能直接清理缓存");
        assertTrue(fixture.store.deletedPaths.isEmpty());
        RpcRequest confirmation = fixture.session.getPending();
        assertEquals(RpcRequest.Kind.GPN, confirmation.getKind());
        assertEquals(WAN_TABLE, confirmation.getPath());
        assertTrue(confirmation.isNextLevel());

        assertEquals(204, fixture.readInstances(1, 2, 30).httpStatus());
        assertEquals(3, fixture.wanCount());
        Map<String, Object> saved = fixture.snapshots.readSnapshot(fixture.store.snapshot);
        assertNotNull(saved);
        assertEquals(3, ((List<?>) saved.get("wan")).size());
        assertFalse(fixture.session.getData().has(WAN_TABLE + "3.ConnectionStatus"));
        assertTrue(fixture.store.deletedPaths.contains(WAN_TABLE + "3.ConnectionStatus"));
        assertEquals("24:00:00:00:00:01", fixture.session.getData().value(WAN_TABLE + "2.MACAddress"));
        assertEquals("24:00:00:00:00:01", fixture.session.getData().value(WAN_TABLE + "30.MACAddress"));
        assertTrue(fixture.session.getData().has(WAN_TABLE + "1.ConnectionStatus"));
    }

    @Test
    void businessRefreshKeepsWanCacheWhenEitherReadOmitsAnInstance() {
        WanRefreshFixture partialValues = new WanRefreshFixture();
        assertEquals(200, partialValues.readValues(1, 2, 30).httpStatus());
        assertEquals(204, partialValues.readInstances(1, 2, 3, 30).httpStatus());
        assertEquals(4, partialValues.wanCount());
        assertTrue(partialValues.store.deletedPaths.isEmpty());

        WanRefreshFixture partialNames = new WanRefreshFixture();
        assertEquals(200, partialNames.readValues(1, 2, 30).httpStatus());
        assertEquals(204, partialNames.readInstances(1, 2).httpStatus());
        assertEquals(4, partialNames.wanCount());
        assertTrue(partialNames.store.deletedPaths.isEmpty());
    }

    @Test
    void businessRefreshKeepsWanCacheOnEmptyValuesOrRejectedConfirmation() {
        WanRefreshFixture empty = new WanRefreshFixture();
        assertEquals(204, empty.readValues().httpStatus());
        assertEquals(4, empty.wanCount());
        assertTrue(empty.store.deletedPaths.isEmpty());

        WanRefreshFixture rejected = new WanRefreshFixture();
        assertEquals(200, rejected.readValues(1, 2, 30).httpStatus());
        assertEquals(204, rejected.reply("""
                <soap:Fault><faultcode>Client</faultcode><faultstring>CWMP fault</faultstring>
                <detail><cwmp:Fault><FaultCode>9005</FaultCode><FaultString>Invalid parameter name</FaultString>
                </cwmp:Fault></detail></soap:Fault>
                """).httpStatus());
        assertEquals(4, rejected.wanCount());
        assertTrue(rejected.store.deletedPaths.isEmpty());
    }

    @Test
    void businessRefreshClearsEmptyIpTableOnlyAfterMatchingEnumeration() {
        WanRefreshFixture fixture = new WanRefreshFixture();
        String ppp = WAN_SCOPE + "1.WANPPPConnection.1.ConnectionStatus";
        fixture.session.getData().put(new CpeParam(ppp, "Connected", "string", false, true, 1L));
        assertEquals(200, fixture.reply("""
                <cwmp:GetParameterValuesResponse><ParameterList>
                <ParameterValueStruct><Name>%s</Name><Value>Connected</Value></ParameterValueStruct>
                </ParameterList></cwmp:GetParameterValuesResponse>
                """.formatted(ppp)).httpStatus());
        assertEquals(WAN_TABLE, fixture.session.getPending().getPath());
        assertEquals(5, fixture.wanCount());
        assertEquals(204, fixture.readInstances().httpStatus());
        assertEquals(1, fixture.wanCount());
        assertTrue(fixture.session.getData().has(ppp));
        assertTrue(fixture.store.deletedPaths.contains(WAN_TABLE + "3.ConnectionStatus"));
    }

    @Test
    void businessRefreshConfirmsMissingParentAtConnectionDeviceTable() {
        WanRefreshFixture fixture = new WanRefreshFixture();
        String removed = WAN_SCOPE + "2.WANIPConnection.1.ConnectionStatus";
        fixture.session.getData().put(new CpeParam(removed, "Connected", "string", false, true, 1L));
        assertEquals(200, fixture.readValues(1, 2, 3, 30).httpStatus());
        assertEquals(WAN_SCOPE, fixture.session.getPending().getPath());
        assertTrue(fixture.session.getData().has(removed));
        assertEquals(204, fixture.reply("""
                <cwmp:GetParameterNamesResponse><ParameterList>
                <ParameterInfoStruct><Name>%s1.</Name><Writable>1</Writable></ParameterInfoStruct>
                </ParameterList></cwmp:GetParameterNamesResponse>
                """.formatted(WAN_SCOPE)).httpStatus());
        assertEquals(4, fixture.wanCount());
        assertFalse(fixture.session.getData().has(removed));
        assertTrue(fixture.store.deletedPaths.contains(removed));
    }

    @Test
    void businessRefreshKeepsMissingParentWhenEnumerationDisagrees() {
        WanRefreshFixture fixture = new WanRefreshFixture();
        String removed = WAN_SCOPE + "2.WANIPConnection.1.ConnectionStatus";
        fixture.session.getData().put(new CpeParam(removed, "Connected", "string", false, true, 1L));
        assertEquals(200, fixture.readValues(1, 2, 3, 30).httpStatus());
        assertEquals(204, fixture.reply("""
                <cwmp:GetParameterNamesResponse><ParameterList>
                <ParameterInfoStruct><Name>%s1.</Name><Writable>1</Writable></ParameterInfoStruct>
                <ParameterInfoStruct><Name>%s2.</Name><Writable>1</Writable></ParameterInfoStruct>
                </ParameterList></cwmp:GetParameterNamesResponse>
                """.formatted(WAN_SCOPE, WAN_SCOPE)).httpStatus());
        assertEquals(5, fixture.wanCount());
        assertTrue(fixture.store.deletedPaths.isEmpty());
    }

    @Test
    void businessRefreshRepeatsGpvOnResumeWhileInventoryConfirmationIsPending() throws Exception {
        WanRefreshFixture fixture = new WanRefreshFixture();
        TaskRun run = fixture.session.getCurrent();
        run.setTaskId(123L);
        String xml = """
                <soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/" xmlns:cwmp="urn:dslforum-org:cwmp-1-0">
                <soap:Header><cwmp:ID>777</cwmp:ID></soap:Header>
                <soap:Body><cwmp:GetParameterValuesResponse><ParameterList>
                <ParameterValueStruct><Name>%s1.ConnectionStatus</Name><Value>Connected</Value></ParameterValueStruct>
                <ParameterValueStruct><Name>%s2.ConnectionStatus</Name><Value>Connected</Value></ParameterValueStruct>
                <ParameterValueStruct><Name>%s30.ConnectionStatus</Name><Value>Connected</Value></ParameterValueStruct>
                </ParameterList></cwmp:GetParameterValuesResponse></soap:Body></soap:Envelope>
                """.formatted(WAN_TABLE, WAN_TABLE, WAN_TABLE);
        var message = com.PilotACS.cpe.soap.SoapParser.parse(xml);
        var apply = CwmpService.class.getDeclaredMethod("applyResponse", CwmpSession.class,
                com.PilotACS.cpe.model.SoapMessage.class, boolean.class);
        apply.setAccessible(true);
        apply.invoke(fixture.service, fixture.session, message, true);
        assertEquals(1, run.getSteps().size());
        assertEquals(WanInventory.PURPOSE, run.getSteps().peek().purpose());
        assertEquals(Set.of(), run.getCollected().get("completedNames"));
        TaskRun resumed = new TaskPlanner(new CpeProperties()).build(
                Map.of("id", 123L, "type", TaskPlanner.TYPE_GPV, "exec_params_json",
                        Map.of("names", List.of(WAN_SCOPE), "resume", true,
                                "completedNames", run.getCollected().get("completedNames"))),
                fixture.session.getData(), "InternetGatewayDevice.", Map.of());
        assertFalse(resumed.finished());
        assertEquals(RpcRequest.Kind.GPV, resumed.peek().request().getKind());
        assertEquals(List.of(WAN_SCOPE), resumed.peek().request().getNames());
        assertTrue(fixture.session.getData().has(WAN_TABLE + "3.ConnectionStatus"));
    }

    @Test
    void businessRefreshMarksWanPrefixCompletedOnlyAfterAllConfirmationsFinish() throws Exception {
        WanRefreshFixture fixture = taskFixture();
        TaskRun run = fixture.session.getCurrent();
        String removed = WAN_SCOPE + "2.WANIPConnection.1.ConnectionStatus";
        fixture.session.getData().put(new CpeParam(removed, "Connected", "string", false, true, 1L));
        applyDirect(fixture, gpvBody(1, 2, 30));
        assertEquals(2, run.getSteps().stream().filter(step -> WanInventory.PURPOSE.equals(step.purpose())).count());

        RpcRequest first = dispatchNext(fixture);
        applyDirect(fixture, gpnBody(first.getExpectedWanInstances()));
        assertFalse(completedNames(run).contains(WAN_SCOPE), "仍有同源确认未执行时不得登记完成");

        RpcRequest second = dispatchNext(fixture);
        assertEquals(WanInventory.PURPOSE, fixture.session.getPendingPurpose());
        applyDirect(fixture, gpnBody(second.getExpectedWanInstances()));
        assertEquals(Set.of(WAN_SCOPE), completedNames(run));
        assertEquals(3, fixture.wanCount());
        assertFalse(fixture.session.getData().has(removed));
        assertFalse(fixture.session.getData().has(WAN_TABLE + "3.ConnectionStatus"));
    }

    @Test
    void businessRefreshMarksWanPrefixCompletedWhenConfirmationDisagreesOrIsRejected() throws Exception {
        WanRefreshFixture mismatch = taskFixture();
        applyDirect(mismatch, gpvBody(1, 2, 30));
        dispatchNext(mismatch);
        applyDirect(mismatch, gpnBody(List.of(WAN_TABLE + "1.", WAN_TABLE + "2.")));
        assertEquals(4, mismatch.wanCount());
        assertEquals(Set.of(WAN_SCOPE), completedNames(mismatch.session.getCurrent()));

        WanRefreshFixture rejected = taskFixture();
        applyDirect(rejected, gpvBody(1, 2, 30));
        dispatchNext(rejected);
        applyDirect(rejected, FAULT_9005);
        assertEquals(4, rejected.wanCount());
        assertEquals(Set.of(WAN_SCOPE), completedNames(rejected.session.getCurrent()));
    }

    @Test
    void businessRefreshIgnoresQueriedTableEchoedInEnumeration() {
        WanRefreshFixture fixture = new WanRefreshFixture();
        assertEquals(200, fixture.readValues(1, 2, 30).httpStatus());
        assertEquals(204, fixture.reply(gpnBody(List.of(WAN_TABLE, WAN_TABLE + "1.", WAN_TABLE + "2.",
                WAN_TABLE + "30."))).httpStatus());
        assertEquals(3, fixture.wanCount());
        assertTrue(fixture.store.deletedPaths.contains(WAN_TABLE + "3.ConnectionStatus"));
        assertTrue(fixture.session.getData().has(WAN_TABLE + "30.ConnectionStatus"));
    }

    private static final String FAULT_9005 = """
            <soap:Fault><faultcode>Client</faultcode><faultstring>CWMP fault</faultstring>
            <detail><cwmp:Fault><FaultCode>9005</FaultCode><FaultString>Invalid parameter name</FaultString>
            </cwmp:Fault></detail></soap:Fault>
            """;

    /** 持久化任务（taskId>0）且后面还有其他采集步骤，避免任务在确认后直接收口。 */
    private static WanRefreshFixture taskFixture() {
        WanRefreshFixture fixture = new WanRefreshFixture();
        fixture.session.getCurrent().setTaskId(123L);
        fixture.session.getCurrent().getSteps().addLast(new TaskRun.RpcStep(
                RpcRequest.gpv(List.of("InternetGatewayDevice.DeviceInfo."), ""), "collect"));
        return fixture;
    }

    @SuppressWarnings("unchecked")
    private static Set<String> completedNames(TaskRun run) {
        Object raw = run.getCollected().get("completedNames");
        return raw == null ? Set.of() : (Set<String>) raw;
    }

    private static RpcRequest dispatchNext(WanRefreshFixture fixture) {
        TaskRun run = fixture.session.getCurrent();
        TaskRun.RpcStep step = run.poll();
        RpcRequest next = step.request();
        next.setCwmpId("778-" + run.getSentSteps());
        fixture.session.setPending(next);
        fixture.session.setPendingPurpose(step.purpose());
        return next;
    }

    private static void applyDirect(WanRefreshFixture fixture, String rpc) throws Exception {
        String xml = """
                <soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/" xmlns:cwmp="urn:dslforum-org:cwmp-1-0">
                <soap:Header><cwmp:ID>%s</cwmp:ID></soap:Header>
                <soap:Body>%s</soap:Body></soap:Envelope>
                """.formatted(fixture.session.getPending().getCwmpId(), rpc);
        var apply = CwmpService.class.getDeclaredMethod("applyResponse", CwmpSession.class,
                com.PilotACS.cpe.model.SoapMessage.class, boolean.class);
        apply.setAccessible(true);
        apply.invoke(fixture.service, fixture.session, com.PilotACS.cpe.soap.SoapParser.parse(xml), true);
    }

    private static String gpvBody(int... ids) {
        StringBuilder items = new StringBuilder();
        for (int id : ids) {
            String instance = WAN_TABLE + id + ".";
            items.append("<ParameterValueStruct><Name>" + instance + "ConnectionStatus</Name>"
                    + "<Value>Connected</Value></ParameterValueStruct>"
                    + "<ParameterValueStruct><Name>" + instance + "MACAddress</Name>"
                    + "<Value>24:00:00:00:00:01</Value></ParameterValueStruct>");
        }
        return "<cwmp:GetParameterValuesResponse><ParameterList>" + items
                + "</ParameterList></cwmp:GetParameterValuesResponse>";
    }

    private static String gpnBody(java.util.Collection<String> objects) {
        StringBuilder items = new StringBuilder();
        for (String object : objects) {
            items.append("<ParameterInfoStruct><Name>" + object + "</Name><Writable>1</Writable></ParameterInfoStruct>");
        }
        return "<cwmp:GetParameterNamesResponse><ParameterList>" + items
                + "</ParameterList></cwmp:GetParameterNamesResponse>";
    }

    private static final String WAN_SCOPE = "InternetGatewayDevice.WANDevice.1.WANConnectionDevice.";
    private static final String WAN_TABLE = WAN_SCOPE + "1.WANIPConnection.";

    private static final class WanRefreshFixture {
        final RecordingStore store = new RecordingStore();
        final BusinessSnapshotService snapshots = new BusinessSnapshotService();
        final CwmpService service;
        final CwmpSession session;

        WanRefreshFixture() {
            CpeProperties props = new CpeProperties();
            SessionRegistry registry = new SessionRegistry();
            DeviceInfoCache infoCache = new DeviceInfoCache(null, props) {
                @Override
                public Map<String, Object> get(String sn) {
                    return Map.of("sn", sn);
                }
            };
            // tr069 开源版无 LicenseQuota，构造参数比 javaitms 少首位授权配额。
            service = new CwmpService(null, null, new NoopLifecycle(props), infoCache, null,
                    new TaskWaitRegistry(registry), null, props, registry, store, null, null,
                    new ModelProfileService(null, null, null, null, null), null, snapshots);
            session = registry.create("SN-WAN-REFRESH").session();
            session.setState(CwmpSession.STATE_RPC_RUNNING);
            session.setRemoteAddr("10.0.0.31");
            session.setModelRow(Map.of("id", 1L));
            TaskRun run = new TaskRun();
            run.setType(TaskPlanner.TYPE_GPV);
            run.getParams().put("bizRefresh", true);
            session.setCurrent(run);
            session.setPendingPurpose("collect");
            RpcRequest inFlight = RpcRequest.gpv(List.of(WAN_SCOPE), "");
            inFlight.setCwmpId("777");
            session.setPending(inFlight);
            for (int id : List.of(1, 2, 3, 30)) {
                String instance = WAN_TABLE + id + ".";
                session.getData().put(new CpeParam(instance + "ConnectionStatus", "Connected", "string", false, false, 1L));
                session.getData().put(new CpeParam(instance + "Name", id == 1 ? "TR069" : "WAN_45_DHCP", "string", false, true, 1L));
            }
        }

        int wanCount() {
            Map<String, Object> snapshot = snapshots.snapshot(Map.of("sn", session.getSn()), session.getData().all(), "success", null);
            return ((List<?>) snapshot.get("wan")).size();
        }

        CwmpService.Reply readValues(int... ids) {
            StringBuilder items = new StringBuilder();
            for (int id : ids) {
                String instance = WAN_TABLE + id + ".";
                items.append("<ParameterValueStruct><Name>" + instance + "ConnectionStatus</Name>"
                        + "<Value>Connected</Value></ParameterValueStruct>"
                        + "<ParameterValueStruct><Name>" + instance + "MACAddress</Name>"
                        + "<Value>24:00:00:00:00:01</Value></ParameterValueStruct>");
            }
            return reply("<cwmp:GetParameterValuesResponse><ParameterList>" + items
                    + "</ParameterList></cwmp:GetParameterValuesResponse>");
        }

        CwmpService.Reply readInstances(int... ids) {
            StringBuilder items = new StringBuilder();
            for (int id : ids) {
                items.append("<ParameterInfoStruct><Name>" + WAN_TABLE + id
                        + ".</Name><Writable>1</Writable></ParameterInfoStruct>");
            }
            return reply("<cwmp:GetParameterNamesResponse><ParameterList>" + items
                    + "</ParameterList></cwmp:GetParameterNamesResponse>");
        }

        CwmpService.Reply reply(String rpc) {
            String xml = """
                    <soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/" xmlns:cwmp="urn:dslforum-org:cwmp-1-0">
                    <soap:Header><cwmp:ID>%s</cwmp:ID></soap:Header>
                    <soap:Body>%s</soap:Body></soap:Envelope>
                    """.formatted(session.getPending().getCwmpId(), rpc);
            return service.processRequest(xml, session.getSessionId(), session.getRemoteAddr());
        }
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
