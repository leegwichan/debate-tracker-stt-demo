package com.stt.harness.vendor.soniox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stt.harness.config.VendorProperties;
import com.stt.harness.model.TranscriptionSegment;
import com.stt.harness.vendor.VendorAdapter;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Soniox STT 벤더 어댑터.
 * 공식 예제 기준: wss://stt-rt.soniox.com/transcribe-websocket
 * - 모델: stt-rt-v4
 * - 설정: enable_speaker_diarization, enable_endpoint_detection, audio_format
 * - 응답: tokens[] (text, is_final, speaker) + finished
 * - 종료: 빈 문자열 ""
 */
@Component
public class SonioxAdapter implements VendorAdapter {

    private static final Logger log = LoggerFactory.getLogger(SonioxAdapter.class);
    private static final String VENDOR_NAME = "soniox";
    private static final int MAX_RETRIES = 3;
    private static final double SILENCE_THRESHOLD_SEC = 2.0;

    private final VendorProperties.SonioxConfig config;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicInteger reconnectAttempts = new AtomicInteger(0);

    private WebSocketClient client;
    private Consumer<TranscriptionSegment> segmentCallback;
    private String currentSessionId;
    private boolean enabled = true;

    // 세그먼트 병합 상태
    private String pendingSpeaker;
    private double pendingStart;
    private double pendingEnd;
    private StringBuilder pendingText = new StringBuilder();

    // Soniox는 토큰에 타임스탬프를 제공하지 않으므로 경과 시간 기반 추적
    private long sessionStartTimeMs;
    private double lastTokenTimeSec;

    public SonioxAdapter(VendorProperties vendorProperties) {
        this.config = vendorProperties.soniox();
        if (config == null || !config.enabled() || config.apiKey() == null
                || config.apiKey().isBlank() || config.apiKey().equals("your-key-here")) {
            log.warn("[{}] API 키 미설정, 이 벤더를 비활성화합니다", VENDOR_NAME);
            enabled = false;
        }
    }

    @Override
    public String getVendorName() {
        return VENDOR_NAME;
    }

    @Override
    public void startStreaming(String sessionId, Consumer<TranscriptionSegment> onSegment) {
        if (!enabled) {
            log.warn("[{}] 비활성화 상태, 스트리밍을 시작하지 않습니다", VENDOR_NAME);
            return;
        }
        this.segmentCallback = onSegment;
        this.currentSessionId = sessionId;
        this.sessionStartTimeMs = System.currentTimeMillis();
        this.lastTokenTimeSec = 0;
        resetPendingSegment();
        reconnectAttempts.set(0);
        connect();
    }

    private void connect() {
        try {
            // 공식 예제 기준 URL
            String endpoint = "wss://stt-rt.soniox.com/transcribe-websocket";

            URI uri = new URI(endpoint);

            client = new WebSocketClient(uri) {
                @Override
                public void onOpen(ServerHandshake handshake) {
                    log.info("[{}] WebSocket 연결 성공, session={}", VENDOR_NAME, currentSessionId);
                    sendConfigMessage();
                }

                @Override
                public void onMessage(String message) {
                    // 정상 메시지 수신 = 연결 성공
                    if (!connected.get()) {
                        connected.set(true);
                        reconnectAttempts.set(0);
                    }
                    handleMessage(message);
                }

                @Override
                public void onClose(int code, String reason, boolean remote) {
                    log.info("[{}] WebSocket 연결 종료: code={}, reason={}, remote={}",
                            VENDOR_NAME, code, reason, remote);
                    connected.set(false);
                    if (remote && segmentCallback != null && reconnectAttempts.get() < MAX_RETRIES) {
                        attemptReconnect();
                    }
                }

                @Override
                public void onError(Exception ex) {
                    log.error("[{}] WebSocket 에러: {}", VENDOR_NAME, ex.getMessage(), ex);
                    connected.set(false);
                }
            };

            client.connect();
        } catch (Exception e) {
            log.error("[{}] WebSocket 연결 실패: {}", VENDOR_NAME, e.getMessage(), e);
            connected.set(false);
        }
    }

    /**
     * 공식 예제 기준 설정 메시지.
     * 필드명: model, enable_speaker_diarization, enable_endpoint_detection,
     *         audio_format, sample_rate, num_channels, language_hints
     */
    private void sendConfigMessage() {
        try {
            ObjectNode configNode = mapper.createObjectNode();
            configNode.put("api_key", config.apiKey());
            configNode.put("model", "stt-rt-v4");

            // 한국어 힌트
            configNode.putArray("language_hints").add("ko");
            configNode.put("enable_language_identification", false);

            // 화자분리 활성화
            configNode.put("enable_speaker_diarization", true);

            // 엔드포인트 감지 비활성화 — true면 <end> 토큰이 세그먼트로 출력됨
            configNode.put("enable_endpoint_detection", false);

            // 오디오 포맷 (PCM 16kHz mono)
            configNode.put("audio_format", "pcm_s16le");
            configNode.put("sample_rate", 16000);
            configNode.put("num_channels", 1);

            String configJson = mapper.writeValueAsString(configNode);
            client.send(configJson);
            log.info("[{}] 설정 메시지 전송 완료: model=stt-rt-v4, diarization=true", VENDOR_NAME);
        } catch (Exception e) {
            log.error("[{}] 설정 메시지 전송 실패: {}", VENDOR_NAME, e.getMessage(), e);
        }
    }

    private void attemptReconnect() {
        int attempt = reconnectAttempts.incrementAndGet();
        if (attempt > MAX_RETRIES) {
            log.error("[{}] 재연결 실패, 최대 시도 초과 ({}회)", VENDOR_NAME, MAX_RETRIES);
            connected.set(false);
            return;
        }
        log.info("[{}] 재연결 시도 {}/{}", VENDOR_NAME, attempt, MAX_RETRIES);
        try {
            Thread.sleep(attempt * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        connect();
    }

    /**
     * 공식 예제 기준 응답 파싱.
     * 응답 구조: { "tokens": [{text, is_final, speaker, ...}], "finished": bool }
     * 에러 시: { "error_code": "...", "error_message": "..." }
     */
    private void handleMessage(String message) {
        try {
            JsonNode root = mapper.readTree(message);

            // 에러 체크 — 402(잔액 부족) 등 API 에러 시 재연결 중단
            if (root.has("error_code")) {
                String errorCode = root.path("error_code").asText();
                String errorMsg = root.path("error_message").asText();
                log.error("[{}] API 에러: code={}, message={}", VENDOR_NAME, errorCode, errorMsg);
                // 재연결해도 같은 에러이므로 콜백 해제하여 재연결 방지
                segmentCallback = null;
                connected.set(false);
                reconnectAttempts.set(MAX_RETRIES + 1); // 재연결 차단
                return;
            }

            // 정상 데이터 수신 확인 후에만 connected 설정
            if (!connected.get()) {
                connected.set(true);
                reconnectAttempts.set(0);
            }

            // finished 체크
            if (root.path("finished").asBoolean(false)) {
                log.info("[{}] 세션 완료 수신", VENDOR_NAME);
                flushPendingSegment();
                return;
            }

            // tokens 배열 처리
            JsonNode tokens = root.path("tokens");
            if (!tokens.isArray() || tokens.isEmpty()) {
                return;
            }

            processTokens(tokens);
        } catch (Exception e) {
            log.error("[{}] 메시지 파싱 에러: {}", VENDOR_NAME, e.getMessage(), e);
        }
    }

    private void processTokens(JsonNode tokens) {
        double currentTimeSec = (System.currentTimeMillis() - sessionStartTimeMs) / 1000.0;

        for (JsonNode token : tokens) {
            boolean isFinal = token.path("is_final").asBoolean(false);

            // final 토큰만 처리 — non-final을 누적하면 중복 발생
            if (!isFinal) {
                continue;
            }

            String text = token.path("text").asText("");
            if (text.isEmpty() || text.isBlank() || text.startsWith("<")) {
                continue; // 빈 텍스트 및 메타 토큰(<end> 등) 건너뜀
            }

            // 화자 정보
            int speakerIdx = token.path("speaker").asInt(-1);
            String speaker = speakerIdx >= 0 ? "Speaker_" + speakerIdx : "Speaker_0";

            // Soniox 토큰에 start_ms/end_ms가 있으면 사용, 없으면 경과 시간 기반
            double start, end;
            if (token.has("start_ms")) {
                start = token.path("start_ms").asDouble(0) / 1000.0;
                end = token.path("end_ms").asDouble(0) / 1000.0;
            } else {
                start = lastTokenTimeSec;
                end = currentTimeSec;
            }
            lastTokenTimeSec = end;

            // 세그먼트 병합
            if (pendingSpeaker == null) {
                pendingSpeaker = speaker;
                pendingStart = start;
                pendingEnd = end;
                pendingText.setLength(0);
                pendingText.append(text);
            } else if (!speaker.equals(pendingSpeaker) || (start - pendingEnd) >= SILENCE_THRESHOLD_SEC) {
                flushPendingSegment();
                pendingSpeaker = speaker;
                pendingStart = start;
                pendingEnd = end;
                pendingText.setLength(0);
                pendingText.append(text);
            } else {
                pendingEnd = end;
                pendingText.append(text); // Soniox 토큰은 공백을 포함할 수 있으므로 그대로 이어붙임
            }
        }

        // final 토큰이 있었으면 flush
        if (pendingText.length() > 0) {
            flushPendingSegment();
        }
    }

    private void flushPendingSegment() {
        if (pendingSpeaker != null && pendingText.length() > 0 && segmentCallback != null) {
            String text = pendingText.toString().trim();
            if (!text.isEmpty()) {
                segmentCallback.accept(new TranscriptionSegment(
                        pendingStart, pendingEnd, pendingSpeaker, text));
            }
        }
        resetPendingSegment();
    }

    private void resetPendingSegment() {
        pendingSpeaker = null;
        pendingStart = 0;
        pendingEnd = 0;
        pendingText.setLength(0);
    }

    @Override
    public void sendAudioChunk(byte[] pcmData) {
        if (!enabled || !connected.get() || client == null) {
            return;
        }
        try {
            client.send(ByteBuffer.wrap(pcmData));
        } catch (Exception e) {
            log.error("[{}] 오디오 전송 에러: {}", VENDOR_NAME, e.getMessage(), e);
        }
    }

    @Override
    public void stopStreaming() {
        log.info("[{}] stopStreaming called", VENDOR_NAME);
        // 먼저 콜백 해제 → onClose에서 재연결 방지
        segmentCallback = null;
        flushPendingSegment();
        if (client != null && connected.get()) {
            try {
                client.send("");
                Thread.sleep(1000);
            } catch (Exception e) {
                log.warn("[{}] 종료 시그널 전송 에러: {}", VENDOR_NAME, e.getMessage());
            }
            try {
                client.close();
            } catch (Exception e) {
                log.warn("[{}] WebSocket 닫기 에러: {}", VENDOR_NAME, e.getMessage());
            }
        }
        connected.set(false);
        currentSessionId = null;
    }

    @Override
    public boolean isConnected() {
        return connected.get();
    }
}
