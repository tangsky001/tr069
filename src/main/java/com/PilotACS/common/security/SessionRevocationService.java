/**
 * @author: tangsky001
 * @date:   2026年11月29日
 *
 */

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

/**
 * 用户会话撤销服务：按用户维度记录会话索引（jti 集合）与撤销标记。
 * 改密码/禁用账号/角色变更时调用 {@link #revokeUser}，可使该用户所有已签发令牌即时失效。
 */
@Service
@RequiredArgsConstructor
public class SessionRevocationService {

    /** 用户会话索引 key 前缀（Set：该用户全部在用 jti） */
    private static final String USER_SESSIONS_KEY_PREFIX = "acs:auth:user:";
    /** 用户撤销标记 key 前缀（撤销时间戳） */
    private static final String USER_REVOKED_KEY_PREFIX = "acs:auth:revoked:";
    /** 撤销标记保留时长（需大于令牌最大有效期） */
    private static final Duration REVOKED_MARKER_TTL = Duration.ofDays(32);
    /** 会话索引最短保留时长 */
    private static final Duration SESSION_INDEX_MIN_TTL = Duration.ofDays(33);

    private final StringRedisTemplate redisTemplate;
    private final RealtimeLogWsHandler realtimeLogWsHandler;
    private final DashboardWsHandler dashboardWsHandler;

    /** 登录成功后登记会话（userId → jti） */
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

    /** 注销会话（登出）：从索引移除并断开该 jti 的 WebSocket */
    public void unregister(Long userId, String jti) {
        if (jti == null || jti.isBlank()) {
            return;
        }
        if (userId != null) {
            try {
                redisTemplate.opsForSet().remove(USER_SESSIONS_KEY_PREFIX + userId, jti);
            } catch (Exception ignored) {
            }
        }
        realtimeLogWsHandler.closeByJti(jti);
        dashboardWsHandler.closeByJti(jti);
    }

    /**
     * 判断会话是否已被用户级撤销。
     * 撤销标记存在且该 jti 是撤销之后重新登记的才放行；其余情况删除令牌并拒绝。
     */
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
            try {
                redisTemplate.delete(AuthConstant.TOKEN_KEY_PREFIX + jti);
            } catch (Exception ignored) {
            }
            return true;
        } catch (Exception e) {
            Logs.warn(Logs.Module.AUTH, "检查用户撤权状态异常，按 fail-closed 拒绝放行", "userId", userId, "原因", e.getMessage());
            return true;
        }
    }

    /** 撤销某用户的全部会话（改密码/禁用/角色变更时调用） */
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
            redisTemplate.opsForValue().set(USER_REVOKED_KEY_PREFIX + userId, String.valueOf(System.currentTimeMillis()), REVOKED_MARKER_TTL);
        } catch (Exception e) {
            Logs.warn(Logs.Module.AUTH, "写入用户撤权标记失败", "userId", userId, "原因", e.getMessage());
        }
        if (jtis != null && !jtis.isEmpty()) {
            for (String jti : jtis) {
                if (jti == null || jti.isBlank()) {
                    continue;
                }
                try {
                    redisTemplate.delete(AuthConstant.TOKEN_KEY_PREFIX + jti);
                } catch (Exception ignored) {
                }
            }
        }
        realtimeLogWsHandler.closeByUserId(userId);
        dashboardWsHandler.closeByUserId(userId);
    }

    /** 批量撤销多个用户的会话 */
    public void revokeUsers(Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return;
        }
        for (Long uid : userIds) {
            revokeUser(uid);
        }
    }
}
