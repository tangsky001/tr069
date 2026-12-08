package com.PilotACS.common.security;

import com.PilotACS.common.constant.AuthConstant;
import com.PilotACS.common.log.Logs;
import com.PilotACS.common.ws.DashboardWsHandler;
import com.PilotACS.common.ws.RealtimeLogWsHandler;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Collection;
import java.util.Set;

/** 会话索引与即时撤权服务（兼容 Redis 3.0.504：仅使用 SADD/SMEMBERS/SISMEMBER/SREM/GET/SETEX/DEL/EXPIRE） */
@Service
@RequiredArgsConstructor
public class SessionRevocationService {

    private static final String USER_SESSIONS_KEY_PREFIX = "acs:auth:user:";
    /** 用户级撤权标记（用于覆盖升级前存量无索引旧 Token：撤权后仅新登记在 USER_SESSIONS 内的 jti 放行） */
    private static final String USER_REVOKED_KEY_PREFIX = "acs:auth:revoked:";
    private static final Duration REVOKED_MARKER_TTL = Duration.ofDays(32);
    private static final Duration SESSION_INDEX_MIN_TTL = Duration.ofDays(33);

    private final StringRedisTemplate redisTemplate;
    private final RealtimeLogWsHandler realtimeLogWsHandler;
    private final DashboardWsHandler dashboardWsHandler;

    /** 登录或签发长效令牌时登记用户活跃 jti */
    public void register(Long userId, String jti, Duration ttl) {
        if (userId == null || jti == null || jti.isBlank()) {
            return;
        }
        String key = USER_SESSIONS_KEY_PREFIX + userId;
        try {
            redisTemplate.opsForSet().add(key, jti);
            Duration setTtl = ttl != null && ttl.compareTo(SESSION_INDEX_MIN_TTL) > 0 ? ttl : SESSION_INDEX_MIN_TTL;
            redisTemplate.expire(key, setTtl);
        } catch (Exception e) {
            Logs.warn(Logs.Module.AUTH, "登记用户会话索引失败", "userId", userId, "原因", e.getMessage());
        }
    }

    /** 退出登录时摘除单个会话并断开对应 WS */
    public void unregister(Long userId, String jti) {
        if (jti == null || jti.isBlank()) {
            return;
        }
        if (userId != null) {
            try {
                redisTemplate.opsForSet().remove(USER_SESSIONS_KEY_PREFIX + userId, jti);
            } catch (Exception ignore) {
            }
        }
        realtimeLogWsHandler.closeByJti(jti);
        dashboardWsHandler.closeByJti(jti);
    }

    /** 校验该会话是否已被用户级撤权（覆盖升级前存量无索引旧 Token；确认撤权或撤权查询异常均 fail-closed 拒绝放行） */
    public boolean isRevoked(Long userId, String jti) {
        if (userId == null || jti == null || jti.isBlank()) {
            return false;
        }
        try {
            String marker = redisTemplate.opsForValue().get(USER_REVOKED_KEY_PREFIX + userId);
            if (marker == null) {
                return false;
            }
            Boolean registeredAfterRevoke = redisTemplate.opsForSet().isMember(USER_SESSIONS_KEY_PREFIX + userId, jti);
            if (Boolean.TRUE.equals(registeredAfterRevoke)) {
                return false;
            }
            // 已确认撤权：尽力清理残余旧 Token 键，清理失败绝不影响返回 true（拒绝放行）
            try {
                redisTemplate.delete(AuthConstant.TOKEN_KEY_PREFIX + jti);
            } catch (Exception ignore) {
            }
            return true;
        } catch (Exception e) {
            Logs.warn(Logs.Module.AUTH, "检查用户撤权状态异常，按 fail-closed 拒绝放行", "userId", userId, "原因", e.getMessage());
            return true;
        }
    }

    /** 撤销某用户全部活跃会话（含升级前存量无索引旧 Token）并踢出其已建立的 WebSocket */
    public void revokeUser(Long userId) {
        if (userId == null) {
            return;
        }
        String key = USER_SESSIONS_KEY_PREFIX + userId;
        Set<String> jtis = null;
        try {
            jtis = redisTemplate.opsForSet().members(key);
        } catch (Exception e) {
            Logs.warn(Logs.Module.AUTH, "读取用户会话索引失败（将继续写入撤权标记）", "userId", userId, "原因", e.getMessage());
        }
        try {
            redisTemplate.delete(key);
        } catch (Exception e) {
            Logs.warn(Logs.Module.AUTH, "清理用户会话索引失败", "userId", userId, "原因", e.getMessage());
        }
        try {
            redisTemplate.opsForValue().set(
                    USER_REVOKED_KEY_PREFIX + userId,
                    String.valueOf(System.currentTimeMillis()),
                    REVOKED_MARKER_TTL);
        } catch (Exception e) {
            Logs.warn(Logs.Module.AUTH, "写入用户撤权标记失败", "userId", userId, "原因", e.getMessage());
        }
        if (jtis != null && !jtis.isEmpty()) {
            for (String jti : jtis) {
                if (jti != null && !jti.isBlank()) {
                    try {
                        redisTemplate.delete(AuthConstant.TOKEN_KEY_PREFIX + jti);
                    } catch (Exception ignore) {
                    }
                }
            }
        }
        realtimeLogWsHandler.closeByUserId(userId);
        dashboardWsHandler.closeByUserId(userId);
    }

    /** 批量撤销多个用户的活跃会话 */
    public void revokeUsers(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return;
        }
        for (Long uid : userIds) {
            revokeUser(uid);
        }
    }
}
