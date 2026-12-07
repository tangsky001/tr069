package com.PilotACS.cpe.server.netty;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.server.CwmpService;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerExpectContinueHandler;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CwmpNettyHandlerCloseTest {

    @Test
    void reboot204WithTrailingCrlfClosesCleanlyWithoutTcpRst() throws Exception {
        AtomicInteger step = new AtomicInteger(0);
        CwmpNettyHandler handler = new CwmpNettyHandler(new CpeProperties(), (body, sid, addr, url) -> {
            int cur = step.incrementAndGet();
            if (cur == 1) {
                return new CwmpService.Reply(200, "<InformResponse/>", "sid-1");
            }
            if (cur == 2) {
                return new CwmpService.Reply(200, "<Reboot/>", null);
            }
            return CwmpService.Reply.empty(204);
        });

        EventLoopGroup boss = new NioEventLoopGroup(1);
        EventLoopGroup worker = new NioEventLoopGroup(2);
        Channel serverChannel = null;
        try {
            serverChannel = new ServerBootstrap()
                    .group(boss, worker)
                    .channel(NioServerSocketChannel.class)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast("codec", new HttpServerCodec())
                                    .addLast("expectContinue", new HttpServerExpectContinueHandler())
                                    .addLast("aggregator", new HttpObjectAggregator(1024 * 1024))
                                    .addLast("cwmp", handler);
                        }
                    })
                    .bind("127.0.0.1", 0)
                    .sync()
                    .channel();

            int port = ((InetSocketAddress) serverChannel.localAddress()).getPort();

            try (Socket sock = new Socket("127.0.0.1", port)) {
                sock.setSoTimeout(5000);
                sock.setTcpNoDelay(true);
                OutputStream out = sock.getOutputStream();
                InputStream in = sock.getInputStream();

                // 1. Inform
                String b1 = "<soap-env:Envelope><soap-env:Body><cwmp:Inform/></soap-env:Body></soap-env:Envelope>";
                out.write(("POST /acs HTTP/1.1\r\nHost: 127.0.0.1:" + port
                        + "\r\nConnection: keep-alive\r\nContent-Length: " + b1.length() + "\r\n\r\n" + b1)
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
                String r1 = readOneHttpResponse(in);
                assertTrue(r1.startsWith("HTTP/1.1 200 OK"), r1);

                // 2. Empty POST -> receives Reboot RPC
                out.write(("POST /acs HTTP/1.1\r\nHost: 127.0.0.1:" + port
                        + "\r\nCookie: session=sid-1\r\nConnection: keep-alive\r\nContent-Length: 0\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                out.flush();
                String r2 = readOneHttpResponse(in);
                assertTrue(r2.contains("<Reboot/>"), r2);

                // 3. RebootResponse WITH trailing \r\n beyond Content-Length (embedded gSOAP / SK-D849N quirk)
                String b3 = "<soap-env:Envelope><soap-env:Body><cwmp:RebootResponse/></soap-env:Body></soap-env:Envelope>";
                byte[] pkt3 = ("POST /acs HTTP/1.1\r\nHost: 127.0.0.1:" + port
                        + "\r\nCookie: session=sid-1\r\nConnection: keep-alive\r\nContent-Length: "
                        + b3.length() + "\r\n\r\n" + b3 + "\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8);
                out.write(pkt3);
                out.flush();

                // Must receive full 204 response AND clean TCP FIN EOF (-1), never SocketException: Connection reset!
                ByteArrayOutputStream rest = new ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    rest.write(buf, 0, n);
                }
                String r3 = rest.toString(StandardCharsets.UTF_8);
                assertTrue(r3.startsWith("HTTP/1.1 204 No Content\r\n"), r3);
                assertTrue(r3.toLowerCase().contains("connection: close\r\n"), r3);
                assertEquals(-1, in.read());
            }
        } finally {
            if (serverChannel != null) {
                serverChannel.close().syncUninterruptibly();
            }
            handler.shutdownExecutor();
            boss.shutdownGracefully().syncUninterruptibly();
            worker.shutdownGracefully().syncUninterruptibly();
        }
    }

    private static String readOneHttpResponse(InputStream in) throws Exception {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int state = 0;
        while (state < 4) {
            int b = in.read();
            if (b < 0) {
                throw new IllegalStateException("Unexpected EOF reading headers");
            }
            head.write(b);
            if ((state == 0 || state == 2) && b == '\r') state++;
            else if ((state == 1 || state == 3) && b == '\n') state++;
            else state = (b == '\r') ? 1 : 0;
        }
        String hdr = head.toString(StandardCharsets.UTF_8);
        int cl = 0;
        for (String line : hdr.split("\r\n")) {
            if (line.toLowerCase().startsWith("content-length:")) {
                cl = Integer.parseInt(line.substring(15).trim());
            }
        }
        byte[] body = in.readNBytes(cl);
        return hdr + new String(body, StandardCharsets.UTF_8);
    }
}
