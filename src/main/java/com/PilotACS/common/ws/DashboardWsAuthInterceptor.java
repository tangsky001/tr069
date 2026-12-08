/**
 * @author: tangsky001
 * @date:   2026年11月15日 上午3:04:04.723
 *
 */

package com.PilotACS.common.ws;

import com.PilotACS.common.security.JwtUtil;
import com.PilotACS.common.security.SessionRevocationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** WebSocket 握手鉴权（校验登录态 + 撤权状态 + dashboard:view 权限） */
@Component
public class DashboardWsAuthInterceptor extends AbstractWsAuthInterceptor {

    public DashboardWsAuthInterceptor(JwtUtil jwtUtil,
                                      StringRedisTemplate redisTemplate,
                                      ObjectMapper objectMapper,
                                      SessionRevocationService sessionRevocationService) {
        super(jwtUtil, redisTemplate, objectMapper, sessionRevocationService, "dashboard:view", "dashboard");
    }
}
