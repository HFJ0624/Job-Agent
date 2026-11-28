package com.job.bootstrap.application.interview.realtime;

import cn.dev33.satoken.stp.StpUtil;
import com.job.bootstrap.application.resume.service.JobResumeService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Map;

/**
 * 功能: 语音面试 WS 鉴权。
 *
 * <p>连接：/ws/interview/voice?token=xxx&resumeId=1
 * 浏览器 WS 不能带 Header，token 只能走 query。</p>
 */
@Component
@RequiredArgsConstructor
public class InterviewVoiceHandshakeInterceptor implements HandshakeInterceptor {

    private final JobResumeService jobResumeService;

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        var params = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams();
        String token = params.getFirst("token");
        String resumeIdText = params.getFirst("resumeId");
        if (token == null || resumeIdText == null) {
            return false;
        }
        Object loginId = StpUtil.getLoginIdByToken(token);
        if (loginId == null) {
            return false;
        }
        Long userId = Long.valueOf(String.valueOf(loginId));
        Long resumeId = Long.valueOf(resumeIdText);
        // 归属校验：不属于当前用户直接拒绝
        jobResumeService.getUserResumeRequired(userId, resumeId);
        attributes.put("userId", userId);
        attributes.put("resumeId", resumeId);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }
}
