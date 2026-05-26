package com.stt.harness.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stt.harness.model.ControlMessage;
import com.stt.harness.model.WebSocketMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;

/**
 * /ws/dashboard 핸들러.
 * 대시보드 브라우저에 전사 결과를 실시간으로 푸시한다.
 * 대시보드에서 보내는 START/STOP 제어 메시지도 수신하여 처리한다.
 */
@Component
public class DashboardWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(DashboardWebSocketHandler.class);

    private final Set<WebSocketSession> sessions = new CopyOnWriteArraySet<>();
    private final ObjectMapper objectMapper;

    /** 대시보드에서 온 제어 메시지를 처리할 콜백 (순환 참조 방지용 late-binding) */
    private volatile ControlMessageHandler controlMessageHandler;

    public DashboardWebSocketHandler(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 제어 메시지 처리 콜백을 등록한다.
     * AudioWebSocketHandler 초기화 후 호출하여 순환 참조를 방지한다.
     */
    public void setControlMessageHandler(ControlMessageHandler handler) {
        this.controlMessageHandler = handler;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        sessions.add(session);
        log.info("Dashboard WebSocket connected: {}", session.getId());
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        String payload = message.getPayload();
        log.info("Received dashboard message: {}", payload);

        try {
            ControlMessage control = objectMapper.readValue(payload, ControlMessage.class);

            if (controlMessageHandler != null) {
                controlMessageHandler.handleControl(control);
            } else {
                log.warn("No control message handler registered, ignoring: {}", payload);
            }
        } catch (Exception e) {
            log.error("Failed to parse dashboard control message: {}", payload, e);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
        sessions.remove(session);
        log.info("Dashboard WebSocket disconnected: {} (status: {})", session.getId(), status);
    }

    /**
     * 모든 연결된 대시보드 클라이언트에 메시지를 브로드캐스트한다.
     * 4개 벤더가 동시에 결과를 보내므로 session별로 동기화하여
     * IllegalStateException (TEXT_PARTIAL_WRITING) 방지.
     *
     * @param message 전송할 WebSocket 메시지
     */
    public void broadcast(WebSocketMessage message) {
        try {
            String json = objectMapper.writeValueAsString(message);
            TextMessage textMessage = new TextMessage(json);
            for (WebSocketSession session : sessions) {
                if (session.isOpen()) {
                    try {
                        synchronized (session) {
                            session.sendMessage(textMessage);
                        }
                    } catch (IOException e) {
                        log.error("Failed to send message to dashboard session: {}", session.getId(), e);
                    }
                }
            }
        } catch (IOException e) {
            log.error("Failed to serialize WebSocket message", e);
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) throws Exception {
        log.error("Dashboard WebSocket transport error: {}", session.getId(), exception);
    }

    /**
     * 대시보드에서 수신한 제어 메시지를 처리하기 위한 함수형 인터페이스.
     */
    @FunctionalInterface
    public interface ControlMessageHandler {
        void handleControl(ControlMessage control);
    }
}
