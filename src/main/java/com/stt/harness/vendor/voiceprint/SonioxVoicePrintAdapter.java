package com.stt.harness.vendor.voiceprint;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.stt.harness.config.VendorProperties;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Soniox STT + 보이스 프린트 화자 식별 어댑터.
 *
 * Soniox STT로 텍스트 + 타임스탬프를 받고,
 * voice_print_server.py로 화자 이름을 매칭한다.
 *
 * 기존 SonioxAdapter와 달리 enable_speaker_diarization=false로 설정하여
 * Soniox 자체 화자 분리를 비활성화하고 보이스 프린트 기반 식별만 사용한다.
 */
@Component
@ConditionalOnProperty(name = "stt.vendors.sonioxVoiceprint.enabled", havingValue = "true", matchIfMissing = false)
public class SonioxVoicePrintAdapter extends VoicePrintAdapterBase {

    private static final Logger log = LoggerFactory.getLogger(SonioxVoicePrintAdapter.class);
    private static final String VENDOR_NAME = "soniox-voiceprint";
    private static final int MAX_RETRIES = 3;

    private final VendorProperties.SonioxVoicePrintConfig config;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicBoolean sttConnected = new AtomicBoolean(false);
    private final AtomicInteger reconnectAttempts = new AtomicInteger(0);
    private boolean enabled = true;

    private WebSocketClient client;

    // Soniox는 토큰에 타임스탬프를 제공하지 않을 수 있으므로 경과 시간 기반 추적
    private long sessionStartTimeMs;
    private double lastTokenTimeSec;

    public SonioxVoicePrintAdapter(VendorProperties vendorProperties) {
        super(
            VENDOR_NAME,
            "ws://localhost:7010",  // voice_print_server.py 포트 (soniox용)
            20_000  // 20초 병합 타임아웃
        );

        this.config = vendorProperties.sonioxVoiceprint();
        log.info("[{}] 어댑터 인스턴스 생성, config: {}", VENDOR_NAME, config);
        if (config == null || !config.enabled() || config.apiKey() == null
                || config.apiKey().isBlank() || config.apiKey().equals("your-key-here")) {
            log.warn("[{}] Soniox API 키 미설정, 비활성화", VENDOR_NAME);
            enabled = false;
        } else {
            log.info("[{}] 어댑터 활성화됨", VENDOR_NAME);
        }
    }

    @Override
    protected void startSttStreaming(String sessionId) {
        if (!enabled) {
            log.warn("[{}] 비활성화 상태, STT 스트리밍 시작 불가", VENDOR_NAME);
            return;
        }

        this.sessionStartTimeMs = System.currentTimeMillis();
        this.lastTokenTimeSec = 0;
        reconnectAttempts.set(0);
        connectStt();
    }

    private void connectStt() {
        try {
            String endpoint = "wss://stt-rt.soniox.com/transcribe-websocket";
            URI uri = new URI(endpoint);

            client = new WebSocketClient(uri) {
                @Override
                public void onOpen(ServerHandshake handshake) {
                    log.info("[{}] Soniox STT 연결 성공", VENDOR_NAME);
                    sendConfigMessage();
                }

                @Override
                public void onMessage(String message) {
                    // 정상 메시지 수신 = 연결 성공
                    if (!sttConnected.get()) {
                        sttConnected.set(true);
                        reconnectAttempts.set(0);
                    }
                    handleMessage(message);
                }

                @Override
                public void onClose(int code, String reason, boolean remote) {
                    log.info("[{}] Soniox STT 종료: code={}, reason={}, remote={}",
                            VENDOR_NAME, code, reason, remote);
                    sttConnected.set(false);
                    if (remote && segmentCallback != null && reconnectAttempts.get() < MAX_RETRIES) {
                        attemptReconnect();
                    }
                }

                @Override
                public void onError(Exception ex) {
                    log.error("[{}] Soniox STT 에러: {}", VENDOR_NAME, ex.getMessage());
                    sttConnected.set(false);
                }
            };

            client.connect();

        } catch (Exception e) {
            log.error("[{}] Soniox STT 연결 실패: {}", VENDOR_NAME, e.getMessage(), e);
            sttConnected.set(false);
        }
    }

    /**
     * Soniox 설정 메시지 전송.
     * enable_speaker_diarization=false로 설정하여 보이스 프린트만 사용.
     */
    private void sendConfigMessage() {
        try {
            ObjectNode configNode = mapper.createObjectNode();
            configNode.put("api_key", config.apiKey());
            configNode.put("model", "stt-rt-v4");

            // 한국어 힌트
            configNode.putArray("language_hints").add("ko");
            configNode.put("enable_language_identification", false);

            // 화자분리 비활성화 (보이스 프린트 사용)
            configNode.put("enable_speaker_diarization", false);

            // 엔드포인트 감지 비활성화
            configNode.put("enable_endpoint_detection", false);

            // 오디오 포맷 (PCM 16kHz mono)
            configNode.put("audio_format", "pcm_s16le");
            configNode.put("sample_rate", 16000);
            configNode.put("num_channels", 1);

            String configJson = mapper.writeValueAsString(configNode);
            client.send(configJson);
            log.info("[{}] 설정 메시지 전송 완료: model=stt-rt-v4, diarization=false", VENDOR_NAME);

        } catch (Exception e) {
            log.error("[{}] Soniox STT 설정 메시지 전송 실패: {}", VENDOR_NAME, e.getMessage(), e);
        }
    }

    private void attemptReconnect() {
        int attempt = reconnectAttempts.incrementAndGet();
        if (attempt > MAX_RETRIES) {
            log.error("[{}] Soniox STT 재연결 실패, 최대 시도 초과 ({}회)", VENDOR_NAME, MAX_RETRIES);
            sttConnected.set(false);
            return;
        }
        log.info("[{}] Soniox STT 재연결 시도 {}/{}", VENDOR_NAME, attempt, MAX_RETRIES);
        try {
            Thread.sleep(attempt * 1000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        connectStt();
    }

    private void handleMessage(String message) {
        try {
            JsonNode root = mapper.readTree(message);

            // 에러 체크
            if (root.has("error_code")) {
                String errorCode = root.path("error_code").asText();
                String errorMsg = root.path("error_message").asText();
                log.error("[{}] Soniox STT API 에러: code={}, message={}", VENDOR_NAME, errorCode, errorMsg);
                segmentCallback = null;
                sttConnected.set(false);
                reconnectAttempts.set(MAX_RETRIES + 1);
                return;
            }

            // finished 체크
            if (root.path("finished").asBoolean(false)) {
                log.info("[{}] Soniox STT 세션 완료 수신", VENDOR_NAME);
                return;
            }

            // tokens 배열 처리
            JsonNode tokens = root.path("tokens");
            if (!tokens.isArray() || tokens.isEmpty()) {
                return;
            }

            processTokens(tokens);

        } catch (Exception e) {
            log.error("[{}] Soniox STT 메시지 파싱 에러: {}", VENDOR_NAME, e.getMessage());
        }
    }

    private void processTokens(JsonNode tokens) {
        double currentTimeSec = (System.currentTimeMillis() - sessionStartTimeMs) / 1000.0;

        // 세그먼트 단위로 수집
        StringBuilder segmentText = new StringBuilder();
        double segmentStart = lastTokenTimeSec;
        double segmentEnd = lastTokenTimeSec;

        for (JsonNode token : tokens) {
            boolean isFinal = token.path("is_final").asBoolean(false);

            // final 토큰만 처리
            if (!isFinal) {
                continue;
            }

            String text = token.path("text").asText("");
            if (text.isEmpty() || text.isBlank() || text.startsWith("<")) {
                continue;
            }

            // 타임스탬프
            double start, end;
            if (token.has("start_ms")) {
                start = token.path("start_ms").asDouble(0) / 1000.0;
                end = token.path("end_ms").asDouble(0) / 1000.0;
            } else {
                start = lastTokenTimeSec;
                end = currentTimeSec;
            }
            lastTokenTimeSec = end;

            // 첫 토큰이면 시작 시간 설정
            if (segmentText.length() == 0) {
                segmentStart = start;
            }

            segmentEnd = end;
            segmentText.append(text);
        }

        // 수집된 세그먼트가 있으면 베이스 클래스로 전달
        if (segmentText.length() > 0) {
            String text = segmentText.toString().trim();
            if (!text.isEmpty()) {
                // 베이스 클래스의 병합 로직으로 전달
                onSttResult(text, segmentStart, segmentEnd);
                log.debug("[{}] STT 결과: '{}' [{}-{}]", VENDOR_NAME, text, segmentStart, segmentEnd);
            }
        }
    }

    @Override
    protected void sendAudioToStt(byte[] pcmData) {
        if (!enabled) {
            log.debug("[{}] 비활성화 상태, 오디오 전송 스킵", VENDOR_NAME);
            return;
        }
        if (!sttConnected.get()) {
            log.debug("[{}] STT 미연결 상태, 오디오 전송 스킵", VENDOR_NAME);
            return;
        }
        if (client == null) {
            log.warn("[{}] WebSocket 클라이언트가 null, 오디오 전송 불가", VENDOR_NAME);
            sttConnected.set(false);
            return;
        }
        if (!client.isOpen()) {
            log.warn("[{}] WebSocket 연결이 닫혀있음, 오디오 전송 불가", VENDOR_NAME);
            sttConnected.set(false);
            return;
        }

        try {
            client.send(ByteBuffer.wrap(pcmData));
        } catch (Exception e) {
            log.error("[{}] Soniox STT 오디오 전송 에러: {} - {}",
                VENDOR_NAME, e.getClass().getSimpleName(), e.getMessage(), e);
            sttConnected.set(false);
        }
    }

    @Override
    protected void stopSttStreaming() {
        log.info("[{}] Soniox STT 중지", VENDOR_NAME);

        // 재연결 중단 - 세그먼트 콜백을 먼저 제거하여 onClose 시 재연결 방지
        segmentCallback = null;
        sttConnected.set(false);
        reconnectAttempts.set(MAX_RETRIES + 1);  // 재연결 완전 차단

        if (client != null) {
            try {
                // 종료 시그널 전송 (빈 문자열)
                client.send("");
                Thread.sleep(1000);
            } catch (Exception e) {
                log.warn("[{}] Soniox STT 종료 시그널 전송 에러: {}", VENDOR_NAME, e.getMessage());
            }
            try {
                client.close();
            } catch (Exception e) {
                log.warn("[{}] Soniox STT WebSocket 닫기 에러: {}", VENDOR_NAME, e.getMessage());
            }
        }

        client = null;
    }

    @Override
    protected boolean isSttConnected() {
        return sttConnected.get() && enabled;
    }
}
