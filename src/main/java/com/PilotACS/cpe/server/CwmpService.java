/**
 * @author: tangsky001
 * @date:   2026年11月15日
 *
 */

package com.PilotACS.cpe.server;

import com.PilotACS.cpe.config.CpeProperties;
import com.PilotACS.cpe.model.CpeParam;
import com.PilotACS.cpe.model.RpcRequest;
import com.PilotACS.cpe.model.SoapMessage;
import com.PilotACS.cpe.model.TaskRun;
import com.PilotACS.cpe.redis.DeviceInfoCache;
import com.PilotACS.cpe.redis.RedisSessionLifecycle;
import com.PilotACS.cpe.redis.SnRateLimiter;
import com.PilotACS.cpe.rpc.TaskPlanner;
import com.PilotACS.cpe.service.BusinessPaths;
import com.PilotACS.cpe.service.BusinessSnapshotService;
import com.PilotACS.cpe.service.CapabilityDetector;
import com.PilotACS.cpe.service.ConnectionRequestService;
import com.PilotACS.cpe.service.InitProvisionService;
import com.PilotACS.cpe.service.ModelProfileService;
import com.PilotACS.cpe.service.TaskDispatcher;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.session.SessionRegistry;
import com.PilotACS.cpe.soap.SoapBuilder;
import com.PilotACS.cpe.soap.SoapParser;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.log.Logs;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** CWMP 会话核心：三态状态机 + Inform 处理 + RPC 单飞循环。 */
@Service
@RequiredArgsConstructor
public class CwmpService {

    private final ConnectionRequestService connectionRequestService;
    private final TaskDispatcher taskDispatcher;
    private final SnRateLimiter rateLimiter;
    private final RedisSessionLifecycle lifecycle;
    private final DeviceInfoCache infoCache;
    private final TaskWaitRegistry taskWaitRegistry;

    /** 一次 HTTP 交互的输出 */
    public record Reply(int httpStatus, String body, String newSessionId, int cookieMaxAgeSeconds) {
        public Reply(int httpStatus, String body, String newSessionId) {
            this(httpStatus, body, newSessionId, 0);
        }

        public static Reply empty(int status) {
            return new Reply(status, null, null, 0);
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long OFFLINE_AFTER_MS = 15 * 60 * 1000L;
    private static final Pattern TASK_KEY = Pattern.compile("task-(\\d+)");
    /** 合法 SN 形态：字母数字与 _.:-，1~64 位（限流主体/Redis key/台账主键都用它） */
    private static final Pattern SAFE_SN = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    /** 只读 RPC（收到异常空 POST 时可原样重发一次） */
    private static final java.util.Set<RpcRequest.Kind> READ_ONLY_KINDS = java.util.Set.of(
            RpcRequest.Kind.GPN, RpcRequest.Kind.GPV, RpcRequest.Kind.GET_RPC_METHODS);
    /** RPC 预算耗尽/会话中断后快速反踢续跑（旧值 30s，加上 5min 兜底就是"排队 10 分钟"） */
    private static final long RESUME_KICK_DELAY_MS = 2_000L;
    /** 排队任务超过该时长未派发成功 → 兜底重派发 */
    private static final long STALE_QUEUED_MS = 30_000L;
    /** 同一设备兜底重派发的最小间隔 */
    private static final long REDISPATCH_INTERVAL_MS = 30_000L;

    private final Map<String, Long> delayedResumeKicks = new ConcurrentHashMap<>();
    /** 兜底重派发的节流记录：sn → 上次重派发时刻 */
    private final Map<String, Long> lastQueuedRedispatch = new ConcurrentHashMap<>();

    private final CpeProperties props;
    private final SessionRegistry registry;
    private final CpeStore store;
    private final TaskPlanner planner;
    private final CapabilityDetector capabilityDetector;
    private final ModelProfileService modelProfileService;
    private final InitProvisionService initProvisionService;
    private final BusinessSnapshotService snapshotService;
    /** 设备空 POST 挂起跳：指令入队时立刻唤醒同一下发（master signal 口径） */
    private final DeliveryWaiter deliveryWaiter;

    /** 处理 CPE 的一次 POST（body 为空表示空 POST） */
    public Reply processRequest(String body, String cookieSessionId, String remoteAddr) {
        SoapMessage msg;
        try {
            msg = SoapParser.parse(body);
        } catch (SoapParser.SoapException e) {
            Logs.warn(Logs.Module.CPE_ONLINE, "SOAP 报文解析失败", "原因", e.getMessage());
            return Reply.empty(400);
        }

        CwmpSession known = registry.bySessionId(cookieSessionId);
        boolean sessionBound = known != null || registry.byRemoteAddr(remoteAddr) != null;
        if (!sessionBound) {
            String limitId = limitId(msg, remoteAddr);
            if (!rateLimiter.tryAcquire(limitId)) {
                Logs.warn(Logs.Module.CPE_ONLINE, "报文限流丢弃（回 204 空响应）", "地址", remoteAddr,
                        "主体", limitId, "报文", msg.getName() == null ? "空POST" : msg.getName());
                return Reply.empty(204);
            }
        }
        if (known != null) {
            return lockedKnown(known, msg, remoteAddr);
        }
        if (msg.getName() == null) {
            CwmpSession fallback = registry.byRemoteAddr(remoteAddr);
            // 设备中途丢 Cookie 的空 POST 也要接回（RPC_RUNNING 态同样算活跃会话），
            // 回 204 会把还在执行任务的会话提前收尾，设备只能重发 Inform 重建会话
            if (fallback != null && fallback.getState() != CwmpSession.STATE_CREATED) {
                Logs.info(Logs.Module.CPE_ONLINE, "设备不带 Cookie，按来源地址找回会话", "sn", fallback.getSn(),
                        "地址", remoteAddr);
                return lockedKnown(fallback, msg, remoteAddr);
            }
            Logs.debug(Logs.Module.CPE_ONLINE, "无会话空 POST，回 204 空响应结束会话", "地址", remoteAddr);
            return Reply.empty(204);
        }
        if (!"Inform".equals(msg.getName())) {
            CwmpSession fallback = registry.byRemoteAddr(remoteAddr);
            if (fallback != null && fallback.getState() != CwmpSession.STATE_CREATED) {
                Logs.info(Logs.Module.CPE_ONLINE, "设备不带 Cookie，按来源地址找回会话", "sn", fallback.getSn(),
                        "地址", remoteAddr, "报文", msg.getName());
                return lockedKnown(fallback, msg, remoteAddr);
            }
            return new Reply(400, SoapBuilder.acsFault(8000, "No session, Inform required",
                    msg.getCwmpNamespace()), null);
        }
        if (!validSn(msg.getSerialNumber())) {
            return new Reply(400, SoapBuilder.acsFault(8000, "Invalid device id", msg.getCwmpNamespace()), null);
        }
        return locked(msg.getSerialNumber(), () -> handleNewInform(msg.getSerialNumber(), msg, remoteAddr));
    }

    /** SN 形态校验（限流主体、Redis key、任务表主键都基于 SN） */
    private static boolean validSn(String sn) {
        return sn != null && SAFE_SN.matcher(sn).matches();
    }

    /** 限流主体：有 SN 按 SN，否则按来源 IP */
    private String limitId(SoapMessage msg, String remoteAddr) {
        String sn = msg.getSerialNumber();
        return validSn(sn) ? sn : ("ip:" + remoteAddr);
    }

    /** 设备声明的会话超时落到会话 */
    private void applyHeaderTimeout(CwmpSession s, SoapMessage msg) {
        if (msg.getSessionTimeoutSeconds() > 0) {
            long old = s.getTimeoutMs();
            s.setTimeoutMs(msg.getSessionTimeoutSeconds() * 1000L);
            if (old == 0) {
                Logs.debug(Logs.Module.CPE_OFFLINE, "设备声明会话超时", "sn", s.getSn(),
                        "秒", msg.getSessionTimeoutSeconds());
            }
        }
    }

    /** 空队列捎带等待标记：处理线程先释放 per-SN 锁再短等下一步任务入队（master piggyback 口径） */
    private static final Reply PIGGYBACK_WAIT = new Reply(-1, null, null, 0);

    /** 锁内处理 + 空队列时锁外短等（等待期间不占 per-SN 锁，下发引擎可随时入队） */
    private Reply lockedKnown(CwmpSession known, SoapMessage msg, String remoteAddr) {
        Reply r = locked(known.getSn(), () -> handleKnown(known, msg, remoteAddr));
        return r == PIGGYBACK_WAIT ? piggybackWait(known) : r;
    }

    /**
     * 捎带等待（对齐 master 的 suspendForNextRpc）：
     * 设备空 POST 这一跳挂起，指令入队时由 DeliveryWaiter.signal(sn) 立刻唤醒，
     * 在【同一跳 HTTP 请求】里把 RPC 发下去——1 秒内完成，不需要 CR 反踢、不等周期上报。
     * 挂起期间持续 touch 会话，避免 sweep 按空闲超时提前收尾；窗口耗尽才回 204。
     */
    private Reply piggybackWait(CwmpSession s) {
        String sn = s.getSn();
        long deadline = System.currentTimeMillis() + Math.max(0, props.getPiggybackWaitMs());
        java.util.concurrent.Semaphore ticket = deliveryWaiter.register(sn);
        try {
            while (System.currentTimeMillis() < deadline) {
                Reply r = locked(sn, () -> {
                    if (s.isEnded()) {
                        return Reply.empty(204);
                    }
                    s.touch();
                    RpcRequest next = nextRpc(s);
                    if (next == null) {
                        return null;
                    }
                    s.setState(CwmpSession.STATE_RPC_RUNNING);
                    String xml = tryBuildRpcXml(s, next);
                    return xml == null ? null : reply(s, 200, xml);
                });
                if (r != null) {
                    return r;
                }
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    break;
                }
                // 信号驱动：指令入队瞬间醒来；至多 500ms 兜底轮询一次，防漏信号
                deliveryWaiter.await(ticket, Math.min(remain, 500));
            }
        } finally {
            deliveryWaiter.unregister(sn, ticket);
        }
        return locked(sn, () -> {
            if (!s.isEnded()) {
                endSession(s, "捎带等待超时，无后续任务");
            }
            return Reply.empty(204);
        });
    }

    /** per-SN 串行处理锁 */
    private <T> T locked(String sn, Supplier<T> action) {
        ReentrantLock lock = registry.lockFor(sn);
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    /** 构建 RPC 报文；构建失败时任务判失败并清理在飞状态，避免异常外扩成 500 卡死会话 */
    private String tryBuildRpcXml(CwmpSession s, RpcRequest req) {
        try {
            return SoapBuilder.request(req, s.getCwmpNamespace());
        } catch (Exception e) {
            TaskRun cur = s.getCurrent();
            s.setPending(null);
            s.setPendingDispatchAt(0);
            if (cur != null) {
                try {
                    if (cur.getTaskId() > 0) {
                        store.updateTask(cur.getTaskId(), "fail", "0",
                                "RPC 报文构建失败: " + e.getMessage(), null);
                    }
                } finally {
                    if (cur.getTaskId() > 0) {
                        lifecycle.rpcIdle(s.getSn(), cur.getTaskId());
                        taskWaitRegistry.signalDone(cur.getTaskId());
                    }
                    cur.markCompleted();
                    s.setCurrent(null);
                }
                Logs.error(Logs.Module.CPE_PUSH, "RPC 报文构建失败，任务判失败", e,
                        "sn", s.getSn(), "任务", cur.getTaskId());
            }
            return null;
        }
    }

    /** 该报文名是否是在飞 RPC 期待的响应 */
    private static boolean matchesExpectedResponse(RpcRequest.Kind kind, String msgName) {
        if (msgName == null || msgName.isBlank()) {
            return false;
        }
        return switch (kind) {
            case GPN -> "GetParameterNamesResponse".equals(msgName);
            case GPV -> "GetParameterValuesResponse".equals(msgName);
            case SPV -> "SetParameterValuesResponse".equals(msgName);
            case ADD_OBJECT -> "AddObjectResponse".equals(msgName);
            case DELETE_OBJECT -> "DeleteObjectResponse".equals(msgName);
            case REBOOT -> "RebootResponse".equals(msgName);
            case FACTORY_RESET -> "FactoryResetResponse".equals(msgName);
            case DOWNLOAD -> "DownloadResponse".equals(msgName);
            case GET_RPC_METHODS -> "GetRPCMethodsResponse".equals(msgName);
            case CUSTOM -> msgName.endsWith("Response");
        };
    }

    /** 既有会话处理 */
    private Reply handleKnown(CwmpSession s, SoapMessage msg, String remoteAddr) {
        if (!registry.isCurrent(s)) {
            if (isTransferComplete(msg)) {
                handleTransferComplete(s, msg);
                return new Reply(200, tcResponse(msg,
                        msg.getId() == null || msg.getId().isBlank() ? "acs-tc" : msg.getId(), s), null);
            }
            if ("Inform".equals(msg.getName())) {
                if (!validSn(msg.getSerialNumber())) {
                    return new Reply(400, SoapBuilder.acsFault(8000, "Invalid device id", s.getCwmpNamespace()), null);
                }
                return newInformNestedSafe(s.getSn(), msg.getSerialNumber(), msg, remoteAddr);
            }
            if (msg.getName() == null) {
                Logs.debug(Logs.Module.CPE_ONLINE, "空 POST 命中已收尾会话，回 204 空响应结束", "sn", s.getSn());
                return Reply.empty(204);
            }
            return new Reply(400, SoapBuilder.acsFault(8000, "Session no longer valid",
                    msg.getCwmpNamespace()), null);
        }
        if ("Inform".equals(msg.getName())) {
            if (!validSn(msg.getSerialNumber())) {
                return new Reply(400, SoapBuilder.acsFault(8000, "Invalid device id", s.getCwmpNamespace()), null);
            }
            // TR-069：设备重发 Inform 是拿不到 InformResponse 后的重传（RetryCount>0）；
            // 只要会话尚无 RPC 在飞且非 BOOTSTRAP/BOOT 触发，复答 InformResponse 续用会话，
            // 避免顶替现役会话导致"会话频繁重建 + 在飞任务被误杀"
            if (msg.getSerialNumber().equals(s.getSn()) && isInformRetransmission(s, msg)) {
                Logs.info(Logs.Module.CPE_ONLINE, "现役会话收到 Inform 重传，复答 InformResponse 续用会话",
                        "sn", s.getSn(), "重传计数", msg.getRetryCount(), "状态", s.getState());
                s.touch();
                return reply(s, 200, SoapBuilder.informResponse(
                        msg.getId() == null || msg.getId().isBlank() ? sessionRpcId(s) : msg.getId()));
            }
            if (!msg.getSerialNumber().equals(s.getSn())) {
                Logs.warn(Logs.Module.CPE_ONLINE, "Cookie 与报文 SN 不匹配，按报文 SN 重建会话",
                        "会话SN", s.getSn(), "报文SN", msg.getSerialNumber());
            }
            return newInformNestedSafe(s.getSn(), msg.getSerialNumber(), msg, remoteAddr);
        }
        s.touch();
        applyHeaderTimeout(s, msg);
        Reply reply = switch (s.getState()) {
            case CwmpSession.STATE_CREATED -> onCreated(s, msg);
            case CwmpSession.STATE_INFORMED -> onInformed(s, msg);
            default -> onRpcRunning(s, msg);
        };
        if (reply.httpStatus() == 200 && !s.isEnded()) {
            lifecycle.renew(s);
        }
        return reply;
    }

    /** 现役会话上的 Inform 判定为重传：尚无 RPC 在飞，且非 BOOTSTRAP/BOOT 触发的新会话 */
    private boolean isInformRetransmission(CwmpSession s, SoapMessage msg) {
        if (s.getState() == CwmpSession.STATE_RPC_RUNNING) {
            return false;
        }
        for (String ev : msg.getEvents()) {
            if (ev.startsWith("0 BOOTSTRAP") || ev.startsWith("1 BOOT")) {
                return false;
            }
        }
        return true;
    }

    /** 携带会话 id 的应答（Cookie Max-Age 跟随会话实际空闲超时） */
    private Reply reply(CwmpSession s, int status, String body) {
        int maxAge = (int) Math.max(60,
                s.effectiveTimeout(props.getSessionTimeoutSeconds() * 1000L) / 1000);
        return new Reply(status, body, s.getSessionId(), maxAge);
    }

    /** 嵌套处理另一 SN 的新 Inform（tryLock 防死锁） */
    private Reply newInformNestedSafe(String currentSn, String newSn, SoapMessage msg, String remoteAddr) {
        if (newSn.equals(currentSn) || registry.lockFor(newSn) == registry.lockFor(currentSn)) {
            return handleNewInform(newSn, msg, remoteAddr);
        }
        try {
            if (registry.lockFor(newSn).tryLock(3, TimeUnit.SECONDS)) {
                try {
                    return handleNewInform(newSn, msg, remoteAddr);
                } finally {
                    registry.lockFor(newSn).unlock();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Logs.warn(Logs.Module.CPE_ONLINE, "跨 SN Inform 锁竞争，回 400 让设备重发", "持锁SN", currentSn, "报文SN", newSn);
        return new Reply(400, SoapBuilder.acsFault(8000, "Session conflict, resend Inform",
                msg.getCwmpNamespace()), null);
    }

    /** 新 Inform 建会话（顶替旧会话） */
    private Reply handleNewInform(String sn, SoapMessage msg, String remoteAddr) {
        SessionRegistry.Created created = registry.create(sn);
        CwmpSession session = created.session();
        if (created.superseded() != null) {
            endSession(created.superseded(), "设备重新 Inform，会话被新会话顶替");
        }
        session.setRemoteAddr(remoteAddr);
        session.touch();
        applyHeaderTimeout(session, msg);
        lifecycle.register(session);
        Logs.debug(Logs.Module.CPE_ONLINE, "会话来源地址已记录", "sn", sn, "地址", remoteAddr);
        Reply reply = onCreated(session, msg);
        if (reply.httpStatus() == 200 && !session.isEnded()) {
            lifecycle.renew(session);
        }
        return reply;
    }

    private Reply onCreated(CwmpSession s, SoapMessage msg) {
        if (!"Inform".equals(msg.getName())) {
            return new Reply(400, SoapBuilder.acsFault(8000, "Inform required", msg.getCwmpNamespace()), null);
        }
        try {
            handleInform(s, msg);
        } catch (Exception e) {
            Logs.error(Logs.Module.CPE_ONLINE, "Inform 处理失败，会话终止待设备重试", e, "sn", s.getSn());
            endSession(s, "Inform 处理异常");
            return Reply.empty(500);
        }
        s.setState(CwmpSession.STATE_INFORMED);
        return reply(s, 200, SoapBuilder.informResponse(
                msg.getId() == null || msg.getId().isBlank() ? sessionRpcId(s) : msg.getId(), s.getCwmpNamespace()));
    }

    private void handleInform(CwmpSession s, SoapMessage msg) {
        registry.markInform(s.getSn());
        s.setDeviceId(msg.getOui() + "-" + msg.getProductClass() + "-" + s.getSn());
        s.setManufacturer(msg.getManufacturer());
        s.setOui(msg.getOui());
        s.setProductClass(msg.getProductClass());
        s.setEvents(msg.getEvents());
        // 记录设备命名空间，后续响应用同版本（cwmp-1-1/1-2 设备不认 1-0 的响应）
        if (msg.getCwmpNamespace() != null) {
            s.setCwmpNamespace(msg.getCwmpNamespace());
        }
        if (msg.getCwmpVersion() != null) {
            s.setCwmpVersion(msg.getCwmpVersion());
        }

        s.getData().loadAll(store.loadParams(s.getSn()));
        for (CpeParam p : msg.getParams()) {
            s.getData().putInform(p);
        }
        String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
        s.setConnectionRequestUrl(s.getData().value(root + "ManagementServer.ConnectionRequestURL"));
        s.setSoftwareVersion(s.getData().value(root + "DeviceInfo.SoftwareVersion"));
        s.setHardwareVersion(s.getData().value(root + "DeviceInfo.HardwareVersion"));
        // 设备已上线，取消尚未触发的延迟反踢（避免上线后又被 CR 空踢一次）
        delayedResumeKicks.remove(s.getSn());

        long now = System.currentTimeMillis();
        Long boot = null;
        Long bootstrap = null;
        Long periodic = null;
        Long valueChange = null;
        Long connReq = null;
        Long diag = null;
        for (String ev : msg.getEvents()) {
            if (ev.startsWith("1 BOOT")) {
                boot = now;
            } else if (ev.startsWith("0 BOOTSTRAP")) {
                bootstrap = now;
                s.setBootstrap(true);
                try {
                    store.clearInitProvisioned(s.getSn());
                    initProvisionService.resetForBootstrap(s.getSn());
                    Logs.info(Logs.Module.CPE_ONLINE, "检测到 0 BOOTSTRAP，初始化参数将重新下发", "sn", s.getSn());
                } catch (Exception e) {
                    Logs.warn(Logs.Module.CPE_ONLINE, "BOOTSTRAP 重置初始化标记失败", "sn", s.getSn(), "原因", e.toString());
                }
            } else if (ev.startsWith("2 PERIODIC")) {
                periodic = now;
            } else if (ev.startsWith("4 VALUE CHANGE")) {
                valueChange = now;
            } else if (ev.startsWith("6 CONNECTION REQUEST")) {
                connReq = now;
            } else if (ev.startsWith("8 DIAGNOSTICS COMPLETE")) {
                diag = now;
            } else if (!ev.isBlank()) {
                Logs.debug(Logs.Module.CPE_ONLINE, "未特殊处理的事件码", "sn", s.getSn(), "事件", ev);
            }
        }
        // 只有设备真的带 6 CONNECTION REQUEST 事件（或 BOOT/BOOTSTRAP 后的首次会话）才算被 CR 唤醒。
        // 旧逻辑把任何落在 60s 窗口内的 2 PERIODIC 周期上报也 consumeKick，
        // 于是 CR 明明没生效却显示"反向连接成功/归因 CR 触发"，唤醒链提前结束 → 任务无限排队
        if (connReq != null) {
            registry.consumeKick(s.getSn());
            Logs.info(Logs.Module.CPE_ONLINE, "设备经 Connection Request 唤醒上报", "sn", s.getSn(),
                    "地址", s.getRemoteAddr());
        } else if (msg.getEvents().stream().anyMatch(ev -> ev.startsWith("0 BOOT")
                || ev.startsWith("1 BOOT"))) {
            registry.consumeKick(s.getSn());
        }
        if (diag != null) {
            Logs.info(Logs.Module.CPE_ONLINE, "设备诊断完成上报", "sn", s.getSn(), "事件", msg.getEvents());
        }

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("sn", s.getSn());
        row.put("oui", s.getOui());
        row.put("manufacturer", s.getManufacturer());
        row.put("product_class", s.getProductClass());
        row.put("hardware_version", s.getHardwareVersion());
        row.put("software_version", s.getSoftwareVersion());
        row.put("connection_request_url", s.getConnectionRequestUrl());
        row.put("root_node", root);
        row.put("last_inform_ms", now);
        store.upsertDevice(row);
        infoCache.put(s.getSn(), row);
        store.markEvents(s.getSn(), boot, bootstrap, periodic, valueChange, connReq, diag);

        modelProfileService.attachModel(s);
        initProvisionService.provisionIfNeeded(s);
        // 每个新会话建立都装载一次离线排队任务：nextRpc 里"队列空才装载"会在
        // 连续下发时被永久饿死（队列永不为空），兜底只能反复 CR 反踢 → 无限排队
        loadQueuedTasks(s);
        deliveryWaiter.signal(s.getSn());
        modelProfileService.refreshBizInSession(s);

        boolean routineInform = !msg.getEvents().isEmpty()
                && msg.getEvents().stream().allMatch(ev -> ev.startsWith("2 PERIODIC"));
        if (routineInform) {
            Logs.debug(Logs.Module.CPE_ONLINE, "设备上报 Inform（周期）", "sn", s.getSn(),
                    "事件", msg.getEvents(), "根节点", root);
        } else {
            Logs.info(Logs.Module.CPE_ONLINE, "设备上报 Inform", "sn", s.getSn(),
                    "厂商", s.getManufacturer(), "型号", s.getProductClass(),
                    "事件", msg.getEvents(), "根节点", root,
                    "机型模板", s.getModelRow() == null ? "无" : s.getModelRow().get("id"));
        }
        if (msg.isHoldRequests()) {
            Logs.debug(Logs.Module.CPE_ONLINE, "设备声明 HoldRequests（收到 ACS 应答前暂缓新请求）", "sn", s.getSn());
        }
    }

    private Reply onInformed(CwmpSession s, SoapMessage msg) {
        if (msg.isEmptyPost()) {
            if (msg.isNoMoreRequests()) {
                endSession(s, "设备声明无后续请求(NoMoreRequests)");
                return Reply.empty(204);
            }
            RpcRequest next = nextRpc(s);
            if (next == null) {
                // 不立即收尾：释放 per-SN 锁后短等下发引擎塞入下一步任务（捎带等待）
                return PIGGYBACK_WAIT;
            }
            s.setState(CwmpSession.STATE_RPC_RUNNING);
            String xml = tryBuildRpcXml(s, next);
            if (xml == null) {
                return PIGGYBACK_WAIT;
            }
            return reply(s, 200, xml);
        }
        if (isTransferComplete(msg)) {
            handleTransferComplete(s, msg);
            return reply(s, 200, tcResponse(msg,
                    msg.getId() == null || msg.getId().isBlank() ? sessionRpcId(s) : msg.getId(), s));
        }
        if ("GetRPCMethods".equals(msg.getName())) {
            return reply(s, 200, SoapBuilder.getRpcMethodsResponse(
                    msg.getId() == null ? sessionRpcId(s) : msg.getId(),
                    List.of("Inform", "GetRPCMethods", "TransferComplete"), s.getCwmpNamespace()));
        }
        return reply(s, 200, SoapBuilder.acsFault(8000,
                "Method not supported: " + msg.getName(), s.getCwmpNamespace()));
    }

    private Reply onRpcRunning(CwmpSession s, SoapMessage msg) {
        if (isTransferComplete(msg)) {
            handleTransferComplete(s, msg);
            return reply(s, 200, tcResponse(msg,
                    msg.getId() == null || msg.getId().isBlank() ? sessionRpcId(s) : msg.getId(), s));
        }
        if (msg.isEmptyPost()) {
            // RPC 在飞时收到空 POST（设备重传窗口/链路抖动）：只读 RPC 原样重发一次，
            // 其余情况收口会话——空 POST 不能当响应处理，否则会把任务误推进
            RpcRequest inFlight = s.getPending();
            if (inFlight != null) {
                if (READ_ONLY_KINDS.contains(inFlight.getKind()) && s.getEmptyPostRetries() < 1) {
                    s.setEmptyPostRetries(s.getEmptyPostRetries() + 1);
                    Logs.info(Logs.Module.CPE_ONLINE, "RPC在飞收到空POST，重发只读请求",
                            "sn", s.getSn(), "类型", inFlight.getKind());
                    String xml = tryBuildRpcXml(s, inFlight);
                    if (xml != null) {
                        return reply(s, 200, xml);
                    }
                    endSession(s, "只读RPC重发构建失败");
                    return Reply.empty(204);
                }
                endSession(s, "RPC执行中收到异常空POST");
                return Reply.empty(204);
            }
        } else {
            s.setEmptyPostRetries(0);
            applyResponse(s, msg);
        }
        if (s.isEnded()) {
            return Reply.empty(204);
        }
        if (msg.isNoMoreRequests()) {
            endSession(s, "设备声明无后续请求(NoMoreRequests)");
            return Reply.empty(204);
        }
        RpcRequest next = nextRpc(s);
        if (next == null) {
            // 不立即收尾：同一会话内等下一步任务入队，避免每步 RPC 重建会话（8 分钟/台的主因）
            return PIGGYBACK_WAIT;
        }
        String xml = tryBuildRpcXml(s, next);
        if (xml == null) {
            return PIGGYBACK_WAIT;
        }
        return reply(s, 200, xml);
    }

    /** 应用 CPE 对在飞 RPC 的响应或 Fault */
    private void applyResponse(CwmpSession s, SoapMessage msg) {
        RpcRequest req = s.getPending();
        TaskRun cur = s.getCurrent();
        if (req == null || cur == null) {
            return;
        }
        if (msg.isFault()) {
            s.setPending(null);
            s.setPendingDispatchAt(0);
            onTaskFault(s, cur, msg, req);
            return;
        }
        // 与在飞 RPC 不匹配的报文（如设备补发的上一轮响应）：忽略且不清在飞状态，
        // 继续等正确响应——否则一个错位报文就会把任务误推进/误收口
        if (!matchesExpectedResponse(req.getKind(), msg.getName())) {
            Logs.warn(Logs.Module.CPE_ONLINE, "收到与当前在飞 RPC 不匹配的 CPE 报文，忽略不推进任务",
                    "sn", s.getSn(), "在飞类型", req.getKind(), "收到报文", msg.getName());
            return;
        }
        s.setPending(null);
        s.setPendingDispatchAt(0);
        String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
        switch (req.getKind()) {
            case GPN -> {
                // 累积采集结果到任务（completeTask 时写进 result，调用方能拿到清单）
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> gpnItems = (List<Map<String, Object>>) cur.getCollected()
                        .computeIfAbsent("items", k -> new ArrayList<Map<String, Object>>());
                for (CpeParam p : msg.getResults()) {
                    CpeParam known = s.getData().get(p.path());
                    if (known == null) {
                        s.getData().put(new CpeParam(p.path(), null, null, p.object(), p.writable(), p.ts()));
                    } else if (known.object() != p.object() || known.writable() != p.writable()) {
                        s.getData().put(new CpeParam(p.path(), known.value(), known.type(),
                                p.object(), p.writable(), known.ts()));
                    }
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", p.path());
                    item.put("object", p.object());
                    item.put("writable", p.writable());
                    gpnItems.add(item);
                }
                if (!req.isNextLevel() && req.getPath() != null && req.getPath().equals(root)) {
                    s.getData().markFullSync();
                }
                if (TaskPlanner.TYPE_REFRESH_BIZ.equals(cur.getType())
                        && !planner.hasRemainingPurpose(cur, "scan")) {
                    planner.appendGpv(cur, bizLeaves(s, root), "collect");
                }
                if (TaskPlanner.TYPE_ADAPT_PROBE.equals(cur.getType())
                        && !planner.hasRemainingPurpose(cur, "probe")) {
                    planner.appendGpv(cur, bizLeaves(s, root), "collect");
                }
            }
            case GPV -> {
                // 累积采集值到任务（completeTask 时写进 result）
                @SuppressWarnings("unchecked")
                Map<String, Object> gpvVals = (Map<String, Object>) cur.getCollected()
                        .computeIfAbsent("values", k -> new LinkedHashMap<String, Object>());
                for (CpeParam p : msg.getResults()) {
                    if (s.getData().has(p.path())) {
                        s.getData().putValue(p.path(), p.value(), p.type(), p.ts());
                    } else {
                        s.getData().put(new CpeParam(p.path(), p.value(), p.type(), false, true, p.ts()));
                    }
                    gpvVals.put(p.path(), p.value());
                }
                if (req.getNames() != null) {
                    List<String> missing = new ArrayList<>();
                    for (String n : req.getNames()) {
                        if (!s.getData().has(n)) {
                            missing.add(n);
                        }
                    }
                    if (!missing.isEmpty()) {
                        Logs.warn(Logs.Module.CPE_PUSH, "设备未回报部分请求参数", "sn", s.getSn(),
                                "任务", cur.getTaskId(), "参数", missing);
                    }
                }
                if ("verify".equals(s.getPendingPurpose())) {
                    @SuppressWarnings("unchecked")
                    Map<String, String> expected = cur.getCollected().containsKey("verifyExpected")
                            ? (Map<String, String>) cur.getCollected().get("verifyExpected")
                            : spvExpected(cur.getParams());
                    cur.getCollected().put("verifyExpected", expected);
                    @SuppressWarnings("unchecked")
                    Map<String, String> deviations = (Map<String, String>) cur.getCollected()
                            .computeIfAbsent("readbackDeviations", k -> new LinkedHashMap<String, String>());
                    for (CpeParam p : msg.getResults()) {
                        String exp = expected.get(p.path());
                        if (exp == null || p.value() == null) {
                            continue;
                        }
                        // TR-069 规范允许设备对 Password 类参数回读返回空串/掩码（安全设计），
                        // 拿它比对必报偏差，还可能诱发"验证失败重写"循环——按规范跳过比对
                        String leaf = p.path().substring(p.path().lastIndexOf('.') + 1);
                        if (leaf.toLowerCase(java.util.Locale.ROOT).contains("password")) {
                            continue;
                        }
                        if (!sameParamValue(exp, p.value())) {
                            deviations.put(p.path(), "下发值[" + exp + "] 设备值[" + p.value() + "]");
                        }
                    }
                }
            }
            case SPV -> {
                if ((msg.getStatus() == 0 || msg.getStatus() == 1) && req.getValues() != null) {
                    long ts = System.currentTimeMillis();
                    for (RpcRequest.NameValue nv : req.getValues()) {
                        s.getData().putValue(nv.name(), nv.value(),
                                nv.type() == null ? "string" : nv.type(), ts);
                    }
                }
                if (cur.peek() != null) {
                    cur.getCollected().put("applied", msg.getStatus() == 0);
                    cur.getCollected().put("status", msg.getStatus());
                    Logs.info(Logs.Module.CPE_PUSH, "参数下发已受理，等待回读校验", "sn", s.getSn(),
                            "任务", cur.getTaskId(), "参数数",
                            req.getValues() == null ? 0 : req.getValues().size(), "待重启", msg.getStatus() == 1);
                } else {
                    completeTask(s, cur, Map.of("applied", msg.getStatus() == 0, "status", msg.getStatus()));
                    Logs.info(Logs.Module.CPE_PUSH, "参数下发完成", "sn", s.getSn(), "任务", cur.getTaskId(),
                            "参数数", req.getValues() == null ? 0 : req.getValues().size(),
                            "待重启", msg.getStatus() == 1);
                }
                if (Boolean.TRUE.equals(cur.getParams().get(InitProvisionService.PARAM_FLAG))) {
                    Object sigObj = cur.getParams().get(InitProvisionService.PARAM_SIG);
                    String sig = sigObj == null ? initProvisionService.configSignature() : String.valueOf(sigObj);
                    store.markInitProvisioned(s.getSn(), sig);
                    Logs.info(Logs.Module.CPE_PUSH, "首次初始化参数下发成功，已落库", "sn", s.getSn(),
                            "任务", cur.getTaskId());
                }
            }
            case ADD_OBJECT -> {
                long inst = msg.getInstanceNumber();
                if (inst <= 0) {
                    // 实例号无效：任务判失败，不能拿 0 号实例污染参数树
                    store.updateTask(cur.getTaskId(), "fail", "0",
                            "AddObject 响应缺少有效 InstanceNumber(" + inst + ")", null);
                    lifecycle.rpcIdle(s.getSn(), cur.getTaskId());
                    taskWaitRegistry.signalDone(cur.getTaskId());
                    cur.markCompleted();
                    s.setCurrent(null);
                    Logs.warn(Logs.Module.CPE_PUSH, "AddObject 返回无效实例号", "sn", s.getSn(),
                            "任务", cur.getTaskId(), "实例号", inst);
                } else {
                    completeTask(s, cur, Map.of("instanceNumber", inst, "status", msg.getStatus()));
                    s.getData().put(new CpeParam(pathOf(req.getPath(), inst), null, null, true,
                            true, System.currentTimeMillis()));
                }
            }
            case DELETE_OBJECT -> {
                List<String> removed = s.getData().removeSubtree(req.getPath());
                int status = msg == null ? 0 : msg.getStatus();
                completeTask(s, cur, Map.of("deleted", req.getPath(), "removedParams", removed.size(),
                        "applied", status == 0, "pendingReboot", status == 1));
            }
            case REBOOT -> {
                completeTask(s, cur, Map.of("reboot", true));
                Logs.info(Logs.Module.CPE_PUSH, "设备重启指令已受理", "sn", s.getSn(), "任务", cur.getTaskId());
                // 设备即将重启，会话必然夭折：主动收口，任务已成功无需走中断判失败
                endSession(s, "设备重启指令已受理，结束会话等待重启");
            }
            case FACTORY_RESET -> {
                completeTask(s, cur, Map.of("factoryReset", true));
                Logs.info(Logs.Module.CPE_PUSH, "设备恢复出厂指令已受理", "sn", s.getSn(), "任务", cur.getTaskId());
                endSession(s, "恢复出厂指令已受理，结束会话等待复位");
            }
            case DOWNLOAD -> {
                Map<String, Object> dlInfo = new LinkedHashMap<>();
                dlInfo.put("download", true);
                dlInfo.put("url", String.valueOf(req.getUrl()));
                dlInfo.put("status", msg.getStatus());
                dlInfo.put("startTime", String.valueOf(msg.getStartTime()));
                dlInfo.put("completeTime", String.valueOf(msg.getCompleteTime()));
                if (msg.getStatus() == 0) {
                    dlInfo.put("phase", "completed");
                    completeTask(s, cur, dlInfo);
                } else {
                    // Status=1：设备受理了下载但传输未完——任务转 running 等 TransferComplete 结算，
                    // 之前直接按 success 收口，TC 回执到达时无在跑任务可归因，真实结果丢失
                    dlInfo.put("phase", "downloading");
                    store.updateTask(cur.getTaskId(), "running", null,
                            "设备已受理下载，等待 TransferComplete 回执", toJson(dlInfo));
                    cur.markCompleted();
                    s.setCurrent(null);
                    lifecycle.rpcIdle(s.getSn(), cur.getTaskId());
                    Logs.info(Logs.Module.CPE_PUSH, "下载任务已受理(Status=1)，等待 TransferComplete",
                            "sn", s.getSn(), "任务", cur.getTaskId());
                }
            }
            case GET_RPC_METHODS -> completeTask(s, cur, Map.of("methods", msg.getMethods()));
            case CUSTOM -> completeTask(s, cur, Map.of());
        }
        if (cur.finished() && !cur.isCompleted()) {
            completeTask(s, cur, Map.of());
            s.setCurrent(null);
        }
    }

    private void onTaskFault(CwmpSession s, TaskRun cur, SoapMessage msg, RpcRequest req) {
        StringBuilder detail = new StringBuilder(msg.getFaultString() == null ? "" : msg.getFaultString());
        if (!msg.getSetFaults().isEmpty()) {
            detail.append('；');
            msg.getSetFaults().forEach(f -> detail.append(f.name()).append(':').append(f.faultString()).append(' '));
        }
        String purpose = s.getPendingPurpose();
        if ("scan".equals(purpose) || "probe".equals(purpose)) {
            Logs.warn(Logs.Module.CPE_PUSH, "扫描步骤失败，跳过继续", "sn", s.getSn(), "任务", cur.getTaskId(),
                    "步骤", purpose, "错误码", msg.getFaultCode(), "详情", detail.toString());
            String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
            if (!planner.hasRemainingPurpose(cur, "scan") && !planner.hasRemainingPurpose(cur, "probe")) {
                planner.appendGpv(cur, bizLeaves(s, root), "collect");
            }
            return;
        }
        if ("verify".equals(purpose)) {
            Logs.warn(Logs.Module.CPE_PUSH, "回读校验步失败，按受理结果收口", "sn", s.getSn(), "任务", cur.getTaskId(),
                    "错误码", msg.getFaultCode(), "详情", detail.toString());
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("applied", Boolean.TRUE.equals(cur.getCollected().get("applied")));
            Object st = cur.getCollected().get("status");
            result.put("status", st instanceof Number n ? n.intValue() : 0);
            result.put("readback", "skipped(" + msg.getFaultCode() + ")");
            store.updateTask(cur.getTaskId(), "success", null, null, toJson(result));
            lifecycle.rpcIdle(s.getSn(), cur.getTaskId());
            taskWaitRegistry.signalDone(cur.getTaskId());
            cur.markCompleted();
            s.setCurrent(null);
            return;
        }
        if ("collect".equals(purpose) && req != null && req.getKind() == RpcRequest.Kind.GPV
                && (msg.getFaultCode() == 9001 || msg.getFaultCode() == 9002 || msg.getFaultCode() == 9003
                    || msg.getFaultCode() == 9004 || msg.getFaultCode() == 9005 || msg.getFaultCode() == 9006
                    || msg.getFaultCode() == 9007
                    || (msg.getFaultString() != null
                        && msg.getFaultString().toLowerCase().contains("internal error")))) {
            List<String> names = req.getNames();
            if (names != null && names.size() > 1) {
                int mid = names.size() / 2;
                String key = "task-" + cur.getTaskId();
                cur.getSteps().addFirst(new TaskRun.RpcStep(
                        RpcRequest.gpv(new ArrayList<>(names.subList(mid, names.size())), key), "collect"));
                cur.getSteps().addFirst(new TaskRun.RpcStep(
                        RpcRequest.gpv(new ArrayList<>(names.subList(0, mid)), key), "collect"));
                Logs.debug(Logs.Module.CPE_PUSH, "参数采集含无效名，拆分重试: sn={} 参数数={} 错误码={}",
                        s.getSn(), names.size(), msg.getFaultCode());
                return;
            }
            if (names != null) {
                // 按故障码区分拉黑时长：9001/9002/9004 等资源类故障是瞬时的，短 TTL 放行重试；
                // 其余（真不认）一天后放行
                int fc = msg.getFaultCode();
                if (fc == 9001 || fc == 9002 || fc == 9003 || fc == 9005 || fc == 9006 || fc == 9007) {
                    modelProfileService.rememberBadParam(s.getSn(), names.get(0), fc);
                }
                Logs.debug(Logs.Module.CPE_PUSH, "跳过设备不认的参数", "sn", s.getSn(), "任务", cur.getTaskId(),
                        "参数", names, "错误码", msg.getFaultCode());
                return;
            }
        }
        if (Boolean.TRUE.equals(cur.getParams().get(InitProvisionService.PARAM_FLAG))) {
            // 9003/9005/9007/9008 属参数不被设备接受：降级只补下发 CR 账密，保住反向唤醒；
            // 其余故障（网络/会话类）走普通重试
            boolean alreadyFallback = Boolean.TRUE.equals(cur.getParams().get("initFallback"));
            int fc = msg.getFaultCode();
            if (!alreadyFallback && (fc == 9003 || fc == 9005 || fc == 9007 || fc == 9008)) {
                initProvisionService.scheduleCrOnlyFallback(s);
            } else {
                initProvisionService.retryLater(s.getSn());
            }
        }
        // DeleteObject 9005：实例在设备上已不存在（参数树过期/上轮已删），
        // 按成功收口——否则一次清理失败整包报废，还白白多走一轮 CR 唤醒
        if (msg.getFaultCode() == 9005 && TaskPlanner.TYPE_DEL.equals(cur.getType())) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("deleted", false);
            result.put("note", "实例已不存在(9005)，视为删除成功");
            store.updateTask(cur.getTaskId(), "success", null, null, toJson(result));
            lifecycle.rpcIdle(s.getSn(), cur.getTaskId());
            taskWaitRegistry.signalDone(cur.getTaskId());
            cur.markCompleted();
            s.setCurrent(null);
            Logs.info(Logs.Module.CPE_PUSH, "DeleteObject 实例已不存在，按成功收口", "sn", s.getSn(),
                    "任务", cur.getTaskId(), "路径", detail.toString());
            return;
        }
        store.updateTask(cur.getTaskId(), "fail", String.valueOf(msg.getFaultCode()), detail.toString(), null);
        taskWaitRegistry.signalDone(cur.getTaskId());
        lifecycle.rpcIdle(s.getSn(), cur.getTaskId());
        cur.markCompleted();
        s.setCurrent(null);
        Logs.warn(Logs.Module.CPE_PUSH, "任务执行失败", "sn", s.getSn(), "任务", cur.getTaskId(),
                "类型", cur.getType(), "错误码", msg.getFaultCode(), "详情", detail.toString());
    }

    /** 业务域叶子（滤掉设备不认的参数名） */
    private List<String> bizLeaves(CwmpSession s, String root) {
        List<String> leaves = new ArrayList<>();
        for (String br : BusinessPaths.businessRoots(root)) {
            leaves.addAll(s.getData().leaves(br));
        }
        leaves.addAll(BusinessPaths.vendorWifiLeaves(s.getData()));
        leaves.addAll(BusinessPaths.blindWifiLeaves(s.getData()));
        Set<String> bad = modelProfileService.badParamsOf(s.getSn());
        if (!bad.isEmpty()) {
            leaves.removeIf(bad::contains);
        }
        return leaves;
    }

    /** 是否 TransferComplete 类报文 */
    private static boolean isTransferComplete(SoapMessage msg) {
        return "TransferComplete".equals(msg.getName())
                || "AutonomousTransferComplete".equals(msg.getName());
    }

    /** 按 TC 类型回对应响应（带会话命名空间） */
    private String tcResponse(SoapMessage msg, String id, CwmpSession s) {
        return "AutonomousTransferComplete".equals(msg.getName())
                ? SoapBuilder.autonomousTransferCompleteResponse(id, s.getCwmpNamespace())
                : SoapBuilder.transferCompleteResponse(id, s.getCwmpNamespace());
    }

    private void handleTransferComplete(CwmpSession s, SoapMessage msg) {
        String key = msg.getCommandKey() == null ? "" : msg.getCommandKey().trim();
        long taskId = 0;
        var m = TASK_KEY.matcher(key);
        // 全串精确匹配 task-N，避免 "xtask-12-foo" 之类误提取出 12
        if (m.matches()) {
            try {
                taskId = Long.parseLong(m.group(1));
            } catch (NumberFormatException e) {
                Logs.warn(Logs.Module.CPE_PUSH, "TransferComplete CommandKey 非法，忽略归因",
                        "sn", s == null ? "?" : s.getSn(), "commandKey", key);
            }
        }
        if (taskId > 0) {
            String sn = s == null ? "" : s.getSn();
            boolean ok = msg.getTcFaultCode() == 0;
            // 限定 sn + Download + running 三重匹配结算，合并真实回执进任务结果
            boolean updated = store.completeDownloadTask(sn, taskId, ok ? "success" : "fail",
                    ok ? null : String.valueOf(msg.getTcFaultCode()),
                    ok ? null : msg.getTcFaultString(), buildTransferCompleteResult(taskId, msg, ok));
            if (updated) {
                taskWaitRegistry.signalDone(taskId);
                Logs.info(Logs.Module.CPE_PUSH, "TransferComplete 结算完成", "sn", sn, "任务", taskId,
                        "错误码", msg.getTcFaultCode(), "完成时间", msg.getEndValue());
            } else {
                Logs.warn(Logs.Module.CPE_PUSH, "TransferComplete 未匹配到该设备运行中的 Download 任务，忽略",
                        "sn", sn, "任务", taskId, "错误码", msg.getTcFaultCode());
            }
        } else if (!key.isBlank()) {
            Logs.debug(Logs.Module.CPE_PUSH, "TransferComplete 非本 ACS 任务，忽略归因",
                    "sn", s == null ? "?" : s.getSn(), "commandKey", key, "错误码", msg.getTcFaultCode());
        } else if ("AutonomousTransferComplete".equals(msg.getName())) {
            Logs.info(Logs.Module.CPE_PUSH, "设备自主传输完成（AutonomousTransferComplete）",
                    "sn", s == null ? "?" : s.getSn(),
                    "错误码", msg.getTcFaultCode(), "完成时间", msg.getEndValue());
        }
    }

    /** TC 结算结果：合并 DownloadResponse 阶段已写的结果，再补真实传输回执字段 */
    @SuppressWarnings("unchecked")
    private String buildTransferCompleteResult(long taskId, SoapMessage msg, boolean ok) {
        Map<String, Object> merged = new LinkedHashMap<>();
        try {
            Map<String, Object> row = store.getTask(taskId);
            if (row != null && row.get("result_content") instanceof String prev && !prev.isBlank()) {
                merged.putAll(JSON.readValue(prev, Map.class));
            }
        } catch (Exception ignore) {
            // 旧结果解析失败不阻断结算
        }
        merged.put("download", true);
        merged.put("phase", ok ? "completed" : "failed");
        merged.put("tcFaultCode", msg.getTcFaultCode());
        if (msg.getTcFaultString() != null && !msg.getTcFaultString().isBlank()) {
            merged.put("tcFaultString", msg.getTcFaultString());
        }
        if (msg.getStartValue() != null) {
            merged.put("transferStartTime", msg.getStartValue());
        }
        if (msg.getEndValue() != null) {
            merged.put("transferCompleteTime", msg.getEndValue());
        }
        return toJson(merged);
    }

    /** 取下一条要发的 RPC */
    private RpcRequest nextRpc(CwmpSession s) {
        // 有 RPC 在飞时不取下一条（等它的响应），否则会话内会叠发两个未应答的 RPC
        if (s.getPending() != null) {
            return null;
        }
        while (true) {
            if (s.getCurrent() == null) {
                if (s.getQueue().isEmpty()) {
                    loadQueuedTasks(s);
                }
                if (s.getQueue().isEmpty()) {
                    return null;
                }
                s.setCurrent(s.getQueue().poll());
            }
            TaskRun cur = s.getCurrent();
            if (cur.finished()) {
                if (!cur.isCompleted()) {
                    completeTask(s, cur, Map.of());
                }
                s.setCurrent(null);
                continue;
            }
            if (s.getRpcCount() >= props.getMaxRpcCount()) {
                store.markTaskResume(cur.getTaskId());
                store.updateTask(cur.getTaskId(), "queued", null,
                        "会话 RPC 次数超限(" + props.getMaxRpcCount() + ")，待续跑", null);
                lifecycle.rpcIdle(s.getSn(), cur.getTaskId());
                s.setCurrent(null);
                delayedResumeKicks.put(s.getSn(), System.currentTimeMillis() + RESUME_KICK_DELAY_MS);
                // 立即收尾会话：预算耗尽的会话若还留在 registry 里，
                // enqueueOrWake 会继续把新任务塞进这个"活着但发不出 RPC"的会话，
                // redispatchStaleQueued 又因"有活会话"跳过兜底 → 任务无限排队。
                // 收尾后设备下次 Inform 会开新会话，queued 任务自动装载续跑。
                endSession(s, "会话 RPC 次数超限(" + props.getMaxRpcCount() + ")，让设备重 Inform 续跑");
                Logs.warn(Logs.Module.CPE_OFFLINE, "会话 RPC 预算耗尽，已结束会话等快速反踢续跑",
                        "sn", s.getSn(), "任务", cur.getTaskId(), "RPC数", s.getRpcCount());
                return null;
            }
            TaskRun.RpcStep step = cur.poll();
            RpcRequest req = step.request();
            req.setId(s.getSessionId() + "-" + s.getRpcCount());
            s.setPending(req);
            s.setPendingDispatchAt(System.currentTimeMillis());
            s.setPendingPurpose(step.purpose());
            s.setRpcCount(s.getRpcCount() + 1);
            store.updateTask(cur.getTaskId(), "running", null,
                    "进度 " + cur.getSentSteps() + "/" + (cur.getSentSteps() + cur.getSteps().size()), null);
            lifecycle.rpcRunning(s.getSn(), cur.getTaskId());
            return req;
        }
    }

    /** SPV 任务期望值表 */
    @SuppressWarnings("unchecked")
    private Map<String, String> spvExpected(Map<String, Object> params) {
        Map<String, String> out = new LinkedHashMap<>();
        Object values = params.get("values");
        if (values instanceof Map<?, ?> m) {
            ((Map<Object, Object>) m).forEach((k, v) ->
                    out.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
        }
        Object items = params.get("items");
        if (items instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> it && it.get("name") != null) {
                    out.put(String.valueOf(it.get("name")),
                            it.get("value") == null ? "" : String.valueOf(it.get("value")));
                }
            }
        }
        return out;
    }

    private void loadQueuedTasks(CwmpSession s) {
        String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
        // 会话内去重：enqueueOrWake 直接入队的任务 DB 状态仍是 queued，
        // 不加去重会把同一任务重复 build 进队列，导致重复下发
        java.util.Set<Long> inSession = new java.util.HashSet<>();
        TaskRun current = s.getCurrent();
        if (current != null) {
            inSession.add(current.getTaskId());
        }
        for (TaskRun r : s.getQueue()) {
            inSession.add(r.getTaskId());
        }
        int loaded = 0;
        for (Map<String, Object> row : store.loadQueuedTasks(s.getSn())) {
            long id = row.get("id") instanceof Number n ? n.longValue() : 0;
            if (id > 0 && inSession.contains(id)) {
                continue;
            }
            try {
                s.getQueue().add(planner.build(row, s.getData(), root, s.getModelParams(),
                        modelProfileService.badParamsOf(s.getSn())));
                inSession.add(id);
                loaded++;
            } catch (Exception e) {
                store.updateTask(id, "fail", "0", "任务组装失败: " + e.getMessage(), null);
                Logs.error(Logs.Module.CPE_PUSH, "任务组装失败", e, "sn", s.getSn(), "任务", id);
            }
        }
        if (loaded > 0) {
            Logs.info(Logs.Module.CPE_PUSH, "会话装载排队任务", "sn", s.getSn(), "装载数", loaded);
        }
    }

    /** 任务收口：结果写 cpe_task；能力探测在这里做实测/申报比对 */
    private void completeTask(CwmpSession s, TaskRun cur, Map<String, Object> extra) {
        if (cur.isCompleted()) {
            return;
        }
        cur.markCompleted();
        Map<String, Object> result = new LinkedHashMap<>(extra);
        if (TaskPlanner.TYPE_ADAPT_PROBE.equals(cur.getType())) {
            String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
            Map<String, Object> detected = capabilityDetector.detect(s.getData(), root);
            Map<String, Object> check = capabilityDetector.check(cur.getParams(), detected, s.getData(), root);
            result.putAll(check);
            result.put("collectStatus", s.getData().all().isEmpty() ? "empty" : "success");
            result.put("rootNode", root);
        } else if (TaskPlanner.TYPE_REFRESH_BIZ.equals(cur.getType())) {
            result.put("collectStatus", s.getData().all().isEmpty() ? "empty" : "success");
        } else if (TaskPlanner.TYPE_GPV.equals(cur.getType())) {
            // 删后确认（DeleteObject 后的 NumberOfEntries 回读）：明确回报非 0 → 删除没干净，
            // 判 fail（设备没回报/叶子不存在则视为无法确认，按成功放行，与 9005 容错口径一致）
            if (Boolean.TRUE.equals(cur.getParams().get("deleteVerify"))) {
                String leftover = deleteVerifyLeftover(s, cur);
                if (leftover != null) {
                    store.updateTask(cur.getTaskId(), "fail", "deleteVerify",
                            "删后确认失败，仍有实例残留: " + leftover, null);
                    lifecycle.rpcIdle(s.getSn(), cur.getTaskId());
                    taskWaitRegistry.signalDone(cur.getTaskId());
                    Logs.warn(Logs.Module.CPE_PUSH, "删后确认失败：条目未归零", "sn", s.getSn(),
                            "任务", cur.getTaskId(), "残留", leftover);
                    return;
                }
                result.put("deleteVerified", true);
            }
            result.put("collectStatus", s.getData().all().isEmpty() ? "empty" : "success");
            // 回读的参数值写进任务结果（原先只写 collectStatus，采集值全部丢失）
            Object vals = cur.getCollected().get("values");
            if (vals instanceof Map<?, ?> m && !m.isEmpty()) {
                result.put("values", m);
                result.put("count", m.size());
            }
        } else if (TaskPlanner.TYPE_GPN.equals(cur.getType())) {
            result.put("collectStatus", s.getData().all().isEmpty() ? "empty" : "success");
            Object items = cur.getCollected().get("items");
            if (items instanceof List<?> l && !l.isEmpty()) {
                result.put("items", l);
                result.put("count", l.size());
            }
        } else if (TaskPlanner.TYPE_SPV.equals(cur.getType())) {
            Map<String, Object> collected = new LinkedHashMap<>(cur.getCollected());
            collected.remove("verifyExpected");
            result.putAll(collected);
            Map<?, ?> dev = (Map<?, ?>) collected.get("readbackDeviations");
            result.put("readback", dev == null ? "skipped" : dev.isEmpty() ? "done" : "deviation");
        }
        store.updateTask(cur.getTaskId(), "success", null, null, toJson(result));
        lifecycle.rpcIdle(s.getSn(), cur.getTaskId());
        taskWaitRegistry.signalDone(cur.getTaskId());
    }

    /** 参数值等价比较：trim + 忽略大小写 + boolean/数字形态互通（true↔1、false↔0） */
    private static boolean sameParamValue(String expected, String actual) {
        if (expected.equals(actual) || expected.trim().equalsIgnoreCase(actual.trim())) {
            return true;
        }
        String e = expected.trim().toLowerCase();
        String a = actual.trim().toLowerCase();
        if (("1".equals(e) || "true".equals(e)) && ("1".equals(a) || "true".equals(a))) {
            return true;
        }
        return ("0".equals(e) || "false".equals(e)) && ("0".equals(a) || "false".equals(a));
    }

    /** 删后确认：统计仍非 0 的 NumberOfEntries（设备没回报的不算残留），全归零返回 null */
    private String deleteVerifyLeftover(CwmpSession s, TaskRun cur) {
        Object namesObj = cur.getParams().get("names");
        if (!(namesObj instanceof List<?> names) || names.isEmpty()) {
            return null;
        }
        StringBuilder left = new StringBuilder();
        for (Object o : names) {
            String name = String.valueOf(o);
            if (!name.endsWith("NumberOfEntries")) {
                continue;
            }
            String val = s.getData().value(name);
            if (val == null || val.isBlank() || "0".equals(val.trim())) {
                continue;
            }
            left.append(name).append('=').append(val.trim()).append(' ');
        }
        return left.isEmpty() ? null : left.toString().trim();
    }

    /** 会话收尾（幂等） */
    private void endSession(CwmpSession s, String reason) {
        if (s.isEnded()) {
            return;
        }
        s.setEnded(true);
        try {
            TaskRun cur = s.getCurrent();
            if (cur != null && !cur.finished() && !cur.isCompleted()) {
                if (TaskPlanner.WRITE_TYPES.contains(cur.getType())) {
                    store.updateTask(cur.getTaskId(), "fail", "interrupted",
                            "会话中断(" + reason + ")。写操作类不自动重发——设备可能已实际执行，请确认设备状态后重新下发",
                            null);
                    lifecycle.rpcIdle(s.getSn(), cur.getTaskId());
                    taskWaitRegistry.signalDone(cur.getTaskId());
                    if (cur.getParams().get(InitProvisionService.PARAM_FLAG) != null) {
                        initProvisionService.retryLater(s.getSn());
                    }
                    Logs.warn(Logs.Module.CPE_OFFLINE, "写操作任务随会话中断判失败", "sn", s.getSn(),
                            "任务", cur.getTaskId(), "类型", cur.getType(), "原因", reason);
                } else {
                    store.markTaskResume(cur.getTaskId());
                    store.updateTask(cur.getTaskId(), "queued", null, "会话中断(" + reason + ")，待续跑", null);
                    delayedResumeKicks.put(s.getSn(), System.currentTimeMillis() + RESUME_KICK_DELAY_MS);
                }
            }
            store.saveDeviceParams(s.getSn(), s.getData().all(), s.getData().dirtyPaths(),
                    s.getData().isFullSync(), s.getData().tombstones());
            if (modelProfileService.detectIspFromPaths(s.getSn(), s.getData().all().keySet()) == null) {
                modelProfileService.detectIspAfterSession(s.getSn());
            }
            refreshSnapshot(s);
        } catch (Exception e) {
            Logs.error(Logs.Module.CPE_OFFLINE, "会话收尾异常（会话已终止，残留任务由兜底回队）", e,
                    "sn", s.getSn(), "原因", reason);
        } finally {
            registry.remove(s);
            lifecycle.remove(s.getSn(), s.getSessionId());
        }
        Logs.info(Logs.Module.CPE_OFFLINE, "会话结束", "sn", s.getSn(), "原因", reason,
                "RPC数", s.getRpcCount(), "参数数", s.getData().all().size());
    }

    /** 会话收尾时刷新业务快照 */
    private void refreshSnapshot(CwmpSession s) {
        if (s.getData().all().isEmpty()) {
            return;
        }
        try {
            String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
            Map<String, Object> device = infoCache.get(s.getSn());
            if (device == null) {
                device = store.findDevice(s.getSn());
                infoCache.put(s.getSn(), device);
            }
            Map<String, Object> snap = snapshotService.snapshot(device, s.getData(), root, "success", null);
            String json = snapshotService.toJson(snap);
            if (json == null) {
                return;
            }
            if (json.equals(store.findSnapshot(s.getSn()))) {
                return;
            }
            store.saveSnapshot(s.getSn(), json);
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "业务快照刷新失败", "sn", s.getSn(), "原因", e.toString());
        }
    }

    /** 定时巡检兜底 */
    @Scheduled(fixedDelay = 10_000)
    public void sweep() {
        long defaultTimeout = props.getSessionTimeoutSeconds() * 1000L;
        long collectTimeoutMs = props.getCollectTimeoutSeconds() * 1000L;
        for (CwmpSession s : List.copyOf(registry.allBySn().values())) {
            long timeout = s.effectiveTimeout(defaultTimeout);
            if (!s.expired(timeout)) {
                // 活会话但在飞 RPC 长时间无回执 → 终结会话走统一收口（写类判 fail、其余回队续跑），
                // 否则半死设备（TCP 通但 RPC 不回）的任务会一直挂着
                if (s.getPending() != null && s.getCurrent() != null && s.getPendingDispatchAt() > 0
                        && System.currentTimeMillis() - s.getPendingDispatchAt() > collectTimeoutMs) {
                    try {
                        locked(s.getSn(), () -> {
                            CwmpSession cur = registry.bySn(s.getSn());
                            if (cur == s && cur.getPending() != null && cur.getPendingDispatchAt() > 0
                                    && System.currentTimeMillis() - cur.getPendingDispatchAt() > collectTimeoutMs) {
                                endSession(cur, "在飞 RPC 超过 collect-timeout(" + props.getCollectTimeoutSeconds()
                                        + "s) 未收到设备回执");
                            }
                            return null;
                        });
                    } catch (Exception e) {
                        Logs.error(Logs.Module.CPE_OFFLINE, "在飞 RPC 看门狗收尾异常", e, "sn", s.getSn());
                    }
                }
                continue;
            }
            try {
                locked(s.getSn(), () -> {
                    CwmpSession cur = registry.bySn(s.getSn());
                    if (cur == s && cur.expired(cur.effectiveTimeout(defaultTimeout))) {
                        endSession(cur, "会话空闲超时");
                    }
                    return null;
                });
            } catch (Exception e) {
                Logs.error(Logs.Module.CPE_OFFLINE, "会话超时收尾异常", e, "sn", s.getSn());
            }
        }
        try {
            store.failStaleRunningTasks(props.getCollectTimeoutSeconds() * 1000L + 120_000L,
                    registry.runningTaskIds());
        } catch (Exception e) {
            Logs.error(Logs.Module.CPE_OFFLINE, "卡死任务回队异常", e);
        }
        try {
            store.markOfflineStale(System.currentTimeMillis() - OFFLINE_AFTER_MS);
        } catch (Exception e) {
            Logs.error(Logs.Module.CPE_OFFLINE, "离线标记异常", e);
        }
        registry.sweepExpiredKicks();
        if (!delayedResumeKicks.isEmpty()) {
            long now = System.currentTimeMillis();
            for (Map.Entry<String, Long> e : delayedResumeKicks.entrySet()) {
                if (e.getValue() <= now && delayedResumeKicks.remove(e.getKey(), e.getValue())) {
                    try {
                        connectionRequestService.wakeWithRetry(e.getKey(), resolveCrUrl(e.getKey()), null, null);
                    } catch (Exception ex) {
                        Logs.warn(Logs.Module.CPE_OFFLINE, "延迟反踢异常", "sn", e.getKey(), "原因", ex.getMessage());
                    }
                }
            }
        }
        try {
            redispatchStaleQueued();
        } catch (Exception e) {
            Logs.error(Logs.Module.CPE_PUSH, "排队任务兜底重派发异常", e);
        }
    }

    /** 周期清理已终态的系统内部任务（防 cpe_task 无限膨胀） */
    @Scheduled(fixedDelay = 300_000, initialDelay = 60_000)
    public void cleanupOldSystemTasks() {
        try {
            int deleted = store.cleanupOldSystemTasks(600_000L);
            if (deleted > 0) {
                Logs.debug(Logs.Module.CPE, "已清理过期系统内部任务", "条数", deleted);
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE, "清理过期系统任务异常", "原因", e.getMessage());
        }
    }

    /**
     * 兜底重派发：排队超过 STALE_QUEUED_MS 仍无人派发的任务周期性重派发。
     * 堵住"离线任务只派发一次：CR 重试链放弃/无 CR 地址后任务永远 queued"的漏洞。
     * 有活会话的设备跳过——会话内 nextRpc 会自动装载 queued 任务。
     */
    private void redispatchStaleQueued() {
        long now = System.currentTimeMillis();
        long createdBefore = now - STALE_QUEUED_MS;
        for (Map<String, Object> row : store.findStaleQueuedTasks(createdBefore, 50)) {
            String sn = String.valueOf(row.get("sn"));
            long taskId = row.get("task_id") instanceof Number n ? n.longValue() : 0;
            if (sn.isBlank() || "null".equals(sn) || taskId <= 0) {
                continue;
            }
            Long last = lastQueuedRedispatch.get(sn);
            if (last != null && now - last < REDISPATCH_INTERVAL_MS) {
                continue;
            }
            lastQueuedRedispatch.put(sn, now);
            CwmpSession live = registry.bySn(sn);
            if (live != null && !live.isEnded()) {
                // 设备有活会话：直接把 queued 任务装载进该会话（幂等去重），不再打 CR。
                // 同一 IP/端口多台设备时 CR 可能唤醒错设备（串台），反踢只会无限刷屏且永远唤不醒目标
                try {
                    locked(sn, () -> {
                        CwmpSession cur = registry.bySn(sn);
                        if (cur != null && !cur.isEnded()) {
                            loadQueuedTasks(cur);
                        }
                        return null;
                    });
                    deliveryWaiter.signal(sn);
                    Logs.info(Logs.Module.CPE_PUSH, "兜底重派发：直接装载进活会话并唤醒挂起跳（跳过 CR 反踢）",
                            "sn", sn, "任务", taskId);
                } catch (Exception e) {
                    Logs.warn(Logs.Module.CPE_PUSH, "兜底装载进活会话失败", "sn", sn, "原因", e.getMessage());
                }
                continue;
            }
            try {
                taskDispatcher.wakeNow(sn, taskId);
                Logs.info(Logs.Module.CPE_PUSH, "兜底重派发长时间排队任务", "sn", sn, "任务", taskId,
                        "排队任务数", row.get("task_cnt"));
            } catch (Exception e) {
                Logs.warn(Logs.Module.CPE_PUSH, "兜底重派发失败", "sn", sn, "任务", taskId, "原因", e.getMessage());
            }
        }
        lastQueuedRedispatch.entrySet().removeIf(e -> now - e.getValue() > REDISPATCH_INTERVAL_MS * 2);
    }

    /** 反踢用的 CR URL */
    private String resolveCrUrl(String sn) {
        Map<String, Object> row = infoCache.get(sn);
        if (row == null || row.get("connection_request_url") == null) {
            row = store.findDevice(sn);
        }
        Object url = row == null ? null : row.get("connection_request_url");
        return url == null ? null : String.valueOf(url);
    }

    /** Redis 会话 TTL 过期回调入口 */
    public void endSessionBySn(String sn, String reason) {
        CwmpSession s = registry.bySn(sn);
        if (s == null) {
            return;
        }
        locked(sn, () -> {
            CwmpSession cur = registry.bySn(sn);
            if (cur == s && cur.expired(cur.effectiveTimeout(props.getSessionTimeoutSeconds() * 1000L))) {
                endSession(cur, reason);
            }
            return null;
        });
    }

    public CwmpSession findSessionBySn(String sn) {
        return registry.bySn(sn);
    }

    /** 从活跃会话队列里摘掉指定类型的排队任务（保存模板后清残留 AdaptProbe 用） */
    public void evictQueuedTasks(String sn, String type) {
        if (sn == null || type == null) {
            return;
        }
        locked(sn, () -> {
            CwmpSession s = registry.bySn(sn);
            if (s != null && !s.isEnded()) {
                s.getQueue().removeIf(r -> r.getTaskId() > 0 && type.equals(r.getType()));
            }
            return null;
        });
    }

    /** REST 建任务入队用的 per-SN 锁 */
    public ReentrantLock lockFor(String sn) {
        return registry.lockFor(sn);
    }

    private String sessionRpcId(CwmpSession s) {
        return s.getSessionId() + "-0";
    }

    private String pathOf(String objectPath, long instance) {
        if (objectPath == null) {
            return "";
        }
        return objectPath + instance + ".";
    }

    private String toJson(Object o) {
        try {
            return JSON.writeValueAsString(o == null ? Map.of() : o);
        } catch (Exception e) {
            return "{}";
        }
    }
}
