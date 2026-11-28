package com.job.bootstrap.application.interview.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.job.bootstrap.config.VolcengineAsrProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * 功能: 火山双向流式语音识别客户端（v3 sauc bigmodel_async）。
 *
 * <p>协议要点（官方 demo 同构）：
 * 1) 4 字节头：版本/头长、消息类型+标志、序列化+压缩、保留位；
 * 2) 首包 full client request（JSON 配置，gzip）；
 * 3) 之后每包 audio only request（序号 + 长度 + gzip PCM）；
 * 4) 最后一包用负序号 + NEG_SEQUENCE 标志收尾。</p>
 *
 * <p>说明：这是"能跑就赚、失败可降级"的实现。任何异常都要回调 onError，
 * 编排层会退回整段识别，不能让面试卡死。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VolcanoStreamingAsrClient {

    // 协议常量
    private static final int PROTOCOL_VERSION = 0b0001;
    private static final int DEFAULT_HEADER_SIZE = 0b0001;
    private static final int CLIENT_FULL_REQUEST = 0b0001;
    private static final int CLIENT_AUDIO_ONLY_REQUEST = 0b0010;
    private static final int SERVER_FULL_RESPONSE = 0b1001;
    private static final int SERVER_ERROR = 0b1111;
    private static final int FLAG_NONE = 0b0000;
    private static final int FLAG_NEG_SEQUENCE = 0b0010;
    private static final int SERIALIZATION_JSON = 0b0001;
    private static final int COMPRESSION_GZIP = 0b0001;

    private final VolcengineAsrProperties properties;
    private final ObjectMapper objectMapper;

    /** 是否具备流式条件（开关 + apiKey）。 */
    public boolean isAvailable() {
        VolcengineAsrProperties.Realtime realtime = properties.getRealtime();
        return properties.getEnabled() != null && properties.getEnabled()
                && realtime != null && realtime.isEnabled()
                && StringUtils.hasText(properties.getApiKey());
    }

    /**
     * 打开一个流式会话。
     *
     * @param userId   用户 ID（写进 user.uid）
     * @param listener 识别回调
     */
    public StreamingAsrSession open(Long userId, StreamingAsrSession.Listener listener) {
        return new Session(userId, listener);
    }

    /** 单个 WebSocket 会话。 */
    private class Session implements StreamingAsrSession, WebSocket.Listener {

        private final Long userId;
        private final StreamingAsrSession.Listener listener;
        private final List<ByteBuffer> buffers = new ArrayList<>();
        private final AtomicBoolean finished = new AtomicBoolean(false);
        private final CountDownLatch closed = new CountDownLatch(1);

        private WebSocket webSocket;
        private int sequence = 1;

        Session(Long userId, StreamingAsrSession.Listener listener) {
            this.userId = userId;
            this.listener = listener;
        }

        @Override
        public void start() {
            try {
                String connectId = UUID.randomUUID().toString();
                webSocket = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .build()
                        .newWebSocketBuilder()
                        .header("X-Api-Key", properties.getApiKey())
                        .header("X-Api-Resource-Id", properties.getRealtime().getResourceId())
                        .header("X-Api-Request-Id", connectId)
                        .header("X-Api-Connect-Id", connectId)
                        .connectTimeout(Duration.ofSeconds(5))
                        .buildAsync(URI.create(properties.getRealtime().getEndpoint()), this)
                        .join();
                InterviewLog.event(null, "asr_connected", "endpoint", properties.getRealtime().getEndpoint(),
                        "resourceId", properties.getRealtime().getResourceId());
                sendFullRequest();
            } catch (Exception exception) {
                InterviewLog.error(null, "asr_connect_failed", exception);
                listener.onError("ASR 连接失败：" + exception.getMessage());
            }
        }

        /** 首包：模型与音频参数。 */
        private void sendFullRequest() throws Exception {
            Map<String, Object> audio = new LinkedHashMap<>();
            audio.put("format", "pcm");
            audio.put("rate", properties.getRealtime().getSampleRate());
            audio.put("bits", properties.getRealtime().getBits());
            audio.put("channel", properties.getRealtime().getChannel());
            audio.put("codec", "raw");

            Map<String, Object> request = new LinkedHashMap<>();
            request.put("model_name", properties.getRealtime().getModelName());
            request.put("enable_punc", true);
            request.put("enable_itn", true);
            request.put("enable_nonstream", properties.getRealtime().isEnableNonstream());

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("user", Map.of("uid", String.valueOf(userId)));
            payload.put("audio", audio);
            payload.put("request", request);

            byte[] json = objectMapper.writeValueAsBytes(payload);
            sendFrame(CLIENT_FULL_REQUEST, FLAG_NONE, gzip(json));
        }

        @Override
        public void write(byte[] pcm) {
            if (pcm == null || pcm.length == 0 || webSocket == null) {
                return;
            }
            try {
                byte[] compressed = gzip(pcm);
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                body.write(intBytes(sequence++));
                body.write(intBytes(compressed.length));
                body.write(compressed);
                sendFrame(CLIENT_AUDIO_ONLY_REQUEST, FLAG_NONE, body.toByteArray());
            } catch (Exception exception) {
                listener.onError("ASR 发送失败：" + exception.getMessage());
            }
        }

        @Override
        public void finish() {
            if (finished.compareAndSet(false, true) && webSocket != null) {
                try {
                    // 负序号 + 空包表示"我说完了"
                    ByteArrayOutputStream body = new ByteArrayOutputStream();
                    body.write(intBytes(-sequence));
                    body.write(intBytes(0));
                    sendFrame(CLIENT_AUDIO_ONLY_REQUEST, FLAG_NEG_SEQUENCE, body.toByteArray());
                    // 等最终结果，最多 5 秒
                    closed.await(5, TimeUnit.SECONDS);
                } catch (Exception exception) {
                    listener.onError("ASR 收尾失败：" + exception.getMessage());
                } finally {
                    close();
                }
            }
        }

        @Override
        public void close() {
            try {
                if (webSocket != null) {
                    webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
                }
            } catch (Exception ignored) {
                // 关闭失败不影响主流程
            }
        }

        /** 组帧：4 字节头 + 4 字节长度 + 负载。 */
        private void sendFrame(int messageType, int flags, byte[] payload) {
            byte[] header = new byte[]{
                    (byte) ((PROTOCOL_VERSION << 4) | DEFAULT_HEADER_SIZE),
                    (byte) ((messageType << 4) | flags),
                    (byte) ((SERIALIZATION_JSON << 4) | COMPRESSION_GZIP),
                    0x00
            };
            ByteArrayOutputStream frame = new ByteArrayOutputStream();
            frame.write(header, 0, header.length);
            frame.write(intBytes(payload.length), 0, 4);
            frame.write(payload, 0, payload.length);
            webSocket.sendBinary(ByteBuffer.wrap(frame.toByteArray()), true);
        }

        // ===== WebSocket.Listener =====

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            buffers.add(data);
            if (last) {
                byte[] message = merge(buffers);
                buffers.clear();
                handleMessage(message);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            closed.countDown();
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            listener.onError("ASR 连接异常：" + error.getMessage());
            closed.countDown();
        }

        /** 解析服务端消息：只处理 full response 与 error。 */
        private void handleMessage(byte[] message) {
            try {
                if (message.length < 4) {
                    return;
                }
                int headerSize = (message[0] & 0x0f) * 4;
                int messageType = (message[1] >> 4) & 0x0f;
                int offset = headerSize;

                if (messageType == SERVER_ERROR) {
                    listener.onError("ASR 服务端错误");
                    closed.countDown();
                    return;
                }
                if (messageType != SERVER_FULL_RESPONSE || message.length < offset + 4) {
                    return;
                }
                int size = readInt(message, offset);
                offset += 4;
                byte[] payload = slice(message, offset, size);
                JsonNode json = objectMapper.readTree(new String(maybeGunzip(payload), StandardCharsets.UTF_8));
                JsonNode result = json.path("result");
                String text = result.path("text").asText("");
                boolean definite = false;
                JsonNode utterances = result.path("utterances");
                if (utterances.isArray() && utterances.size() > 0) {
                    JsonNode last = utterances.get(utterances.size() - 1);
                    if (!StringUtils.hasText(text)) {
                        text = last.path("text").asText("");
                    }
                    definite = last.path("definite").asBoolean(false);
                }
                if (StringUtils.hasText(text)) {
                    if (definite) {
                        listener.onFinal(text);
                    } else {
                        listener.onPartial(text);
                    }
                }
                if (definite) {
                    closed.countDown();
                }
            } catch (Exception exception) {
                listener.onError("ASR 解析失败：" + exception.getMessage());
            }
        }

        private byte[] merge(List<ByteBuffer> parts) {
            int total = parts.stream().mapToInt(ByteBuffer::remaining).sum();
            byte[] merged = new byte[total];
            int offset = 0;
            for (ByteBuffer part : parts) {
                int length = part.remaining();
                part.get(merged, offset, length);
                offset += length;
            }
            return merged;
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
            try (GZIPInputStream input = new GZIPInputStream(new java.io.ByteArrayInputStream(data))) {
                return input.readAllBytes();
            }
        }
    }

    /** 大端 int32。 */
    private static byte[] intBytes(int value) {
        return new byte[]{
                (byte) ((value >> 24) & 0xff),
                (byte) ((value >> 16) & 0xff),
                (byte) ((value >> 8) & 0xff),
                (byte) (value & 0xff)
        };
    }

    private static int readInt(byte[] data, int offset) {
        return ((data[offset] & 0xff) << 24)
                | ((data[offset + 1] & 0xff) << 16)
                | ((data[offset + 2] & 0xff) << 8)
                | (data[offset + 3] & 0xff);
    }

    private static byte[] gzip(byte[] data) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
            gzip.write(data);
        }
        return output.toByteArray();
    }
}
