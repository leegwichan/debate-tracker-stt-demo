package com.stt.harness.vendor.rtzr;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

/**
 * RTZR OAuth 토큰 발급 및 캐싱.
 * POST /v1/authenticate (client_id + client_secret) → Bearer access_token
 */
public class RtzrAuthManager {

    private static final Logger log = LoggerFactory.getLogger(RtzrAuthManager.class);
    private static final ObjectMapper mapper = new ObjectMapper();

    private final String authEndpoint;
    private final String clientId;
    private final String clientSecret;
    private final HttpClient httpClient;

    private volatile String cachedToken;

    public RtzrAuthManager(String authEndpoint, String clientId, String clientSecret) {
        this.authEndpoint = authEndpoint;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.httpClient = HttpClient.newHttpClient();
    }

    /**
     * 토큰을 반환한다. 캐시된 토큰이 없으면 새로 발급한다.
     */
    public String getToken() {
        if (cachedToken != null) {
            return cachedToken;
        }
        return refreshToken();
    }

    /**
     * 토큰을 강제로 재발급한다.
     */
    public String refreshToken() {
        try {
            String body = "client_id=" + URLEncoder.encode(clientId, StandardCharsets.UTF_8)
                    + "&client_secret=" + URLEncoder.encode(clientSecret, StandardCharsets.UTF_8);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(authEndpoint))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                JsonNode root = mapper.readTree(response.body());
                cachedToken = root.path("access_token").asText("");
                if (cachedToken.isEmpty()) {
                    log.error("[rtzr-auth] 응답에 access_token 없음: {}", response.body());
                    return null;
                }
                log.info("[rtzr-auth] 토큰 발급 성공");
                return cachedToken;
            } else {
                log.error("[rtzr-auth] 토큰 발급 실패: status={}, body={}", response.statusCode(), response.body());
                return null;
            }
        } catch (Exception e) {
            log.error("[rtzr-auth] 토큰 발급 에러: {}", e.getMessage(), e);
            return null;
        }
    }

    public void invalidateToken() {
        cachedToken = null;
    }
}
