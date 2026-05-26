package com.stt.harness.vendor.assemblyai;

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
import java.util.regex.Pattern;

/**
 * AssemblyAI STT 벤더 어댑터 (v3 Streaming API, whisper-rt 모델).
 *
 * 공식 문서 기준:
 * - URL: wss://streaming.assemblyai.com/v3/ws
 * - 모델: whisper-rt (Whisper 기반, 한국어 자동 지원)
 * - language_detection=true → 한국어 자동 감지 + language_code/confidence 반환
 * - 완료 판별: end_of_turn=true (turn_is_formatted이 아님)
 * - 텍스트: utterance 필드 (포맷된 텍스트), 없으면 transcript 사용
 * - 타임스탬프: words[].start/end (ms 단위)
 * - 비음성 필터: [Silence], [Music] 등 대괄호 태그 제외
 * - 종료: {"type": "Terminate"}
 */
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "stt.vendors.assemblyai.enabled", havingValue = "true", matchIfMissing = false)
public class AssemblyAiAdapter implements VendorAdapter {

    private static final Logger log = LoggerFactory.getLogger(AssemblyAiAdapter.class);
    private static final String VENDOR_NAME = "assemblyai";
    private static final int MAX_RETRIES = 3;
    // [Silence], [Music], [음악] 등 비음성 태그 패턴
    private static final Pattern NON_SPEECH_PATTERN = Pattern.compile("^\\[.*]$");

    private final VendorProperties.AssemblyAiConfig config;
    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicBoolean connected = new AtomicBoolean(false);
    private final AtomicInteger reconnectAttempts = new AtomicInteger(0);

    private WebSocketClient client;
    private Consumer<TranscriptionSegment> segmentCallback;
    private String currentSessionId;
    private boolean enabled = true;

    private long sessionStartTimeMs;
    private double lastSegmentEnd;

    public AssemblyAiAdapter(VendorProperties vendorProperties) {
        this.config = vendorProperties.assemblyai();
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
        this.lastSegmentEnd = 0;
        reconnectAttempts.set(0);
        connect();
    }

    private void connect() {
        try {
            // 공식 문서 기준 파라미터
            String params = String.join("&",
                    "sample_rate=16000",
                    "speech_model=universal-streaming-multilingual",
                    "format_turns=true",
                    "language_detection=true",          // 한국어 자동 감지
                    "end_of_turn_confidence_threshold=0.4",
                    "min_end_of_turn_silence_when_confident=400",
                    "max_turn_silence=1280",
                    "vad_threshold=0.4",
                    "speaker_labels=true",
                    "continuous_partials=false"
            );

            URI uri = new URI("wss://streaming.assemblyai.com/v3/ws?" + params);
            Map<String, String> headers = Map.of("Authorization", config.apiKey());

            client = new WebSocketClient(uri, headers) {
                @Override
                public void onOpen(ServerHandshake handshake) {
                    log.info("[{}] WebSocket 연결 성공 (whisper-rt), session={}", VENDOR_NAME, currentSessionId);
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
            String msgType = root.path("type").asText("");

            switch (msgType) {
                case "Begin" -> {
                    String sessionId = root.path("id").asText("");
                    log.info("[{}] 세션 시작: id={}", VENDOR_NAME, sessionId);
                    sessionStartTimeMs = System.currentTimeMillis();
                }
                case "Turn" -> handleTurn(root);
                case "Termination" -> {
                    double audioDuration = root.path("audio_duration_seconds").asDouble(0);
                    log.info("[{}] 세션 종료: audio_duration={}s", VENDOR_NAME, audioDuration);
                }
                default -> log.debug("[{}] 메시지: {}", VENDOR_NAME, msgType);
            }
        } catch (Exception e) {
            log.error("[{}] 메시지 파싱 에러: {}", VENDOR_NAME, e.getMessage(), e);
        }
    }

    private void handleTurn(JsonNode root) {
        // 공식 문서: end_of_turn=true가 완료된 발화의 신호
        boolean endOfTurn = root.path("end_of_turn").asBoolean(false);

        if (!endOfTurn) {
            // 진행 중인 partial — 로그만
            String partialText = root.path("transcript").asText("");
            if (!partialText.isEmpty()) {
                log.debug("[{}] partial: {}", VENDOR_NAME, partialText);
            }
            return;
        }

        // 디버그: end_of_turn=true인 Turn 전체 JSON 로깅 (화자분리 디버깅용)
        log.info("[{}] === FULL Turn JSON ===\n{}", VENDOR_NAME, root.toPrettyString());

        // end_of_turn=true → 완료된 발화
        // utterance 필드 우선 (포맷된 텍스트), 없으면 transcript
        String text = root.path("utterance").asText("");
        if (text.isEmpty()) {
            text = root.path("transcript").asText("");
        }
        if (text.isEmpty()) {
            return;
        }

        // 비음성 태그 필터 ([Silence], [Music] 등)
        String trimmed = text.trim();
        if (NON_SPEECH_PATTERN.matcher(trimmed).matches()) {
            log.debug("[{}] 비음성 태그 무시: {}", VENDOR_NAME, trimmed);
            return;
        }
        // 대괄호 태그가 텍스트 일부에 포함된 경우 제거
        text = text.replaceAll("\\[\\s*[Ss]ilence\\s*]", "")
                   .replaceAll("\\[\\s*[Mm]usic\\s*]", "")
                   .replaceAll("\\[\\s*[Mm]úsica\\s*]", "")
                   .trim();
        if (text.isEmpty()) {
            return;
        }

        // 언어 감지 로깅
        String langCode = root.path("language_code").asText("");
        double langConf = root.path("language_confidence").asDouble(0);
        if (!langCode.isEmpty()) {
            log.info("[{}] end_of_turn: lang={} (conf={}) text={}", VENDOR_NAME, langCode, langConf, text);
        } else {
            log.info("[{}] end_of_turn: {}", VENDOR_NAME, text);
        }

        // 화자 레이블: Turn 이벤트의 speaker_label 필드 (speaker_labels=true 시 제공)
        String speakerLabel = root.path("speaker_label").asText("");
        if (speakerLabel.isEmpty()) {
            log.warn("[{}] speaker_label 없음. Turn JSON keys: {}", VENDOR_NAME, root.properties().stream()
                    .map(e -> e.getKey()).toList());
        } else {
            log.info("[{}] speaker_label='{}'", VENDOR_NAME, speakerLabel);
        }

        // words 배열에서 타임스탬프 추출
        JsonNode words = root.path("words");
        if (words.isArray() && !words.isEmpty()) {
            emitFromWords(words, text, speakerLabel);
        } else {
            // words 없으면 경과 시간 기반
            double elapsedSec = (System.currentTimeMillis() - sessionStartTimeMs) / 1000.0;
            emitSegment(text, lastSegmentEnd, elapsedSec, speakerLabel);
        }
    }

    /**
     * words 배열에서 start/end 타임스탬프를 추출하여 세그먼트 생성.
     * utterance 텍스트를 사용 (words.text는 raw 토큰이므로).
     */
    private void emitFromWords(JsonNode words, String utteranceText, String speakerLabel) {
        // 첫 번째 유효 word의 start, 마지막 유효 word의 end
        double startSec = -1;
        double endSec = 0;

        // word-level speaker 필드가 있으면 수집 (speaker_labels=true 시 word_is_final인 단어에 제공)
        String wordSpeaker = "";
        for (JsonNode word : words) {
            double ws = word.path("start").asDouble(0) / 1000.0;
            double we = word.path("end").asDouble(0) / 1000.0;
            String wt = word.path("text").asText("");

            if (wt.isEmpty() || ws == 0 && we == 0) continue;

            if (startSec < 0) startSec = ws;
            endSec = we;

            // word-level speaker (있으면 마지막 값 사용)
            String ws2 = word.path("speaker").asText("");
            if (!ws2.isEmpty()) wordSpeaker = ws2;
        }

        // speaker 우선순위: Turn-level speaker_label > word-level speaker > 텍스트 파싱
        String effectiveSpeaker = !speakerLabel.isEmpty() ? speakerLabel
                : !wordSpeaker.isEmpty() ? wordSpeaker : "";

        if (startSec < 0) {
            double elapsedSec = (System.currentTimeMillis() - sessionStartTimeMs) / 1000.0;
            emitSegment(utteranceText, lastSegmentEnd, elapsedSec, effectiveSpeaker);
        } else {
            emitSegment(utteranceText, startSec, endSec, effectiveSpeaker);
        }
    }

    private void emitSegment(String text, double start, double end, String speakerLabel) {
        lastSegmentEnd = end;

        String speaker;
        String finalText = text;

        if (!speakerLabel.isEmpty()) {
            // speaker_label 값 정규화 (예: "A" → "Speaker_0", "Speaker A" → "Speaker_0")
            speaker = normalizeSpeakerLabel(speakerLabel);
            // speaker_labels=true 시 텍스트에 "Speaker A:" 접두사가 포함될 수 있으므로 제거
            if (finalText.matches("^Speaker [A-Z]:.*")) {
                finalText = finalText.substring(11).trim();
            }
        } else if (finalText.matches("^Speaker [A-Z]:.*")) {
            // fallback: 텍스트에서 화자 레이블 추출
            char label = finalText.charAt(8);
            speaker = "Speaker_" + (label - 'A');
            finalText = finalText.substring(11).trim();
        } else {
            speaker = "Speaker_0";
        }

        if (segmentCallback != null && !finalText.isEmpty()) {
            segmentCallback.accept(new TranscriptionSegment(start, end, speaker, finalText));
        }
    }

    private String normalizeSpeakerLabel(String label) {
        // "A", "B", ... → "Speaker_0", "Speaker_1", ...
        if (label.length() == 1 && Character.isUpperCase(label.charAt(0))) {
            return "Speaker_" + (label.charAt(0) - 'A');
        }
        // "Speaker A", "Speaker B", ...
        if (label.matches("^Speaker [A-Z]$")) {
            return "Speaker_" + (label.charAt(8) - 'A');
        }
        // 이미 "Speaker_0" 형식이면 그대로
        if (label.startsWith("Speaker_")) {
            return label;
        }
        return "Speaker_" + label;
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
        segmentCallback = null;
        if (client != null && connected.get()) {
            try {
                client.send("{\"type\":\"Terminate\"}");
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
