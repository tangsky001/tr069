/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.service;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.session.SessionRegistry;
import com.PilotACS.common.log.Logs;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** ACS → CPE 反向连接 */
@Service
@RequiredArgsConstructor
public class ConnectionRequestService {

    private final CpeProperties props;
    private final SessionRegistry registry;

    private static final int MAX_KICKS = 10;
    /** 排空响应流的上限，防止设备返回大报文拖垮连接 */
    private static final int MAX_DRAIN_BYTES = 65536;
    /** 踢成功后等待设备 Inform 的归因窗口 */
    private static final long KICK_INFORM_WINDOW_MS = 60_000L;
    /** HTTP 200 后等设备真正上报的校验窗口；超时视为"CR 送达但设备没醒" */
    private static final long KICK_CONFIRM_MS = 8_000L;

    /** 本机 ACS 管理端口（回环地址校验用） */
    @Value("${server.port:8888}")
    private int serverPort;
    /** 是否允许反连回环地址（测试环境可开） */
    @Value("${acs.cpe.cr-allow-loopback:false}")
    private boolean crAllowLoopback;

    /** CR 唤醒调度池：多台离线设备并行反踢（单线程时一台设备退避链可拖死所有唤醒），大小 acs.cpe.cr-threads */
    private ScheduledExecutorService retryPool;

    @jakarta.annotation.PostConstruct
    void initRetryPool() {
        retryPool = Executors.newScheduledThreadPool(Math.max(1, props.getCrThreads()),
                Thread.ofVirtual().name("cr-retry-", 0).factory());
    }

    @jakarta.annotation.PreDestroy
    void shutdown() {
        for (Kick k : pendingKicks.values()) {
            k.cancel();
        }
        pendingKicks.clear();
        if (retryPool != null) {
            retryPool.shutdownNow();
        }
    }

    /** 一条重试链；currentFuture 始终指向链上最近一次调度，便于被新链取代时整体取消 */
    private static final class Kick {
        final long chain;
        final AtomicReference<ScheduledFuture<?>> currentFuture = new AtomicReference<>();

        Kick(long chain) {
            this.chain = chain;
        }

        void cancel() {
            ScheduledFuture<?> f = currentFuture.getAndSet(null);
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

    /** 唤醒设备（支持指定凭据） */
    public boolean wake(String url, String username, String password) {
        if (url == null || url.isBlank()) {
            return false;
        }
        // 设备侧凭据优先（设备 CR 账密被外部平台改过时，默认账号先试反而多绕一轮）；
        // 密码允许空串：部分设备 CR 密码就是空，原先要求非空导致空密码设备只能走默认账号；
        // 传入账号等于默认账号但密码为空而默认密码非空时，视为外部平台清空了密码，先试默认密码再试空密码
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
            if (!(hasDeviceUser && defaultUser.equals(username) && defaultPass.equals(devPass))) {
                pairs.add(new String[]{defaultUser, defaultPass});
            }
        }
        boolean foreignCred = hasDeviceUser && !username.equals(defaultUser);

        String lastAuth = null;
        int lastCode = 0;
        outer:
        for (String[] cred : pairs) {
            try {
                HttpURLConnection conn = open(url);
                int code;
                String auth;
                try {
                    code = conn.getResponseCode();
                    auth = selectAuthChallenge(conn);
                    drainQuietly(conn);
                } finally {
                    conn.disconnect();
                }
                if (code == 200 || code == 204) {
                    return true;
                }
                if (auth == null || code != 401) {
                    Logs.warn(Logs.Module.CPE_PUSH, "反向连接被拒", "url", maskUrl(url), "状态码", code);
                    return false;
                }
                // 外部平台凭据且设备不走 Digest（Basic 挑战无 nonce，说明密码校验在前）：
                // 再补试默认账号对大概率白试，直接跳过
                if (!isDigest(auth) && foreignCred && defaultUser.equals(cred[0]) && defaultPass.equals(cred[1])) {
                    continue;
                }
                // attempt=1 用于 stale=true 换新 challenge 重试一次
                for (int attempt = 0; attempt < 2; attempt++) {
                    HttpURLConnection conn2 = open(url);
                    int code2;
                    String nextAuth;
                    try {
                        conn2.setRequestProperty("Authorization", authorization(auth, url, cred[0], cred[1]));
                        code2 = conn2.getResponseCode();
                        nextAuth = selectAuthChallenge(conn2);
                        drainQuietly(conn2);
                    } finally {
                        conn2.disconnect();
                    }
                    if (code2 == 200 || code2 == 204) {
                        Logs.info(Logs.Module.CPE_PUSH, "反向连接认证成功", "url", maskUrl(url), "账号", cred[0],
                                "认证方式", isDigest(auth) ? "Digest" : "Basic");
                        return true;
                    }
                    lastCode = code2;
                    lastAuth = nextAuth != null ? nextAuth : auth;
                    if (code2 != 401 || attempt != 0 || nextAuth == null
                            || !nextAuth.toLowerCase().contains("stale=true")) {
                        continue outer;
                    }
                    auth = nextAuth;
                }
            } catch (Exception e) {
                lastCode = 0;
                lastAuth = "error: " + e.getMessage();
                // 网络层异常时换账号也是白试，直接终止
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
                !netError && foreignCred ? "提示" : null,
                !netError && foreignCred ? "设备侧 CR 账密被外部平台改过，请重新下发 ConnectionRequestUsername/Password" : null);
        return false;
    }

    /** 多个 WWW-Authenticate 头时优先取 Digest 挑战（部分设备同时回 Basic 和 Digest） */
    private static String selectAuthChallenge(HttpURLConnection conn) {
        Map<String, List<String>> headers = conn.getHeaderFields();
        if (headers != null) {
            String fallback = null;
            for (Map.Entry<String, List<String>> e : headers.entrySet()) {
                if (e.getKey() == null || !e.getKey().equalsIgnoreCase("WWW-Authenticate") || e.getValue() == null) {
                    continue;
                }
                for (String v : e.getValue()) {
                    if (isDigest(v)) {
                        return v;
                    }
                    if (fallback == null && v != null && !v.isBlank()) {
                        fallback = v;
                    }
                }
            }
            if (fallback != null) {
                return fallback;
            }
        }
        return conn.getHeaderField("WWW-Authenticate");
    }

    /** 排空并关闭响应流，避免 keep-alive 连接因未读尽而泄漏 */
    private static void drainQuietly(HttpURLConnection conn) {
        try {
            InputStream in = conn.getResponseCode() >= 400 ? conn.getErrorStream() : conn.getInputStream();
            if (in == null) {
                return;
            }
            try (InputStream s = in) {
                byte[] buf = new byte[512];
                int n;
                int total = 0;
                while ((n = s.read(buf)) != -1 && (total += n) < MAX_DRAIN_BYTES) {
                    // 只排空不消费
                }
            }
        } catch (Exception ignore) {
            // 排空失败不影响结果
        }
    }

    /** 唤醒并带重试（出现活会话即停） */
    public void wakeWithRetry(String sn, String url, String username, String password) {
        if (sn == null || sn.isBlank() || url == null || url.isBlank()) {
            return;
        }
        Kick next = new Kick(System.nanoTime());
        Kick old = pendingKicks.put(sn, next);
        if (old != null) {
            old.cancel();
        }
        scheduleKick(sn, url, username, password, 0, 0, next);
    }

    private ScheduledFuture<?> scheduleKick(String sn, String url, String username, String password,
                                            int round, long delayMs, Kick kick) {
        ScheduledFuture<?> future = retryPool.schedule(() -> {
            if (pendingKicks.get(sn) != kick) {
                return;
            }
            try {
                if (registry.bySn(sn) != null) {
                    Logs.info(Logs.Module.CPE_PUSH, "设备已有活会话，停止反向连接", "sn", sn, "已踢", round + 1);
                    pendingKicks.remove(sn, kick);
                    return;
                }
                long kickedAt = System.currentTimeMillis();
                if (wake(url, username, password)) {
                    // HTTP 200 只代表 CR 请求被设备 HTTP 服务受理，不代表设备会发起 Inform
                    // （同 IP/端口多设备串台、设备忽略 CR 时都只会 200 不上报）。
                    // 先挂标记，8 秒后校验是否真的有该 SN 的 Inform；没来就继续重试并告警
                    Logs.info(Logs.Module.CPE_PUSH, "反向连接请求已送达，等待设备上报确认",
                            "sn", sn, "第几次", round + 1);
                    registry.markKickPending(sn, KICK_INFORM_WINDOW_MS);
                    scheduleConfirm(sn, url, username, password, round, kick, kickedAt);
                    return;
                }
                if (round + 1 >= MAX_KICKS) {
                    Logs.warn(Logs.Module.CPE_PUSH, "反向连接重试放弃", "sn", sn, "次数", MAX_KICKS);
                    pendingKicks.remove(sn, kick);
                    return;
                }
                scheduleKick(sn, url, username, password, round + 1,
                        round == 0 ? 5_000L : 30_000L, kick);
            } catch (Exception e) {
                Logs.warn(Logs.Module.CPE_PUSH, "反向连接重试异常，本链终止", "sn", sn,
                        "轮次", round + 1, "原因", e.getMessage());
                pendingKicks.remove(sn, kick);
            }
        }, delayMs, TimeUnit.MILLISECONDS);
        kick.currentFuture.set(future);
        if (pendingKicks.get(sn) != kick) {
            future.cancel(false);
        }
        return future;
    }

    /** 校验 CR 是否真的唤醒了目标设备：只认该 SN 在踢之后的新 Inform，周期上报不算命中 */
    private void scheduleConfirm(String sn, String url, String username, String password,
                                 int round, Kick kick, long kickedAt) {
        retryPool.schedule(() -> {
            if (pendingKicks.get(sn) != kick) {
                return;
            }
            if (registry.lastInformAt(sn) >= kickedAt - 1_000L) {
                Logs.info(Logs.Module.CPE_PUSH, "反向连接命中：设备已上报 Inform（排队任务已装载）", "sn", sn,
                        "第几次", round + 1);
                pendingKicks.remove(sn, kick);
                return;
            }
            // HTTP 200 但设备没醒：明确告警（串台/CR 地址不可达），继续重试而不是假成功
            Logs.warn(Logs.Module.CPE_PUSH,
                    "CR 请求已送达但设备未上报（疑似 CR 地址串台/设备忽略 CR），继续重试",
                    "sn", sn, "第几次", round + 1, "校验窗口ms", KICK_CONFIRM_MS);
            if (round + 1 >= MAX_KICKS) {
                Logs.warn(Logs.Module.CPE_PUSH, "反向连接命中校验重试放弃", "sn", sn,
                        "次数", MAX_KICKS, "建议", "检查 CR URL 端口映射/两设备是否共用地址");
                pendingKicks.remove(sn, kick);
                return;
            }
            scheduleKick(sn, url, username, password, round + 1, 5_000L, kick);
        }, KICK_CONFIRM_MS, TimeUnit.MILLISECONDS);
    }

    private HttpURLConnection open(String url) throws Exception {
        // 安全校验：CR URL 来自设备上报的 ManagementServer.URL，可能被篡改用于打内网（SSRF）
        URI uri = URI.create(url.trim());
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("非法反向连接协议: " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("反向连接缺少主机名");
        }
        int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(scheme) ? 443 : 80);
        InetAddress addr = InetAddress.getByName(host);
        if (addr.isAnyLocalAddress() || addr.isLinkLocalAddress() || addr.isMulticastAddress()) {
            throw new IllegalArgumentException("反向连接禁止访问保留/链路本地地址");
        }
        // 回环地址仅白名单放开；指向本机 ACS 端口的一律拒绝
        if (addr.isLoopbackAddress()
                && (!crAllowLoopback || port == serverPort
                        || (props.getPorts() != null && props.getPorts().contains(port)))) {
            throw new IllegalArgumentException("反向连接禁止访问本机管理或服务端口");
        }
        int timeoutMs = Math.max(500, props.getCrTimeoutMs());
        HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
        // 设备侧 302 可能引到内网地址，禁止跟随重定向
        conn.setInstanceFollowRedirects(false);
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        return conn;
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
        // 键名统一小写（设备发 Realm=/Nonce= 大写形态也要能解析）
        Map<String, String> p = new HashMap<>();
        Matcher m = Pattern.compile("([A-Za-z0-9_-]+)\\s*=\\s*(?:\"([^\"]*)\"|([^,\\s]+))").matcher(challenge);
        while (m.find()) {
            p.put(m.group(1).toLowerCase(), m.group(2) != null ? m.group(2) : m.group(3));
        }
        String realm = p.getOrDefault("realm", "");
        String nonce = p.getOrDefault("nonce", "");
        // qop 可能是多 token（qop="auth,auth-int"），优先 auth，其次 auth-int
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

        // algorithm 原样回显（部分设备校验大小写，大写后回不认）
        String rawAlgo = p.get("algorithm");
        String algo = (rawAlgo == null || rawAlgo.isBlank() ? "MD5" : rawAlgo.trim()).toUpperCase();
        boolean sha256 = algo.startsWith("SHA-256");
        boolean sess = algo.endsWith("-SESS");
        // MD5-SESS 显式放行（部分设备 challenge 指定 MD5-SESS，原先被误拒）
        if (!algo.equals("MD5") && !algo.equals("MD5-SESS") && !sha256) {
            throw new IllegalArgumentException("不支持的 Digest 算法: " + rawAlgo);
        }
        String hashAlg = sha256 ? "SHA-256" : "MD5";
        String ha1 = hash(hashAlg, username + ":" + realm + ":" + password);
        if (sess) {
            ha1 = hash(hashAlg, ha1 + ":" + nonce + ":" + cnonce);
        }
        // auth-int 的 HA2 需拼请求体哈希（GET 无体，即空串哈希）
        String ha2 = "auth-int".equals(selectedQop)
                ? hash(hashAlg, "GET:" + uri + ":" + hash(hashAlg, ""))
                : hash(hashAlg, "GET:" + uri);
        StringBuilder sbAuth = new StringBuilder("Digest username=\"").append(username)
                .append("\", realm=\"").append(realm)
                .append("\", nonce=\"").append(nonce)
                .append("\", uri=\"").append(uri).append("\"");
        if (rawAlgo != null && !rawAlgo.isBlank()) {
            sbAuth.append(", algorithm=").append(rawAlgo.trim());
        }
        sbAuth.append(", response=\"");
        String response;
        if (selectedQop != null) {
            response = hash(hashAlg, ha1 + ":" + nonce + ":" + nc + ":" + cnonce + ":" + selectedQop + ":" + ha2);
            sbAuth.append(response).append("\", qop=").append(selectedQop)
                    .append(", nc=").append(nc).append(", cnonce=\"").append(cnonce).append("\"");
        } else {
            response = hash(hashAlg, ha1 + ":" + nonce + ":" + ha2);
            sbAuth.append(response).append("\"");
            // MD5-SESS 无 qop 时也要补 cnonce/nc，否则设备无法重算 HA1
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
        new java.security.SecureRandom().nextBytes(b);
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
