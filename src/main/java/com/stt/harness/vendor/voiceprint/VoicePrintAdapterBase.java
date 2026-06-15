package com.stt.harness.vendor.voiceprint;

import com.stt.harness.model.TranscriptionSegment;
import com.stt.harness.vendor.VendorAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 보이스 프린트 기반 화자 식별을 포함한 STT 어댑터 베이스 클래스.
 *
 * 하위 클래스는 특정 STT 벤더(Azure, Deepgram, Soniox)를 구현하고,
 * 이 베이스 클래스가 voice_print_server.py와의 통신 및 결과 병합을 처리한다.
 *
 * 아키텍처:
 * 1. 하위 클래스: STT 스트리밍 → 텍스트 + 타임스탬프 → onSttResult()
 * 2. VoicePrintDiartClient: 오디오 → voice_print_server.py → 화자 세그먼트
 * 3. 이 클래스: STT 결과 버퍼링 → 화자 정보와 병합 → emit
 *
 * 등록(enroll) 메서드를 통해 세션 시작 전 화자 등록 지원.
 */
public abstract class VoicePrintAdapterBase implements VendorAdapter {

    private static final Logger log = LoggerFactory.getLogger(VoicePrintAdapterBase.class);

    protected final String vendorName;
    protected final String voicePrintServerUri;
    protected final long mergeTimeoutMs;

    protected VoicePrintDiartClient voicePrintClient;
    protected Consumer<TranscriptionSegment> segmentCallback;
    protected String currentSessionId;

    private final List<PendingSttResult> pendingResults = new CopyOnWriteArrayList<>();
    private ScheduledExecutorService mergeScheduler;

    /**
     * STT 결과 (화자 정보 대기 중).
     *
     * @param text 전사 텍스트
     * @param startTime 시작 시간 (초)
     * @param endTime 종료 시간 (초)
     * @param receivedAt 수신 시각 (ms)
     */
    protected record PendingSttResult(String text, double startTime, double endTime, long receivedAt) {}

    /**
     * @param vendorName 벤더 이름 (azure-voiceprint, deepgram-voiceprint 등)
     * @param voicePrintServerUri voice_print_server.py WebSocket URI
     * @param mergeTimeoutMs STT 결과가 화자 정보 없이 대기하는 최대 시간 (ms)
     */
    protected VoicePrintAdapterBase(String vendorName, String voicePrintServerUri, long mergeTimeoutMs) {
        this.vendorName = vendorName;
        this.voicePrintServerUri = voicePrintServerUri;
        this.mergeTimeoutMs = mergeTimeoutMs;
    }

    @Override
    public String getVendorName() {
        return vendorName;
    }

    /**
     * 화자 등록.
     *
     * 세션 시작 전에 호출하여 voice_print_server.py에 화자를 등록한다.
     * 스트리밍 중에도 별도의 임시 클라이언트로 등록 가능.
     *
     * @param name 화자 이름 ("커찬", "홍길동" 등)
     * @param audioSample PCM 16kHz 16bit mono 오디오 (5-10초)
     * @return 등록 성공 여부
     */
    public boolean enrollSpeaker(String name, byte[] audioSample) {
        // 항상 임시 클라이언트로 등록 수행 (스트리밍 중에도 가능)
        VoicePrintDiartClient tempClient = new VoicePrintDiartClient(voicePrintServerUri, vendorName);
        try {
            boolean success = tempClient.enroll(name, audioSample);
            log.info("[{}] 화자 등록 완료: name={}, success={}", vendorName, name, success);
            return success;
        } catch (Exception e) {
            log.error("[{}] 화자 등록 중 오류: name={}", vendorName, name, e);
            return false;
        } finally {
            tempClient.stop();
        }
    }

    @Override
    public void startStreaming(String sessionId, Consumer<TranscriptionSegment> onSegment) {
        this.currentSessionId = sessionId;
        this.segmentCallback = onSegment;
        this.pendingResults.clear();

        // voice_print_server.py 연결
        voicePrintClient = new VoicePrintDiartClient(voicePrintServerUri, vendorName);
        Thread.startVirtualThread(() -> {
            try {
                voicePrintClient.connect();
                if (voicePrintClient.isConnected()) {
                    log.info("[{}] 보이스 프린트 화자 식별 연결 성공: {}", vendorName, voicePrintServerUri);
                } else {
                    log.warn("[{}] 보이스 프린트 미연결 — Unknown_0 fallback", vendorName);
                }
            } catch (Exception e) {
                log.error("[{}] 보이스 프린트 연결 에러: {}", vendorName, e.getMessage(), e);
            }
        });

        // 주기적 병합 스케줄러 (1초마다)
        mergeScheduler = Executors.newSingleThreadScheduledExecutor();
        mergeScheduler.scheduleAtFixedRate(this::tryMergePending, 2, 1, TimeUnit.SECONDS);

        // 하위 클래스의 STT 스트리밍 시작
        startSttStreaming(sessionId);

        log.info("[{}] 스트리밍 시작: session={}", vendorName, sessionId);
    }

    /**
     * 하위 클래스에서 구현: STT 스트리밍 시작.
     *
     * STT 결과는 onSttResult()로 전달한다.
     */
    protected abstract void startSttStreaming(String sessionId);

    /**
     * 하위 클래스가 STT 결과를 받았을 때 호출.
     *
     * 결과는 버퍼링되고 화자 정보와 병합 후 emit된다.
     *
     * @param text 전사 텍스트
     * @param startTime 시작 시간 (초)
     * @param endTime 종료 시간 (초)
     */
    protected void onSttResult(String text, double startTime, double endTime) {
        PendingSttResult result = new PendingSttResult(text, startTime, endTime, System.currentTimeMillis());
        pendingResults.add(result);
        log.info("[{}] STT 결과 버퍼링: '{}' [{}-{}] (pending={})",
                vendorName, text, startTime, endTime, pendingResults.size());
    }

    private void tryMergePending() {
        if (pendingResults.isEmpty()) {
            return;
        }

        List<VoicePrintDiartClient.VoicePrintSegment> speakerSegments =
                (voicePrintClient != null && voicePrintClient.isConnected())
                        ? voicePrintClient.getSegments()
                        : List.of();

        long now = System.currentTimeMillis();
        List<PendingSttResult> toRemove = new java.util.ArrayList<>();

        for (PendingSttResult pending : pendingResults) {
            long age = now - pending.receivedAt;
            boolean hasCoverage = false;

            // 화자 세그먼트와 겹치는지 확인
            if (!speakerSegments.isEmpty()) {
                for (VoicePrintDiartClient.VoicePrintSegment seg : speakerSegments) {
                    if (seg.end() > pending.startTime && seg.start() < pending.endTime) {
                        hasCoverage = true;
                        break;
                    }
                }
            }

            // 화자 정보가 있거나 타임아웃되면 병합 후 emit
            if (hasCoverage || age > mergeTimeoutMs) {
                String speaker = findBestSpeaker(pending, speakerSegments);

                if (hasCoverage) {
                    log.debug("[{}] 병합 (화자 정보 있음): '{}' → {}", vendorName, pending.text, speaker);
                } else {
                    log.debug("[{}] 병합 (타임아웃): '{}' → {} (age={}ms)",
                            vendorName, pending.text, speaker, age);
                }

                TranscriptionSegment segment = new TranscriptionSegment(
                        pending.startTime,
                        pending.endTime,
                        speaker,
                        pending.text
                );

                if (segmentCallback != null) {
                    segmentCallback.accept(segment);
                }

                toRemove.add(pending);
            }
        }

        pendingResults.removeAll(toRemove);
    }

    /**
     * STT 결과에 가장 잘 맞는 화자를 찾는다.
     *
     * 전략:
     * 1. STT 타임스탬프와 겹치는 화자 세그먼트 중 가장 긴 것 선택
     * 2. 겹치는 것이 없으면 "Unknown_0"
     *
     * @param sttResult STT 결과
     * @param speakerSegments 화자 세그먼트 목록
     * @return 화자 이름
     */
    private String findBestSpeaker(PendingSttResult sttResult, List<VoicePrintDiartClient.VoicePrintSegment> speakerSegments) {
        if (speakerSegments.isEmpty()) {
            return "Unknown_0";
        }

        String bestSpeaker = "Unknown_0";
        double maxOverlap = 0.0;

        for (VoicePrintDiartClient.VoicePrintSegment seg : speakerSegments) {
            double overlapStart = Math.max(sttResult.startTime, seg.start());
            double overlapEnd = Math.min(sttResult.endTime, seg.end());
            double overlap = Math.max(0, overlapEnd - overlapStart);

            if (overlap > maxOverlap) {
                maxOverlap = overlap;
                bestSpeaker = seg.speaker();
            }
        }

        return bestSpeaker;
    }

    @Override
    public void sendAudioChunk(byte[] pcmData) {
        // 하위 클래스의 STT로 전송
        sendAudioToStt(pcmData);

        // voice_print_server.py로 전송
        if (voicePrintClient != null && voicePrintClient.isConnected()) {
            voicePrintClient.sendAudio(pcmData);
        }
    }

    /**
     * 하위 클래스에서 구현: STT 벤더로 오디오 전송.
     */
    protected abstract void sendAudioToStt(byte[] pcmData);

    @Override
    public void stopStreaming() {
        log.info("[{}] 스트리밍 중지: session={}", vendorName, currentSessionId);

        // 스케줄러 종료
        if (mergeScheduler != null && !mergeScheduler.isShutdown()) {
            mergeScheduler.shutdown();
            try {
                if (!mergeScheduler.awaitTermination(2, TimeUnit.SECONDS)) {
                    mergeScheduler.shutdownNow();
                }
            } catch (InterruptedException e) {
                mergeScheduler.shutdownNow();
            }
        }

        // 보이스 프린트 클라이언트 종료
        if (voicePrintClient != null) {
            voicePrintClient.stop();
            voicePrintClient = null;
        }

        // 하위 클래스의 STT 종료
        stopSttStreaming();
    }

    /**
     * 하위 클래스에서 구현: STT 스트리밍 종료.
     */
    protected abstract void stopSttStreaming();

    @Override
    public boolean isConnected() {
        // 하위 클래스의 STT 연결 상태 확인
        return isSttConnected();
    }

    /**
     * 하위 클래스에서 구현: STT 연결 상태.
     */
    protected abstract boolean isSttConnected();
}
