/**
 * @author: tangsky001
 * @date:   2026年11月15日 上午3:04:04.736
 *
 */

package com.PilotACS.report;

import com.PilotACS.common.log.Logs;
import com.PilotACS.report.model.StatisticsInfo;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.lang.management.OperatingSystemMXBean;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.TimeUnit;

/** 定时把本实例的信息上报到 服务端统计有多少ACS */
@Component
public class StatisticsReportTask {


    /** 服务端归组标识 */
    private static final String SERVER_ID = "acs";

    /** 类型标识（本工程即开源版发行包，功能差异固化在代码中；运营版/专业版各自的工程里改此常量） */
    private static final String EDITION = "oss";

    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 请求超时 */
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    private final ObjectMapper objectMapper;
    private final StringRedisTemplate redis;
    private final DataSource dataSource;
    private final GitInfo gitInfo;
    private final com.PilotACS.common.runtime.CenterEndpoint center;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    public StatisticsReportTask(ObjectMapper objectMapper,
                                StringRedisTemplate redis,
                                @Qualifier("dataSource") DataSource dataSource,
                                GitInfo gitInfo, com.PilotACS.common.runtime.CenterEndpoint center) {
        this.objectMapper = objectMapper;
        this.redis = redis;
        this.dataSource = dataSource;
        this.gitInfo = gitInfo;
        this.center = center;
    }

    /** 每 15 分钟上报一次，启动 5 秒后发第一次 */
    @Scheduled(initialDelay = 5000, fixedRate = 900000)
    public void scheduledSendStatistics() {
        try {
            sendPost(collect());
        } catch (Exception e) {
            Logs.debug(Logs.Module.SYSTEM, "统计上报失败（下个周期重试）", "原因", e.getMessage());
        }
    }

    /** 缓存 CPU 型号（空串表示已探测且不可用） */
    private static volatile String cachedCpuModel;

    private StatisticsInfo collect() {
        StatisticsInfo info = new StatisticsInfo();
        info.setServerId(SERVER_ID);
        // 内核标识（服务端据此区分 Java/C++ 版，入库前统一转小写）
        info.setServerVersion("java");
        // 类型标识（本工程为专业版，随代码写死）
        info.setEdition(EDITION);
        info.setDeviceId(MachineFingerprint.deviceId());
        info.setBranch(gitInfo.getBranch());
        info.setGitCommitId(gitInfo.getCommitId());
        info.setGitUrl(gitInfo.getRemoteUrl());
        info.setVersion(resolveVersion());
        populateHardware(info);
        info.setJdkVersion(truncate(System.getProperty("java.version"), 16));
        info.setDocker(new File("/.dockerenv").exists());
        try {
            info.setRedisVersion(truncate(redisVersion(), 16));
        } catch (Exception ignored) {
        }
        try (Connection connection = dataSource.getConnection()) {
            DatabaseMetaData metaData = connection.getMetaData();
            info.setSqlVersion(truncate(metaData.getDatabaseProductVersion(), 32));
            info.setSqlType(truncate(metaData.getDriverName(), 32));
        } catch (Exception ignored) {
        }
        info.setTime(LocalDateTime.now().format(TIME_FORMAT));
        return info;
    }

    /** 采集主机系统、CPU、物理内存（字节）与磁盘容量（字节），对齐 hserver StatisticsInfo / FormatUtil.bytes 口径 */
    static void populateHardware(StatisticsInfo info) {
        info.setOsName(truncate(System.getProperty("os.name"), 32));
        info.setArch(truncate(System.getProperty("os.arch"), 16));
        String cpu = resolveCpuModel();
        if (cpu != null && !cpu.isBlank()) {
            info.setCpuModel(truncate(cpu, 64));
        }
        int cores = Runtime.getRuntime().availableProcessors();
        if (cores > 0) {
            info.setCpuCores(cores);
        }
        long memBytes = resolveMemTotalBytes();
        if (memBytes > 0) {
            info.setMemTotal(memBytes);
        }
        File diskRoot = resolveDiskRoot();
        if (diskRoot != null) {
            long diskTotal = diskRoot.getTotalSpace();
            long diskFree = diskRoot.getUsableSpace();
            if (diskTotal > 0) {
                info.setDiskTotal(diskTotal);
                info.setDiskFree(Math.max(diskFree, 0L));
            }
        }
    }

    private static String resolveCpuModel() {
        String cached = cachedCpuModel;
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        String found = null;
        try {
            Path cpuInfo = Path.of("/proc/cpuinfo");
            if (Files.isReadable(cpuInfo)) {
                String fallback = null;
                for (String line : Files.readAllLines(cpuInfo, StandardCharsets.UTF_8)) {
                    String lower = line.toLowerCase(Locale.ROOT);
                    int idx = line.indexOf(':');
                    if (idx < 0) continue;
                    String val = collapseSpaces(line.substring(idx + 1));
                    if (val.isEmpty()) continue;
                    if (lower.startsWith("model name")) {
                        found = val;
                        break;
                    }
                    if (fallback == null && (lower.startsWith("hardware") || lower.startsWith("model"))) {
                        fallback = val;
                    }
                }
                if (found == null) {
                    found = fallback;
                }
            } else if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
                Process p = new ProcessBuilder("reg", "query",
                        "HKLM\\HARDWARE\\DESCRIPTION\\System\\CentralProcessor\\0",
                        "/v", "ProcessorNameString")
                        .redirectErrorStream(true)
                        .start();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        int idx = line.indexOf("REG_SZ");
                        if (idx >= 0) {
                            String val = collapseSpaces(line.substring(idx + 6));
                            if (!val.isEmpty()) {
                                found = val;
                                break;
                            }
                        }
                    }
                } finally {
                    if (!p.waitFor(2, TimeUnit.SECONDS)) {
                        p.destroyForcibly();
                    }
                }
                if (found == null || found.isBlank()) {
                    found = collapseSpaces(System.getenv("PROCESSOR_IDENTIFIER"));
                }
            }
        } catch (Exception ignored) {
        }
        String clean = (found == null || found.isBlank()) ? "" : found;
        cachedCpuModel = clean;
        return clean.isEmpty() ? null : clean;
    }

    private static long resolveMemTotalBytes() {
        try {
            OperatingSystemMXBean bean = ManagementFactory.getOperatingSystemMXBean();
            if (bean instanceof com.sun.management.OperatingSystemMXBean sunOs) {
                long bytes = sunOs.getTotalMemorySize();
                if (bytes > 0) {
                    return bytes;
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Path memInfo = Path.of("/proc/meminfo");
            if (Files.isReadable(memInfo)) {
                for (String line : Files.readAllLines(memInfo, StandardCharsets.UTF_8)) {
                    if (line.startsWith("MemTotal:")) {
                        String digits = line.replaceAll("[^0-9]", "");
                        if (!digits.isEmpty()) {
                            return Long.parseLong(digits) * 1024L;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return 0L;
    }

    private static File resolveDiskRoot() {
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        File preferred = new File(isWin ? "." : "/");
        if (preferred.getTotalSpace() > 0) {
            return preferred;
        }
        File[] roots = File.listRoots();
        return (roots != null && roots.length > 0) ? roots[0] : null;
    }

    private static String collapseSpaces(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ");
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    /** Redis 版本，取不到返回 null */
    private String redisVersion() {
        if (redis == null || redis.getConnectionFactory() == null) {
            return null;
        }
        try (RedisConnection connection = redis.getConnectionFactory().getConnection()) {
            Properties info = connection.info();
            return info == null ? null : info.getProperty("redis_version");
        } catch (Exception e) {
            return null;
        }
    }

    /** 解析版本号 */
    private String resolveVersion() {
        String buildVersion = gitInfo.getBuildVersion();
        if (buildVersion != null && !buildVersion.isBlank()) {
            return buildVersion;
        }
        String version = StatisticsReportTask.class.getPackage().getImplementationVersion();
        return (version == null || version.isBlank()) ? StatisticsInfo.FALLBACK_VERSION : version;
    }

    private void sendPost(StatisticsInfo info) throws Exception {
        String plainJson = objectMapper.writeValueAsString(info);
        String envelope = ReportEncryptor.encrypt(plainJson);
        com.fasterxml.jackson.databind.node.ObjectNode outer = objectMapper.createObjectNode();
        outer.put("deviceId", info.getDeviceId());
        outer.put("enc", envelope);
        String body = objectMapper.writeValueAsString(outer);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(center.uri("/api/statistics/ping"))
                .timeout(TIMEOUT)
                .header("Content-Type", "application/json;charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
