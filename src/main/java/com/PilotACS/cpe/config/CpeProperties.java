/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.config;

import com.PilotACS.common.log.Logs;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.List;

/** CPE（光猫）CWMP 接入配置，对应 application.yml 的 acs.cpe 段 */
@Data
@Component
@ConfigurationProperties(prefix = "acs.cpe")
public class CpeProperties {

    /** 设备直连 ACS 路径列表 */
    private List<String> paths = List.of("/acs");

    /** 设备直连监听端口列表 */
    private List<Integer> ports = List.of(9090, 8080, 8012, 6060, 5481, 9092, 6890, 9095, 7013);

    private String authUsername = "";
    private String authPassword = "";

    /** 会话空闲超时（秒） */
    private int sessionTimeoutSeconds = 60;

    /** 空队列捎带等待（毫秒） */
    private int piggybackWaitMs = 1500;

    public static final int DEFAULT_DELIVERY_THREADS = 128;
    public static final int DEFAULT_CR_THREADS = 128;
    public static final int MIN_CONCURRENCY = 1;
    public static final int MAX_DELIVERY_CONCURRENCY = 512;
    public static final int MAX_WAKE_CONCURRENCY = 512;

    /** 解析下发并发数：默认 128，允许按主机承受能力下调至 1 或上调至 512，越界时告警并按边界生效 */
    public static int resolveDeliveryConcurrency(CpeProperties props, String component) {
        int configured = props == null ? DEFAULT_DELIVERY_THREADS : props.getDeliveryThreads();
        return clampConcurrency(configured, MIN_CONCURRENCY, MAX_DELIVERY_CONCURRENCY,
                "acs.cpe.delivery-threads", component);
    }

    /** 解析反向唤醒并发数：默认 128，允许按主机承受能力下调至 1 或上调至 512，越界时告警并按边界生效 */
    public static int resolveCrConcurrency(CpeProperties props, String component) {
        int configured = props == null ? DEFAULT_CR_THREADS : props.getCrThreads();
        return clampConcurrency(configured, MIN_CONCURRENCY, MAX_WAKE_CONCURRENCY,
                "acs.cpe.cr-threads", component);
    }

    private static int clampConcurrency(int configured, int min, int max, String key, String component) {
        int effective = Math.min(max, Math.max(min, configured));
        if (configured != effective) {
            Logs.warn(Logs.Module.CPE, "并发配置越界，已按边界生效",
                    "配置项", key, "模块", component,
                    "配置值", configured, "生效值", effective,
                    "允许范围", min + "~" + max);
        }
        return effective;
    }

    /** 最大并发下发台数（业务模板/工单共用） */
    private int deliveryThreads = DEFAULT_DELIVERY_THREADS;

    /** 反向连接（CR）唤醒最大并发数 */
    private int crThreads = DEFAULT_CR_THREADS;

    /** 单会话最大 RPC 往返数 */
    private int maxRpcCount = 255;

    private int gpvBatchSize = 32;

    /** SPV 后是否回读校验 */
    private boolean spvReadback = true;

    /** 参数树 SQLite 库文件路径 */
    private String sqlitePath = "data/template.pack";

    /** template.pack 定时备份的 cron（默认每天 03:30），备份到库文件同目录下的 backup/ */
    private String backupCron = "0 30 3 * * *";

    /** template.pack 备份保留天数，超期自动删除；0 表示不删除 */
    private int backupRetainDays = 14;

    /** 启动时自动补建台账/任务表 */
    private boolean autoCreateTable = true;

    /** 反向连接账密 */
    private String crUsername = "itsm";
    private String crPassword = "itsm";

    /** 首次上报强制下发给设备的 ACS URL（留空则自动使用光猫本次上报请求的 http://<Host><URI>） */
    private String acsUrl = "";

    private int crTimeoutMs = 3000;

    /** 首次下发周期 Inform 间隔（秒） */
    private int initPeriodicInformSeconds = 300;

    /** 采集任务等待设备回参秒数 */
    private int collectTimeoutSeconds = 120;

    /** Redis 会话 TTL（秒） */
    private int sessionTtlSeconds = 180;

    /** CWMP 报文体积上限（字节） */
    private int maxBodyBytes = 1024 * 1024;

    /** SN 粒度令牌桶限流开关（与 application.yml 默认值对齐） */
    private boolean rateLimitEnabled = true;
    private int rateLimitCapacity = 20;
    private int rateLimitRefillPerMinute = 30;

    /** 设备档案缓存 TTL（秒） */
    private int deviceInfoTtlSeconds = 600;

    /** 参数树缓存 TTL（秒） */
    private int paramTreeTtlSeconds = 600;

    /** Redis 派发队列长度上限 */
    private int taskQueueMaxSize = 10000;

    /** 前端轮询节奏（秒） */
    private int listPollSeconds = 10;
    private int taskPollSeconds = 5;
    private int bizPollSeconds = 15;
    private int rpcPollSeconds = 2;
    private int rpcMaxAttempts = 60;
    private int detailRpcPollSeconds = 3;
    private int detailRpcMaxAttempts = 40;

    /** 能力探测兜底根路径 */
    private String defaultRootNode = "InternetGatewayDevice.";

    /** 中兴光猫 WiFi SSID 被 9003/9007 拒收时是否启用 Telnet 自动清理 WLANCfg ESSIDPrefix */
    private boolean zteWifiPrefixTelnetEnabled = true;

    /** 中兴光猫清理前缀后是否自动关闭本次临时开启的 Telnet/WAN Telnet 开关 */
    private boolean zteWifiPrefixCloseWanAfter = true;

    /** 中兴光猫 Telnet 连接超时（毫秒） */
    private int zteWifiPrefixConnectTimeoutMs = 3000;

    /** 中兴光猫 Telnet 单步读超时（毫秒） */
    private int zteWifiPrefixReadTimeoutMs = 4000;

    /** 中兴光猫 Telnet 总预算时长（毫秒） */
    private int zteWifiPrefixTotalTimeoutMs = 15000;

    /** 中兴光猫 Telnet 兜底用户名（优先取 TR-069 回读的 TelnetUserName） */
    private String zteTelnetUsername = "root";

    /** 中兴光猫 Telnet 兜底密码（TR-069 掩码回读时使用，支持逗号分隔多候选，如 Zte521） */
    private String zteTelnetPassword = "Zte521";

    /** WiFi 模板未显式指定 ssid_prefix_fallback 时的全局默认值（默认关闭；遇运营商强制前缀被拒时可全局开启自动补前缀） */
    private boolean wifiSsidPrefixFallback = false;
}
