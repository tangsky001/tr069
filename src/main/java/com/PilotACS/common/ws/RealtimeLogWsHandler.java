/**
 * @author: tangsky001
 * @date:   2026年11月19日
 *
 */

package com.PilotACS.common.ws;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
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
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 实时日志 WebSocket（异步有界派发，隔离业务日志线程与慢客户端） */
@Component
public class RealtimeLogWsHandler extends TextWebSocketHandler {

    /** 新会话补发的日志条数 */
    private static final int BACKLOG_SIZE = 500;
    private static final int SEND_TIME_LIMIT_MS = 3000;
    private static final int BUFFER_SIZE_LIMIT = 256 * 1024;
    private static final int QUEUE_CAPACITY = 1024;

    private final Map<String, WebSocketSession> sessions = new ConcurrentHashMap<>();
    /** 最近日志环形缓冲 */
    private final Deque<Map<String, Object>> backlog = new ArrayDeque<>(BACKLOG_SIZE);
    private final BlockingQueue<TextMessage> dispatchQueue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
    private final ObjectMapper objectMapper;
    private volatile boolean running = true;
    private ExecutorService dispatcher;

    public RealtimeLogWsHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @PostConstruct
    public void startDispatcher() {
        dispatcher = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "ws-realtime-log-dispatcher");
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
    public void afterConnectionEstablished(WebSocketSession session) throws IOException {
        WebSocketSession decorated = new ConcurrentWebSocketSessionDecorator(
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

    /** 推送一行日志并写入环形缓冲（非阻塞入队，满载丢弃实时副本不影响文件日志） */
    public void publish(String level, String text) {
        Map<String, Object> line = Map.of("text", text, "level", level);
        synchronized (backlog) {
            if (backlog.size() >= BACKLOG_SIZE) {
                backlog.pollFirst();
            }
            backlog.addLast(line);
        }
        if (sessions.isEmpty() || !running) {
            return;
        }
        String json;
        try {
            json = objectMapper.writeValueAsString(Map.of("type", "realtime-log", "data", line));
        } catch (Exception e) {
            return;
        }
        dispatchQueue.offer(new TextMessage(json));
    }

    /** 会话注销/撤权时主动踢出对应 WS */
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

    /** 用户禁用/改角色/改密时踢出该用户全部 WS */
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
                TextMessage msg = dispatchQueue.take();
                for (Map.Entry<String, WebSocketSession> entry : sessions.entrySet()) {
                    WebSocketSession session = entry.getValue();
                    if (!session.isOpen()) {
                        sessions.remove(entry.getKey());
                        continue;
                    }
                    try {
                        session.sendMessage(msg);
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
}
