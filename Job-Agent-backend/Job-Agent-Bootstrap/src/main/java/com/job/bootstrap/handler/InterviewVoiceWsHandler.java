package com.job.bootstrap.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.job.bootstrap.log.InterviewLog;
import com.job.bootstrap.service.resume.JobResumeService;
import com.job.bootstrap.client.RealtimeVoiceClient;
import com.job.bootstrap.properties.RealtimeVoiceProperties;
import com.job.common.entity.resume.JobResume;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 功能: 端到端语音面试的浏览器入口。
 *
 * <p>浏览器只连我们的 /ws/interview/voice；上游 Key 不下发。
 * 收到 start 时用「面试官人设 + 简历摘要」建会话，之后音频与事件双向转发。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InterviewVoiceWsHandler extends TextWebSocketHandler {

    private final RealtimeVoiceClient voiceClient;
    private final RealtimeVoiceProperties properties;
    private final JobResumeService jobResumeService;
    private final ObjectMapper objectMapper;

    private final Map<String, RealtimeVoiceClient.Session> sessions = new ConcurrentHashMap<>();

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        InterviewLog.event((Long) session.getAttributes().get("resumeId"), "voice_ws_connected");
        send(session, Map.of("type", "ready"));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        JsonNode node = objectMapper.readTree(message.getPayload());
        String type = node.path("type").asText();
        switch (type) {
            case "start" -> onStart(session);
            case "audio" -> onAudio(session, node);
            case "stop" -> {
                // 关麦：不发这个，上游会以为你还在说，最后超时
                RealtimeVoiceClient.Session upstream = sessions.get(session.getId());
                if (upstream != null) {
                    upstream.mute();
                }
            }
            case "greet" -> {
                RealtimeVoiceClient.Session upstream = sessions.get(session.getId());
                if (upstream != null) {
                    upstream.greet();
                }
            }
            case "unmute" -> {
                RealtimeVoiceClient.Session upstream = sessions.get(session.getId());
                if (upstream != null) {
                    upstream.unmute();
                }
            }
            case "cancel" -> {
                RealtimeVoiceClient.Session upstream = sessions.get(session.getId());
                if (upstream != null) {
                    upstream.cancelResponse();
                }
            }
            default -> { }
        }
    }

    /** 用简历摘要拼人设，建立上游会话。 */
    private void onStart(WebSocketSession session) throws Exception {
        if (!properties.isEnabled() || !StringUtils.hasText(properties.getApiKey())) {
            send(session, Map.of("type", "error", "message", "语音服务未配置：请设置 job.interview.voice.api-key"));
            return;
        }
        Long userId = (Long) session.getAttributes().get("userId");
        Long resumeId = (Long) session.getAttributes().get("resumeId");
        String resumeText = "";
        try {
            JobResume resume = jobResumeService.getUserResumeRequired(userId, resumeId);
            resumeText = resume.getRawText() == null ? "" : resume.getRawText();
        } catch (Exception exception) {
            InterviewLog.warn(resumeId, "resume_load_failed", "reason", exception.getMessage());
        }
        String instructions = properties.getPersona()
                + "\n\n候选人简历摘要（只用于提问，不要逐字复述）：\n"
                + (resumeText.length() > 1200 ? resumeText.substring(0, 1200) : resumeText);

        RealtimeVoiceClient.Session upstream = voiceClient.connect(instructions, event -> {
            try {
                send(session, event);
            } catch (Exception ignored) {
                // 浏览器断开时忽略
            }
        });
        sessions.put(session.getId(), upstream);
        upstream.start();
        InterviewLog.event(resumeId, "voice_interview_started", "resumeChars", resumeText.length());
    }

    /** 浏览器 16k PCM 分片 → 上游。 */
    private void onAudio(WebSocketSession session, JsonNode node) {
        RealtimeVoiceClient.Session upstream = sessions.get(session.getId());
        if (upstream == null) {
            return;
        }
        String base64 = node.path("audio").asText("");
        if (!base64.isBlank()) {
            upstream.appendAudio(Base64.getDecoder().decode(base64));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        RealtimeVoiceClient.Session upstream = sessions.remove(session.getId());
        if (upstream != null) {
            upstream.close();
        }
    }

    /** 统一发送 JSON 字符串（上游事件本身就是 JSON）。 */
    private void send(WebSocketSession session, Object payload) throws Exception {
        if (!session.isOpen()) {
            return;
        }
        String text = payload instanceof String value ? value : objectMapper.writeValueAsString(payload);
        session.sendMessage(new TextMessage(text));
    }
}
