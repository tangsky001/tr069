/**
 * @author: tangsky001
 * @date:   2026年11月15日 上午3:04:04.690
 *
 */

package com.PilotACS.service;

import com.PilotACS.common.log.Logs;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 公网隧道客户端，实现外网云登录（启动自动连接，有界并发与逐代连接隔离） */
@Service
@RequiredArgsConstructor
public class TunnelClient {

    private final OpsRemoteService opsRemoteService;

    /** 自建公网隧道服务器清单（逗号分隔 host[:port]，默认留空不主动外连） */
    @Value("${acs.tunnel.servers:}")
    private String configuredServers;

    /** 自建公网隧道域名后缀（可选） */
    @Value("${acs.tunnel.domain-suffix:}")
    private String configuredDomainSuffix;

    private List<Server> configuredServerList() {
        if (configuredServers == null || configuredServers.isBlank()) {
            return List.of();
        }
        List<Server> list = new java.util.ArrayList<>();
        int idx = 1;
        for (String raw : configuredServers.split(",")) {
            String item = raw == null ? "" : raw.trim();
            if (item.isEmpty()) {
                continue;
            }
            String host = item;
            int port = 7000;
            int colon = item.lastIndexOf(':');
            if (colon > 0 && colon < item.length() - 1) {
                try {
                    port = Integer.parseInt(item.substring(colon + 1).trim());
                    host = item.substring(0, colon).trim();
                } catch (NumberFormatException ignored) {
                    host = item;
                }
            }
            if (!host.isEmpty()) {
                list.add(new Server(host, port, false, "隧道服务器#" + idx++));
            }
        }
        return list;
    }

    /** 建连超时（毫秒） */
    private static final int CONNECT_TIMEOUT_MS = 5000;
    /** 握手读取超时（毫秒） */
    private static final int HANDSHAKE_TIMEOUT_MS = 10000;
    /** 帧体积硬上限（16MB）与字符串长度上限（64KB） */
    private static final int MAX_FRAME_BYTES = 16 * 1024 * 1024;
    private static final int MAX_STRING_BYTES = 64 * 1024;
    /** 心跳间隔（秒） */
    private static final int HEARTBEAT_INTERVAL = 30;
    /** 重连间隔（秒） */
    private static final int RECONNECT_INTERVAL = 10;

    /** 一台隧道服务器 */
    private record Server(String host, int port, boolean tls, String name) {
    }

    /** 单代隧道连接，独立持有 socket / 流 / 写锁，避免跨代混用 */
    private static final class TunnelConn {
        final Socket socket;
        final DataInputStream in;
        final DataOutputStream out;
        final Object writeLock = new Object();
        final AtomicBoolean closed = new AtomicBoolean(false);

        TunnelConn(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new DataInputStream(socket.getInputStream());
            this.out = new DataOutputStream(socket.getOutputStream());
        }

        boolean isOpen() {
            return !closed.get() && !socket.isClosed();
        }

        void closeQuietly() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            try { in.close(); } catch (IOException ignored) {}
            try { out.close(); } catch (IOException ignored) {}
            try { if (!socket.isClosed()) socket.close(); } catch (IOException ignored) {}
        }
    }

    /** 本地服务端口 */
    @Value("${server.port:8888}")
    private int localPort;

    private static final byte TYPE_HANDSHAKE = 1;
    private static final byte TYPE_HANDSHAKE_RESP = 2;
    private static final byte TYPE_HEARTBEAT = 3;
    private static final byte TYPE_HTTP_REQUEST = 4;
    private static final byte TYPE_HTTP_RESPONSE = 5;
    private static final byte TYPE_DISCONNECT = 6;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile TunnelConn activeConn;

    /** 控制循环与心跳独立单/双线程池，转发任务使用有界池隔离 */
    private final ExecutorService controlExecutor = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "tunnel-control");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService forwardExecutor = new ThreadPoolExecutor(
            2, 16, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(64),
            r -> {
                Thread t = new Thread(r, "tunnel-forward");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy());

    /** 复用的 HttpClient（固定 HTTP/1.1 避免伪头，透传本地响应头） */
    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    /** 当前已连接的隧道服务器 */
    private volatile Server currentServer;
    private volatile String assignedDomainSuffix;

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        startIfNeeded();
    }

    public void startIfNeeded() {
        if (configuredServerList().isEmpty()) {
            Logs.info(Logs.Module.TUNNEL, "未配置公网隧道服务器（acs.tunnel.servers），跳过外网穿透连接");
            return;
        }
        if (running.compareAndSet(false, true)) {
            controlExecutor.submit(this::connectLoop);
        }
    }

    /** 停止隧道 */
    @PreDestroy
    public void stop() {
        running.set(false);
        TunnelConn conn = activeConn;
        activeConn = null;
        if (conn != null) {
            conn.closeQuietly();
        }
        controlExecutor.shutdownNow();
        forwardExecutor.shutdownNow();
        Logs.info(Logs.Module.TUNNEL, "客户端已停止");
    }

    private void connectLoop() {
        while (running.get()) {
            try {
                List<Server> servers = configuredServerList();
                if (servers.isEmpty()) {
                    return;
                }
                List<Probe> probes = probeServers(servers);
                if (probes.isEmpty()) {
                    Logs.warn(Logs.Module.TUNNEL, "全部隧道服务器探测失败", "服务器数", servers.size());
                }
                boolean connected = false;
                for (Probe p : probes) {
                    if (!running.get()) {
                        break;
                    }
                    try {
                        connect(p.server(), p.latencyMs());
                        connected = true;
                        break;
                    } catch (Exception e) {
                        Logs.warn(Logs.Module.TUNNEL, p.server().name() + "连接失败",
                                "地址", p.server().host() + ":" + p.server().port(), "原因", e.getMessage());
                    }
                }
                if (running.get()) {
                    Logs.info(Logs.Module.TUNNEL, connected ? "连接断开" : "本轮未能建立隧道",
                            "重连间隔(秒)", RECONNECT_INTERVAL);
                    sleep(RECONNECT_INTERVAL * 1000L);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /** 一次探测结果 */
    private record Probe(Server server, long latencyMs) {
    }

    /** 并发探测各服务器延迟，返回按延迟升序的可达清单 */
    private List<Probe> probeServers(List<Server> servers) throws InterruptedException {
        List<Probe> probes = new java.util.ArrayList<>();
        Probe[] results = new Probe[servers.size()];
        Thread[] threads = new Thread[servers.size()];
        for (int i = 0; i < servers.size(); i++) {
            final int idx = i;
            Server s = servers.get(i);
            threads[i] = new Thread(() -> results[idx] = probeOne(s));
            threads[i].setName("tunnel-probe-" + i);
            threads[i].start();
        }
        for (Thread t : threads) {
            t.join();
        }
        List<String> failedNames = new java.util.ArrayList<>();
        for (int i = 0; i < results.length; i++) {
            if (results[i] != null) {
                probes.add(results[i]);
            } else {
                failedNames.add(servers.get(i).name());
            }
        }
        probes.sort(java.util.Comparator.comparingLong(Probe::latencyMs));
        if (!probes.isEmpty()) {
            Probe best = probes.get(0);
            Logs.info(Logs.Module.TUNNEL, "隧道探测完成，选择延迟最低的 " + best.server().name());
            for (Probe p : probes) {
                Logs.info(Logs.Module.TUNNEL, "隧道探测明细", "服务器", p.server().name(),
                        "延迟", p.latencyMs() + "ms");
            }
            for (String name : failedNames) {
                Logs.info(Logs.Module.TUNNEL, "隧道探测明细", "服务器", name, "状态", "探测失败");
            }
        }
        return probes;
    }

    /** 单台探测，失败返回 null */
    private Probe probeOne(Server s) {
        long start = System.currentTimeMillis();
        try (Socket sock = new Socket()) {
            sock.connect(new java.net.InetSocketAddress(s.host(), s.port()), CONNECT_TIMEOUT_MS);
            return new Probe(s, System.currentTimeMillis() - start);
        } catch (Exception e) {
            Logs.warn(Logs.Module.TUNNEL, s.name() + "探测失败");
            return null;
        }
    }

    private void sleep(long ms) throws InterruptedException {
        Thread.sleep(ms);
    }

    /** 当前隧道对应的外网域名 */
    private static String publicDomain(Server s, String subdomain) {
        return subdomain + "." + domainSuffix(s);
    }

    /** 域名后缀 */
    private static String domainSuffix(Server s) {
        int dot = s.host().indexOf('.');
        return dot > 0 ? s.host().substring(dot + 1) : s.host();
    }

    /** 当前隧道域名后缀 */
    public String currentDomainSuffix() {
        String assigned = assignedDomainSuffix;
        if (assigned != null) return assigned;
        if (currentServer != null) {
            return domainSuffix(currentServer);
        }
        List<Server> servers = configuredServerList();
        if (!servers.isEmpty()) {
            return domainSuffix(servers.get(0));
        }
        return configuredDomainSuffix == null ? "" : configuredDomainSuffix.trim();
    }

    /** 新服务端返回实际域名；旧服务端的 ok 响应继续使用所连入口的后缀。 */
    static String resolveHandshakeDomain(String subdomain, String message, String legacyDomain) throws IOException {
        if ("ok".equals(message)) return legacyDomain;
        if (!message.startsWith(subdomain + ".") || message.length() > 253) {
            throw new IOException("隧道返回的域名与当前子域名不匹配");
        }
        for (String label : message.split("\\.", -1)) {
            if (!label.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) {
                throw new IOException("隧道返回的域名格式不合法");
            }
        }
        return message;
    }

    private void connect(Server s, long latencyMs) throws IOException {
        Logs.info(Logs.Module.TUNNEL, "正在连接{}，当前延迟[{}ms]", s.name(), latencyMs);

        Socket raw = null;
        TunnelConn conn = null;
        try {
            if (s.tls()) {
                SSLSocket ssl = (SSLSocket) SSLSocketFactory.getDefault().createSocket();
                ssl.connect(new java.net.InetSocketAddress(s.host(), s.port()), CONNECT_TIMEOUT_MS);
                ssl.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
                ssl.startHandshake();
                raw = ssl;
            } else {
                raw = new Socket();
                raw.connect(new java.net.InetSocketAddress(s.host(), s.port()), CONNECT_TIMEOUT_MS);
                raw.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
            }
            raw.setKeepAlive(true);
            conn = new TunnelConn(raw);

            String instanceId = opsRemoteService.ensureInstanceId();
            String subdomain = opsRemoteService.ensureSubdomain();
            sendHandshake(conn, instanceId, subdomain);

            byte respType = conn.in.readByte();
            if (respType != TYPE_HANDSHAKE_RESP) {
                throw new IOException("握手响应帧类型错误: " + respType);
            }
            int code = conn.in.readByte();
            int msgLen = conn.in.readInt();
            if (msgLen < 0 || msgLen > MAX_STRING_BYTES) {
                throw new IOException("握手响应消息长度非法: " + msgLen);
            }
            byte[] msgBytes = new byte[msgLen];
            conn.in.readFully(msgBytes);
            String msg = new String(msgBytes, java.nio.charset.StandardCharsets.UTF_8);

            if (code != 1) {
                Logs.warn(Logs.Module.TUNNEL, "握手失败", "原因", msg);
                if (msg.contains("conflict") || msg.contains("冲突")) {
                    Logs.info(Logs.Module.TUNNEL, "子域名冲突，重新生成");
                    opsRemoteService.regenerateSubdomain();
                }
                throw new IOException("握手被拒绝: " + msg);
            }

            // 握手完成后恢复无限读超时（服务端空闲时不回心跳包，避免 90s 周期误断正常隧道；死连接由 SO_KEEPALIVE 与 30s 心跳写检测）
            raw.setSoTimeout(0);
            String assignedDomain = resolveHandshakeDomain(subdomain, msg, publicDomain(s, subdomain));
            activeConn = conn;
            currentServer = s;
            assignedDomainSuffix = assignedDomain.substring(subdomain.length() + 1);
            Logs.info(Logs.Module.TUNNEL, "连接成功 {} 域名={}", s.name(), assignedDomain);
            final TunnelConn own = conn;
            controlExecutor.submit(() -> heartbeatLoop(own));
            readLoop(own);
        } finally {
            if (conn != null) {
                if (activeConn == conn) {
                    activeConn = null;
                }
                conn.closeQuietly();
            } else if (raw != null) {
                try { raw.close(); } catch (IOException ignored) {}
            }
        }
    }

    private void readLoop(TunnelConn conn) throws IOException {
        while (running.get() && conn.isOpen()) {
            byte type = conn.in.readByte();
            switch (type) {
                case TYPE_HTTP_REQUEST:
                    handleHttpRequest(conn);
                    break;
                case TYPE_HEARTBEAT:
                    break;
                case TYPE_DISCONNECT:
                    Logs.info(Logs.Module.TUNNEL, "服务器通知断开");
                    conn.closeQuietly();
                    return;
                default:
                    Logs.warn(Logs.Module.TUNNEL, "未知帧类型，忽略", "类型", type);
                    break;
            }
        }
    }

    private void handleHttpRequest(TunnelConn conn) throws IOException {
        String requestId = readString(conn);
        int bodyLen = conn.in.readInt();
        if (bodyLen < 0 || bodyLen > MAX_FRAME_BYTES) {
            throw new IOException("请求帧长度非法: " + bodyLen);
        }
        byte[] httpBytes = new byte[bodyLen];
        conn.in.readFully(httpBytes);
        try {
            forwardExecutor.submit(() -> forwardToLocal(conn, requestId, httpBytes));
        } catch (RejectedExecutionException e) {
            Logs.warn(Logs.Module.TUNNEL, "隧道转发队列已满，拒绝请求", "requestId", requestId);
            byte[] busy = ("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            sendHttpResponse(conn, requestId, busy);
        }
    }

    /** HTTP 请求转发到本地服务 */
    private void forwardToLocal(TunnelConn conn, String requestId, byte[] httpBytes) {
        try {
            int headerEnd = indexOf(httpBytes, "\r\n\r\n");
            int headLen = headerEnd < 0 ? Math.min(httpBytes.length, 65536) : headerEnd;
            String head = new String(httpBytes, 0, headLen, java.nio.charset.StandardCharsets.UTF_8);
            String[] lines = head.split("\r\n");
            if (lines.length == 0) {
                throw new IllegalArgumentException("空 HTTP 请求行");
            }
            String[] requestLine = lines[0].split(" ", 3);
            String method = requestLine[0];
            String path = requestLine.length > 1 ? requestLine[1] : "/";
            if (!path.startsWith("/")) {
                path = "/" + path;
            }

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + localPort + path))
                    .timeout(Duration.ofSeconds(30));

            int bodyStart = headerEnd < 0 ? -1 : headerEnd + 4;
            byte[] body = bodyStart > 0 && bodyStart < httpBytes.length
                    ? java.util.Arrays.copyOfRange(httpBytes, bodyStart, httpBytes.length)
                    : new byte[0];

            for (int i = 1; i < lines.length; i++) {
                String line = lines[i];
                int colon = line.indexOf(':');
                if (colon < 0) continue;
                String name = line.substring(0, colon).trim();
                String value = line.substring(colon + 1).trim();
                if (name.isEmpty() || isHopByHopHeader(name) || isUntrustedProxyHeader(name)) {
                    continue;
                }
                try {
                    reqBuilder.header(name, value);
                } catch (IllegalArgumentException ignored) {
                }
            }

            if ("GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method) || "DELETE".equalsIgnoreCase(method)) {
                reqBuilder.method(method, HttpRequest.BodyPublishers.noBody());
            } else {
                reqBuilder.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            }

            HttpResponse<java.io.InputStream> resp = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());
            byte[] respBody = readBounded(resp.body(), MAX_FRAME_BYTES);

            StringBuilder respHead = new StringBuilder();
            int statusCode = resp.statusCode();
            respHead.append("HTTP/1.1 ").append(statusCode).append(" ").append(statusText(statusCode)).append("\r\n");
            for (Map.Entry<String, java.util.List<String>> entry : resp.headers().map().entrySet()) {
                String headerName = entry.getKey();
                if (headerName == null) continue;
                if (headerName.equalsIgnoreCase("Content-Length")
                        || headerName.equalsIgnoreCase("Transfer-Encoding")
                        || headerName.equalsIgnoreCase("Connection")
                        || headerName.startsWith(":")) {
                    continue;
                }
                for (String v : entry.getValue()) {
                    respHead.append(headerName).append(": ").append(v).append("\r\n");
                }
            }
            respHead.append("Content-Length: ").append(respBody.length).append("\r\n")
                    .append("Connection: close\r\n\r\n");

            byte[] respHeadBytes = respHead.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] respBytes = new byte[respHeadBytes.length + respBody.length];
            System.arraycopy(respHeadBytes, 0, respBytes, 0, respHeadBytes.length);
            System.arraycopy(respBody, 0, respBytes, respHeadBytes.length, respBody.length);

            sendHttpResponse(conn, requestId, respBytes);

        } catch (Exception e) {
            Logs.warn(Logs.Module.TUNNEL, "转发本地服务失败", "原因", e.getMessage());
            byte[] err = ("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            sendHttpResponse(conn, requestId, err);
        }
    }

    private static byte[] readBounded(java.io.InputStream in, int maxBytes) throws IOException {
        try (java.io.InputStream stream = in;
             java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = stream.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("响应体超过上限 " + maxBytes + " 字节");
                }
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private static boolean isUntrustedProxyHeader(String name) {
        return name.equalsIgnoreCase("X-Forwarded-For")
                || name.equalsIgnoreCase("X-Real-IP")
                || name.equalsIgnoreCase("Proxy-Client-IP")
                || name.equalsIgnoreCase("WL-Proxy-Client-IP");
    }

    /** 状态码对应文案 */
    private static String statusText(int code) {
        return switch (code / 100) {
            case 1 -> code == 100 ? "Continue" : code == 101 ? "Switching Protocols" : "OK";
            case 2 -> code == 200 ? "OK" : code == 201 ? "Created" : code == 202 ? "Accepted"
                    : code == 204 ? "No Content" : code == 206 ? "Partial Content" : "OK";
            case 3 -> code == 301 ? "Moved Permanently" : code == 302 ? "Found" : code == 304 ? "Not Modified"
                    : code == 307 ? "Temporary Redirect" : code == 308 ? "Permanent Redirect" : "Redirect";
            case 4 -> code == 401 ? "Unauthorized" : code == 403 ? "Forbidden" : code == 404 ? "Not Found"
                    : code == 405 ? "Method Not Allowed" : code == 408 ? "Request Timeout"
                    : code == 409 ? "Conflict" : code == 413 ? "Payload Too Large"
                    : code == 415 ? "Unsupported Media Type" : "Bad Request";
            case 5 -> code == 501 ? "Not Implemented" : code == 502 ? "Bad Gateway"
                    : code == 503 ? "Service Unavailable" : code == 504 ? "Gateway Timeout"
                    : "Internal Server Error";
            default -> "Unknown";
        };
    }

    private void heartbeatLoop(TunnelConn conn) {
        while (running.get() && conn.isOpen() && activeConn == conn) {
            try {
                Thread.sleep(HEARTBEAT_INTERVAL * 1000L);
                if (!conn.isOpen() || activeConn != conn) {
                    return;
                }
                synchronized (conn.writeLock) {
                    conn.out.writeByte(TYPE_HEARTBEAT);
                    conn.out.flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (IOException e) {
                Logs.warn(Logs.Module.TUNNEL, "心跳发送失败", "原因", e.getMessage());
                conn.closeQuietly();
                return;
            }
        }
    }

    private void sendHandshake(TunnelConn conn, String instanceId, String subdomain) throws IOException {
        synchronized (conn.writeLock) {
            conn.out.writeByte(TYPE_HANDSHAKE);
            writeString(conn, instanceId);
            writeString(conn, subdomain);
            conn.out.flush();
        }
    }

    private void sendHttpResponse(TunnelConn conn, String requestId, byte[] respBytes) {
        if (!conn.isOpen()) {
            return;
        }
        try {
            synchronized (conn.writeLock) {
                conn.out.writeByte(TYPE_HTTP_RESPONSE);
                writeString(conn, requestId);
                conn.out.writeInt(respBytes.length);
                conn.out.write(respBytes);
                conn.out.flush();
            }
        } catch (IOException e) {
            Logs.warn(Logs.Module.TUNNEL, "响应发送失败", "原因", e.getMessage());
            conn.closeQuietly();
        }
    }

    private void writeString(TunnelConn conn, String s) throws IOException {
        byte[] b = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        conn.out.writeInt(b.length);
        conn.out.write(b);
    }

    private String readString(TunnelConn conn) throws IOException {
        int len = conn.in.readInt();
        if (len < 0 || len > MAX_STRING_BYTES) {
            throw new IOException("字符串帧长度非法: " + len);
        }
        byte[] b = new byte[len];
        conn.in.readFully(b);
        return new String(b, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** 判断是否逐跳头 */
    private static boolean isHopByHopHeader(String name) {
        return name.equalsIgnoreCase("Host")
                || name.equalsIgnoreCase("Content-Length")
                || name.equalsIgnoreCase("Transfer-Encoding")
                || name.equalsIgnoreCase("Connection")
                || name.equalsIgnoreCase("Keep-Alive")
                || name.equalsIgnoreCase("Proxy-Connection")
                || name.equalsIgnoreCase("Upgrade")
                || name.equalsIgnoreCase("TE")
                || name.equalsIgnoreCase("Trailer")
                || name.equalsIgnoreCase("Expect");
    }

    private static int indexOf(byte[] data, String sep) {
        byte[] sepBytes = sep.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        outer:
        for (int i = 0; i <= data.length - sepBytes.length; i++) {
            for (int j = 0; j < sepBytes.length; j++) {
                if (data[i + j] != sepBytes[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
