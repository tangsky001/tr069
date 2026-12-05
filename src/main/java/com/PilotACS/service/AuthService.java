/**
 * @author: tangsky001
 * @date:   2026年11月15日 上午3:04:04.149
 *
 */

package com.PilotACS.service;

import com.PilotACS.common.constant.AuthConstant;
import com.PilotACS.common.enums.ClientType;
import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.PilotACS.common.security.AuthInterceptor;
import com.PilotACS.common.security.JwtUtil;
import com.PilotACS.common.security.LoginUser;
import com.PilotACS.common.security.PasswordUtil;
import com.PilotACS.common.security.SessionRevocationService;
import com.PilotACS.common.utils.IpUtil;
import io.jsonwebtoken.Claims;
import com.PilotACS.dto.LoginDTO;
import com.PilotACS.entity.SysLoginLog;
import com.PilotACS.entity.SysRolePermission;
import com.PilotACS.entity.SysUser;
import com.PilotACS.mapper.SysRolePermissionMapper;
import com.PilotACS.mapper.SysLoginLogMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 登录认证服务 */
@Service
@RequiredArgsConstructor
public class AuthService {

    /** 同一用户名失败锁定阈值 */
    private static final int MAX_LOGIN_FAILS = 5;
    private static final Duration LOGIN_FAIL_WINDOW = Duration.ofMinutes(15);
    private static final String LOGIN_FAIL_KEY = "acs:auth:fail:";

    private final SysUserService userService;
    private final SysRolePermissionMapper rolePermissionMapper;
    private final SysLoginLogMapper loginLogMapper;
    private final JwtUtil jwtUtil;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final SessionRevocationService sessionRevocationService;

    public Map<String, Object> login(LoginDTO dto, HttpServletRequest request) {
        String ip = IpUtil.getClientIp(request);
        String userAgent = request.getHeader("User-Agent");
        ClientType source = ClientType.of(request.getHeader(AuthConstant.CLIENT_HEADER));
        String normUser = dto.getUsername() == null ? "" : dto.getUsername().trim().toLowerCase();
        String failKey = LOGIN_FAIL_KEY + normUser;
        String fails = null;
        try {
            fails = redisTemplate.opsForValue().get(failKey);
        } catch (Exception e) {
            Logs.warn(Logs.Module.AUTH, "登录失败计数读取失败（放行本次登录）", "原因", e.getMessage());
        }
        if (fails != null && parseFails(fails) >= MAX_LOGIN_FAILS) {
            log(dto.getUsername(), ip, source, false, userAgent);
            throw new BusinessException("失败次数过多，账号已临时锁定，请 " + LOGIN_FAIL_WINDOW.toMinutes() + " 分钟后再试");
        }
        SysUser user = userService.lambdaQuery().eq(SysUser::getUsername, dto.getUsername()).one();
        if (user == null) {
            countFail(failKey);
            log(dto.getUsername(), ip, source, false, userAgent);
            throw new BusinessException("用户名或密码错误");
        }
        boolean legacyHash = PasswordUtil.isLegacy(user.getPassword());
        if (!PasswordUtil.verify(dto.getPassword(), user.getSalt(), user.getPassword())) {
            countFail(failKey);
            log(user.getUsername(), ip, source, false, userAgent);
            throw new BusinessException("用户名或密码错误");
        }
        if (user.getStatus() != null && user.getStatus() == 0) {
            log(user.getUsername(), ip, source, false, userAgent);
            throw new BusinessException("账号已禁用");
        }
        if (legacyHash) {
            try {
                SysUser rehash = new SysUser();
                rehash.setId(user.getId());
                rehash.setPassword(PasswordUtil.hash(dto.getPassword(), user.getSalt()));
                userService.updateById(rehash);
            } catch (Exception e) {
                Logs.warn(Logs.Module.AUTH, "密码哈希透明升级失败（不影响本次登录）", "用户", user.getUsername(),
                        "原因", e.getMessage());
            }
        }
        LoginUser lu = buildLoginUser(user, source);
        String token = jwtUtil.create(user.getId(), user.getUsername(), Map.of());
        try {
            lu.setJti(jwtUtil.parse(token).getId());
        } catch (Exception e) {
            throw new BusinessException("令牌生成失败");
        }
        try {
            Duration ttl = Duration.ofHours(jwtUtil.getExpireHours());
            redisTemplate.opsForValue().set(AuthConstant.TOKEN_KEY_PREFIX + lu.getJti(),
                    objectMapper.writeValueAsString(lu), ttl);
            sessionRevocationService.register(user.getId(), lu.getJti(), ttl);
        } catch (Exception e) {
            Logs.error(Logs.Module.AUTH, "Redis 会话写入失败，请检查 Redis 连接配置", e);
            throw new BusinessException("会话写入失败，请检查 Redis 服务");
        }
        SysUser upd = new SysUser();
        upd.setId(user.getId());
        upd.setLastLoginIp(ip);
        upd.setLastLoginTime(LocalDateTime.now());
        upd.setLastLoginSource(source.name());
        userService.updateById(upd);
        log(user.getUsername(), ip, source, true, userAgent);
        try {
            redisTemplate.delete(failKey);
        } catch (Exception ignore) {
        }

        Map<String, Object> result = new HashMap<>();
        result.put("token", token);
        return result;
    }

    public void logout(HttpServletRequest request) {
        String token = resolveToken(request);
        if (token == null || token.isBlank()) {
            return;
        }
        Claims claims;
        try {
            claims = jwtUtil.parse(token);
        } catch (Exception ignored) {
            return;
        }
        String jti = claims.getId();
        Long uid = null;
        try {
            Object rawUid = claims.get("uid");
            if (rawUid instanceof Number n) {
                uid = n.longValue();
            }
            redisTemplate.delete(AuthConstant.TOKEN_KEY_PREFIX + jti);
        } catch (Exception e) {
            Logs.warn(Logs.Module.AUTH, "退出登录删除会话失败", "用户", claims.getSubject(), "原因", e.getMessage());
            throw new BusinessException("注销失败，请稍后重试");
        }
        sessionRevocationService.unregister(uid, jti);
        Logs.info(Logs.Module.AUTH, "退出登录",
                "用户", claims.getSubject(),
                "IP", IpUtil.getClientIp(request),
                "标识", ClientType.of(request.getHeader(AuthConstant.CLIENT_HEADER)).getLabel());
    }

    /** 获取当前登录用户 */
    public LoginUser currentUser(HttpServletRequest request) {
        String token = resolveToken(request);
        if (token == null || token.isBlank()) {
            throw new BusinessException(AuthConstant.UNAUTHORIZED, "未登录");
        }
        try {
            String jti = jwtUtil.parse(token).getId();
            String json = redisTemplate.opsForValue().get(AuthConstant.TOKEN_KEY_PREFIX + jti);
            if (json == null) {
                throw new BusinessException(AuthConstant.UNAUTHORIZED, "登录已失效");
            }
            return objectMapper.readValue(json, LoginUser.class);
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(AuthConstant.UNAUTHORIZED, "登录已失效");
        }
    }

    /** 记录失败次数 */
    private void countFail(String failKey) {
        try {
            redisTemplate.opsForValue().increment(failKey);
            redisTemplate.expire(failKey, LOGIN_FAIL_WINDOW);
        } catch (Exception e) {
            Logs.warn(Logs.Module.AUTH, "登录失败计数写入失败", "原因", e.getMessage());
        }
    }

    /** 解析失败次数 */
    private int parseFails(String s) {
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 从请求中解析令牌（复用 AuthInterceptor 统一入口，支持 X-Token 与 Authorization Bearer） */
    private String resolveToken(HttpServletRequest request) {
        return AuthInterceptor.extractToken(request);
    }

    public LoginUser buildLoginUser(SysUser user, ClientType source) {
        LoginUser lu = new LoginUser();
        lu.setUserId(user.getId());
        lu.setUsername(user.getUsername());
        lu.setNickname(user.getNickname());
        lu.setRole(user.getRoleCode());
        lu.setSuperAdmin(AuthConstant.SUPER_ADMIN_CODE.equals(user.getRoleCode()) || user.getId() == AuthConstant.SUPER_ADMIN_ID);
        lu.setSource(source.name());
        if (lu.isSuperAdmin()) {
            lu.setPermissions(com.PilotACS.common.constant.PermissionGroups.allCodes().stream().collect(Collectors.toSet()));
        } else {
            List<SysRolePermission> list = rolePermissionMapper.selectList(
                    new LambdaQueryWrapper<SysRolePermission>().eq(SysRolePermission::getRoleCode, user.getRoleCode()));
            lu.setPermissions(list.stream().map(SysRolePermission::getPermCode).collect(Collectors.toSet()));
        }
        return lu;
    }

    private void log(String username, String ip, ClientType source, boolean success, String userAgent) {
        SysLoginLog entry = new SysLoginLog();
        entry.setUsername(username);
        entry.setIp(ip);
        entry.setSource(source.name());
        entry.setSuccess(success ? 1 : 0);
        entry.setUserAgent(userAgent);
        entry.setCreatedAt(LocalDateTime.now());
        loginLogMapper.insert(entry);
        Logs.info(Logs.Module.AUTH, "登录" + (success ? "成功" : "失败"),
                "用户", username, "IP", ip, "标识", source.getLabel());
    }
}
