package com.stt.harness.vendor;

import com.stt.harness.model.TranscriptionSegment;

import java.util.function.Consumer;

/**
 * STT 벤더 어댑터 공통 인터페이스.
 * 각 벤더(Soniox, Deepgram, Azure, AssemblyAI)가 이 인터페이스를 구현한다.
 */
public interface VendorAdapter {

    /**
     * 벤더 이름을 반환한다 (예: "soniox", "deepgram", "azure", "assemblyai").
     */
    String getVendorName();

    /**
     * 스트리밍 전사를 시작한다.
     *
     * @param sessionId 세션 식별자
     * @param onSegment 전사 세그먼트가 생성될 때마다 호출되는 콜백
     */
    void startStreaming(String sessionId, Consumer<TranscriptionSegment> onSegment);

    /**
     * 오디오 청크를 벤더에 전송한다.
     *
     * @param pcmData PCM 16-bit LE 오디오 데이터
     */
    void sendAudioChunk(byte[] pcmData);

    /**
     * 스트리밍을 종료한다.
     */
    void stopStreaming();

    /**
     * 벤더 연결 상태를 확인한다.
     */
    boolean isConnected();
}
