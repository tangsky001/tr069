/**
 * @author: tangsky001
 * @date:   2026年11月19日
 *
 */

package com.PilotACS.cpe.server.netty;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.server.CwmpService;
import com.PilotACS.common.log.Logs;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.AttributeKey;
import io.netty.util.ReferenceCountUtil;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** CWMP 报文处理器（IO 线程零阻塞方法/认证预检 + AUTO_READ 背压 + Java 21 虚拟线程并发执行与在飞限流，杜绝 ByteBuf 积压 OOM 与 16 线程饥饿） */
@Component
@ChannelHandler.Sharable
public class CwmpNettyHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    private static final AttributeKey<String> ATTR_SESSION_ID = AttributeKey.valueOf("cwmp.sessionId");
    private static final AttributeKey<Boolean> ATTR_IN_FLIGHT = AttributeKey.valueOf("cwmp.inFlight");
    private static final AttributeKey<String> ATTR_UPLOAD_SESSION_ID = AttributeKey.valueOf("cwmp.uploadSessionId");
    private static final AttributeKey<Boolean> ATTR_CLOSING = AttributeKey.valueOf("cwmp.closing");
    private static final int MAX_IN_FLIGHT_REQUESTS = 1024;
    private static final long GRACEFUL_CLOSE_DELAY_MS = 2000L;

    @FunctionalInterface
    interface ReplyProcessor {
        CwmpService.Reply process(String body, String sessionId, String remoteAddr, String requestAcsUrl);
    }

    private final ReplyProcessor replyProcessor;
    private final Consumer<String> sessionToucher;
    private final CpeProperties props;
    private volatile ExecutorService bizExecutor;
    private volatile Semaphore bizPermits;

    @org.springframework.beans.factory.annotation.Autowired
    public CwmpNettyHandler(CwmpService cwmpService, CpeProperties props) {
        this(props, cwmpService::processRequest, cwmpService::touchSession);
    }

    CwmpNettyHandler(CpeProperties props, ReplyProcessor replyProcessor) {
        this(props, replyProcessor, sid -> { });
    }

    CwmpNettyHandler(CpeProperties props, ReplyProcessor replyProcessor, Consumer<String> sessionToucher) {
        this.replyProcessor = replyProcessor;
        this.sessionToucher = sessionToucher;
        this.props = props;
        initExecutor();
    }

    /**
     * 装在 HttpObjectAggregator 之前：聚合器要等整个请求体收齐才交给业务，
     * 慢链路上设备上传大回包期间会话一直不刷新，会被巡检误判空闲超时。
     * 这里每收到请求头或请求体分段就刷新所属会话；只做刷新，不改报文。
     */
    ChannelInboundHandlerAdapter bodyProgress() {
        return progressHandler;
    }

    private final ChannelInboundHandlerAdapter progressHandler = new ProgressHandler();

    @ChannelHandler.Sharable
    private final class ProgressHandler extends ChannelInboundHandlerAdapter {
        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
            if (msg instanceof HttpRequest request) {
                String sid = cookieSession(request);
                ctx.channel().attr(ATTR_UPLOAD_SESSION_ID).set(sid != null ? sid : ctx.channel().attr(ATTR_SESSION_ID).get());
            }
            if (msg instanceof HttpRequest || msg instanceof HttpContent) {
                String sid = ctx.channel().attr(ATTR_UPLOAD_SESSION_ID).get();
                if (sid != null) {
                    sessionToucher.accept(sid);
                }
            }
            super.channelRead(ctx, msg);
        }
    }

    synchronized void initExecutor() {
        if (bizExecutor != null && !bizExecutor.isShutdown()) {
            return;
        }
        bizPermits = new Semaphore(MAX_IN_FLIGHT_REQUESTS);
        bizExecutor = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("cwmp-biz-", 1).factory());
    }

    synchronized void shutdownExecutor() {
        if (bizExecutor != null) {
            bizExecutor.shutdownNow();
            bizExecutor = null;
        }
        bizPermits = null;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
        if (Boolean.TRUE.equals(ctx.channel().attr(ATTR_CLOSING).get())) {
            return;
        }
        String remoteAddr = remoteAddr(ctx, request);
        // 1. 单连接串行门禁最前置：TR-069 CWMP 为严格半双工，任何在飞期间的 pipelined 请求（含非 POST/认证失败）一律立即拒绝并断连，杜绝乱序回包
        if (Boolean.TRUE.equals(ctx.channel().attr(ATTR_IN_FLIGHT).get())) {
            Logs.warn(Logs.Module.CPE, "拒绝单连接并发流水线请求（CWMP 仅支持单在飞请求）", "地址", remoteAddr);
            ctx.channel().attr(ATTR_IN_FLIGHT).set(Boolean.FALSE);
            writeResponse(ctx, build(HttpResponseStatus.SERVICE_UNAVAILABLE, null, null), false);
            return;
        }
        boolean keepAlive = HttpUtil.isKeepAlive(request);
        // 2. IO 线程零阻塞快速拒绝非 POST 与未认证洪泛（绝不进业务队列，ByteBuf 立即释放）
        if (!"POST".equalsIgnoreCase(request.method().name())) {
            writeResponse(ctx, build(HttpResponseStatus.METHOD_NOT_ALLOWED, null, null), keepAlive);
            return;
        }
        if (!basicAuthOk(request, remoteAddr)) {
            writeResponse(ctx, build(HttpResponseStatus.UNAUTHORIZED, null,
                    r -> r.headers().set(HttpHeaderNames.WWW_AUTHENTICATE, "Basic realm=\"acs\"")), keepAlive);
            return;
        }

        // 3. 在 IO 线程拷贝轻字符串载荷后立即返回释放 Direct ByteBuf，避免队列积压直接内存 OOM
        Charset charset = HttpUtil.getCharset(request, StandardCharsets.UTF_8);
        String body = request.content().toString(charset);
        String uri = request.uri();
        String requestAcsUrl = resolveRequestAcsUrl(ctx, request, uri);
        String sessionId = cookieSession(request);
        if (sessionId == null) {
            sessionId = ctx.channel().attr(ATTR_SESSION_ID).get();
        }
        final String effectiveSessionId = sessionId;

        ExecutorService pool = bizExecutor;
        Semaphore permits = bizPermits;
        if (pool == null || pool.isShutdown() || permits == null) {
            writeResponse(ctx, build(HttpResponseStatus.SERVICE_UNAVAILABLE, null, null), false);
            return;
        }
        if (!permits.tryAcquire()) {
            Logs.warn(Logs.Module.CPE, "CWMP 在飞请求已达并发上限，快速拒绝并返回 503", "地址", remoteAddr,
                    "并发上限", MAX_IN_FLIGHT_REQUESTS);
            writeResponse(ctx, build(HttpResponseStatus.SERVICE_UNAVAILABLE, null, null), false);
            return;
        }

        // 4. 置在飞标记并开启 AUTO_READ 背压，防止单连接洪泛刷爆在飞限流
        ctx.channel().attr(ATTR_IN_FLIGHT).set(Boolean.TRUE);
        ctx.channel().config().setAutoRead(false);
        try {
            pool.execute(() -> {
                try {
                    processOnBizThread(ctx, body, effectiveSessionId, remoteAddr, uri, requestAcsUrl, keepAlive);
                } finally {
                    permits.release();
                }
            });
        } catch (RejectedExecutionException ree) {
            permits.release();
            ctx.channel().attr(ATTR_IN_FLIGHT).set(Boolean.FALSE);
            Logs.warn(Logs.Module.CPE, "CWMP 业务执行器拒绝任务，快速返回 503", "地址", remoteAddr);
            writeResponse(ctx, build(HttpResponseStatus.SERVICE_UNAVAILABLE, null, null), false);
        }
    }

    private void processOnBizThread(ChannelHandlerContext ctx, String body, String sessionId,
                                    String remoteAddr, String uri, String requestAcsUrl, boolean keepAlive) {
        boolean closeAfter = !keepAlive;
        try {
            if (!ctx.channel().isActive()) {
                return;
            }
            CwmpService.Reply reply;
            try {
                reply = replyProcessor.process(body, sessionId, remoteAddr, requestAcsUrl);
            } catch (Exception e) {
                Logs.error(Logs.Module.CPE, "CWMP 报文处理异常", e,
                        "地址", remoteAddr, "报文", uri);
                reply = CwmpService.Reply.empty(500);
            }
            if (reply.newSessionId() != null) {
                ctx.channel().attr(ATTR_SESSION_ID).set(reply.newSessionId());
            } else if (reply.httpStatus() == HttpResponseStatus.NO_CONTENT.code()) {
                ctx.channel().attr(ATTR_SESSION_ID).set(null);
            }
            final CwmpService.Reply settled = reply;
            byte[] payload = settled.body() == null || settled.body().isEmpty()
                    ? null : settled.body().getBytes(StandardCharsets.UTF_8);
            FullHttpResponse response = build(HttpResponseStatus.valueOf(settled.httpStatus()), payload, r -> {
                if (payload != null) {
                    r.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/xml; charset=\"utf-8\"");
                }
                if (settled.newSessionId() != null) {
                    // 仅发标准 RFC 6265/2109 会话 Cookie，不带 RFC 2965 的 Discard 属性（部分嵌入式光猫遇到 Discard 会直接丢弃 Cookie 导致掉会话）
                    r.headers().set(HttpHeaderNames.SET_COOKIE, "session=" + settled.newSessionId() + "; Path=/");
                }
            });
            // TR-069 §3.7.1.2 / A.3.2.6：204 结束 CWMP 会话（尤其是 Reboot/FactoryReset 之后）发 Connection: close 并半关闭优雅断连，
            // 先开启读取排空嵌入式光猫在 XML 尾部附带的 \r\n，防止 Windows Winsock 因接收缓冲残留未读字节发出 TCP RST 导致光猫取消重启
            closeAfter = !keepAlive || settled.httpStatus() == HttpResponseStatus.NO_CONTENT.code();
            writeResponse(ctx, response, !closeAfter);
        } finally {
            final boolean shouldClose = closeAfter;
            ctx.channel().eventLoop().execute(() -> {
                ctx.channel().attr(ATTR_IN_FLIGHT).set(Boolean.FALSE);
                if (!shouldClose && ctx.channel().isActive()) {
                    ctx.channel().config().setAutoRead(true);
                }
            });
        }
    }

    private void writeResponse(ChannelHandlerContext ctx, FullHttpResponse response, boolean keepAlive) {
        if (response.status().code() != HttpResponseStatus.NO_CONTENT.code()) {
            HttpUtil.setContentLength(response, response.content().readableBytes());
        }
        response.headers().set(HttpHeaderNames.CONNECTION,
                keepAlive ? HttpHeaderValues.KEEP_ALIVE : HttpHeaderValues.CLOSE);
        if (keepAlive) {
            ctx.writeAndFlush(response);
        } else {
            Runnable gracefulWriteAndClose = () -> {
                ctx.channel().attr(ATTR_CLOSING).set(Boolean.TRUE);
                // 移除 HTTP 解码器并挂原始字节排空器，把光猫在 XML 后附带的 \r\n 从 Windows Winsock 接收缓冲彻底读空，杜绝 closesocket 触发 TCP RST
                if (ctx.pipeline().get("aggregator") != null) {
                    ctx.pipeline().remove("aggregator");
                }
                if (ctx.pipeline().get("expectContinue") != null) {
                    ctx.pipeline().remove("expectContinue");
                }
                if (ctx.pipeline().get("codec") != null) {
                    ctx.writeAndFlush(response).addListener(future -> {
                        if (ctx.pipeline().get("codec") != null) {
                            ctx.pipeline().replace("codec", "drain", new ChannelInboundHandlerAdapter() {
                                @Override
                                public void channelRead(ChannelHandlerContext dctx, Object msg) {
                                    ReferenceCountUtil.release(msg);
                                }

                                @Override
                                public void exceptionCaught(ChannelHandlerContext dctx, Throwable cause) {
                                    // 半关闭排空期忽略对端断连异常
                                }
                            });
                        }
                        if (ctx.channel().isActive()) {
                            ctx.channel().config().setAutoRead(true);
                            ctx.channel().read();
                        }
                        if (ctx.channel() instanceof SocketChannel sc && sc.isActive()) {
                            sc.shutdownOutput();
                            ctx.executor().schedule(() -> {
                                if (sc.isActive()) {
                                    sc.close();
                                }
                            }, GRACEFUL_CLOSE_DELAY_MS, TimeUnit.MILLISECONDS);
                        } else {
                            ctx.channel().close();
                        }
                    });
                } else {
                    ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
                }
            };
            if (ctx.executor().inEventLoop()) {
                gracefulWriteAndClose.run();
            } else {
                ctx.executor().execute(gracefulWriteAndClose);
            }
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        ctx.channel().attr(ATTR_IN_FLIGHT).set(Boolean.FALSE);
        ctx.channel().attr(ATTR_CLOSING).set(Boolean.FALSE);
        ctx.channel().attr(ATTR_SESSION_ID).set(null);
        super.channelInactive(ctx);
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object evt) throws Exception {
        if (evt instanceof IdleStateEvent) {
            ctx.channel().attr(ATTR_IN_FLIGHT).set(Boolean.FALSE);
            Logs.debug(Logs.Module.CPE, "CWMP 连接空闲超时，主动关闭", "地址", remoteAddr(ctx));
            ctx.close();
            return;
        }
        super.userEventTriggered(ctx, evt);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        ctx.channel().attr(ATTR_IN_FLIGHT).set(Boolean.FALSE);
        if (Boolean.TRUE.equals(ctx.channel().attr(ATTR_CLOSING).get())) {
            return;
        }
        if (cause instanceof io.netty.handler.codec.TooLongFrameException) {
            Logs.warn(Logs.Module.CPE, "CWMP 报文超出体积上限，连接关闭", "地址", remoteAddr(ctx), "原因", cause.getMessage());
        } else {
            Logs.debug(Logs.Module.CPE, "CWMP 连接异常", "地址", remoteAddr(ctx), "原因", cause.toString());
        }
        ctx.close();
    }

    private String remoteAddr(ChannelHandlerContext ctx) {
        if (ctx.channel().remoteAddress() instanceof InetSocketAddress addr
                && addr.getAddress() != null) {
            return addr.getAddress().getHostAddress();
        }
        return "";
    }

    private static final java.util.regex.Pattern SAFE_HOST_PORT = java.util.regex.Pattern.compile(
            "^(?:[A-Za-z0-9](?:[A-Za-z0-9\\-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9\\-]{0,61}[A-Za-z0-9])?)*|\\[[0-9A-Fa-f:]+\\])(?::(\\d{1,5}))?$");
    private static final java.util.regex.Pattern SAFE_URI_PATH =
            java.util.regex.Pattern.compile("^/[A-Za-z0-9._/\\-]*$");

    private static boolean isValidHostPort(String candidate) {
        if (candidate == null || candidate.isBlank() || candidate.length() > 255) {
            return false;
        }
        java.util.regex.Matcher m = SAFE_HOST_PORT.matcher(candidate);
        if (!m.matches()) {
            return false;
        }
        String portStr = m.group(1);
        if (portStr != null) {
            try {
                int p = Integer.parseInt(portStr);
                return p >= 1 && p <= 65535;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasExplicitPort(String hostPort) {
        if (hostPort == null || hostPort.isEmpty()) {
            return false;
        }
        if (hostPort.startsWith("[")) {
            int rb = hostPort.indexOf(']');
            return rb > 0 && rb + 1 < hostPort.length() && hostPort.charAt(rb + 1) == ':';
        }
        return hostPort.indexOf(':') >= 0;
    }

    private String resolveRequestAcsUrl(ChannelHandlerContext ctx, FullHttpRequest request, String uri) {
        String host = null;
        boolean fromForwarded = false;
        String scheme = "http";
        if (request != null) {
            String peer = remoteAddr(ctx);
            if ("127.0.0.1".equals(peer) || "0:0:0:0:0:0:0:1".equals(peer) || "::1".equals(peer)) {
                String xfHost = request.headers().get("X-Forwarded-Host");
                if (xfHost != null && !xfHost.isBlank()) {
                    int comma = xfHost.indexOf(',');
                    String cand = (comma > 0 ? xfHost.substring(0, comma) : xfHost).trim();
                    if (isValidHostPort(cand)) {
                        host = cand;
                        fromForwarded = true;
                    }
                }
                String xfProto = request.headers().get("X-Forwarded-Proto");
                if ("https".equalsIgnoreCase(xfProto)) {
                    scheme = "https";
                }
            }
            if (host == null) {
                String hdr = request.headers().get(HttpHeaderNames.HOST);
                if (hdr != null && isValidHostPort(hdr.trim())) {
                    host = hdr.trim();
                }
            }
        }
        int localPort = -1;
        String localIp = null;
        if (ctx.channel().localAddress() instanceof InetSocketAddress local && local.getAddress() != null) {
            localIp = local.getAddress().getHostAddress();
            localPort = local.getPort();
        }
        if (host == null) {
            if (localIp != null && localPort > 0) {
                host = (localIp.contains(":") ? "[" + localIp + "]" : localIp) + ":" + localPort;
            } else {
                return null;
            }
        } else if (!fromForwarded && !hasExplicitPort(host) && localPort > 0) {
            // 部分嵌入式光猫连非 80 端口（如 9090）时 HTTP Host 头会省掉 :port，补上实际监听端口防止把 80 端口写进 ManagementServer.URL 导致掉线
            int defaultPort = "https".equalsIgnoreCase(scheme) ? 443 : 80;
            if (localPort != defaultPort) {
                host = host + ":" + localPort;
            }
        }
        String rawPath = (uri == null || uri.isBlank()) ? "/" : uri.trim();
        // 对 absolute-form 请求目标仅提取 path，绝不信任客户端 URI 中自带的外部 authority，防 URL 劫持
        if (rawPath.regionMatches(true, 0, "http://", 0, 7)
                || rawPath.regionMatches(true, 0, "https://", 0, 8)) {
            try {
                String extracted = java.net.URI.create(rawPath).getRawPath();
                rawPath = (extracted == null || extracted.isBlank()) ? "/" : extracted;
            } catch (Exception e) {
                rawPath = "/";
            }
        }
        int cut = rawPath.indexOf('?');
        if (cut >= 0) {
            rawPath = rawPath.substring(0, cut);
        }
        cut = rawPath.indexOf('#');
        if (cut >= 0) {
            rawPath = rawPath.substring(0, cut);
        }
        if (!rawPath.startsWith("/")) {
            rawPath = "/" + rawPath;
        }
        if (!SAFE_URI_PATH.matcher(rawPath).matches() || rawPath.contains("..")) {
            rawPath = "/";
        }
        return scheme + "://" + host + rawPath;
    }

    private String remoteAddr(ChannelHandlerContext ctx, FullHttpRequest request) {
        String peer = remoteAddr(ctx);
        if (("127.0.0.1".equals(peer) || "0:0:0:0:0:0:0:1".equals(peer) || "::1".equals(peer))
                && request != null) {
            String xff = request.headers().get("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                int comma = xff.indexOf(',');
                return (comma > 0 ? xff.substring(0, comma) : xff).trim();
            }
            String realIp = request.headers().get("X-Real-IP");
            if (realIp != null && !realIp.isBlank()) {
                return realIp.trim();
            }
        }
        return peer;
    }

    private FullHttpResponse build(HttpResponseStatus status, byte[] payload,
                                   java.util.function.Consumer<FullHttpResponse> extra) {
        FullHttpResponse r = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status,
                payload == null ? Unpooled.EMPTY_BUFFER : Unpooled.wrappedBuffer(payload));
        if (extra != null) {
            extra.accept(r);
        }
        return r;
    }

    private boolean basicAuthOk(FullHttpRequest request, String remoteAddr) {
        if (props.getAuthUsername() == null || props.getAuthUsername().isBlank()) {
            return true;
        }
        String auth = request.headers().get(HttpHeaderNames.AUTHORIZATION);
        if (auth == null || !auth.startsWith("Basic ")) {
            return false;
        }
        String expected = Base64.getEncoder().encodeToString(
                (props.getAuthUsername() + ":" + props.getAuthPassword()).getBytes(StandardCharsets.UTF_8));
        boolean ok = MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                auth.substring(6).trim().getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            Logs.warn(Logs.Module.CPE, "CPE Basic 认证失败", "地址", remoteAddr);
        }
        return ok;
    }

    private String cookieSession(HttpRequest request) {
        java.util.List<String> cookies = request.headers().getAll(HttpHeaderNames.COOKIE);
        if (cookies == null || cookies.isEmpty()) {
            return null;
        }
        for (String cookie : cookies) {
            if (cookie == null) {
                continue;
            }
            for (String part : cookie.split("[;,]")) {
                String p = part.trim();
                if (p.startsWith("session=")) {
                    String v = p.substring(8).trim();
                    if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                        v = v.substring(1, v.length() - 1);
                    }
                    if (!v.isEmpty()) {
                        return v;
                    }
                }
            }
        }
        return null;
    }
}
