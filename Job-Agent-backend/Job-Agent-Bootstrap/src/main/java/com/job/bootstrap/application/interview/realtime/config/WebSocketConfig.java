package com.job.bootstrap.application.interview.realtime.config;

import com.job.bootstrap.application.interview.realtime.InterviewRealtimeProperties;
import com.job.bootstrap.application.interview.realtime.InterviewWsHandler;
import com.job.bootstrap.application.interview.realtime.VolcanoTtsProperties;
import com.job.bootstrap.application.interview.realtime.InterviewWsHandshakeInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * 功能: 注册面试 WebSocket。
 */
@Configuration
@EnableWebSocket
@RequiredArgsConstructor
@EnableConfigurationProperties({InterviewRealtimeProperties.class, VolcanoTtsProperties.class})
public class WebSocketConfig implements WebSocketConfigurer {

    private final InterviewWsHandler interviewWsHandler;
    private final InterviewWsHandshakeInterceptor handshakeInterceptor;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(interviewWsHandler, "/ws/interview")
                .addInterceptors(handshakeInterceptor)
                .setAllowedOriginPatterns("*");
    }
}
