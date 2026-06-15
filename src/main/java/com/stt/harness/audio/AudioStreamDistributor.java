package com.stt.harness.audio;

import com.stt.harness.vendor.VendorAdapter;
import com.stt.harness.vendor.voiceprint.VoicePrintAdapterBase;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 수신한 오디오 청크를 등록된 모든 VendorAdapter에 동시 분배한다.
 * Virtual threads(Java 21)를 활용하여 벤더별 전송을 병렬화한다.
 */
@Component
public class AudioStreamDistributor {

    private static final Logger log = LoggerFactory.getLogger(AudioStreamDistributor.class);

    private final List<VendorAdapter> adapters = new CopyOnWriteArrayList<>();

    /** 세션 동안 수신된 모든 오디오 청크를 버퍼링 */
    private final ByteArrayOutputStream audioBuffer = new ByteArrayOutputStream();

    /** 최근 60초 오디오 유지하는 순환 버퍼 (보이스 프린트 등록용) */
    private final CircularAudioBuffer recentAudioBuffer;

    public AudioStreamDistributor() {
        // 최근 60초 오디오 버퍼 (16kHz, 16bit, mono = 1.92MB)
        this.recentAudioBuffer = new CircularAudioBuffer(16000 * 60 * 2);
    }

    /**
     * 분배 대상 어댑터를 등록한다.
     */
    public void register(VendorAdapter adapter) {
        adapters.add(adapter);
        log.info("Registered vendor adapter: {}", adapter.getVendorName());
    }

    /**
     * 등록된 어댑터를 제거한다.
     */
    public void unregister(VendorAdapter adapter) {
        adapters.remove(adapter);
        log.info("Unregistered vendor adapter: {}", adapter.getVendorName());
    }

    /**
     * 모든 등록된 어댑터를 제거한다.
     */
    public void clear() {
        adapters.clear();
        log.info("Cleared all vendor adapters from distributor");
    }

    /**
     * 오디오 청크를 연결된 모든 벤더 어댑터에 Virtual threads로 병렬 분배한다.
     *
     * @param audioChunk PCM 16-bit LE 오디오 데이터
     */
    public void distribute(byte[] audioChunk) {
        // 오디오 데이터 버퍼에 축적
        synchronized (audioBuffer) {
            audioBuffer.write(audioChunk, 0, audioChunk.length);
        }

        // 순환 버퍼에도 저장 (최근 60초 유지)
        recentAudioBuffer.write(audioChunk);

        for (VendorAdapter adapter : adapters) {
            if (adapter.isConnected()) {
                Thread.startVirtualThread(() -> {
                    try {
                        adapter.sendAudioChunk(audioChunk);
                    } catch (Exception e) {
                        log.error("Failed to send audio chunk to {}", adapter.getVendorName(), e);
                    }
                });
            }
        }
    }

    /**
     * 축적된 오디오 데이터를 반환하고 버퍼를 초기화한다.
     *
     * @return PCM 16-bit LE 오디오 바이트 배열
     */
    public byte[] drainAudioBuffer() {
        synchronized (audioBuffer) {
            byte[] data = audioBuffer.toByteArray();
            audioBuffer.reset();
            return data;
        }
    }

    /**
     * 현재 등록된 어댑터 목록을 반환한다.
     */
    public List<VendorAdapter> getAdapters() {
        return List.copyOf(adapters);
    }

    /**
     * 최근 N초의 오디오를 추출한다.
     * 보이스 프린트 등록을 위해 사용된다.
     *
     * @param sessionId 세션 ID (현재 미사용, 향후 세션별 버퍼 관리 시 사용)
     * @param durationSeconds 추출할 오디오 길이 (초)
     * @return PCM 16-bit LE 오디오 바이트 배열
     */
    public byte[] getRecentAudio(String sessionId, int durationSeconds) {
        // 16kHz, 16bit, mono: 1초 = 16000 samples * 2 bytes = 32000 bytes
        int bytesToRead = 16000 * 2 * durationSeconds;
        return recentAudioBuffer.getRecent(bytesToRead);
    }

    /**
     * 화자 등록.
     *
     * 등록된 보이스 프린트 어댑터들에게 화자 이름과 최근 오디오 샘플을 전달한다.
     *
     * @param name 화자 이름
     * @param durationSeconds 사용할 오디오 샘플 길이 (초)
     * @return 등록 결과 (성공한 어댑터 수 / 전체 VP 어댑터 수)
     */
    public EnrollmentResult enrollSpeaker(String name, int durationSeconds) {
        log.info("[Enrollment] 화자 등록 시작: name='{}', duration={}초", name, durationSeconds);

        // 최근 오디오 추출
        byte[] audioSample = getRecentAudio(null, durationSeconds);

        if (audioSample.length == 0) {
            log.warn("[Enrollment] 오디오 샘플이 비어있음 - 등록 실패");
            return new EnrollmentResult(0, 0, "오디오 샘플이 없습니다");
        }

        // 보이스 프린트 어댑터만 필터링
        List<VoicePrintAdapterBase> voicePrintAdapters = adapters.stream()
                .filter(adapter -> adapter instanceof VoicePrintAdapterBase)
                .map(adapter -> (VoicePrintAdapterBase) adapter)
                .toList();

        if (voicePrintAdapters.isEmpty()) {
            log.warn("[Enrollment] 보이스 프린트 어댑터가 없음");
            return new EnrollmentResult(0, 0, "보이스 프린트 어댑터가 활성화되지 않았습니다");
        }

        log.info("[Enrollment] 보이스 프린트 어댑터 {}개에 등록 시도", voicePrintAdapters.size());

        // 각 어댑터에 등록
        int successCount = 0;
        for (VoicePrintAdapterBase adapter : voicePrintAdapters) {
            try {
                boolean success = adapter.enrollSpeaker(name, audioSample);
                if (success) {
                    successCount++;
                    log.info("[Enrollment] {} 등록 성공: {}", adapter.getVendorName(), name);
                } else {
                    log.warn("[Enrollment] {} 등록 실패: {}", adapter.getVendorName(), name);
                }
            } catch (Exception e) {
                log.error("[Enrollment] {} 등록 중 에러: {}", adapter.getVendorName(), name, e);
            }
        }

        int totalCount = voicePrintAdapters.size();
        log.info("[Enrollment] 등록 완료: {}/{} 성공", successCount, totalCount);

        if (successCount == 0) {
            return new EnrollmentResult(0, totalCount, "모든 어댑터에서 등록 실패");
        } else if (successCount < totalCount) {
            return new EnrollmentResult(successCount, totalCount,
                    String.format("일부 어댑터 등록 성공 (%d/%d)", successCount, totalCount));
        } else {
            return new EnrollmentResult(successCount, totalCount, "등록 성공");
        }
    }

    /**
     * 화자 등록 결과.
     *
     * @param successCount 성공한 어댑터 수
     * @param totalCount 전체 보이스 프린트 어댑터 수
     * @param message 결과 메시지
     */
    public record EnrollmentResult(int successCount, int totalCount, String message) {
        public boolean isSuccess() {
            return successCount > 0;
        }

        public boolean isFullSuccess() {
            return successCount == totalCount && totalCount > 0;
        }
    }
}
