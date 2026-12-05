/**
 * @author: tangsky001
 * @date:   2026年11月15日 上午3:04:04.726
 *
 */

package com.PilotACS.common.security;

import lombok.Data;

import java.util.Set;

/** 登录用户会话信息 */
@Data
public class LoginUser {
    private Long userId;
    private String username;
    private String nickname;
    // 角色编码，如 SUPER_ADMIN
    private String role;
    private boolean superAdmin;
    // 登录来源 WEB/CLIENT/MOBILE
    private String source;
    private String jti;
    private Set<String> permissions;

    /** 是否管理员（超级管理员或运维管理员） */
    public boolean isAdmin() {
        return superAdmin || "OPS_ADMIN".equals(role);
    }
}
