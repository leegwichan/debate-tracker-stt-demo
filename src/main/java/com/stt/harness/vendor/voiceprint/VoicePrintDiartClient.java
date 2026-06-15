package com.stt.harness.vendor.voiceprint;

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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 보이스 프린트 기반 화자 식별 WebSocket 클라이언트.
 *
 * voice_print_server.py와 통신하여:
 * 1. 화자 등록 (enroll): 이름 + 오디오 샘플 → 임베딩 저장
 * 2. 실시간 스트리밍: 오디오 → 화자 이름이 포함된 세그먼트 수신
 *
 * 프로토콜:
 * - 등록: /enroll 경로, {"type": "enroll", "name": "커찬"} + Binary audio
 * - 스트리밍: / 경로, Binary audio chunks
 * - 응답: BATCH_START → {"speaker": "커찬", "start": 1.5, "end": 3.2} → BATCH_END
 */
public class VoicePrintDiartClient {

    private static final Logger log = LoggerFactory.getLogger(VoicePrintDiartClient.class);
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final int MAX_SEGMENTS = 2000;

    private final String serverUri;
    private final String scenarioName;
    private final AtomicBoolean connected = new AtomicBoolean(false);

    /** 누적 세그먼트 버퍼 (thread-safe) */
    private final CopyOnWriteArrayList<VoicePrintSegment> accumulatedSegments = new CopyOnWriteArrayList<>();

    /** BATCH_START ~ BATCH_END 사이에 쌓이는 임시 버퍼 */
    private List<VoicePrintSegment> stagingBuffer = new ArrayList<>();

    private WebSocketClient client;

    /**
     * 화자 세그먼트 (실제 이름 포함).
     *
     * @param speaker 화자 이름 ("커찬", "홍길동", "Unknown_0" 등)
     * @param start 시작 시간 (초)
     * @param end 종료 시간 (초)
     */
    public record VoicePrintSegment(String speaker, double start, double end) {}

    public VoicePrintDiartClient(String serverUri, String scenarioName) {
        this.serverUri = serverUri;
        this.scenarioName = scenarioName;
    }

    /**
     * 스트리밍 모드로 연결 (/ 경로).
     */
    public void connect() {
        try {
            URI uri = new URI(serverUri);

            client = new WebSocketClient(uri) {
                @Override
                public void onOpen(ServerHandshake handshake) {
                    log.info("[voice-print:{}] WebSocket 연결 성공: {}", scenarioName, serverUri);
                    connected.set(true);
                }

                @Override
                public void onMessage(String message) {
                    handleMessage(message);
                }

                @Override
                public void onClose(int code, String reason, boolean remote) {
                    log.info("[voice-print:{}] WebSocket 종료: code={}, reason='{}', remote={}",
                            scenarioName, code, reason, remote);
                    connected.set(false);
                }

                @Override
                public void onError(Exception ex) {
                    log.error("[voice-print:{}] WebSocket 에러: {}",
                             scenarioName, ex.getMessage(), ex);
                }
            };

            client.connect();

            // 연결 완료 대기 (최대 5초)
            for (int i = 0; i < 50 && !connected.get(); i++) {
                Thread.sleep(100);
            }

            if (!connected.get()) {
                log.warn("[voice-print:{}] 연결 대기 타임아웃 (5초) — voice_print_server.py 실행 확인 필요: {}",
                        scenarioName, serverUri);
            }
        } catch (Exception e) {
            log.warn("[voice-print:{}] 연결 실패: {} — voice_print_server.py 실행 확인 필요",
                    scenarioName, e.getMessage(), e);
            connected.set(false);
        }
    }

    /**
     * 화자 등록 (/enroll 경로).
     *
     * 별도 WebSocket 연결을 사용하여 화자 등록을 수행한다.
     * 스트리밍과 동시에 사용할 수 없으므로 스트리밍 시작 전에 호출해야 한다.
     *
     * @param name 화자 이름
     * @param audioSample PCM 16kHz 16bit mono 오디오 (5-10초)
     * @return 등록 성공 여부
     */
    public boolean enroll(String name, byte[] audioSample) {
        try {
            String enrollUri = serverUri.replace("ws://", "ws://").replaceFirst("/$", "") + "/enroll";
            URI uri = new URI(enrollUri);

            AtomicBoolean success = new AtomicBoolean(false);
            AtomicBoolean done = new AtomicBoolean(false);

            WebSocketClient enrollClient = new WebSocketClient(uri) {
                @Override
                public void onOpen(ServerHandshake handshake) {
                    log.info("[voice-print:{}] 등록 연결 성공: {}", scenarioName, name);

                    try {
                        // 1. 이름 전송
                        String enrollMessage = mapper.writeValueAsString(
                                java.util.Map.of("type", "enroll", "name", name)
                        );
                        this.send(enrollMessage);

                        // 2. 오디오 전송
                        this.send(ByteBuffer.wrap(audioSample));

                        // 3. 완료 신호
                        String completeMessage = mapper.writeValueAsString(
                                java.util.Map.of("type", "enroll_complete")
                        );
                        this.send(completeMessage);

                    } catch (Exception e) {
                        log.error("[voice-print:{}] 등록 메시지 전송 실패: {}",
                                 scenarioName, e.getMessage());
                    }
                }

                @Override
                public void onMessage(String message) {
                    try {
                        JsonNode response = mapper.readTree(message);
                        String status = response.path("status").asText("");

                        if ("success".equals(status)) {
                            log.info("[voice-print:{}] 등록 성공: {}", scenarioName, name);
                            success.set(true);
                        } else if ("error".equals(status)) {
                            String errorMsg = response.path("message").asText("Unknown error");
                            log.error("[voice-print:{}] 등록 실패: {} - {}",
                                     scenarioName, name, errorMsg);
                        }

                        done.set(true);
                        this.close();

                    } catch (Exception e) {
                        log.error("[voice-print:{}] 응답 파싱 실패: {}",
                                 scenarioName, e.getMessage());
                        done.set(true);
                    }
                }

                @Override
                public void onClose(int code, String reason, boolean remote) {
                    done.set(true);
                }

                @Override
                public void onError(Exception ex) {
                    log.error("[voice-print:{}] 등록 에러: {}",
                             scenarioName, ex.getMessage());
                    done.set(true);
                }
            };

            enrollClient.connectBlocking();

            // 응답 대기 (최대 30초)
            for (int i = 0; i < 300 && !done.get(); i++) {
                Thread.sleep(100);
            }

            return success.get();

        } catch (Exception e) {
            log.error("[voice-print:{}] 등록 실패: {} - {}",
                     scenarioName, name, e.getMessage(), e);
            return false;
        }
    }

    private void handleMessage(String message) {
        try {
            JsonNode root = mapper.readTree(message);

            // BATCH_START: staging 초기화
            if ("BATCH_START".equals(root.path("type").asText(""))) {
                stagingBuffer = new ArrayList<>();
                log.debug("[voice-print:{}] BATCH_START 수신", scenarioName);
                return;
            }

            // BATCH_END: staging의 새 세그먼트를 누적 버퍼에 병합
            if ("BATCH_END".equals(root.path("type").asText(""))) {
                if (!stagingBuffer.isEmpty()) {
                    // 새 배치의 시간 범위 파악
                    double batchStart = stagingBuffer.stream()
                            .mapToDouble(VoicePrintSegment::start).min().orElse(0);
                    double batchEnd = stagingBuffer.stream()
                            .mapToDouble(VoicePrintSegment::end).max().orElse(0);

                    // 기존 세그먼트 중 새 배치와 겹치는 것 제거
                    accumulatedSegments.removeIf(seg ->
                            seg.end() > batchStart && seg.start() < batchEnd);

                    // 새 세그먼트 추가
                    accumulatedSegments.addAll(stagingBuffer);

                    // 오래된 세그먼트 제거 (메모리 절약)
                    while (accumulatedSegments.size() > MAX_SEGMENTS) {
                        accumulatedSegments.remove(0);
                    }
                }

                log.info("[voice-print:{}] BATCH_END: batch={}, total={}",
                        scenarioName, stagingBuffer.size(), accumulatedSegments.size());
                return;
            }

            // 일반 세그먼트: {"speaker": "커찬", "start": 1.5, "end": 3.2}
            String speaker = root.path("speaker").asText(null);
            if (speaker != null) {
                double start = root.path("start").asDouble(0);
                double end = root.path("end").asDouble(0);
                stagingBuffer.add(new VoicePrintSegment(speaker, start, end));
                log.debug("[voice-print:{}] 세그먼트: {} [{} - {}]",
                         scenarioName, speaker, start, end);
            }

        } catch (Exception e) {
            log.debug("[voice-print:{}] 파싱 에러: {}", scenarioName, e.getMessage());
        }
    }

    public void sendAudio(byte[] pcmData) {
        if (connected.get() && client != null) {
            client.send(ByteBuffer.wrap(pcmData));
        }
    }

    public List<VoicePrintSegment> getSegments() {
        return List.copyOf(accumulatedSegments);
    }

    public void stop() {
        try {
            if (client != null && connected.get()) {
                client.close();
            }
        } catch (Exception e) {
            log.warn("[voice-print:{}] 종료 에러: {}", scenarioName, e.getMessage());
        }
        connected.set(false);
    }

    public boolean isConnected() {
        return connected.get();
    }
}
