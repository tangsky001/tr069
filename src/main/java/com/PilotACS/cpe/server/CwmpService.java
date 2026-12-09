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
import com.PilotACS.cpe.service.TaskWaitRegistry;
import com.PilotACS.cpe.session.CwmpSession;
import com.PilotACS.cpe.session.SessionRegistry;
import com.PilotACS.cpe.soap.SoapBuilder;
import com.PilotACS.cpe.soap.SoapParser;
import com.PilotACS.cpe.store.CpeStore;
import com.PilotACS.common.log.Logs;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** CWMP 会话核心：三态状态机 + Inform 处理 + RPC 单飞循环。 */
@Service
@RequiredArgsConstructor
public class CwmpService {

    private final ConnectionRequestService connectionRequestService;
    private final SnRateLimiter rateLimiter;
    private final RedisSessionLifecycle lifecycle;
    private final DeviceInfoCache infoCache;
    private final TaskDispatcher taskDispatcher;
    private final TaskWaitRegistry waitRegistry;
    private final ApplicationEventPublisher eventPublisher;

    /** 一次 HTTP 交互的输出 */
    public record Reply(int httpStatus, String body, String newSessionId) {
        public static Reply empty(int status) {
            return new Reply(status, null, null);
        }
    }

    private static final Reply AWAIT_PIGGYBACK = new Reply(-1, null, null);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long OFFLINE_AFTER_MS = 15 * 60 * 1000L;
    private static final Pattern TASK_KEY = Pattern.compile("^task-(\\d+)$");
    private static final Pattern SAFE_SN = Pattern.compile("[A-Za-z0-9_.:-]{1,64}");
    private static final long RESUME_KICK_DELAY_MS = 15_000L;
    private static final long RESUME_KICK_SHORT_MS = 3_000L;
    private static final long PIGGYBACK_WAIT_MS = 1_200L;
    /** AdaptProbe / RefreshBusiness 最大跨会话续跑次数（防止异常设备触发无限排队循环） */
    private static final int MAX_COLLECT_RESUMES = 2;
    /** 终态 SQLite 落盘失败时的有界重试队列容量与最大重试次数 */
    private static final int MAX_PENDING_FLUSHES = 512;
    private static final int MAX_FLUSH_RETRIES = 5;
    private static final long IP_FALLBACK_WRITE_WARN_INTERVAL_MS = 60_000L;

    private record PendingFlush(Map<String, CpeParam> all, Set<String> dirty, boolean fullSync,
                                Set<String> tombstones, int attempts) {
    }

    private final Map<String, Long> delayedResumeKicks = new ConcurrentHashMap<>();
    private final Map<String, PendingFlush> pendingFlushRetries = new ConcurrentHashMap<>();
    private final Map<String, Long> ipFallbackWriteWarnAt = new ConcurrentHashMap<>();

    private final CpeProperties props;
    private final SessionRegistry registry;
    private final CpeStore store;
    private final TaskPlanner planner;
    private final CapabilityDetector capabilityDetector;
    private final ModelProfileService modelProfileService;
    private final InitProvisionService initProvisionService;
    private final BusinessSnapshotService snapshotService;

    /** 处理 CPE 的一次 POST（body 为空表示空 POST） */
    public Reply processRequest(String body, String cookieSessionId, String remoteAddr) {
        return processRequest(body, cookieSessionId, remoteAddr, null);
    }

    /** 处理 CPE 的一次 POST（携带设备本次访问的 ACS URL，用于首次上报自动下发 ManagementServer.URL） */
    public Reply processRequest(String body, String cookieSessionId, String remoteAddr, String requestAcsUrl) {
        SoapMessage msg;
        try {
            msg = SoapParser.parse(body);
        } catch (SoapParser.SoapException e) {
            Logs.warn(Logs.Module.CPE_ONLINE, "SOAP 报文解析失败", "原因", e.getMessage());
            return Reply.empty(400);
        }

        CwmpSession known = registry.bySessionId(cookieSessionId);
        CwmpSession fallback = known == null && !"Inform".equals(msg.getName())
                ? registry.byRemoteAddr(remoteAddr) : null;
        boolean sessionBound = known != null || fallback != null;
        if (!sessionBound) {
            String limitId = limitId(msg, remoteAddr);
            if (!rateLimiter.tryAcquire(limitId)) {
                Logs.warn(Logs.Module.CPE_ONLINE, "报文限流丢弃（回 204 空响应）", "地址", remoteAddr,
                        "主体", limitId, "报文", msg.getName() == null ? "空POST" : msg.getName());
                return Reply.empty(204);
            }
        }
        if (known != null) {
            return dispatchWithPiggyback(known, msg, remoteAddr, requestAcsUrl, false);
        }
        if (msg.getName() == null) {
            if (fallback != null && fallback.getState() != CwmpSession.STATE_CREATED) {
                Logs.info(Logs.Module.CPE_ONLINE, "设备不带 Cookie，按来源地址找回会话", "sn", fallback.getSn(),
                        "地址", remoteAddr);
                return dispatchWithPiggyback(fallback, msg, remoteAddr, requestAcsUrl, true);
            }
            Logs.debug(Logs.Module.CPE_ONLINE, "无会话空 POST，回 204 空响应结束会话", "地址", remoteAddr);
            return Reply.empty(204);
        }
        if (!"Inform".equals(msg.getName())) {
            if (fallback != null && fallback.getState() != CwmpSession.STATE_CREATED) {
                Logs.info(Logs.Module.CPE_ONLINE, "设备不带 Cookie，按来源地址找回会话", "sn", fallback.getSn(),
                        "地址", remoteAddr, "报文", msg.getName());
                return dispatchWithPiggyback(fallback, msg, remoteAddr, requestAcsUrl, true);
            }
            return Reply.empty(204);
        }
        if (!validSn(msg.getSerialNumber())) {
            return new Reply(400, SoapBuilder.acsFault(8000, "Invalid device id", msg.getCwmpNamespace()), null);
        }
        Reply reply = locked(msg.getSerialNumber(), () -> handleNewInform(msg.getSerialNumber(), msg, remoteAddr, requestAcsUrl));
        if (reply.httpStatus() == 200) {
            publishInformEvent(msg.getSerialNumber());
        }
        return reply;
    }

    private void publishInformEvent(String sn) {
        if (sn == null || sn.isBlank()) {
            return;
        }
        CwmpSession cur = registry.bySn(sn);
        boolean factoryReset = cur != null && cur.isGenuineFactoryReset();
        boolean deviceReboot = cur != null && cur.isGenuineDeviceReboot();
        eventPublisher.publishEvent(new TaskWaitRegistry.DeviceInformEvent(sn, factoryReset, deviceReboot));
    }

    /** 执行已知会话交互；若设备处于多步编排期且队列暂空，锁外短暂等待下一步入队再决定捎带或回 204 */
    private Reply dispatchWithPiggyback(CwmpSession s, SoapMessage msg, String remoteAddr,
                                        String requestAcsUrl, boolean ipFallback) {
        String prevSn = s.getSn();
        Reply reply = locked(prevSn, () -> handleKnown(s, msg, remoteAddr, requestAcsUrl, !ipFallback, ipFallback));
        if (reply == AWAIT_PIGGYBACK) {
            long waitMs = props == null ? PIGGYBACK_WAIT_MS : Math.max(0L, props.getPiggybackWaitMs());
            try {
                if (waitMs > 0) {
                    s.awaitWork(waitMs, () -> waitRegistry.isOrchestrating(prevSn));
                }
            } finally {
                reply = locked(prevSn, () -> resumeAfterPiggybackWait(s));
            }
        }
        if ("Inform".equals(msg.getName()) && reply.httpStatus() == 200
                && msg.getSerialNumber() != null && !msg.getSerialNumber().isBlank()) {
            publishInformEvent(msg.getSerialNumber());
        }
        return reply;
    }

    private Reply resumeAfterPiggybackWait(CwmpSession s) {
        s.setAwaitingPiggyback(false);
        if (!registry.isCurrent(s) || s.isEnded()) {
            return Reply.empty(204);
        }
        if (s.getPending() != null) {
            return Reply.empty(204);
        }
        String endReason = s.getState() == CwmpSession.STATE_INFORMED ? "无待执行任务" : "任务执行完毕";
        Reply reply = dispatchNextRpc(s, false, endReason);
        if (reply.httpStatus() == 200 && !s.isEnded()) {
            lifecycle.renew(s);
        }
        return reply;
    }

    /** 取下一条可执行 RPC 并安全构建 SOAP 报文；若构建异常则标记当前任务失败并继续拉下一条，彻底杜绝毒任务循环 */
    private Reply dispatchNextRpc(CwmpSession s, boolean allowPiggybackWait, String endReason) {
        return dispatchNextRpc(s, allowPiggybackWait, endReason, false);
    }

    private Reply dispatchNextRpc(CwmpSession s, boolean allowPiggybackWait, String endReason, boolean ipFallback) {
        while (true) {
            RpcRequest next = nextRpc(s, !ipFallback);
            if (next == null) {
                if (ipFallback) {
                    return Reply.empty(204);
                }
                if (allowPiggybackWait && !s.isAwaitingPiggyback() && waitRegistry.isOrchestrating(s.getSn())) {
                    s.setAwaitingPiggyback(true);
                    return AWAIT_PIGGYBACK;
                }
                if (s.isAwaitingPiggyback()) {
                    return Reply.empty(204);
                }
                endSession(s, endReason);
                return Reply.empty(204);
            }
            String xml = tryBuildRpcXml(s, next);
            if (xml != null) {
                s.setState(CwmpSession.STATE_RPC_RUNNING);
                return new Reply(200, xml, null);
            }
        }
    }

    private String tryBuildRpcXml(CwmpSession s, RpcRequest req) {
        try {
            return SoapBuilder.request(req, s.getCwmpNamespace());
        } catch (Exception e) {
            TaskRun cur = s.getCurrent();
            s.setPending(null);
            if (cur != null) {
                try {
                    if (cur.getTaskId() > 0) {
                        store.updateTask(cur.getTaskId(), "fail", "0", "RPC 报文构建失败: " + e.getMessage(), null);
                    } else if (TaskPlanner.TYPE_ADAPT_PROBE.equals(cur.getType())) {
                        modelProfileService.markAutoProbeIncomplete(s.getSn());
                    }
                } finally {
                    if (cur.getTaskId() > 0) {
                        lifecycle.rpcIdle(s, cur.getTaskId());
                        waitRegistry.signalDone(cur.getTaskId());
                    }
                    cur.markCompleted();
                    s.setCurrent(null);
                }
                Logs.error(Logs.Module.CPE_PUSH, "RPC 报文构建失败，任务判失败", e, "sn", s.getSn(), "任务", cur.getTaskId());
            }
            return null;
        }
    }

    private static boolean validSn(String sn) {
        return sn != null && SAFE_SN.matcher(sn).matches();
    }

    /** 限流主体：有合法 SN 按 SN，否则按来源 IP */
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

    /** 有界等待，避免单个慢设备阻塞定时巡检。 */
    private void tryLocked(String sn, long timeoutMs, Runnable action) {
        try (var lock = registry.tryLockFor(sn, timeoutMs, TimeUnit.MILLISECONDS)) {
            if (lock != null) {
                action.run();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** per-SN 串行处理锁 */
    private <T> T locked(String sn, Supplier<T> action) {
        try (var lock = registry.lockFor(sn)) {
            return action.get();
        }
    }

    /** 既有会话处理 */
    private Reply handleKnown(CwmpSession s, SoapMessage msg, String remoteAddr,
                              String requestAcsUrl, boolean allowPiggybackWait, boolean ipFallback) {
        if (msg.getCwmpNamespace() != null && !msg.getCwmpNamespace().isBlank()) {
            s.setCwmpNamespace(msg.getCwmpNamespace());
        }
        if (!registry.isCurrent(s)) {
            if (isTransferComplete(msg)) {
                handleTransferComplete(s, msg);
                return new Reply(200, tcResponse(msg,
                        msg.getId() == null || msg.getId().isBlank() ? "acs-tc" : msg.getId(),
                        s.getCwmpNamespace()), null);
            }
            if ("Inform".equals(msg.getName())) {
                if (!validSn(msg.getSerialNumber())) {
                    return new Reply(400, SoapBuilder.acsFault(8000, "Invalid device id", s.getCwmpNamespace()), null);
                }
                return newInformNestedSafe(s.getSn(), msg.getSerialNumber(), msg, remoteAddr, requestAcsUrl);
            }
            if (msg.getName() == null) {
                Logs.debug(Logs.Module.CPE_ONLINE, "空 POST 命中已收尾会话，回 204 空响应结束", "sn", s.getSn());
                return Reply.empty(204);
            }
            return new Reply(400, SoapBuilder.acsFault(8000, "Session no longer valid", s.getCwmpNamespace()), null);
        }
        if ("Inform".equals(msg.getName())) {
            if (!validSn(msg.getSerialNumber())) {
                return new Reply(400, SoapBuilder.acsFault(8000, "Invalid device id", s.getCwmpNamespace()), null);
            }
            if (!msg.getSerialNumber().equals(s.getSn())) {
                Logs.warn(Logs.Module.CPE_ONLINE, "Cookie 与报文 SN 不匹配，按报文 SN 重建会话",
                        "会话SN", s.getSn(), "报文SN", msg.getSerialNumber());
            }
            return newInformNestedSafe(s.getSn(), msg.getSerialNumber(), msg, remoteAddr, requestAcsUrl);
        }
        s.touch();
        applyHeaderTimeout(s, msg);
        Reply reply = switch (s.getState()) {
            case CwmpSession.STATE_CREATED -> onCreated(s, msg);
            case CwmpSession.STATE_INFORMED -> onInformed(s, msg, allowPiggybackWait, ipFallback);
            default -> onRpcRunning(s, msg, allowPiggybackWait, ipFallback);
        };
        if (reply == AWAIT_PIGGYBACK || (reply.httpStatus() == 200 && !s.isEnded())) {
            lifecycle.renew(s);
        }
        return reply;
    }

    /** 嵌套处理另一 SN 的新 Inform（tryLock 防死锁） */
    private Reply newInformNestedSafe(String currentSn, String newSn, SoapMessage msg,
                                      String remoteAddr, String requestAcsUrl) {
        if (newSn.equals(currentSn)) {
            return handleNewInform(newSn, msg, remoteAddr, requestAcsUrl);
        }
        try (var lock = registry.tryLockFor(newSn, 3, TimeUnit.SECONDS)) {
            if (lock != null) {
                return handleNewInform(newSn, msg, remoteAddr, requestAcsUrl);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Logs.warn(Logs.Module.CPE_ONLINE, "跨 SN Inform 锁竞争，回 400 让设备重发", "持锁SN", currentSn, "报文SN", newSn);
        return new Reply(400, SoapBuilder.acsFault(8000, "Session conflict, resend Inform", msg.getCwmpNamespace()), null);
    }

    /** 新 Inform 建会话（顶替旧会话） */
    private Reply handleNewInform(String sn, SoapMessage msg, String remoteAddr, String requestAcsUrl) {
        SessionRegistry.Created created = registry.create(sn);
        CwmpSession session = created.session();
        if (created.superseded() != null) {
            endSession(created.superseded(), "设备重新 Inform，会话被新会话顶替");
        }
        session.setRemoteAddr(remoteAddr);
        session.setRequestAcsUrl(requestAcsUrl);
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
            return new Reply(400, SoapBuilder.acsFault(8000, "Inform required", s.getCwmpNamespace()), null);
        }
        try {
            handleInform(s, msg);
        } catch (Exception e) {
            Logs.error(Logs.Module.CPE_ONLINE, "Inform 处理失败，会话终止待设备重试", e, "sn", s.getSn());
            endSession(s, "Inform 处理异常");
            return Reply.empty(500);
        }
        s.setState(CwmpSession.STATE_INFORMED);
        return new Reply(200, SoapBuilder.informResponse(
                msg.getId() == null || msg.getId().isBlank() ? sessionRpcId(s) : msg.getId(),
                s.getCwmpNamespace()),
                s.getSessionId());
    }

    private void handleInform(CwmpSession s, SoapMessage msg) {
        if (msg.getCwmpNamespace() != null && !msg.getCwmpNamespace().isBlank()) {
            s.setCwmpNamespace(msg.getCwmpNamespace());
        }
        if (msg.getCwmpVersion() != null && !msg.getCwmpVersion().isBlank()) {
            s.setCwmpVersion(msg.getCwmpVersion());
        }
        s.setDeviceId(msg.getOui() + "-" + msg.getProductClass() + "-" + s.getSn());
        s.setManufacturer(msg.getManufacturer());
        s.setOui(msg.getOui());
        s.setProductClass(msg.getProductClass());
        s.setEvents(msg.getEvents());

        PendingFlush carried = drainPendingFlushBeforeInform(s.getSn());
        s.getData().loadAll(store.loadParams(s.getSn()));
        if (carried != null) {
            mergeCarriedFlush(s.getData(), carried);
        }
        // ParameterKey 由 ACS 的 SPV/AddObject/DeleteObject 写入 task-<id>，恢复出厂后设备清空为 ""：
        // 上次已知非空、本次上报为空 → 设备被本地复位，不能按 URL 回声处理
        boolean parameterKeyCleared = false;
        for (CpeParam p : msg.getParams()) {
            if (p.path() != null && p.path().endsWith("ManagementServer.ParameterKey")) {
                String prior = s.getData().value(p.path());
                parameterKeyCleared = prior != null && !prior.isBlank() && (p.value() == null || p.value().isBlank());
            }
            s.getData().putInform(p);
        }
        String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
        s.setConnectionRequestUrl(s.getData().value(root + "ManagementServer.ConnectionRequestURL"));
        s.setSoftwareVersion(s.getData().value(root + "DeviceInfo.SoftwareVersion"));
        s.setHardwareVersion(s.getData().value(root + "DeviceInfo.HardwareVersion"));

        delayedResumeKicks.remove(s.getSn());
        connectionRequestService.cancelKick(s.getSn());
        long now = System.currentTimeMillis();
        Long boot = null;
        Long bootstrap = null;
        Long periodic = null;
        Long valueChange = null;
        Long connReq = null;
        Long diag = null;
        boolean hasMReboot = false;
        for (String ev : msg.getEvents()) {
            if (ev.startsWith("1 BOOT")) {
                boot = now;
            } else if (ev.startsWith("0 BOOTSTRAP")) {
                bootstrap = now;
            } else if (ev.startsWith("2 PERIODIC")) {
                periodic = now;
            } else if (ev.startsWith("4 VALUE CHANGE")) {
                valueChange = now;
            } else if (ev.startsWith("6 CONNECTION REQUEST")) {
                connReq = now;
            } else if (ev.startsWith("8 DIAGNOSTICS COMPLETE")) {
                diag = now;
            } else if ("M Reboot".equalsIgnoreCase(ev.trim())) {
                hasMReboot = true;
            } else if (!ev.isBlank()) {
                Logs.debug(Logs.Module.CPE_ONLINE, "未特殊处理的事件码", "sn", s.getSn(), "事件", ev);
            }
        }
        boolean consumedSelfReboot = boot != null && initProvisionService.consumePendingSelfReboot(s.getSn());
        boolean selfReboot = hasMReboot || consumedSelfReboot;
        boolean genuineFactoryReset = false;
        if (bootstrap != null) {
            s.setBootstrap(true);
            boolean pendingReset = initProvisionService.isPendingFactoryReset(s.getSn());
            String targetUrl = initProvisionService.resolveTargetAcsUrl(s);
            boolean stickyPeriodicOnly = !pendingReset && boot == null && periodic != null;
            if (!pendingReset && !parameterKeyCleared && (stickyPeriodicOnly || initProvisionService.isSelfTriggeredBootstrap(
                    s.getSn(), targetUrl, boot != null, periodic != null, selfReboot))) {
                Logs.info(Logs.Module.CPE_ONLINE,
                        "检测到初始化下发后触发的 0 BOOTSTRAP 确认，保持已初始化状态（防重复下发循环）",
                        "sn", s.getSn(), "事件", msg.getEvents());
            } else {
                genuineFactoryReset = true;
                try {
                    initProvisionService.consumePendingFactoryReset(s.getSn());
                    store.clearInitProvisioned(s.getSn());
                    initProvisionService.resetForBootstrap(s.getSn());
                    modelProfileService.clearProbeState(s.getSn());
                    modelProfileService.clearBadParams(s.getSn());
                    modelProfileService.clearFullGpnUnsupported(s.getSn());
                    Logs.info(Logs.Module.CPE_ONLINE,
                            pendingReset ? "检测到恢复出厂后的 0 BOOTSTRAP，初始化参数将立即重新下发"
                                    : parameterKeyCleared ? "检测到 0 BOOTSTRAP 且 ParameterKey 已被清空（设备本地恢复出厂），初始化参数将重新下发"
                                    : "检测到 0 BOOTSTRAP，初始化参数将重新下发",
                            "sn", s.getSn());
                } catch (Exception e) {
                    Logs.warn(Logs.Module.CPE_ONLINE, "BOOTSTRAP 重置初始化标记失败", "sn", s.getSn(), "原因", e.toString());
                }
            }
        } else if (boot != null && initProvisionService.isPendingFactoryReset(s.getSn())) {
            genuineFactoryReset = true;
            s.setBootstrap(true);
            try {
                initProvisionService.consumePendingFactoryReset(s.getSn());
                store.clearInitProvisioned(s.getSn());
                initProvisionService.resetForBootstrap(s.getSn());
                modelProfileService.clearProbeState(s.getSn());
                modelProfileService.clearBadParams(s.getSn());
                modelProfileService.clearFullGpnUnsupported(s.getSn());
                Logs.info(Logs.Module.CPE_ONLINE, "检测到恢复出厂后的 1 BOOT，初始化参数将立即重新下发", "sn", s.getSn());
            } catch (Exception e) {
                Logs.warn(Logs.Module.CPE_ONLINE, "恢复出厂后 BOOT 重置初始化标记失败", "sn", s.getSn(), "原因", e.toString());
            }
        }
        s.setGenuineFactoryReset(genuineFactoryReset);
        s.setGenuineDeviceReboot(boot != null && !selfReboot && !genuineFactoryReset);
        // 只有设备带 6 CONNECTION REQUEST（或 BOOT/BOOTSTRAP）才消耗 CR 唤醒窗口，避免 2 PERIODIC 误归因并跳过业务刷新
        if (connReq != null) {
            registry.consumeKick(s.getSn());
            Logs.info(Logs.Module.CPE_ONLINE, "设备经 Connection Request 唤醒上报", "sn", s.getSn(),
                    "地址", s.getRemoteAddr());
        } else if (boot != null || bootstrap != null) {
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
        row.put("cwmp_version", s.getCwmpVersion());
        row.put("root_node", root);
        row.put("last_inform_ms", now);
        store.upsertDevice(row);
        store.markEvents(s.getSn(), boot, bootstrap, periodic, valueChange, connReq, diag);

        modelProfileService.attachModel(s);
        loadQueuedTasks(s);
        initProvisionService.provisionIfNeeded(s);
        boolean isConnReqWake = connReq != null;
        boolean queueOnlyInit = !s.getQueue().isEmpty()
                && s.getQueue().stream().allMatch(t -> Boolean.TRUE.equals(t.getParams().get(InitProvisionService.PARAM_FLAG)));
        // 恢复出厂/重启首次上线执行完 InitProvision 后，在同一会话内紧接着轻量刷新业务参数，
        // 避免前端停留在恢复出厂前的旧 WAN/WiFi/SIP 快照，必须手工点击刷新或苦等 5 分钟周期上报
        if ((s.getQueue().isEmpty() || queueOnlyInit) && !isConnReqWake && !waitRegistry.isOrchestrating(s.getSn())) {
            modelProfileService.refreshBizInSession(s);
        }
        infoCache.evict(s.getSn());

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

    private Reply onInformed(CwmpSession s, SoapMessage msg, boolean allowPiggybackWait, boolean ipFallback) {
        if (msg.isEmptyPost()) {
            if (msg.isNoMoreRequests()) {
                endSession(s, "设备声明无后续请求(NoMoreRequests)");
                return Reply.empty(204);
            }
            return dispatchNextRpc(s, allowPiggybackWait, "无待执行任务", ipFallback);
        }
        if (isTransferComplete(msg)) {
            handleTransferComplete(s, msg);
            return new Reply(200, tcResponse(msg,
                    msg.getId() == null || msg.getId().isBlank() ? sessionRpcId(s) : msg.getId(),
                    s.getCwmpNamespace()),
                    null);
        }
        if ("GetRPCMethods".equals(msg.getName())) {
            return new Reply(200, SoapBuilder.getRpcMethodsResponse(
                    msg.getId() == null ? sessionRpcId(s) : msg.getId(),
                    List.of("Inform", "GetRPCMethods", "TransferComplete"), s.getCwmpNamespace()), null);
        }
        return new Reply(200, SoapBuilder.acsFault(8000, "Method not supported: " + msg.getName(), s.getCwmpNamespace()),
                null);
    }

    private Reply onRpcRunning(CwmpSession s, SoapMessage msg, boolean allowPiggybackWait, boolean ipFallback) {
        if (isTransferComplete(msg)) {
            handleTransferComplete(s, msg);
            return new Reply(200, tcResponse(msg,
                    msg.getId() == null || msg.getId().isBlank() ? sessionRpcId(s) : msg.getId(),
                    s.getCwmpNamespace()),
                    null);
        }
        if ("GetRPCMethods".equals(msg.getName())) {
            return new Reply(200, SoapBuilder.getRpcMethodsResponse(
                    msg.getId() == null ? sessionRpcId(s) : msg.getId(),
                    List.of("Inform", "GetRPCMethods", "TransferComplete"), s.getCwmpNamespace()), null);
        }
        if (msg.isEmptyPost()) {
            RpcRequest inFlight = s.getPending();
            if (inFlight != null) {
                boolean readOnly = inFlight.getKind() == RpcRequest.Kind.GPN
                        || inFlight.getKind() == RpcRequest.Kind.GPV
                        || inFlight.getKind() == RpcRequest.Kind.GET_RPC_METHODS;
                if (readOnly && s.getEmptyPostRetries() < 1) {
                    s.setEmptyPostRetries(s.getEmptyPostRetries() + 1);
                    Logs.info(Logs.Module.CPE_ONLINE, "RPC在飞收到空POST，重发只读请求", "sn", s.getSn(),
                            "类型", inFlight.getKind());
                    String xml = tryBuildRpcXml(s, inFlight);
                    if (xml != null) {
                        return new Reply(200, xml, null);
                    }
                    endSession(s, "只读RPC重发构建失败");
                    return Reply.empty(204);
                }
                if (ipFallback) {
                    return Reply.empty(204);
                }
                endSession(s, "RPC执行中收到异常空POST");
                return Reply.empty(204);
            }
        } else {
            s.setEmptyPostRetries(0);
            RpcRequest before = s.getPending();
            applyResponse(s, msg, !ipFallback);
            if (before != null && s.getPending() == before) {
                if (!ipFallback) {
                    endSession(s, "收到与在飞RPC不匹配的响应("
                            + (msg.getName() == null ? "unknown" : msg.getName()) + ")");
                }
                return Reply.empty(204);
            }
        }
        if (s.isEnded()) {
            return Reply.empty(204);
        }
        if (msg.isNoMoreRequests()) {
            endSession(s, "设备声明无后续请求(NoMoreRequests)");
            return Reply.empty(204);
        }
        return dispatchNextRpc(s, allowPiggybackWait, "任务执行完毕", ipFallback);
    }

    /** 校验收到的 SOAP 报文是否为当前在飞 ACS RPC 的匹配响应，防止未请求 CPE RPC 误判在飞任务成功 */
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

    /** 应用 CPE 对在飞 RPC 的响应或 Fault */
    private void applyResponse(CwmpSession s, SoapMessage msg, boolean identityBound) {
        RpcRequest req = s.getPending();
        TaskRun cur = s.getCurrent();
        if (req == null || cur == null) {
            return;
        }
        String id = msg.getId();
        if ((id != null && !id.isBlank() && !id.equals(req.getCwmpId()))
                || ((id == null || id.isBlank()) && !identityBound)) {
            Logs.warn(Logs.Module.CPE_ONLINE, "回执 ID 或会话绑定不匹配，保留在飞 RPC", "sn", s.getSn(),
                    "期望ID", req.getCwmpId(), "收到ID", id);
            return;
        }
        if (msg.isFault()) {
            s.setPending(null);
            onTaskFault(s, cur, msg, req);
            return;
        }
        if (!matchesExpectedResponse(req.getKind(), msg.getName())) {
            Logs.warn(Logs.Module.CPE_ONLINE, "收到与当前在飞 RPC 不匹配的 CPE 报文，忽略不推进任务",
                    "sn", s.getSn(), "在飞类型", req.getKind(), "收到报文", msg.getName());
            return;
        }
        s.setPending(null);
        String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
        switch (req.getKind()) {
            case GPN -> {
                if (WanInventory.PURPOSE.equals(s.getPendingPurpose())) {
                    WanInventory.Result inventory = WanInventory.reconcile(s.getData(), req, msg.getResults());
                    if (!inventory.applied()) {
                        Logs.info(Logs.Module.CPE_PUSH, "WAN 实例清单核对不一致，保留缓存", "sn", s.getSn(),
                                "任务", cur.getTaskId(), "路径", req.getPath(), "原因", inventory.reason(),
                                "预期", req.getExpectedWanInstances(), "枚举", inventory.enumerated());
                    } else if (!inventory.removed().isEmpty()) {
                        Logs.info(Logs.Module.CPE_PUSH, "WAN 实例清单核对一致，清理失效缓存", "sn", s.getSn(),
                                "任务", cur.getTaskId(), "路径", req.getPath(), "移除", inventory.removed());
                    }
                    markWanSourceCompleted(cur, req);
                    break;
                }
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> gpnItems = TaskPlanner.TYPE_GPN.equals(cur.getType())
                        ? (List<Map<String, Object>>) cur.getCollected()
                                .computeIfAbsent("items", k -> new ArrayList<Map<String, Object>>())
                        : null;
                for (CpeParam p : msg.getResults()) {
                    CpeParam known = s.getData().get(p.path());
                    if (known == null) {
                        s.getData().put(new CpeParam(p.path(), null, null, p.object(), p.writable(), p.ts()));
                    } else if (known.ts() == CpeParam.TS_UNKNOWN) {
                        if (known.value() != null) {
                            // 机型模板预填提示值尚未经真实 GPV 实测：仅同步结构属性并维持 TS_UNKNOWN，严禁由 GPN 晋升为实测值
                            if (known.object() != p.object() || known.writable() != p.writable()) {
                                s.getData().all().put(p.path(), new CpeParam(p.path(), known.value(), known.type(),
                                        p.object(), p.writable(), CpeParam.TS_UNKNOWN));
                            }
                        } else {
                            s.getData().put(new CpeParam(p.path(), null, known.type(),
                                    p.object(), p.writable(), p.ts()));
                        }
                    } else if (known.object() != p.object() || known.writable() != p.writable()) {
                        s.getData().put(new CpeParam(p.path(), known.value(), known.type(),
                                p.object(), p.writable(), p.ts()));
                    }
                    if (gpnItems != null) {
                        gpnItems.add(Map.of("path", p.path(), "writable", p.writable(), "object", p.object()));
                    }
                }
                if (!req.isNextLevel() && req.getPath() != null && req.getPath().equals(root)) {
                    s.getData().markFullSync();
                }
                if (TaskPlanner.TYPE_REFRESH_BIZ.equals(cur.getType())
                        && !planner.hasRemainingPurpose(cur, "scan")) {
                    appendPostScanCollectSteps(s, cur, root, false);
                }
                if (TaskPlanner.TYPE_ADAPT_PROBE.equals(cur.getType())) {
                    String gpnPurpose = s.getPendingPurpose();
                    if ("probe-full".equals(gpnPurpose)) {
                        // 若全树 GPN 被固件截断漏报 LANDevice/WANDevice/Services，自动补探缺失业务根
                        ensureEssentialBizRootsAfterFullGpn(s, cur, root);
                    } else if ("probe-root".equals(gpnPurpose)) {
                        expandProbeRoot(cur, root, msg.getResults());
                    } else if ("probe-branch".equals(gpnPurpose) || "probe-split".equals(gpnPurpose)) {
                        expandProbeBranchOrSplit(cur, root, req.getPath(), gpnPurpose, msg.getResults());
                    }
                    if (!hasRemainingProbeSteps(cur)) {
                        appendPostScanCollectSteps(s, cur, root, true);
                    }
                }
            }
            case GPV -> {
                boolean isBizRefresh = Boolean.TRUE.equals(cur.getParams().get("bizRefresh"));
                boolean keepGpvMap = cur.getTaskId() > 0 && !isBizRefresh;
                @SuppressWarnings("unchecked")
                Map<String, String> gpvVals = keepGpvMap
                        ? (Map<String, String>) cur.getCollected()
                                .computeIfAbsent("liveGpvValues", k -> new LinkedHashMap<String, String>())
                        : null;
                int prevCount = cur.getCollected().get("valueCount") instanceof Number n ? n.intValue() : 0;
                cur.getCollected().put("valueCount", prevCount + msg.getResults().size());
                pruneStaleHostsOnFreshGpv(s.getData(), req.getNames(), msg.getResults());
                Set<String> returnedPaths = new java.util.HashSet<>(msg.getResults().size() * 2 + 1);
                for (CpeParam p : msg.getResults()) {
                    returnedPaths.add(p.path());
                    modelProfileService.clearBadParam(s.getSn(), p.path());
                    CpeParam existing = s.getData().get(p.path());
                    // TR-069 规范：密码类参数 GPV 必返空串或星号占位，不以空串/掩码覆盖已有非空实值（防止抹掉 ConnectionRequestPassword / 已创建的 TelnetPassword），但仍需向实时 GPV 结果记录原值
                    boolean preserveExistingSecret = CpeStore.isSecretLeaf(p.path())
                            && (p.value() == null || p.value().isEmpty() || isMaskedSecret(p.value()))
                            && existing != null && existing.value() != null && !existing.value().isEmpty()
                            && !isMaskedSecret(existing.value());
                    if (!preserveExistingSecret) {
                        if (existing != null) {
                            s.getData().putValue(p.path(), p.value(), p.type(), p.ts());
                        } else {
                            s.getData().put(new CpeParam(p.path(), p.value(), p.type(), false, true, p.ts()));
                        }
                    }
                    if (gpvVals != null) {
                        gpvVals.put(p.path(), p.value() == null ? "" : p.value());
                    }
                }
                List<RpcRequest> wanConfirmations = List.of();
                if ("collect".equals(s.getPendingPurpose())) {
                    wanConfirmations = WanInventory.confirmations(s.getData(), req.getNames(),
                            returnedPaths, req.taskKey());
                    for (RpcRequest confirmation : wanConfirmations) {
                        cur.getSteps().addFirst(new TaskRun.RpcStep(confirmation, WanInventory.PURPOSE));
                    }
                }
                // GPV 缺项不能证明实例消失；断点只登记本次响应中有证据的请求路径。
                if (req.getNames() != null) {
                    @SuppressWarnings("unchecked")
                    Set<String> completedNames = cur.getTaskId() > 0
                            ? (Set<String>) cur.getCollected()
                                    .computeIfAbsent("completedNames", k -> new java.util.LinkedHashSet<String>())
                            : null;
                    List<String> missing = new ArrayList<>();
                    for (String name : req.getNames()) {
                        if (name == null || name.isBlank()) {
                            continue;
                        }
                        boolean returned = name.endsWith(".")
                                ? returnedPaths.stream().anyMatch(path -> path != null && path.startsWith(name))
                                : returnedPaths.contains(name);
                        if (!returned) {
                            missing.add(name);
                        } else if (completedNames != null && wanConfirmations.isEmpty()) {
                            // WAN 清单仍有同会话确认请求时，不能把原前缀记为完成。
                            // 否则断线续跑会跳过 GPV，确认请求也会随内存会话一起丢失。
                            // 同源确认全部结束后由 markWanSourceCompleted 补记。
                            completedNames.add(name);
                        }
                    }
                    if (!missing.isEmpty()) {
                        if (cur.getTaskId() > 0 && !"verify".equals(s.getPendingPurpose())) {
                            cur.getCollected().put("partial", true);
                        }
                        if ("collect".equals(s.getPendingPurpose())
                                && (req.getNames().size() == 1 || !returnedPaths.isEmpty())) {
                            for (String name : missing) {
                                if (!name.endsWith(".")) {
                                    // 静默漏回不是明确的 9005，单叶和批量都只短暂退避。
                                    modelProfileService.rememberBadParam(s.getSn(), name, 9002);
                                }
                            }
                        }
                        Logs.debug(Logs.Module.CPE_PUSH, "设备未回报部分请求参数", "sn", s.getSn(),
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
                    Set<String> verifySeen = (Set<String>) cur.getCollected()
                            .computeIfAbsent("verifySeen", k -> new java.util.LinkedHashSet<String>());
                    @SuppressWarnings("unchecked")
                    Map<String, String> deviations = (Map<String, String>) cur.getCollected()
                            .computeIfAbsent("readbackDeviations", k -> new LinkedHashMap<String, String>());
                    for (CpeParam p : msg.getResults()) {
                        verifySeen.add(p.path());
                        if (CpeStore.isSecretLeaf(p.path())) {
                            continue;
                        }
                        String exp = expected.get(p.path());
                        if (exp != null) {
                            String act = p.value() == null ? "" : p.value();
                            if (!sameParamValue(exp, act)) {
                                deviations.put(p.path(), "下发值[" + exp + "] 设备值[" + act + "]");
                            }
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
                    String sig = sigObj == null
                            ? initProvisionService.configSignature(initProvisionService.resolveTargetAcsUrl(s))
                            : String.valueOf(sigObj);
                    store.markInitProvisioned(s.getSn(), sig);
                    initProvisionService.markSucceeded(s.getSn(), sig);
                    flushDirtyParamsQuietly(s);
                    Logs.info(Logs.Module.CPE_PUSH, "首次初始化参数下发成功，已入库", "sn", s.getSn(),
                            "任务", cur.getTaskId());
                }
            }
            case ADD_OBJECT -> {
                long inst = msg.getInstanceNumber();
                if (inst <= 0) {
                    try {
                        store.updateTask(cur.getTaskId(), "fail", "0",
                                "AddObject 响应缺少有效 InstanceNumber(" + inst + ")", null);
                    } finally {
                        lifecycle.rpcIdle(s, cur.getTaskId());
                        waitRegistry.signalDone(cur.getTaskId());
                        cur.markCompleted();
                        s.setCurrent(null);
                    }
                    Logs.warn(Logs.Module.CPE_PUSH, "AddObject 返回无效实例号", "sn", s.getSn(),
                            "任务", cur.getTaskId(), "实例号", inst);
                    break;
                }
                s.getData().put(new CpeParam(pathOf(req.getPath(), inst), null, null, true,
                        true, System.currentTimeMillis()));
                flushDirtyParamsQuietly(s);
                completeTask(s, cur, Map.of("instanceNumber", inst, "status", msg.getStatus()));
            }
            case DELETE_OBJECT -> {
                List<String> removed = s.getData().removeSubtree(req.getPath());
                flushDirtyParamsQuietly(s);
                int status = msg.getStatus();
                completeTask(s, cur, Map.of("deleted", req.getPath(), "removedParams", removed.size(),
                        "applied", status == 0, "pendingReboot", status == 1));
            }
            case REBOOT -> {
                completeTask(s, cur, Map.of("reboot", true));
                s.setCurrent(null);
                initProvisionService.markPendingSelfReboot(s.getSn());
                Logs.info(Logs.Module.CPE_PUSH, "设备重启指令已受理", "sn", s.getSn(), "任务", cur.getTaskId());
                // TR-069 A.3.2.6：CPE 收到 Reboot 后需等 ACS 回 204 结束会话才会立即重启，禁止捎带等待或续发其他 RPC
                endSession(s, "设备重启指令已受理，结束会话等待重启");
            }
            case FACTORY_RESET -> {
                completeTask(s, cur, Map.of("factoryReset", true));
                s.setCurrent(null);
                try {
                    // 标记待复位保护窗口，防止慢速光猫真正重启前发来的周期/反踢 Inform 抢跑重写初始化导致复位后 0 BOOTSTRAP 被跳过
                    store.markInitPendingReset(s.getSn());
                    initProvisionService.markPendingFactoryReset(s.getSn());
                } catch (Exception ignore) {
                }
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
                    // TR-069 Status=1 表示异步下载中，保持 running 等待 TransferComplete 最终结算
                    dlInfo.put("phase", "downloading");
                    store.updateTask(cur.getTaskId(), "running", null, "设备已受理下载，等待 TransferComplete 回执",
                            toJson(dlInfo));
                    cur.markCompleted();
                    s.setCurrent(null);
                    lifecycle.rpcIdle(s, cur.getTaskId());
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

    /** 同一 GPV 前缀派生的 WAN 确认全部结束（一致、不一致或被拒）后，把该前缀登记为断点已完成。 */
    private static void markWanSourceCompleted(TaskRun cur, RpcRequest req) {
        String source = req == null ? null : req.getWanSourceName();
        if (cur == null || cur.getTaskId() <= 0 || source == null || source.isBlank()) {
            return;
        }
        boolean pending = cur.getSteps().stream().anyMatch(step -> WanInventory.PURPOSE.equals(step.purpose())
                && source.equals(step.request().getWanSourceName()));
        if (pending) {
            return;
        }
        @SuppressWarnings("unchecked")
        Set<String> completedNames = (Set<String>) cur.getCollected()
                .computeIfAbsent("completedNames", k -> new java.util.LinkedHashSet<String>());
        completedNames.add(source);
    }

    private void onTaskFault(CwmpSession s, TaskRun cur, SoapMessage msg, RpcRequest req) {
        StringBuilder detail = new StringBuilder(msg.getFaultString() == null ? "" : msg.getFaultString());
        if (!msg.getSetFaults().isEmpty()) {
            detail.append('；');
            msg.getSetFaults().forEach(f -> detail.append(f.name()).append(':').append(f.faultString()).append(' '));
        }
        String purpose = s.getPendingPurpose();
        if (WanInventory.PURPOSE.equals(purpose)) {
            Logs.info(Logs.Module.CPE_PUSH, "WAN 实例清单确认被设备拒绝，保留缓存", "sn", s.getSn(),
                    "任务", cur.getTaskId(), "路径", req == null ? "" : req.getPath(),
                    "错误码", msg.getFaultCode(), "详情", detail.toString());
            markWanSourceCompleted(cur, req);
            return;
        }
        if ("scan".equals(purpose) || "probe".equals(purpose)
                || "probe-full".equals(purpose) || "probe-root".equals(purpose)
                || "probe-branch".equals(purpose) || "probe-split".equals(purpose)) {
            Logs.warn(Logs.Module.CPE_PUSH, "扫描步骤失败，尝试降级拆层或跳过继续", "sn", s.getSn(), "任务", cur.getTaskId(),
                    "步骤", purpose, "路径", req == null ? "" : req.getPath(),
                    "错误码", msg.getFaultCode(), "详情", detail.toString());
            String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
            if ("probe-full".equals(purpose)) {
                modelProfileService.markFullGpnUnsupported(s.getSn());
                addProbeGpnStep(cur, root, true, "probe-root", true);
            } else if ("probe-root".equals(purpose)) {
                enqueueFallbackBusinessRootProbes(cur, root);
            } else if ("probe-branch".equals(purpose) && req != null && req.getKind() == RpcRequest.Kind.GPN
                    && req.isNextLevel() && req.getPath() != null && !req.getPath().isBlank()) {
                addProbeGpnStep(cur, req.getPath(), false, "probe", true);
            } else if ("probe".equals(purpose) && req != null && req.getKind() == RpcRequest.Kind.GPN
                    && !req.isNextLevel() && req.getPath() != null && !req.getPath().isBlank()) {
                enqueueSplitProbeIfAllowed(cur, req.getPath());
            }
            if (!planner.hasRemainingPurpose(cur, "scan") && !hasRemainingProbeSteps(cur)) {
                appendPostScanCollectSteps(s, cur, root, TaskPlanner.TYPE_ADAPT_PROBE.equals(cur.getType()));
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
            flushDirtyParamsQuietly(s);
            store.updateTask(cur.getTaskId(), "success", null, null, toJson(result));
            lifecycle.rpcIdle(s, cur.getTaskId());
            waitRegistry.signalDone(cur.getTaskId());
            cur.markCompleted();
            s.setCurrent(null);
            return;
        }
        int fc = msg.getFaultCode();
        if ("collect".equals(purpose) && req != null && req.getKind() == RpcRequest.Kind.GPV
                && (fc == 9001 || fc == 9002 || fc == 9003 || fc == 9004 || fc == 9005 || fc == 9006 || fc == 9007
                    || (msg.getFaultString() != null
                        && msg.getFaultString().toLowerCase().contains("internal error")))) {
            cur.getCollected().put("partial", true);
            List<String> names = req.getNames();
            if (names != null && names.size() > 1) {
                int mid = names.size() / 2;
                String key = "task-" + cur.getTaskId();
                cur.getSteps().addFirst(new TaskRun.RpcStep(
                        RpcRequest.gpv(new ArrayList<>(names.subList(mid, names.size())), key), "collect"));
                cur.getSteps().addFirst(new TaskRun.RpcStep(
                        RpcRequest.gpv(new ArrayList<>(names.subList(0, mid)), key), "collect"));
                Logs.debug(Logs.Module.CPE_PUSH, "参数采集含无效/异常节点或响应过载，拆分重试: sn={} 参数数={} 错误码={}",
                        s.getSn(), names.size(), fc);
                return;
            }
            if (names != null && names.size() == 1) {
                String failedName = names.get(0);
                if (failedName != null && failedName.endsWith(".")) {
                    // Hosts 子树被设备拒绝或 9004 过载：严禁拆成上百条单叶 GPV，直接跳过（9005 记入坏路径避免反复重试）
                    if (failedName.endsWith(".Hosts.")) {
                        if (fc == 9005 || fc == 9003) {
                            modelProfileService.rememberBadParam(s.getSn(), failedName, fc);
                        }
                        Logs.debug(Logs.Module.CPE_PUSH, "Hosts 终端表 GPV 被设备拒绝或超载，跳过不拆叶",
                                "sn", s.getSn(), "前缀", failedName, "错误码", fc);
                        return;
                    }
                    // 部分路径被设备拒绝/9004过载/9007异常：先按直接子对象拆层（同时保留当前对象的直接叶子不漏采），减少 RPC 数量；无子对象再降级为非噪声叶子分批采集
                    String key = "task-" + cur.getTaskId();
                    Set<String> bad = modelProfileService.badParamsOf(s.getSn());
                    List<String> childObjs = directChildObjects(s.getData(), failedName);
                    if (!childObjs.isEmpty()) {
                        List<String> directLeaves = directLeaves(s.getData(), failedName, bad);
                        for (int i = childObjs.size() - 1; i >= 0; i--) {
                            cur.getSteps().addFirst(new TaskRun.RpcStep(
                                    RpcRequest.gpv(List.of(childObjs.get(i)), key), "collect"));
                        }
                        if (!directLeaves.isEmpty()) {
                            int batch = Math.max(1, props.getGpvBatchSize());
                            List<TaskRun.RpcStep> leafSteps = new ArrayList<>();
                            for (int i = 0; i < directLeaves.size(); i += batch) {
                                leafSteps.add(new TaskRun.RpcStep(
                                        RpcRequest.gpv(new ArrayList<>(directLeaves.subList(i, Math.min(i + batch, directLeaves.size()))), key),
                                        "collect"));
                            }
                            for (int i = leafSteps.size() - 1; i >= 0; i--) {
                                cur.getSteps().addFirst(leafSteps.get(i));
                            }
                        }
                        Logs.debug(Logs.Module.CPE_PUSH, "子树部分路径 GPV 失败，拆分为直接子对象+直接叶子重试",
                                "sn", s.getSn(), "前缀", failedName, "子对象数", childObjs.size(),
                                "直接叶子数", directLeaves.size(), "错误码", fc);
                        return;
                    }
                    List<String> concrete = s.getData().leaves(failedName).stream()
                            .filter(l -> !BusinessPaths.isNoiseSubtree(l) && !bad.contains(l))
                            .toList();
                    if (!concrete.isEmpty()) {
                        int batch = Math.max(1, props.getGpvBatchSize());
                        List<TaskRun.RpcStep> expanded = new ArrayList<>();
                        for (int i = 0; i < concrete.size(); i += batch) {
                            expanded.add(new TaskRun.RpcStep(
                                    RpcRequest.gpv(new ArrayList<>(concrete.subList(i, Math.min(i + batch, concrete.size()))), key),
                                    "collect"));
                        }
                        for (int i = expanded.size() - 1; i >= 0; i--) {
                            cur.getSteps().addFirst(expanded.get(i));
                        }
                        Logs.debug(Logs.Module.CPE_PUSH, "子树部分路径 GPV 被拒，降级为非噪声叶子分批采集",
                                "sn", s.getSn(), "前缀", failedName, "叶子数", concrete.size(), "错误码", fc);
                    } else {
                        Logs.debug(Logs.Module.CPE_PUSH, "子树部分路径 GPV 被拒且无已知有效叶子，跳过",
                                "sn", s.getSn(), "前缀", failedName, "错误码", fc);
                    }
                    return;
                }
                // 单叶 GPV 返回 9001/9002/9003/9005/9006/9007 按错误码分类带 TTL 记入 badParamNames（临时错误短退避，避免永久误杀）
                if (fc == 9001 || fc == 9002 || fc == 9003 || fc == 9005 || fc == 9006 || fc == 9007) {
                    modelProfileService.rememberBadParam(s.getSn(), failedName, fc);
                }
                Logs.debug(Logs.Module.CPE_PUSH, "跳过设备不支持或无法读取的参数", "sn", s.getSn(), "任务", cur.getTaskId(),
                        "参数", names, "错误码", fc);
                return;
            }
        }
        if (TaskPlanner.TYPE_ADAPT_PROBE.equals(cur.getType())) {
            if (cur.getTaskId() <= 0) {
                modelProfileService.markAutoProbeIncomplete(s.getSn());
            } else {
                modelProfileService.clearProbeState(s.getSn());
            }
        }
        boolean initTask = Boolean.TRUE.equals(cur.getParams().get(InitProvisionService.PARAM_FLAG));
        if (initTask) {
            int curLevel = cur.getParams().get(InitProvisionService.PARAM_FALLBACK_LEVEL) instanceof Number n
                    ? n.intValue()
                    : (Boolean.TRUE.equals(cur.getParams().get("initFallback")) ? 2 : 0);
            int fcInit = msg.getFaultCode();
            boolean fallbackable = fcInit == 9001 || fcInit == 9002 || fcInit == 9003
                    || fcInit == 9005 || fcInit == 9007 || fcInit == 9008;
            String sig = cur.getParams().get(InitProvisionService.PARAM_SIG) == null
                    ? null : String.valueOf(cur.getParams().get(InitProvisionService.PARAM_SIG));
            String targetUrl = cur.getParams().get(InitProvisionService.PARAM_ACS_URL) == null
                    ? null : String.valueOf(cur.getParams().get(InitProvisionService.PARAM_ACS_URL));
            if (fallbackable && curLevel < 2
                    && initProvisionService.scheduleFallback(s, curLevel + 1, sig, targetUrl)) {
                // 已排队降级任务（0→1 去周期保 URL+CR；1→2 去 URL 保 CR），等待同会话继续下发
            } else {
                initProvisionService.retryLater(s.getSn(), sig);
            }
        }
        try {
            if (cur.getTaskId() > 0) {
                store.updateTask(cur.getTaskId(), "fail", String.valueOf(msg.getFaultCode()), detail.toString(), null);
            }
        } finally {
            if (cur.getTaskId() > 0) {
                lifecycle.rpcIdle(s, cur.getTaskId());
                waitRegistry.signalDone(cur.getTaskId());
            }
            cur.markCompleted();
            s.setCurrent(null);
        }
        Logs.warn(Logs.Module.CPE_PUSH, "任务执行失败", "sn", s.getSn(), "任务", cur.getTaskId(),
                "类型", cur.getType(), "错误码", msg.getFaultCode(), "详情", detail.toString());
    }

    /** GPN 完成后优先按细粒度业务子树部分路径 GPV 采集（约 6~12 次 RPC 秒级完成），仅在无前缀时兜底逐叶采集 */
    private void appendPostScanCollectSteps(CwmpSession s, TaskRun cur, String root, boolean includeVendorWifi) {
        List<String> prefixes = modelProfileService.bizSubtreePrefixes(
                s.getData(), root, modelProfileService.badParamsOf(s.getSn()), includeVendorWifi);
        if (!prefixes.isEmpty()) {
            planner.appendSubtreeGpv(cur, prefixes, "collect");
        } else {
            planner.appendGpv(cur, bizLeaves(s, root), "collect");
        }
    }

    private static final int MAX_PROBE_GPN_BUDGET = 60;
    private static final int MAX_PROBE_SPLIT_DEPTH = 6;

    private boolean hasRemainingProbeSteps(TaskRun cur) {
        return planner.hasRemainingPurpose(cur, "probe-full")
                || planner.hasRemainingPurpose(cur, "probe-root")
                || planner.hasRemainingPurpose(cur, "probe-branch")
                || planner.hasRemainingPurpose(cur, "probe-split")
                || planner.hasRemainingPurpose(cur, "probe");
    }

    /** 全树 GPN 返回后检查是否漏报关键业务子树（防部分固件截断根 GPN 仅返回 WANDevice） */
    private void ensureEssentialBizRootsAfterFullGpn(CwmpSession s, TaskRun cur, String root) {
        if (BusinessPaths.isTr181(root)) {
            if (s.getData().leaves(root + "Ethernet.Interface.").isEmpty()) {
                addProbeGpnStep(cur, root + "Ethernet.Interface.", false, "probe", false);
            }
            if (s.getData().leaves(root + "WiFi.").isEmpty()) {
                addProbeGpnStep(cur, root + "WiFi.", false, "probe", false);
            }
        } else {
            if (s.getData().leaves(root + "LANDevice.").isEmpty()) {
                addProbeGpnStep(cur, root + "LANDevice.", true, "probe-branch", false);
            }
            if (s.getData().leaves(root + "WANDevice.").isEmpty()) {
                addProbeGpnStep(cur, root + "WANDevice.", false, "probe", false);
            }
            if (s.getData().leaves(root + "Services.VoiceService.").isEmpty()
                    && !s.getData().has(root + "Services.VoiceService.")) {
                addProbeGpnStep(cur, root + "Services.VoiceService.", false, "probe", false);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Set<String> probeScannedSet(TaskRun cur) {
        return (Set<String>) cur.getCollected()
                .computeIfAbsent("probeScannedGpn", k -> new java.util.LinkedHashSet<String>());
    }

    private void addProbeGpnStep(TaskRun cur, String path, boolean nextLevel, String purpose, boolean front) {
        if (path == null || path.isBlank() || !path.endsWith(".")) {
            return;
        }
        Set<String> seen = probeScannedSet(cur);
        if (seen.size() >= MAX_PROBE_GPN_BUDGET) {
            return;
        }
        String token = (nextLevel ? "1:" : "0:") + path;
        if (!seen.add(token)) {
            return;
        }
        TaskRun.RpcStep step = new TaskRun.RpcStep(RpcRequest.gpn(path, nextLevel, "task-" + cur.getTaskId()), purpose);
        if (front) {
            cur.getSteps().addFirst(step);
        } else {
            cur.getSteps().add(step);
        }
    }

    /** 顶层非核心扩展对象单次上限，确保 60 次总 GPN 预算至少保留 32 次以上给 LANDevice/Services/WANDevice 分层下探与拆包 */
    private static final int MAX_PROBE_EXTRA_TOP_ROOTS = 20;

    /** 根节点 NextLevel=true 返回顶层对象后，核心业务根优先入队并限额追加扩展对象（预留预算给核心分层下探） */
    private void expandProbeRoot(TaskRun cur, String root, List<CpeParam> discovered) {
        java.util.Set<String> coreTargets = new java.util.LinkedHashSet<>();
        // 1. 核心业务根最优先排入，绝对不被额外顶层对象挤占预算
        if (BusinessPaths.isTr181(root)) {
            coreTargets.add(root + "DeviceInfo.");
            coreTargets.add(root + "ManagementServer.");
            coreTargets.add(root + "IP.Interface.");
            coreTargets.add(root + "PPP.Interface.");
            coreTargets.add(root + "Ethernet.Interface.");
            coreTargets.add(root + "Optical.Interface.");
            coreTargets.add(root + "XPON.");
            coreTargets.add(root + "WiFi.");
            coreTargets.add(root + "Services.");
        } else {
            coreTargets.add(root + "DeviceInfo.");
            coreTargets.add(root + "ManagementServer.");
            coreTargets.add(root + "WANDevice.");
            coreTargets.add(root + "LANDevice.");
            coreTargets.add(root + "Services.");
            coreTargets.add(root + "UserInterface.");
        }
        for (String target : coreTargets) {
            if (target.equals(root + "LANDevice.") || target.equals(root + "Services.")) {
                addProbeGpnStep(cur, target, true, "probe-branch", false);
            } else {
                addProbeGpnStep(cur, target, false, "probe", false);
            }
        }
        // 2. 限额追加顶层发现的其他非噪声扩展对象（如厂商安全/组播/用户信息子树），严禁占满总预算挤掉核心分支子步骤
        if (discovered != null) {
            int addedExtra = 0;
            for (CpeParam p : discovered) {
                if (addedExtra >= MAX_PROBE_EXTRA_TOP_ROOTS) {
                    break;
                }
                if (p == null || !p.object() || p.path() == null) {
                    continue;
                }
                String path = p.path();
                if (!path.startsWith(root) || path.equals(root) || coreTargets.contains(path)) {
                    continue;
                }
                if (BusinessPaths.isNoiseSubtree(path) || isProbeTopLevelSkip(root, path)) {
                    continue;
                }
                int before = probeScannedSet(cur).size();
                addProbeGpnStep(cur, path, false, "probe", false);
                if (probeScannedSet(cur).size() > before) {
                    addedExtra++;
                }
            }
        }
    }

    /** 分层下探（LANDevice / Services 或 9004 拆层）返回子对象后，跳过 Hosts/Stats/AssociatedDevice 等噪声继续探测有效子树 */
    private void expandProbeBranchOrSplit(TaskRun cur, String root, String parentPath,
                                          String purpose, List<CpeParam> discovered) {
        if (discovered == null || discovered.isEmpty()) {
            return;
        }
        for (CpeParam p : discovered) {
            if (p == null || !p.object() || p.path() == null) {
                continue;
            }
            String child = p.path();
            if (child.equals(parentPath) || BusinessPaths.isNoiseSubtree(child)) {
                continue;
            }
            // LANDevice.{i}. 下直接包含 Hosts. 大表，再走一次 NextLevel=true 精准筛出网口与 WiFi 子树
            if ("probe-branch".equals(purpose)
                    && child.matches("^" + java.util.regex.Pattern.quote(root + "LANDevice.") + "\\d+\\.$")) {
                addProbeGpnStep(cur, child, true, "probe-branch", false);
            } else {
                addProbeGpnStep(cur, child, false, "probe", false);
            }
        }
    }

    /** 根节点 GPN(root, true) 被设备拒绝时的兜底：直接扫描标准业务子树 + UserInterface */
    private void enqueueFallbackBusinessRootProbes(TaskRun cur, String root) {
        for (String br : BusinessPaths.businessRoots(root)) {
            if (br.equals(root + "LANDevice.")) {
                addProbeGpnStep(cur, br, true, "probe-branch", false);
            } else {
                addProbeGpnStep(cur, br, false, "probe", false);
            }
        }
        addProbeGpnStep(cur, root + "UserInterface.", false, "probe", false);
    }

    /** 子树 GPN(path, false) 报 9002/9004 等错时，自动拆成 GPN(path, true) 逐层扫描（限深度防循环） */
    private void enqueueSplitProbeIfAllowed(TaskRun cur, String failedPath) {
        int depth = 0;
        for (int i = 0; i < failedPath.length(); i++) {
            if (failedPath.charAt(i) == '.') {
                depth++;
            }
        }
        if (depth <= MAX_PROBE_SPLIT_DEPTH) {
            addProbeGpnStep(cur, failedPath, true, "probe-split", true);
        }
    }

    private static boolean isProbeTopLevelSkip(String root, String childPath) {
        String seg = childPath.substring(root.length());
        int dot = seg.indexOf('.');
        String name = (dot > 0 ? seg.substring(0, dot) : seg).toLowerCase(java.util.Locale.ROOT);
        return name.equals("time") || name.equals("layer3forwarding") || name.equals("queuemanagement")
                || name.equals("deviceconfig") || name.equals("capabilities")
                || name.equals("lanconfigsecurity") || name.equals("bridging")
                || name.equals("softwaremodules") || name.equals("laninterfaces")
                || name.equals("upnp") || name.equals("usb") || name.equals("storageservice")
                || name.equals("dlna")
                || name.contains("uplinkqos") || name.contains("parentalctrl")
                || name.contains("portalmanagement") || name.contains("algability")
                || name.contains("dnsspeedlimit")
                || name.contains("diagnostics") || name.contains("ping") || name.contains("traceroute")
                || name.contains("speedtest") || name.contains("monitor") || name.contains("collector")
                || name.contains("alarm") || name.contains("syslog")
                || (name.startsWith("x_") && (name.contains("log") || name.contains("stat") || name.contains("diag")));
    }

    /** 枚举 objectPrefix 下一层非噪声直接子对象（用于部分路径 GPV 报错时先按实例拆层，而非直接打散成上千单叶） */
    private static List<String> directChildObjects(com.PilotACS.cpe.model.DeviceData data, String objectPrefix) {
        java.util.Set<String> children = new java.util.LinkedHashSet<>();
        for (String p : data.allPaths(objectPrefix)) {
            if (p.length() <= objectPrefix.length()) {
                continue;
            }
            String rest = p.substring(objectPrefix.length());
            int dot = rest.indexOf('.');
            if (dot <= 0) {
                continue;
            }
            String child = objectPrefix + rest.substring(0, dot + 1);
            if (!BusinessPaths.isNoiseSubtree(child)) {
                children.add(child);
            }
        }
        return new ArrayList<>(children);
    }

    /** 枚举 objectPrefix 下一层非噪声、非黑名单直接叶子（不含更深子对象下的叶子） */
    private static List<String> directLeaves(com.PilotACS.cpe.model.DeviceData data, String objectPrefix, Set<String> bad) {
        List<String> leaves = new ArrayList<>();
        for (String p : data.leaves(objectPrefix)) {
            if (p.length() <= objectPrefix.length()) {
                continue;
            }
            String rest = p.substring(objectPrefix.length());
            if (rest.indexOf('.') < 0 && !BusinessPaths.isNoiseSubtree(p) && (bad == null || !bad.contains(p))) {
                leaves.add(p);
            }
        }
        return leaves;
    }

    /** 业务域叶子（滤掉噪声子树与设备不认的参数名） */
    private List<String> bizLeaves(CwmpSession s, String root) {
        List<String> leaves = new ArrayList<>();
        for (String br : BusinessPaths.businessRoots(root)) {
            for (String p : s.getData().leaves(br)) {
                if (!BusinessPaths.isNoiseSubtree(p)) {
                    leaves.add(p);
                }
            }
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

    /** 按 TC 类型回对应响应 */
    private static String tcResponse(SoapMessage msg, String id, String cwmpNs) {
        return "AutonomousTransferComplete".equals(msg.getName())
                ? SoapBuilder.autonomousTransferCompleteResponse(id, cwmpNs)
                : SoapBuilder.transferCompleteResponse(id, cwmpNs);
    }

    private void handleTransferComplete(CwmpSession s, SoapMessage msg) {
        String key = msg.getCommandKey() == null ? "" : msg.getCommandKey().trim();
        long taskId = 0;
        var m = TASK_KEY.matcher(key);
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
            String mergedResult = buildTransferCompleteResult(taskId, msg, ok);
            boolean updated = store.completeDownloadTask(sn, taskId, ok ? "success" : "fail",
                    ok ? null : String.valueOf(msg.getTcFaultCode()),
                    ok ? null : msg.getTcFaultString(), mergedResult);
            if (updated) {
                waitRegistry.signalDone(taskId);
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

    @SuppressWarnings("unchecked")
    private String buildTransferCompleteResult(long taskId, SoapMessage msg, boolean ok) {
        Map<String, Object> merged = new LinkedHashMap<>();
        try {
            Map<String, Object> row = store.getTask(taskId);
            if (row != null && row.get("result_content") instanceof String prev && !prev.isBlank()) {
                Map<String, Object> parsed = JSON.readValue(prev, Map.class);
                if (parsed != null) {
                    merged.putAll(parsed);
                }
            }
        } catch (Exception ignore) {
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

    /** 取下一条要发的 RPC（严格遵守 CWMP 单在飞 RPC 约束） */
    private RpcRequest nextRpc(CwmpSession s, boolean allowWrites) {
        if (s.getPending() != null) {
            return null;
        }
        while (true) {
            boolean starting = s.getCurrent() == null;
            if (starting && s.getQueue().isEmpty()) {
                loadQueuedTasks(s);
            }
            TaskRun cur = starting ? s.getQueue().poll() : s.getCurrent();
            if (cur == null) {
                return null;
            }
            if (!allowWrites && !cur.finished()
                    && switch (cur.peek().request().getKind()) {
                        case GPN, GPV, GET_RPC_METHODS -> false;
                        default -> true;
                    }) {
                // 仅 IP 命中时未下发写命令，待执行任务也不能变成会话中断的在飞任务。
                if (starting) {
                    s.getQueue().addFirst(cur);
                }
                warnIpFallbackWriteSuppressed(s.getSn(), cur.getTaskId(), cur.peek().request().getKind());
                return null;
            }
            if (starting) {
                s.setCurrent(cur);
            }
            if (cur.finished()) {
                if (!cur.isCompleted()) {
                    completeTask(s, cur, Map.of());
                }
                s.setCurrent(null);
                continue;
            }
            if (s.getRpcCount() >= props.getMaxRpcCount()) {
                if (cur.getTaskId() <= 0) {
                    flushDirtyParamsQuietly(s);
                    if (TaskPlanner.TYPE_ADAPT_PROBE.equals(cur.getType())) {
                        modelProfileService.markAutoProbeIncomplete(s.getSn());
                    }
                    cur.markCompleted();
                    s.setCurrent(null);
                    return null;
                }
                if (spvAcceptedPendingVerify(cur)) {
                    cur.getCollected().put("readbackInterrupted", true);
                    cur.getCollected().put("readbackNote",
                            "设备已受理参数下发，回读校验因会话 RPC 次数达到上限(" + props.getMaxRpcCount() + ")未完成");
                    completeTask(s, cur, Map.of());
                    s.setCurrent(null);
                    return null;
                }
                if (TaskPlanner.WRITE_TYPES.contains(cur.getType())) {
                    store.updateTask(cur.getTaskId(), "fail", "rpc_limit",
                            "会话 RPC 次数超限(" + props.getMaxRpcCount() + ")，写操作不自动续跑", null);
                    lifecycle.rpcIdle(s, cur.getTaskId());
                    waitRegistry.signalDone(cur.getTaskId());
                    cur.markCompleted();
                    s.setCurrent(null);
                    return null;
                }
                int resumeCount = cur.getParams().get("resumeCount") instanceof Number n ? n.intValue() : 0;
                boolean collectType = TaskPlanner.TYPE_ADAPT_PROBE.equals(cur.getType())
                        || TaskPlanner.TYPE_REFRESH_BIZ.equals(cur.getType())
                        || TaskPlanner.TYPE_GPV.equals(cur.getType());
                if (collectType && resumeCount >= MAX_COLLECT_RESUMES) {
                    int valCnt = cur.getCollected().get("valueCount") instanceof Number n ? n.intValue() : 0;
                    boolean hasProgress = valCnt > 0
                            || (!TaskPlanner.TYPE_GPV.equals(cur.getType()) && !s.getData().all().isEmpty());
                    if (hasProgress) {
                        Logs.info(Logs.Module.CPE_PUSH, "采集任务达到最大续跑上限，按已采参数收口（停止无限续跑）",
                                "sn", s.getSn(), "任务", cur.getTaskId(), "类型", cur.getType(),
                                "续跑次数", resumeCount, "已采参数数", s.getData().all().size());
                        completeTask(s, cur, Map.of("partial", true));
                    } else {
                        store.updateTask(cur.getTaskId(), "fail", "resume_limit",
                                "采集任务达到最大续跑上限(" + MAX_COLLECT_RESUMES + ")且未采回有效参数", null);
                        lifecycle.rpcIdle(s, cur.getTaskId());
                        waitRegistry.signalDone(cur.getTaskId());
                        cur.markCompleted();
                    }
                    s.setCurrent(null);
                    return null;
                }
                store.markTaskResume(cur.getTaskId(), completedNamesOf(cur));
                store.updateTask(cur.getTaskId(), "queued", null,
                        "会话 RPC 次数超限(" + props.getMaxRpcCount() + ")，待续跑", null);
                lifecycle.rpcIdle(s, cur.getTaskId());
                s.setCurrent(null);
                delayedResumeKicks.put(s.getSn(), System.currentTimeMillis() + RESUME_KICK_DELAY_MS);
                return null;
            }
            TaskRun.RpcStep step = cur.poll();
            if (cur.getTaskId() > 0) {
                String progress = "进度 " + cur.getSentSteps() + "/" + (cur.getSentSteps() + cur.getSteps().size());
                if (!store.claimTaskRunning(cur.getTaskId(), progress)) {
                    Logs.info(Logs.Module.CPE_PUSH, "任务已被取消或终态，丢弃内存排队项不再执行",
                            "sn", s.getSn(), "任务", cur.getTaskId(), "类型", cur.getType());
                    cur.markCompleted();
                    s.setCurrent(null);
                    continue;
                }
                lifecycle.rpcRunning(s, cur.getTaskId());
                s.setUserTaskExecuted(true);
            }
            RpcRequest req = step.request();
            req.setId(s.getSessionId() + "-" + s.getRpcCount());
            req.setCwmpId(req.getId());
            s.setPending(req);
            s.setPendingPurpose(step.purpose());
            s.setRpcCount(s.getRpcCount() + 1);
            return req;
        }
    }

    private void warnIpFallbackWriteSuppressed(String sn, long taskId, RpcRequest.Kind kind) {
        if (sn == null || sn.isBlank()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (ipFallbackWriteWarnAt.size() > 4096) {
            ipFallbackWriteWarnAt.entrySet().removeIf(e -> now - e.getValue() >= IP_FALLBACK_WRITE_WARN_INTERVAL_MS);
        }
        boolean[] shouldWarn = {false};
        ipFallbackWriteWarnAt.compute(sn, (k, prev) -> {
            if (prev == null || now - prev >= IP_FALLBACK_WRITE_WARN_INTERVAL_MS) {
                shouldWarn[0] = true;
                return now;
            }
            return prev;
        });
        if (shouldWarn[0]) {
            Logs.warn(Logs.Module.CPE_PUSH, "IP 回退会话禁止下发写类 RPC（设备未回传 Cookie，写任务保持排队）",
                    "sn", sn, "任务", taskId, "RPC", kind);
        }
    }

    /** SPV 任务期望值表（兼容 Map 和 List<Map> 两种 values/items 结构） */
    private Map<String, String> spvExpected(Map<String, Object> params) {
        Map<String, String> out = new LinkedHashMap<>();
        collectSpvExpected(params.get("values"), out);
        collectSpvExpected(params.get("items"), out);
        return out;
    }

    @SuppressWarnings("unchecked")
    private void collectSpvExpected(Object raw, Map<String, String> out) {
        if (raw instanceof Map<?, ?> m) {
            ((Map<Object, Object>) m).forEach((k, v) -> {
                if (k != null) {
                    out.put(String.valueOf(k), v == null ? "" : String.valueOf(v));
                }
            });
        } else if (raw instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> it && it.get("name") != null) {
                    out.put(String.valueOf(it.get("name")),
                            it.get("value") == null ? "" : String.valueOf(it.get("value")));
                }
            }
        }
    }

    private void loadQueuedTasks(CwmpSession s) {
        String root = BusinessPaths.detectRoot(s.getData(), props.getDefaultRootNode());
        java.util.Set<Long> inMemoryIds = new java.util.HashSet<>();
        if (s.getCurrent() != null) {
            inMemoryIds.add(s.getCurrent().getTaskId());
        }
        for (TaskRun r : s.getQueue()) {
            inMemoryIds.add(r.getTaskId());
        }
        for (Map<String, Object> row : store.loadQueuedTasks(s.getSn())) {
            long id = row.get("id") instanceof Number n ? n.longValue() : 0;
            if (id <= 0 || inMemoryIds.contains(id)) {
                continue;
            }
            try {
                if (TaskPlanner.TYPE_ADAPT_PROBE.equals(String.valueOf(row.get("type")))
                        && modelProfileService.isFullGpnUnsupported(s.getSn())) {
                    Map<String, Object> patchedRow = new LinkedHashMap<>(row);
                    Object rawExec = patchedRow.getOrDefault("exec_params_json", patchedRow.get("params_json"));
                    Map<String, Object> pMap = new LinkedHashMap<>();
                    if (rawExec instanceof String str && str.trim().startsWith("{")) {
                        try {
                            @SuppressWarnings("unchecked")
                            Map<String, Object> parsed = JSON.readValue(str, Map.class);
                            if (parsed != null) {
                                pMap.putAll(parsed);
                            }
                        } catch (Exception ignore) {
                        }
                    } else if (rawExec instanceof Map<?, ?> m) {
                        m.forEach((k, v) -> {
                            if (k != null) {
                                pMap.put(String.valueOf(k), v);
                            }
                        });
                    }
                    pMap.put("skipFullGpn", true);
                    patchedRow.put("exec_params_json", pMap);
                    row = patchedRow;
                }
                TaskRun built = planner.build(row, s.getData(), root, s.getModelParams(),
                        modelProfileService.badParamsOf(s.getSn()));
                if (Boolean.TRUE.equals(built.getParams().get(InitProvisionService.PARAM_FLAG))) {
                    s.getQueue().addFirst(built);
                } else {
                    s.getQueue().add(built);
                }
                inMemoryIds.add(id);
            } catch (Exception e) {
                store.updateTask(id, "fail", "0", "任务组装失败: " + e.getMessage(), null);
                waitRegistry.signalDone(id);
                Logs.error(Logs.Module.CPE_PUSH, "任务组装失败", e, "sn", s.getSn(), "任务", id);
            }
        }
    }

    /** 任务收口：结果精简写 cpe_task（大参数树已落 SQLite，防止 MySQL 膨胀） */
    @SuppressWarnings("unchecked")
    private void completeTask(CwmpSession s, TaskRun cur, Map<String, Object> extra) {
        if (cur.isCompleted()) {
            return;
        }
        flushDirtyParamsQuietly(s);
        if (cur.getTaskId() <= 0) {
            if (TaskPlanner.TYPE_ADAPT_PROBE.equals(cur.getType())) {
                boolean scanFailed = Boolean.TRUE.equals(cur.getCollected().get("probeScanFailed"));
                if (!scanFailed && !s.getData().all().isEmpty() && !modelProfileService.hasBizShell(s.getData().all())) {
                    modelProfileService.markAutoProbeCompleted(s.getSn());
                } else {
                    modelProfileService.markAutoProbeIncomplete(s.getSn());
                }
            }
            cur.markCompleted();
            return;
        }
        Map<String, Object> result = new LinkedHashMap<>(extra);
        result.put("sessionGen", s.getGeneration());
        if (Boolean.TRUE.equals(cur.getCollected().get("partial"))) {
            result.put("partial", true);
        }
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
            int valueCount = cur.getCollected().get("valueCount") instanceof Number n ? n.intValue() : 0;
            result.put("collectStatus", valueCount > 0 ? "success" : "empty");
            result.put("count", valueCount);
            Object rawLive = cur.getCollected().remove("liveGpvValues");
            if (rawLive instanceof Map<?, ?> m && !m.isEmpty()) {
                Map<String, String> liveCopy = new LinkedHashMap<>(m.size());
                m.forEach((k, v) -> liveCopy.put(String.valueOf(k), v == null ? "" : String.valueOf(v)));
                waitRegistry.recordGpvResult(cur.getTaskId(), liveCopy);
                boolean internalNoDump = Boolean.TRUE.equals(cur.getParams().get("bizRefresh"))
                        || Boolean.TRUE.equals(cur.getParams().get("noResultValues"));
                if (!internalNoDump) {
                    // 手动 GPV 仅在 MySQL 保留前 30 条脱敏预览，完整参数均已落 SQLite
                    int previewCap = 30;
                    Map<String, String> preview = new LinkedHashMap<>();
                    for (Map.Entry<String, String> e : liveCopy.entrySet()) {
                        if (preview.size() >= previewCap) {
                            result.put("truncated", true);
                            break;
                        }
                        String valStr = e.getValue();
                        preview.put(e.getKey(),
                                CpeStore.isSecretLeaf(e.getKey()) && !valStr.isEmpty() ? "******" : valStr);
                    }
                    result.put("values", preview);
                }
            }
        } else if (TaskPlanner.TYPE_GPN.equals(cur.getType())) {
            Object items = cur.getCollected().get("items");
            if (items instanceof List<?> l) {
                if (Boolean.TRUE.equals(cur.getParams().get("wanPreflight"))) {
                    Set<String> leaves = new java.util.LinkedHashSet<>();
                    for (Object item : l) {
                        if (item instanceof Map<?, ?> row && Boolean.FALSE.equals(row.get("object"))
                                && row.get("path") instanceof String path) {
                            leaves.add(path);
                        }
                    }
                    waitRegistry.recordGpnLeaves(cur.getTaskId(), leaves);
                }
                result.put("count", l.size());
                if (l.size() > 30) {
                    result.put("items", l.subList(0, 30));
                    result.put("truncated", true);
                } else {
                    result.put("items", l);
                }
            }
        } else if (TaskPlanner.TYPE_SPV.equals(cur.getType())) {
            Map<String, Object> collected = new LinkedHashMap<>(cur.getCollected());
            Map<String, String> verifyExpected = (Map<String, String>) collected.remove("verifyExpected");
            Set<String> verifySeen = (Set<String>) collected.remove("verifySeen");
            boolean readbackInterrupted = Boolean.TRUE.equals(collected.remove("readbackInterrupted"));
            Map<String, String> dev = (Map<String, String>) collected.get("readbackDeviations");
            if (!readbackInterrupted && verifyExpected != null && verifySeen != null) {
                if (dev == null) {
                    dev = new LinkedHashMap<>();
                    collected.put("readbackDeviations", dev);
                }
                for (Map.Entry<String, String> e : verifyExpected.entrySet()) {
                    if (!CpeStore.isSecretLeaf(e.getKey()) && !verifySeen.contains(e.getKey())) {
                        dev.putIfAbsent(e.getKey(), "下发值[" + e.getValue() + "] 设备未返回该参数");
                    }
                }
            }
            if (dev != null && dev.size() > 20) {
                Map<String, String> trimmed = new LinkedHashMap<>();
                for (Map.Entry<String, String> e : dev.entrySet()) {
                    if (trimmed.size() >= 20) break;
                    trimmed.put(e.getKey(), e.getValue());
                }
                collected.put("readbackDeviations", trimmed);
                collected.put("readbackDeviationsTotal", dev.size());
            }
            result.putAll(collected);
            if (readbackInterrupted && (dev == null || dev.isEmpty())) {
                result.put("readback", "interrupted");
            } else {
                result.put("readback", dev == null ? "skipped" : dev.isEmpty() ? "done" : "deviation");
            }
        }
        store.updateTask(cur.getTaskId(), "success", null, null, toJson(result));
        cur.markCompleted();
        lifecycle.rpcIdle(s, cur.getTaskId());
        waitRegistry.signalDone(cur.getTaskId());
    }

    private void flushDirtyParamsQuietly(CwmpSession s) {
        try {
            if (!s.getData().dirtyPaths().isEmpty() || !s.getData().tombstones().isEmpty() || s.getData().isFullSync()) {
                store.saveDeviceParams(s.getSn(), s.getData().all(), s.getData().dirtyPaths(),
                        s.getData().isFullSync(), s.getData().tombstones());
                s.getData().dirtyPaths().clear();
                s.getData().tombstones().clear();
                s.getData().clearFullSync();
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_PUSH, "会话内参数增量刷库失败（留待会话结束落库）", "sn", s.getSn(), "原因", e.toString());
        }
    }

    private static boolean sameParamValue(String expected, String actual) {
        if (expected.equals(actual)) {
            return true;
        }
        String e = expected.trim().toLowerCase();
        String a = actual.trim().toLowerCase();
        if (("1".equals(e) || "true".equals(e)) && ("1".equals(a) || "true".equals(a))) {
            return true;
        }
        return ("0".equals(e) || "false".equals(e)) && ("0".equals(a) || "false".equals(a));
    }

    /** SPV 已被设备受理（status 0/1），剩余步骤只剩回读校验 */
    private boolean spvAcceptedPendingVerify(TaskRun cur) {
        if (!TaskPlanner.TYPE_SPV.equals(cur.getType())) {
            return false;
        }
        Object st = cur.getCollected().get("status");
        if (!(st instanceof Number n) || (n.intValue() != 0 && n.intValue() != 1)) {
            return false;
        }
        return cur.getSteps().stream().allMatch(step -> "verify".equals(step.purpose()));
    }

    /** 会话收尾（幂等；任务记账、SQLite 参数落盘与快照刷新相互隔离，确保 MySQL 异常绝不跳过 SQLite 落盘） */
    private void endSession(CwmpSession s, String reason) {
        if (s.isEnded()) {
            return;
        }
        try {
            // 1. 任务记账与续跑回队（异常独立隔离，不影响下方 SQLite 参数落盘）
            try {
                TaskRun cur = s.getCurrent();
                if (s.getPending() != null && "probe-full".equals(s.getPendingPurpose())) {
                    // 全树单包 GPN 在飞期间断连（如超限 413 或光猫 OOM 复位），记住该设备跳过全树 GPN 直接走分层探测
                    modelProfileService.markFullGpnUnsupported(s.getSn());
                } else if (cur != null && TaskPlanner.TYPE_ADAPT_PROBE.equals(cur.getType())
                        && s.getPending() != null && s.getPending().getKind() == RpcRequest.Kind.GPV
                        && "collect".equals(s.getPendingPurpose())
                        && reason != null && reason.contains("空闲超时")
                        && s.getPending().getNames() != null && s.getPending().getNames().size() == 1) {
                    // 续跑时暂时跳过导致光猫静默超时的单个子树，基础信息和管理连接仍保留。
                    String poisonPath = s.getPending().getNames().get(0);
                    if (poisonPath != null && poisonPath.endsWith(".")
                            && !poisonPath.endsWith(".DeviceInfo.")
                            && !poisonPath.endsWith(".ManagementServer.")) {
                        modelProfileService.rememberTimedOutProbeSubtree(s.getSn(), poisonPath);
                        Logs.warn(Logs.Module.CPE_OFFLINE, "能力探测单子树 GPV 触发会话空闲超时，记入跳过清单防重复卡死",
                                "sn", s.getSn(), "路径", poisonPath);
                    }
                }
                if (cur != null && !cur.isCompleted() && cur.getTaskId() <= 0
                        && TaskPlanner.TYPE_ADAPT_PROBE.equals(cur.getType())) {
                    modelProfileService.markAutoProbeIncomplete(s.getSn());
                }
                if (cur != null && !cur.isCompleted() && cur.getTaskId() > 0) {
                    if (spvAcceptedPendingVerify(cur)) {
                        // 设备已受理 SPV，参数已生效，仅回读校验未完成：按成功收尾，避免用户误判失败后重复下发
                        cur.getCollected().put("readbackInterrupted", true);
                        cur.getCollected().put("readbackNote", "设备已受理参数下发，回读校验因会话中断(" + reason + ")未完成");
                        completeTask(s, cur, Map.of());
                        Logs.info(Logs.Module.CPE_OFFLINE, "参数下发已受理，回读校验随会话中断跳过，按成功收尾",
                                "sn", s.getSn(), "任务", cur.getTaskId(), "原因", reason);
                    } else if (TaskPlanner.WRITE_TYPES.contains(cur.getType())) {
                        store.updateTask(cur.getTaskId(), "fail", "interrupted",
                                "会话中断(" + reason + ")。写操作类不自动重发——设备可能已实际执行，请确认设备状态后重新下发",
                                null);
                        lifecycle.rpcIdle(s, cur.getTaskId());
                        waitRegistry.signalDone(cur.getTaskId());
                        if (cur.getParams().get(InitProvisionService.PARAM_FLAG) != null) {
                            Object sigObj = cur.getParams().get(InitProvisionService.PARAM_SIG);
                            initProvisionService.retryLater(s.getSn(), sigObj == null ? null : String.valueOf(sigObj));
                        }
                        Logs.warn(Logs.Module.CPE_OFFLINE, "写操作任务随会话中断判失败", "sn", s.getSn(),
                                "任务", cur.getTaskId(), "类型", cur.getType(), "原因", reason);
                    } else {
                        int resumeCount = cur.getParams().get("resumeCount") instanceof Number n ? n.intValue() : 0;
                        boolean collectType = TaskPlanner.TYPE_ADAPT_PROBE.equals(cur.getType())
                                || TaskPlanner.TYPE_REFRESH_BIZ.equals(cur.getType())
                                || TaskPlanner.TYPE_GPV.equals(cur.getType());
                        if (collectType && resumeCount >= MAX_COLLECT_RESUMES) {
                            int valCnt = cur.getCollected().get("valueCount") instanceof Number n ? n.intValue() : 0;
                            boolean hasProgress = valCnt > 0
                                    || (!TaskPlanner.TYPE_GPV.equals(cur.getType()) && !s.getData().all().isEmpty());
                            if (hasProgress) {
                                completeTask(s, cur, Map.of("partial", true));
                                Logs.info(Logs.Module.CPE_OFFLINE, "采集任务中断且达最大续跑上限，按已采参数收口",
                                        "sn", s.getSn(), "任务", cur.getTaskId(), "类型", cur.getType(),
                                        "参数数", s.getData().all().size());
                            } else {
                                store.updateTask(cur.getTaskId(), "fail", "resume_limit",
                                        "采集任务多次中断(" + reason + ")达到续跑上限且未采回有效参数", null);
                                lifecycle.rpcIdle(s, cur.getTaskId());
                                waitRegistry.signalDone(cur.getTaskId());
                            }
                        } else {
                            String pendingPurpose = s.getPending() != null ? s.getPendingPurpose() : null;
                            boolean probeGpnInterrupted = TaskPlanner.TYPE_ADAPT_PROBE.equals(cur.getType())
                                    && ("probe-full".equals(pendingPurpose)
                                    || "probe-root".equals(pendingPurpose)
                                    || "probe-branch".equals(pendingPurpose)
                                    || "probe-split".equals(pendingPurpose)
                                    || "probe".equals(pendingPurpose));
                            store.markTaskResume(cur.getTaskId(), completedNamesOf(cur), probeGpnInterrupted);
                            store.updateTask(cur.getTaskId(), "queued", null, "会话中断(" + reason + ")，待续跑", null);
                            lifecycle.rpcIdle(s, cur.getTaskId());
                            delayedResumeKicks.put(s.getSn(), System.currentTimeMillis() + RESUME_KICK_DELAY_MS);
                        }
                    }
                }
                if (!s.getQueue().isEmpty()) {
                    boolean hasPendingDbTask = false;
                    for (TaskRun q : s.getQueue()) {
                        if (q.getTaskId() <= 0 && TaskPlanner.TYPE_ADAPT_PROBE.equals(q.getType())) {
                            modelProfileService.markAutoProbeIncomplete(s.getSn());
                        } else {
                            if (Boolean.TRUE.equals(q.getParams().get(InitProvisionService.PARAM_FLAG))) {
                                initProvisionService.clearScheduled(s.getSn());
                            }
                            if (q.getTaskId() > 0) {
                                hasPendingDbTask = true;
                            }
                        }
                    }
                    s.getQueue().clear();
                    if (hasPendingDbTask) {
                        delayedResumeKicks.put(s.getSn(), System.currentTimeMillis() + RESUME_KICK_SHORT_MS);
                    }
                }
            } catch (Exception e) {
                Logs.error(Logs.Module.CPE_OFFLINE, "会话收尾任务记账异常（继续执行参数树落盘）", e,
                        "sn", s.getSn(), "原因", reason);
            }

            // 2. 终态 SQLite 参数树落盘（失败时转交有界重试队列，杜绝会话移除后直接丢数）
            boolean hadDirtyChanges = !s.getData().dirtyPaths().isEmpty()
                    || !s.getData().tombstones().isEmpty()
                    || s.getData().isFullSync();
            if (hadDirtyChanges) {
                try {
                    store.saveDeviceParams(s.getSn(), s.getData().all(), s.getData().dirtyPaths(),
                            s.getData().isFullSync(), s.getData().tombstones());
                    pendingFlushRetries.remove(s.getSn());
                    s.getData().dirtyPaths().clear();
                    s.getData().tombstones().clear();
                    s.getData().clearFullSync();
                } catch (Exception e) {
                    enqueuePendingFlush(s);
                    Logs.error(Logs.Module.CPE_OFFLINE, "会话收尾 SQLite 参数树落盘失败，已转入有界延迟重试队列", e,
                            "sn", s.getSn(), "原因", reason);
                }
            }

            // 3. 运营商识别、机型自动关联与业务快照刷新（已命中精确机型库跳过重复反查，仅基于实测参数且不因 MySQL 瞬断影响参数落盘）
            try {
                if (s.getModelRow() == null) {
                    String detectedIsp = modelProfileService.detectIspFromPaths(s.getSn(), s.getData().all().keySet());
                    if (detectedIsp == null) {
                        detectedIsp = modelProfileService.detectIspAfterSession(s.getSn());
                    }
                    if (detectedIsp != null) {
                        modelProfileService.tryBindModelAfterIspDetected(s.getSn());
                    }
                }
                if (hadDirtyChanges || s.getRpcCount() > 0) {
                    refreshSnapshot(s);
                }
            } catch (Exception e) {
                Logs.error(Logs.Module.CPE_OFFLINE, "会话收尾后置处理异常（参数树已完成落盘或入重试队列）", e,
                        "sn", s.getSn(), "原因", reason);
            }
        } finally {
            s.setPending(null);
            s.setCurrent(null);
            s.setEnded(true);
            s.signalWork();
            registry.remove(s);
            lifecycle.remove(s.getSn(), s.getSessionId());
        }
        boolean routinePeriodic = s.getEvents() != null && !s.getEvents().isEmpty()
                && s.getEvents().stream().allMatch(ev -> ev.startsWith("2 PERIODIC"));
        boolean normalEnd = "无待执行任务".equals(reason) || "任务执行完毕".equals(reason);
        if (routinePeriodic && normalEnd && !s.isUserTaskExecuted()) {
            Logs.debug(Logs.Module.CPE_OFFLINE, "会话结束（周期）", "sn", s.getSn(), "原因", reason,
                    "RPC数", s.getRpcCount(), "参数数", s.getData().all().size());
        } else {
            Logs.info(Logs.Module.CPE_OFFLINE, "会话结束", "sn", s.getSn(), "原因", reason,
                    "RPC数", s.getRpcCount(), "参数数", s.getData().all().size());
        }
    }

    private void enqueuePendingFlush(CwmpSession s) {
        if (pendingFlushRetries.size() >= MAX_PENDING_FLUSHES && !pendingFlushRetries.containsKey(s.getSn())) {
            return;
        }
        Map<String, CpeParam> allCopy = new LinkedHashMap<>(s.getData().all());
        Set<String> dirtyCopy = new java.util.LinkedHashSet<>(s.getData().dirtyPaths());
        Set<String> tombCopy = new java.util.LinkedHashSet<>(s.getData().tombstones());
        pendingFlushRetries.put(s.getSn(), new PendingFlush(allCopy, dirtyCopy, s.getData().isFullSync(), tombCopy, 0));
    }

    private PendingFlush drainPendingFlushBeforeInform(String sn) {
        PendingFlush pending = pendingFlushRetries.remove(sn);
        if (pending == null) {
            return null;
        }
        try {
            store.saveDeviceParams(sn, pending.all(), pending.dirty(), pending.fullSync(), pending.tombstones());
            return null;
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE_OFFLINE, "Inform 前补写遗留参数快照失败，并入新会话继续承载",
                    "sn", sn, "原因", e.getMessage());
            return pending;
        }
    }

    private static void mergeCarriedFlush(com.PilotACS.cpe.model.DeviceData data, PendingFlush carried) {
        if (carried.fullSync()) {
            data.all().clear();
            for (CpeParam p : carried.all().values()) {
                data.put(p);
            }
            data.markFullSync();
            return;
        }
        for (String path : carried.dirty()) {
            CpeParam p = carried.all().get(path);
            if (p != null) {
                data.put(p);
            }
        }
        for (String tomb : carried.tombstones()) {
            data.all().remove(tomb);
            data.dirtyPaths().remove(tomb);
            data.tombstones().add(tomb);
        }
    }

    /** 会话收尾时刷新业务快照（仅使用 ts != TS_UNKNOWN 的实测参数，杜绝模板未实测骨架泄漏到 MySQL 快照） */
    private void refreshSnapshot(CwmpSession s) {
        if (s.getData().all().isEmpty()) {
            return;
        }
        try {
            Map<String, CpeParam> observed = new LinkedHashMap<>();
            for (Map.Entry<String, CpeParam> e : s.getData().all().entrySet()) {
                CpeParam p = e.getValue();
                if (p != null && p.ts() != CpeParam.TS_UNKNOWN) {
                    observed.put(e.getKey(), p);
                }
            }
            if (observed.isEmpty()) {
                return;
            }
            com.PilotACS.cpe.model.DeviceData observedData = new com.PilotACS.cpe.model.DeviceData();
            observedData.loadAll(observed);
            String root = BusinessPaths.detectRoot(observedData, props.getDefaultRootNode());
            Map<String, Object> device = infoCache.get(s.getSn());
            if (device == null) {
                device = store.findDevice(s.getSn());
                infoCache.put(s.getSn(), device);
            }
            Map<String, Object> snap = snapshotService.snapshot(device, observedData, root, "success", null);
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
        for (CwmpSession s : List.copyOf(registry.allBySn().values())) {
            long timeout = s.effectiveTimeout(defaultTimeout);
            if (!s.expired(timeout)) {
                continue;
            }
            try {
                tryLocked(s.getSn(), 200L, () -> {
                    CwmpSession cur = registry.bySn(s.getSn());
                    if (cur == s && cur.expired(cur.effectiveTimeout(defaultTimeout))) {
                        endSession(cur, "会话空闲超时");
                    }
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
        if (!pendingFlushRetries.isEmpty()) {
            for (String sn : List.copyOf(pendingFlushRetries.keySet())) {
                try {
                    locked(sn, () -> {
                        if (registry.bySn(sn) != null) {
                            return null;
                        }
                        PendingFlush pf = pendingFlushRetries.get(sn);
                        if (pf == null) {
                            return null;
                        }
                        try {
                            store.saveDeviceParams(sn, pf.all(), pf.dirty(), pf.fullSync(), pf.tombstones());
                            pendingFlushRetries.remove(sn, pf);
                            Logs.info(Logs.Module.CPE_OFFLINE, "延迟补写 SQLite 参数树成功", "sn", sn);
                        } catch (Exception ex) {
                            int nextAttempts = pf.attempts() + 1;
                            if (nextAttempts >= MAX_FLUSH_RETRIES) {
                                pendingFlushRetries.remove(sn, pf);
                                Logs.error(Logs.Module.CPE_OFFLINE, "延迟补写 SQLite 达最大重试次数，放弃该快照", ex,
                                        "sn", sn, "次数", nextAttempts);
                            } else {
                                pendingFlushRetries.replace(sn, pf, new PendingFlush(
                                        pf.all(), pf.dirty(), pf.fullSync(), pf.tombstones(), nextAttempts));
                            }
                        }
                        return null;
                    });
                } catch (Exception ex) {
                    Logs.warn(Logs.Module.CPE_OFFLINE, "延迟补写巡检异常", "sn", sn, "原因", ex.getMessage());
                }
            }
        }
        if (!delayedResumeKicks.isEmpty()) {
            long now = System.currentTimeMillis();
            for (Map.Entry<String, Long> e : delayedResumeKicks.entrySet()) {
                if (e.getValue() <= now && delayedResumeKicks.remove(e.getKey(), e.getValue())) {
                    try {
                        if (store.countQueued(e.getKey()) > 0) {
                            taskDispatcher.wakeNow(e.getKey(), 0L);
                        }
                    } catch (Exception ex) {
                        Logs.warn(Logs.Module.CPE_OFFLINE, "延迟反踢异常", "sn", e.getKey(), "原因", ex.getMessage());
                    }
                }
            }
        }
    }

    /** 定时清理 10 分钟前已终态的系统内部任务（预检/核验/定位/初始化等），防止万台光猫 MySQL cpe_task 膨胀 */
    @Scheduled(fixedDelay = 300_000L, initialDelay = 60_000L)
    public void cleanupOldSystemTasks() {
        try {
            int deleted = store.cleanupOldSystemTasks(10L * 60 * 1000L);
            if (deleted > 0) {
                Logs.debug(Logs.Module.CPE, "已清理过期系统内部任务", "条数", deleted);
            }
            int expired = store.failExpiredQueuedTasks(CpeStore.TASK_PAYLOAD_TTL_MS);
            if (expired > 0) {
                Logs.info(Logs.Module.CPE, "已过期清理超期排队任务", "条数", expired);
            }
        } catch (Exception e) {
            Logs.warn(Logs.Module.CPE, "清理过期系统任务异常", "原因", e.getMessage());
        }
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

    /** 设备仍在上传请求体（慢链路上的大 GPN/GPV 回包）时刷新会话活跃时间，避免上传途中被判空闲超时 */
    public void touchSession(String sessionId) {
        CwmpSession s = registry.bySessionId(sessionId);
        if (s != null && !s.isEnded()) {
            s.touch();
        }
    }

    /** Redis 会话 TTL 过期回调入口 */
    public void endSessionBySn(String sn, String reason) {
        CwmpSession s = registry.bySn(sn);
        if (s == null) {
            return;
        }
        tryLocked(sn, 200L, () -> {
            CwmpSession cur = registry.bySn(sn);
            if (cur == s && cur.expired(cur.effectiveTimeout(props.getSessionTimeoutSeconds() * 1000L))) {
                endSession(cur, reason);
            }
        });
    }

    public CwmpSession findTaskSession(String sn) {
        CwmpSession s = registry.bySn(sn);
        return s != null && s.canAcceptTasks(props.getSessionTimeoutSeconds() * 1000L, props.getMaxRpcCount()) ? s : null;
    }

    public CwmpSession findSessionBySn(String sn) {
        return registry.bySn(sn);
    }

    @SuppressWarnings("unchecked")
    private static java.util.Collection<String> completedNamesOf(TaskRun cur) {
        if (cur == null) {
            return null;
        }
        Object raw = cur.getCollected().get("completedNames");
        return raw instanceof java.util.Collection<?> c ? (java.util.Collection<String>) c : null;
    }

    /** 从活跃会话内存队列中剔除指定类型的已取消排队任务 */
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
    public SessionRegistry.SnLock lockFor(String sn) {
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

    private static boolean isMaskedSecret(String v) {
        if (v == null || v.isBlank()) {
            return false;
        }
        String t = v.trim();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c != '*' && c != '•' && c != '●') {
                return false;
            }
        }
        return true;
    }

    private static String extractHostEntryPrefix(String path, String hostsHostBase) {
        if (path == null || !path.startsWith(hostsHostBase)) {
            return null;
        }
        int dot = path.indexOf('.', hostsHostBase.length());
        if (dot <= hostsHostBase.length()) {
            return null;
        }
        for (int i = hostsHostBase.length(); i < dot; i++) {
            if (!Character.isDigit(path.charAt(i))) {
                return null;
            }
        }
        return path.substring(0, dot + 1);
    }

    /** 收到新鲜的 Hosts. 子树 GPV 响应后，清理本次已不在设备返回里的旧 Host.{i}. 残留，防止已断开终端成为幽灵计数 */
    static void pruneStaleHostsOnFreshGpv(com.PilotACS.cpe.model.DeviceData data,
                                          List<String> requestedNames,
                                          List<CpeParam> results) {
        if (data == null || requestedNames == null || results == null || results.isEmpty()) {
            return;
        }
        for (String reqName : requestedNames) {
            if (reqName == null || !reqName.endsWith(".Hosts.")) {
                continue;
            }
            boolean matchedAny = false;
            String hostBase = reqName + "Host.";
            Set<String> freshPrefixes = new java.util.HashSet<>();
            for (CpeParam p : results) {
                if (p == null || p.path() == null || !p.path().startsWith(reqName)) {
                    continue;
                }
                matchedAny = true;
                String entryPrefix = extractHostEntryPrefix(p.path(), hostBase);
                if (entryPrefix != null) {
                    freshPrefixes.add(entryPrefix);
                }
            }
            if (!matchedAny) {
                continue;
            }
            Set<String> stalePrefixes = new java.util.LinkedHashSet<>();
            for (String existingPath : data.allPaths(hostBase)) {
                String entryPrefix = extractHostEntryPrefix(existingPath, hostBase);
                if (entryPrefix != null && !freshPrefixes.contains(entryPrefix)) {
                    stalePrefixes.add(entryPrefix);
                }
            }
            for (String stale : stalePrefixes) {
                data.removeSubtree(stale);
            }
        }
    }

    private String toJson(Object o) {
        try {
            return JSON.writeValueAsString(o == null ? Map.of() : o);
        } catch (Exception e) {
            return "{}";
        }
    }
}
