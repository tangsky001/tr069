/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.session.SessionRegistry;
import com.PilotACS.common.log.Logs;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** ACS → CPE 反向连接 */
@Service
@RequiredArgsConstructor
public class ConnectionRequestService {

    private final CpeProperties props;
    private final SessionRegistry registry;
    private final InitProvisionService initProvisionService;

    private static final int MAX_KICKS = 10;
    /** 踢成功后等待设备 Inform 的归因窗口 */
    private static final long KICK_INFORM_WINDOW_MS = 60_000L;
    /** 反向连接已应答后等待设备回连 Inform 的确认窗口，超时重踢 */
    private static final long KICK_CONFIRM_MS = 20_000L;
    private static final java.security.SecureRandom SECURE_RANDOM = new java.security.SecureRandom();

    private enum WakeOutcome {
        OK,
        AUTH_REJECTED,
        FAILED
    }
    public enum KickResult { ACCEPTED, BUSY, NO_ROUTE }

    @Value("${server.port:8888}")
    private int serverPort;

    /** 是否允许反向唤醒访问回环地址（生产默认 false 防 SSRF，本地仿真联调可显式开启） */
    @Value("${acs.cpe.cr-allow-loopback:false}")
    private boolean crAllowLoopback;

    private static final AtomicInteger RETRY_THREAD_SEQ = new AtomicInteger();
    private static final AtomicInteger WAKE_THREAD_SEQ = new AtomicInteger();
    private static final AtomicLong CHAIN_SEQ = new AtomicLong();

    private volatile ScheduledExecutorService retryPool;
    private volatile ExecutorService wakeExecutor;

    @PostConstruct
    void initRetryPool() {
        ensureExecutors();
    }

    private void ensureExecutors() {
        if (retryPool != null && !retryPool.isShutdown()
                && wakeExecutor != null && !wakeExecutor.isShutdown()) {
            return;
        }
        synchronized (this) {
            if (retryPool == null || retryPool.isShutdown()) {
                retryPool = Executors.newScheduledThreadPool(4, r -> {
                    Thread t = new Thread(r, "cr-timer-" + RETRY_THREAD_SEQ.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
            }
            if (wakeExecutor == null || wakeExecutor.isShutdown()) {
                int concurrency = CpeProperties.resolveCrConcurrency(props, "ConnectionRequestService");
                // 反向连接使用阻塞 Socket；使用可空闲回收的弹性守护线程池，
                // 既保证按配置 1~512 台离线光猫并行唤醒与 Connection: close 兼容，又绝不钉死虚拟线程载体池
                ThreadPoolExecutor pool = new ThreadPoolExecutor(
                        concurrency, concurrency, 30L, TimeUnit.SECONDS,
                        new LinkedBlockingQueue<>(8192),
                        r -> {
                            Thread t = new Thread(r, "cr-wake-" + WAKE_THREAD_SEQ.incrementAndGet());
                            t.setDaemon(true);
                            return t;
                        },
                        new ThreadPoolExecutor.AbortPolicy());
                pool.allowCoreThreadTimeOut(true);
                wakeExecutor = pool;
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        for (Kick k : pendingKicks.values()) {
            k.cancel();
        }
        pendingKicks.clear();
        if (retryPool != null) {
            retryPool.shutdownNow();
        }
        if (wakeExecutor != null) {
            wakeExecutor.shutdownNow();
        }
    }

    /** 一条重试链，持有当前轮次 Future 以便 Inform 到达时取消。 */
    private static final class Kick {
        final long chain;
        final AtomicReference<Future<?>> currentFuture = new AtomicReference<>();

        Kick(long chain) {
            this.chain = chain;
        }

        void cancel() {
            Future<?> f = currentFuture.getAndSet(null);
            if (f != null) {
                f.cancel(false);
            }
        }
    }

    private final Map<String, Kick> pendingKicks = new ConcurrentHashMap<>();

    /** 唤醒（用配置里的默认账号） */
    public boolean wake(String url) {
        return wake(url, null, null);
    }

    /** 唤醒设备（支持指定凭据；设备侧密码被 GPV 置空且用户名等于默认账号时优先试默认密码，避免触发光猫 401 锁定期） */
    public boolean wake(String url, String username, String password) {
        return wakeDetail(url, username, password) == WakeOutcome.OK;
    }

    private WakeOutcome wakeDetail(String url, String username, String password) {
        if (url == null || url.isBlank()) {
            return WakeOutcome.FAILED;
        }
        try {
            return wakeDetail(validateTarget(url), username, password);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "反向连接地址拒绝", "原因", e.getMessage());
            return WakeOutcome.FAILED;
        }
    }

    private WakeOutcome wakeDetail(PinnedCrTransport.Target target, String username, String password) {
        String url = target.uri().toString();
        List<String[]> pairs = new ArrayList<>();
        String defaultUser = props.getCrUsername() == null ? "" : props.getCrUsername();
        String defaultPass = props.getCrPassword() == null ? "" : props.getCrPassword();
        boolean hasDeviceUser = username != null && !username.isBlank();
        String devPass = password == null ? "" : password;

        if (hasDeviceUser && defaultUser.equals(username) && devPass.isEmpty() && !defaultPass.isEmpty()) {
            pairs.add(new String[]{defaultUser, defaultPass});
            pairs.add(new String[]{username, ""});
        } else {
            if (hasDeviceUser) {
                pairs.add(new String[]{username, devPass});
            }
            if (!hasDeviceUser || !defaultUser.equals(username) || !defaultPass.equals(devPass)) {
                pairs.add(new String[]{defaultUser, defaultPass});
            }
        }
        boolean foreignCred = hasDeviceUser && !username.equals(defaultUser);

        String lastAuth = null;
        int lastCode = 0;
        for (String[] cred : pairs) {
            try {
                PinnedCrTransport.Response probe = PinnedCrTransport.get(target, Math.max(500, props.getCrTimeoutMs()), null);
                int code = probe.status();
                String auth = selectAuthChallenge(probe.challenges());
                if (code == 200 || code == 204) {
                    return WakeOutcome.OK;
                }
                if (auth == null || code != 401) {
                    Logs.warn(Logs.Module.CPE_PUSH, "反向连接被拒", "url", maskUrl(url), "状态码", code);
                    return WakeOutcome.FAILED;
                }
                for (int attempt = 0; attempt < 2; attempt++) {
                    // 每次发送认证头前都校验：禁止将共享默认凭据通过 Basic 明文发往公网端点（防 Digest→Basic stale=true 降级绕过）
                    if (!isDigest(auth) && defaultUser.equals(cred[0]) && defaultPass.equals(cred[1])
                            && !target.privateLan()) {
                        break;
                    }
                    PinnedCrTransport.Response response = PinnedCrTransport.get(target,
                            Math.max(500, props.getCrTimeoutMs()), authorization(auth, url, cred[0], cred[1]));
                    int code2 = response.status();
                    String nextAuth = selectAuthChallenge(response.challenges());
                    if (code2 == 200 || code2 == 204) {
                        Logs.info(Logs.Module.CPE_PUSH, "反向连接认证成功", "url", maskUrl(url), "账号", cred[0],
                                "认证方式", isDigest(auth) ? "Digest" : "Basic");
                        return WakeOutcome.OK;
                    }
                    lastCode = code2;
                    lastAuth = nextAuth != null ? nextAuth : auth;
                    // stale=true 仅对 Digest 挑战合法，禁止将 Digest 降级为 Basic 重试
                    if (code2 == 401 && attempt == 0 && isDigest(nextAuth)
                            && nextAuth.toLowerCase().contains("stale=true")) {
                        auth = nextAuth;
                        continue;
                    }
                    break;
                }
            } catch (Exception e) {
                lastCode = 0;
                lastAuth = "error: " + e.getMessage();
                // 网络不可达/超时或 URL 被安全拦截，直接跳出凭据循环
                break;
            }
        }
        boolean netError = lastAuth != null && lastAuth.startsWith("error:");
        Logs.warn(Logs.Module.CPE_PUSH, netError ? "反向连接失败（未收到 HTTP 响应）" : "反向连接被拒",
                "url", maskUrl(url), "状态码", lastCode,
                "认证方式", netError || lastAuth == null ? "未到达认证环节"
                        : (isDigest(lastAuth) ? "Digest" : "Basic"),
                "尝试账号", pairs.stream().map(p -> p[0]).distinct().toList(),
                netError ? "网络原因" : null, netError ? lastAuth : null,
                (!netError && foreignCred) ? "提示" : null,
                (!netError && foreignCred) ? "设备侧 CR 账密被外部平台改过，请重新下发 ConnectionRequestUsername/Password" : null);
        return (!netError && lastCode == 401) ? WakeOutcome.AUTH_REJECTED : WakeOutcome.FAILED;
    }

    /** 优先从多条 WWW-Authenticate 头中选出 Digest 挑战 */
    private static String selectAuthChallenge(List<String> challenges) {
        for (String challenge : challenges) {
            if (isDigest(challenge)) {
                return challenge;
            }
        }
        return challenges.isEmpty() ? null : challenges.get(0);
    }

    /** 唤醒并带重试（替换链仅在新任务提交成功后生效） */
    public void wakeWithRetry(String sn, String url, String username, String password) {
        kick(sn, url, username, password);
    }

    public KickResult kick(String sn, String url, String username, String password) {
        if (sn == null || sn.isBlank() || url == null || url.isBlank()) {
            return KickResult.NO_ROUTE;
        }
        PinnedCrTransport.Target target;
        try {
            target = validateTarget(url);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "反向连接地址拒绝", "sn", sn, "原因", e.getMessage());
            return KickResult.NO_ROUTE;
        }
        ensureExecutors();
        Kick next = new Kick(CHAIN_SEQ.incrementAndGet());
        Kick accepted = pendingKicks.compute(sn, (key, old) -> {
            try {
                next.currentFuture.set(wakeExecutor.submit(() -> runKickRound(sn, target, username, password, 0, next)));
            } catch (RejectedExecutionException e) {
                Logs.warn(Logs.Module.CPE_PUSH, "反向唤醒执行器已满或停止，保留已有唤醒链", "sn", sn, "代次", next.chain);
                return old;
            }
            if (old != null) {
                old.cancel();
            }
            return next;
        });
        return accepted == next ? KickResult.ACCEPTED : KickResult.BUSY;
    }

    /** 设备已主动上线 Inform，立刻终止挂起的反向唤醒重试链，避免短会话结束后仍被旧定时器误踢 */
    public void cancelKick(String sn) {
        if (sn == null || sn.isBlank()) {
            return;
        }
        Kick old = pendingKicks.remove(sn);
        if (old != null) {
            old.cancel();
        }
    }

    private void scheduleKick(String sn, PinnedCrTransport.Target target, String username, String password,
                              int round, long delayMs, Kick kick) {
        pendingKicks.computeIfPresent(sn, (key, current) -> {
            if (current != kick) {
                return current;
            }
            try {
                kick.currentFuture.set(retryPool.schedule(() -> pendingKicks.computeIfPresent(sn, (k, live) -> {
                    if (live != kick) {
                        return live;
                    }
                    try {
                        kick.currentFuture.set(wakeExecutor.submit(
                                () -> runKickRound(sn, target, username, password, round, kick)));
                        return kick;
                    } catch (RejectedExecutionException e) {
                        Logs.warn(Logs.Module.CPE_PUSH, "延迟反向唤醒执行器已满或停止", "sn", sn, "代次", kick.chain);
                        return null;
                    }
                }), delayMs, TimeUnit.MILLISECONDS));
                return kick;
            } catch (RejectedExecutionException e) {
                Logs.warn(Logs.Module.CPE_PUSH, "反向唤醒定时器已停止", "sn", sn, "代次", kick.chain);
                return null;
            }
        });
    }

    private void runKickRound(String sn, PinnedCrTransport.Target target, String username, String password, int round, Kick kick) {
        // submit 可能立即启动新线程；等同一 SN 的发布/替换完成后才允许这轮出网。
        if (pendingKicks.computeIfPresent(sn, (key, current) -> current) != kick) {
            return;
        }
        try {
            var session = registry.bySn(sn);
            if (session != null && session.canAcceptTasks(props.getSessionTimeoutSeconds() * 1000L, props.getMaxRpcCount())) {
                Logs.info(Logs.Module.CPE_PUSH, "设备已有活会话，停止反向连接", "sn", sn, "已踢", round + 1);
                pendingKicks.remove(sn, kick);
                return;
            }
            WakeOutcome outcome = wakeDetail(target, username, password);
            if (pendingKicks.get(sn) != kick) {
                return;
            }
            if (outcome == WakeOutcome.OK) {
                Logs.info(Logs.Module.CPE_PUSH, "反向连接成功", "sn", sn, "第几次", round + 1);
                registry.markKickPending(sn, KICK_INFORM_WINDOW_MS);
                if (round + 1 >= MAX_KICKS) {
                    Logs.warn(Logs.Module.CPE_PUSH, "光猫多次应答反向连接但未回连 ACS，请核对光猫 ACS URL 与本机防火墙",
                            "sn", sn, "次数", MAX_KICKS);
                    pendingKicks.remove(sn, kick);
                    return;
                }
                // 部分固件回 200 后并不发起会话；保留本链，确认窗口内无 Inform 则重踢，Inform 到达时 cancelKick 终止本链
                scheduleKick(sn, target, username, password, round + 1, KICK_CONFIRM_MS, kick);
                return;
            }
            if (outcome == WakeOutcome.AUTH_REJECTED) {
                if (initProvisionService != null) {
                    initProvisionService.invalidateForCrAuthFailure(sn);
                }
                pendingKicks.remove(sn, kick);
                return;
            }
            if (round + 1 >= MAX_KICKS) {
                Logs.warn(Logs.Module.CPE_PUSH, "反向连接重试放弃", "sn", sn, "次数", MAX_KICKS);
                pendingKicks.remove(sn, kick);
                return;
            }
            scheduleKick(sn, target, username, password, round + 1,
                    round == 0 ? 5_000L : 30_000L, kick);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "反向连接重试异常，本链终止", "sn", sn,
                    "轮次", round + 1, "原因", e.getMessage());
            pendingKicks.remove(sn, kick);
        }
    }

    InetAddress[] resolveAddresses(String host) throws java.net.UnknownHostException {
        return InetAddress.getAllByName(host);
    }

    PinnedCrTransport.Target validateTarget(String url) throws Exception {
        URI uri = URI.create(url.trim());
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("非法反向连接协议: " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("反向连接缺少主机名");
        }
        if (uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("反向连接不允许 userinfo 或 fragment");
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if (uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("反向连接端口非法");
        }
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(scheme) ? 443 : 80);
        boolean literal = host.contains(":") || host.matches("[0-9.]+");
        InetAddress[] addresses = literal ? new InetAddress[]{InetAddress.getByName(host)} : resolveAddresses(host);
        if (addresses.length == 0) {
            throw new IllegalArgumentException("反向连接主机无解析地址");
        }
        boolean privateLan = true;
        for (InetAddress addr : addresses) {
            if (addr.isAnyLocalAddress() || addr.isLinkLocalAddress() || addr.isMulticastAddress()) {
                throw new IllegalArgumentException("反向连接禁止访问保留/链路本地地址");
            }
            if (addr.isLoopbackAddress()) {
                if (!crAllowLoopback || port == serverPort
                        || (props.getPorts() != null && props.getPorts().contains(port))) {
                    throw new IllegalArgumentException("反向连接禁止访问本机管理或服务端口");
                }
            }
            privateLan &= addr.isSiteLocalAddress() || addr.isLoopbackAddress();
        }
        return new PinnedCrTransport.Target(uri, host, port, addresses[0], privateLan, literal);
    }

    private static boolean isDigest(String challenge) {
        return challenge != null && challenge.trim().regionMatches(true, 0, "Digest", 0, 6);
    }

    private String authorization(String challenge, String url, String username, String password) {
        if (isDigest(challenge)) {
            return digest(challenge, url, username, password);
        }
        String up = username + ":" + password;
        return "Basic " + Base64.getEncoder().encodeToString(up.getBytes(StandardCharsets.UTF_8));
    }

    private String digest(String challenge, String url, String username, String password) {
        Map<String, String> p = new java.util.HashMap<>();
        Matcher m = Pattern.compile("([A-Za-z0-9_-]+)\\s*=\\s*(?:\"([^\"]*)\"|([^,\\s]+))").matcher(challenge);
        while (m.find()) {
            p.put(m.group(1).toLowerCase(), m.group(2) != null ? m.group(2) : m.group(3));
        }
        String realm = p.getOrDefault("realm", "");
        String nonce = p.getOrDefault("nonce", "");
        String rawQop = p.getOrDefault("qop", "");
        String selectedQop = null;
        if (rawQop != null && !rawQop.isBlank()) {
            for (String tok : rawQop.split(",")) {
                String t = tok.trim().toLowerCase();
                if ("auth".equals(t)) {
                    selectedQop = "auth";
                    break;
                }
                if ("auth-int".equals(t) && selectedQop == null) {
                    selectedQop = "auth-int";
                }
            }
        }
        String cnonce = HexFormat.of().formatHex(randBytes());
        String nc = "00000001";
        URI u = URI.create(url);
        String uri = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
        if (u.getRawQuery() != null && !u.getRawQuery().isEmpty()) {
            uri += "?" + u.getRawQuery();
        }

        String rawAlgo = p.get("algorithm");
        String algo = (rawAlgo == null || rawAlgo.isBlank() ? "MD5" : rawAlgo.trim()).toUpperCase();
        boolean sha256 = algo.startsWith("SHA-256");
        boolean sess = algo.endsWith("-SESS");
        if (!algo.equals("MD5") && !algo.equals("MD5-SESS") && !sha256) {
            throw new IllegalArgumentException("不支持的 Digest 算法: " + rawAlgo);
        }
        String hashAlg = sha256 ? "SHA-256" : "MD5";
        String ha1 = hash(hashAlg, username + ":" + realm + ":" + password);
        if (sess) {
            ha1 = hash(hashAlg, ha1 + ":" + nonce + ":" + cnonce);
        }
        String ha2 = "auth-int".equals(selectedQop)
                ? hash(hashAlg, "GET:" + uri + ":" + hash(hashAlg, ""))
                : hash(hashAlg, "GET:" + uri);
        String response;
        StringBuilder sbAuth = new StringBuilder("Digest username=\"")
                .append(username).append("\", realm=\"").append(realm)
                .append("\", nonce=\"").append(nonce).append("\", uri=\"").append(uri).append("\"");
        if (rawAlgo != null && !rawAlgo.isBlank()) {
            sbAuth.append(", algorithm=").append(rawAlgo.trim());
        }
        sbAuth.append(", response=\"");
        if (selectedQop != null) {
            response = hash(hashAlg, ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + selectedQop + ":" + ha2);
            sbAuth.append(response).append("\", qop=").append(selectedQop).append(", nc=").append(nc)
                    .append(", cnonce=\"").append(cnonce).append("\"");
        } else {
            response = hash(hashAlg, ha1 + ":" + nonce + ":" + ha2);
            sbAuth.append(response).append("\"");
            if (sess) {
                sbAuth.append(", cnonce=\"").append(cnonce).append("\", nc=").append(nc);
            }
        }
        if (p.containsKey("opaque")) {
            sbAuth.append(", opaque=\"").append(p.get("opaque")).append("\"");
        }
        return sbAuth.toString();
    }

    private byte[] randBytes() {
        byte[] b = new byte[8];
        SECURE_RANDOM.nextBytes(b);
        return b;
    }

    private String hash(String algorithm, String s) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance(algorithm).digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            return "";
        }
    }

    private String maskUrl(String url) {
        return url.replaceAll("(http://)[^/@]*@", "$1***@");
    }
}
