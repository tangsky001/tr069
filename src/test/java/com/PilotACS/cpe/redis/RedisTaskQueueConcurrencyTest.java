package com.PilotACS.cpe.redis;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.service.ConnectionRequestService.KickResult;
import org.junit.jupiter.api.Test;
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

        @SuppressWarnings("unchecked")
        private final ListOperations<String, String> listOps = (ListOperations<String, String>) Proxy.newProxyInstance(
                ListOperations.class.getClassLoader(),
                new Class<?>[]{ListOperations.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "range" -> List.of();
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
            queue.drain();
            assertEquals(120, handled.get());
            assertTrue(maxInFlight.get() >= 8, "应并发派发而非单线程串行，实际最大并发=" + maxInFlight.get());
            assertTrue(maxInFlight.get() <= 64, "并发不应超过 64 信号量上限，实际最大并发=" + maxInFlight.get());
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
            queue.drain();
            assertEquals(1, template.scriptExecutions.get(), "BUSY 时应触发一次 REQUEUE 脚本");
        } finally {
            queue.shutdown();
        }
    }
}
