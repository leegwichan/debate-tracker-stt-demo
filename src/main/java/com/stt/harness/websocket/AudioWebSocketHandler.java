package com.stt.harness.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.stt.harness.audio.AudioStreamDistributor;
import com.stt.harness.model.ControlMessage;
import com.stt.harness.session.SessionManager;
import com.stt.harness.vendor.VendorAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.AbstractWebSocketHandler;

import jakarta.annotation.PostConstruct;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * /ws/audio 핸들러.
 * 브라우저에서 전송하는 바이너리 오디오 스트림과 START/STOP 제어 메시지를 처리한다.
 * AbstractWebSocketHandler를 확장하여 Text + Binary 메시지를 모두 수신할 수 있다.
 */
@Component
public class AudioWebSocketHandler extends AbstractWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(AudioWebSocketHandler.class);

    private final AudioStreamDistributor distributor;
    private final SessionManager sessionManager;
    private final DashboardWebSocketHandler dashboard;
    private final List<VendorAdapter> vendorAdapters;
    private final ObjectMapper objectMapper;

    /** WebSocket 세션 저장 (ENROLL 응답 전송용) */
    private final Map<String, WebSocketSession> activeSessions = new ConcurrentHashMap<>();

    public AudioWebSocketHandler(AudioStreamDistributor distributor,
                                 SessionManager sessionManager,
                                 DashboardWebSocketHandler dashboard,
                                 List<VendorAdapter> vendorAdapters,
                                 ObjectMapper objectMapper) {
        this.distributor = distributor;
        this.sessionManager = sessionManager;
        this.dashboard = dashboard;
        this.vendorAdapters = vendorAdapters;
        this.objectMapper = objectMapper;
    }

    /**
     * 대시보드에서 온 제어 메시지를 이 핸들러의 세션 제어 로직으로 위임하도록 등록한다.
     */
    @PostConstruct
    void registerDashboardControlHandler() {
        dashboard.setControlMessageHandler(this::handleControlMessage);
    }

    private void handleControlMessage(ControlMessage control) {
        switch (control.type()) {
            case ControlMessage.TYPE_START -> {
                String sessionId = control.sessionId();
                if (sessionId == null || sessionId.isBlank()) {
                    log.warn("START message missing sessionId");
                    return;
                }
                log.info("Starting session (from dashboard): {}", sessionId);
                sessionManager.startSession(sessionId, vendorAdapters, distributor, dashboard);
            }
            case ControlMessage.TYPE_STOP -> {
                String activeSessionId = sessionManager.getActiveSessionId();
                if (activeSessionId == null) {
                    log.warn("STOP received but no active session");
                    return;
                }
                log.info("Stopping session (from dashboard): {}", activeSessionId);
                sessionManager.stopSession(activeSessionId, vendorAdapters, distributor, dashboard);
            }
            case ControlMessage.TYPE_ENROLL -> {
                handleEnrollMessage(control);
            }
            default -> log.warn("Unknown control message type: {}", control.type());
        }
    }

    /**
     * ENROLL 메시지 처리.
     * 화자 등록을 수행하고 결과를 WebSocket으로 응답한다.
     */
    private void handleEnrollMessage(ControlMessage control) {
        String name = control.name();
        Integer durationSec = control.durationSec();

        if (name == null || name.isBlank()) {
            log.warn("ENROLL message missing name");
            sendEnrollResponse(false, null, "화자 이름이 없습니다");
            return;
        }

        if (durationSec == null || durationSec <= 0) {
            durationSec = 10; // 기본값 10초
        }

        log.info("Enrolling speaker: name='{}', duration={}초", name, durationSec);

        try {
            AudioStreamDistributor.EnrollmentResult result = distributor.enrollSpeaker(name, durationSec);

            if (result.isSuccess()) {
                log.info("Enrollment success: {} ({}/{})", name, result.successCount(), result.totalCount());
                sendEnrollResponse(true, name, result.message());
            } else {
                log.warn("Enrollment failed: {} - {}", name, result.message());
                sendEnrollResponse(false, name, result.message());
            }

        } catch (Exception e) {
            log.error("Enrollment error: {}", name, e);
            sendEnrollResponse(false, name, "등록 중 에러: " + e.getMessage());
        }
    }

    /**
     * ENROLL 결과를 WebSocket으로 전송.
     */
    private void sendEnrollResponse(boolean success, String name, String message) {
        try {
            Map<String, Object> response = new java.util.HashMap<>();
            response.put("type", success ? "ENROLL_SUCCESS" : "ENROLL_FAILURE");
            if (name != null) {
                response.put("name", name);
            }
            if (message != null) {
                response.put("reason", message);
            }

            String json = objectMapper.writeValueAsString(response);

            // 모든 활성 WebSocket 세션에 전송
            for (WebSocketSession wsSession : activeSessions.values()) {
                if (wsSession.isOpen()) {
                    wsSession.sendMessage(new TextMessage(json));
                }
            }

            log.debug("Sent ENROLL response: {}", json);

        } catch (Exception e) {
            log.error("Failed to send ENROLL response", e);
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        log.info("Audio WebSocket connected: {}", session.getId());
        activeSessions.put(session.getId(), session);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        String payload = message.getPayload();
        log.info("Received audio control message: {}", payload);

        try {
            ControlMessage control = objectMapper.readValue(payload, ControlMessage.class);
            handleControlMessage(control);
        } catch (Exception e) {
            log.error("Failed to parse control message: {}", payload, e);
        }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) throws Exception {
        byte[] audioData = message.getPayload().array();
        distributor.distribute(audioData);
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) throws Exception {
        log.info("Audio WebSocket disconnected: {} (status: {})", session.getId(), status);
        activeSessions.remove(session.getId());

        // 연결이 비정상 종료된 경우, 활성 세션이 있으면 정리
        String activeSessionId = sessionManager.getActiveSessionId();
        if (activeSessionId != null && status != CloseStatus.NORMAL) {
            log.warn("Audio WebSocket closed abnormally, cleaning up session: {}", activeSessionId);
            sessionManager.stopSession(activeSessionId, vendorAdapters, distributor, dashboard);
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) throws Exception {
        log.error("Audio WebSocket transport error: {}", session.getId(), exception);
    }
}
