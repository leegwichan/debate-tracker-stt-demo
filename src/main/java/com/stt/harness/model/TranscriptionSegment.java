package com.stt.harness.model;

/**
 * 단일 전사 세그먼트. 화자별 발화 구간과 텍스트를 담는다.
 */
public record TranscriptionSegment(
        double start,
        double end,
        String speaker,
        String text
) {}
