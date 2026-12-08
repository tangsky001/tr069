package com.PilotACS.cpe.redis;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.service.ConnectionRequestService.KickResult;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RedisTaskQueueConcurrencyTest {

    private static final class StubRedisTemplate extends StringRedisTemplate {
        final ConcurrentLinkedQueue<String> queue = new ConcurrentLinkedQueue<>();
        final AtomicInteger scriptExecutions = new AtomicInteger();
        boolean failStartupRecovery;

        @SuppressWarnings("unchecked")
        private final ListOperations<String, String> listOps = (ListOperations<String, String>) Proxy.newProxyInstance(
                ListOperations.class.getClassLoader(),
                new Class<?>[]{ListOperations.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "rightPopAndLeftPush" -> queue.poll();
                    case "size" -> (long) queue.size();
                    case "leftPush" -> {
                        queue.add(String.valueOf(args[1]));
                        yield (long) queue.size();
                    }
                    default -> null;
                });

        @SuppressWarnings("unchecked")
        private final HashOperations<String, Object, Object> hashOps = (HashOperations<String, Object, Object>) Proxy.newProxyInstance(
                HashOperations.class.getClassLoader(),
                new Class<?>[]{HashOperations.class},
                (proxy, method, args) -> null);

        @Override
        public ListOperations<String, String> opsForList() {
            return listOps;
        }

        @Override
        public <HK, HV> HashOperations<String, HK, HV> opsForHash() {
            @SuppressWarnings("unchecked")
            HashOperations<String, HK, HV> cast = (HashOperations<String, HK, HV>) hashOps;
            return cast;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            if (args.length == 4) {
                if (failStartupRecovery && "1".equals(args[3])) {
                    throw new DataAccessResourceFailureException("启动回收失败（测试）");
                }
                return (T) Long.valueOf(0L);
            }
            scriptExecutions.incrementAndGet();
            return (T) Long.valueOf(1L);
        }
    }

    @Test
    void drainDispatchesInParallelWithinBoundedPermits() {
        StubRedisTemplate template = new StubRedisTemplate();
        for (int i = 1; i <= 120; i++) {
            template.queue.add("{\"sn\":\"STRESS-" + i + "\",\"taskId\":" + i + ",\"retry\":0}");
        }

        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        AtomicInteger handled = new AtomicInteger();
        RedisTaskQueue queue = new RedisTaskQueue(template, new CpeProperties(), (sn, taskId) -> {
            int cur = inFlight.incrementAndGet();
            maxInFlight.accumulateAndGet(cur, Math::max);
            try {
                Thread.sleep(40);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                inFlight.decrementAndGet();
            }
            handled.incrementAndGet();
            return KickResult.ACCEPTED;
        });

        try {
            queue.drainSync();
            assertEquals(120, handled.get());
            assertTrue(maxInFlight.get() >= 8, "应并发派发而非单线程串行，实际最大并发=" + maxInFlight.get());
            assertTrue(maxInFlight.get() <= 64, "并发不应超过 64 信号量上限，实际最大并发=" + maxInFlight.get());
        } finally {
            queue.shutdown();
        }
    }

    @Test
    void startupRecoveryFailureDoesNotStopHealthyMainQueue() {
        StubRedisTemplate template = new StubRedisTemplate();
        template.failStartupRecovery = true;
        template.queue.add("{\"sn\":\"SN-RECOVER-FAIL\",\"taskId\":42,\"retry\":0}");
        AtomicInteger handled = new AtomicInteger();
        RedisTaskQueue queue = new RedisTaskQueue(template, new CpeProperties(), (sn, taskId) -> {
            handled.incrementAndGet();
            return KickResult.ACCEPTED;
        });
        try {
            queue.drainSync();
            assertEquals(1, handled.get());
            assertEquals(1, template.scriptExecutions.get(), "主队列任务仍应正常 ACK");
        } finally {
            queue.shutdown();
        }
    }

    @Test
    void drainRequeuesOnBusyAndPausesWave() {
        StubRedisTemplate template = new StubRedisTemplate();
        template.queue.add("{\"sn\":\"SN-BUSY-1\",\"taskId\":1,\"retry\":0}");

        RedisTaskQueue queue = new RedisTaskQueue(template, new CpeProperties(), (sn, taskId) -> KickResult.BUSY);
        try {
            queue.drainSync();
            assertEquals(1, template.scriptExecutions.get(), "BUSY 时应触发一次 REQUEUE 脚本");
        } finally {
            queue.shutdown();
        }
    }

    @Test
    void scheduledDrainReturnsImmediatelyWithoutBlockingSchedulerThread() throws Exception {
        StubRedisTemplate template = new StubRedisTemplate();
        template.queue.add("{\"sn\":\"SN-ASYNC-1\",\"taskId\":9,\"retry\":0}");
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);

        RedisTaskQueue queue = new RedisTaskQueue(template, new CpeProperties(), (sn, taskId) -> {
            started.countDown();
            try {
                release.await(2, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                done.countDown();
            }
            return KickResult.ACCEPTED;
        });
        try {
            long t0 = System.nanoTime();
            queue.drain();
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(elapsedMs < 200, "@Scheduled drain 必须立即异步返回，实际阻塞毫秒=" + elapsedMs);
            assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS), "后台虚拟线程应开始消费");
            release.countDown();
            assertTrue(done.await(2, java.util.concurrent.TimeUnit.SECONDS), "后台虚拟线程应完成消费");
        } finally {
            release.countDown();
            queue.shutdown();
        }
    }

    @Test
    void busyRequeueStopsAfterMaxBusyLimitInsteadOfInfiniteLoop() {
        StubRedisTemplate template = new StubRedisTemplate();
        template.queue.add("{\"sn\":\"SN-BUSY-CAP\",\"taskId\":2,\"retry\":0,\"busy\":6}");

        RedisTaskQueue queue = new RedisTaskQueue(template, new CpeProperties(), (sn, taskId) -> KickResult.BUSY);
        try {
            queue.drainSync();
            assertEquals(1, template.scriptExecutions.get(), "超过 BUSY 上限应 ACK 停止回队，而非无限回队");
            assertTrue(template.queue.isEmpty(), "超过 BUSY 上限后队列应清空，留库等设备下次 Inform 装载");
        } finally {
            queue.shutdown();
        }
    }
}
