package com.stt.harness.vendor.deepgram;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Deepgram Nova-3 STT 벤더 어댑터.
 * WebSocket 기반 실시간 전사를 수행한다.
 */
@Component
public class DeepgramAdapter implements VendorAdapter {

    private static final Logger log = LoggerFactory.getLogger(DeepgramAdapter.class);
    private static final String VENDOR_NAME = "deepgram";
    private static final int MAX_RETRIES = 3;
    private static final double SILENCE_THRESHOLD_SEC = 2.0;

    private final VendorProperties.DeepgramConfig config;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicInteger reconnectAttempts = new AtomicInteger(0);

    private WebSocketClient client;
    private Consumer<TranscriptionSegment> segmentCallback;
    private String currentSessionId;
    private boolean enabled = true;

    // Segment merging state
    private String pendingSpeaker;
    private double pendingStart;
    private double pendingEnd;
    private StringBuilder pendingText = new StringBuilder();

    public DeepgramAdapter(VendorProperties vendorProperties) {
        this.config = vendorProperties.deepgram();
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
        resetPendingSegment();
        reconnectAttempts.set(0);
        connect();
    }

    private void connect() {
        try {
            String params = String.join("&",
                    "model=" + (config.model() != null ? config.model() : "nova-3"),
                    "language=" + (config.language() != null ? config.language() : "ko"),
                    "diarize=true",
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
                    log.info("[{}] WebSocket 연결 성공, session={}", VENDOR_NAME, currentSessionId);
                    connected.set(true);
                    reconnectAttempts.set(0);
                }

                @Override
                public void onMessage(String message) {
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

    private void handleMessage(String message) {
        try {
            JsonNode root = mapper.readTree(message);
            String type = root.path("type").asText("");

            if (!"Results".equals(type)) {
                return;
            }

            boolean isFinal = root.path("is_final").asBoolean(false);

            // partial 결과는 무시 — 각 메시지가 발화의 전체 단어를 포함하므로
            // partial을 처리하면 같은 텍스트가 누적되어 "뭐지? 뭐지? 뭐지?" 현상 발생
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

            JsonNode words = firstAlt.path("words");
            if (words.isArray() && !words.isEmpty()) {
                processWords(words);
            } else {
                // Fallback: use top-level start/duration
                double start = root.path("start").asDouble(0);
                double duration = root.path("duration").asDouble(0);
                if (segmentCallback != null) {
                    segmentCallback.accept(new TranscriptionSegment(
                            start, start + duration, "Speaker_0", transcript));
                }
            }
        } catch (Exception e) {
            log.error("[{}] 메시지 파싱 에러: {}", VENDOR_NAME, e.getMessage(), e);
        }
    }

    private void processWords(JsonNode words) {
        // 매 final 메시지마다 pending 초기화 — 각 메시지는 독립적인 발화 단위
        resetPendingSegment();

        for (JsonNode word : words) {
            String speaker = "Speaker_" + word.path("speaker").asInt(0);
            double start = word.path("start").asDouble(0);
            double end = word.path("end").asDouble(0);
            String text = word.path("punctuated_word").asText(word.path("word").asText(""));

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
                pendingText.append(" ").append(text);
            }
        }

        // final 메시지이므로 즉시 flush
        flushPendingSegment();
    }

    private void flushPendingSegment() {
        if (pendingSpeaker != null && pendingText.length() > 0 && segmentCallback != null) {
            segmentCallback.accept(new TranscriptionSegment(
                    pendingStart, pendingEnd, pendingSpeaker, pendingText.toString()));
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
                client.send(ByteBuffer.wrap(new byte[0]));
                Thread.sleep(500);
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
