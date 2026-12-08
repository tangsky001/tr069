package com.PilotACS.cpe.session;

import org.junit.jupiter.api.Test;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SessionRegistryLockTest {
    @Test
    void hashCollisionsDoNotBlockOtherDevicesAndSameDeviceStaysSerialized() throws Exception {
        SessionRegistry registry = new SessionRegistry();
        assertEquals("Aa".hashCode(), "BB".hashCode());
        try (var executor = Executors.newSingleThreadExecutor()) {
            try (var held = registry.lockFor("Aa"); var nested = registry.lockFor("Aa")) {
                executor.submit(() -> {
                    try (var collision = registry.tryLockFor("BB", 0, TimeUnit.MILLISECONDS);
                         var sameDevice = registry.tryLockFor("Aa", 50, TimeUnit.MILLISECONDS)) {
                        assertNotNull(collision);
                        assertNull(sameDevice);
                    }
                    return null;
                }).get(5, TimeUnit.SECONDS);
            }
            executor.submit(() -> {
                try (var again = registry.tryLockFor("Aa", 0, TimeUnit.MILLISECONDS)) {
                    assertNotNull(again);
                }
                return null;
            }).get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void expiredOrExhaustedSessionDoesNotSuppressWakeButInFlightRpcDoes() {
        CwmpSession session = new SessionRegistry().create("SN").session();
        assertFalse(session.canAcceptTasks(60_000, 2));
        session.setState(CwmpSession.STATE_INFORMED);
        assertTrue(session.canAcceptTasks(60_000, 2));
        session.setLastActivity(System.currentTimeMillis() - 181_000);
        assertFalse(session.canAcceptTasks(60_000, 2));
        session.setTimeoutMs(1_800_000);
        assertTrue(session.canAcceptTasks(60_000, 2));
        session.setRpcCount(2);
        assertFalse(session.canAcceptTasks(60_000, 2));
        session.setPending(com.PilotACS.cpe.model.RpcRequest.gpv(java.util.List.of("Device.X"), "2"));
        assertTrue(session.canAcceptTasks(60_000, 2));
        session.setEnded(true);
        assertFalse(session.canAcceptTasks(60_000, 2));
    }
}
