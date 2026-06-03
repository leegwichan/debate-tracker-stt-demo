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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * diart 기반 실시간 화자분리 WebSocket 클라이언트.
 *
 * diart-server는 0.5초 스텝의 슬라이딩 윈도우로 현재 5초 구간의 화자 세그먼트를
 * BATCH_START → 세그먼트들 → BATCH_END 프로토콜로 전송한다.
 *
 * 각 배치는 현재 윈도우만 커버하므로, 세그먼트를 누적하여 전체 타임라인을 유지한다.
 * 새 배치의 세그먼트가 기존 세그먼트와 시간이 겹치면 기존 것을 교체한다.
 */
public class PyannoteSpeakerClient {

    private static final Logger log = LoggerFactory.getLogger(PyannoteSpeakerClient.class);
    private static final ObjectMapper mapper = new ObjectMapper();
    private static final int MAX_SEGMENTS = 2000;

    private final String serverUri;
    private final AtomicBoolean connected = new AtomicBoolean(false);

    /** 누적 세그먼트 버퍼 (thread-safe) */
    private final CopyOnWriteArrayList<DiartClient.DiartSegment> accumulatedSegments = new CopyOnWriteArrayList<>();

    /** BATCH_START ~ BATCH_END 사이에 쌓이는 임시 버퍼 (WebSocket 콜백 스레드 전용) */
    private List<DiartClient.DiartSegment> stagingBuffer = new ArrayList<>();

    private WebSocketClient client;

    public PyannoteSpeakerClient(String serverUri) {
        this.serverUri = serverUri;
    }

    public void connect() {
        try {
            URI uri = new URI(serverUri);

            client = new WebSocketClient(uri) {
                @Override
                public void onOpen(ServerHandshake handshake) {
                    log.info("[pyannote-spk] WebSocket 연결 성공: {}", serverUri);
                    connected.set(true);
                }

                @Override
                public void onMessage(String message) {
                    handleMessage(message);
                }

                @Override
                public void onClose(int code, String reason, boolean remote) {
                    log.info("[pyannote-spk] WebSocket 종료: code={}, reason='{}', remote={}",
                            code, reason, remote);
                    connected.set(false);
                }

                @Override
                public void onError(Exception ex) {
                    log.error("[pyannote-spk] WebSocket 에러: {}", ex.getMessage(), ex);
                }
            };

            client.connect();
            // 연결 완료 대기 (최대 5초)
            for (int i = 0; i < 50 && !connected.get(); i++) {
                Thread.sleep(100);
            }
            if (!connected.get()) {
                log.warn("[pyannote-spk] 연결 대기 타임아웃 (5초) — diart-server 실행 확인 필요: {}",
                        serverUri);
            }
        } catch (Exception e) {
            log.warn("[pyannote-spk] 연결 실패: {} — diart-server 실행 확인 필요", e.getMessage(), e);
            connected.set(false);
        }
    }

    private void handleMessage(String message) {
        try {
            JsonNode root = mapper.readTree(message);

            // BATCH_START: staging 초기화
            if ("BATCH_START".equals(root.path("type").asText(""))) {
                stagingBuffer = new ArrayList<>();
                log.debug("[pyannote-spk] BATCH_START 수신");
                return;
            }

            // BATCH_END: staging의 새 세그먼트를 누적 버퍼에 병합
            if ("BATCH_END".equals(root.path("type").asText(""))) {
                if (!stagingBuffer.isEmpty()) {
                    // 새 배치의 시간 범위 파악
                    double batchStart = stagingBuffer.stream()
                            .mapToDouble(DiartClient.DiartSegment::start).min().orElse(0);
                    double batchEnd = stagingBuffer.stream()
                            .mapToDouble(DiartClient.DiartSegment::end).max().orElse(0);

                    // 기존 세그먼트 중 새 배치와 겹치는 것 제거 (최신 결과로 교체)
                    accumulatedSegments.removeIf(seg ->
                            seg.end() > batchStart && seg.start() < batchEnd);

                    // 새 세그먼트 추가
                    accumulatedSegments.addAll(stagingBuffer);

                    // 오래된 세그먼트 제거 (메모리 절약)
                    while (accumulatedSegments.size() > MAX_SEGMENTS) {
                        accumulatedSegments.remove(0);
                    }
                }
                // 빈 배치여도 기존 누적분 유지 (삭제하지 않음)
                log.info("[pyannote-spk] BATCH_END: batch={}, total={}",
                        stagingBuffer.size(), accumulatedSegments.size());
                return;
            }

            // 일반 세그먼트: {"speaker": "SPEAKER_00", "start": 12.5, "end": 17.3}
            String speaker = root.path("speaker").asText(null);
            if (speaker != null) {
                double start = root.path("start").asDouble(0);
                double end = root.path("end").asDouble(0);
                stagingBuffer.add(new DiartClient.DiartSegment(speaker, start, end));
                log.debug("[pyannote-spk] 세그먼트: {} [{} - {}]", speaker, start, end);
            }

        } catch (Exception e) {
            log.debug("[pyannote-spk] 파싱 에러: {}", e.getMessage());
        }
    }

    public void sendAudio(byte[] pcmData) {
        if (connected.get() && client != null) {
            client.send(ByteBuffer.wrap(pcmData));
        }
    }

    public List<DiartClient.DiartSegment> getSegments() {
        return List.copyOf(accumulatedSegments);
    }

    public void stop() {
        try {
            if (client != null && connected.get()) {
                client.close();
            }
        } catch (Exception e) {
            log.warn("[pyannote-spk] 종료 에러: {}", e.getMessage());
        }
        connected.set(false);
        // 세그먼트는 유지 — stopStreaming에서 pending flush 후 사용됨
    }

    public boolean isConnected() {
        return connected.get();
    }
}
