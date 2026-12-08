package com.PilotACS.cpe.server.netty;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.server.CwmpService;
import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 慢链路上设备分段上传大回包：每到一段都要刷新所属会话，聚合后的完整请求仍原样交给业务。 */
class CwmpNettyBodyProgressTest {

    @Test
    void touchesSessionForEveryChunkBeforeAggregation() {
        List<String> touched = new CopyOnWriteArrayList<>();
        CwmpNettyHandler handler = new CwmpNettyHandler(new CpeProperties(),
                (body, sid, addr, url) -> CwmpService.Reply.empty(204), touched::add);
        EmbeddedChannel ch = new EmbeddedChannel(new HttpServerCodec(), handler.bodyProgress(),
                new HttpObjectAggregator(1024 * 1024));

        String body = "x".repeat(3000);
        String head = "POST / HTTP/1.1\r\nHost: acs\r\nCookie: session=sid-9\r\n"
                + "Content-Length: " + body.length() + "\r\n\r\n";
        ch.writeInbound(Unpooled.copiedBuffer(head + body.substring(0, 1000), StandardCharsets.US_ASCII));
        int afterFirst = touched.size();
        ch.writeInbound(Unpooled.copiedBuffer(body.substring(1000, 2000), StandardCharsets.US_ASCII));
        ch.writeInbound(Unpooled.copiedBuffer(body.substring(2000), StandardCharsets.US_ASCII));

        assertTrue(afterFirst >= 1, "收到请求头和首段时就应刷新会话");
        assertTrue(touched.size() > afterFirst, "后续分段到达仍要继续刷新");
        assertTrue(touched.stream().allMatch("sid-9"::equals), touched.toString());
        FullHttpRequest full = ch.readInbound();
        try {
            assertEquals(body, full.content().toString(StandardCharsets.US_ASCII));
        } finally {
            ReferenceCountUtil.release(full);
            ch.finishAndReleaseAll();
        }
    }

    @Test
    void requestWithoutSessionTouchesNothing() {
        List<String> touched = new CopyOnWriteArrayList<>();
        CwmpNettyHandler handler = new CwmpNettyHandler(new CpeProperties(),
                (body, sid, addr, url) -> CwmpService.Reply.empty(204), touched::add);
        EmbeddedChannel ch = new EmbeddedChannel(new HttpServerCodec(), handler.bodyProgress(),
                new HttpObjectAggregator(1024 * 1024));

        ch.writeInbound(Unpooled.copiedBuffer("POST / HTTP/1.1\r\nHost: acs\r\nContent-Length: 4\r\n\r\nabcd",
                StandardCharsets.US_ASCII));

        assertTrue(touched.isEmpty(), touched.toString());
        ch.finishAndReleaseAll();
    }
}
