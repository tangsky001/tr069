package com.PilotACS.cpe.cloud;

import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.runtime.CenterEndpoint;
import com.PilotACS.cpe.cloud.CloudModelParser.InvalidCloudDataException;
import com.PilotACS.cpe.cloud.CloudModelParser.ModelIdentity;
import com.PilotACS.cpe.cloud.CloudModelSyncService.CloudHttp;
import com.PilotACS.cpe.cloud.CloudModelSyncService.Status;
import com.PilotACS.cpe.cloud.CloudModelSyncService.SyncResult;
import com.PilotACS.cpe.config.CpeSchemaInitializer;
import com.PilotACS.cpe.controller.DeviceController;
import com.PilotACS.cpe.redis.DeviceInfoCache;
import com.PilotACS.cpe.redis.ParamTreeCache;
import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.cpe.service.ModelProfileService;
import com.PilotACS.cpe.store.CpeStore;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class CloudModelSyncServiceTest {

    @TempDir
    Path tmp;

    private JdbcTemplate cpeJdbc;
    private JdbcTemplate mainJdbc;
    private CpeStore store;
    private final List<URI> calls = new ArrayList<>();
    private final AtomicLong now = new AtomicLong(1_000_000L);

    @BeforeEach
    void setUp() {
        DriverManagerDataSource cpeDs = new DriverManagerDataSource("jdbc:sqlite:" + tmp.resolve("template.pack"));
        cpeJdbc = new JdbcTemplate(cpeDs);
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(cpeDs));
        new CpeSchemaInitializer(cpeJdbc, tx).afterPropertiesSet();
        // 台账库（生产为 MySQL）：测试用 SQLite 承载 cpe_device / cpe_task 最小结构
        mainJdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:sqlite:" + tmp.resolve("main.db")));
        mainJdbc.execute("CREATE TABLE cpe_device (sn TEXT PRIMARY KEY, manufacturer TEXT, product_class TEXT,"
                + " software_version TEXT, isp TEXT, updated_at INTEGER)");
        mainJdbc.execute("CREATE TABLE cpe_task (id INTEGER PRIMARY KEY, sn TEXT, type TEXT, status TEXT,"
                + " fault_code TEXT, fault_string TEXT, finished_at INTEGER)");
        mainJdbc.update("INSERT INTO cpe_device VALUES ('SN001','huawei','HS8145V5','V5R019C10S115','',0)");
        mainJdbc.update("INSERT INTO cpe_device VALUES ('SN002','huawei','HS8145V5','V5R019C10S115','CM',0)");
        store = new CpeStore(mainJdbc, cpeJdbc, tx, mock(ParamTreeCache.class), mock(DeviceInfoCache.class),
                mock(StringRedisTemplate.class));
    }

    private CloudModelSyncService service(CloudHttp http) {
        return service(http, Runnable::run);
    }

    private CloudModelSyncService service(CloudHttp http, Executor executor) {
        return new CloudModelSyncService(store, new CenterEndpoint(), uri -> {
            calls.add(uri);
            return http.get(uri);
        }, executor, now::get);
    }

    private static String foundBody(int count) {
        return CloudModelResponses.foundBody(count).toString();
    }

    private static final ModelIdentity DEVICE = ModelIdentity.of("Huawei", "HS8145V5", "V5R019C10S115", "CT");

    @Test
    void downloadHitWritesCpeModelAndParams() {
        SyncResult r = service(uri -> new CloudHttp.Reply(200, foundBody(25))).syncNow(DEVICE);

        assertEquals(Status.SYNCED, r.status());
        assertTrue(r.found());
        assertEquals(25, r.paramCount());
        assertEquals(1, r.linkedDevices(), "仅 isp 为空或同运营商的同型号设备被关联");
        assertTrue(calls.get(0).toString().contains("/api/model-lib/download?brand=huawei&model=HS8145V5"));

        Map<String, Object> model = cpeJdbc.queryForMap("SELECT * FROM cpe_model");
        assertEquals("cloud", model.get("source_sn"));
        assertEquals("huawei", model.get("brand"));
        assertEquals("CT", model.get("isp"));
        assertEquals("HS8145V5_V5R019C10S115", model.get("model_key"));
        assertFalse(String.valueOf(model.get("capability_json")).contains("LEAK"), "capability 中 SN 必须被剔除");

        assertEquals(25, cpeJdbc.queryForObject("SELECT COUNT(*) FROM cpe_model_param", Integer.class));
        List<String> kept = cpeJdbc.queryForList("SELECT value FROM cpe_model_param WHERE value IS NOT NULL", String.class);
        assertEquals(List.of("TR069"), kept, "除 TR069 ServiceList 外的值（账号、INTERNET 等）一律置空");
        assertEquals("CT", mainJdbc.queryForObject("SELECT isp FROM cpe_device WHERE sn='SN001'", String.class));
        assertTrue(store.findModelExact("huawei", "HS8145V5", "V5R019C10S115", "CT") != null);
    }

    @Test
    void notFoundEntersCooldownAndDoesNotRepeat() {
        CloudModelSyncService svc = service(uri -> new CloudHttp.Reply(200,
                "{\"code\":200,\"message\":\"未找到已入库机型\",\"data\":{\"found\":false}}"));
        svc.requestAsync(DEVICE);
        svc.requestAsync(DEVICE);
        now.addAndGet(CloudModelSyncService.MISS_COOLDOWN_MS - 1);
        svc.requestAsync(DEVICE);
        assertEquals(1, calls.size(), "10 分钟冷却内同机型只请求一次");
        now.addAndGet(2);
        svc.requestAsync(DEVICE);
        assertEquals(2, calls.size(), "冷却过期后允许再次请求");

        SyncResult manual = svc.syncNow(DEVICE);
        assertEquals(Status.NOT_FOUND, manual.status());
        assertEquals("云端机型库暂未收录该型号，请联系官方适配", manual.message());
        assertEquals(0, cpeJdbc.queryForObject("SELECT COUNT(*) FROM cpe_model", Integer.class));
    }

    @Test
    void rateLimited429BacksOffGracefully() {
        CloudModelSyncService svc = service(uri -> new CloudHttp.Reply(429, "{\"code\":429,\"message\":\"too many\"}"));
        SyncResult r = svc.syncNow(DEVICE);
        assertEquals(Status.RATE_LIMITED, r.status());
        assertFalse(r.found());

        svc.requestAsync(ModelIdentity.of("zte", "F650", "V1", "CM"));
        svc.syncNow(DEVICE);
        assertEquals(1, calls.size(), "429 退避期内自动与手动请求都不再打到云端");

        now.addAndGet(CloudModelSyncService.RATE_LIMIT_BACKOFF_MS + 1);
        svc.syncNow(DEVICE);
        assertEquals(2, calls.size(), "退避结束后恢复请求");
    }

    @Test
    void networkFailureOnlyReportsError() {
        CloudModelSyncService svc = service(uri -> {
            throw new java.net.ConnectException("refused");
        });
        svc.requestAsync(DEVICE);
        assertEquals(Status.ERROR, svc.syncNow(DEVICE).status());
    }

    @Test
    void rejectsTamperedPayload() {
        String bad = foundBody(25).replace("WANIPConnection.1.Enable", "WANIPConnection.1.En able");
        SyncResult r = service(uri -> new CloudHttp.Reply(200, bad)).syncNow(DEVICE);
        assertEquals(Status.INVALID, r.status());
        String otherModel = foundBody(25).replace("\"model\":\"HS8145V5\"", "\"model\":\"OTHER\"");
        assertEquals(Status.INVALID, service(uri -> new CloudHttp.Reply(200, otherModel)).syncNow(DEVICE).status());
        String empty = "{\"code\":200,\"data\":{\"found\":true,\"model\":\"HS8145V5\",\"version\":\"V5R019C10S115\",\"params\":[]}}";
        assertEquals(Status.INVALID, service(uri -> new CloudHttp.Reply(200, empty)).syncNow(DEVICE).status());
        assertEquals(0, cpeJdbc.queryForObject("SELECT COUNT(*) FROM cpe_model", Integer.class));
    }

    @Test
    void rejectsMissingOrTamperedIntegrityMetadata() throws Exception {
        ObjectNode valid = CloudModelResponses.foundBody(25);
        ObjectNode tamperedHash = valid.deepCopy();
        CloudModelResponses.data(tamperedHash).put("treeHash", "0".repeat(64));
        ObjectNode missingHash = valid.deepCopy();
        CloudModelResponses.data(missingHash).remove("treeHash");
        ObjectNode tamperedCount = valid.deepCopy();
        CloudModelResponses.data(tamperedCount).put("paramCount", 24);
        ObjectNode missingCount = valid.deepCopy();
        CloudModelResponses.data(missingCount).remove("paramCount");
        ObjectNode tamperedParam = valid.deepCopy();
        ((ObjectNode) CloudModelResponses.data(tamperedParam).path("params").get(0)).put("writable", false);
        for (ObjectNode body : List.of(tamperedHash, missingHash, tamperedCount, missingCount, tamperedParam)) {
            assertThrows(InvalidCloudDataException.class, () -> CloudModelParser.parseDownload(body.toString(), DEVICE));
            assertEquals(Status.INVALID, service(uri -> new CloudHttp.Reply(200, body.toString())).syncNow(DEVICE).status());
        }
        assertEquals(0, cpeJdbc.queryForObject("SELECT COUNT(*) FROM cpe_model", Integer.class));
    }

    @Test
    void cloudCannotOverwriteBuiltinEvenWithDifferentCaseOrNullSource() throws Exception {
        var params = CloudModelParser.parseDownload(foundBody(25), DEVICE).params();
        long id = store.saveModel("huawei", DEVICE.model().toLowerCase(java.util.Locale.ROOT), DEVICE.version(), "CT",
                null, "InternetGatewayDevice.", null, "PRIVATE_SN", params);
        assertEquals(Status.INVALID, service(uri -> new CloudHttp.Reply(200, foundBody(25))).syncNow(DEVICE).status());
        assertEquals("PRIVATE_SN", store.findModel(id).get("source_sn"));
        cpeJdbc.update("UPDATE cpe_model SET source_sn=NULL WHERE id=?", id);
        assertEquals(Status.INVALID, service(uri -> new CloudHttp.Reply(200, foundBody(25))).syncNow(DEVICE).status());
        assertNull(store.findModel(id).get("source_sn"));
        assertEquals(25, store.countModelParams(id));
    }

    @Test
    void filteredTreeBelowTwentyRollsBackCloudRefresh() {
        long id = service(uri -> new CloudHttp.Reply(200, foundBody(25))).syncNow(DEVICE).modelId();
        var before = store.loadModelParams(id);
        ObjectNode response = CloudModelResponses.foundBody(25);
        var data = CloudModelResponses.data(response);
        for (int i = 0; i < 6; i++) {
            ((ObjectNode) data.path("params").get(i)).put("path", "InternetGatewayDevice.Diagnostics.Test" + i);
        }
        CloudModelResponses.hash(data);
        CloudModelSyncService sync = service(uri -> new CloudHttp.Reply(200, response.toString()));
        SyncResult result = sync.syncNow(DEVICE);
        assertEquals(Status.INVALID, result.status());
        assertTrue(result.message().contains("过滤后不足 20 条"));
        assertEquals(25, store.countModelParams(id));
        assertEquals(before, store.loadModelParams(id));
        // 直接走保存入口也必须抛出异常；事务不能插入空模板。
        assertThrows(BusinessException.class, () -> store.saveModel("huawei", "other", "v1", "CT", null,
                "InternetGatewayDevice.", null, "cloud", Map.of()));
        assertEquals(1, cpeJdbc.queryForObject("SELECT COUNT(*) FROM cpe_model", Integer.class));
    }

    @Test
    void profileQueuesOnlyAfterExactAndCommonMiss() {
        CloudModelSyncService sync = mock(CloudModelSyncService.class);
        ModelProfileService profile = new ModelProfileService(store, null, null, null, sync);
        Map<String, Object> device = Map.of("manufacturer", "huawei", "product_class", DEVICE.model(),
                "software_version", DEVICE.version(), "isp", "CT");
        cpeJdbc.update("INSERT INTO cpe_model (brand, model, version, isp) VALUES (?, ?, ?, 'CM')",
                DEVICE.brand(), DEVICE.model(), DEVICE.version());
        assertNull(profile.resolveMatchedModel(device));
        verify(sync).requestAsync(DEVICE);
        cpeJdbc.update("INSERT INTO cpe_model (brand, model, version, isp) VALUES (?, ?, ?, 'COMMON')",
                DEVICE.brand(), DEVICE.model(), DEVICE.version());
        assertEquals("COMMON", profile.resolveMatchedModel(device).get("isp"));
        verifyNoMoreInteractions(sync);
    }

    @Test
    void rejectsWrongIspAndAcceptsCommonFallback() {
        String ct = foundBody(25);
        String cm = ct.replace("\"isp\":\"CT\"", "\"isp\":\"CM\"");
        assertEquals(Status.NOT_FOUND, service(uri -> new CloudHttp.Reply(200, cm)).syncNow(DEVICE).status());
        assertEquals(0, cpeJdbc.queryForObject("SELECT COUNT(*) FROM cpe_model", Integer.class));
        String common = ct.replace("\"isp\":\"CT\"", "\"isp\":\"COMMON\"");
        SyncResult r = service(uri -> new CloudHttp.Reply(200, common)).syncNow(DEVICE);
        assertEquals(Status.SYNCED, r.status());
        assertEquals("COMMON", store.findModel(r.modelId()).get("isp"));
        ModelIdentity alias = ModelIdentity.of(DEVICE.brand(), DEVICE.model(), DEVICE.version(), "CTCC");
        SyncResult aliasResult = service(uri -> new CloudHttp.Reply(200, ct)).syncNow(alias);
        assertEquals(Status.SYNCED, aliasResult.status());
        assertTrue(calls.getLast().getRawQuery().endsWith("isp=CT"));
    }

    @Test
    void savedCommonDoesNotReportSuccessWhenExactTemplateStillWins() {
        cpeJdbc.update("INSERT INTO cpe_model (brand, model, version, isp, source_sn) VALUES (?, ?, ?, 'CT', 'PRIVATE_SN')",
                DEVICE.brand(), DEVICE.model(), DEVICE.version());
        String common = foundBody(25).replace("\"isp\":\"CT\"", "\"isp\":\"COMMON\"");
        SyncResult result = service(uri -> new CloudHttp.Reply(200, common)).syncNow(DEVICE);
        assertEquals(Status.NOT_FOUND, result.status());
        assertFalse(result.found());
        assertEquals("cloud", store.findModelExact(DEVICE.brand(), DEVICE.model(), DEVICE.version(), "COMMON").get("source_sn"));
    }

    @Test
    void detailReturnsTemplateSourceTypeWithoutBuiltinSerialNumber() {
        CpeStore deviceStore = mock(CpeStore.class);
        ModelProfileService profile = mock(ModelProfileService.class);
        DeviceController controller = new DeviceController(deviceStore, null, mock(CwmpService.class), null, null,
                null, profile, null, null, null, null);
        Map<String, Object> row = Map.of("sn", "SN001");
        when(deviceStore.findDevice("SN001")).thenReturn(row);
        when(profile.resolveMatchedModel(row)).thenReturn(Map.of("model_key", "MODEL", "source_sn", "PRIVATE_SN"),
                Map.of("model_key", "MODEL", "source_sn", "cloud"));
        var builtin = (Map<?, ?>) controller.detail("SN001").getData().get("device");
        assertEquals("builtin", builtin.get("adaptedSource"));
        assertFalse(builtin.containsValue("PRIVATE_SN"));
        var cloud = (Map<?, ?>) controller.detail("SN001").getData().get("device");
        assertEquals("cloud", cloud.get("adaptedSource"));
    }

    @Test
    void rejectedQueueDoesNotConsumeCooldownAndPendingDeduplicates() {
        AtomicBoolean full = new AtomicBoolean(true);
        Queue<Runnable> queue = new ArrayDeque<>();
        CloudModelSyncService svc = service(uri -> CloudModelResponses.notFound(), task -> {
            if (full.get()) throw new RejectedExecutionException("full");
            queue.add(task);
        });
        svc.requestAsync(DEVICE);
        assertTrue(queue.isEmpty());
        full.set(false);
        svc.requestAsync(DEVICE);
        svc.requestAsync(DEVICE);
        assertEquals(1, queue.size());
        queue.remove().run();
        svc.requestAsync(DEVICE);
        assertTrue(queue.isEmpty());
        assertEquals(1, calls.size());
    }

    @Test
    void automatic429CanRetryAsSoonAsGlobalBackoffEnds() {
        CloudModelSyncService svc = service(uri -> calls.size() == 1
                ? new CloudHttp.Reply(429, "{}") : CloudModelResponses.notFound());
        svc.requestAsync(DEVICE);
        svc.requestAsync(DEVICE);
        assertEquals(1, calls.size());
        now.addAndGet(CloudModelSyncService.RATE_LIMIT_BACKOFF_MS);
        svc.requestAsync(DEVICE);
        assertEquals(2, calls.size());
    }

    @Test
    void queuedTaskSkippedByGlobalBackoffDoesNotConsumeCooldown() {
        Queue<Runnable> queue = new ArrayDeque<>();
        CloudModelSyncService svc = service(uri -> calls.size() == 1
                ? new CloudHttp.Reply(429, "{}") : CloudModelResponses.notFound(), queue::add);
        svc.requestAsync(DEVICE);
        ModelIdentity other = ModelIdentity.of("zte", "F650", "V1", "CM");
        assertEquals(Status.RATE_LIMITED, svc.syncNow(other).status());
        queue.remove().run();
        svc.requestAsync(DEVICE);
        assertTrue(queue.isEmpty());
        assertEquals(1, calls.size());
        now.addAndGet(CloudModelSyncService.RATE_LIMIT_BACKOFF_MS + 1);
        svc.requestAsync(DEVICE);
        queue.remove().run();
        assertEquals(2, calls.size());
    }

    @Test
    void safeValueFollowsContractWhitelist() {
        assertEquals("TR069,INTERNET", CloudModelParser.safeValue("X.Y.X_CT-COM_ServiceList", " TR069,INTERNET "));
        assertEquals("IPv4", CloudModelParser.safeValue("X.Y.X_CU_IPMode", "IPv4"));
        assertNull(CloudModelParser.safeValue("X.Y.X_CU_IPMode", "auto"));
        assertNull(CloudModelParser.safeValue("X.Y.SSID", "MyWifi"));
        assertNull(CloudModelParser.safeValue("X.Y.Password", "TR069"));
    }

    @Test
    void catalogParsesSummaryOnly() {
        String body = "{\"code\":200,\"data\":{\"records\":[{\"id\":1,\"modelKey\":\"HS8145V5_V5\",\"brand\":\"huawei\","
                + "\"model\":\"HS8145V5\",\"version\":\"V5\",\"isp\":\"CT\",\"paramCount\":86}],\"total\":1,\"page\":1,\"pageSize\":20}}";
        CloudModelParser.CatalogPage page = service(uri -> new CloudHttp.Reply(200, body)).catalog("hs8145", null, null, 1, 200);
        assertEquals(1, page.total());
        assertEquals(86, page.records().get(0).paramCount());
        assertTrue(calls.get(0).toString().contains("/api/model-lib/catalog?page=1&pageSize=50&keyword=hs8145"));
    }
}
