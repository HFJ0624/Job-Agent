package com.job.bootstrap.application.interview.realtime;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 功能: 端到端实时语音 2.0 客户端（官方《端到端实时语音大模型API接入文档》协议）。
 *
 * <p>帧结构（文档原文）：
 * header(4B) + optional(event/connectId/sessionId) + payloadSize(4B) + payload。
 * header.byte1 = (messageType << 4) | flags，flags 含 0b0100 表示携带 event。</p>
 *
 * <p>事件：StartConnection=1 / StartSession=100 / TaskRequest=200 / FinishSession=102 / FinishConnection=2。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RealtimeVoiceClient {

    private static final int FULL_CLIENT_REQUEST = 0b0001;
    private static final int AUDIO_ONLY_REQUEST = 0b0010;
    private static final int FULL_SERVER_RESPONSE = 0b1001;
    private static final int AUDIO_ONLY_RESPONSE = 0b1011;
    private static final int ERROR_MESSAGE = 0b1111;
    /** flags：携带 event ID。 */
    private static final int FLAG_EVENT = 0b0100;
    private static final int JSON = 0b0001;
    private static final int RAW = 0b0000;
    private static final int GZIP = 0b0001;

    private final RealtimeVoiceProperties properties;
    private final ObjectMapper objectMapper;

    public Session connect(String instructions, Consumer<String> onEvent) {
        return new Session(instructions, onEvent);
    }

    public class Session implements WebSocket.Listener {

        private final String instructions;
        private final Consumer<String> onEvent;
        private final String sessionId = UUID.randomUUID().toString();
        private WebSocket webSocket;

        Session(String instructions, Consumer<String> onEvent) {
            this.instructions = instructions;
            this.onEvent = onEvent;
        }

        public void start() {
            try {
                webSocket = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
                        .newWebSocketBuilder()
                        .header("X-Api-Key", properties.getApiKey())
                        .header("X-Api-Resource-Id", properties.getResourceId())
                        .header("X-Api-Connect-Id", UUID.randomUUID().toString())
                        .connectTimeout(Duration.ofSeconds(5))
                        .buildAsync(URI.create(properties.getEndpoint()), this)
                        .join();
                // StartConnection(1)：无 session，payload {}
                sendFrame(FULL_CLIENT_REQUEST, 1, null, "{}".getBytes(), JSON);
                InterviewLog.event(null, "voice_start_connection_sent");
                Thread.sleep(300);
                // StartSession(100)：携带 sessionId，payload 为配置 JSON
                sendFrame(FULL_CLIENT_REQUEST, 100, sessionId,
                        objectMapper.writeValueAsBytes(sessionConfig()), JSON);
                InterviewLog.event(null, "voice_start_session_sent");
            } catch (Exception exception) {
                InterviewLog.error(null, "voice_connect_failed", exception);
            }
        }

        /** 音频上行：TaskRequest(200)，Raw 序列化。 */
        public void appendAudio(byte[] pcm) {
            if (webSocket == null || pcm == null || pcm.length == 0) {
                return;
            }
            sendFrame(AUDIO_ONLY_REQUEST, 200, sessionId, pcm, RAW);
        }

        public void mute() { }

        public void unmute() { }

        public void cancelResponse() { }

        public void greet() {
            InterviewLog.warn(null, "voice_greet_unsupported",
                    "reason", "2.0 需用户开口触发");
        }

        public void close() {
            try {
                sendFrame(FULL_CLIENT_REQUEST, 102, sessionId, "{}".getBytes(), JSON);
                sendFrame(FULL_CLIENT_REQUEST, 2, null, "{}".getBytes(), JSON);
                if (webSocket != null) {
                    webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
                }
            } catch (Exception ignored) {
                // 关闭失败不影响主流程
            }
        }

        /** StartSession payload：dialog + tts + asr 三块（文档 3）。 */
        private Map<String, Object> sessionConfig() {
            Map<String, Object> dialog = new LinkedHashMap<>();
            dialog.put("bot_name", "AI 面试官");
            dialog.put("system_role", instructions);
            dialog.put("speaking_style", "专业、简洁、一次只问一个问题");
            // model 必传：1.2.1.1 = O2.0
            dialog.put("extra", Map.of("model", "1.2.1.1"));

            // 指定 PCM 输出，避免默认 OGG 前端无法播放
            Map<String, Object> audioConfig = new LinkedHashMap<>();
            audioConfig.put("channel", 1);
            audioConfig.put("format", "pcm_s16le");
            audioConfig.put("sample_rate", 24000);
            Map<String, Object> tts = new LinkedHashMap<>();
            tts.put("speaker", properties.getVoice());
            tts.put("audio_config", audioConfig);

            Map<String, Object> config = new LinkedHashMap<>();
            config.put("dialog", dialog);
            config.put("tts", tts);
            return config;
        }

        /**
         * 通用组帧：header + event + [sessionId] + payloadSize + payload。
         */
        private void sendFrame(int messageType, int event, String sessionIdValue,
                               byte[] payload, int serialization) {
            try {
                if (webSocket == null) {
                    return;
                }
                ByteArrayOutputStream frame = new ByteArrayOutputStream();
                frame.write(new byte[]{
                        0x11,
                        (byte) ((messageType << 4) | FLAG_EVENT),
                        (byte) ((serialization << 4) | GZIP),
                        0x00
                }, 0, 4);
                frame.write(intBytes(event), 0, 4);
                if (sessionIdValue != null) {
                    byte[] idBytes = sessionIdValue.getBytes();
                    frame.write(intBytes(idBytes.length), 0, 4);
                    frame.write(idBytes, 0, idBytes.length);
                }
                byte[] compressed = gzip(payload);
                frame.write(intBytes(compressed.length), 0, 4);
                frame.write(compressed, 0, compressed.length);
                webSocket.sendBinary(ByteBuffer.wrap(frame.toByteArray()), true);
            } catch (Exception exception) {
                InterviewLog.error(null, "voice_send_failed", exception, "event", event);
            }
        }

        // ===== 下行解析 =====

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            byte[] message = new byte[data.remaining()];
            data.get(message);
            handleMessage(message);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            InterviewLog.error(null, "voice_upstream_error", error);
        }

        private void handleMessage(byte[] message) {
            try {
                if (message.length < 8) {
                    return;
                }
                int messageType = (message[1] >> 4) & 0x0f;
                int offset = 4;
                if (messageType == ERROR_MESSAGE) {
                    // 错误包：code(4) + size + json
                    offset += 4;
                    forwardJson(message, offset);
                    return;
                }
                // 事件帧：event(4) + sessionId(可选) + size + payload
                int event = readInt(message, offset);
                offset += 4;
                offset = skipOptionalSessionId(message, offset);
                if (messageType == AUDIO_ONLY_RESPONSE) {
                    // 音频帧：payload 即 PCM
                    int size = readInt(message, offset);
                    offset += 4;
                    byte[] audio = maybeGunzip(slice(message, offset, size));
                    String base64 = Base64.getEncoder().encodeToString(audio);
                    onEvent.accept("{\"type\":\"response.audio.binary\",\"audio\":\""
                            + base64 + "\",\"event\":" + event + "}");
                    return;
                }
                if (messageType == FULL_SERVER_RESPONSE) {
                    forwardJson(message, offset);
                }
            } catch (Exception exception) {
                InterviewLog.error(null, "voice_parse_failed", exception);
            }
        }

        /** 文本事件：size + JSON，原样转发给浏览器。 */
        private void forwardJson(byte[] message, int offset) throws Exception {
            int size = readInt(message, offset);
            offset += 4;
            byte[] payload = maybeGunzip(slice(message, offset, size));
            String json = new String(payload);
            InterviewLog.event(null, "voice_event",
                    "payload", json.length() > 200 ? json.substring(0, 200) : json);
            onEvent.accept(json);
        }

        /** 跳过 optional 的 sessionId：idLen 合理且后续长度对得上才跳。 */
        private int skipOptionalSessionId(byte[] message, int offset) {
            if (offset + 4 > message.length) {
                return offset;
            }
            int maybeIdLen = readInt(message, offset);
            if (maybeIdLen > 0 && maybeIdLen <= 64
                    && offset + 4 + maybeIdLen + 4 <= message.length) {
                return offset + 4 + maybeIdLen;
            }
            return offset;
        }

        private byte[] slice(byte[] source, int offset, int length) {
            byte[] target = new byte[Math.max(0, Math.min(length, source.length - offset))];
            System.arraycopy(source, offset, target, 0, target.length);
            return target;
        }

        private byte[] maybeGunzip(byte[] data) throws Exception {
            if (data.length < 2 || (data[0] & 0xff) != 0x1f || (data[1] & 0xff) != 0x8b) {
                return data;
            }
            try (GZIPInputStream input = new GZIPInputStream(new ByteArrayInputStream(data))) {
                return input.readAllBytes();
            }
        }
    }

    private static byte[] intBytes(int value) {
        return new byte[]{
                (byte) ((value >> 24) & 0xff), (byte) ((value >> 16) & 0xff),
                (byte) ((value >> 8) & 0xff), (byte) (value & 0xff)
        };
    }

    private static int readInt(byte[] data, int offset) {
        return ((data[offset] & 0xff) << 24) | ((data[offset + 1] & 0xff) << 16)
                | ((data[offset + 2] & 0xff) << 8) | (data[offset + 3] & 0xff);
    }

    private static byte[] gzip(byte[] data) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzipStream = new GZIPOutputStream(output)) {
            gzipStream.write(data);
        }
        return output.toByteArray();
    }
}
