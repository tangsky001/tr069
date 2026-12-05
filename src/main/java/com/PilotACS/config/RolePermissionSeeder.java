package com.PilotACS.config;

import com.PilotACS.common.constant.PermissionGroups;
import com.PilotACS.common.log.Logs;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 只补本版本新增的 OPS_ADMIN 权限，不重写用户已配置的其他角色。 */
@Component
public class RolePermissionSeeder implements InitializingBean {
    private final JdbcTemplate jdbcTemplate;

    public RolePermissionSeeder(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void afterPropertiesSet() {
        int inserted = 0;
        for (String code : PermissionGroups.allCodes()) {
            if ("system:delete".equals(code) || "ops:delete".equals(code)) {
                inserted += jdbcTemplate.update("""
                        INSERT INTO sys_role_permission (role_code, perm_code)
                        SELECT 'OPS_ADMIN', ? FROM DUAL WHERE NOT EXISTS (
                            SELECT 1 FROM sys_role_permission WHERE role_code = 'OPS_ADMIN' AND perm_code = ?)
                        """, code, code);
            }
        }
        Logs.info(Logs.Module.SYSTEM, "OPS_ADMIN 本版本权限补种完成", "新增", inserted);
    }
}
