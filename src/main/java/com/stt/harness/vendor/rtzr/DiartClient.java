package com.stt.harness.vendor.rtzr;

/**
 * 화자 세그먼트 데이터 모델.
 * 화자분리 엔진(Deepgram, diart 등)에서 생성된 화자 레이블과 시간 범위를 담는다.
 */
public class DiartClient {

    /** 화자 세그먼트: speaker 레이블 + 시간 범위 */
    public record DiartSegment(String speaker, double start, double end) {}
}
