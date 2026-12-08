/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.config;

import com.PilotACS.common.log.Logs;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.cpe.store.ParamTreeFilter;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/** template.pack（SQLite）自动建表与精简压缩迁移（6 大核心参数树 + WITHOUT ROWID + 身份索引回填） */
@Component
public class CpeSchemaInitializer implements InitializingBean {

    /** SQLite 结构版本：v3 = 核心 6 域参数树瘦身 + WITHOUT ROWID + 全量权威回填 cpe_device_identity */
    public static final int SCHEMA_MIGRATED = 3;
    /** SQLite 物理压缩完成版本：v4 = 事务外 auto_vacuum=INCREMENTAL + VACUUM + wal_checkpoint(TRUNCATE) 成功 */
    public static final int SCHEMA_COMPACTED = 4;

    private static final String DDL_DEVICE_PARAM = """
            CREATE TABLE IF NOT EXISTS cpe_device_param (
                device_sn  TEXT    NOT NULL,
                path       TEXT    NOT NULL,
                value      TEXT,
                value_type TEXT,
                object     INTEGER DEFAULT 0,
                writable   INTEGER DEFAULT 0,
                ts         INTEGER,
                PRIMARY KEY (device_sn, path)
            ) WITHOUT ROWID""";

    private static final String DDL_DEVICE_IDENTITY = """
            CREATE TABLE IF NOT EXISTS cpe_device_identity (
                device_sn  TEXT    NOT NULL,
                kind       TEXT    NOT NULL,
                norm_value TEXT    NOT NULL,
                PRIMARY KEY (device_sn, kind, norm_value)
            ) WITHOUT ROWID""";

    private static final String DDL_MODEL = """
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
            )""";

    private static final String DDL_MODEL_PARAM = """
            CREATE TABLE IF NOT EXISTS cpe_model_param (
                model_id   INTEGER NOT NULL,
                path       TEXT    NOT NULL,
                value      TEXT,
                value_type TEXT,
                object     INTEGER DEFAULT 0,
                writable   INTEGER DEFAULT 0,
                PRIMARY KEY (model_id, path)
            ) WITHOUT ROWID""";

    private static final List<String> CREATE_SQL = List.of(
            DDL_DEVICE_PARAM,
            "DROP INDEX IF EXISTS idx_cdp_sn",
            DDL_DEVICE_IDENTITY,
            "CREATE INDEX IF NOT EXISTS idx_cdi_val ON cpe_device_identity(norm_value)",
            DDL_MODEL,
            DDL_MODEL_PARAM,
            "DROP INDEX IF EXISTS idx_cmp_model");

    private final JdbcTemplate cpeJdbcTemplate;
    private final TransactionTemplate cpeTxTemplate;

    public CpeSchemaInitializer(@Qualifier("cpeJdbcTemplate") JdbcTemplate cpeJdbcTemplate,
                                @Qualifier("cpeTxTemplate") TransactionTemplate cpeTxTemplate) {
        this.cpeJdbcTemplate = cpeJdbcTemplate;
        this.cpeTxTemplate = cpeTxTemplate;
    }

    @Override
    public void afterPropertiesSet() {
        boolean existedBefore = tableExists("cpe_device_param") || tableExists("cpe_model_param");
        if (!existedBefore) {
            try {
                cpeJdbcTemplate.execute("PRAGMA auto_vacuum = INCREMENTAL");
            } catch (Exception ignore) {
            }
        }
        for (String sql : CREATE_SQL) {
            cpeJdbcTemplate.execute(sql);
        }
        ensureModelKeyColumn();
        int ver = readUserVersion();
        if (!existedBefore) {
            setUserVersion(SCHEMA_COMPACTED);
        } else if (ver < SCHEMA_MIGRATED) {
            migrateToCompactV3();
        } else if (ver < SCHEMA_COMPACTED) {
            compactDatabase();
        }
        Logs.info(Logs.Module.CPE, "template.pack 结构校验完成",
                "表", "cpe_device_param/cpe_model/cpe_model_param", "版本", readUserVersion());
    }

    private boolean tableExists(String tableName) {
        try {
            Integer n = cpeJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name=?",
                    Integer.class, tableName);
            return n != null && n > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private int readUserVersion() {
        try {
            Integer v = cpeJdbcTemplate.queryForObject("PRAGMA user_version", Integer.class);
            return v == null ? 0 : v;
        } catch (Exception e) {
            return 0;
        }
    }

    private void setUserVersion(int version) {
        cpeJdbcTemplate.execute("PRAGMA user_version = " + version);
    }

    /**
     * 老库自动瘦身升级（v0/v1/v2 → v3/v4）：
     * 1. 按 6 大业务白名单（ParamTreeFilter）清理 cpe_device_param 与 cpe_model_param 的全量噪声与 TS_UNKNOWN 骨架行；
     * 2. 重建 cpe_device_param / cpe_model_param / cpe_device_identity 为 WITHOUT ROWID 聚簇表；
     * 3. 在同一事务内从留存的权威 cpe_device_param 全量回填 cpe_device_identity（彻底消除老库空索引或陈旧身份残留）并提交 user_version=3；
     * 4. 事务提交后独立执行 auto_vacuum=INCREMENTAL + VACUUM + wal_checkpoint(TRUNCATE)，仅成功后推进至 user_version=4，失败时下次启动自动重试。
     */
    private void migrateToCompactV3() {
        backupBeforeV3();
        long[] stats = new long[5]; // [devBefore, devAfter, modBefore, modAfter, idAfter]
        boolean schemaMigrated = false;
        try {
            cpeTxTemplate.executeWithoutResult(st -> {
                // 1. 瘦身并重建 cpe_device_param (WITHOUT ROWID) + 同步收集权威身份索引
                stats[0] = queryCount("cpe_device_param");
                cpeJdbcTemplate.execute("DROP TABLE IF EXISTS cpe_device_param_v2");
                cpeJdbcTemplate.execute("""
                        CREATE TABLE cpe_device_param_v2 (
                            device_sn  TEXT    NOT NULL,
                            path       TEXT    NOT NULL,
                            value      TEXT,
                            value_type TEXT,
                            object     INTEGER DEFAULT 0,
                            writable   INTEGER DEFAULT 0,
                            ts         INTEGER,
                            PRIMARY KEY (device_sn, path)
                        ) WITHOUT ROWID""");
                cpeJdbcTemplate.execute("DROP TABLE IF EXISTS cpe_device_identity_v2");
                cpeJdbcTemplate.execute("""
                        CREATE TABLE cpe_device_identity_v2 (
                            device_sn  TEXT    NOT NULL,
                            kind       TEXT    NOT NULL,
                            norm_value TEXT    NOT NULL,
                            PRIMARY KEY (device_sn, kind, norm_value)
                        ) WITHOUT ROWID""");
                List<String> sns = cpeJdbcTemplate.queryForList(
                        "SELECT DISTINCT device_sn FROM cpe_device_param", String.class);
                for (String sn : sns) {
                    List<CpeParam> raw = cpeJdbcTemplate.query(
                            "SELECT path, value, value_type, object, writable, ts FROM cpe_device_param WHERE device_sn = ?",
                            (rs, rowNum) -> new CpeParam(
                                    rs.getString(1), rs.getString(2), rs.getString(3),
                                    rs.getInt(4) == 1, rs.getInt(5) == 1, rs.getLong(6)),
                            sn);
                    List<CpeParam> filtered = ParamTreeFilter.filterDeviceParams(raw);
                    if (!filtered.isEmpty()) {
                        List<Object[]> batch = new ArrayList<>(filtered.size());
                        for (CpeParam p : filtered) {
                            batch.add(new Object[]{sn, p.path(), p.value(), p.type(),
                                    p.object() ? 1 : 0, p.writable() ? 1 : 0, p.ts()});
                        }
                        cpeJdbcTemplate.batchUpdate(
                                "INSERT OR REPLACE INTO cpe_device_param_v2 (device_sn, path, value, value_type, object, writable, ts) VALUES (?,?,?,?,?,?,?)",
                                batch);
                        stats[1] += batch.size();
                        List<Object[]> idBatch = CpeStore.extractIdentityRows(sn, filtered);
                        if (!idBatch.isEmpty()) {
                            cpeJdbcTemplate.batchUpdate(
                                    "INSERT OR IGNORE INTO cpe_device_identity_v2 (device_sn, kind, norm_value) VALUES (?,?,?)",
                                    idBatch);
                            stats[4] += idBatch.size();
                        }
                    }
                }
                cpeJdbcTemplate.execute("DROP TABLE cpe_device_param");
                cpeJdbcTemplate.execute("ALTER TABLE cpe_device_param_v2 RENAME TO cpe_device_param");
                cpeJdbcTemplate.execute("DROP INDEX IF EXISTS idx_cdp_sn");

                // 2. 瘦身并重建 cpe_model_param (WITHOUT ROWID)
                stats[2] = queryCount("cpe_model_param");
                cpeJdbcTemplate.execute("DROP TABLE IF EXISTS cpe_model_param_v2");
                cpeJdbcTemplate.execute("""
                        CREATE TABLE cpe_model_param_v2 (
                            model_id   INTEGER NOT NULL,
                            path       TEXT    NOT NULL,
                            value      TEXT,
                            value_type TEXT,
                            object     INTEGER DEFAULT 0,
                            writable   INTEGER DEFAULT 0,
                            PRIMARY KEY (model_id, path)
                        ) WITHOUT ROWID""");
                List<Long> modelIds = cpeJdbcTemplate.queryForList(
                        "SELECT DISTINCT model_id FROM cpe_model_param", Long.class);
                for (Long mid : modelIds) {
                    List<Object[]> batch = new ArrayList<>();
                    cpeJdbcTemplate.query(
                            "SELECT path, value, value_type, object, writable FROM cpe_model_param WHERE model_id = ?",
                            rs -> {
                                String path = rs.getString(1);
                                if (ParamTreeFilter.keep(path)) {
                                    batch.add(new Object[]{mid, path, rs.getString(2), rs.getString(3),
                                            rs.getInt(4), rs.getInt(5)});
                                }
                            }, mid);
                    if (!batch.isEmpty()) {
                        cpeJdbcTemplate.batchUpdate(
                                "INSERT OR REPLACE INTO cpe_model_param_v2 (model_id, path, value, value_type, object, writable) VALUES (?,?,?,?,?,?)",
                                batch);
                        stats[3] += batch.size();
                    }
                }
                cpeJdbcTemplate.execute("DROP TABLE cpe_model_param");
                cpeJdbcTemplate.execute("ALTER TABLE cpe_model_param_v2 RENAME TO cpe_model_param");
                cpeJdbcTemplate.execute("DROP INDEX IF EXISTS idx_cmp_model");

                // 3. 原子切换已按权威设备参数全量回填的 cpe_device_identity (WITHOUT ROWID)
                cpeJdbcTemplate.execute("DROP TABLE cpe_device_identity");
                cpeJdbcTemplate.execute("ALTER TABLE cpe_device_identity_v2 RENAME TO cpe_device_identity");
                cpeJdbcTemplate.execute("CREATE INDEX IF NOT EXISTS idx_cdi_val ON cpe_device_identity(norm_value)");

                setUserVersion(SCHEMA_MIGRATED);
            });
            schemaMigrated = true;
            Logs.info(Logs.Module.CPE, "template.pack 已完成 6 域精简、WITHOUT ROWID 重建与身份索引回填",
                    "设备参数", stats[0] + " -> " + stats[1],
                    "机型参数", stats[2] + " -> " + stats[3],
                    "身份索引", stats[4]);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE, "template.pack 瘦身压缩迁移异常（保留原表结构）", "原因", e.getMessage());
            throw new IllegalStateException("template.pack v3 迁移失败，启动已停止", e);
        }
        if (schemaMigrated) {
            compactDatabase();
        }
    }

    private void backupBeforeV3() {
        try {
            cpeJdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) connection -> {
                String file = null;
                try (var statement = connection.createStatement();
                     var rows = statement.executeQuery("PRAGMA database_list")) {
                    while (rows.next()) {
                        if ("main".equals(rows.getString("name"))) {
                            file = rows.getString("file");
                            break;
                        }
                    }
                }
                if (file != null && !file.isBlank() && !":memory:".equals(file)) {
                    String backup = file + ".pre-v3."
                            + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")) + ".bak";
                    try (var statement = connection.createStatement()) {
                        statement.execute("VACUUM INTO '" + backup.replace("'", "''") + "'");
                    }
                    Logs.info(Logs.Module.CPE, "template.pack v3 迁移前快照已生成", "文件", backup);
                }
                return null;
            });
        } catch (Exception e) {
            Logs.error(Logs.Module.CPE, "template.pack 备份失败，取消 v3 迁移", e);
            throw new IllegalStateException("template.pack 备份失败，启动已停止", e);
        }
    }

    /** 事务外物理空间回收：仅在 VACUUM + WAL 截断完成后推进至 SCHEMA_COMPACTED，失败时下次启动自动重试 */
    private void compactDatabase() {
        try {
            cpeJdbcTemplate.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) conn -> {
                try (java.sql.Statement stmt = conn.createStatement()) {
                    stmt.execute("PRAGMA auto_vacuum = INCREMENTAL");
                    stmt.execute("VACUUM");
                    stmt.execute("PRAGMA wal_checkpoint(TRUNCATE)");
                    stmt.execute("PRAGMA user_version = " + SCHEMA_COMPACTED);
                }
                return null;
            });
            Logs.info(Logs.Module.CPE, "template.pack 物理 VACUUM 空间回收完成", "版本", SCHEMA_COMPACTED);
        } catch (Exception ve) {
            Logs.warn(Logs.Module.CPE, "template.pack 瘦身后 VACUUM 跳过（下次启动将自动重试，不影响业务运行）", "原因", ve.getMessage());
        }
    }

    private long queryCount(String table) {
        Long n = cpeJdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        return n == null ? 0L : n;
    }

    /** 老库兼容：补齐 model_key（如 HS814V6_2.0.0.0）并建立索引 */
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
