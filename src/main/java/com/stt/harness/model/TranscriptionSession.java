package com.stt.harness.model;

import java.util.List;

/**
 * 하나의 전사 세션 결과. 세션 ID, 오디오 파일 경로, 총 길이, 세그먼트 목록을 포함한다.
 */
public record TranscriptionSession(
        String sessionId,
        String audioFile,
        double duration,
        List<TranscriptionSegment> segments
) {}
