package com.job.bootstrap.config;

import com.job.bootstrap.application.interview.realtime.InterviewVoiceHandshakeInterceptor;
import com.job.bootstrap.application.interview.realtime.InterviewVoiceWsHandler;
import com.job.bootstrap.application.interview.realtime.RealtimeVoiceProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/** 功能: 注册端到端语音面试 WS。 */
@Configuration
@EnableWebSocket
@RequiredArgsConstructor
@EnableConfigurationProperties(RealtimeVoiceProperties.class)
public class InterviewVoiceWebSocketConfig implements WebSocketConfigurer {

    private final InterviewVoiceWsHandler interviewVoiceWsHandler;
    private final InterviewVoiceHandshakeInterceptor handshakeInterceptor;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(interviewVoiceWsHandler, "/ws/interview/voice")
                .addInterceptors(handshakeInterceptor)
                .setAllowedOriginPatterns("*");
    }
}
