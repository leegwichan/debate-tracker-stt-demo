package com.stt.harness.vendor.voiceprint;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stt.harness.config.VendorProperties;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Deepgram Nova-3 + 보이스 프린트 화자 식별 어댑터.
 *
 * Deepgram STT로 텍스트 + 타임스탬프를 받고,
 * voice_print_server.py로 화자 이름을 매칭한다.
 *
 * 기존 DeepgramAdapter와 달리 diarize=false로 설정하여
 * Deepgram 자체 화자 분리를 비활성화하고 보이스 프린트 기반 식별만 사용한다.
 */
@Component
@ConditionalOnProperty(name = "stt.vendors.deepgramVoiceprint.enabled", havingValue = "true", matchIfMissing = false)
public class DeepgramVoicePrintAdapter extends VoicePrintAdapterBase {

    private static final Logger log = LoggerFactory.getLogger(DeepgramVoicePrintAdapter.class);
    private static final String VENDOR_NAME = "deepgram-voiceprint";
    private static final int MAX_RETRIES = 3;

    private final VendorProperties.DeepgramVoicePrintConfig config;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicBoolean sttConnected = new AtomicBoolean(false);
    private final AtomicInteger reconnectAttempts = new AtomicInteger(0);
    private boolean enabled = true;

    private WebSocketClient client;

    public DeepgramVoicePrintAdapter(VendorProperties vendorProperties) {
        super(
            VENDOR_NAME,
            "ws://localhost:7009",  // voice_print_server.py 포트 (deepgram용)
            20_000  // 20초 병합 타임아웃
        );

        this.config = vendorProperties.deepgramVoiceprint();
        log.info("[{}] 어댑터 인스턴스 생성, config: {}", VENDOR_NAME, config);
        if (config == null || !config.enabled() || config.apiKey() == null
                || config.apiKey().isBlank() || config.apiKey().equals("your-key-here")) {
            log.warn("[{}] Deepgram API 키 미설정, 비활성화", VENDOR_NAME);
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

        reconnectAttempts.set(0);
        connectStt();
    }

    private void connectStt() {
        try {
            // diarize=false로 설정하여 Deepgram 화자 분리 비활성화
            String params = String.join("&",
                    "model=" + (config.model() != null ? config.model() : "nova-3"),
                    "language=" + (config.language() != null ? config.language() : "ko"),
                    "diarize=false",  // 보이스 프린트 사용, Deepgram 화자분리 비활성화
                    "punctuate=true",
                    "smart_format=" + config.smartFormat(),
                    "encoding=linear16",
                    "sample_rate=16000",
                    "channels=1",
                    "interim_results=true",
                    "utterance_end_ms=" + (config.utteranceEndMs() > 0 ? config.utteranceEndMs() : 1500),
                    "no_delay=true",
                    "endpointing=" + (config.endpointingMs() > 0 ? config.endpointingMs() : 300)
            );

            URI uri = new URI("wss://api.deepgram.com/v1/listen?" + params);
            Map<String, String> headers = Map.of("Authorization", "Token " + config.apiKey());

            client = new WebSocketClient(uri, headers) {
                @Override
                public void onOpen(ServerHandshake handshake) {
                    log.info("[{}] Deepgram STT 연결 성공", VENDOR_NAME);
                    sttConnected.set(true);
                    reconnectAttempts.set(0);
                }

                @Override
                public void onMessage(String message) {
                    handleMessage(message);
                }

                @Override
                public void onClose(int code, String reason, boolean remote) {
                    log.info("[{}] Deepgram STT 종료: code={}, reason={}, remote={}",
                            VENDOR_NAME, code, reason, remote);
                    sttConnected.set(false);
                    if (remote && segmentCallback != null && reconnectAttempts.get() < MAX_RETRIES) {
                        attemptReconnect();
                    }
                }

                @Override
                public void onError(Exception ex) {
                    log.error("[{}] Deepgram STT 에러: {}", VENDOR_NAME, ex.getMessage());
                    sttConnected.set(false);
                }
            };

            client.connect();

        } catch (Exception e) {
            log.error("[{}] Deepgram STT 연결 실패: {}", VENDOR_NAME, e.getMessage(), e);
            sttConnected.set(false);
        }
    }

    private void attemptReconnect() {
        int attempt = reconnectAttempts.incrementAndGet();
        if (attempt > MAX_RETRIES) {
            log.error("[{}] Deepgram STT 재연결 실패, 최대 시도 초과 ({}회)", VENDOR_NAME, MAX_RETRIES);
            sttConnected.set(false);
            return;
        }
        log.info("[{}] Deepgram STT 재연결 시도 {}/{}", VENDOR_NAME, attempt, MAX_RETRIES);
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
            String type = root.path("type").asText("");

            if (!"Results".equals(type)) {
                return;
            }

            boolean isFinal = root.path("is_final").asBoolean(false);

            // partial 결과는 무시 — final만 처리
            if (!isFinal) {
                return;
            }

            JsonNode alternatives = root.path("channel").path("alternatives");
            if (!alternatives.isArray() || alternatives.isEmpty()) {
                return;
            }

            JsonNode firstAlt = alternatives.get(0);
            String transcript = firstAlt.path("transcript").asText("");
            if (transcript.isEmpty()) {
                return;
            }

            // 타임스탬프 추출
            double startSec;
            double endSec;

            JsonNode words = firstAlt.path("words");
            if (words.isArray() && !words.isEmpty()) {
                // words 배열에서 첫 단어와 마지막 단어의 시간 사용
                startSec = words.get(0).path("start").asDouble(0);
                endSec = words.get(words.size() - 1).path("end").asDouble(0);
            } else {
                // Fallback: top-level start/duration 사용
                startSec = root.path("start").asDouble(0);
                double duration = root.path("duration").asDouble(0);
                endSec = startSec + duration;
            }

            // 베이스 클래스의 병합 로직으로 전달
            onSttResult(transcript, startSec, endSec);

            log.debug("[{}] STT 결과: '{}' [{}-{}]", VENDOR_NAME, transcript, startSec, endSec);

        } catch (Exception e) {
            log.error("[{}] Deepgram STT 메시지 파싱 에러: {}", VENDOR_NAME, e.getMessage());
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
            log.error("[{}] Deepgram STT 오디오 전송 에러: {} - {}",
                VENDOR_NAME, e.getClass().getSimpleName(), e.getMessage(), e);
            sttConnected.set(false);
        }
    }

    @Override
    protected void stopSttStreaming() {
        log.info("[{}] Deepgram STT 중지", VENDOR_NAME);

        // 재연결 중단 - 세그먼트 콜백을 먼저 제거하여 onClose 시 재연결 방지
        segmentCallback = null;
        sttConnected.set(false);

        if (client != null) {
            try {
                // 종료 시그널 전송
                client.send(ByteBuffer.wrap(new byte[0]));
                Thread.sleep(500);
            } catch (Exception e) {
                log.warn("[{}] Deepgram STT 종료 시그널 전송 에러: {}", VENDOR_NAME, e.getMessage());
            }
            try {
                client.close();
            } catch (Exception e) {
                log.warn("[{}] Deepgram STT WebSocket 닫기 에러: {}", VENDOR_NAME, e.getMessage());
            }
        }

        client = null;
    }

    @Override
    protected boolean isSttConnected() {
        return sttConnected.get() && enabled;
    }
}
