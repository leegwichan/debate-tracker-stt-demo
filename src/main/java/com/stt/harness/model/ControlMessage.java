package com.stt.harness.model;

/**
 * 브라우저 -> 서버 제어 메시지.
 * type: START(세션 시작), STOP(세션 종료).
 */
public record ControlMessage(
        String type,
        String sessionId
) {

    /** 제어 메시지 타입 상수 */
    public static final String TYPE_START = "START";
    public static final String TYPE_STOP = "STOP";
}
