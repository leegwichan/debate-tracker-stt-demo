package com.stt.harness.vendor.rtzr;

import com.stt.harness.config.VendorProperties;
import com.stt.harness.config.VendorProperties.RtzrDiartConfig;
import com.stt.harness.model.TranscriptionSegment;
import com.stt.harness.vendor.VendorAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * RTZR(리턴제로) STT + pyannote 화자분리를 병렬로 실행하는 복합 어댑터.
 *
 * 오디오 → RTZR (텍스트 + 단어별 타임스탬프)
 * 오디오 → pyannote diart-server (화자 레이블 + 타임스탬프)
 * → SpeakerMergeEngine이 타임스탬프 기반으로 병합
 *
 * 지연 병합: RTZR 결과를 버퍼링하고 pyannote 화자 세그먼트가 도착하면 병합 후 emit.
 */
@Component
@ConditionalOnProperty(name = "stt.vendors.rtzr-diart.enabled", havingValue = "true", matchIfMissing = false)
public class RtzrDiartAdapter implements VendorAdapter {

    private static final Logger log = LoggerFactory.getLogger(RtzrDiartAdapter.class);
    private static final String VENDOR_NAME = "rtzr-diart";

    private final RtzrDiartConfig config;
    private final long mergeTimeoutSec;
    private boolean enabled = true;

    private RtzrAuthManager authManager;
    private RtzrClient rtzrClient;
    private PyannoteSpeakerClient speakerClient;
    private SpeakerMergeEngine mergeEngine;

    private Consumer<TranscriptionSegment> segmentCallback;
    private String currentSessionId;

    private final List<PendingResult> pendingResults = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService mergeScheduler;

    private record PendingResult(RtzrClient.RtzrResult result, long receivedAt) {}

    public RtzrDiartAdapter(VendorProperties vendorProperties) {
        this.config = vendorProperties.rtzrDiart();
        this.mergeTimeoutSec = (config != null && config.mergeTimeoutSec() > 0)
                ? config.mergeTimeoutSec() : 20;

        if (config == null || !config.enabled()
                || config.clientId() == null || config.clientId().equals("your-client-id")
                || config.clientSecret() == null || config.clientSecret().equals("your-client-secret")) {
            log.warn("[{}] RTZR API 키 미설정, 비활성화", VENDOR_NAME);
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
            log.warn("[{}] 비활성화 상태, 스트리밍 시작 불가", VENDOR_NAME);
            return;
        }

        this.currentSessionId = sessionId;
        this.segmentCallback = onSegment;
        this.pendingResults.clear();

        mergeEngine = new SpeakerMergeEngine(onSegment);

        // RTZR 인증 및 연결
        authManager = new RtzrAuthManager(
                config.authEndpoint(), config.clientId(), config.clientSecret());

        rtzrClient = new RtzrClient(config.rtzrEndpoint(), authManager);
        rtzrClient.connect(rtzrResult -> {
            pendingResults.add(new PendingResult(rtzrResult, System.currentTimeMillis()));
            log.info("[{}] RTZR 결과 버퍼링: '{}' (pending={})",
                    VENDOR_NAME, rtzrResult.text(), pendingResults.size());
        });

        // pyannote diart-server 화자분리 연결
        String diartUri = (config.diartServerUri() != null && !config.diartServerUri().isBlank())
                ? config.diartServerUri() : "ws://localhost:7007";
        log.info("[{}] pyannote 화자분리 연결 시도: {}", VENDOR_NAME, diartUri);
        speakerClient = new PyannoteSpeakerClient(diartUri);
        Thread.startVirtualThread(() -> {
            try {
                speakerClient.connect();
                if (speakerClient.isConnected()) {
                    log.info("[{}] pyannote 화자분리 연결 성공", VENDOR_NAME);
                } else {
                    log.warn("[{}] pyannote 화자분리 미연결 — Speaker_0 fallback", VENDOR_NAME);
                }
            } catch (Exception e) {
                log.error("[{}] pyannote 화자분리 연결 에러: {}", VENDOR_NAME, e.getMessage(), e);
            }
        });

        // 주기적 병합 스케줄러 (1초마다)
        mergeScheduler = Executors.newSingleThreadScheduledExecutor();
        mergeScheduler.scheduleAtFixedRate(this::tryMergePending, 2, 1, TimeUnit.SECONDS);

        log.info("[{}] 스트리밍 시작, session={}", VENDOR_NAME, sessionId);
    }

    private void tryMergePending() {
        if (pendingResults.isEmpty() || mergeEngine == null) return;

        // 연결 상태와 무관하게 누적된 세그먼트 사용 (연결 끊겨도 이미 수신한 화자 정보 활용)
        List<DiartClient.DiartSegment> speakerSegments =
                (speakerClient != null)
                        ? speakerClient.getSegments()
                        : List.of();

        long now = System.currentTimeMillis();
        List<PendingResult> toRemove = new java.util.ArrayList<>();

        for (PendingResult pending : pendingResults) {
            RtzrClient.RtzrResult result = pending.result;
            long age = now - pending.receivedAt;

            boolean hasCoverage = false;

            if (!speakerSegments.isEmpty() && !result.words().isEmpty()) {
                double rtzrStart = result.words().get(0).startTime();
                double rtzrEnd = result.words().get(result.words().size() - 1).endTime();

                for (DiartClient.DiartSegment seg : speakerSegments) {
                    if (seg.end() > rtzrStart && seg.start() < rtzrEnd) {
                        hasCoverage = true;
                        break;
                    }
                }
            }

            if (hasCoverage || age > mergeTimeoutSec * 1000) {
                if (hasCoverage) {
                    log.info("[{}] pyannote 화자 커버리지 확인, 병합 emit (segments={})",
                            VENDOR_NAME, speakerSegments.size());
                } else {
                    // 타임스탬프 디버그: RTZR vs diart 범위 비교
                    double rStart = result.words().isEmpty() ? -1 : result.words().get(0).startTime();
                    double rEnd = result.words().isEmpty() ? -1 : result.words().get(result.words().size() - 1).endTime();
                    double dMin = speakerSegments.stream().mapToDouble(DiartClient.DiartSegment::start).min().orElse(-1);
                    double dMax = speakerSegments.stream().mapToDouble(DiartClient.DiartSegment::end).max().orElse(-1);
                    log.warn("[{}] 타임아웃 {}초 — RTZR=[{}-{}], diart=[{}-{}], segments={}",
                            VENDOR_NAME, mergeTimeoutSec, rStart, rEnd, dMin, dMax, speakerSegments.size());
                }

                mergeEngine.merge(result, speakerSegments);
                toRemove.add(pending);
            }
        }

        pendingResults.removeAll(toRemove);
    }

    @Override
    public void sendAudioChunk(byte[] pcmData) {
        if (!enabled) return;

        if (rtzrClient != null && rtzrClient.isConnected()) {
            rtzrClient.sendAudio(pcmData);
        }
        if (speakerClient != null && speakerClient.isConnected()) {
            speakerClient.sendAudio(pcmData);
        }
    }

    @Override
    public void stopStreaming() {
        log.info("[{}] stopStreaming called", VENDOR_NAME);

        if (mergeScheduler != null) {
            mergeScheduler.shutdown();
        }

        // 남은 pending flush (누적 세그먼트 사용)
        if (mergeEngine != null) {
            var segments = (speakerClient != null)
                    ? speakerClient.getSegments()
                    : List.<DiartClient.DiartSegment>of();
            for (PendingResult pending : pendingResults) {
                mergeEngine.merge(pending.result, segments);
            }
            pendingResults.clear();
        }

        if (rtzrClient != null) rtzrClient.stop();
        if (speakerClient != null) speakerClient.stop();

        segmentCallback = null;
        mergeEngine = null;
    }

    @Override
    public boolean isConnected() {
        return enabled && rtzrClient != null && rtzrClient.isConnected();
    }
}
