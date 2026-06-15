package com.stt.harness.model;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * 브라우저 -> 서버 제어 메시지.
 * type: START(세션 시작), STOP(세션 종료), ENROLL(화자 등록).
 */
public record ControlMessage(
        String type,
        @JsonProperty("session_id") String sessionId,
        String name,
        @JsonProperty("duration_sec") Integer durationSec
) {

    /** 제어 메시지 타입 상수 */
    public static final String TYPE_START = "START";
    public static final String TYPE_STOP = "STOP";
    public static final String TYPE_ENROLL = "ENROLL";
}
