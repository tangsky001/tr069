/**
 * @author: tangsky001
 * @date:   2026年11月15日 上午3:04:04.306
 *
 */

package com.PilotACS.common.ws;

import com.PilotACS.common.log.Logs;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.Map;
import java.util.Objects;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 首页概览 WebSocket（异步有界广播，避免慢连接阻塞采集线程） */
@Component
@RequiredArgsConstructor
public class DashboardWsHandler extends TextWebSocketHandler {

    private static final int SEND_TIME_LIMIT_MS = 3000;
    private static final int BUFFER_SIZE_LIMIT = 256 * 1024;
    private static final int QUEUE_CAPACITY = 256;

    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    private record Broadcast(TextMessage message, Set<String> recipients) {
    }

    private final BlockingQueue<Broadcast> dispatchQueue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final ObjectMapper objectMapper;
    private volatile boolean running = true;
    private ExecutorService dispatcher;

    @PostConstruct
    public void startDispatcher() {
        dispatcher = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "ws-dashboard-dispatcher");
            t.setDaemon(true);
            return t;
        });
        dispatcher.execute(this::dispatchLoop);
    }

    @PreDestroy
    public void stopDispatcher() {
        running = false;
        if (dispatcher != null) {
            dispatcher.shutdownNow();
        }
        for (WebSocketSession s : sessions.values()) {
            closeQuietly(s, CloseStatus.GOING_AWAY);
        }
        sessions.clear();
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        WebSocketSession decorated = new ConcurrentWebSocketSessionDecorator(
                session, SEND_TIME_LIMIT_MS, BUFFER_SIZE_LIMIT,
                ConcurrentWebSocketSessionDecorator.OverflowStrategy.DROP);
        sessions.put(session.getId(), decorated);
        Logs.debug(Logs.Module.SYSTEM, "概览 WebSocket 连接建立", "用户", session.getAttributes().get("username"));
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session.getId());
    }

    /** 广播消息给所有在线会话（非阻塞入队） */
    public void broadcast(Object payload) {
        if (sessions.isEmpty() || !running) {
            return;
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            Logs.warn(Logs.Module.SYSTEM, "概览推送消息序列化失败", "原因", e.getMessage());
            return;
        }
        Set<String> recipients = new HashSet<>(sessions.keySet());
        dispatchQueue.offer(new Broadcast(new TextMessage(json), recipients));
    }

    public void closeByJti(String jti) {
        if (jti == null || jti.isBlank()) {
            return;
        }
        sessions.entrySet().removeIf(e -> {
            if (Objects.equals(jti, e.getValue().getAttributes().get("jti"))) {
                closeQuietly(e.getValue(), CloseStatus.POLICY_VIOLATION);
                return true;
            }
            return false;
        });
    }

    public void closeByUserId(Long userId) {
        if (userId == null) {
            return;
        }
        sessions.entrySet().removeIf(e -> {
            if (Objects.equals(userId, e.getValue().getAttributes().get("userId"))) {
                closeQuietly(e.getValue(), CloseStatus.POLICY_VIOLATION);
                return true;
            }
            return false;
        });
    }

    private void dispatchLoop() {
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                Broadcast batch = dispatchQueue.take();
                for (Map.Entry<String, WebSocketSession> entry : sessions.entrySet()) {
                    WebSocketSession session = entry.getValue();
                    if (!batch.recipients().contains(entry.getKey())) {
                        continue;
                    }
                    if (!session.isOpen()) {
                        sessions.remove(entry.getKey());
                        continue;
                    }
                    try {
                        session.sendMessage(batch.message());
                    } catch (Exception e) {
                        sessions.remove(entry.getKey());
                        closeQuietly(session, CloseStatus.SESSION_NOT_RELIABLE);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ignore) {
            }
        }
    }

    private void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            if (session.isOpen()) {
                session.close(status);
            }
        } catch (Exception ignore) {
        }
    }

    /** 消息包装：type + data */
    public static Map<String, Object> envelope(String type, Object data) {
        return Map.of("type", type, "data", data);
    }
}
