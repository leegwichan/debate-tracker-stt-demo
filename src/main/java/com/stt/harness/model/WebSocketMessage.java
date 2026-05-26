package com.stt.harness.model;

/**
 * 서버 -> 대시보드 브라우저로 전송하는 메시지 DTO.
 * type: PARTIAL(진행 중 전사), FINAL(확정 전사), VENDOR_STATUS(벤더 상태),
 *       SESSION_START(세션 시작), SESSION_END(세션 종료).
 */
public record WebSocketMessage(
        String vendor,
        String sessionId,
        String type,
        TranscriptionSegment segment,
        String status
) {
    /** type 상수 */
    public static final String TYPE_PARTIAL = "PARTIAL";
    public static final String TYPE_FINAL = "FINAL";
    public static final String TYPE_VENDOR_STATUS = "VENDOR_STATUS";
    public static final String TYPE_SESSION_START = "SESSION_START";
    public static final String TYPE_SESSION_END = "SESSION_END";

    /** segment가 있는 메시지용 팩토리 (PARTIAL, FINAL) */
    public static WebSocketMessage ofSegment(String vendor, String sessionId, String type, TranscriptionSegment segment) {
        return new WebSocketMessage(vendor, sessionId, type, segment, null);
    }

    /** 벤더 상태 메시지용 팩토리 */
    public static WebSocketMessage ofVendorStatus(String vendor, String sessionId, String status) {
        return new WebSocketMessage(vendor, sessionId, TYPE_VENDOR_STATUS, null, status);
    }

    /** 세션 제어 메시지용 팩토리 (SESSION_START, SESSION_END) */
    public static WebSocketMessage ofSession(String sessionId, String type) {
        return new WebSocketMessage(null, sessionId, type, null, null);
    }
}
