/**
 * @author: tangsky001
 * @date:   2026年11月15日 上午3:04:04.306
 *
 */

package com.PilotACS.common.ws;

import com.PilotACS.common.log.Logs;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 首页概览 WebSocket */
@Component
@RequiredArgsConstructor
public class DashboardWsHandler extends TextWebSocketHandler {

    /** 单会话发送超时（毫秒），超时按慢客户端丢弃消息 */
    private static final int SEND_TIME_LIMIT_MS = 3000;
    /** 单会话发送缓冲上限（字节） */
    private static final int BUFFER_SIZE_LIMIT = 262144;

    /** key = 原始 session id，value = 并发安全装饰后的会话 */
    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        // 装饰后发送线程安全，且慢客户端只会丢帧不会阻塞广播线程
        ConcurrentWebSocketSessionDecorator decorated = new ConcurrentWebSocketSessionDecorator(
                session, SEND_TIME_LIMIT_MS, BUFFER_SIZE_LIMIT,
                ConcurrentWebSocketSessionDecorator.OverflowStrategy.DROP);
        sessions.put(session.getId(), decorated);
        Logs.debug(Logs.Module.SYSTEM, "概览 WebSocket 连接建立", "用户", session.getAttributes().get("username"));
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

    /** 广播消息给所有在线会话 */
    public void broadcast(Object payload) {
        if (sessions.isEmpty()) {
            return;
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            Logs.warn(Logs.Module.SYSTEM, "概览推送消息序列化失败", "原因", e.getMessage());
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

    /** 消息包装：type + data */
    public static Map<String, Object> envelope(String type, Object data) {
        return Map.of("type", type, "data", data);
    }
}
