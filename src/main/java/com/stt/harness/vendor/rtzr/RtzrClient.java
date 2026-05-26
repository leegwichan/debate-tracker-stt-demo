package com.stt.harness.vendor.rtzr;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * RTZR(리턴제로) 스트리밍 STT WebSocket 클라이언트.
 * wss://openapi.vito.ai/v1/transcribe:streaming
 *
 * 응답 형식:
 * {
 *   "seq": 0,
 *   "final": true,
 *   "alternatives": [{"text": "...", "confidence": 0.9}],
 *   "words": [{"word": "안녕", "start_time": 100, "end_time": 500, "confidence": 0.95}]
 * }
 */
public class RtzrClient {

    private static final Logger log = LoggerFactory.getLogger(RtzrClient.class);
    private static final ObjectMapper mapper = new ObjectMapper();

    /** RTZR word-level 결과 */
    public record RtzrWord(String word, double startTime, double endTime, double confidence) {}

    /** RTZR final 결과 (문장 + 단어 목록) */
    public record RtzrResult(String text, List<RtzrWord> words) {}

    private final String endpoint;
    private final RtzrAuthManager authManager;
    private final AtomicBoolean connected = new AtomicBoolean(false);

    private WebSocketClient client;
    private Consumer<RtzrResult> resultCallback;

    public RtzrClient(String endpoint, RtzrAuthManager authManager) {
        this.endpoint = endpoint;
        this.authManager = authManager;
    }

    public void connect(Consumer<RtzrResult> callback) {
        this.resultCallback = callback;
        String token = authManager.getToken();
        if (token == null) {
            log.error("[rtzr-stt] 토큰 없음, 연결 불가");
            return;
        }

        try {
            String url = endpoint + "?sample_rate=16000&encoding=LINEAR16";
            URI uri = new URI(url);
            Map<String, String> headers = Map.of("Authorization", "Bearer " + token);

            client = new WebSocketClient(uri, headers) {
                @Override
                public void onOpen(ServerHandshake handshake) {
                    log.info("[rtzr-stt] WebSocket 연결 성공");
                    connected.set(true);
                }

                @Override
                public void onMessage(String message) {
                    handleMessage(message);
                }

                @Override
                public void onClose(int code, String reason, boolean remote) {
                    log.info("[rtzr-stt] WebSocket 종료: code={}, reason={}, remote={}", code, reason, remote);
                    connected.set(false);
                }

                @Override
                public void onError(Exception ex) {
                    log.error("[rtzr-stt] WebSocket 에러: {}", ex.getMessage(), ex);
                }
            };

            client.connectBlocking();
        } catch (Exception e) {
            log.error("[rtzr-stt] 연결 실패: {}", e.getMessage(), e);
        }
    }

    private void handleMessage(String message) {
        try {
            JsonNode root = mapper.readTree(message);

            boolean isFinal = root.path("final").asBoolean(false);

            if (!isFinal) {
                return; // partial 무시
            }

            // 발화 시작 시간 (밀리초, 절대값)
            double utteranceStartMs = root.path("start_at").asDouble(0);

            // alternatives[0]에서 텍스트와 words 추출
            String text = "";
            List<RtzrWord> words = new ArrayList<>();
            JsonNode alternatives = root.path("alternatives");
            if (alternatives.isArray() && !alternatives.isEmpty()) {
                JsonNode alt = alternatives.get(0);
                text = alt.path("text").asText("");

                // RTZR words는 alternatives[0].words 안에 있음
                // 필드: text, start_at (발화 내 상대 ms), duration (ms)
                JsonNode wordsNode = alt.path("words");
                if (wordsNode.isArray()) {
                    for (JsonNode w : wordsNode) {
                        String word = w.path("text").asText("");
                        double wordStartAt = w.path("start_at").asDouble(0);  // 발화 내 상대 위치 (ms)
                        double wordDuration = w.path("duration").asDouble(0);  // 단어 길이 (ms)
                        double confidence = w.path("confidence").asDouble(0);

                        // 절대 시간(초) = (발화시작 + 단어상대위치) / 1000
                        double absStart = (utteranceStartMs + wordStartAt) / 1000.0;
                        double absEnd = (utteranceStartMs + wordStartAt + wordDuration) / 1000.0;

                        if (!word.isEmpty()) {
                            words.add(new RtzrWord(word, absStart, absEnd, confidence));
                        }
                    }
                }
            }

            if (text.isEmpty()) {
                return;
            }

            log.info("[rtzr-stt] final: seq={}, startAt={}ms, text='{}', words={}",
                    root.path("seq").asInt(), (long) utteranceStartMs, text, words.size());

            if (resultCallback != null) {
                resultCallback.accept(new RtzrResult(text, words));
            }
        } catch (Exception e) {
            log.error("[rtzr-stt] 메시지 파싱 에러: {}", e.getMessage(), e);
        }
    }

    public void sendAudio(byte[] pcmData) {
        if (connected.get() && client != null) {
            client.send(ByteBuffer.wrap(pcmData));
        }
    }

    public void stop() {
        try {
            if (client != null && connected.get()) {
                client.send("EOS");
                Thread.sleep(200);
                client.close();
            }
        } catch (Exception e) {
            log.error("[rtzr-stt] 종료 에러: {}", e.getMessage());
        }
        connected.set(false);
        resultCallback = null;
    }

    public boolean isConnected() {
        return connected.get();
    }
}
