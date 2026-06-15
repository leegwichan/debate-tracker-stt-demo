package com.stt.harness.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 벤더별 설정 바인딩.
 * application.yml의 stt.vendors 섹션에 매핑된다.
 */
@ConfigurationProperties(prefix = "stt.vendors")
public record VendorProperties(
        SonioxConfig soniox,
        DeepgramConfig deepgram,
        AzureConfig azure,
        AssemblyAiConfig assemblyai,
        RtzrDiartConfig rtzrDiart,
        ClovaConfig clova,
        AzureVoicePrintConfig azureVoiceprint,
        DeepgramVoicePrintConfig deepgramVoiceprint,
        SonioxVoicePrintConfig sonioxVoiceprint,
        ClovaVoicePrintConfig clovaVoiceprint
) {

    public record SonioxConfig(
            boolean enabled,
            String apiKey,
            String endpoint,
            String model,
            int minSpeakers,
            int maxSpeakers
    ) {}

    public record DeepgramConfig(
            boolean enabled,
            String apiKey,
            String model,
            String language,
            boolean smartFormat,
            int utteranceEndMs,
            int endpointingMs
    ) {}

    public record AzureConfig(
            boolean enabled,
            String subscriptionKey,
            String region,
            String language,
            String profanity,
            int silenceTimeoutMs
    ) {}

    public record AssemblyAiConfig(
            boolean enabled,
            String apiKey,
            String endpoint,
            String languageCode
    ) {}

    public record RtzrDiartConfig(
            boolean enabled,
            String clientId,
            String clientSecret,
            String rtzrEndpoint,
            String authEndpoint,
            String diartServerUri,
            int mergeTimeoutSec,
            String language
    ) {}

    public record ClovaConfig(
            boolean enabled,
            String secretKey,
            String endpoint,
            String language
    ) {}

    public record AzureVoicePrintConfig(
            boolean enabled,
            String subscriptionKey,
            String region,
            String language,
            String profanity,
            int silenceTimeoutMs
    ) {}

    public record DeepgramVoicePrintConfig(
            boolean enabled,
            String apiKey,
            String model,
            String language,
            boolean smartFormat,
            int utteranceEndMs,
            int endpointingMs
    ) {}

    public record SonioxVoicePrintConfig(
            boolean enabled,
            String apiKey,
            String endpoint,
            String model,
            int minSpeakers,
            int maxSpeakers
    ) {}

    public record ClovaVoicePrintConfig(
            boolean enabled,
            String secretKey,
            String endpoint,
            String language
    ) {}
}
