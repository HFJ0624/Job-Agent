package com.job.bootstrap.application.interview.realtime;

import cn.dev33.satoken.stp.StpUtil;
import com.job.bootstrap.application.interview.service.MockInterviewService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Map;

/**
 * 功能: WS 握手鉴权。
 *
 * <p>浏览器 WS 不能自定义 Header，token 只能放 query：
 * /ws/interview?token=xxx&sessionId=1</p>
 */
@Component
@RequiredArgsConstructor
public class InterviewWsHandshakeInterceptor implements HandshakeInterceptor {

    private final MockInterviewService mockInterviewService;

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        var params = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams();
        String token = params.getFirst("token");
        String sessionIdText = params.getFirst("sessionId");
        if (token == null || sessionIdText == null) {
            return false;
        }
        Object loginId = StpUtil.getLoginIdByToken(token);
        if (loginId == null) {
            return false;
        }
        Long userId = Long.valueOf(String.valueOf(loginId));
        Long sessionId = Long.valueOf(sessionIdText);
        // 归属校验：不属于当前用户直接拒绝
        mockInterviewService.getSessionDetail(userId, sessionId);
        attributes.put("userId", userId);
        attributes.put("sessionId", sessionId);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }
}
