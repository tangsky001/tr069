package com.PilotACS.cpe.service;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCountUtil;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.util.List;

/** 固定已验证的目的地址，HTTP/Host 与 TLS 身份仍使用原始主机名。 */
final class PinnedCrTransport {
    record Target(URI uri, String host, int port, InetAddress address, boolean privateLan, boolean literal) { }
    record Response(int status, List<String> challenges) { }

    static Response get(Target target, int timeoutMs, String authorization) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(target.address(), target.port()), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            if ("https".equalsIgnoreCase(target.uri().getScheme())) {
                try (SSLSocket tls = (SSLSocket) SSLContext.getDefault().getSocketFactory()
                        .createSocket(socket, target.host(), target.port(), true)) {
                    SSLParameters parameters = tls.getSSLParameters();
                    parameters.setEndpointIdentificationAlgorithm("HTTPS");
                    if (!target.literal()) {
                        parameters.setServerNames(List.of(new SNIHostName(target.host())));
                    }
                    tls.setSSLParameters(parameters);
                    tls.startHandshake();
                    return exchange(tls, target, authorization);
                }
            }
            return exchange(socket, target, authorization);
        }
    }

    private static Response exchange(Socket socket, Target target, String authorization) throws IOException {
        EmbeddedChannel channel = new EmbeddedChannel(new HttpClientCodec(4096, 16384, 8192));
        try {
            URI ascii = URI.create(target.uri().toASCIIString());
            String path = ascii.getRawPath();
            if (path == null || path.isEmpty()) {
                path = "/";
            }
            if (ascii.getRawQuery() != null) {
                path += "?" + ascii.getRawQuery();
            }
            DefaultFullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, path);
            String host = target.host().contains(":") ? "[" + target.host() + "]" : target.host();
            request.headers().set(HttpHeaderNames.HOST,
                    host + (target.uri().getPort() > 0 ? ":" + target.port() : ""));
            request.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
            if (authorization != null) {
                request.headers().set(HttpHeaderNames.AUTHORIZATION, authorization);
            }
            channel.writeOutbound(request);
            ByteBuf outbound;
            while ((outbound = channel.readOutbound()) != null) {
                try {
                    outbound.readBytes(socket.getOutputStream(), outbound.readableBytes());
                } finally {
                    outbound.release();
                }
            }
            socket.getOutputStream().flush();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = socket.getInputStream().read(buffer)) != -1) {
                channel.writeInbound(Unpooled.copiedBuffer(buffer, 0, count));
                Object inbound;
                while ((inbound = channel.readInbound()) != null) {
                    try {
                        if (inbound instanceof HttpResponse response) {
                            if (!response.decoderResult().isSuccess()) {
                                throw new IOException("反向连接 HTTP 响应格式错误", response.decoderResult().cause());
                            }
                            if (response.status().code() >= 200) {
                                return new Response(response.status().code(),
                                        List.copyOf(response.headers().getAll(HttpHeaderNames.WWW_AUTHENTICATE)));
                            }
                        }
                    } finally {
                        ReferenceCountUtil.release(inbound);
                    }
                }
            }
            throw new IOException("反向连接未返回 HTTP 响应");
        } finally {
            channel.finishAndReleaseAll();
        }
    }
}
