package com.PilotACS.common.ws;

import com.PilotACS.common.constant.AuthConstant;
import com.PilotACS.common.log.Logs;
import com.PilotACS.common.security.JwtUtil;
import com.PilotACS.common.security.LoginUser;
import com.PilotACS.common.security.SessionRevocationService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.net.URI;
import java.util.Map;

/** WebSocket 握手鉴权公共基类：统一校验登录态、撤权状态、权限与失败告警日志 */
abstract class AbstractWsAuthInterceptor implements HandshakeInterceptor {

    private final JwtUtil jwtUtil;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final SessionRevocationService sessionRevocationService;
    private final String requiredPermission;
    private final String channelName;

    protected AbstractWsAuthInterceptor(JwtUtil jwtUtil,
                                        StringRedisTemplate redisTemplate,
                                        ObjectMapper objectMapper,
                                        SessionRevocationService sessionRevocationService,
                                        String requiredPermission,
                                        String channelName) {
        this.jwtUtil = jwtUtil;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.sessionRevocationService = sessionRevocationService;
        this.requiredPermission = requiredPermission;
        this.channelName = channelName;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        String token = request.getHeaders().getFirst(AuthConstant.TOKEN_HEADER);
        if (token == null || token.isBlank()) {
            token = request.getHeaders().getFirst("Authorization");
        }
        if (token == null || token.isBlank()) {
            token = queryParam(request.getURI(), "token");
        }
        if (token != null && token.startsWith(AuthConstant.TOKEN_PREFIX)) {
            token = token.substring(AuthConstant.TOKEN_PREFIX.length());
        }
        if (token == null || token.isBlank()) {
            reject(response, HttpStatus.UNAUTHORIZED);
            return false;
        }
        try {
            Claims claims = jwtUtil.parse(token);
            String json = redisTemplate.opsForValue().get(AuthConstant.TOKEN_KEY_PREFIX + claims.getId());
            if (json == null) {
                reject(response, HttpStatus.UNAUTHORIZED);
                return false;
            }
            LoginUser user = objectMapper.readValue(json, LoginUser.class);
            if (sessionRevocationService.isRevoked(user.getUserId(), claims.getId())) {
                reject(response, HttpStatus.UNAUTHORIZED);
                return false;
            }
            if (!user.isSuperAdmin() && (user.getPermissions() == null
                    || !user.getPermissions().contains(requiredPermission))) {
                Logs.warn(Logs.Module.EXCEPTION, "WebSocket 握手鉴权拒绝（权限不足）",
                        "通道", channelName, "用户", user.getUsername(), "需要权限", requiredPermission);
                reject(response, HttpStatus.FORBIDDEN);
                return false;
            }
            populateAttributes(user, claims, attributes);
            return true;
        } catch (Exception e) {
            Logs.warn(Logs.Module.EXCEPTION, "WebSocket 握手鉴权失败",
                    "通道", channelName, "原因", e.getMessage());
            reject(response, HttpStatus.UNAUTHORIZED);
            return false;
        }
    }

    protected void populateAttributes(LoginUser user, Claims claims, Map<String, Object> attributes) {
        attributes.put("username", user.getUsername());
        attributes.put("userId", user.getUserId());
        attributes.put("jti", claims.getId());
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }

    private void reject(ServerHttpResponse response, HttpStatus status) {
        response.setStatusCode(status);
    }

    private String queryParam(URI uri, String name) {
        String query = uri.getQuery();
        if (query == null || query.isBlank()) {
            return null;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return pair.substring(eq + 1);
            }
        }
        return null;
    }
}
