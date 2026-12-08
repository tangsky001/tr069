/**
 * @author: tangsky001
 * @date:   2026年11月19日
 *
 */

package com.PilotACS.common.ws;

import com.PilotACS.common.security.JwtUtil;
import com.PilotACS.common.security.SessionRevocationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** 实时日志 WebSocket 握手鉴权（校验登录态 + 撤权状态 + system:view 权限） */
@Component
public class RealtimeLogWsAuthInterceptor extends AbstractWsAuthInterceptor {

    public RealtimeLogWsAuthInterceptor(JwtUtil jwtUtil,
                                        StringRedisTemplate redisTemplate,
                                        ObjectMapper objectMapper,
                                        SessionRevocationService sessionRevocationService) {
        super(jwtUtil, redisTemplate, objectMapper, sessionRevocationService, "system:view", "realtime-log");
    }
}
