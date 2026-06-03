package com.stt.harness.audio;

import com.stt.harness.vendor.VendorAdapter;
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
}
