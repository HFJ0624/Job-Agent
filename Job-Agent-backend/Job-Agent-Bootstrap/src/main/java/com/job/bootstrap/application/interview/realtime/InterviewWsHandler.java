package com.job.bootstrap.application.interview.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.job.bootstrap.application.interview.realtime.client.VolcanoTtsClient;
import com.job.bootstrap.application.interview.realtime.impl.InterviewBatchScoringService;
import com.job.bootstrap.application.user.service.SpeechRecognitionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 功能: 面试 WebSocket 入口。
 *
 * <p>支持两种语音路径：
 * 1) 流式（默认）：audio_start → audio_chunk(16k PCM) → audio_end，边说边出字；
 * 2) 降级：直接把整段音频 base64 放在 audio_end 里，走现有整段识别。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InterviewWsHandler extends TextWebSocketHandler {

    private final InterviewOrchestrator orchestrator;
    private final SpeechRecognitionService speechRecognitionService;
    private final VolcanoStreamingAsrClient streamingAsrClient;
    private final VolcanoTtsClient ttsClient;
    private final InterviewBatchScoringService scoringService;
    private final InterviewRealtimeProperties properties;
    private final ObjectMapper objectMapper;

    private final Map<String, InterviewSessionState> states = new ConcurrentHashMap<>();
    /** 每个连接的"本轮最终识别文本"。 */
    private final Map<String, CompletableFuture<String>> finals = new ConcurrentHashMap<>();

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        Long userId = (Long) session.getAttributes().get("userId");
        Long sessionId = (Long) session.getAttributes().get("sessionId");
        InterviewSessionState state = new InterviewSessionState();
        state.setUserId(userId);
        state.setSessionId(sessionId);
        states.put(session.getId(), state);
        InterviewLog.event(sessionId, "ws_connected", "userId", userId);
        send(session, Map.of("type", InterviewProtocol.S_READY, "sessionId", sessionId));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        InterviewSessionState state = states.get(session.getId());
        if (state == null) {
            return;
        }
        JsonNode node = objectMapper.readTree(message.getPayload());
        switch (node.path("type").asText()) {
            case InterviewProtocol.C_START -> onStart(session, state);
            case InterviewProtocol.C_AUDIO_START -> onAudioStart(session, state);
            case InterviewProtocol.C_AUDIO_CHUNK -> onAudioChunk(state, node);
            case InterviewProtocol.C_AUDIO_END -> onAudioEnd(session, state, node);
            case InterviewProtocol.C_TEXT_ANSWER -> onAnswer(session, state, node.path("text").asText(""));
            case InterviewProtocol.C_REPEAT -> speak(session, state.getCurrentQuestion());
            case InterviewProtocol.C_BARGE_IN -> sendState(session, InterviewProtocol.STATE_WAITING);
            case InterviewProtocol.C_FINISH -> onFinish(session, state);
            default -> { }
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        InterviewSessionState state = states.remove(session.getId());
        if (state != null && state.getAsrSession() != null) {
            state.getAsrSession().close();
        }
        finals.remove(session.getId());
    }

    private void onStart(WebSocketSession session, InterviewSessionState state) throws Exception {
        InterviewSessionState started = orchestrator.start(state.getUserId(), state.getSessionId());
        state.setQuestions(started.getQuestions());
        state.setStage(started.getStage());
        state.setCurrentQuestion(started.getCurrentQuestion());
        state.setIndex(started.getIndex());
        state.setFinished(started.isFinished());
        InterviewLog.event(state.getSessionId(), "interview_started", "questions", state.getQuestions().size());
        sendQuestion(session, state);
        speak(session, state.getCurrentQuestion());
    }

    /** 打开流式 ASR 会话（不可用时前端会走整段识别）。 */
    private void onAudioStart(WebSocketSession session, InterviewSessionState state) throws Exception {
        InterviewLog.event(state.getSessionId(), "audio_start", "streaming", streamingAsrClient.isAvailable());
        if (!streamingAsrClient.isAvailable()) {
            send(session, Map.of("type", InterviewProtocol.S_STATE, "state", InterviewProtocol.STATE_WAITING,
                    "streaming", false));
            return;
        }
        CompletableFuture<String> future = new CompletableFuture<>();
        finals.put(session.getId(), future);
        StreamingAsrSession asr = streamingAsrClient.open(state.getUserId(), new StreamingAsrSession.Listener() {
            @Override
            public void onPartial(String text) {
                sendQuietly(session, Map.of("type", InterviewProtocol.S_ASR, "text", text, "final", false));
            }

            @Override
            public void onFinal(String text) {
                sendQuietly(session, Map.of("type", InterviewProtocol.S_ASR, "text", text, "final", true));
                future.complete(text);
            }

            @Override
            public void onError(String message) {
                future.complete("");
                sendQuietly(session, Map.of("type", InterviewProtocol.S_ERROR, "message", message));
            }
        });
        asr.start();
        state.setAsrSession(asr);
        sendState(session, InterviewProtocol.STATE_WAITING);
    }

    /** 收到一段 PCM（base64），直接写给 ASR。 */
    private void onAudioChunk(InterviewSessionState state, JsonNode node) {
        if (state.getAsrSession() == null) {
            return;
        }
        String base64 = node.path("audio").asText("");
        if (!base64.isBlank()) {
            state.getAsrSession().write(Base64.getDecoder().decode(base64));
        }
    }

    /** 本轮结束：等最终文本（最多 3 秒），然后交给编排器。 */
    private void onAudioEnd(WebSocketSession session, InterviewSessionState state, JsonNode node) throws Exception {
        sendState(session, InterviewProtocol.STATE_THINKING);
        String text = "";
        if (state.getAsrSession() != null) {
            state.getAsrSession().finish();
            CompletableFuture<String> future = finals.get(session.getId());
            if (future != null) {
                try {
                    text = future.get(3, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    text = "";
                }
            }
            state.setAsrSession(null);
        } else {
            // 降级：整段音频 base64
            String base64 = node.path("audio").asText("");
            if (!base64.isBlank()) {
                var result = speechRecognitionService.recognize(Base64.getDecoder().decode(base64),
                        node.path("mime").asText("audio/webm"), "answer.webm");
                text = result.success() ? result.text() : "";
                send(session, Map.of("type", InterviewProtocol.S_ASR, "text", text, "final", true));
            }
        }
        InterviewLog.event(state.getSessionId(), "asr_result", "chars", text.length(),
                "preview", text.length() > 30 ? text.substring(0, 30) : text);
        if (text.isBlank()) {
            sendQuietly(session, Map.of("type", InterviewProtocol.S_ERROR,
                    "message", "没有识别到语音：请靠近麦克风再说一次，或直接用文字作答"));
        }
        onAnswer(session, state, text);
    }

    private void onAnswer(WebSocketSession session, InterviewSessionState state, String answer) throws Exception {
        String next = orchestrator.onAnswer(state, answer);
        if (state.isFinished()) {
            onFinish(session, state);
            return;
        }
        sendQuestion(session, state);
        speak(session, next);
    }

    private void onFinish(WebSocketSession session, InterviewSessionState state) throws Exception {
        if (state.getAsked().isEmpty()) {
            return;
        }
        sendState(session, InterviewProtocol.STATE_SCORING);
        InterviewLog.event(state.getSessionId(), "scoring_started", "answers", state.getAsked().size());
        InterviewBatchScoringService.Summary summary = scoringService.score(
                state.getSessionId(), state.getUserId(),
                (done, total) -> sendQuietly(session, Map.of("type", InterviewProtocol.S_SCORE_PROGRESS,
                        "done", done, "total", total)));
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("average", summary.average);
        report.put("overall", summary.overall);
        report.put("best", summary.best);
        report.put("worst", summary.worst);
        report.put("items", summary.items);
        send(session, Map.of("type", InterviewProtocol.S_REPORT, "report", report));
        InterviewLog.event(state.getSessionId(), "scoring_done", "average", summary.average);
        state.setFinished(true);
    }

    private void sendQuestion(WebSocketSession session, InterviewSessionState state) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", InterviewProtocol.S_QUESTION);
        payload.put("stage", state.getStage());
        payload.put("text", state.getCurrentQuestion());
        payload.put("index", state.getIndex() + 1);
        payload.put("total", state.getQuestions().size());
        send(session, payload);
        sendState(session, InterviewProtocol.STATE_ASKING);
    }

    /** 按句合成并推送音频；任何一句失败都跳过，不阻塞文字。 */
    private void speak(WebSocketSession session, String text) throws Exception {
        sendState(session, InterviewProtocol.STATE_WAITING);
        if (text == null || text.isBlank()) {
            return;
        }
        int seq = 0;
        int failed = 0;
        for (String sentence : text.split("(?<=[。！？；!?;])")) {
            if (sentence.isBlank()) {
                continue;
            }
            String audio = ttsClient.synthesize(sentence.trim());
            if (audio == null) {
                failed++;
                continue;
            }
            send(session, Map.of("type", InterviewProtocol.S_TTS, "seq", ++seq, "audio", audio, "final", false));
        }
        InterviewLog.event(null, "tts_done", "sentences", seq, "failed", failed);
        send(session, Map.of("type", InterviewProtocol.S_TTS, "seq", seq + 1, "audio", "", "final", true));
    }

    private void sendState(WebSocketSession session, String state) throws Exception {
        send(session, Map.of("type", InterviewProtocol.S_STATE, "state", state));
    }

    private void send(WebSocketSession session, Map<String, Object> payload) throws Exception {
        if (session.isOpen()) {
            session.sendMessage(new TextMessage(objectMapper.writeValueAsString(payload)));
        }
    }

    private void sendQuietly(WebSocketSession session, Map<String, Object> payload) {
        try {
            send(session, payload);
        } catch (Exception ignored) {
            // 客户端可能已断开，评分/识别继续
        }
    }
}
