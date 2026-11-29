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
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.util.AttributeKey;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/** CWMP 报文处理器 */
@Component
@ChannelHandler.Sharable
public class CwmpNettyHandler extends SimpleChannelInboundHandler<FullHttpRequest> {

    /** 该连接当前绑定的会话 id（设备不带 Cookie 时兜底，收尾时清除） */
    private static final AttributeKey<String> ATTR_SESSION_ID = AttributeKey.valueOf("cwmp.sessionId");
    /** 单连接在飞标记：CWMP 只允许同一连接串行处理一个请求 */
    private static final AttributeKey<Boolean> ATTR_IN_FLIGHT = AttributeKey.valueOf("cwmp.inFlight");

    private final CwmpService cwmpService;
    private final CpeProperties props;

    /**
     * 业务线程池：会话处理含 SOAP 解析/DB 读写/per-SN 锁等待，
     * 必须移出 Netty event loop，否则一台慢设备会卡住同 event loop 上所有设备的响应，
     * 导致设备超时重发 Inform → 会话被顶替重建。
     */
    private final ExecutorService businessPool = Executors.newVirtualThreadPerTaskExecutor();

    public CwmpNettyHandler(CwmpService cwmpService, CpeProperties props) {
        this.cwmpService = cwmpService;
        this.props = props;
    }

    @PreDestroy
    public void shutdown() {
        businessPool.shutdown();
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
        String remoteAddr = remoteAddr(ctx, request);
        // 同一连接并发流水线请求直接拒绝（设备重传旧请求时常见），防止两跳交错破坏会话状态机
        if (Boolean.TRUE.equals(ctx.channel().attr(ATTR_IN_FLIGHT).get())) {
            Logs.warn(Logs.Module.CPE, "拒绝单连接并发流水线请求（CWMP 仅支持单在飞请求）", "地址", remoteAddr);
            ctx.channel().attr(ATTR_IN_FLIGHT).set(Boolean.FALSE);
            respond(ctx, false, build(HttpResponseStatus.SERVICE_UNAVAILABLE, null, null));
            return;
        }
        boolean keepAlive = HttpUtil.isKeepAlive(request);
        if (!"POST".equalsIgnoreCase(request.method().name())) {
            respond(ctx, keepAlive, build(HttpResponseStatus.METHOD_NOT_ALLOWED, null, null));
            return;
        }
        if (!basicAuthOk(request, remoteAddr)) {
            respond(ctx, keepAlive, build(HttpResponseStatus.UNAUTHORIZED, null,
                    r -> r.headers().set(HttpHeaderNames.WWW_AUTHENTICATE, "Basic realm=\"acs\"")));
            return;
        }
        // 先在 event loop 上把报文取出（channelRead0 返回后 FullHttpRequest 会被释放）；
        // 字符集按请求头声明解析，缺省 UTF-8（个别设备带 charset=gb2312 之类的 Content-Type）
        Charset charset = HttpUtil.getCharset(request, StandardCharsets.UTF_8);
        String body = request.content().toString(charset);
        String cookieSid = cookieSession(request);
        if (cookieSid == null) {
            cookieSid = ctx.channel().attr(ATTR_SESSION_ID).get();
        }
        String sessionId = cookieSid;
        ctx.channel().attr(ATTR_IN_FLIGHT).set(Boolean.TRUE);
        // 处理期间停读：不让同一连接的下一个请求挤进来
        ctx.channel().config().setAutoRead(false);
        try {
            businessPool.execute(() -> processOnBizThread(ctx, body, sessionId, remoteAddr, keepAlive));
        } catch (RejectedExecutionException e) {
            ctx.channel().attr(ATTR_IN_FLIGHT).set(Boolean.FALSE);
            ctx.channel().config().setAutoRead(true);
            Logs.warn(Logs.Module.CPE, "业务线程池已满，回 503 让设备重试", "地址", remoteAddr);
            respond(ctx, false, build(HttpResponseStatus.SERVICE_UNAVAILABLE, null, null));
        }
    }

    private void processOnBizThread(ChannelHandlerContext ctx, String body, String sessionId,
                                    String remoteAddr, boolean keepAlive) {
        boolean closeAfter = !keepAlive;
        try {
            CwmpService.Reply settled;
            if (!ctx.channel().isActive()) {
                return;
            }
            try {
                settled = cwmpService.processRequest(body, sessionId, remoteAddr);
            } catch (Exception e) {
                Logs.error(Logs.Module.CPE, "CWMP 报文处理异常", e,
                        "地址", remoteAddr);
                settled = CwmpService.Reply.empty(500);
            }
            if (settled.newSessionId() != null) {
                ctx.channel().attr(ATTR_SESSION_ID).set(settled.newSessionId());
            } else if (settled.httpStatus() == HttpResponseStatus.NO_CONTENT.code()) {
                // 204 = 会话收尾，连接上挂的会话 id 一并清掉
                ctx.channel().attr(ATTR_SESSION_ID).set(null);
            }
            closeAfter = !keepAlive || settled.httpStatus() == HttpResponseStatus.NO_CONTENT.code();
            respond(ctx, !closeAfter, toResponse(settled));
        } finally {
            boolean shouldClose = closeAfter;
            ctx.channel().eventLoop().execute(() -> {
                ctx.channel().attr(ATTR_IN_FLIGHT).set(Boolean.FALSE);
                if (!shouldClose && ctx.channel().isActive()) {
                    ctx.channel().config().setAutoRead(true);
                }
            });
        }
    }

    private FullHttpResponse toResponse(CwmpService.Reply settled) {
        byte[] payload = settled.body() == null || settled.body().isEmpty()
                ? null : settled.body().getBytes(StandardCharsets.UTF_8);
        return build(HttpResponseStatus.valueOf(settled.httpStatus()), payload, r -> {
            if (payload != null) {
                r.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/xml; charset=\"utf-8\"");
            }
            if (settled.newSessionId() != null) {
                // Cookie Max-Age 跟随会话实际空闲超时（设备声明优先），而非固定 60s，
                // 避免长会话中途 Cookie 失效导致会话绑定断裂
                int maxAge = settled.cookieMaxAgeSeconds() > 0
                        ? settled.cookieMaxAgeSeconds()
                        : props.getSessionTimeoutSeconds();
                r.headers().set(HttpHeaderNames.SET_COOKIE, "session=" + settled.newSessionId()
                        + "; Path=/; HttpOnly; Max-Age=" + maxAge + "; Discard");
            }
        });
    }

    private void respond(ChannelHandlerContext ctx, boolean keepAlive, FullHttpResponse response) {
        // 204 无 body，不带 Content-Length（个别设备对带长度头的 204 解析异常）
        if (response.status().code() != HttpResponseStatus.NO_CONTENT.code()) {
            HttpUtil.setContentLength(response, response.content().readableBytes());
        }
        response.headers().set(HttpHeaderNames.CONNECTION,
                keepAlive ? HttpHeaderValues.KEEP_ALIVE : HttpHeaderValues.CLOSE);
        if (keepAlive) {
            ctx.writeAndFlush(response);
        } else {
            ctx.writeAndFlush(response).addListener(ChannelFutureListener.CLOSE);
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        ctx.channel().attr(ATTR_IN_FLIGHT).set(Boolean.FALSE);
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
        Logs.debug(Logs.Module.CPE, "CWMP 连接异常", "地址", remoteAddr(ctx), "原因", cause.toString());
        ctx.close();
    }

    private String remoteAddr(ChannelHandlerContext ctx) {
        if (ctx.channel().remoteAddress() instanceof InetSocketAddress addr
                && addr.getAddress() != null) {
            return addr.getAddress().getHostAddress();
        }
        return "";
    }

    /**
     * 经反代（nginx 等）接入时，来源是 127.0.0.1：按来源地址找回会话会全部串台，
     * 优先取 X-Forwarded-For/X-Real-IP 还原真实设备地址。
     */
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
        // 常数时间比较，避免逐字节短路泄露比对进度
        boolean ok = MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                auth.substring(6).trim().getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            Logs.warn(Logs.Module.CPE, "CPE Basic 认证失败", "地址", remoteAddr);
        }
        return ok;
    }

    private String cookieSession(FullHttpRequest request) {
        // 多个 Cookie header 都要看（get 只取第一个）；分隔符兼容逗号；值带引号时剥掉
        List<String> cookies = request.headers().getAll(HttpHeaderNames.COOKIE);
        if (cookies == null || cookies.isEmpty()) {
            return null;
        }
        for (String cookie : cookies) {
            if (cookie == null) {
                continue;
            }
            for (String part : cookie.split("[;,]")) {
                String p = part.trim();
                if (!p.startsWith("session=")) {
                    continue;
                }
                String v = p.substring(8).trim();
                if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
                    v = v.substring(1, v.length() - 1);
                }
                if (!v.isEmpty()) {
                    return v;
                }
            }
        }
        return null;
    }
}
