package com.stt.harness.config;

import com.stt.harness.websocket.AudioWebSocketHandler;
import com.stt.harness.websocket.DashboardWebSocketHandler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * WebSocket 설정.
 * /ws/audio: 브라우저에서 오디오 바이너리 스트림 수신 (고빈도).
 * /ws/dashboard: 대시보드로 전사 결과 text 메시지 전송 (저빈도).
 */
@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final AudioWebSocketHandler audioWebSocketHandler;
    private final DashboardWebSocketHandler dashboardWebSocketHandler;

    public WebSocketConfig(AudioWebSocketHandler audioWebSocketHandler,
                           DashboardWebSocketHandler dashboardWebSocketHandler) {
        this.audioWebSocketHandler = audioWebSocketHandler;
        this.dashboardWebSocketHandler = dashboardWebSocketHandler;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(audioWebSocketHandler, "/ws/audio")
                .setAllowedOrigins("*");
        registry.addHandler(dashboardWebSocketHandler, "/ws/dashboard")
                .setAllowedOrigins("*");
    }
}
