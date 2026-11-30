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
 * 功能: 端到端实时语音 2.0 客户端（火山私有二进制协议）。
 *
 * <p>帧格式（官方 demo 同构）：
 * header(4B) + int32(event) + [int32(sessionIdLen) + sessionId] + int32(payloadLen) + gzip(payload)</p>
 *
 * <p>生命周期：StartConnection(1) → StartSession(100) → TaskRequest(200, 音频)
 * → FinishSession(102) → FinishConnection(2)。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RealtimeVoiceClient {

    private static final int CLIENT_FULL_REQUEST = 0b0001;
    private static final int CLIENT_AUDIO_ONLY_REQUEST = 0b0010;
    private static final int SERVER_FULL_RESPONSE = 0b1001;
    private static final int SERVER_ACK = 0b1011;
    private static final int SERVER_ERROR = 0b1111;
    private static final int JSON = 0b0001;
    private static final int NO_SERIALIZATION = 0b0000;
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
                // 实测（日志 expected=36）：V1 帧就是 头(4B)+bodySize+gzip(JSON)，
                // event 与 session_id 必须放 JSON 里，不能作为帧字段
                Map<String, Object> connectionBody = new LinkedHashMap<>();
                connectionBody.put("event", 1);
                sendEvent(1, objectMapper.writeValueAsBytes(connectionBody), false, null);
                InterviewLog.event(null, "voice_start_connection_sent");
                Thread.sleep(300);
                Map<String, Object> sessionBody = sessionConfig();
                sessionBody.put("event", 100);
                sessionBody.put("session_id", sessionId);
                sendEvent(100, objectMapper.writeValueAsBytes(sessionBody), false, null);
                InterviewLog.event(null, "voice_start_session_sent");
            } catch (Exception exception) {
                InterviewLog.error(null, "voice_connect_failed", exception);
            }
        }

        /** 音频上行：TaskRequest(200)。 */
        public void appendAudio(byte[] pcm) {
            if (webSocket == null || pcm == null || pcm.length == 0) {
                return;
            }
            sendEvent(200, pcm, true, sessionId);
        }

        /** 2.0 没有独立静音事件：靠持续推流保活，这里空实现。 */
        public void mute() { }

        public void unmute() { }

        /** 打断：发 ClearCache 相关事件号未知，暂空实现。 */
        public void cancelResponse() { }

        public void greet() {
            InterviewLog.warn(null, "voice_greet_unsupported",
                    "reason", "2.0 protocol has no proactive greeting; speak to trigger");
        }

        public void close() {
            try {
                sendEvent(102, "{}".getBytes(), false, sessionId);
                sendEvent(2, "{}".getBytes(), false, null);
                if (webSocket != null) {
                    webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
                }
            } catch (Exception ignored) {
                // 关闭失败不影响主流程
            }
        }

        private Map<String, Object> sessionConfig() {
            Map<String, Object> dialog = new LinkedHashMap<>();
            dialog.put("bot_name", "AI 面试官");
            dialog.put("system_role", instructions);
            dialog.put("speaking_style", "专业、简洁、一次只问一个问题");
            dialog.put("extra", Map.of("model", "O"));

            Map<String, Object> tts = new LinkedHashMap<>();
            tts.put("speaker", properties.getVoice());

            Map<String, Object> config = new LinkedHashMap<>();
            config.put("dialog", dialog);
            config.put("tts", tts);
            config.put("input_audio_config", Map.of(
                    "format", "pcm", "sample_rate", 16000, "channels", 1, "bit_size", 16));
            config.put("output_audio_config", Map.of(
                    "format", "pcm", "sample_rate", 24000, "channels", 1, "bit_size", 16));
            return config;
        }

        /** 组帧并发送。 */
        private void sendEvent(int event, byte[] payload, boolean audio, String sessionIdValue) {
            try {
                if (webSocket == null) {
                    return;
                }
                ByteArrayOutputStream frame = new ByteArrayOutputStream();
                // V1 协议头是 8 字节：0x12 表示头长 2（前 4 字节 + 4 字节 event 扩展头）。
                // 实测：用 0x11（4 字节头）时服务端会把 event 当 body 长度，报
                // "declared body size does not match actual body size"。
                frame.write(new byte[]{
                        0x11,
                        (byte) (((audio ? CLIENT_AUDIO_ONLY_REQUEST : CLIENT_FULL_REQUEST) << 4)),
                        (byte) (((audio ? NO_SERIALIZATION : JSON) << 4) | GZIP),
                        0x00
                }, 0, 4);
                if (audio) {
                    // 音频帧：seq + sessionId + size + payload（官方 demo 同构）
                    frame.write(intBytes(event), 0, 4);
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
                if (message.length < 4) {
                    return;
                }
                int messageType = (message[1] >> 4) & 0x0f;
                // 头长 = 低 4 位 * 4 字节；V1 下行通常 4 字节头，兼容 8 字节
                int offset = (message[0] & 0x0f) * 4;
                if (messageType == SERVER_ACK) {
                    // ACK: seq(4) + size(4) + payload(音频)
                    if (message.length < offset + 8) {
                        return;
                    }
                    offset += 4;
                    int size = readInt(message, offset);
                    offset += 4;
                    if (size <= 0 || offset + size > message.length) {
                        return;
                    }
                    byte[] audio = maybeGunzip(slice(message, offset, size));
                    String base64 = Base64.getEncoder().encodeToString(audio);
                    onEvent.accept("{\"type\":\"response.audio.binary\",\"audio\":\"" + base64 + "\"}");
                    return;
                }
                if (messageType == SERVER_ERROR) {
                    InterviewLog.warn(null, "voice_server_error", "raw",
                            Base64.getEncoder().encodeToString(message));
                    return;
                }
                if (messageType == SERVER_FULL_RESPONSE) {
                    int size = readInt(message, offset);
                    offset += 4;
                    byte[] payload = maybeGunzip(slice(message, offset, size));
                    String json = new String(payload);
                    InterviewLog.event(null, "voice_event", "payload",
                            json.length() > 200 ? json.substring(0, 200) : json);
                    onEvent.accept(json);
                }
            } catch (Exception exception) {
                InterviewLog.error(null, "voice_parse_failed", exception);
            }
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
