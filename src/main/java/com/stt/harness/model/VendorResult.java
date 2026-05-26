package com.stt.harness.model;

import java.util.List;

/**
 * 벤더별 전사 결과 래퍼. 벤더 이름과 해당 벤더의 세션 결과를 묶는다.
 */
public record VendorResult(
        String vendorName,
        TranscriptionSession session
) {}
