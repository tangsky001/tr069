/**
 * @author: tangsky001
 * @date:   2026年11月19日
 *
 */

package com.PilotACS.common.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/** 实时日志 WebSocket */
@Component
public class RealtimeLogWsHandler extends TextWebSocketHandler {

    /** 新会话补发的日志条数 */
    private static final int BACKLOG_SIZE = 500;
    /** 单会话发送超时（毫秒），超时按慢客户端丢弃消息 */
    private static final int SEND_TIME_LIMIT_MS = 3000;
    /** 单会话发送缓冲上限（字节） */
    private static final int BUFFER_SIZE_LIMIT = 262144;

    /** key = 原始 session id，value = 并发安全装饰后的会话 */
    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    /** 最近日志环形缓冲 */
    private final Deque<Map<String, Object>> backlog = new ArrayDeque<>(BACKLOG_SIZE);
    private final ObjectMapper objectMapper;

    public RealtimeLogWsHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws IOException {
        // 装饰后发送线程安全，且慢客户端只会丢帧不会阻塞日志推送线程
        ConcurrentWebSocketSessionDecorator decorated = new ConcurrentWebSocketSessionDecorator(
                session, SEND_TIME_LIMIT_MS, BUFFER_SIZE_LIMIT,
                ConcurrentWebSocketSessionDecorator.OverflowStrategy.DROP);
        sessions.put(session.getId(), decorated);
        List<Map<String, Object>> snapshot;
        synchronized (backlog) {
            snapshot = new ArrayList<>(backlog);
        }
        try {
            decorated.sendMessage(new TextMessage(objectMapper.writeValueAsString(
                    Map.of("type", "realtime-log-backlog", "data", snapshot))));
        } catch (Exception e) {
            sessions.remove(session.getId());
            closeQuietly(decorated, CloseStatus.SERVER_ERROR);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        sessions.remove(session.getId());
    }

    /** 关闭服务前断开所有会话，避免线程与连接泄漏 */
    @PreDestroy
    public void shutdown() {
        for (WebSocketSession s : sessions.values()) {
            closeQuietly(s, CloseStatus.GOING_AWAY);
        }
        sessions.clear();
    }

    /** 推送一行日志并写入环形缓冲 */
    public void publish(String level, String text) {
        Map<String, Object> line = Map.of("text", text, "level", level);
        synchronized (backlog) {
            if (backlog.size() >= BACKLOG_SIZE) {
                backlog.pollFirst();
            }
            backlog.addLast(line);
        }
        if (sessions.isEmpty()) {
            return;
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(Map.of("type", "realtime-log", "data", line));
        } catch (Exception e) {
            return;
        }
        TextMessage message = new TextMessage(json);
        for (Map.Entry<String, WebSocketSession> entry : sessions.entrySet()) {
            WebSocketSession session = entry.getValue();
            if (!session.isOpen()) {
                sessions.remove(entry.getKey());
                continue;
            }
            try {
                session.sendMessage(message);
            } catch (Exception e) {
                sessions.remove(entry.getKey());
                closeQuietly(session, CloseStatus.SESSION_NOT_RELIABLE);
            }
        }
    }

    /** 按令牌 ID 关闭会话（会话撤销时调用） */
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

    /** 按用户关闭会话（用户级撤销时调用） */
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

    private void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            if (session.isOpen()) {
                session.close(status);
            }
        } catch (Exception ignored) {
        }
    }
}
