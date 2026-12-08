/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.store;

import com.PilotACS.common.exception.BusinessException;

import com.PilotACS.common.log.Logs;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.IspVariant;
import com.PilotACS.cpe.redis.DeviceInfoCache;
import com.PilotACS.cpe.redis.ParamTreeCache;
import com.PilotACS.cpe.rpc.TaskPlanner;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/** CPE 存储访问层（MySQL 台账/任务 + SQLite 参数树/机型模板） */
@Repository
public class CpeStore {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TASK_PAYLOAD_PREFIX = "acs:cpe:task:payload:";
    private static final Duration TASK_PAYLOAD_TTL = Duration.ofHours(72);
    public static final long TASK_PAYLOAD_TTL_MS = TASK_PAYLOAD_TTL.toMillis();
    /** 任务执行载荷丢失/过期哨兵（避免回退 "{}" 导致空 SPV 被误判 success） */
    public static final String PAYLOAD_MISSING = "__MISSING_PAYLOAD__";

    /** SQLite 写事务串行锁（WAL 允许多连接并发读，写操作串行化避免 SQLITE_BUSY） */
    private final ReentrantLock sqliteWriteLock = new ReentrantLock();
    private final ReentrantLock[] paramWriteStripes = java.util.stream.IntStream.range(0, 1024)
            .mapToObj(i -> new ReentrantLock()).toArray(ReentrantLock[]::new);
    /** SQLite cpe_device_identity 全量回填完成标记（读取 PRAGMA user_version >= SCHEMA_MIGRATED 后缓存为 true） */
    private volatile boolean identityIndexReady = false;
    /** 机型参数树进程内只读缓存（key=modelId:updatedAt，saveModel/外部改库自动失效） */
    private final Map<String, Map<String, CpeParam>> modelParamCache = new ConcurrentHashMap<>();
    /** 在队/运行中任务完整执行载荷内存缓存（与 Redis 联动，终态立即销毁，MySQL cpe_task 只记简短中文摘要防爆库） */
    private final Map<Long, String> taskPayloadCache = Collections.synchronizedMap(
            new LinkedHashMap<>(1024, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, String> eldest) {
                    return size() > 32768;
                }
            });

    /** MySQL 主库（设备台账/任务） */
    private final JdbcTemplate jdbcTemplate;
    /** SQLite template.pack（参数树/机型模板） */
    private final JdbcTemplate cpeJdbcTemplate;
    /** SQLite 事务（整树重写用） */
    private final TransactionTemplate cpeTxTemplate;
    private final ParamTreeCache paramTreeCache;
    private final DeviceInfoCache deviceInfoCache;
    private final StringRedisTemplate cpeRedisTemplate;

    public CpeStore(@Qualifier("jdbcTemplate") JdbcTemplate jdbcTemplate,
                    @Qualifier("cpeJdbcTemplate") JdbcTemplate cpeJdbcTemplate,
                    @Qualifier("cpeTxTemplate") TransactionTemplate cpeTxTemplate,
                    ParamTreeCache paramTreeCache,
                    DeviceInfoCache deviceInfoCache,
                    @Qualifier("sessionStringRedisTemplate") StringRedisTemplate cpeRedisTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.cpeJdbcTemplate = cpeJdbcTemplate;
        this.cpeTxTemplate = cpeTxTemplate;
        this.paramTreeCache = paramTreeCache;
        this.deviceInfoCache = deviceInfoCache;
        this.cpeRedisTemplate = cpeRedisTemplate;
    }

    /** Inform 时一次性刷新设备台账 */
    public void upsertDevice(Map<String, Object> row) {
        long now = System.currentTimeMillis();
        Object sn = row.get("sn");
        Object oui = row.get("oui");
        Object manufacturer = row.get("manufacturer");
        Object productClass = row.get("product_class");
        Object hw = row.get("hardware_version");
        Object sw = row.get("software_version");
        Object crUrl = row.get("connection_request_url");
        Object cwmpVersion = row.get("cwmp_version");
        Object rootNode = row.get("root_node");
        Object lastInform = row.get("last_inform_ms");
        jdbcTemplate.update("""
                INSERT INTO cpe_device (sn, oui, manufacturer, product_class, hardware_version, software_version,
                                        connection_request_url, cwmp_version, root_node, status, last_inform_ms,
                                        created_at, updated_at)
                VALUES (?,?,?,?,?,?,?,?,?,'online',?,?,?)
                ON DUPLICATE KEY UPDATE
                    oui = COALESCE(?, oui),
                    manufacturer = COALESCE(?, manufacturer),
                    product_class = COALESCE(?, product_class),
                    hardware_version = COALESCE(?, hardware_version),
                    software_version = COALESCE(?, software_version),
                    connection_request_url = COALESCE(?, connection_request_url),
                    cwmp_version = COALESCE(?, cwmp_version),
                    root_node = COALESCE(?, root_node),
                    status = 'online', last_inform_ms = ?, updated_at = ?
                """,
                sn, oui, manufacturer, productClass, hw, sw, crUrl, cwmpVersion, rootNode,
                lastInform, now, now,
                oui, manufacturer, productClass, hw, sw, crUrl, cwmpVersion, rootNode, lastInform, now);
        if (sn != null) {
            deviceInfoCache.evict(String.valueOf(sn));
        }
    }

    /** Inform 事件码落台账 */
    public void markEvents(String sn, Long bootMs, Long bootstrapMs, Long periodicMs, Long valueChangeMs,
                           Long connReqMs, Long diagMs) {
        jdbcTemplate.update("""
                UPDATE cpe_device SET
                    last_boot_ms = COALESCE(?, last_boot_ms),
                    last_bootstrap_ms = COALESCE(?, last_bootstrap_ms),
                    last_periodic_ms = COALESCE(?, last_periodic_ms),
                    last_valuechange_ms = COALESCE(?, last_valuechange_ms),
                    last_connreq_ms = COALESCE(?, last_connreq_ms),
                    last_diag_ms = COALESCE(?, last_diag_ms),
                    updated_at = ?
                WHERE sn = ?
                """, bootMs, bootstrapMs, periodicMs, valueChangeMs, connReqMs, diagMs,
                System.currentTimeMillis(), sn);
    }

    /** 查单台设备台账（不存在返回 null，不再抛 EmptyResultDataAccessException） */
    public Map<String, Object> findDevice(String sn) {
        if (sn == null || sn.isBlank()) {
            return null;
        }
        List<Map<String, Object>> list = jdbcTemplate.queryForList("SELECT * FROM cpe_device WHERE sn = ? LIMIT 1", sn);
        return list.isEmpty() ? null : list.get(0);
    }

    private boolean isIdentityIndexReady() {
        if (identityIndexReady) {
            return true;
        }
        try {
            Integer ver = cpeJdbcTemplate.queryForObject("PRAGMA user_version", Integer.class);
            if (ver != null && ver >= com.PilotACS.cpe.config.CpeSchemaInitializer.SCHEMA_MIGRATED) {
                identityIndexReady = true;
                return true;
            }
        } catch (Exception ignore) {
        }
        return false;
    }

    /** MAC/LOID 参数值精确反查设备 SN（优先走已全量回填的 cpe_device_identity 索引表；未完成迁移前安全回退参数表） */
    public List<String> findSnsByParamValue(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        String raw = value.trim().toUpperCase(Locale.ROOT);
        String stripped = raw.replace(":", "").replace("-", "").trim();
        try {
            List<String> indexed = cpeJdbcTemplate.queryForList("""
                    SELECT DISTINCT device_sn FROM cpe_device_identity
                    WHERE norm_value = ? OR norm_value = ?
                    LIMIT 50
                    """, String.class, raw, stripped);
            if (!indexed.isEmpty()) {
                return indexed;
            }
            if (isIdentityIndexReady()) {
                return List.of();
            }
        } catch (Exception ignore) {
        }
        return cpeJdbcTemplate.queryForList("""
                SELECT DISTINCT device_sn FROM cpe_device_param
                WHERE value IS NOT NULL AND value <> ''
                  AND (UPPER(TRIM(value)) = ? OR REPLACE(REPLACE(UPPER(TRIM(value)), ':', ''), '-', '') = ?)
                  AND (path LIKE '%MACAddress' OR path LIKE '%LOID' OR path LIKE '%Loid'
                       OR path LIKE '%LogicalID' OR path LIKE '%UserInfo.UserName' OR path LIKE '%UserInfo.UserId'
                       OR path LIKE '%SerialNumber')
                  AND path NOT LIKE '%.Hosts.Host.%'
                  AND path NOT LIKE '%.AssociatedDevice.%'
                LIMIT 50
                """, String.class, raw, stripped);
    }

    /** 按单设备主键索引读取自身身份标识（MAC/LOID/LogicalID/UserId），避免 Inform 时全表扫 SQLite */
    public List<String> findIdentityValues(String sn) {
        if (sn == null || sn.isBlank()) {
            return List.of();
        }
        return cpeJdbcTemplate.queryForList("""
                SELECT DISTINCT value FROM cpe_device_param
                WHERE device_sn = ? AND value IS NOT NULL AND value <> ''
                  AND (path LIKE '%MACAddress' OR path LIKE '%LOID' OR path LIKE '%Loid'
                       OR path LIKE '%LogicalID' OR path LIKE '%UserInfo.UserName' OR path LIKE '%UserInfo.UserId')
                  AND path NOT LIKE '%.Hosts.Host.%'
                  AND path NOT LIKE '%.AssociatedDevice.%'
                LIMIT 30
                """, String.class, sn);
    }

    /** 房间号反查设备 SN */
    public List<String> findSnsByRoom(String room) {
        return jdbcTemplate.queryForList(
                "SELECT sn FROM cpe_device WHERE room_no LIKE ? LIMIT 500",
                String.class, "%" + room + "%");
    }

    public boolean deviceExists(String sn) {
        Integer n = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM cpe_device WHERE sn = ?", Integer.class, sn);
        return n != null && n > 0;
    }

    /** 设备分页 */
    public List<Map<String, Object>> pageDevices(String where, Object[] args, String orderBy, int offset, int size) {
        String sql = "SELECT * FROM cpe_device " + where
                + (orderBy == null ? "" : " ORDER BY " + orderBy)
                + " LIMIT ? OFFSET ?";
        Object[] all = args == null ? new Object[]{size, offset}
                : java.util.Arrays.copyOf(args, args.length + 2);
        if (args != null) {
            all[args.length] = size;
            all[args.length + 1] = offset;
        }
        return jdbcTemplate.queryForList(sql, all);
    }

    public int countDevices(String where, Object[] args) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cpe_device " + where, Integer.class, args);
        return n == null ? 0 : n;
    }

    public Map<String, Integer> deviceStat() {
        return deviceStat(null);
    }

    public Map<String, Integer> deviceStat(Set<String> hiddenSns) {
        StringBuilder extra = new StringBuilder();
        List<Object> args = new ArrayList<>();
        if (hiddenSns != null && !hiddenSns.isEmpty()) {
            extra.append("sn NOT IN (");
            int idx = 0;
            for (String s : hiddenSns) {
                if (idx++ > 0) extra.append(',');
                extra.append('?');
                args.add(s);
            }
            extra.append(')');
        }
        Object[] argArr = args.isEmpty() ? null : args.toArray();
        String whereAll = extra.isEmpty() ? "" : " WHERE " + extra;
        String whereOnline = extra.isEmpty() ? " WHERE status = 'online'" : " WHERE status = 'online' AND " + extra;
        String whereOffline = extra.isEmpty() ? " WHERE status <> 'online'" : " WHERE status <> 'online' AND " + extra;
        Map<String, Integer> out = new LinkedHashMap<>();
        out.put("total", countDevices(whereAll, argArr));
        out.put("online", countDevices(whereOnline, argArr));
        out.put("offline", countDevices(whereOffline, argArr));
        return out;
    }

    public List<Map<String, Object>> onlineDevices() {
        return jdbcTemplate.queryForList(
                "SELECT * FROM cpe_device WHERE status = 'online' ORDER BY last_inform_ms DESC");
    }

    /** 超时未上报的设备翻成离线 */
    public void markOfflineStale(long deadlineMs) {
        jdbcTemplate.update("""
                UPDATE cpe_device SET status='offline', updated_at=?
                WHERE status='online' AND (last_inform_ms IS NULL OR last_inform_ms < ?)
                """, System.currentTimeMillis(), deadlineMs);
    }

    public void updateDeviceColumns(String sn, Map<String, Object> cols) {
        if (cols.isEmpty()) {
            return;
        }
        StringBuilder set = new StringBuilder();
        List<Object> args = new ArrayList<>();
        cols.forEach((k, v) -> {
            if (!set.isEmpty()) {
                set.append(", ");
            }
            set.append(k).append(" = ?");
            args.add(v);
        });
        set.append(", updated_at = ?");
        args.add(System.currentTimeMillis());
        args.add(sn);
        jdbcTemplate.update("UPDATE cpe_device SET " + set + " WHERE sn = ?", args.toArray());
        deviceInfoCache.evict(sn);
    }

    /** 保存业务快照（整份 JSON 覆盖） */
    public void saveSnapshot(String sn, String json) {
        jdbcTemplate.update("""
                INSERT INTO cpe_device_snapshot (sn, snapshot_json, updated_at) VALUES (?,?,?)
                ON DUPLICATE KEY UPDATE snapshot_json = VALUES(snapshot_json), updated_at = VALUES(updated_at)
                """, sn, json, System.currentTimeMillis());
    }

    public String findSnapshot(String sn) {
        List<String> list = jdbcTemplate.queryForList(
                "SELECT snapshot_json FROM cpe_device_snapshot WHERE sn = ?", String.class, sn);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 批量读取业务快照（消除 businessBatch N+1） */
    public Map<String, String> findSnapshotsBatch(Collection<String> sns) {
        Map<String, String> out = new LinkedHashMap<>();
        if (sns == null || sns.isEmpty()) {
            return out;
        }
        List<String> list = new ArrayList<>(new LinkedHashSet<>(sns));
        String placeholders = String.join(",", java.util.Collections.nCopies(list.size(), "?"));
        jdbcTemplate.query(
                "SELECT sn, snapshot_json FROM cpe_device_snapshot WHERE sn IN (" + placeholders + ")",
                rs -> { out.put(rs.getString(1), rs.getString(2)); },
                list.toArray());
        return out;
    }

    /** 批量读取完整设备台账行（供 businessBatch / export 复用） */
    public Map<String, Map<String, Object>> findDevicesBatch(Collection<String> sns) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (sns == null || sns.isEmpty()) {
            return out;
        }
        List<String> list = new ArrayList<>(new LinkedHashSet<>(sns));
        String placeholders = String.join(",", java.util.Collections.nCopies(list.size(), "?"));
        for (Map<String, Object> row : jdbcTemplate.queryForList(
                "SELECT * FROM cpe_device WHERE sn IN (" + placeholders + ")", list.toArray())) {
            Object sn = row.get("sn");
            if (sn != null) {
                out.put(String.valueOf(sn), row);
            }
        }
        return out;
    }

    /** 初始化下发是否已完成（无签名兼容旧调用） */
    public boolean isInitProvisioned(String sn) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cpe_device WHERE sn = ? AND init_provisioned = 1", Integer.class, sn);
        return n != null && n > 0;
    }

    /** 初始化下发是否已完成且与当前 CR/周期配置签名一致 */
    public boolean isInitProvisioned(String sn, String expectedSig) {
        if (expectedSig == null || expectedSig.isBlank()) {
            return isInitProvisioned(sn);
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT init_provisioned, init_provisioned_sig FROM cpe_device WHERE sn = ? LIMIT 1", sn);
        if (rows.isEmpty()) {
            return false;
        }
        Object flag = rows.get(0).get("init_provisioned");
        if (!(flag instanceof Number n) || n.intValue() != 1) {
            return false;
        }
        Object sig = rows.get(0).get("init_provisioned_sig");
        return expectedSig.equals(sig);
    }

    /** 若设备已按指定配置签名完成初始化下发，返回落库毫秒时间戳（否则返回 null） */
    public Long findInitProvisionedAt(String sn, String expectedSig) {
        if (sn == null || sn.isBlank() || expectedSig == null || expectedSig.isBlank()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT init_provisioned, init_provisioned_sig, init_provisioned_at FROM cpe_device WHERE sn = ? LIMIT 1", sn);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> r = rows.get(0);
        Object flag = r.get("init_provisioned");
        if (!(flag instanceof Number n) || n.intValue() != 1) {
            return null;
        }
        if (!expectedSig.equals(r.get("init_provisioned_sig"))) {
            return null;
        }
        Object at = r.get("init_provisioned_at");
        return at instanceof Number t ? t.longValue() : 0L;
    }

    /** 标记初始化下发完成 */
    public void markInitProvisioned(String sn) {
        markInitProvisioned(sn, null);
    }

    /** 标记初始化下发完成并记录配置摘要 */
    public void markInitProvisioned(String sn, String sig) {
        long now = System.currentTimeMillis();
        jdbcTemplate.update(
                "UPDATE cpe_device SET init_provisioned = 1, init_provisioned_at = ?, init_provisioned_sig = COALESCE(?, init_provisioned_sig), updated_at = ? WHERE sn = ?",
                now, sig, now, sn);
        deviceInfoCache.evict(sn);
    }

    /** 恢复出厂待复位哨兵签名（防复位完成前的周期/反踢 Inform 提前重下发初始化，导致真正 0 BOOTSTRAP 被误判跳过） */
    public static final String INIT_SIG_PENDING_RESET = "PENDING_RESET";

    /** 恢复出厂后重置初始化标记 */
    public void clearInitProvisioned(String sn) {
        jdbcTemplate.update(
                "UPDATE cpe_device SET init_provisioned = 0, init_provisioned_at = NULL, init_provisioned_sig = NULL, updated_at = ? WHERE sn = ?",
                System.currentTimeMillis(), sn);
        deviceInfoCache.evict(sn);
    }

    /** 受理 FactoryReset 后标记待复位状态（持久化到 MySQL，跨进程重启仍有效） */
    public void markInitPendingReset(String sn) {
        long now = System.currentTimeMillis();
        jdbcTemplate.update(
                "UPDATE cpe_device SET init_provisioned = 0, init_provisioned_at = ?, init_provisioned_sig = ?, updated_at = ? WHERE sn = ?",
                now, INIT_SIG_PENDING_RESET, now, sn);
        deviceInfoCache.evict(sn);
    }

    /** 查询设备是否处于恢复出厂待复位窗口，返回标记毫秒时间戳（否则返回 null） */
    public Long findPendingResetAt(String sn) {
        if (sn == null || sn.isBlank()) {
            return null;
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT init_provisioned, init_provisioned_sig, init_provisioned_at FROM cpe_device WHERE sn = ? LIMIT 1", sn);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> r = rows.get(0);
        Object flag = r.get("init_provisioned");
        if (flag instanceof Number n && n.intValue() != 0) {
            return null;
        }
        if (!INIT_SIG_PENDING_RESET.equals(r.get("init_provisioned_sig"))) {
            return null;
        }
        Object at = r.get("init_provisioned_at");
        return at instanceof Number t ? t.longValue() : 0L;
    }

    private static final String DEVICE_BRIEF_COLS =
            "sn, oui, manufacturer, product_class, software_version, isp, status, last_inform_ms, connection_request_url";

    /** 按 SN 批量取台账 */
    public List<Map<String, Object>> devicesBySns(java.util.Collection<String> sns) {
        if (sns == null || sns.isEmpty()) {
            return List.of();
        }
        StringBuilder in = new StringBuilder();
        Object[] args = new Object[sns.size()];
        int i = 0;
        for (String sn : sns) {
            if (i > 0) {
                in.append(',');
            }
            in.append('?');
            args[i++] = sn;
        }
        return jdbcTemplate.queryForList(
                "SELECT " + DEVICE_BRIEF_COLS + " FROM cpe_device WHERE sn IN (" + in + ")", args);
    }

    /** 全量台账简要 */
    public List<Map<String, Object>> allDevices() {
        return jdbcTemplate.queryForList(
                "SELECT " + DEVICE_BRIEF_COLS + " FROM cpe_device ORDER BY last_inform_ms DESC");
    }

    /** 存量参数树（走 Redis 缓存） */
    public Map<String, CpeParam> loadParams(String sn) {
        return paramTreeCache.getOrLoad(sn, this::loadParamsFromDb);
    }

    private Map<String, CpeParam> loadParamsFromDb(String sn) {
        Map<String, CpeParam> out = new LinkedHashMap<>();
        cpeJdbcTemplate.query(
                "SELECT path, value, value_type, object, writable, ts FROM cpe_device_param WHERE device_sn = ?",
                rs -> {
                    out.put(rs.getString(1), new CpeParam(rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getInt(4) == 1, rs.getInt(5) == 1, rs.getLong(6)));
                }, sn);
        return out;
    }

    /** 参数树落库（严格经 ParamTreeFilter 过滤仅保留 6 大核心业务参数树，剔除 TS_UNKNOWN 模板骨架与全量噪声；纯 CPU 过滤移到全局写锁外并跳过空提交） */
    public void saveDeviceParams(String sn, Map<String, CpeParam> all, Set<String> dirty, boolean fullSync,
                                 Set<String> tombstones) {
        ReentrantLock deviceLock = paramWriteStripes[Math.floorMod(sn.hashCode(), paramWriteStripes.length)];
        deviceLock.lock();
        try {
            prepareAndSaveDeviceParams(sn, all, dirty, fullSync, tombstones);
        } finally {
            deviceLock.unlock();
        }
    }

    private void prepareAndSaveDeviceParams(String sn, Map<String, CpeParam> all, Set<String> dirty,
                                             boolean fullSync, Set<String> tombstones) {
        List<CpeParam> changed = fullSync
                ? ParamTreeFilter.filterDeviceParams(all == null ? List.of() : all.values())
                : (dirty != null && !dirty.isEmpty() && all != null)
                ? ParamTreeFilter.filterDirtyDeviceParams(all, dirty)
                : List.of();
        boolean hasTombstones = tombstones != null && !tombstones.isEmpty();
        if (!fullSync && changed.isEmpty() && !hasTombstones) {
            return;
        }
        // 空的权威树不能证明设备已无参数，连身份索引也必须保留；若同批带墓碑，则降级跳过整表清空并继续落墓碑。
        boolean effectiveFullSync = fullSync;
        if (fullSync && changed.isEmpty()) {
            Integer count = cpeJdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM cpe_device_param WHERE device_sn = ?", Integer.class, sn);
            if (count != null && count > 0) {
                Logs.warn(Logs.Module.CPE_PUSH, "全量参数过滤后为空，保留已有参数与身份索引", "sn", sn, "原行数", count);
            }
            if (!hasTombstones) {
                return;
            }
            effectiveFullSync = false;
        }
        Set<String> coveredObjs = changed.isEmpty() ? Set.of() : ParamTreeFilter.coveredNonEssentialAncestors(changed);
        boolean needIdentityRebuild = effectiveFullSync || hasIdentityPath(dirty) || hasIdentityPath(tombstones);
        List<Object[]> paramBatch = prepareParamBatch(sn, changed);
        List<Object[]> identityBatch = List.of();
        if (needIdentityRebuild) {
            Map<String, CpeParam> identities = effectiveFullSync ? new LinkedHashMap<>() : loadIdentityParams(sn);
            for (CpeParam param : changed) {
                identities.put(param.path(), param);
            }
            if (!effectiveFullSync && hasTombstones) {
                tombstones.forEach(identities::remove);
            }
            identityBatch = extractIdentityRows(sn, identities.values());
        }
        List<Object[]> preparedIdentities = identityBatch;
        List<Object[]> tombBatch = hasTombstones
                ? tombstones.stream().map(p -> new Object[]{sn, p}).toList()
                : List.of();
        List<Object[]> coveredBatch = coveredObjs.isEmpty()
                ? List.of()
                : coveredObjs.stream().map(p -> new Object[]{sn, p}).toList();

        final boolean wipeBeforeInsert = effectiveFullSync;
        long waitingAt = System.nanoTime();
        sqliteWriteLock.lock();
        long lockedAt = System.nanoTime();
        try {
            cpeTxTemplate.executeWithoutResult(st -> {
                if (wipeBeforeInsert) {
                    cpeJdbcTemplate.update("DELETE FROM cpe_device_param WHERE device_sn = ?", sn);
                }
                if (!changed.isEmpty()) {
                    insertParamBatch(paramBatch);
                    if (!coveredBatch.isEmpty()) {
                        cpeJdbcTemplate.batchUpdate(
                                "DELETE FROM cpe_device_param WHERE device_sn = ? AND path = ? AND object = 1",
                                coveredBatch);
                    }
                }
                if (!tombBatch.isEmpty()) {
                    cpeJdbcTemplate.batchUpdate(
                            "DELETE FROM cpe_device_param WHERE device_sn = ? AND path = ?",
                            tombBatch);
                }
                if (needIdentityRebuild) {
                    cpeJdbcTemplate.update("DELETE FROM cpe_device_identity WHERE device_sn = ?", sn);
                    if (!preparedIdentities.isEmpty()) {
                        cpeJdbcTemplate.batchUpdate(
                                "INSERT OR IGNORE INTO cpe_device_identity (device_sn, kind, norm_value) VALUES (?,?,?)",
                                preparedIdentities);
                    }
                }
            });
        } finally {
            long finishedAt = System.nanoTime();
            sqliteWriteLock.unlock();
            long waitMs = (lockedAt - waitingAt) / 1_000_000;
            long holdMs = (finishedAt - lockedAt) / 1_000_000;
            if (waitMs > 1000 || holdMs > 1000) {
                Logs.warn(Logs.Module.CPE_PUSH, "SQLite 参数写锁耗时", "sn", sn, "waitMs", waitMs, "holdMs", holdMs);
            }
        }
        paramTreeCache.evict(sn);
    }

    /** 同 SN 准备与提交串行，身份读取及 CPU 处理不占用全局 SQLite 写锁。 */
    private Map<String, CpeParam> loadIdentityParams(String sn) {
        List<CpeParam> currentRows = cpeJdbcTemplate.query("""
                SELECT path, value FROM cpe_device_param
                WHERE device_sn = ? AND value IS NOT NULL AND value <> ''
                  AND (path LIKE '%MACAddress' OR path LIKE '%LOID' OR path LIKE '%Loid'
                       OR path LIKE '%LogicalID' OR path LIKE '%UserInfo.UserName' OR path LIKE '%UserInfo.UserId'
                       OR path LIKE '%SerialNumber')
                  AND path NOT LIKE '%.Hosts.Host.%'
                  AND path NOT LIKE '%.AssociatedDevice.%'
                """, (rs, rowNum) -> new CpeParam(rs.getString(1), rs.getString(2), null, false, false, 1L), sn);
        Map<String, CpeParam> result = new LinkedHashMap<>();
        currentRows.forEach(param -> result.put(param.path(), param));
        return result;
    }

    private static boolean hasIdentityPath(Collection<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return false;
        }
        for (String path : paths) {
            if (isIdentityParamPath(path)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isIdentityParamPath(String path) {
        if (path == null || path.isEmpty() || path.contains(".Hosts.Host.") || path.contains(".AssociatedDevice.")) {
            return false;
        }
        return identityKind(path) != null;
    }

    /** 从实测参数集合抽取规范化身份索引行（供落库实时维护与老库迁移回填共用同一口径） */
    public static List<Object[]> extractIdentityRows(String sn, Iterable<CpeParam> params) {
        List<Object[]> batch = new ArrayList<>();
        if (sn == null || sn.isBlank() || params == null) {
            return batch;
        }
        Set<String> dedup = new LinkedHashSet<>();
        for (CpeParam p : params) {
            if (p == null || p.path() == null || p.ts() == CpeParam.TS_UNKNOWN
                    || p.value() == null || p.value().isBlank()) {
                continue;
            }
            String path = p.path();
            if (!isIdentityParamPath(path)) {
                continue;
            }
            String kind = identityKind(path);
            String raw = p.value().trim().toUpperCase(Locale.ROOT);
            String stripped = raw.replace(":", "").replace("-", "").trim();
            if (!raw.isEmpty() && dedup.add(kind + "\0" + raw)) {
                batch.add(new Object[]{sn, kind, raw});
            }
            if (!stripped.isEmpty() && !stripped.equals(raw) && dedup.add(kind + "\0" + stripped)) {
                batch.add(new Object[]{sn, kind, stripped});
            }
        }
        return batch;
    }

    private static String identityKind(String path) {
        if (path.endsWith("MACAddress")) return "MAC";
        if (path.endsWith("LOID") || path.endsWith("Loid") || path.endsWith("LogicalID")
                || path.endsWith("UserInfo.UserName") || path.endsWith("UserInfo.UserId")) return "LOID";
        if (path.endsWith("SerialNumber")) return "SN";
        return null;
    }

    private List<Object[]> prepareParamBatch(String sn, Iterable<CpeParam> params) {
        List<Object[]> batch = new ArrayList<>();
        for (CpeParam p : params) {
            if (p == null || p.path() == null || p.ts() == CpeParam.TS_UNKNOWN || !ParamTreeFilter.keep(p.path())) {
                continue;
            }
            batch.add(new Object[]{sn, p.path(), p.value(), p.type(), p.object() ? 1 : 0, p.writable() ? 1 : 0, p.ts()});
        }
        return batch;
    }

    private void insertParamBatch(List<Object[]> batch) {
        if (!batch.isEmpty()) {
            cpeJdbcTemplate.batchUpdate("""
                    INSERT INTO cpe_device_param (device_sn, path, value, value_type, object, writable, ts)
                    VALUES (?,?,?,?,?,?,?)
                    ON CONFLICT(device_sn, path) DO UPDATE SET
                        value=excluded.value, value_type=excluded.value_type, object=excluded.object,
                        writable=excluded.writable, ts=excluded.ts
                    """, batch);
        }
    }

    /** 按主键前缀直接读取单台设备反向连接账密（避免 TaskDispatcher 两次反序列化整棵参数树） */
    public Map<String, String> findCrCredentials(String sn) {
        Map<String, String> out = new LinkedHashMap<>();
        if (sn == null || sn.isBlank()) {
            return out;
        }
        cpeJdbcTemplate.query("""
                SELECT path, value FROM cpe_device_param
                WHERE device_sn = ?
                  AND (path LIKE '%ManagementServer.ConnectionRequestUsername'
                       OR path LIKE '%ManagementServer.ConnectionRequestPassword')
                  AND value IS NOT NULL
                """, rs -> {
            String path = rs.getString(1);
            String val = rs.getString(2);
            if (path.endsWith("ConnectionRequestUsername") && !val.isBlank()) {
                out.putIfAbsent("username", val);
            } else if (path.endsWith("ConnectionRequestPassword")) {
                out.putIfAbsent("password", val);
            }
        }, sn);
        return out;
    }

    /** 台账页派生字段用的少量参数（单设备） */
    public Map<String, String> loadBizParams(String sn) {
        if (sn == null || sn.isBlank()) {
            return Map.of();
        }
        return loadBizParamsBatch(List.of(sn)).getOrDefault(sn, Map.of());
    }

    /** 查询当前存在有效光功率数据的全部 SN 集合（与列表展示口径完全一致，供 /device/page optic=ok|none 精准分页筛选） */
    public Set<String> findSnsWithOpticalData() {
        Map<String, Map<String, String>> bySn = new LinkedHashMap<>();
        cpeJdbcTemplate.query("""
                SELECT device_sn, path, value FROM cpe_device_param
                WHERE value IS NOT NULL AND value <> ''
                  AND (LOWER(path) LIKE '%rxpower' OR path LIKE '%SignalLevel')
                """, rs -> {
            bySn.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>())
                    .putIfAbsent(rs.getString(2), rs.getString(3));
        });
        Set<String> valid = new LinkedHashSet<>();
        for (Map.Entry<String, Map<String, String>> e : bySn.entrySet()) {
            Map.Entry<String, String> picked = com.PilotACS.cpe.service.BusinessSnapshotService.pickRxPowerEntry(e.getValue());
            if (picked != null && com.PilotACS.cpe.service.BusinessSnapshotService.formatRxPowerText(picked.getKey(), picked.getValue()) != null) {
                valid.add(e.getKey());
            }
        }
        return valid;
    }

    /** 批量读取多台设备的台账派生参数（消除列表/工单/分组 N+1 SQLite 查询，兼容 RXPower 大小写） */
    public Map<String, Map<String, String>> loadBizParamsBatch(Collection<String> sns) {
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        if (sns == null || sns.isEmpty()) {
            return out;
        }
        List<String> unique = new ArrayList<>(new LinkedHashSet<>(sns));
        // 分批每 200 台避免超 SQLite SQL 参数上限
        for (int start = 0; start < unique.size(); start += 200) {
            List<String> chunk = unique.subList(start, Math.min(start + 200, unique.size()));
            String placeholders = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
            cpeJdbcTemplate.query("""
                    SELECT device_sn, path, value FROM cpe_device_param
                    WHERE device_sn IN (""" + placeholders + """
                    ) AND value IS NOT NULL AND value <> '' AND (
                        path LIKE '%MACAddress' OR path LIKE '%ExternalIPAddress'
                        OR path LIKE '%UpTime' OR path LIKE '%.Mode'
                        OR path LIKE '%WANAccessType' OR path LIKE '%DeviceInfo.AccessType'
                        OR path LIKE '%UpPortMode' OR LOWER(path) LIKE '%ponmode'
                        OR LOWER(path) LIKE '%pontype'
                        OR LOWER(path) LIKE '%rxpower' OR path LIKE '%SignalLevel')
                    """, rs -> {
                out.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>())
                        .putIfAbsent(rs.getString(2), rs.getString(3));
            }, chunk.toArray());
        }
        return out;
    }

    /** 生成型号+固件版本命名键（如 HS814V6_2.0.0.0） */
    public static String buildModelKey(String model, String version) {
        String m = model == null ? "" : model.trim();
        String v = version == null ? "" : version.trim();
        if (m.isEmpty()) {
            return v;
        }
        return v.isEmpty() ? m : (m + "_" + v);
    }

    /** 是否属于密码/密钥类敏感叶子（不写入 cpe_task 明文、不做 SPV 回读校验、空串读回不覆盖已有非空值） */
    public static boolean isSecretLeaf(String path) {
        if (path == null || path.isBlank()) {
            return false;
        }
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.contains("password") || lower.contains("presharedkey")
                || lower.contains("keypassphrase") || lower.contains("wepkey")
                || lower.contains("passphrase") || lower.contains("secret")
                || lower.contains("pincode") || lower.contains("sharedkey");
    }

    /** 是否属于硬件/射频/拓扑接线结构描述类叶子（同型号同版本共享，不含设备私密账密与地址） */
    public static boolean isStructuralHintLeaf(String path) {
        if (path == null || path.endsWith(".")) {
            return false;
        }
        int dot = path.lastIndexOf('.');
        String leaf = dot < 0 ? path : path.substring(dot + 1);
        return leaf.equalsIgnoreCase("Standard")
                || leaf.equalsIgnoreCase("X_HW_Standard")
                || leaf.equalsIgnoreCase("SupportedStandards")
                || leaf.equalsIgnoreCase("X_HW_SupportedStandards")
                || leaf.equalsIgnoreCase("OperatingStandards")
                || leaf.equalsIgnoreCase("PossibleChannels")
                || leaf.equalsIgnoreCase("OperatingFrequencyBand")
                || leaf.equalsIgnoreCase("SupportedFrequencyBands")
                || leaf.equalsIgnoreCase("X_HW_RFBand")
                || leaf.equalsIgnoreCase("X_CMCC_RFBand")
                || leaf.equalsIgnoreCase("X_CT-COM_RFBand")
                || leaf.equalsIgnoreCase("X_CU_RFBand")
                || leaf.equalsIgnoreCase("RFBand")
                || leaf.equalsIgnoreCase("X_HW_WiFiBand")
                || leaf.equalsIgnoreCase("X_CMCC_WiFiBand")
                || leaf.equalsIgnoreCase("WiFiBand")
                || leaf.equalsIgnoreCase("WirelessMode")
                || leaf.equalsIgnoreCase("WiFiMode")
                || leaf.equalsIgnoreCase("X_HW_WLANForGuest")
                || leaf.equalsIgnoreCase("PossibleConnectionTypes")
                || leaf.equalsIgnoreCase("MaxBitRate")
                || leaf.equalsIgnoreCase("X_HW_MaxBitRate")
                || leaf.equalsIgnoreCase("BeaconType")
                || leaf.equalsIgnoreCase("SSIDReference")
                || leaf.equalsIgnoreCase("LowerLayers")
                || leaf.equalsIgnoreCase("Upstream");
    }

    /** 模板参数默认保留值：结构/接线/协议枚举提示叶子保留；承载 TR069 的管理通道标记保留防止误删 */
    public static String seededModelValue(CpeParam p) {
        if (p == null || p.path() == null || p.path().endsWith(".") || isSecretLeaf(p.path())) {
            return null;
        }
        if (isStructuralHintLeaf(p.path())) {
            return p.value();
        }
        if (p.value() == null || p.value().isBlank()) {
            return null;
        }
        int dot = p.path().lastIndexOf('.');
        String leaf = dot < 0 ? p.path() : p.path().substring(dot + 1);
        String leafLower = leaf.toLowerCase(Locale.ROOT);
        if (leafLower.contains("servicelist") && p.value().toUpperCase(Locale.ROOT).contains("TR069")) {
            return p.value();
        }
        if (leafLower.endsWith("ipmode")) {
            String trimmed = p.value().trim();
            if (trimmed.matches("(?i)[123]|IPv4|IPv6|Both")) {
                return trimmed;
            }
        }
        return null;
    }

    /** 首次上线命中已适配机型时，将模板参数骨架补入设备参数树（ts=TS_UNKNOWN 标记骨架，不覆盖设备已有真实值） */
    public void seedStructureParams(String sn, Map<String, CpeParam> modelParams) {
        if (sn == null || sn.isBlank() || modelParams == null || modelParams.isEmpty()) {
            return;
        }
        sqliteWriteLock.lock();
        try {
            cpeTxTemplate.executeWithoutResult(st -> {
                List<Object[]> batch = new ArrayList<>(modelParams.size());
                for (CpeParam p : modelParams.values()) {
                    if (p == null || !ParamTreeFilter.keep(p.path())) {
                        continue;
                    }
                    String val = seededModelValue(p);
                    batch.add(new Object[]{sn, p.path(), val, p.type(), p.object() ? 1 : 0, p.writable() ? 1 : 0, CpeParam.TS_UNKNOWN});
                }
                if (!batch.isEmpty()) {
                    cpeJdbcTemplate.batchUpdate("""
                            INSERT INTO cpe_device_param (device_sn, path, value, value_type, object, writable, ts)
                            VALUES (?,?,?,?,?,?,?)
                            ON CONFLICT(device_sn, path) DO NOTHING
                            """, batch);
                }
            });
        } finally {
            sqliteWriteLock.unlock();
        }
        paramTreeCache.evict(sn);
    }

    /** 保存机型模板（单事务覆盖 cpe_model + cpe_model_param，model_key = 型号_版本；开源版仅供云端已审核参数树落库） */
    public long saveModel(String brand, String model, String version, String isp, String ispVersion,
                          String rootNode, String capabilityJson, String sourceSn, Map<String, CpeParam> params) {
        long now = System.currentTimeMillis();
        String normBrand = brand == null ? "" : brand.trim().toLowerCase(Locale.ROOT);
        String normModel = model == null ? "" : model.trim();
        String normVersion = version == null ? "" : version.trim();
        String normIsp = isp == null || isp.isBlank() ? "COMMON" : isp.trim().toUpperCase(Locale.ROOT);
        String modelKey = buildModelKey(normModel, normVersion);
        String whereSql = " FROM cpe_model WHERE LOWER(brand)=LOWER(?) AND LOWER(model)=LOWER(?)"
                + " AND LOWER(version)=LOWER(?) AND UPPER(isp)=UPPER(?)";

        sqliteWriteLock.lock();
        Long mid;
        try {
            mid = cpeTxTemplate.execute(st -> {
                List<Map<String, Object>> existing = cpeJdbcTemplate.queryForList("SELECT id, source_sn" + whereSql,
                        normBrand, normModel, normVersion, normIsp);
                if ("cloud".equals(sourceSn) && existing.stream().anyMatch(row -> !"cloud".equals(row.get("source_sn")))) {
                    throw new BusinessException(409, "云端机型参数不能覆盖本地模板");
                }
                long id;
                if (existing.isEmpty()) {
                    cpeJdbcTemplate.update("""
                            INSERT INTO cpe_model (model_key, brand, model, version, isp, isp_version, root_node,
                                                   capability_json, source_sn, status, created_at, updated_at)
                            VALUES (?,?,?,?,?,?,?,?,?, 'ready', ?, ?)
                            """, modelKey, normBrand, normModel, normVersion, normIsp, ispVersion,
                            rootNode, capabilityJson, sourceSn, now, now);
                    id = cpeJdbcTemplate.queryForObject("SELECT id" + whereSql, Long.class, normBrand, normModel, normVersion, normIsp);
                } else {
                    id = ((Number) existing.get(0).get("id")).longValue();
                    cpeJdbcTemplate.update("""
                            UPDATE cpe_model SET model_key=?, isp_version=?, root_node=?, capability_json=?, source_sn=?,
                                                  status='ready', updated_at=? WHERE id=?
                            """, modelKey, ispVersion, rootNode, capabilityJson, sourceSn, now, id);
                }
                cpeJdbcTemplate.update("DELETE FROM cpe_model_param WHERE model_id = ?", id);
                List<Object[]> batch = new ArrayList<>();
                for (CpeParam p : params.values()) {
                    if (p == null || !ParamTreeFilter.keep(p.path())) {
                        continue;
                    }
                    batch.add(new Object[]{id, p.path(), seededModelValue(p), p.type(), p.object() ? 1 : 0, p.writable() ? 1 : 0});
                }
                if (!batch.isEmpty()) {
                    cpeJdbcTemplate.batchUpdate("""
                            INSERT INTO cpe_model_param (model_id, path, value, value_type, object, writable)
                            VALUES (?,?,?,?,?,?)
                            ON CONFLICT(model_id, path) DO UPDATE SET
                                value=excluded.value, value_type=excluded.value_type,
                                object=excluded.object, writable=excluded.writable
                            """, batch);
                }
                if (countModelParams(id) < 20) {
                    throw new BusinessException(422, "机型参数树过滤后不足 20 条");
                }
                return id;
            });
        } finally {
            sqliteWriteLock.unlock();
        }
        if (mid != null && mid > 0) {
            String prefix = mid + ":";
            modelParamCache.keySet().removeIf(k -> k.startsWith(prefix));
        }
        return mid == null ? 0L : mid;
    }

    public int countModelParams(long modelId) {
        Integer n = cpeJdbcTemplate.queryForObject("SELECT COUNT(*) FROM cpe_model_param WHERE model_id = ?",
                Integer.class, modelId);
        return n == null ? 0 : n;
    }

    /** 机型入库后：取消台账同品牌+同型号+同版本设备遗留排队探测，并仅在台账 isp 为空时补全运营商（不写 MySQL 适配关联字段） */
    public int bindMatchingDevicesToModel(String brand, String model, String version, String isp,
                                          long modelId, String sourceSn) {
        if (model == null || model.isBlank() || version == null || version.isBlank()) {
            return 0;
        }
        long now = System.currentTimeMillis();
        List<String> ispCodes = new ArrayList<>(IspVariant.candidateCodes(isp));
        StringBuilder ispCond = new StringBuilder("(isp IS NULL OR isp = ''");
        for (int i = 0; i < ispCodes.size(); i++) {
            ispCond.append(" OR UPPER(isp) = UPPER(?)");
        }
        ispCond.append(')');
        boolean hasBrand = brand != null && !brand.isBlank();
        String brandCond = hasBrand ? " AND (manufacturer IS NULL OR manufacturer = '' OR LOWER(manufacturer) = LOWER(?))" : "";

        List<Object> selectArgs = new ArrayList<>();
        selectArgs.add(model.trim());
        selectArgs.add(version.trim());
        selectArgs.addAll(ispCodes);
        if (hasBrand) {
            selectArgs.add(brand.trim());
        }
        List<String> matchedSns = jdbcTemplate.queryForList("""
                SELECT sn FROM cpe_device
                WHERE LOWER(product_class) = LOWER(?) AND LOWER(software_version) = LOWER(?)
                  AND """ + ispCond + brandCond, String.class, selectArgs.toArray());

        String canonIsp = IspVariant.canonical(isp);
        IspVariant ispVar = IspVariant.of(isp);
        if (canonIsp != null && !canonIsp.isBlank() && ispVar != null && ispVar.isCarrier()) {
            List<Object> updateArgs = new ArrayList<>(List.of(canonIsp, now, model.trim(), version.trim()));
            if (hasBrand) {
                updateArgs.add(brand.trim());
            }
            jdbcTemplate.update("""
                    UPDATE cpe_device
                    SET isp = ?, updated_at = ?
                    WHERE LOWER(product_class) = LOWER(?) AND LOWER(software_version) = LOWER(?)
                      AND (isp IS NULL OR isp = '')""" + brandCond, updateArgs.toArray());
        }
        for (String s : matchedSns) {
            deviceInfoCache.evict(s);
            cancelQueuedTasksByType(s, TaskPlanner.TYPE_ADAPT_PROBE, "同型号固件已从云端入库，自动取消排队探测");
        }
        Logs.info(Logs.Module.CPE, "机型模板入库后关联同型号设备", "模板id", modelId, "来源", sourceSn,
                "关联设备数", matchedSns.size());
        return matchedSns.size();
    }

    public Map<String, Object> findModel(long id) {
        List<Map<String, Object>> list = cpeJdbcTemplate.queryForList("SELECT * FROM cpe_model WHERE id = ? LIMIT 1", id);
        return list.isEmpty() ? null : list.get(0);
    }

    /** 精确匹配机型模板（品牌+型号+固件版本+运营商，忽略大小写；非空品牌绝不跨品牌误匹配） */
    public Map<String, Object> findModelExact(String brand, String model, String version, String isp) {
        if (model == null || model.isBlank() || version == null || version.isBlank()) {
            return null;
        }
        String modelKey = buildModelKey(model, version);
        String ispVal = isp == null ? "" : isp.trim();
        if (brand != null && !brand.isBlank()) {
            String b = brand.trim();
            List<Map<String, Object>> list = cpeJdbcTemplate.queryForList("""
                    SELECT * FROM cpe_model
                    WHERE (LOWER(brand)=LOWER(?) OR brand IS NULL OR TRIM(brand)='')
                      AND (LOWER(model_key)=LOWER(?) OR (LOWER(model)=LOWER(?) AND LOWER(version)=LOWER(?)))
                      AND UPPER(isp)=UPPER(?)
                    ORDER BY CASE WHEN LOWER(brand)=LOWER(?) THEN 0 ELSE 1 END, updated_at DESC LIMIT 1
                    """, b, modelKey, model.trim(), version.trim(), ispVal, b);
            return list.isEmpty() ? null : list.get(0);
        }
        List<Map<String, Object>> byKey = cpeJdbcTemplate.queryForList("""
                SELECT * FROM cpe_model
                WHERE (LOWER(model_key)=LOWER(?) OR (LOWER(model)=LOWER(?) AND LOWER(version)=LOWER(?)))
                  AND UPPER(isp)=UPPER(?)
                ORDER BY updated_at DESC LIMIT 1
                """, modelKey, model.trim(), version.trim(), ispVal);
        return byKey.isEmpty() ? null : byKey.get(0);
    }

    /** 按设备运营商及其别名匹配机型，未命中时只回退通用模板。 */
    public Map<String, Object> findModelForIsp(String brand, String model, String version, String isp) {
        String requestedIsp = isp == null || isp.isBlank() ? "COMMON" : isp;
        for (String code : IspVariant.candidateCodes(requestedIsp)) {
            Map<String, Object> row = findModelExact(brand, model, version, code);
            if (row != null) {
                return row;
            }
        }
        if (!"COMMON".equals(IspVariant.canonical(requestedIsp))) {
            for (String code : IspVariant.candidateCodes("COMMON")) {
                Map<String, Object> row = findModelExact(brand, model, version, code);
                if (row != null) {
                    return row;
                }
            }
        }
        return null;
    }

    /** 按型号+固件版本（model_key，如 HS814V6_2.0.0.0）查询所有候选模板（非空品牌绝不跨品牌误匹配） */
    public List<Map<String, Object>> findModelsByModelAndVersion(String brand, String model, String version) {
        if (model == null || model.isBlank() || version == null || version.isBlank()) {
            return List.of();
        }
        String modelKey = buildModelKey(model, version);
        if (brand != null && !brand.isBlank()) {
            String b = brand.trim();
            return cpeJdbcTemplate.queryForList("""
                    SELECT * FROM cpe_model
                    WHERE (LOWER(brand)=LOWER(?) OR brand IS NULL OR TRIM(brand)='')
                      AND (LOWER(model_key)=LOWER(?) OR (LOWER(model)=LOWER(?) AND LOWER(version)=LOWER(?)))
                    ORDER BY CASE WHEN LOWER(brand)=LOWER(?) THEN 0 ELSE 1 END, updated_at DESC
                    """, b, modelKey, model.trim(), version.trim(), b);
        }
        return cpeJdbcTemplate.queryForList("""
                SELECT * FROM cpe_model
                WHERE LOWER(model_key)=LOWER(?) OR (LOWER(model)=LOWER(?) AND LOWER(version)=LOWER(?))
                ORDER BY updated_at DESC
                """, modelKey, model.trim(), version.trim());
    }

    /** 宽松匹配机型模板（同品牌+同型号+同运营商，仅作非适配状态下的路径参考兜底，不自动标已适配） */
    public Map<String, Object> findModelLoose(String brand, String model, String isp) {
        if (model == null || model.isBlank() || isp == null || isp.isBlank()) {
            return null;
        }
        List<Map<String, Object>> list = cpeJdbcTemplate.queryForList(
                "SELECT * FROM cpe_model WHERE LOWER(brand)=LOWER(?) AND LOWER(model)=LOWER(?) AND UPPER(isp)=UPPER(?) ORDER BY updated_at DESC LIMIT 1",
                brand == null ? "" : brand.trim(), model.trim(), isp.trim());
        return list.isEmpty() ? null : list.get(0);
    }

    public Map<String, CpeParam> loadModelParams(long modelId) {
        return loadModelParams(modelId, null);
    }

    public Map<String, CpeParam> loadModelParams(long modelId, Object updatedAt) {
        String cacheKey = modelId + ":" + (updatedAt == null ? "0" : String.valueOf(updatedAt));
        Map<String, CpeParam> cached = modelParamCache.get(cacheKey);
        if (cached != null) {
            return new LinkedHashMap<>(cached);
        }
        Map<String, CpeParam> out = new LinkedHashMap<>();
        cpeJdbcTemplate.query(
                "SELECT path, value, value_type, object, writable FROM cpe_model_param WHERE model_id = ?",
                rs -> {
                    out.put(rs.getString(1), new CpeParam(rs.getString(1), rs.getString(2), rs.getString(3),
                            rs.getInt(4) == 1, rs.getInt(5) == 1, CpeParam.TS_UNKNOWN));
                },
                modelId);
        String prefix = modelId + ":";
        modelParamCache.keySet().removeIf(k -> k.startsWith(prefix));
        if (!out.isEmpty()) {
            modelParamCache.put(cacheKey, java.util.Collections.unmodifiableMap(new LinkedHashMap<>(out)));
        }
        return out;
    }

    public List<Map<String, Object>> listModels() {
        return cpeJdbcTemplate.queryForList("SELECT * FROM cpe_model ORDER BY updated_at DESC");
    }

    /**
     * 建任务：MySQL cpe_task.params_json 只写简短可读中文摘要（不落完整节点参数 JSON，防止万台光猫 MySQL 爆库），
     * 完整执行载荷暂存 Redis(24h TTL) + 内存缓存并在终态立即释放。
     */
    public long insertTask(String sn, String type, Map<String, Object> params, String createdBy) {
        long now = System.currentTimeMillis();
        String taskNo = "T" + now + UUID.randomUUID().toString().replace("-", "").substring(0, 8).toUpperCase();
        String summary = summarizeTask(type, params);
        Map<String, Object> execParams = params == null ? Map.of() : new LinkedHashMap<>(params);
        execParams.remove("__summary");
        String payloadJson = toJson(execParams);

        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement("""
                    INSERT INTO cpe_task (task_no, sn, type, params_json, status, created_by, created_at)
                    VALUES (?,?,?,?, 'queued', ?, ?)
                    """, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, taskNo);
            ps.setString(2, sn);
            ps.setString(3, type);
            ps.setString(4, summary);
            ps.setString(5, createdBy);
            ps.setLong(6, now);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        long id;
        if (key != null) {
            id = key.longValue();
        } else {
            Long qid = jdbcTemplate.queryForObject(
                    "SELECT id FROM cpe_task WHERE task_no = ?", Long.class, taskNo);
            id = qid == null ? 0 : qid;
        }
        if (id > 0) {
            saveTaskPayload(id, payloadJson);
        }
        return id;
    }

    private void saveTaskPayload(long id, String payloadJson) {
        String safe = payloadJson == null ? "{}" : payloadJson;
        taskPayloadCache.put(id, safe);
        try {
            cpeRedisTemplate.opsForValue().set(TASK_PAYLOAD_PREFIX + id, safe, TASK_PAYLOAD_TTL);
        } catch (Exception e) {
            Logs.error(Logs.Module.CPE, "任务载荷写入 Redis 失败（当前仅保留进程内缓存，进程重启后任务将丢失载荷）", e,
                    "任务", id);
        }
    }

    private String loadTaskPayload(long id, Object fallbackCol) {
        String cached = taskPayloadCache.get(id);
        if (cached != null) {
            return cached;
        }
        try {
            String fromRedis = cpeRedisTemplate.opsForValue().get(TASK_PAYLOAD_PREFIX + id);
            if (fromRedis != null) {
                taskPayloadCache.put(id, fromRedis);
                return fromRedis;
            }
        } catch (Exception ignore) {
        }
        if (fallbackCol instanceof String s && s.trim().startsWith("{")) {
            return s;
        }
        return PAYLOAD_MISSING;
    }

    private void evictTaskPayload(long id) {
        taskPayloadCache.remove(id);
        try {
            cpeRedisTemplate.delete(TASK_PAYLOAD_PREFIX + id);
        } catch (Exception ignore) {
        }
    }

    /** 生成存入 MySQL cpe_task.params_json 的简短可读摘要（绝不落 TR-069 节点大 JSON 或明文密码） */
    private static String summarizeTask(String type, Map<String, Object> params) {
        if (params != null && params.get("__summary") != null) {
            String s = String.valueOf(params.get("__summary")).trim();
            if (!s.isEmpty()) {
                return s.length() > 160 ? s.substring(0, 157) + "..." : s;
            }
        }
        if (type == null) {
            return "";
        }
        return switch (type) {
            case TaskPlanner.TYPE_SPV -> summarizeSpv(params);
            case TaskPlanner.TYPE_GPV -> {
                int n = countListOrMap(params == null ? null : params.get("names"));
                yield n > 0 ? "读取设备参数（" + n + "项）" : "读取设备参数";
            }
            case TaskPlanner.TYPE_GPN -> {
                String path = params == null || params.get("path") == null ? "" : String.valueOf(params.get("path"));
                yield path.isBlank() ? "扫描参数树" : "扫描节点：" + shortNodeLabel(path);
            }
            case TaskPlanner.TYPE_ADD -> {
                String path = params == null || params.get("path") == null ? "" : String.valueOf(params.get("path"));
                yield "新增对象：" + shortNodeLabel(path);
            }
            case TaskPlanner.TYPE_DEL -> {
                String path = params == null || params.get("path") == null ? "" : String.valueOf(params.get("path"));
                yield "删除对象：" + shortNodeLabel(path);
            }
            case TaskPlanner.TYPE_REBOOT -> "重启设备";
            case TaskPlanner.TYPE_FACTORY_RESET -> "恢复出厂设置";
            case TaskPlanner.TYPE_DOWNLOAD -> {
                String fn = params == null || params.get("fileName") == null ? "" : String.valueOf(params.get("fileName")).trim();
                yield fn.isEmpty() ? "固件/文件下发" : "固件/文件下发：" + fn;
            }
            case TaskPlanner.TYPE_METHODS -> "查询设备支持RPC";
            case TaskPlanner.TYPE_REFRESH_BIZ -> "刷新业务参数";
            case TaskPlanner.TYPE_ADAPT_PROBE -> "机型能力适配探测";
            default -> "执行RPC：" + type;
        };
    }

    private static String summarizeSpv(Map<String, Object> params) {
        if (params == null || params.isEmpty()) {
            return "下发设备参数";
        }
        if (Boolean.TRUE.equals(params.get("initProvision"))) {
            return "初始化 ACS URL、反向连接账密与周期上报";
        }
        Object raw = params.getOrDefault("values", params.get("items"));
        List<String> names = new ArrayList<>();
        String nonSecretSsid = null;
        String nonSecretServiceList = null;
        if (raw instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() == null) continue;
                String k = String.valueOf(e.getKey());
                names.add(k);
                String val = e.getValue() == null ? "" : String.valueOf(e.getValue()).trim();
                if (!val.isEmpty() && !isSecretLeaf(k)) {
                    if (nonSecretSsid == null && k.endsWith(".SSID")) {
                        nonSecretSsid = val;
                    } else if (nonSecretServiceList == null && k.toLowerCase(Locale.ROOT).contains("servicelist")
                            && !k.toLowerCase(Locale.ROOT).contains("exservice")) {
                        nonSecretServiceList = val;
                    }
                }
            }
        } else if (raw instanceof List<?> list) {
            for (Object it : list) {
                if (it instanceof Map<?, ?> m && m.get("name") != null) {
                    String k = String.valueOf(m.get("name"));
                    names.add(k);
                    String val = m.get("value") == null ? "" : String.valueOf(m.get("value")).trim();
                    if (!val.isEmpty() && !isSecretLeaf(k)) {
                        if (nonSecretSsid == null && k.endsWith(".SSID")) {
                            nonSecretSsid = val;
                        } else if (nonSecretServiceList == null && k.toLowerCase(Locale.ROOT).contains("servicelist")
                                && !k.toLowerCase(Locale.ROOT).contains("exservice")) {
                            nonSecretServiceList = val;
                        }
                    }
                }
            }
        }
        int cnt = names.size();
        String domain = "设备参数";
        for (String n : names) {
            if (n.contains("WANIPConnection") || n.contains("WANPPPConnection")) {
                domain = "WAN连接";
                break;
            } else if (n.contains("WLANConfiguration") || n.contains(".WiFi.")) {
                domain = "WiFi配置";
                break;
            } else if (n.contains("VoiceService")) {
                domain = "SIP语音配置";
                break;
            } else if (n.contains("IPPingDiagnostics")) {
                domain = "Ping网络诊断";
                break;
            } else if (n.contains("Telnet") || n.contains("TELNET") || n.contains("CLIUserInfo")) {
                domain = "Telnet管理配置";
                break;
            } else if (n.contains("ManagementServer")) {
                domain = "管理通道配置";
                break;
            }
        }
        StringBuilder sb = new StringBuilder("下发").append(domain);
        if ("WAN连接".equals(domain) && nonSecretServiceList != null) {
            sb.append("，业务类型：").append(nonSecretServiceList);
        } else if ("WiFi配置".equals(domain) && nonSecretSsid != null) {
            sb.append("，SSID：").append(nonSecretSsid);
        }
        if (cnt > 0) {
            sb.append("（").append(cnt).append("项）");
        }
        String res = sb.toString();
        return res.length() > 160 ? res.substring(0, 157) + "..." : res;
    }

    private static int countListOrMap(Object o) {
        if (o instanceof Collection<?> c) {
            return c.size();
        }
        if (o instanceof Map<?, ?> m) {
            return m.size();
        }
        return 0;
    }

    private static String shortNodeLabel(String path) {
        if (path == null || path.isBlank()) {
            return "根节点";
        }
        String p = path.endsWith(".") ? path.substring(0, path.length() - 1) : path;
        String[] parts = p.split("\\.");
        if (parts.length <= 2) {
            return p;
        }
        return parts[parts.length - 2] + "." + parts[parts.length - 1];
    }

    public Map<String, Object> getTaskStatus(long id) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT status, fault_code FROM cpe_task WHERE id = ?", id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public Map<String, Object> getTask(long id) {
        List<Map<String, Object>> list = jdbcTemplate.queryForList("SELECT * FROM cpe_task WHERE id = ?", id);
        if (list.isEmpty()) {
            return null;
        }
        Map<String, Object> row = new LinkedHashMap<>(list.get(0));
        String status = String.valueOf(row.get("status"));
        if ("queued".equals(status) || "running".equals(status)) {
            row.put("exec_params_json", loadTaskPayload(id, row.get("params_json")));
        }
        return row;
    }

    /** CAS 认领/续写运行中任务（仅 queued/running 允许推进；若已被取消或终态则返回 false，阻止内存旧任务复活覆盖取消态） */
    public boolean claimTaskRunning(long id, String progressMsg) {
        String safeMsg = progressMsg != null && progressMsg.length() > 250
                ? progressMsg.substring(0, 247) + "..." : progressMsg;
        long now = System.currentTimeMillis();
        int n = jdbcTemplate.update("""
                UPDATE cpe_task SET status='running', fault_code=NULL, fault_string=?,
                    started_at = COALESCE(started_at, ?)
                WHERE id = ? AND status IN ('queued','running')
                """, safeMsg, now, id);
        return n > 0;
    }

    /** 更新任务状态（resultContent 为 null 时用 COALESCE 保留既有结果，终态立即清理 Redis/内存载荷防泄漏） */
    public void updateTask(long id, String status, String faultCode, String faultString, String resultContent) {
        String safeCode = faultCode != null && faultCode.length() > 16 ? faultCode.substring(0, 16) : faultCode;
        String safeFault = faultString;
        String effectiveResult = resultContent;
        if (faultString != null && faultString.length() > 250) {
            safeFault = faultString.substring(0, 247) + "...";
            if (effectiveResult == null) {
                effectiveResult = toJson(Map.of("fullFault", faultString));
            }
        }
        long now = System.currentTimeMillis();
        jdbcTemplate.update("""
                UPDATE cpe_task SET status=?, fault_code=?, fault_string=?,
                    result_content = COALESCE(?, result_content),
                    started_at = COALESCE(started_at, CASE WHEN ?='running' THEN ? END),
                    finished_at = CASE WHEN ? IN ('success','fail') THEN ? ELSE finished_at END
                WHERE id = ?
                """, status, safeCode, safeFault, effectiveResult, status, now,
                status, now, id);
        if ("success".equals(status) || "fail".equals(status)) {
            evictTaskPayload(id);
        }
    }

    /** 固件 TransferComplete 严格归属 CAS 结算：同时校验 id + sn + type='Download' + status='running' */
    public boolean completeDownloadTask(String sn, long taskId, String status,
                                        String faultCode, String faultString, String resultContent) {
        String safeCode = faultCode != null && faultCode.length() > 16 ? faultCode.substring(0, 16) : faultCode;
        String safeFault = faultString != null && faultString.length() > 250
                ? faultString.substring(0, 247) + "..." : faultString;
        long now = System.currentTimeMillis();
        int n = jdbcTemplate.update("""
                UPDATE cpe_task SET status=?, fault_code=?, fault_string=?,
                    result_content = COALESCE(?, result_content),
                    finished_at = ?
                WHERE id = ? AND sn = ? AND type = 'Download' AND status = 'running'
                """, status, safeCode, safeFault, resultContent, now, taskId, sn);
        if (n > 0) {
            evictTaskPayload(taskId);
        }
        return n > 0;
    }

    /** 批量统计各设备待执行/执行中任务数（消除 online / activeTasks N+1） */
    public Map<String, Integer> countQueuedBySn(Collection<String> sns) {
        Map<String, Integer> out = new HashMap<>();
        if (sns == null || sns.isEmpty()) {
            return out;
        }
        List<String> unique = new ArrayList<>(new LinkedHashSet<>(sns));
        String placeholders = String.join(",", java.util.Collections.nCopies(unique.size(), "?"));
        jdbcTemplate.query("""
                SELECT sn, COUNT(*) FROM cpe_task
                WHERE sn IN (""" + placeholders + ") AND status IN ('queued','running') GROUP BY sn",
                rs -> { out.put(rs.getString(1), rs.getInt(2)); },
                unique.toArray());
        return out;
    }

    public List<Map<String, Object>> loadQueuedTasks(String sn) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT * FROM cpe_task WHERE sn = ? AND status = 'queued' "
                        + "ORDER BY CASE WHEN created_by = 'system-init' THEN 0 ELSE 1 END, id ASC LIMIT 20", sn);
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> r : rows) {
            Map<String, Object> copy = new LinkedHashMap<>(r);
            long id = r.get("id") instanceof Number n ? n.longValue() : 0L;
            if (id > 0) {
                copy.put("exec_params_json", loadTaskPayload(id, r.get("params_json")));
            }
            out.add(copy);
        }
        return out;
    }

    /** 各设备未完成任务，按 sn 分组 */
    public Map<String, List<Map<String, Object>>> activeTasksBySn(List<String> sns) {
        Map<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        if (sns == null || sns.isEmpty()) {
            return out;
        }
        StringBuilder in = new StringBuilder();
        Object[] args = new Object[sns.size()];
        for (int i = 0; i < sns.size(); i++) {
            if (i > 0) {
                in.append(',');
            }
            in.append('?');
            args[i] = sns.get(i);
        }
        jdbcTemplate.queryForList(
                "SELECT id, task_no, sn, type, status, created_at FROM cpe_task WHERE sn IN (" + in
                        + ") AND status IN ('queued','running') AND COALESCE(created_by, '') <> 'system-isp-detect' ORDER BY id ASC", args)
                .forEach(row -> out.computeIfAbsent((String) row.get("sn"), k -> new ArrayList<>()).add(row));
        return out;
    }

    public int countQueued(String sn) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cpe_task WHERE sn = ? AND status IN ('queued','running')", Integer.class, sn);
        return n == null ? 0 : n;
    }

    /** 某设备某类型在队/在跑的任务数 */
    /** 某设备所有在队/在跑的库内任务数（人工下发、采集、模板等） */
    public int countActiveTasks(String sn) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cpe_task WHERE sn = ? AND status IN ('queued','running')", Integer.class, sn);
        return n == null ? 0 : n;
    }

    public int countActiveTasks(String sn, String type) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM cpe_task WHERE sn = ? AND type = ? AND status IN ('queued','running')",
                Integer.class, sn, type);
        return n == null ? 0 : n;
    }

    /** 某设备某类型最早的在队/在跑任务 id */
    public long findActiveTaskId(String sn, String type) {
        List<Map<String, Object>> list = jdbcTemplate.queryForList(
                "SELECT id FROM cpe_task WHERE sn = ? AND type = ? AND status IN ('queued','running') "
                        + "ORDER BY id ASC LIMIT 1", sn, type);
        return list.isEmpty() ? 0 : ((Number) list.get(0).get("id")).longValue();
    }

    /** 覆写任务执行载荷（仅更新在队/运行中任务的 Redis/内存载荷，保留 resume 标记，不把大 JSON 写回 MySQL） */
    @SuppressWarnings("unchecked")
    public void updateTaskParams(long id, String paramsJson) {
        if (id <= 0) {
            return;
        }
        Map<String, Object> row = getTask(id);
        if (row == null) {
            return;
        }
        String status = String.valueOf(row.get("status"));
        if (!"queued".equals(status) && !"running".equals(status)) {
            return;
        }
        String mergedJson = paramsJson == null ? "{}" : paramsJson;
        try {
            Object oldPj = row.get("exec_params_json");
            if (oldPj instanceof String oldStr && oldStr.trim().startsWith("{")) {
                Map<String, Object> oldMap = JSON.readValue(oldStr, Map.class);
                if (oldMap != null && Boolean.TRUE.equals(oldMap.get("resume")) && mergedJson.trim().startsWith("{")) {
                    Map<String, Object> newMap = new LinkedHashMap<String, Object>(JSON.readValue(mergedJson, Map.class));
                    newMap.put("resume", true);
                    if (oldMap.get("resumeCount") instanceof Number rc) {
                        newMap.put("resumeCount", rc.intValue());
                    }
                    mergedJson = toJson(newMap);
                }
            }
        } catch (Exception ignore) {
        }
        saveTaskPayload(id, mergedJson);
    }

    /** 按来源统计在队/在跑任务数 */
    public int countActiveTasks(String sn, String type, String createdBy) {
        Integer n = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM cpe_task
                WHERE sn = ? AND type = ? AND created_by = ? AND status IN ('queued','running')
                """, Integer.class, sn, type, createdBy);
        return n == null ? 0 : n;
    }

    /** 写操作类任务类型 SQL 片段 */
    private static final String NON_RETRIABLE_TYPES =
            TaskPlanner.WRITE_TYPES.stream()
                    .map(t -> "'" + t + "'")
                    .collect(java.util.stream.Collectors.joining(",", "(", ")"));

    /** CAS 取消仍在排队的任务（仅 status='queued' 生效，避免编排超时后事后无人监督误执行） */
    public boolean cancelQueuedTask(long id, String reason) {
        String safeReason = reason != null && reason.length() > 250 ? reason.substring(0, 247) + "..." : reason;
        long now = System.currentTimeMillis();
        int n = jdbcTemplate.update("""
                UPDATE cpe_task SET status='fail', fault_code='cancel', fault_string=?, finished_at=?
                WHERE id = ? AND status = 'queued'
                """, safeReason, now, id);
        if (n > 0) {
            evictTaskPayload(id);
        }
        return n > 0;
    }

    public boolean cancelInactiveTask(long id, String reason) {
        int n = jdbcTemplate.update("""
                UPDATE cpe_task SET status='fail', fault_code='cancel', fault_string=?, finished_at=?
                WHERE id = ? AND status IN ('queued', 'running')
                """, reason, System.currentTimeMillis(), id);
        if (n > 0) {
            evictTaskPayload(id);
        }
        return n > 0;
    }

    /** CAS 批量取消某设备某类型的排队任务（如适配入库后自动清理遗留排队 AdaptProbe） */
    public int cancelQueuedTasksByType(String sn, String type, String reason) {
        if (sn == null || sn.isBlank() || type == null || type.isBlank()) {
            return 0;
        }
        List<Long> ids = jdbcTemplate.queryForList(
                "SELECT id FROM cpe_task WHERE sn = ? AND type = ? AND status = 'queued'",
                Long.class, sn, type);
        if (ids.isEmpty()) {
            return 0;
        }
        String safeReason = reason != null && reason.length() > 250 ? reason.substring(0, 247) + "..." : reason;
        long now = System.currentTimeMillis();
        int n = jdbcTemplate.update("""
                UPDATE cpe_task SET status='fail', fault_code='cancel', fault_string=?, finished_at=?
                WHERE sn = ? AND type = ? AND status = 'queued'
                """, safeReason, now, sn, type);
        for (Long id : ids) {
            if (id != null && id > 0) {
                evictTaskPayload(id);
            }
        }
        return n;
    }

    /** CAS 批量取消某设备某类型的系统自动排队任务（保留人工控制台发起的显式修复探测） */
    public int cancelQueuedSystemTasksByType(String sn, String type, String reason) {
        if (sn == null || sn.isBlank() || type == null || type.isBlank()) {
            return 0;
        }
        List<Long> ids = jdbcTemplate.queryForList(
                "SELECT id FROM cpe_task WHERE sn = ? AND type = ? AND status = 'queued' AND COALESCE(created_by, '') LIKE 'system-%'",
                Long.class, sn, type);
        if (ids.isEmpty()) {
            return 0;
        }
        String safeReason = reason != null && reason.length() > 250 ? reason.substring(0, 247) + "..." : reason;
        long now = System.currentTimeMillis();
        int n = jdbcTemplate.update("""
                UPDATE cpe_task SET status='fail', fault_code='cancel', fault_string=?, finished_at=?
                WHERE sn = ? AND type = ? AND status = 'queued' AND COALESCE(created_by, '') LIKE 'system-%'
                """, safeReason, now, sn, type);
        for (Long id : ids) {
            if (id != null && id > 0) {
                evictTaskPayload(id);
            }
        }
        return n;
    }

    /** 清理过期系统内部任务（先快照查主键再按主键点删，杜绝 RR 隔离级大范围 next-key 锁阻塞业务写入） */
    public int cleanupOldSystemTasks(long olderThanMs) {
        long cutoff = System.currentTimeMillis() - olderThanMs;
        List<Long> ids = jdbcTemplate.queryForList("""
                SELECT id FROM cpe_task
                WHERE created_by IN ('system-biz-refresh', 'system-isp-detect', 'system-init', 'wan-preflight', 'lan-preflight', 'verify', 'locate')
                  AND status IN ('success', 'fail')
                  AND COALESCE(finished_at, created_at) < ?
                ORDER BY id ASC
                LIMIT 1000
                """, Long.class, cutoff);
        if (ids.isEmpty()) {
            return 0;
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        return jdbcTemplate.update("DELETE FROM cpe_task WHERE id IN (" + placeholders + ")", ids.toArray());
    }

    /** 清理超过载荷 TTL（默认 72 小时）仍停留在 queued 的陈旧排队任务，与 Redis 载荷过期时间对齐 */
    public int failExpiredQueuedTasks(long olderThanMs) {
        long now = System.currentTimeMillis();
        long cutoff = now - olderThanMs;
        List<Long> ids = jdbcTemplate.queryForList("""
                SELECT id FROM cpe_task
                WHERE status = 'queued' AND created_at < ?
                ORDER BY id ASC
                LIMIT 1000
                """, Long.class, cutoff);
        if (ids.isEmpty()) {
            return 0;
        }
        String placeholders = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        Object[] args = new Object[ids.size() + 1];
        args[0] = now;
        for (int i = 0; i < ids.size(); i++) {
            args[i + 1] = ids.get(i);
        }
        int updated = jdbcTemplate.update("""
                UPDATE cpe_task
                SET status = 'fail', fault_code = 'expired',
                    fault_string = '任务排队超过载荷有效期（72小时）未执行，已自动过期',
                    finished_at = ?
                WHERE status = 'queued' AND id IN (""" + placeholders + ")", args);
        for (Long id : ids) {
            if (id != null && id > 0) {
                evictTaskPayload(id);
            }
        }
        return updated;
    }

    /** 卡死任务按类型分流收口（写类任务判失败时同步清理 Redis/内存执行载荷） */
    public void failStaleRunningTasks(long olderThanMs, java.util.Set<Long> excludeTaskIds) {
        long now = System.currentTimeMillis();
        long deadline = now - olderThanMs;
        StringBuilder placeholders = new StringBuilder();
        List<Object> selectArgs = new ArrayList<>();
        selectArgs.add(deadline);
        List<Object> args = new ArrayList<>();
        args.add(now);
        args.add(deadline);
        if (excludeTaskIds != null && !excludeTaskIds.isEmpty()) {
            for (Long id : excludeTaskIds) {
                placeholders.append(placeholders.length() == 0 ? "" : ',').append('?');
                selectArgs.add(id);
                args.add(id);
            }
        }
        String tail = placeholders.length() == 0 ? "" : " AND id NOT IN (" + placeholders + ")";
        List<Long> staleWriteIds = jdbcTemplate.queryForList("""
                SELECT id FROM cpe_task
                WHERE status='running' AND started_at IS NOT NULL AND started_at < ? AND type IN %s%s
                """.formatted(NON_RETRIABLE_TYPES, tail), Long.class, selectArgs.toArray());
        jdbcTemplate.update("""
                UPDATE cpe_task SET
                    status = CASE WHEN type IN %s THEN 'fail' ELSE 'queued' END,
                    fault_code = CASE WHEN type IN %s THEN 'timeout' ELSE fault_code END,
                    fault_string = CASE WHEN type IN %s
                        THEN '下发后未收到设备回执（执行超时）。写操作类不自动重发——重发等于真实二次执行，请确认设备实际状态后重新下发'
                        ELSE '执行超时回队，待设备下次上报续跑' END,
                    finished_at = CASE WHEN type IN %s THEN ? ELSE finished_at END
                WHERE status='running' AND started_at IS NOT NULL AND started_at < ?%s
                """.formatted(NON_RETRIABLE_TYPES, NON_RETRIABLE_TYPES, NON_RETRIABLE_TYPES, NON_RETRIABLE_TYPES, tail),
                args.toArray());
        for (Long id : staleWriteIds) {
            if (id != null && id > 0) {
                evictTaskPayload(id);
            }
        }
    }

    /** 给任务打续跑标记（仅写回 Redis/内存执行载荷；载荷已缺失时绝不覆盖成 {"resume":true} 绕过缺失拦截） */
    public void markTaskResume(long id) {
        markTaskResume(id, null);
    }

    @SuppressWarnings("unchecked")
    public void markTaskResume(long id, Collection<String> completedNames) {
        markTaskResume(id, completedNames, false);
    }

    /** 标记任务断点续跑；当 GPN 树探测在飞断连尚未采出业务子树时置 forceRootProbe=true 以走分层 probe-root */
    public void markTaskResume(long id, Collection<String> completedNames, boolean forceRootProbe) {
        Map<String, Object> row = getTask(id);
        if (row == null) {
            return;
        }
        Object pj = row.getOrDefault("exec_params_json", row.get("params_json"));
        if (PAYLOAD_MISSING.equals(pj)) {
            return;
        }
        Map<String, Object> params = new LinkedHashMap<>();
        if (pj instanceof String s && s.trim().startsWith("{")) {
            try {
                params.putAll(JSON.readValue(s, Map.class));
            } catch (Exception ignore) {
            }
        }
        int prevCount = params.get("resumeCount") instanceof Number n ? n.intValue() : 0;
        params.put("resumeCount", prevCount + 1);
        if (forceRootProbe) {
            params.put("resume", false);
            params.put("skipFullGpn", true);
            params.put("forceRootProbe", true);
        } else {
            params.put("resume", true);
            params.remove("forceRootProbe");
        }
        if (completedNames != null && !completedNames.isEmpty()) {
            Set<String> merged = new LinkedHashSet<>();
            if (params.get("completedNames") instanceof Collection<?> old) {
                for (Object o : old) {
                    if (o != null) {
                        merged.add(String.valueOf(o));
                    }
                }
            }
            merged.addAll(completedNames);
            params.put("completedNames", new ArrayList<>(merged));
        }
        saveTaskPayload(id, toJson(params));
    }

    private String toJson(Object o) {
        try {
            return JSON.writeValueAsString(o == null ? Map.of() : o);
        } catch (Exception e) {
            return "{}";
        }
    }
}
