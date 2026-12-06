/**
 * @author: tangsky001
 * @date:   2026年11月19日
 *
 */

package com.PilotACS.cpe.redis;

import com.PilotACS.common.log.Logs;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisPassword;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Redis 双库连接配置 */
@Configuration
@EnableConfigurationProperties(RedisProperties.class)
public class CpeRedisConfig {

    private final RedisProperties props;

    public CpeRedisConfig(RedisProperties props) {
        this.props = props;
    }

    private RedisStandaloneConfiguration standalone(int database) {
        RedisStandaloneConfiguration conf =
                new RedisStandaloneConfiguration(props.getHost(), props.getPort());
        conf.setDatabase(database);
        if (props.getPassword() != null && !props.getPassword().isEmpty()) {
            conf.setPassword(RedisPassword.of(props.getPassword()));
        }
        return conf;
    }

    private LettuceClientConfiguration clientConfig(Duration maxTimeout) {
        Duration configured = props.getTimeout() != null ? props.getTimeout() : Duration.ofSeconds(5);
        Duration timeout = configured.compareTo(maxTimeout) > 0 ? maxTimeout : configured;
        SocketOptions socketOptions = SocketOptions.builder()
                .connectTimeout(Duration.ofSeconds(3))
                .keepAlive(true)
                .tcpNoDelay(true)
                .build();
        ClientOptions options = ClientOptions.builder()
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .autoReconnect(true)
                .pingBeforeActivateConnection(true)
                .socketOptions(socketOptions)
                .timeoutOptions(TimeoutOptions.enabled())
                .build();
        return LettuceClientConfiguration.builder()
                .commandTimeout(timeout)
                .clientOptions(options)
                .build();
    }

    /** 多线程定时任务调度器（防止 OLT 扫描 / 工单扫描阻塞 RedisTaskQueue.drain 与 CwmpService.sweep） */
    @Bean
    public TaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(8);
        scheduler.setThreadNamePrefix("pilotacs-sched-");
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    /** DB0 主连接工厂 */
    @Bean
    @Primary
    public RedisConnectionFactory redisConnectionFactory() {
        return new LettuceConnectionFactory(standalone(0), clientConfig(Duration.ofSeconds(5)));
    }

    /** DB1 会话域连接工厂（快速失败降级，防止断连阻塞 CWMP 业务线程） */
    @Bean
    public RedisConnectionFactory sessionRedisConnectionFactory() {
        return new LettuceConnectionFactory(standalone(1), clientConfig(Duration.ofSeconds(3)));
    }

    /** DB0 StringRedisTemplate */
    @Bean
    @Primary
    public StringRedisTemplate stringRedisTemplate(
            @Qualifier("redisConnectionFactory") RedisConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }

    /** DB1 会话域 StringRedisTemplate */
    @Bean
    public StringRedisTemplate sessionStringRedisTemplate(
            @Qualifier("sessionRedisConnectionFactory") RedisConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }

    /** 会话过期事件监听容器 */
    @Bean
    public RedisMessageListenerContainer sessionExpiryListenerContainer(
            @Qualifier("sessionRedisConnectionFactory") RedisConnectionFactory factory,
            SessionExpiryListener listener) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        container.addMessageListener(listener, new ChannelTopic("__keyevent@1__:expired"));
        return container;
    }

    /** 启动时开启 keyspace 过期事件通知 */
    @Bean(initMethod = "ensureKeyspaceEvents")
    public KeyspaceEventsEnsurer keyspaceEventsEnsurer(
            @Qualifier("sessionStringRedisTemplate") StringRedisTemplate sessionTemplate) {
        return new KeyspaceEventsEnsurer(sessionTemplate);
    }

    /** 定期保活与半开连接自愈：避免系统休眠、控制台暂停或空闲断连后 Lettuce 长期卡死在旧连接上 */
    @Bean
    public RedisConnectionKeepAlive redisConnectionKeepAlive(
            @Qualifier("stringRedisTemplate") StringRedisTemplate db0Template,
            @Qualifier("sessionStringRedisTemplate") StringRedisTemplate db1Template) {
        return new RedisConnectionKeepAlive(db0Template, db1Template);
    }

    public static class RedisConnectionKeepAlive {

        private final StringRedisTemplate db0Template;
        private final StringRedisTemplate db1Template;

        RedisConnectionKeepAlive(StringRedisTemplate db0Template, StringRedisTemplate db1Template) {
            this.db0Template = db0Template;
            this.db1Template = db1Template;
        }

        @Scheduled(fixedDelay = 30_000, initialDelay = 30_000)
        public void keepAlive() {
            probeOrReset("DB0", db0Template);
            probeOrReset("DB1", db1Template);
        }

        private void probeOrReset(String label, StringRedisTemplate template) {
            try {
                template.execute((RedisCallback<String>) conn -> conn.ping());
            } catch (Exception e) {
                if (template.getConnectionFactory() instanceof LettuceConnectionFactory lcf) {
                    try {
                        lcf.resetConnection();
                        Logs.warn(Logs.Module.CPE, "Redis 保活探测失败，已重置共享连接触发重连",
                                "库", label, "原因", e.getMessage());
                    } catch (Exception resetEx) {
                        Logs.warn(Logs.Module.CPE, "Redis 重置共享连接失败",
                                "库", label, "原因", resetEx.getMessage());
                    }
                }
            }
        }
    }

    public static class KeyspaceEventsEnsurer {

        private final StringRedisTemplate template;

        KeyspaceEventsEnsurer(StringRedisTemplate template) {
            this.template = template;
        }

        public void ensureKeyspaceEvents() {
            try {
                java.util.Properties cfg = template.execute((RedisCallback<java.util.Properties>) conn ->
                        conn.serverCommands().getConfig("notify-keyspace-events"));
                String cur = cfg == null ? null : cfg.getProperty("notify-keyspace-events");
                Set<String> flags = new LinkedHashSet<>();
                if (cur != null && !cur.isBlank()) {
                    for (char c : cur.toCharArray()) {
                        flags.add(String.valueOf(c));
                    }
                }
                flags.add("E");
                flags.add("x");
                String merged = String.join("", flags);
                if (!merged.equals(cur)) {
                    template.execute((RedisCallback<Void>) conn -> {
                        conn.serverCommands().setConfig("notify-keyspace-events", merged);
                        return null;
                    });
                    Logs.info(Logs.Module.CPE, "Redis 过期事件已开启", "notify-keyspace-events", merged);
                }
            } catch (Exception e) {
                Logs.warn(Logs.Module.CPE, "开启 Redis 过期事件失败（会话到期收尾退化为 sweep 兜底）",
                        "原因", e.getMessage());
            }
        }
    }
}
