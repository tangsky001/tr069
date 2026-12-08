package com.PilotACS.cpe.redis;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.session.CwmpSession;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RedisSessionLifecycleTest {
    @Test
    void redisLifetimesCoverDeviceTimeoutAndRpcTransitionsDoNotShortenThem() {
        CpeProperties props = new CpeProperties();
        props.setSessionTimeoutSeconds(60);
        props.setSessionTtlSeconds(180);
        RecordingRedis redis = new RecordingRedis();
        RedisSessionLifecycle lifecycle = new RedisSessionLifecycle(redis, props);
        CwmpSession session = new CwmpSession("sid", "sn");

        lifecycle.register(session);
        assertEquals("180", redis.args[0]);
        session.setTimeoutMs(1_800_000);
        lifecycle.register(session);
        assertEquals("1800", redis.args[0]);
        List<String> sessionKeys = List.of(CpeRedisKeys.session("sn"), CpeRedisKeys.sid("sid"));
        assertEquals(sessionKeys, redis.keys);

        assertTrue(lifecycle.rpcRunning(session, 51));
        assertArrayEquals(new Object[]{"51", "sid"}, redis.args);
        assertFalse(redis.script.contains("EXPIRE"));
        lifecycle.rpcIdle(session, 51);
        assertArrayEquals(new Object[]{"51", "sid"}, redis.args);
        assertFalse(redis.script.contains("EXPIRE"));

        lifecycle.renew(session);
        assertEquals(sessionKeys, redis.keys);
        assertArrayEquals(new Object[]{"sid", "1800", String.valueOf(session.getLastActivity()), "sn"}, redis.args);
    }

    private static final class RecordingRedis extends StringRedisTemplate {
        private List<String> keys;
        private Object[] args;
        private String script;

        @Override
        public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            this.keys = keys;
            this.args = args;
            this.script = script.getScriptAsString();
            return script.getResultType().cast(1L);
        }
    }
}
