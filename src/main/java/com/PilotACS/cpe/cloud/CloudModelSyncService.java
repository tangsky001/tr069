package com.PilotACS.cpe.cloud;

import com.PilotACS.common.exception.BusinessException;
import com.PilotACS.common.log.Logs;
import com.PilotACS.common.runtime.CenterEndpoint;
import com.PilotACS.cpe.cloud.CloudModelParser.CatalogPage;
import com.PilotACS.cpe.cloud.CloudModelParser.CloudModel;
import com.PilotACS.cpe.cloud.CloudModelParser.InvalidCloudDataException;
import com.PilotACS.cpe.cloud.CloudModelParser.ModelIdentity;
import com.PilotACS.cpe.model.IspVariant;
import com.PilotACS.cpe.store.CpeStore;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 开源版云端机型参数树下载：按机型调用中心 /api/model-lib/download，校验脱敏后写入本地 template.pack
 * （cpe_model + cpe_model_param，source_sn=cloud）。自动触发带同机型冷却与 429 全局退避，失败只记日志不阻断设备上线。
 */
@Service
public class CloudModelSyncService {

    public static final String SOURCE_SN = "cloud";
    static final long MISS_COOLDOWN_MS = 10 * 60_000L;
    static final long RATE_LIMIT_BACKOFF_MS = 60_000L;
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_COOLDOWN_ENTRIES = 10_000;

    public enum Status { SYNCED, NOT_FOUND, RATE_LIMITED, INVALID, ERROR }

    public record SyncResult(Status status, boolean found, long modelId, int paramCount, int linkedDevices,
                             String modelKey, String message) {
    }

    /** 云端 HTTP GET 抽象（单测注入桩，生产走 JDK HttpClient） */
    public interface CloudHttp {
        Reply get(URI uri) throws IOException, InterruptedException;

        record Reply(int status, String body) {
        }
    }

    private final CpeStore store;
    private final CenterEndpoint center;
    private final CloudHttp http;
    private final Executor executor;
    private final LongSupplier clock;
    private final Map<String, Long> missCooldown = new ConcurrentHashMap<>();
    private final Set<String> pending = ConcurrentHashMap.newKeySet();
    private volatile long rateLimitedUntil;

    @Autowired
    public CloudModelSyncService(CpeStore store, CenterEndpoint center) {
        this(store, center, defaultHttp(), defaultExecutor(), System::currentTimeMillis);
    }

    CloudModelSyncService(CpeStore store, CenterEndpoint center, CloudHttp http, Executor executor, LongSupplier clock) {
        this.store = store;
        this.center = center;
        this.http = http;
        this.executor = executor;
        this.clock = clock;
    }

    /** 本地未命中时异步按需拉取：同机型 10 分钟冷却、429 退避期内直接跳过，队列满丢弃 */
    public void requestAsync(ModelIdentity id) {
        if (!id.complete()) {
            return;
        }
        String key = id.cooldownKey();
        long now = clock.getAsLong();
        if (now < rateLimitedUntil || !pending.add(key)) {
            return;
        }
        Long until = missCooldown.get(key);
        if (until != null && now < until) {
            pending.remove(key);
            return;
        }
        try {
            executor.execute(() -> {
                // 异步任务边界：异常只记日志，不影响设备上线主流程。
                try {
                    SyncResult r = syncNow(id, true);
                    if (r.status() == Status.SYNCED) {
                        Logs.info(Logs.Module.CPE, "云端机型参数树自动下载入库", "modelKey", r.modelKey(),
                                "参数数", r.paramCount(), "关联设备", r.linkedDevices());
                    } else {
                        Logs.info(Logs.Module.CPE, "云端机型参数树自动下载未完成", "机型", key, "结果", r.message());
                    }
                } catch (RuntimeException e) {
                    Logs.warn(Logs.Module.CPE, "云端机型参数树自动下载异常", e, "机型", key);
                } finally {
                    pending.remove(key);
                }
            });
        } catch (RejectedExecutionException e) {
            // 队列已满或服务停止，没有开始请求，不进入冷却。
            pending.remove(key);
        }
    }

    /** 立即向云端拉取并写入本地（手动入口直接调用；不受同机型冷却限制，但遵守 429 退避） */
    public SyncResult syncNow(ModelIdentity id) {
        return syncNow(id, false);
    }

    private SyncResult syncNow(ModelIdentity id, boolean automatic) {
        String modelKey = CpeStore.buildModelKey(id.model(), id.version());
        if (!id.complete()) {
            return new SyncResult(Status.INVALID, false, 0, 0, 0, modelKey, "设备尚未上报型号或固件版本，无法从云端下载");
        }
        long now = clock.getAsLong();
        if (now < rateLimitedUntil) {
            return rateLimited(modelKey);
        }
        if (automatic) {
            if (missCooldown.size() >= MAX_COOLDOWN_ENTRIES) {
                missCooldown.values().removeIf(t -> t <= now);
            }
            missCooldown.put(id.cooldownKey(), now + MISS_COOLDOWN_MS);
        }
        String requestedIsp = IspVariant.canonical(id.isp());
        String query = "?brand=" + enc(id.brand()) + "&model=" + enc(id.model())
                + "&version=" + enc(id.version()) + "&isp=" + enc(requestedIsp);
        CloudHttp.Reply reply;
        try {
            reply = http.get(center.uri("/api/model-lib/download" + query));
        } catch (IOException e) {
            Logs.warn(Logs.Module.CPE, "云端机型库连接失败", "modelKey", modelKey, "原因", e.toString());
            return new SyncResult(Status.ERROR, false, 0, 0, 0, modelKey, "云端机型库连接失败，请稍后重试");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new SyncResult(Status.ERROR, false, 0, 0, 0, modelKey, "云端机型库请求被中断");
        }
        if (isRateLimited(reply)) {
            startRateLimitBackoff();
            if (automatic) {
                missCooldown.remove(id.cooldownKey());
            }
            return rateLimited(modelKey);
        }
        CloudModel cm;
        try {
            if (reply.status() != 200) {
                throw new InvalidCloudDataException("云端 HTTP 状态 " + reply.status());
            }
            cm = CloudModelParser.parseDownload(reply.body(), id);
        } catch (InvalidCloudDataException e) {
            Logs.warn(Logs.Module.CPE, "云端机型参数树校验未通过，拒绝写入", "modelKey", modelKey, "原因", e.getMessage());
            return new SyncResult(Status.INVALID, false, 0, 0, 0, modelKey, e.getMessage());
        }
        if (cm == null) {
            return new SyncResult(Status.NOT_FOUND, false, 0, 0, 0, modelKey, "云端机型库暂未收录该型号，请联系官方适配");
        }
        String cloudIsp = IspVariant.canonical(cm.isp());
        if (!"COMMON".equals(cloudIsp) && !cloudIsp.equalsIgnoreCase(requestedIsp)) {
            return new SyncResult(Status.NOT_FOUND, false, 0, 0, 0, modelKey, "云端机型库暂未收录适用的运营商模板");
        }
        // 设备品牌非空时以设备品牌落库，避免厂商全称与云端简称不一致导致本地匹配失败。
        String brand = id.brand().isEmpty() ? cm.brand() : id.brand();
        long modelId;
        try {
            modelId = store.saveModel(brand, cm.model(), cm.version(), cm.isp(), cm.ispVersion(),
                    cm.rootNode(), cm.capabilityJson(), SOURCE_SN, cm.params());
        } catch (BusinessException e) {
            return new SyncResult(Status.INVALID, false, 0, 0, 0, modelKey, e.getMessage());
        }
        Map<String, Object> matched = store.findModelForIsp(id.brand(), id.model(), id.version(), id.isp());
        if (matched == null || !SOURCE_SN.equals(matched.get("source_sn"))
                || ((Number) matched.get("id")).longValue() != modelId) {
            return new SyncResult(Status.NOT_FOUND, false, 0, 0, 0, modelKey, "已保存云端机型参数，但当前设备未匹配该模板");
        }
        int saved = store.countModelParams(modelId);
        int linked = store.bindMatchingDevicesToModel(brand, cm.model(), cm.version(), cm.isp(), modelId, SOURCE_SN);
        missCooldown.remove(id.cooldownKey());
        return new SyncResult(Status.SYNCED, true, modelId, saved, linked, modelKey,
                "已从云端下载机型参数树（" + saved + " 条），关联同型号设备 " + linked + " 台");
    }

    /** 透传查询云端已入库机型目录摘要（不含参数明细） */
    public CatalogPage catalog(String keyword, String brand, String isp, int page, int pageSize) {
        if (clock.getAsLong() < rateLimitedUntil) {
            throw new BusinessException(429, "云端机型库请求过于频繁，请稍后再试");
        }
        StringBuilder q = new StringBuilder("?page=").append(Math.max(1, page))
                .append("&pageSize=").append(Math.min(Math.max(1, pageSize), 50));
        if (keyword != null && !keyword.isBlank()) {
            q.append("&keyword=").append(enc(keyword.trim()));
        }
        if (brand != null && !brand.isBlank()) {
            q.append("&brand=").append(enc(brand.trim()));
        }
        if (isp != null && !isp.isBlank()) {
            q.append("&isp=").append(enc(isp.trim()));
        }
        CloudHttp.Reply reply;
        try {
            reply = http.get(center.uri("/api/model-lib/catalog" + q));
        } catch (IOException e) {
            throw new BusinessException(502, "云端机型库连接失败，请稍后重试");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(502, "云端机型库请求被中断");
        }
        if (isRateLimited(reply)) {
            startRateLimitBackoff();
            throw new BusinessException(429, "云端机型库请求过于频繁，请稍后再试");
        }
        try {
            if (reply.status() != 200) {
                throw new InvalidCloudDataException("云端 HTTP 状态 " + reply.status());
            }
            return CloudModelParser.parseCatalog(reply.body());
        } catch (InvalidCloudDataException e) {
            throw new BusinessException(502, e.getMessage());
        }
    }

    private synchronized void startRateLimitBackoff() {
        long now = clock.getAsLong();
        if (now >= rateLimitedUntil) {
            rateLimitedUntil = now + RATE_LIMIT_BACKOFF_MS;
            Logs.warn(Logs.Module.CPE, "云端机型库限流（429），暂停自动拉取", "退避毫秒", RATE_LIMIT_BACKOFF_MS);
        }
    }

    private static SyncResult rateLimited(String modelKey) {
        return new SyncResult(Status.RATE_LIMITED, false, 0, 0, 0, modelKey, "云端机型库请求过于频繁，请稍后再试");
    }

    private static boolean isRateLimited(CloudHttp.Reply reply) {
        if (reply.status() == 429) {
            return true;
        }
        String body = reply.body();
        return body != null && body.length() < 512 && body.replace(" ", "").contains("\"code\":429");
    }

    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }

    private static CloudHttp defaultHttp() {
        HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT)
                .version(HttpClient.Version.HTTP_1_1).build();
        return uri -> {
            HttpResponse<String> resp = client.send(HttpRequest.newBuilder(uri).timeout(TIMEOUT).GET()
                    .header("Accept", "application/json").build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new CloudHttp.Reply(resp.statusCode(), resp.body());
        };
    }

    private static ExecutorService defaultExecutor() {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(64), r -> {
            Thread t = new Thread(r, "cloud-model-sync");
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    @PreDestroy
    public void shutdown() {
        if (executor instanceof ExecutorService es) {
            es.shutdownNow();
        }
    }
}
