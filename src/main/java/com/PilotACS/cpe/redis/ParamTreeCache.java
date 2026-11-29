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
import java.util.function.Function;

/** 设备存量参数树缓存 cpe:params:tree:{sn} */
@Component
public class ParamTreeCache {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<LinkedHashMap<String, CpeParam>> TREE_TYPE =
            new TypeReference<>() {
            };

    /** 分条数（sn 哈希取模），防止 evict 与回源并发时旧数据覆盖回填 */
    private static final int STRIPE_COUNT = 1024;

    private final AtomicLong[] evictVersions = new AtomicLong[STRIPE_COUNT];
    private final StringRedisTemplate template;
    private final CpeProperties props;

    public ParamTreeCache(@Qualifier("sessionStringRedisTemplate") StringRedisTemplate template,
                          CpeProperties props) {
        this.template = template;
        this.props = props;
        for (int i = 0; i < STRIPE_COUNT; i++) {
            evictVersions[i] = new AtomicLong(0);
        }
    }

    private AtomicLong versionOf(String sn) {
        int idx = sn == null ? 0 : sn.hashCode() & (STRIPE_COUNT - 1);
        return evictVersions[idx];
    }

    /** 读缓存，未命中时回源并回填；回填前校验版本号，期间发生过 evict 则放弃回填 */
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
        long verBefore = versionOf(sn).get();
        Map<String, CpeParam> loaded = loader.apply(sn);
        if (loaded == null) {
            loaded = new LinkedHashMap<>();
        }
        if (redisHealthy && versionOf(sn).get() == verBefore) {
            put(sn, key, loaded);
        }
        return loaded;
    }

    /** 参数树落库后失效 */
    public void evict(String sn) {
        versionOf(sn).incrementAndGet();
        try {
            template.delete(CpeRedisKeys.paramTree(sn));
        } catch (Exception ignore) {
        }
    }

    private void put(String sn, String key, Map<String, CpeParam> tree) {
        try {
            int ttl = Math.min(Math.max(60, props.getParamTreeTtlSeconds()), 120);
            template.opsForValue().set(key, JSON.writeValueAsString(tree),
                    Duration.ofSeconds(ttl));
        } catch (Exception e) {
            Logs.debug(Logs.Module.CPE, "参数树缓存写入失败（下次回源 DB）", "sn", sn, "原因", e.getMessage());
        }
    }
}
