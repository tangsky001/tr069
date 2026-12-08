/**
 * @author: tangsky001
 * @date:   2026年11月19日
 *
 */

package com.PilotACS.cpe.server.netty;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.common.log.Logs;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpServerExpectContinueHandler;
import io.netty.handler.timeout.IdleStateHandler;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** CPE 上报接入层（Netty：IO 线程做零阻塞鉴权/背压与有界业务池投递，杜绝无界 ByteBuf 积压 OOM） */
@Component
public class CwmpNettyServer implements SmartLifecycle {

    private final CpeProperties props;
    private final CwmpNettyHandler handler;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private final List<Channel> servers = new ArrayList<>();
    private volatile boolean running;

    public CwmpNettyServer(CpeProperties props, CwmpNettyHandler handler) {
        this.props = props;
        this.handler = handler;
    }

    @Override
    public void start() {
        bossGroup = new NioEventLoopGroup(1, r -> {
            Thread t = new Thread(r, "cwmp-netty-boss");
            t.setDaemon(true);
            return t;
        });
        workerGroup = new NioEventLoopGroup(0, r -> {
            Thread t = new Thread(r, "cwmp-netty-worker");
            t.setDaemon(true);
            return t;
        });
        handler.initExecutor();
        int safeMaxBody = Math.min(Math.max(props.getMaxBodyBytes(), 4 * 1024 * 1024), 16 * 1024 * 1024);
        int idleSeconds = Math.max(30, props.getSessionTimeoutSeconds());
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channel(NioServerSocketChannel.class)
                .option(ChannelOption.SO_BACKLOG, 1024)
                .childOption(ChannelOption.TCP_NODELAY, true)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override
                    protected void initChannel(SocketChannel ch) {
                        ch.pipeline()
                                .addLast("idle", new IdleStateHandler(0, 0, idleSeconds))
                                .addLast("codec", new HttpServerCodec())
                                .addLast("expectContinue", new HttpServerExpectContinueHandler())
                                .addLast("progress", handler.bodyProgress())
                                .addLast("aggregator", new HttpObjectAggregator(safeMaxBody))
                                .addLast("cwmp", handler);
                    }
                });
        try {
            for (int port : props.getPorts()) {
                servers.add(bootstrap.bind(port).sync().channel());
            }
            running = true;
            Logs.info(Logs.Module.CPE, "Netty CWMP 接入层就绪", "端口", props.getPorts(),
                    "报文上限(字节)", safeMaxBody, "空闲超时(秒)", idleSeconds);
        } catch (InterruptedException e) {
            stop();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Netty CWMP 端口绑定被中断", e);
        } catch (Exception e) {
            stop();
            throw new IllegalStateException("Netty CWMP 端口绑定失败 " + props.getPorts(), e);
        }
    }

    @Override
    public void stop() {
        running = false;
        for (Channel c : servers) {
            try {
                c.close().awaitUninterruptibly(2000);
            } catch (Exception ignore) {
            }
        }
        servers.clear();
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(0, 3, TimeUnit.SECONDS).awaitUninterruptibly(3000);
            bossGroup = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(0, 3, TimeUnit.SECONDS).awaitUninterruptibly(3000);
            workerGroup = null;
        }
        handler.shutdownExecutor();
        Logs.info(Logs.Module.CPE, "Netty CWMP 接入层已停止");
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
