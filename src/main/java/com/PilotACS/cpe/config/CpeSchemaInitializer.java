/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.config;

import com.PilotACS.common.log.Logs;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/** template.pack（SQLite）自动建表 */
@Component
public class CpeSchemaInitializer implements InitializingBean {

    private static final List<String> CREATE_SQL = List.of(
            """
            CREATE TABLE IF NOT EXISTS cpe_device_param (
                device_sn  TEXT    NOT NULL,
                path       TEXT    NOT NULL,
                value      TEXT,
                value_type TEXT,
                object     INTEGER DEFAULT 0,
                writable   INTEGER DEFAULT 0,
                ts         INTEGER,
                PRIMARY KEY (device_sn, path)
            )""",
            "DROP INDEX IF EXISTS idx_cdp_sn",
            """
            CREATE TABLE IF NOT EXISTS cpe_model (
                id              INTEGER PRIMARY KEY AUTOINCREMENT,
                model_key       TEXT,
                brand           TEXT NOT NULL,
                model           TEXT NOT NULL,
                version         TEXT NOT NULL,
                isp             TEXT NOT NULL,
                isp_version     TEXT,
                root_node       TEXT,
                capability_json TEXT,
                source_sn       TEXT,
                status          TEXT DEFAULT 'ready',
                created_at      INTEGER,
                updated_at      INTEGER,
                UNIQUE (brand, model, version, isp)
            )""",
            """
            CREATE TABLE IF NOT EXISTS cpe_model_param (
                model_id   INTEGER NOT NULL,
                path       TEXT    NOT NULL,
                value      TEXT,
                value_type TEXT,
                object     INTEGER DEFAULT 0,
                writable   INTEGER DEFAULT 0,
                PRIMARY KEY (model_id, path)
            )""",
            "CREATE INDEX IF NOT EXISTS idx_cmp_model ON cpe_model_param(model_id)",
            """
            CREATE TABLE IF NOT EXISTS cpe_device_identity (
                device_sn  TEXT    NOT NULL,
                kind       TEXT    NOT NULL,
                norm_value TEXT    NOT NULL,
                PRIMARY KEY (device_sn, kind, norm_value)
            )""",
            "CREATE INDEX IF NOT EXISTS idx_cdi_val ON cpe_device_identity(norm_value)");

    private final JdbcTemplate cpeJdbcTemplate;

    public CpeSchemaInitializer(@Qualifier("cpeJdbcTemplate") JdbcTemplate cpeJdbcTemplate) {
        this.cpeJdbcTemplate = cpeJdbcTemplate;
    }

    @Override
    public void afterPropertiesSet() {
        for (String sql : CREATE_SQL) {
            cpeJdbcTemplate.execute(sql);
        }
        ensureModelKeyColumn();
        Logs.info(Logs.Module.CPE, "template.pack 结构校验完成",
                "表", "cpe_device_param/cpe_model/cpe_model_param");
    }

    /** 老库幂等补齐 model_key 字段：不存在则补列、建索引并回填数据 */
    private void ensureModelKeyColumn() {
        try {
            List<String> cols = cpeJdbcTemplate.query("PRAGMA table_info(cpe_model)",
                    (rs, rowNum) -> rs.getString("name"));
            boolean hasModelKey = cols.stream().anyMatch(c -> "model_key".equalsIgnoreCase(c));
            if (!hasModelKey) {
                cpeJdbcTemplate.execute("ALTER TABLE cpe_model ADD COLUMN model_key TEXT");
            }
            cpeJdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_cm_model_key ON cpe_model(model_key)");
            cpeJdbcTemplate.update("""
                    UPDATE cpe_model
                    SET model_key = CASE
                        WHEN TRIM(COALESCE(version, '')) = '' THEN TRIM(model)
                        ELSE TRIM(model) || '_' || TRIM(version)
                    END
                    WHERE model_key IS NULL OR model_key = ''
                    """);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE, "template.pack 补齐 model_key 字段异常", "原因", e.getMessage());
        }
    }
}
