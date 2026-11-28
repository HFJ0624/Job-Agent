package com.job.bootstrap.application.interview.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * 功能: 端到端实时语音客户端（连火山，替代 ASR+TTS 两段）。
 *
 * <p>浏览器 <-> 本类 <-> 火山。本类只做三件事：
 * 1) 建连并下发 session.create（人设 + 音频格式）；
 * 2) 把浏览器音频转发成 input_audio_buffer.append；
 * 3) 把火山返回的事件原样抛给上层（音频/字幕/错误）。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RealtimeVoiceClient {

    private final RealtimeVoiceProperties properties;
    private final ObjectMapper objectMapper;

    /**
     * 建立上游连接。
     *
     * @param instructions 面试官提示词（人设 + 简历摘要）
     * @param onEvent      火山下行事件（JSON 文本），原样转给浏览器
     */
    public Session connect(String instructions, Consumer<String> onEvent) {
        return new Session(instructions, onEvent);
    }

    /** 单个上游会话。 */
    public class Session implements WebSocket.Listener {

        private final String instructions;
        private final Consumer<String> onEvent;
        private final List<ByteBuffer> buffers = new ArrayList<>();
        private WebSocket webSocket;
        /** 开场只触发一次，避免重复打招呼。 */
        private boolean greetingSent = false;

        Session(String instructions, Consumer<String> onEvent) {
            this.instructions = instructions;
            this.onEvent = onEvent;
        }

        /** 建连 + 发送 session.create。 */
        public void start() {
            try {
                webSocket = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .build()
                        .newWebSocketBuilder()
                        .header("X-Api-Key", properties.getApiKey())
                        .connectTimeout(Duration.ofSeconds(5))
                        .buildAsync(URI.create(properties.getEndpoint()), this)
                        .join();
                sendJson(sessionCreate());
                InterviewLog.event(null, "voice_session_create", "model", properties.getModel(),
                        "voice", properties.getVoice());
            } catch (Exception exception) {
                InterviewLog.error(null, "voice_connect_failed", exception);
            }
        }

        /** 浏览器一段 PCM（16k/16bit）→ 火山音频事件。 */
        public void appendAudio(byte[] pcm) {
            if (webSocket == null || pcm == null || pcm.length == 0) {
                return;
            }
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("type", "input_audio_buffer.append");
            event.put("audio", Base64.getEncoder().encodeToString(pcm));
            sendJson(event);
        }

        /** 停止说话（麦克风关闭）——不发这个服务端会等超时。 */
        public void mute() {
            sendJson(Map.of("type", "input_audio_mute.commit"));
        }

        /** 恢复说话。 */
        public void unmute() {
            sendJson(Map.of("type", "input_audio_unmute.commit"));
        }

        /** 打断模型说话。 */
        public void cancelResponse() {
            sendJson(Map.of("type", "response.cancel"));
        }

        public void close() {
            try {
                sendJson(Map.of("type", "session.finish"));
                if (webSocket != null) {
                    webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
                }
            } catch (Exception ignored) {
                // 关闭失败不影响主流程
            }
        }

        /** 供外部重试：再让面试官开口一次。 */
        public void greet() {
            sendGreeting();
        }

        /** 触发开场白：让面试官先请候选人自我介绍。 */
        private void sendGreeting() {
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("instructions", "现在开始面试：请先请候选人做一个简短的自我介绍，然后等待对方回答。");
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("type", "response.create");
            event.put("response", response);
            sendJson(event);
            InterviewLog.event(null, "voice_greeting_triggered");
        }

        private Map<String, Object> sessionCreate() {
            Map<String, Object> inputFormat = Map.of("type", properties.getInputFormat(),
                    "rate", properties.getInputRate());
            Map<String, Object> outputFormat = Map.of("type", properties.getOutputFormat(),
                    "rate", properties.getOutputRate());
            Map<String, Object> audio = Map.of(
                    "input", Map.of("format", inputFormat),
                    "output", Map.of("format", outputFormat));
            Map<String, Object> session = new LinkedHashMap<>();
            session.put("model", properties.getModel());
            session.put("instructions", instructions);
            session.put("audio", audio);
            session.put("voice", properties.getVoice());
            session.put("speed", 0);
            session.put("loudness", 0);
            Map<String, Object> event = new LinkedHashMap<>();
            event.put("type", "session.create");
            event.put("session", session);
            return event;
        }

        private void sendJson(Map<String, Object> event) {
            try {
                if (webSocket != null) {
                    String payload = objectMapper.writeValueAsString(event);
                    InterviewLog.event(null, "voice_send", "type", event.get("type"),
                            "bytes", payload.length());
                    webSocket.sendText(payload, true);
                }
            } catch (Exception exception) {
                InterviewLog.error(null, "voice_send_failed", exception, "type", event.get("type"));
            }
        }

        // ===== 下行 =====

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            String text = data.toString();
            // 原样抛给浏览器，由前端按事件类型处理
            onEvent.accept(text);
            if (StringUtils.hasText(text) && text.contains("\"type\"")) {
                try {
                    JsonNode json = objectMapper.readTree(text);
                    String type = json.path("type").asText("");
                    // 会话建立后模型默认不会主动开口，需要显式触发一次回应
                    if (type.contains("session.created") && !greetingSent) {
                        greetingSent = true;
                        sendGreeting();
                    }
                    if (type.contains("error") || type.contains("failed")) {
                        InterviewLog.warn(null, "voice_upstream_error", "payload", abbreviate(text));
                    } else if (type.contains("audio.delta")) {
                        // 音频增量不逐条打日志，避免刷屏
                    } else {
                        InterviewLog.event(null, "voice_event", "type", type);
                    }
                } catch (Exception ignored) {
                    // 非 JSON 事件忽略
                }
            }
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            buffers.add(data);
            if (last) {
                int total = buffers.stream().mapToInt(ByteBuffer::remaining).sum();
                byte[] merged = new byte[total];
                int offset = 0;
                for (ByteBuffer part : buffers) {
                    int length = part.remaining();
                    part.get(merged, offset, length);
                    offset += length;
                }
                buffers.clear();
                InterviewLog.event(null, "voice_binary_down", "bytes", merged.length);
                // 二进制帧多为 PCM 音频：编码成 base64 + 统一事件，交给前端播放
                String base64 = Base64.getEncoder().encodeToString(merged);
                onEvent.accept("{\"type\":\"response.audio.binary\",\"audio\":\"" + base64 + "\"}");
            }
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            InterviewLog.error(null, "voice_upstream_error", error);
        }

        private String abbreviate(String text) {
            return text.length() > 300 ? text.substring(0, 300) : text;
        }
    }
}
