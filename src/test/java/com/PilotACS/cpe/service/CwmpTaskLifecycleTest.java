package com.PilotACS.cpe.service;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.DeviceData;
import com.PilotACS.cpe.model.TaskRun;
import com.PilotACS.cpe.rpc.TaskPlanner;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.session.SessionRegistry;
import com.PilotACS.cpe.store.CpeStore;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class CwmpTaskLifecycleTest {
    @Test
    void rejectedWakeReplacementLeavesPreviousFutureRunnable() throws Exception {
        CpeProperties props = new CpeProperties();
        SessionRegistry registry = new SessionRegistry();
        ConnectionRequestService service = new ConnectionRequestService(props, registry, null);
        ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1));
        Field executor = ConnectionRequestService.class.getDeclaredField("wakeExecutor");
        executor.setAccessible(true);
        executor.set(service, worker);
        CountDownLatch unblock = new CountDownLatch(1);
        try {
            worker.submit(() -> { unblock.await(); return null; });
            CwmpSession session = registry.create("SN").session();
            session.setState(CwmpSession.STATE_INFORMED);
            String url = "http://192.0.2.1:7547/cr"; // No network call: the session is active.
            assertEquals(ConnectionRequestService.KickResult.ACCEPTED, service.kick("SN", url, null, null));
            Future<?> original = (Future<?>) worker.getQueue().peek();
            assertNotNull(original);
            assertEquals(ConnectionRequestService.KickResult.BUSY, service.kick("SN", url, null, null));
            assertFalse(original.isCancelled());
            unblock.countDown();
            original.get(5, TimeUnit.SECONDS);
        } finally {
            unblock.countDown();
            service.shutdown();
        }
    }

    @Test
    void cancelledTaskReturnsTerminalWithoutWaitingForTimeout() {
        Map<String, Object> cancelled = Map.of("status", "cancelled");
        CpeStore store = new CpeStore(null, null, null, null, null, null) {
            @Override public Map<String, Object> getTaskStatus(long id) { return cancelled; }
            @Override public Map<String, Object> getTask(long id) { return cancelled; }
        };
        TaskService service = new TaskService(store, null, null, null, null,
                new TaskWaitRegistry(new SessionRegistry()), new CpeProperties());
        var result = service.awaitTerminal(17L, Duration.ofSeconds(2));
        assertEquals(TaskService.WaitOutcome.TERMINAL, result.outcome());
        assertEquals(cancelled, result.task());
    }

    @Test
    void missingInitTaskReadbackDoesNotLeaveAnActiveRowOrBlockNextAttempt() {
        class InitStore extends CpeStore {
            private long inserted;
            private boolean active;
            private String status;
            InitStore() { super(null, null, null, null, null, null); }
            @Override public boolean isInitProvisioned(String sn, String sig) { return false; }
            @Override public int countActiveTasks(String sn, String type, String creator) { return active ? 1 : 0; }
            @Override public long insertTask(String sn, String type, Map<String, Object> params, String creator) {
                active = true;
                return ++inserted;
            }
            @Override public Map<String, Object> getTask(long id) { return id == 1 ? null : Map.of("id", id); }
            @Override public void updateTask(long id, String status, String code, String detail, String result) {
                assertEquals(1, id);
                this.status = status;
                active = false;
            }
        }
        CpeProperties props = new CpeProperties();
        InitStore store = new InitStore();
        TaskPlanner planner = new TaskPlanner(props) {
            @Override public TaskRun build(Map<String, Object> row, DeviceData data, String root,
                                           Map<String, CpeParam> modelParams) {
                TaskRun run = new TaskRun();
                run.setTaskId((long) row.get("id"));
                return run;
            }
        };
        InitProvisionService service = new InitProvisionService(store, props, planner);
        CwmpSession session = new CwmpSession("sid", "sn");
        service.provisionIfNeeded(session);
        assertEquals("fail", store.status);
        assertTrue(session.getQueue().isEmpty());
        service.provisionIfNeeded(session);
        assertEquals(List.of(2L), session.getQueue().stream().map(TaskRun::getTaskId).toList());
    }
}
