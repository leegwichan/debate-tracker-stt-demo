package com.stt.harness.vendor.voiceprint;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import com.nbp.cdncp.nest.grpc.proto.v1.*;
import com.stt.harness.config.VendorProperties;
import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 네이버 클로바 STT + 보이스 프린트 화자 식별 어댑터.
 *
 * <ul>
 *   <li>STT: Clova gRPC NEST protocol (clovaspeech-gw.ncloud.com:50051)</li>
 *   <li>화자 식별: voice_print_server.py (ws://localhost:7008)</li>
 *   <li>병합: 타임스탬프 기반 STT 텍스트 + 화자 이름 매칭</li>
 * </ul>
 *
 * 아키텍처:
 * 1. Clova gRPC → 텍스트 + 타임스탬프 → onSttResult()
 * 2. VoicePrintDiartClient → 오디오 → 화자 세그먼트
 * 3. VoicePrintAdapterBase → 병합 → emit(text, speaker_name, timestamps)
 */
@Component
@ConditionalOnProperty(name = "stt.vendors.clovaVoiceprint.enabled", havingValue = "true")
public class ClovaVoicePrintAdapter extends VoicePrintAdapterBase {

    private static final Logger log = LoggerFactory.getLogger(ClovaVoicePrintAdapter.class);
    private static final String VENDOR_NAME = "clova-voiceprint";
    private static final String GRPC_HOST = "clovaspeech-gw.ncloud.com";
    private static final int GRPC_PORT = 50051;

    private final VendorProperties.ClovaVoicePrintConfig config;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicBoolean sttConnected = new AtomicBoolean(false);

    private ManagedChannel channel;
    private StreamObserver<NestRequest> requestStream;

    // NEST는 매 응답마다 새 chunk만 보내고 position으로 누적 오프셋 알려줌
    private final StringBuilder cumulativeText = new StringBuilder();
    private double currentSegmentStart = 0.0;

    public ClovaVoicePrintAdapter(VendorProperties vendorProperties) {
        super(
            VENDOR_NAME,
            "ws://localhost:7008",  // voice_print_server.py 포트 (clova용)
            20_000  // 20초 병합 타임아웃
        );

        this.config = vendorProperties.clovaVoiceprint();
        log.info("[{}] 어댑터 인스턴스 생성, config: {}", VENDOR_NAME, config);
        if (config == null || !config.enabled() || config.secretKey() == null
                || config.secretKey().isBlank() || config.secretKey().equals("your-key-here")) {
            log.warn("[{}] Clova Secret Key 미설정, 비활성화", VENDOR_NAME);
        } else {
            log.info("[{}] 어댑터 활성화됨", VENDOR_NAME);
        }
    }

    @Override
    protected void startSttStreaming(String sessionId) {
        if (config == null || config.secretKey() == null || config.secretKey().isBlank()) {
            log.warn("[{}] Clova Secret Key 미설정, STT 스트리밍 시작 불가", VENDOR_NAME);
            return;
        }

        Thread.startVirtualThread(() -> {
            try {
                log.info("[{}] Clova gRPC STT 연결 시작: session={}", VENDOR_NAME, sessionId);

                // 1. gRPC 채널 생성 (TLS)
                createGrpcChannel();

                // 2. Bi-directional streaming 시작
                startBidirectionalStreaming();

                // 3. CONFIG 메시지 전송 (첫 프레임)
                sendConfigMessage();

                sttConnected.set(true);
                log.info("[{}] Clova STT 연결 성공", VENDOR_NAME);

            } catch (Exception e) {
                log.error("[{}] Clova STT 연결 실패: {}", VENDOR_NAME, e.getMessage(), e);
                sttConnected.set(false);
            }
        });
    }

    private void createGrpcChannel() {
        log.info("[{}] gRPC 채널 생성: host={}, port={}", VENDOR_NAME, GRPC_HOST, GRPC_PORT);

        // TLS 채널 생성 (공식 엔드포인트는 TLS 필수)
        this.channel = NettyChannelBuilder
                .forAddress(GRPC_HOST, GRPC_PORT)
                .useTransportSecurity()
                .build();

        log.info("[{}] gRPC 채널 생성 완료", VENDOR_NAME);
    }

    private void startBidirectionalStreaming() {
        // Clova Speech gRPC API 인증: authorization 메타데이터 (Bearer 토큰)
        Metadata metadata = new Metadata();
        metadata.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER),
                "Bearer " + config.secretKey());

        ClientInterceptor interceptor = MetadataUtils.newAttachHeadersInterceptor(metadata);

        NestServiceGrpc.NestServiceStub stub = NestServiceGrpc.newStub(channel)
                .withInterceptors(interceptor);

        this.requestStream = stub.recognize(new StreamObserver<NestResponse>() {
            @Override
            public void onNext(NestResponse response) {
                handleSttResponse(response.getContents());
            }

            @Override
            public void onError(Throwable t) {
                io.grpc.Status status = io.grpc.Status.fromThrowable(t);
                log.error("[{}] Clova STT 응답 스트림 에러: code={}, description={}, cause={}",
                        VENDOR_NAME, status.getCode(), status.getDescription(),
                        t.getCause() != null ? t.getCause().getMessage() : "none");
                sttConnected.set(false);
            }

            @Override
            public void onCompleted() {
                log.info("[{}] Clova STT 응답 스트림 완료", VENDOR_NAME);

                // 발화 끝에 epFlag=true가 안 와도 누적된 텍스트는 전달
                if (cumulativeText.length() > 0) {
                    emitSttResult();
                }

                sttConnected.set(false);
            }
        });

        log.debug("[{}] Bi-directional streaming 시작 완료", VENDOR_NAME);
    }

    private void sendConfigMessage() {
        try {
            // 언어 코드: ISO-639-1 (ko, en, ja 등)
            String language = config.language() != null ? config.language() : "ko";
            if (language.equals("ko-KR")) {
                language = "ko";
            } else if (language.equals("en-US")) {
                language = "en";
            }

            // CONFIG JSON 생성 (작동 확인된 형식)
            String configJson = "{\"transcription\":{\"language\":\"" + language + "\"}}";

            NestRequest configRequest = NestRequest.newBuilder()
                    .setType(RequestType.CONFIG)
                    .setConfig(NestConfig.newBuilder()
                            .setConfig(configJson)
                            .build())
                    .build();

            requestStream.onNext(configRequest);
            log.info("[{}] CONFIG 메시지 전송: {}", VENDOR_NAME, configJson);

        } catch (Exception e) {
            log.error("[{}] CONFIG 메시지 전송 실패: {}", VENDOR_NAME, e.getMessage(), e);
        }
    }

    private void handleSttResponse(String contentsJson) {
        if (contentsJson == null || contentsJson.isBlank()) {
            return;
        }

        try {
            JsonNode node = objectMapper.readTree(contentsJson);
            JsonNode trans = node.path("transcription");

            if (trans.isMissingNode()) {
                return;
            }

            String text = trans.path("text").asText("");

            // 빈 응답 스킵
            if (text.isEmpty()) {
                return;
            }

            // position은 이번 chunk가 시작되는 cumulative character offset
            int position = trans.path("position").asInt(cumulativeText.length());
            if (position < 0) position = 0;
            if (position > cumulativeText.length()) position = cumulativeText.length();

            cumulativeText.setLength(position);
            cumulativeText.append(text);

            boolean isFinal = trans.path("epFlag").asBoolean(false);
            Double endTimestamp = trans.has("endTimestamp")
                    ? trans.get("endTimestamp").asDouble() / 1000.0 : null;

            if (isFinal) {
                // EPD가 발화 끝 감지 → STT 결과 emit
                emitSttResult();

                // 누적 리셋 (다음 segment를 위해)
                cumulativeText.setLength(0);
                currentSegmentStart = endTimestamp != null ? endTimestamp : currentSegmentStart;
            } else {
                // Partial result - 로그만
                log.trace("[{}] Partial: {}", VENDOR_NAME, cumulativeText.toString());
            }

        } catch (Exception e) {
            log.error("[{}] STT 응답 처리 실패: {}", VENDOR_NAME, e.getMessage(), e);
        }
    }

    private void emitSttResult() {
        String text = cumulativeText.toString().trim();
        if (text.isEmpty()) {
            return;
        }

        // 타임스탬프 추정 (NEST는 정확한 start를 제공하지 않음)
        double endTime = currentSegmentStart + (text.length() * 0.1);

        // 베이스 클래스의 병합 로직으로 전달
        onSttResult(text, currentSegmentStart, endTime);

        log.debug("[{}] STT 결과 버퍼링: '{}' [{}-{}]", VENDOR_NAME, text, currentSegmentStart, endTime);
        currentSegmentStart = endTime;
    }

    @Override
    protected void sendAudioToStt(byte[] pcmData) {
        if (!sttConnected.get() || requestStream == null) {
            return;
        }

        try {
            NestRequest dataRequest = NestRequest.newBuilder()
                    .setType(RequestType.DATA)
                    .setData(NestData.newBuilder()
                            .setChunk(ByteString.copyFrom(pcmData))
                            .build())
                    .build();

            requestStream.onNext(dataRequest);

        } catch (Exception e) {
            log.error("[{}] Clova STT 오디오 전송 실패: {}", VENDOR_NAME, e.getMessage(), e);
        }
    }

    @Override
    protected void stopSttStreaming() {
        log.info("[{}] Clova STT 중지", VENDOR_NAME);

        sttConnected.set(false);

        // 마지막 누적 텍스트 emit
        if (cumulativeText.length() > 0) {
            emitSttResult();
            cumulativeText.setLength(0);
        }

        // gRPC 요청 스트림 종료
        if (requestStream != null) {
            try {
                requestStream.onCompleted();
                log.debug("[{}] Clova 요청 스트림 종료 신호 전송", VENDOR_NAME);
            } catch (Exception e) {
                log.warn("[{}] Clova 요청 스트림 종료 실패: {}", VENDOR_NAME, e.getMessage());
            }
        }

        // gRPC 채널 종료
        if (channel != null && !channel.isShutdown()) {
            try {
                channel.shutdown().awaitTermination(5, TimeUnit.SECONDS);
                log.info("[{}] Clova gRPC 채널 종료 완료", VENDOR_NAME);
            } catch (InterruptedException e) {
                log.warn("[{}] 채널 종료 타임아웃", VENDOR_NAME);
                channel.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    protected boolean isSttConnected() {
        return sttConnected.get() && channel != null && !channel.isShutdown();
    }
}
