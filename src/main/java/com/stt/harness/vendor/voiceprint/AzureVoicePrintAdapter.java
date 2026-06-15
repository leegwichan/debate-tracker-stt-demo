package com.stt.harness.vendor.voiceprint;

import com.microsoft.cognitiveservices.speech.*;
import com.microsoft.cognitiveservices.speech.audio.*;
import com.stt.harness.config.VendorProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Azure Speech + 보이스 프린트 화자 식별 어댑터.
 *
 * Azure SpeechRecognizer로 텍스트 + 타임스탬프를 받고,
 * voice_print_server.py로 화자 이름을 매칭한다.
 *
 * 기존 AzureAdapter와 달리 ConversationTranscriber가 아닌 SpeechRecognizer를 사용하여
 * Azure 자체 화자 분리를 비활성화하고 보이스 프린트 기반 식별만 사용한다.
 */
@Component
@ConditionalOnProperty(name = "stt.vendors.azureVoiceprint.enabled", havingValue = "true", matchIfMissing = false)
public class AzureVoicePrintAdapter extends VoicePrintAdapterBase {

    private static final Logger log = LoggerFactory.getLogger(AzureVoicePrintAdapter.class);
    private static final String VENDOR_NAME = "azure-voiceprint";

    private final VendorProperties.AzureVoicePrintConfig config;
    private final AtomicBoolean sttConnected = new AtomicBoolean(false);
    private boolean enabled = true;

    private PushAudioInputStream pushStream;
    private AudioConfig audioConfig;
    private SpeechConfig speechConfig;
    private SpeechRecognizer recognizer;

    public AzureVoicePrintAdapter(VendorProperties vendorProperties) {
        super(
            VENDOR_NAME,
            "ws://localhost:7007",  // voice_print_server.py 기본 포트
            20_000  // 20초 병합 타임아웃
        );

        this.config = vendorProperties.azureVoiceprint();
        log.info("[{}] 어댑터 인스턴스 생성, config: {}", VENDOR_NAME, config);
        if (config == null || !config.enabled() || config.subscriptionKey() == null
                || config.subscriptionKey().isBlank() || config.subscriptionKey().equals("your-key-here")) {
            log.warn("[{}] Azure API 키 미설정, 비활성화", VENDOR_NAME);
            enabled = false;
        } else {
            log.info("[{}] 어댑터 활성화됨", VENDOR_NAME);
        }
    }

    @Override
    protected void startSttStreaming(String sessionId) {
        if (!enabled) {
            log.warn("[{}] 비활성화 상태, STT 스트리밍 시작 불가", VENDOR_NAME);
            return;
        }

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

            // SpeechRecognizer 생성 (화자 분리 없이 텍스트만)
            recognizer = new SpeechRecognizer(speechConfig, audioConfig);

            // final 결과 이벤트
            recognizer.recognized.addEventListener((s, e) -> {
                if (e.getResult().getReason() == ResultReason.RecognizedSpeech) {
                    String text = e.getResult().getText();
                    if (text == null || text.isEmpty()) return;

                    long offsetTicks = e.getResult().getOffset().longValue();
                    long durationTicks = e.getResult().getDuration().longValue();
                    double startSec = offsetTicks / 10_000_000.0;
                    double endSec = (offsetTicks + durationTicks) / 10_000_000.0;

                    // 베이스 클래스의 병합 로직으로 전달
                    onSttResult(text, startSec, endSec);

                    log.debug("[{}] STT 결과: '{}' [{}-{}]", VENDOR_NAME, text, startSec, endSec);
                }
            });

            // partial 결과 (로그만)
            recognizer.recognizing.addEventListener((s, e) -> {
                String partialText = e.getResult().getText();
                if (partialText != null && !partialText.isEmpty()) {
                    log.debug("[{}] partial: {}", VENDOR_NAME, partialText);
                }
            });

            // 세션 시작/종료 이벤트
            recognizer.sessionStarted.addEventListener((s, e) -> {
                log.info("[{}] Azure STT 세션 시작", VENDOR_NAME);
                sttConnected.set(true);
            });

            recognizer.sessionStopped.addEventListener((s, e) -> {
                log.info("[{}] Azure STT 세션 종료", VENDOR_NAME);
                sttConnected.set(false);
            });

            // 취소 이벤트
            recognizer.canceled.addEventListener((s, e) -> {
                log.error("[{}] Azure STT 취소: reason={}, errorCode={}, errorDetails={}",
                        VENDOR_NAME, e.getReason(), e.getErrorCode(), e.getErrorDetails());
                sttConnected.set(false);
            });

            // 인식 시작 (continuous mode)
            recognizer.startContinuousRecognitionAsync().get();
            log.info("[{}] Azure STT 시작 성공", VENDOR_NAME);

        } catch (Exception e) {
            log.error("[{}] Azure STT 연결 실패: {}", VENDOR_NAME, e.getMessage(), e);
            sttConnected.set(false);
        }
    }

    @Override
    protected void sendAudioToStt(byte[] pcmData) {
        if (!enabled || !sttConnected.get() || pushStream == null) {
            return;
        }
        try {
            pushStream.write(pcmData);
        } catch (Exception e) {
            log.error("[{}] Azure STT 오디오 전송 에러: {}", VENDOR_NAME, e.getMessage());
        }
    }

    @Override
    protected void stopSttStreaming() {
        log.info("[{}] Azure STT 중지", VENDOR_NAME);

        if (pushStream != null) {
            try {
                pushStream.close();
            } catch (Exception e) {
                log.warn("[{}] PushStream 닫기 에러: {}", VENDOR_NAME, e.getMessage());
            }
        }

        if (recognizer != null) {
            try {
                recognizer.stopContinuousRecognitionAsync().get();
            } catch (Exception e) {
                log.warn("[{}] Azure STT 중지 에러: {}", VENDOR_NAME, e.getMessage());
            }
        }

        cleanup();
        sttConnected.set(false);
    }

    private void cleanup() {
        if (recognizer != null) { recognizer.close(); recognizer = null; }
        if (audioConfig != null) { audioConfig.close(); audioConfig = null; }
        if (speechConfig != null) { speechConfig.close(); speechConfig = null; }
        pushStream = null;
    }

    @Override
    protected boolean isSttConnected() {
        return sttConnected.get() && enabled;
    }
}
