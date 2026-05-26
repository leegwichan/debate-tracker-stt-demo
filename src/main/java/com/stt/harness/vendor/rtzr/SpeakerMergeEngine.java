package com.stt.harness.vendor.rtzr;

import com.stt.harness.model.TranscriptionSegment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * RTZR의 단어별 타임스탬프와 diart의 화자 세그먼트를 병합한다.
 *
 * 알고리즘:
 * 1. 각 RTZR 단어의 [start, end]와 겹치는 diart 세그먼트를 찾는다
 * 2. 최대 overlap인 세그먼트의 speaker를 할당한다
 * 3. 같은 speaker의 연속 단어를 하나의 TranscriptionSegment로 그룹핑한다
 */
public class SpeakerMergeEngine {

    private static final Logger log = LoggerFactory.getLogger(SpeakerMergeEngine.class);
    private static final String FALLBACK_SPEAKER = "Speaker_0";

    private final Consumer<TranscriptionSegment> segmentCallback;
    private String lastKnownSpeaker = FALLBACK_SPEAKER;

    public SpeakerMergeEngine(Consumer<TranscriptionSegment> segmentCallback) {
        this.segmentCallback = segmentCallback;
    }

    /**
     * RTZR final 결과와 diart 세그먼트를 병합하여 TranscriptionSegment를 emit한다.
     *
     * @param rtzrResult RTZR 전사 결과 (텍스트 + 단어별 타임스탬프)
     * @param diartSegments diart 화자 세그먼트 버퍼 스냅샷
     */
    public void merge(RtzrClient.RtzrResult rtzrResult, List<DiartClient.DiartSegment> diartSegments) {
        List<RtzrClient.RtzrWord> words = rtzrResult.words();

        // words가 비어있으면 텍스트 전체를 하나의 세그먼트로 emit
        if (words.isEmpty()) {
            segmentCallback.accept(new TranscriptionSegment(
                    0, 0, lastKnownSpeaker, rtzrResult.text()));
            return;
        }

        log.info("[merge] RTZR words={}, diart segments={}", words.size(), diartSegments.size());

        // 각 단어에 speaker 할당
        List<LabeledWord> labeledWords = new ArrayList<>();
        for (RtzrClient.RtzrWord word : words) {
            String speaker = findSpeaker(word.startTime(), word.endTime(), diartSegments);
            labeledWords.add(new LabeledWord(word, speaker));
        }

        // 같은 speaker의 연속 단어를 그룹핑하여 emit
        String currentSpeaker = null;
        double currentStart = 0;
        double currentEnd = 0;
        StringBuilder textBuffer = new StringBuilder();

        for (LabeledWord lw : labeledWords) {
            if (currentSpeaker != null && !currentSpeaker.equals(lw.speaker)) {
                // speaker가 바뀜 → 이전 그룹 flush
                emit(currentStart, currentEnd, currentSpeaker, textBuffer.toString().trim());
                textBuffer.setLength(0);
                currentStart = lw.word.startTime();
            }

            if (currentSpeaker == null) {
                currentStart = lw.word.startTime();
            }

            currentSpeaker = lw.speaker;
            currentEnd = lw.word.endTime();
            if (textBuffer.length() > 0) {
                textBuffer.append(" ");
            }
            textBuffer.append(lw.word.word());
        }

        // 마지막 그룹 flush
        if (textBuffer.length() > 0 && currentSpeaker != null) {
            emit(currentStart, currentEnd, currentSpeaker, textBuffer.toString().trim());
        }
    }

    private String findSpeaker(double wordStart, double wordEnd, List<DiartClient.DiartSegment> segments) {
        if (segments == null || segments.isEmpty()) {
            return lastKnownSpeaker;
        }

        String bestSpeaker = null;
        double bestOverlap = 0;

        for (DiartClient.DiartSegment seg : segments) {
            double overlapStart = Math.max(wordStart, seg.start());
            double overlapEnd = Math.min(wordEnd, seg.end());
            double overlap = Math.max(0, overlapEnd - overlapStart);

            if (overlap > bestOverlap) {
                bestOverlap = overlap;
                bestSpeaker = normalizeSpeaker(seg.speaker());
            }
        }

        if (bestSpeaker != null) {
            lastKnownSpeaker = bestSpeaker;
            return bestSpeaker;
        }

        // overlap이 없으면 시간적으로 가장 가까운 세그먼트 사용
        double minDistance = Double.MAX_VALUE;
        for (DiartClient.DiartSegment seg : segments) {
            double distance = Math.min(
                    Math.abs(wordStart - seg.end()),
                    Math.abs(seg.start() - wordEnd));
            if (distance < minDistance) {
                minDistance = distance;
                bestSpeaker = normalizeSpeaker(seg.speaker());
            }
        }

        if (bestSpeaker != null && minDistance < 2.0) {
            lastKnownSpeaker = bestSpeaker;
            return bestSpeaker;
        }

        return lastKnownSpeaker;
    }

    private String normalizeSpeaker(String speaker) {
        // "SPEAKER_00" → "Speaker_0", "SPEAKER_01" → "Speaker_1"
        if (speaker.startsWith("SPEAKER_")) {
            try {
                int idx = Integer.parseInt(speaker.substring(8));
                return "Speaker_" + idx;
            } catch (NumberFormatException e) {
                return "Speaker_" + speaker.substring(8);
            }
        }
        if (speaker.startsWith("speaker")) {
            return "S" + speaker.substring(1); // "speaker0" → "Speaker0"
        }
        return speaker;
    }

    private void emit(double start, double end, String speaker, String text) {
        if (text.isEmpty()) return;
        segmentCallback.accept(new TranscriptionSegment(start, end, speaker, text));
    }

    private record LabeledWord(RtzrClient.RtzrWord word, String speaker) {}
}
