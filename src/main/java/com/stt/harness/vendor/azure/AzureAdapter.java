package com.stt.harness.vendor.azure;

import com.microsoft.cognitiveservices.speech.*;
import com.microsoft.cognitiveservices.speech.audio.*;
import com.microsoft.cognitiveservices.speech.transcription.*;
import com.stt.harness.config.VendorProperties;
import com.stt.harness.model.TranscriptionSegment;
import com.stt.harness.vendor.VendorAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Azure AI Speech STT 벤더 어댑터.
 * ConversationTranscriber를 사용하여 화자분리 + 한국어 전사를 수행한다.
 */
@Component
public class AzureAdapter implements VendorAdapter {

    private static final Logger log = LoggerFactory.getLogger(AzureAdapter.class);
    private static final String VENDOR_NAME = "azure";

    private final VendorProperties.AzureConfig config;
    private final AtomicBoolean connected = new AtomicBoolean(false);

    private PushAudioInputStream pushStream;
    private AudioConfig audioConfig;
    private SpeechConfig speechConfig;
    private ConversationTranscriber transcriber;
    private Consumer<TranscriptionSegment> segmentCallback;
    private String currentSessionId;
    private boolean enabled = true;

    public AzureAdapter(VendorProperties vendorProperties) {
        this.config = vendorProperties.azure();
        if (config == null || !config.enabled() || config.subscriptionKey() == null
                || config.subscriptionKey().isBlank() || config.subscriptionKey().equals("your-key-here")) {
            log.warn("[{}] API 키 미설정, 이 벤더를 비활성화합니다", VENDOR_NAME);
            enabled = false;
        }
    }

    @Override
    public String getVendorName() {
        return VENDOR_NAME;
    }

    @Override
    public void startStreaming(String sessionId, Consumer<TranscriptionSegment> onSegment) {
        if (!enabled) {
            log.warn("[{}] 비활성화 상태, 스트리밍을 시작하지 않습니다", VENDOR_NAME);
            return;
        }
        this.segmentCallback = onSegment;
        this.currentSessionId = sessionId;
        connect();
    }

    private void connect() {
        try {
            String region = config.region() != null && !config.region().isBlank()
                    ? config.region() : "koreacentral";
            String language = config.language() != null && !config.language().isBlank()
                    ? config.language() : "ko-KR";

            // SpeechConfig 설정
            speechConfig = SpeechConfig.fromSubscription(config.subscriptionKey(), region);
            speechConfig.setSpeechRecognitionLanguage(language);
            speechConfig.setProfanity(ProfanityOption.Raw);
            speechConfig.setProperty(PropertyId.Speech_SegmentationSilenceTimeoutMs,
                    String.valueOf(config.silenceTimeoutMs() > 0 ? config.silenceTimeoutMs() : 500));
            speechConfig.enableDictation();
            speechConfig.setOutputFormat(OutputFormat.Detailed);

            // PushAudioInputStream 설정 (PCM 16kHz mono 16bit)
            AudioStreamFormat format = AudioStreamFormat.getWaveFormatPCM(16000, (short) 16, (short) 1);
            pushStream = AudioInputStream.createPushStream(format);
            audioConfig = AudioConfig.fromStreamInput(pushStream);

            // ConversationTranscriber 생성 (화자분리 기본 지원)
            transcriber = new ConversationTranscriber(speechConfig, audioConfig);

            // final 결과 이벤트
            transcriber.transcribed.addEventListener((s, e) -> {
                if (e.getResult().getReason() == ResultReason.RecognizedSpeech) {
                    String text = e.getResult().getText();
                    if (text == null || text.isEmpty()) return;

                    String speakerId = e.getResult().getSpeakerId();
                    String speaker = normalizeSpeaker(speakerId);

                    long offsetTicks = e.getResult().getOffset().longValue();
                    long durationTicks = e.getResult().getDuration().longValue();
                    double startSec = offsetTicks / 10_000_000.0;
                    double endSec = (offsetTicks + durationTicks) / 10_000_000.0;

                    if (segmentCallback != null) {
                        segmentCallback.accept(new TranscriptionSegment(startSec, endSec, speaker, text));
                    }
                }
            });

            // partial 결과 (로그만)
            transcriber.transcribing.addEventListener((s, e) -> {
                String partialText = e.getResult().getText();
                if (partialText != null && !partialText.isEmpty()) {
                    log.debug("[{}] partial: {}", VENDOR_NAME, partialText);
                }
            });

            // 세션 시작/종료 이벤트
            transcriber.sessionStarted.addEventListener((s, e) -> {
                log.info("[{}] 세션 시작", VENDOR_NAME);
                connected.set(true);
            });

            transcriber.sessionStopped.addEventListener((s, e) -> {
                log.info("[{}] 세션 종료", VENDOR_NAME);
                connected.set(false);
            });

            // 취소 이벤트
            transcriber.canceled.addEventListener((s, e) -> {
                log.error("[{}] 인식 취소: reason={}, errorCode={}, errorDetails={}",
                        VENDOR_NAME, e.getReason(), e.getErrorCode(), e.getErrorDetails());
            });

            // 전사 시작
            transcriber.startTranscribingAsync().get();
            log.info("[{}] 전사 시작 성공, session={}", VENDOR_NAME, currentSessionId);

        } catch (Exception e) {
            log.error("[{}] 연결 실패: {}", VENDOR_NAME, e.getMessage(), e);
            connected.set(false);
        }
    }

    private String normalizeSpeaker(String speakerId) {
        if (speakerId == null || speakerId.isEmpty() || "Unknown".equals(speakerId)) {
            return "Speaker_Unknown";
        }
        if (speakerId.startsWith("Guest_")) {
            return "Speaker_" + speakerId.substring(6);
        }
        return "Speaker_" + speakerId;
    }

    @Override
    public void sendAudioChunk(byte[] pcmData) {
        if (!enabled || !connected.get() || pushStream == null) {
            return;
        }
        try {
            pushStream.write(pcmData);
        } catch (Exception e) {
            log.error("[{}] 오디오 전송 에러: {}", VENDOR_NAME, e.getMessage(), e);
        }
    }

    @Override
    public void stopStreaming() {
        log.info("[{}] stopStreaming called", VENDOR_NAME);
        segmentCallback = null;
        if (pushStream != null) {
            try {
                pushStream.close();
            } catch (Exception e) {
                log.warn("[{}] PushStream 닫기 에러: {}", VENDOR_NAME, e.getMessage());
            }
        }
        if (transcriber != null) {
            try {
                transcriber.stopTranscribingAsync().get();
            } catch (Exception e) {
                log.warn("[{}] 전사 중지 에러: {}", VENDOR_NAME, e.getMessage());
            }
        }
        cleanup();
        connected.set(false);
        currentSessionId = null;
    }

    private void cleanup() {
        if (transcriber != null) { transcriber.close(); transcriber = null; }
        if (audioConfig != null) { audioConfig.close(); audioConfig = null; }
        if (speechConfig != null) { speechConfig.close(); speechConfig = null; }
        pushStream = null;
    }

    @Override
    public boolean isConnected() {
        return connected.get();
    }
}
