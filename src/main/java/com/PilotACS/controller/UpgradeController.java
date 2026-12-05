/**
 * @author: tangsky001
 * @date:   2026年11月15日 上午3:04:04.294
 *
 */

package com.PilotACS.controller;

import com.PilotACS.common.log.Logs;
import com.PilotACS.common.result.Result;
import com.PilotACS.common.security.RequiresPermission;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** 在线升级：检查版本 → 暂存文件多线程分片下载 → 校验替换 → 确认重启 / 取消回滚 */
@RestController
@RequestMapping("/upgrade")
@Tag(name = "系统在线升级", description = "PilotACS 服务端包检查、上传、校验与重启")
@RequiresPermission("ops:view")
public class UpgradeController {

    /** 在线升级服务器地址（开源版默认留空，可按需在 application.yml 中配置 acs.upgrade.server-base） */
    @Value("${acs.upgrade.server-base:}")
    private String upgradeServerBase;

    private String normalizedServerBase() {
        return upgradeServerBase == null ? "" : upgradeServerBase.trim().replaceAll("/+$", "");
    }

    /** 下载体积上限 */
    private static final long MAX_DOWNLOAD_SIZE = 512L * 1024 * 1024;

    /** 服务端标识 */
    private static final String SERVER_ID = "acs";

    /** 升级包文件名 */
    private static final String JAR_NAME = "PilotACS-server.jar";

    /** 多线程下载线程数 */
    private static final int THREAD_COUNT = 4;

    private static final ObjectMapper JSON = new ObjectMapper();
    private final Object stateLock = new Object();
    private final AtomicLong downloadTotal = new AtomicLong(0);
    private final AtomicLong downloadLoaded = new AtomicLong(0);
    private volatile String downloadStatus = "idle"; // idle/running/done/error
    private volatile String downloadError = "";
    private final AtomicReference<Future<?>> activeDownload = new AtomicReference<>();

    private final ExecutorService downloadRunner = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "upgrade-runner");
        t.setDaemon(true);
        return t;
    });

    /** 期望 SHA-256 缓存 */
    private static final ConcurrentHashMap<String, String> EXPECTED_SHA256 = new ConcurrentHashMap<>();

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .version(HttpClient.Version.HTTP_1_1)
            .build();

    @PreDestroy
    public void shutdown() {
        Future<?> f = activeDownload.getAndSet(null);
        if (f != null) {
            f.cancel(true);
        }
        downloadRunner.shutdownNow();
    }

    /** 检查是否有可升级的版本（3.5s 总预算，适配前端 5s 默认超时） */
    @GetMapping("/check")
    public Result<Map<String, Object>> check() {
        Map<String, Object> data = new LinkedHashMap<>();
        String currentVersion = currentVersion();
        data.put("currentVersion", currentVersion);
        data.put("edition", "oss");

        String base = normalizedServerBase();
        if (base.isEmpty()) {
            data.put("hasUpdate", false);
            data.put("message", "未配置在线升级服务器，请通过手动上传或源码自行编译升级");
            return Result.ok(data);
        }

        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(base + "/api/version/latest?serverId=" + SERVER_ID))
                    .timeout(Duration.ofMillis(3500))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200) {
                JsonNode root = JSON.readTree(resp.body());
                if (root.path("code").asInt() == 200 && root.has("data")) {
                    JsonNode ver = root.get("data");
                    String serverVersion = ver.path("version").asText();
                    String downloadUrl = base + "/api/version/download/" + ver.path("id").asLong();
                    data.put("serverVersion", serverVersion);
                    data.put("description", ver.path("description").asText(null));
                    data.put("fileSize", ver.path("fileSize").asLong(0));
                    data.put("versionId", ver.path("id").asLong(0));
                    data.put("hasUpdate", isNewerVersion(serverVersion, currentVersion));
                    data.put("downloadUrl", downloadUrl);
                    String sha = ver.path("sha256").asText(null);
                    if (sha != null && !sha.isBlank()) {
                        EXPECTED_SHA256.put(downloadUrl, sha.trim().toLowerCase());
                        data.put("sha256", sha);
                    }
                    return Result.ok(data);
                }
            }
            data.put("hasUpdate", false);
            data.put("message", "暂无可用版本");
        } catch (Exception e) {
            Logs.warn(Logs.Module.UPGRADE, "版本检查连接失败", "原因", e.getMessage());
            data.put("hasUpdate", false);
            data.put("message", "无法连接升级服务器");
        }
        return Result.ok(data);
    }

    /** 触发后台异步多线程下载升级包（写入独立 .part 暂存，校验通过后才原子替换，绝不破坏运行包） */
    @PostMapping("/download")
    @RequiresPermission("ops:update")
    public Result<Map<String, Object>> startDownload(
            @RequestParam("downloadUrl") String downloadUrl,
            @RequestParam(value = "fileSize", defaultValue = "0") long fileSize,
            @RequestParam(value = "sha256", required = false) String sha256) {

        Map<String, Object> data = new LinkedHashMap<>();
        String base = normalizedServerBase();
        if (base.isEmpty()) {
            return Result.fail("未配置在线升级服务器，请先配置 acs.upgrade.server-base 或使用手动上传升级");
        }
        String allowedPrefix = base + "/api/version/download/";
        if (downloadUrl == null || !downloadUrl.startsWith(allowedPrefix)) {
            return Result.fail("downloadUrl 非法：仅允许升级服务器地址 " + allowedPrefix);
        }
        if (fileSize < 0 || fileSize > MAX_DOWNLOAD_SIZE) {
            return Result.fail("fileSize 超限：最大支持 " + (MAX_DOWNLOAD_SIZE / 1024 / 1024) + "MB");
        }
        // 优先使用 /check 阶段服务端下发的 sha256，防止调用方伪造覆盖
        String expectedSha = EXPECTED_SHA256.get(downloadUrl);
        if ((expectedSha == null || expectedSha.isBlank()) && sha256 != null && !sha256.isBlank()) {
            expectedSha = sha256.trim().toLowerCase();
        }
        final String finalExpectedSha = expectedSha;

        synchronized (stateLock) {
            if ("running".equals(downloadStatus)) {
                data.put("success", false);
                data.put("message", "下载任务正在进行中，请勿重复触发");
                return Result.ok(data);
            }
            downloadStatus = "running";
            downloadError = "";
            downloadTotal.set(fileSize);
            downloadLoaded.set(0);

            Future<?> future = downloadRunner.submit(() -> runDownload(downloadUrl, fileSize, finalExpectedSha));
            activeDownload.set(future);
        }

        data.put("success", true);
        data.put("message", "下载任务已启动");
        return Result.ok(data);
    }

    private void runDownload(String downloadUrl, long fileSize, String expectedSha) {
        String savePath = jarPath();
        File partFile = new File(savePath + ".part");
        try {
            if (partFile.exists() && !partFile.delete()) {
                throw new IOException("无法清理旧暂存文件");
            }
            if (fileSize > 0) {
                downloadChunkedToFile(downloadUrl, fileSize, partFile);
            } else {
                downloadSingleToFile(downloadUrl, partFile);
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("下载已取消");
            }
            verifyUpgradePackage(partFile, expectedSha);
            synchronized (stateLock) {
                if (!"running".equals(downloadStatus)) {
                    partFile.delete();
                    return;
                }
                swapIntoPlace(partFile, new File(savePath));
                downloadStatus = "done";
            }
            Logs.info(Logs.Module.UPGRADE, "下载完成", "路径", savePath,
                    "sha256", expectedSha == null ? "仅校验 jar 结构" : "校验通过");
        } catch (Exception e) {
            partFile.delete();
            synchronized (stateLock) {
                if ("running".equals(downloadStatus)) {
                    downloadStatus = "error";
                    downloadError = e.getMessage() == null ? "下载失败" : e.getMessage();
                }
            }
            Logs.error(Logs.Module.UPGRADE, "下载失败", "原因", e.getMessage());
        } finally {
            activeDownload.set(null);
        }
    }

    private void downloadChunkedToFile(String downloadUrl, long fileSize, File partFile) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(partFile, "rw")) {
            raf.setLength(fileSize);
        }
        long chunkSize = (fileSize + THREAD_COUNT - 1) / THREAD_COUNT;
        ExecutorService pool = Executors.newFixedThreadPool(THREAD_COUNT, r -> {
            Thread t = new Thread(r, "upgrade-chunk");
            t.setDaemon(true);
            return t;
        });
        List<Future<?>> futures = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < THREAD_COUNT; i++) {
                final long start = (long) i * chunkSize;
                if (start >= fileSize) {
                    break;
                }
                final long end = Math.min(start + chunkSize - 1, fileSize - 1);
                futures.add(pool.submit(() -> {
                    downloadChunkToFile(downloadUrl, start, end, partFile);
                    return null;
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        } catch (Exception e) {
            for (Future<?> f : futures) {
                f.cancel(true);
            }
            throw e;
        } finally {
            pool.shutdownNow();
        }
    }

    private void downloadChunkToFile(String url, long start, long end, File partFile) throws Exception {
        long expectedLen = end - start + 1;
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofMinutes(5))
                .header("Range", "bytes=" + start + "-" + end)
                .GET()
                .build();
        HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = resp.body()) {
            int status = resp.statusCode();
            if (status != 206 && !(status == 200 && start == 0)) {
                throw new IOException("分片下载 HTTP " + status);
            }
            try (RandomAccessFile raf = new RandomAccessFile(partFile, "rw")) {
                raf.seek(start);
                byte[] buf = new byte[8192];
                long written = 0;
                int read;
                while ((read = in.read(buf)) != -1) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedException("分片下载已取消");
                    }
                    written += read;
                    if (written > expectedLen || downloadLoaded.addAndGet(read) > MAX_DOWNLOAD_SIZE) {
                        throw new IOException("下载体积超出上限");
                    }
                    raf.write(buf, 0, read);
                }
                if (written != expectedLen) {
                    throw new IOException("分片长度不匹配: 期望 " + expectedLen + " 实际 " + written);
                }
            }
        }
    }

    private void downloadSingleToFile(String downloadUrl, File partFile) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(downloadUrl))
                .timeout(Duration.ofMinutes(5))
                .GET()
                .build();
        HttpResponse<InputStream> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = resp.body()) {
            if (resp.statusCode() != 200) {
                throw new IOException("HTTP " + resp.statusCode());
            }
            long contentLen = resp.headers().firstValueAsLong("content-length").orElse(0);
            if (contentLen > MAX_DOWNLOAD_SIZE) {
                throw new IOException("升级包体积超过上限");
            }
            if (contentLen > 0) {
                downloadTotal.set(contentLen);
            }
            try (FileOutputStream fos = new FileOutputStream(partFile)) {
                byte[] buf = new byte[8192];
                long total = 0;
                int read;
                while ((read = in.read(buf)) != -1) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new InterruptedException("下载已取消");
                    }
                    total += read;
                    if (total > MAX_DOWNLOAD_SIZE) {
                        throw new IOException("升级包体积超过上限");
                    }
                    fos.write(buf, 0, read);
                    downloadLoaded.addAndGet(read);
                }
            }
        }
    }

    private void swapIntoPlace(File verifiedPart, File targetJar) throws IOException {
        Path targetPath = targetJar.toPath();
        Path bakPath = Path.of(targetJar.getAbsolutePath() + ".bak");
        if (Files.exists(targetPath)) {
            Files.copy(targetPath, bakPath, StandardCopyOption.REPLACE_EXISTING);
            Logs.info(Logs.Module.UPGRADE, "旧版本已备份", "路径", bakPath.toString());
        }
        try {
            Files.move(verifiedPart.toPath(), targetPath,
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException atomicUnsupported) {
            Files.move(verifiedPart.toPath(), targetPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 查询后台下载进度 */
    @GetMapping("/progress")
    public Result<Map<String, Object>> progress() {
        Map<String, Object> data = new LinkedHashMap<>();
        long loaded = downloadLoaded.get();
        long total = downloadTotal.get();
        int percent = (total > 0) ? (int) Math.min(100, loaded * 100 / total) : 0;
        String status = downloadStatus;
        data.put("status", status);
        data.put("loaded", loaded);
        data.put("total", total);
        data.put("percent", percent);
        if ("error".equals(status)) {
            data.put("error", downloadError);
        }
        return Result.ok(data);
    }

    /** 手动上传 JAR 包升级（互斥状态机 + 暂存校验后替换） */
    @PostMapping("/upload")
    @RequiresPermission("ops:update")
    public Result<Map<String, Object>> upload(@RequestParam("file") MultipartFile file,
                                              @RequestParam(value = "sha256", required = false) String sha256) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (file == null || file.isEmpty()) {
            return Result.fail("请选择要上传的JAR文件");
        }
        if (file.getSize() > MAX_DOWNLOAD_SIZE) {
            return Result.fail("文件大小超过上限");
        }
        String originalName = file.getOriginalFilename();
        if (originalName == null || !originalName.endsWith(".jar")) {
            return Result.fail("只允许上传 .jar 文件");
        }
        synchronized (stateLock) {
            if ("running".equals(downloadStatus)) {
                return Result.fail("当前有正在进行的下载升级任务，请先取消或等待完成");
            }
            String savePath = jarPath();
            File partFile = new File(savePath + ".upload.part");
            try {
                file.transferTo(partFile.toPath());
                verifyUpgradePackage(partFile,
                        sha256 == null || sha256.isBlank() ? null : sha256.trim().toLowerCase());
                String actualSha = sha256OfFile(partFile);
                long size = partFile.length();
                swapIntoPlace(partFile, new File(savePath));
                data.put("success", true);
                data.put("message", "上传成功，文件已保存为 " + JAR_NAME);
                data.put("path", savePath);
                data.put("size", size);
                data.put("sha256", actualSha);
                downloadStatus = "done";
            } catch (Exception e) {
                partFile.delete();
                Logs.error(Logs.Module.UPGRADE, "上传保存文件失败", e);
                return Result.fail("保存文件失败: " + e.getMessage());
            }
        }
        return Result.ok(data);
    }

    /** 取消升级：先中止后台下载并清理暂存，再按需回滚备份 */
    @PostMapping("/cancel")
    @RequiresPermission("ops:update")
    public Result<Map<String, Object>> cancel() {
        boolean restored;
        synchronized (stateLock) {
            Future<?> runningTask = activeDownload.getAndSet(null);
            if (runningTask != null) {
                runningTask.cancel(true);
            }
            downloadStatus = "idle";
            downloadError = "";
            downloadTotal.set(0);
            downloadLoaded.set(0);
            new File(jarPath() + ".part").delete();
            restored = restoreBackup();
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("success", true);
        data.put("restored", restored);
        data.put("message", restored ? "已恢复备份文件" : "已取消升级任务");
        return Result.ok(data);
    }

    /** 确认升级：仅允许非运行态且升级包已就绪时退出进程，保留 .bak 以便故障回滚 */
    @PostMapping("/restart")
    @RequiresPermission("ops:update")
    public Result<Map<String, Object>> restart() {
        synchronized (stateLock) {
            if ("running".equals(downloadStatus)) {
                return Result.fail("升级包正在下载中，请等待校验完成后再重启");
            }
        }
        String jarPath = jarPath();
        if (!new File(jarPath).exists()) {
            return Result.fail("未找到升级包 " + JAR_NAME + "，请先下载或上传升级包");
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("success", true);
        data.put("message", "进程即将退出，请等待守护程序使用新版本重启服务");
        CompletableFuture.runAsync(() -> {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ignored) {
            }
            Logs.info(Logs.Module.UPGRADE, "收到确认升级指令，进程即将退出（保留 .bak 备份供回滚）");
            System.exit(0);
        });
        return Result.ok(data);
    }

    /** 升级包完整性校验 */
    private void verifyUpgradePackage(File jar, String expectedSha256) throws Exception {
        if (!jar.exists() || jar.length() == 0) {
            throw new RuntimeException("升级包为空");
        }
        if (!looksLikeZip(jar)) {
            throw new RuntimeException("升级包不是有效的 JAR（缺 PK 魔数），已回滚");
        }
        String actual = sha256OfFile(jar);
        Logs.info(Logs.Module.UPGRADE, "升级包校验", "大小", jar.length(), "sha256", actual);
        if (expectedSha256 != null && !expectedSha256.isBlank() && !expectedSha256.equalsIgnoreCase(actual)) {
            throw new RuntimeException("升级包 SHA-256 校验失败：期望 " + expectedSha256 + "，实际 " + actual);
        }
    }

    /** JAR/ZIP 魔数检查 */
    private boolean looksLikeZip(File jar) throws Exception {
        try (InputStream in = new FileInputStream(jar)) {
            int b0 = in.read();
            int b1 = in.read();
            return b0 == 0x50 && b1 == 0x4B;
        }
    }

    /** 文件 SHA-256 */
    private String sha256OfFile(File jar) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(jar)) {
            byte[] buf = new byte[8192];
            int read;
            while ((read = in.read(buf)) != -1) {
                digest.update(buf, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private String jarPath() {
        return System.getProperty("user.dir") + File.separator + JAR_NAME;
    }

    /** 恢复备份 */
    private boolean restoreBackup() {
        String savePath = jarPath();
        String bakPath = savePath + ".bak";
        File newJar = new File(savePath);
        File bakJar = new File(bakPath);
        if (!bakJar.exists()) return false;
        if (newJar.exists()) newJar.delete();
        boolean ok = bakJar.renameTo(newJar);
        if (ok) {
            Logs.info(Logs.Module.UPGRADE, "已恢复备份", "备份", bakPath, "恢复到", savePath);
        } else {
            Logs.warn(Logs.Module.UPGRADE, "恢复备份失败", "路径", bakPath);
        }
        return ok;
    }

    /** 当前版本号 */
    private String currentVersion() {
        try (InputStream in = UpgradeController.class.getClassLoader()
                .getResourceAsStream("git.properties")) {
            if (in != null) {
                Properties props = new Properties();
                props.load(in);
                String v = props.getProperty("git.build.version");
                if (v != null && !v.isBlank()) return v;
            }
        } catch (Exception ignored) {
        }
        String v = UpgradeController.class.getPackage().getImplementationVersion();
        return (v == null || v.isBlank()) ? "0.0.0" : v;
    }

    /** 比较版本号 */
    private boolean isNewerVersion(String serverVer, String localVer) {
        if (serverVer == null || localVer == null) return false;
        try {
            String[] sv = serverVer.trim().split("\\.");
            String[] lv = localVer.trim().split("\\.");
            int len = Math.max(sv.length, lv.length);
            for (int i = 0; i < len; i++) {
                int s = i < sv.length ? Integer.parseInt(sv[i].replaceAll("[^0-9]", "")) : 0;
                int l = i < lv.length ? Integer.parseInt(lv[i].replaceAll("[^0-9]", "")) : 0;
                if (s > l) return true;
                if (s < l) return false;
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }
}
