package com.stt.harness.vendor.rtzr;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.handshake.ServerHandshake;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Deepgram을 화자분리 전용으로 사용하는 WebSocket 클라이언트.
 * STT 텍스트는 무시하고, 단어별 speaker 레이블과 타임스탬프만 추출하여
 * DiartClient.DiartSegment 형태로 제공한다.
 *
 * RTZR(텍스트) + Deepgram(화자분리)를 병합하는 구조에서 화자분리 담당.
 */
public class DeepgramSpeakerClient {

    private static final Logger log = LoggerFactory.getLogger(DeepgramSpeakerClient.class);
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final double SILENCE_THRESHOLD_SEC = 2.0;

    private final String apiKey;
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final List<DiartClient.DiartSegment> segmentBuffer = new CopyOnWriteArrayList<>();

    private WebSocketClient client;

    public DeepgramSpeakerClient(String apiKey) {
        this.apiKey = apiKey;
    }

    public void connect() {
        try {
            String params = String.join("&",
                    "model=nova-3",
                    "language=ko",
                    "diarize=true",
                    "punctuate=true",
                    "smart_format=true",
                    "encoding=linear16",
                    "sample_rate=16000",
                    "channels=1",
                    "interim_results=true",
                    "utterance_end_ms=1500",
                    "no_delay=true",
                    "endpointing=300"
            );

            URI uri = new URI("wss://api.deepgram.com/v1/listen?" + params);
            Map<String, String> headers = Map.of("Authorization", "Token " + apiKey);

            client = new WebSocketClient(uri, headers) {
                @Override
                public void onOpen(ServerHandshake handshake) {
                    log.info("[dgram-spk] WebSocket 연결 성공");
                    connected.set(true);
                }

                @Override
                public void onMessage(String message) {
                    handleMessage(message);
                }

                @Override
                public void onClose(int code, String reason, boolean remote) {
                    log.info("[dgram-spk] WebSocket 종료: code={}, reason='{}', remote={}", code, reason, remote);
                    connected.set(false);
                }

                @Override
                public void onError(Exception ex) {
                    log.error("[dgram-spk] WebSocket 에러: {}", ex.getMessage(), ex);
                }
            };

            client.connect();
            // 연결 완료 대기 (최대 5초)
            for (int i = 0; i < 50 && !connected.get(); i++) {
                Thread.sleep(100);
            }
            if (!connected.get()) {
                log.warn("[dgram-spk] 연결 대기 타임아웃 (5초)");
            }
        } catch (Exception e) {
            log.warn("[dgram-spk] 연결 실패: {}", e.getMessage(), e);
            connected.set(false);
        }
    }

    private void handleMessage(String message) {
        try {
            JsonNode root = mapper.readTree(message);
            if (!"Results".equals(root.path("type").asText(""))) return;
            if (!root.path("is_final").asBoolean(false)) return;

            JsonNode alternatives = root.path("channel").path("alternatives");
            if (!alternatives.isArray() || alternatives.isEmpty()) return;

            JsonNode words = alternatives.get(0).path("words");
            if (!words.isArray() || words.isEmpty()) return;

            // 단어별 speaker를 연속 그룹으로 병합하여 세그먼트 생성
            String currentSpeaker = null;
            double currentStart = 0;
            double currentEnd = 0;

            for (JsonNode word : words) {
                String speaker = "SPEAKER_" + String.format("%02d", word.path("speaker").asInt(0));
                double start = word.path("start").asDouble(0);
                double end = word.path("end").asDouble(0);

                if (currentSpeaker == null) {
                    currentSpeaker = speaker;
                    currentStart = start;
                    currentEnd = end;
                } else if (!speaker.equals(currentSpeaker) || (start - currentEnd) >= SILENCE_THRESHOLD_SEC) {
                    addSegment(currentSpeaker, currentStart, currentEnd);
                    currentSpeaker = speaker;
                    currentStart = start;
                    currentEnd = end;
                } else {
                    currentEnd = end;
                }
            }

            if (currentSpeaker != null) {
                addSegment(currentSpeaker, currentStart, currentEnd);
            }

        } catch (Exception e) {
            log.debug("[dgram-spk] 파싱 에러: {}", e.getMessage());
        }
    }

    private void addSegment(String speaker, double start, double end) {
        segmentBuffer.add(new DiartClient.DiartSegment(speaker, start, end));
        log.info("[dgram-spk] 화자 세그먼트: {} [{} - {}]", speaker, start, end);

        // 버퍼 크기 제한
        while (segmentBuffer.size() > 500) {
            segmentBuffer.remove(0);
        }
    }

    public void sendAudio(byte[] pcmData) {
        if (connected.get() && client != null) {
            client.send(ByteBuffer.wrap(pcmData));
        }
    }

    public List<DiartClient.DiartSegment> getSegments() {
        return List.copyOf(segmentBuffer);
    }

    public void stop() {
        try {
            if (client != null && connected.get()) {
                client.send(ByteBuffer.allocate(0)); // Deepgram 종료 신호
                Thread.sleep(200);
                client.close();
            }
        } catch (Exception e) {
            log.warn("[dgram-spk] 종료 에러: {}", e.getMessage());
        }
        connected.set(false);
        segmentBuffer.clear();
    }

    public boolean isConnected() {
        return connected.get();
    }
}
