/**
 * @author: tangsky001
 * @date:   2026年11月19日
 *
 */

package com.PilotACS.cpe.redis;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.common.log.Logs;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/** 设备存量参数树缓存 cpe:params:tree:v2:{sn} */
@Component
public class ParamTreeCache {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, CpeParam>> TREE_TYPE =
            new TypeReference<>() {
            };
    /** 条带化版本计数器与写失效锁，原子串行化版本检查+回填与版本递增+删除，且内存有界 */
    private static final int STRIPE_COUNT = 1024;
    private final AtomicLong[] evictVersions = new AtomicLong[STRIPE_COUNT];
    private final ReentrantLock[] stripeLocks = new ReentrantLock[STRIPE_COUNT];

    private final StringRedisTemplate template;
    private final CpeProperties props;

    public ParamTreeCache(@Qualifier("sessionStringRedisTemplate") StringRedisTemplate template,
                          CpeProperties props) {
        this.template = template;
        this.props = props;
        for (int i = 0; i < STRIPE_COUNT; i++) {
            evictVersions[i] = new AtomicLong(0);
            stripeLocks[i] = new ReentrantLock();
        }
    }

    private int stripeIndex(String sn) {
        return sn == null ? 0 : (sn.hashCode() & (STRIPE_COUNT - 1));
    }

    /** 读缓存，未命中时回源并回填（与 evict 共享条带锁消除 check-then-put 竞态，DB 回源在锁外执行） */
    public Map<String, CpeParam> getOrLoad(String sn, Function<String, Map<String, CpeParam>> loader) {
        String key = CpeRedisKeys.paramTree(sn);
        boolean redisHealthy = true;
        try {
            String v = template.opsForValue().get(key);
            if (v != null) {
                if (v.isBlank()) {
                    return new LinkedHashMap<>();
                }
                return JSON.readValue(v, TREE_TYPE);
            }
        } catch (Exception e) {
            redisHealthy = false;
            Logs.debug(Logs.Module.CPE, "参数树缓存读取失败，回源 DB", "sn", sn, "原因", e.getMessage());
        }
        int stripe = stripeIndex(sn);
        long verBefore = evictVersions[stripe].get();
        Map<String, CpeParam> loaded = loader.apply(sn);
        if (loaded == null) {
            loaded = new LinkedHashMap<>();
        }
        if (redisHealthy) {
            ReentrantLock lock = stripeLocks[stripe];
            lock.lock();
            try {
                if (evictVersions[stripe].get() == verBefore) {
                    put(sn, key, loaded);
                }
            } finally {
                lock.unlock();
            }
        }
        return loaded;
    }

    /** 参数树落库后失效（与回填串行在同一条带锁内） */
    public void evict(String sn) {
        int stripe = stripeIndex(sn);
        ReentrantLock lock = stripeLocks[stripe];
        lock.lock();
        try {
            evictVersions[stripe].incrementAndGet();
            try {
                template.delete(CpeRedisKeys.paramTree(sn));
            } catch (Exception ignore) {
            }
        } finally {
            lock.unlock();
        }
    }

    private void put(String sn, String key, Map<String, CpeParam> tree) {
        try {
            int ttl = Math.min(Math.max(60, props.getParamTreeTtlSeconds()), 120);
            template.opsForValue().set(key, JSON.writeValueAsString(tree), Duration.ofSeconds(ttl));
        } catch (Exception e) {
            Logs.debug(Logs.Module.CPE, "参数树缓存写入失败（下次回源 DB）", "sn", sn, "原因", e.getMessage());
        }
    }
}
