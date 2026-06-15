package com.stt.harness.vendor.clova;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import com.nbp.cdncp.nest.grpc.proto.v1.*;
import com.stt.harness.config.VendorProperties;
import com.stt.harness.model.TranscriptionSegment;
import com.stt.harness.vendor.VendorAdapter;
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
import java.util.function.Consumer;

/**
 * 네이버 클로바 Speech API 어댑터 (gRPC NEST protocol).
 *
 * <ul>
 *   <li>호스트: clovaspeech-gw.ncloud.com:50051 (TLS)</li>
 *   <li>인증: metadata "authorization: Bearer &lt;secret&gt;" (lowercase header 필수)</li>
 *   <li>오디오: 16 kHz / 16-bit / mono PCM</li>
 *   <li>partial/final 구분: response.contents JSON의 transcription.epFlag</li>
 *   <li>화자분리: nest.proto에 필드 자체가 없음 → speaker "Speaker_0" 고정</li>
 * </ul>
 *
 * 참고: https://api.ncloud-docs.com/docs/ai-application-service-clovaspeech-grpc
 */
@Component
@ConditionalOnProperty(name = "stt.vendors.clova.enabled", havingValue = "true")
public class ClovaAdapter implements VendorAdapter {

    private static final Logger log = LoggerFactory.getLogger(ClovaAdapter.class);
    private static final String VENDOR_NAME = "clova";
    private static final String GRPC_HOST = "clovaspeech-gw.ncloud.com";
    private static final int GRPC_PORT = 50051;

    private final VendorProperties.ClovaConfig config;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AtomicBoolean connected = new AtomicBoolean(false);

    private ManagedChannel channel;
    private StreamObserver<NestRequest> requestStream;
    private Consumer<TranscriptionSegment> segmentCallback;
    private String currentSessionId;

    // NEST는 매 응답마다 새 chunk만 보내고 position으로 누적 오프셋을 알려줌
    private final StringBuilder cumulativeText = new StringBuilder();
    private double currentSegmentStart = 0.0;

    public ClovaAdapter(VendorProperties vendorProperties) {
        this.config = vendorProperties.clova();
        if (config == null) {
            throw new IllegalStateException("Clova config is null");
        }
        log.info("[{}] 어댑터 초기화: language={}", VENDOR_NAME, config.language());
    }

    @Override
    public String getVendorName() {
        return VENDOR_NAME;
    }

    @Override
    public void startStreaming(String sessionId, Consumer<TranscriptionSegment> onSegment) {
        this.segmentCallback = onSegment;
        this.currentSessionId = sessionId;
        this.cumulativeText.setLength(0);
        this.currentSegmentStart = 0.0;

        Thread.startVirtualThread(() -> {
            try {
                log.info("[{}] 스트리밍 시작: session={}", VENDOR_NAME, sessionId);

                // 1. gRPC 채널 생성 (TLS)
                createGrpcChannel();

                // 2. Bi-directional streaming 시작
                startBidirectionalStreaming();

                // 3. CONFIG 메시지 전송 (첫 프레임)
                sendConfigMessage();

                connected.set(true);
                log.info("[{}] 스트리밍 연결 성공", VENDOR_NAME);

            } catch (Exception e) {
                log.error("[{}] 스트리밍 시작 실패: {}", VENDOR_NAME, e.getMessage(), e);
                connected.set(false);
            }
        });
    }

    private void createGrpcChannel() {
        log.info("[{}] gRPC 채널 생성: host={}, port={}", VENDOR_NAME, GRPC_HOST, GRPC_PORT);

        // TLS 채널 생성 (공식 엔드포인트는 TLS 필수)
        this.channel = NettyChannelBuilder
                .forAddress(GRPC_HOST, GRPC_PORT)
                .useTransportSecurity()  // TLS 활성화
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
                handleResponse(response.getContents());
            }

            @Override
            public void onError(Throwable t) {
                io.grpc.Status status = io.grpc.Status.fromThrowable(t);
                log.error("[{}] 응답 스트림 에러: code={}, description={}, cause={}",
                        VENDOR_NAME, status.getCode(), status.getDescription(),
                        t.getCause() != null ? t.getCause().getMessage() : "none");
                connected.set(false);
            }

            @Override
            public void onCompleted() {
                log.info("[{}] 응답 스트림 완료", VENDOR_NAME);

                // 발화 끝에 epFlag=true가 안 와도 누적된 텍스트는 final로 emit
                if (cumulativeText.length() > 0) {
                    emitFinalSegment();
                }

                connected.set(false);
            }
        });

        log.debug("[{}] Bi-directional streaming 시작 완료", VENDOR_NAME);
    }

    private void sendConfigMessage() {
        try {
            // 언어 코드: ISO-639-1 (ko, en, ja 등)
            String language = config.language() != null ? config.language() : "ko";
            if (language.equals("ko-KR")) {
                language = "ko";  // ISO-639-1 변환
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

    private void handleResponse(String contentsJson) {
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

            // 빈 응답 (silence/EPD durationThreshold)도 종종 옴
            if (text.isEmpty()) {
                return;
            }

            // position은 이번 chunk가 시작되는 cumulative character offset
            // 예: position=0 "마이"(2) → position=2 "크 테스"(4) → position=6 "트"(2)
            int position = trans.path("position").asInt(cumulativeText.length());
            if (position < 0) position = 0;
            if (position > cumulativeText.length()) position = cumulativeText.length();

            cumulativeText.setLength(position);
            cumulativeText.append(text);

            boolean isFinal = trans.path("epFlag").asBoolean(false);
            Double endTimestamp = trans.has("endTimestamp")
                    ? trans.get("endTimestamp").asDouble() / 1000.0 : null;

            String fullText = cumulativeText.toString();

            if (isFinal) {
                // EPD가 발화 끝을 감지 → final segment emit
                emitFinalSegment();

                // 누적 리셋 (다음 segment를 위해)
                cumulativeText.setLength(0);
                currentSegmentStart = endTimestamp != null ? endTimestamp : currentSegmentStart;
            } else {
                // Partial result (중간 결과) - 로그만
                log.debug("[{}] Partial: {}", VENDOR_NAME, fullText);
            }

        } catch (Exception e) {
            log.error("[{}] 응답 처리 실패: {}", VENDOR_NAME, e.getMessage(), e);
        }
    }

    private void emitFinalSegment() {
        String text = cumulativeText.toString().trim();
        if (text.isEmpty()) {
            return;
        }

        // NEST는 타임스탬프를 제공하지만, 정확한 start는 추적하기 어려움
        // 간단하게 이전 segment의 end를 현재 start로 사용
        double endTime = currentSegmentStart + (text.length() * 0.1); // 대략 추정

        TranscriptionSegment segment = new TranscriptionSegment(
                currentSegmentStart,
                endTime,
                "Speaker_0",  // 클로바 streaming은 화자 분리 미제공
                text
        );

        if (segmentCallback != null) {
            segmentCallback.accept(segment);
        }

        log.info("[{}] Final segment: [{}-{}] {}", VENDOR_NAME, currentSegmentStart, endTime, text);
        currentSegmentStart = endTime;
    }

    @Override
    public void sendAudioChunk(byte[] pcmData) {
        if (!connected.get() || requestStream == null) {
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
            log.error("[{}] 오디오 전송 실패: {}", VENDOR_NAME, e.getMessage(), e);
        }
    }

    @Override
    public void stopStreaming() {
        log.info("[{}] 스트리밍 중지: session={}", VENDOR_NAME, currentSessionId);

        connected.set(false);

        // 마지막 누적 텍스트 emit
        if (cumulativeText.length() > 0) {
            emitFinalSegment();
            cumulativeText.setLength(0);
        }

        // gRPC 요청 스트림 종료
        if (requestStream != null) {
            try {
                requestStream.onCompleted();
                log.debug("[{}] 요청 스트림 종료 신호 전송", VENDOR_NAME);
            } catch (Exception e) {
                log.warn("[{}] 요청 스트림 종료 실패: {}", VENDOR_NAME, e.getMessage());
            }
        }

        // gRPC 채널 종료
        if (channel != null && !channel.isShutdown()) {
            try {
                channel.shutdown().awaitTermination(5, TimeUnit.SECONDS);
                log.info("[{}] gRPC 채널 종료 완료", VENDOR_NAME);
            } catch (InterruptedException e) {
                log.warn("[{}] 채널 종료 타임아웃", VENDOR_NAME);
                channel.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public boolean isConnected() {
        return connected.get() && channel != null && !channel.isShutdown();
    }
}
