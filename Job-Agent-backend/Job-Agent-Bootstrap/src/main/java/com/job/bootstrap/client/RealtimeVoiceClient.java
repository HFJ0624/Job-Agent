package com.job.bootstrap.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import com.job.bootstrap.log.InterviewLog;
import com.job.bootstrap.properties.RealtimeVoiceProperties;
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
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

/**
 * 功能: 火山「端到端实时语音大模型」2.0 客户端。
 *
 * <p>协议严格按官方《端到端实时语音大模型 API 接入文档》：</p>
 * <pre>
 * 帧 = header(4B) + optional + payloadSize(4B) + payload
 * header[0]=0x11  header[1]=(messageType<<4)|flags  header[2]=(序列化<<4)|压缩  header[3]=0
 * flags 含 0b0100 表示 optional 里带 event(4B)；Session 级事件再带 sessionIdSize+sessionId
 * </pre>
 *
 * <p>事件号：StartConnection=1 / FinishConnection=2 / StartSession=100 / FinishSession=102 /
 * TaskRequest=200 / ChatTextQuery=501 / ClientInterrupt=515。</p>
 *
 * <p>实测结论（探针验证）：收到 SessionStarted(150) 后发送 ChatTextQuery(501)，
 * 模型会先开口回答，服务端依次回 553 → 550(文本流) → 352(音频帧) → 154(用量)。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RealtimeVoiceClient {

    // ---- 报文类型（header[1] 高 4 位）----
    private static final int FULL_CLIENT_REQUEST = 0b0001;
    private static final int AUDIO_ONLY_REQUEST = 0b0010;
    private static final int FULL_SERVER_RESPONSE = 0b1001;
    private static final int AUDIO_ONLY_RESPONSE = 0b1011;
    private static final int ERROR_MESSAGE = 0b1111;
    // ---- flags（header[1] 低 4 位）----
    private static final int FLAG_EVENT = 0b0100;
    private static final int FLAG_SEQUENCE_MASK = 0b0011;
    private static final int FLAG_ERROR_CODE = 0b0001;
    // ---- 序列化 / 压缩 ----
    private static final int JSON = 0b0001;
    private static final int RAW = 0b0000;

    // ---- 客户端事件 ----
    private static final int EVENT_START_CONNECTION = 1;
    private static final int EVENT_FINISH_CONNECTION = 2;
    private static final int EVENT_START_SESSION = 100;
    private static final int EVENT_FINISH_SESSION = 102;
    private static final int EVENT_TASK_REQUEST = 200;
    private static final int EVENT_CHAT_TEXT_QUERY = 501;
    private static final int EVENT_CLIENT_INTERRUPT = 515;
    // ---- 服务端事件 ----
    private static final int SERVER_SESSION_STARTED = 150;

    /** 20ms 静音（16k/16bit/单声道 = 640 字节），关麦时保活用。 */
    private static final byte[] SILENCE_20MS = new byte[640];

    /** 兜底定时器：没等到 SessionStarted 时也按时发起开场。 */
    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "interview-voice-timer");
        thread.setDaemon(true);
        return thread;
    });

    private final RealtimeVoiceProperties properties;
    private final ObjectMapper objectMapper;

    public Session connect(String instructions, Consumer<String> onEvent) {
        return new Session(instructions, onEvent);
    }

    /** 单个上游会话（一场面试一个）。 */
    public class Session implements WebSocket.Listener {

        private final String instructions;
        private final Consumer<String> onEvent;
        private final String sessionId = UUID.randomUUID().toString();
        /** WebSocket 一条消息可能分多个分片到达，这里攒到 last=true 再解析。 */
        private final List<ByteBuffer> fragments = new ArrayList<>();
        private final AtomicBoolean greetingSent = new AtomicBoolean(false);
        private final AtomicBoolean audioLogged = new AtomicBoolean(false);
        private final AtomicReference<ScheduledFuture<?>> greetingFallback = new AtomicReference<>();
        private final AtomicReference<ScheduledFuture<?>> keepAlive = new AtomicReference<>();

        private WebSocket webSocket;

        Session(String instructions, Consumer<String> onEvent) {
            this.instructions = instructions;
            this.onEvent = onEvent;
        }

        /** 建连 → StartConnection → StartSession，并安排开场。 */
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
                sendFrame(FULL_CLIENT_REQUEST, EVENT_START_CONNECTION, null, "{}", JSON);
                InterviewLog.event(null, "voice_start_connection_sent");
                sendFrame(FULL_CLIENT_REQUEST, EVENT_START_SESSION, sessionId,
                        objectMapper.writeValueAsString(sessionConfig()), JSON);
                InterviewLog.event(null, "voice_start_session_sent", "session", sessionId);

                // 正常会在收到 150 时开场；这里兜底，避免服务端不回 150 时一直沉默
                greetingFallback.set(TIMER.schedule(() -> {
                    if (greetingSent.compareAndSet(false, true)) {
                        sendTextQuery(properties.getGreeting());
                        InterviewLog.warn(null, "voice_greeting_fallback");
                    }
                }, 2500, TimeUnit.MILLISECONDS));
            } catch (Exception exception) {
                InterviewLog.error(null, "voice_connect_failed", exception);
            }
        }

        /** 麦克风音频上行：TaskRequest(200)，Raw 二进制。 */
        public void appendAudio(byte[] pcm) {
            if (pcm == null || pcm.length == 0) {
                return;
            }
            sendFrame(AUDIO_ONLY_REQUEST, EVENT_TASK_REQUEST, sessionId, pcm, RAW);
        }

        /** 关麦：2.0 依赖持续音频保活，暂停期间改发静音，否则服务端会判空闲超时。 */
        public void mute() {
            if (keepAlive.get() != null) {
                return;
            }
            keepAlive.set(TIMER.scheduleAtFixedRate(
                    () -> appendAudio(SILENCE_20MS), 0, 20, TimeUnit.MILLISECONDS));
        }

        public void unmute() {
            ScheduledFuture<?> future = keepAlive.getAndSet(null);
            if (future != null) {
                future.cancel(false);
            }
        }

        /** 打断：ClientInterrupt(515)。 */
        public void cancelResponse() {
            sendFrame(FULL_CLIENT_REQUEST, EVENT_CLIENT_INTERRUPT, sessionId, "{}", JSON);
        }

        /** 手动让面试官开口：以一句文本提问触发模型回应。 */
        public void greet() {
            greetingSent.set(true);
            sendTextQuery(properties.getRegreet());
        }

        public void close() {
            ScheduledFuture<?> fallback = greetingFallback.getAndSet(null);
            if (fallback != null) {
                fallback.cancel(false);
            }
            unmute();
            try {
                sendFrame(FULL_CLIENT_REQUEST, EVENT_FINISH_SESSION, sessionId, "{}", JSON);
                sendFrame(FULL_CLIENT_REQUEST, EVENT_FINISH_CONNECTION, null, "{}", JSON);
                if (webSocket != null) {
                    webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "bye");
                }
            } catch (Exception ignored) {
                // 关闭失败不影响主流程
            }
        }

        /** 收到 SessionStarted(150)：立即开场，让面试官先说话。 */
        private void onSessionStarted() {
            ScheduledFuture<?> fallback = greetingFallback.getAndSet(null);
            if (fallback != null) {
                fallback.cancel(false);
            }
            if (greetingSent.compareAndSet(false, true)) {
                sendTextQuery(properties.getGreeting());
                InterviewLog.event(null, "voice_greeting_sent");
            }
        }

        /** ChatTextQuery(501)：把一段文本当作"用户提问"发给模型，模型用语音回答。 */
        private void sendTextQuery(String content) {
            try {
                sendFrame(FULL_CLIENT_REQUEST, EVENT_CHAT_TEXT_QUERY, sessionId,
                        objectMapper.writeValueAsString(Map.of("content", content)), JSON);
            } catch (Exception exception) {
                InterviewLog.error(null, "voice_text_query_failed", exception);
            }
        }

        /** StartSession payload：dialog（人设）+ tts（音色、PCM 输出）。 */
        private Map<String, Object> sessionConfig() {
            Map<String, Object> dialog = new LinkedHashMap<>();
            dialog.put("bot_name", "AI 面试官");
            dialog.put("system_role", instructions);
            dialog.put("speaking_style", "专业、简洁，一次只问一个问题");
            // model 必传：1.2.1.1 = O2.0（文档）
            dialog.put("extra", Map.of("model", "1.2.1.1"));

            // 指定 PCM 输出；不指定时服务端默认回 OGG/Opus，浏览器无法直接播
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
         * 组帧：header + event + [sessionIdSize + sessionId] + payloadSize + payload（不压缩）。
         */
        private void sendFrame(int messageType, int event, String sessionIdValue,
                               String payload, int serialization) {
            sendFrame(messageType, event, sessionIdValue,
                    payload.getBytes(java.nio.charset.StandardCharsets.UTF_8), serialization);
        }

        private void sendFrame(int messageType, int event, String sessionIdValue,
                               byte[] payload, int serialization) {
            try {
                WebSocket socket = webSocket;
                if (socket == null) {
                    return;
                }
                ByteArrayOutputStream frame = new ByteArrayOutputStream();
                frame.write(new byte[]{
                        0x11,
                        (byte) ((messageType << 4) | FLAG_EVENT),
                        (byte) (serialization << 4),
                        0x00
                }, 0, 4);
                frame.write(intBytes(event), 0, 4);
                if (sessionIdValue != null) {
                    byte[] idBytes = sessionIdValue.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    frame.write(intBytes(idBytes.length), 0, 4);
                    frame.write(idBytes, 0, idBytes.length);
                }
                frame.write(intBytes(payload.length), 0, 4);
                frame.write(payload, 0, payload.length);
                socket.sendBinary(ByteBuffer.wrap(frame.toByteArray()), true);
            } catch (Exception exception) {
                InterviewLog.error(null, "voice_send_failed", exception, "event", event);
            }
        }

        // ===== 下行 =====

        @Override
        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            fragments.add(data);
            if (last) {
                byte[] message = merge(fragments);
                fragments.clear();
                handleMessage(message);
            }
            // 必须调用：JDK WebSocket 默认只投递一条消息，不 request 就再也收不到后续事件
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            if (last) {
                forwardEvent(-1, data.toString());
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            InterviewLog.event(null, "voice_upstream_closed", "status", statusCode, "reason", reason);
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            InterviewLog.error(null, "voice_upstream_error", error);
        }

        /** 按文档解析一条完整服务端消息。 */
        private void handleMessage(byte[] message) {
            try {
                if (message.length < 4) {
                    return;
                }
                int messageType = (message[1] >> 4) & 0x0f;
                int flags = message[1] & 0x0f;
                int offset = 4;
                int code = -1;
                int event = -1;

                if (messageType == ERROR_MESSAGE) {
                    // 错误包：可选 error code(4B)，其后是 size + JSON
                    if ((flags & FLAG_ERROR_CODE) != 0 && offset + 4 <= message.length) {
                        code = readInt(message, offset);
                        offset += 4;
                    }
                } else {
                    // 可选 sequence(4B)：flags 低两位为 0001 / 0011 时存在
                    int sequenceFlag = flags & FLAG_SEQUENCE_MASK;
                    if ((sequenceFlag == 0b0001 || sequenceFlag == 0b0011)
                            && offset + 4 <= message.length) {
                        offset += 4;
                    }
                    if ((flags & FLAG_EVENT) != 0 && offset + 4 <= message.length) {
                        event = readInt(message, offset);
                        offset += 4;
                    }
                    // Session 级事件带 sessionId；连接级事件（1/2/50/51/52）不带
                    if (isSessionLevel(event) && offset + 4 <= message.length) {
                        int idLength = readInt(message, offset);
                        offset += 4 + Math.max(0, Math.min(idLength, 256));
                    }
                }

                int size = offset + 4 <= message.length ? readInt(message, offset) : 0;
                offset += 4;
                byte[] payload = slice(message, offset, size);
                if ((message[2] & 0x0f) == 0b0001) {
                    payload = gunzip(payload);
                }

                switch (messageType) {
                    case AUDIO_ONLY_RESPONSE -> forwardAudio(event, payload);
                    case FULL_SERVER_RESPONSE -> {
                        forwardEvent(event, new String(payload, java.nio.charset.StandardCharsets.UTF_8));
                        if (event == SERVER_SESSION_STARTED) {
                            onSessionStarted();
                        }
                    }
                    case ERROR_MESSAGE -> {
                        String body = new String(payload, java.nio.charset.StandardCharsets.UTF_8);
                        InterviewLog.warn(null, "voice_server_error", "code", code, "body", body);
                        forwardJson(Map.of("type", "error", "code", code,
                                "message", "语音服务返回错误：" + body));
                    }
                    default -> InterviewLog.warn(null, "voice_unknown_message", "type", messageType);
                }
            } catch (Exception exception) {
                InterviewLog.error(null, "voice_parse_failed", exception);
            }
        }

        /** 音频帧（352）：PCM s16le/24k，转 base64 交给浏览器播放。 */
        private void forwardAudio(int event, byte[] pcm) {
            if (pcm.length == 0) {
                return;
            }
            if (audioLogged.compareAndSet(false, true)) {
                InterviewLog.event(null, "voice_first_audio", "event", event, "bytes", pcm.length);
            }
            forwardJson(Map.of("type", "response.audio.binary",
                    "audio", Base64.getEncoder().encodeToString(pcm)));
        }

        /** 文本事件：统一包成 {type, event, payload} 转给浏览器，前端按事件号分发。 */
        private void forwardEvent(int event, String body) {
            JsonNode payload;
            try {
                payload = objectMapper.readTree(body);
            } catch (Exception exception) {
                // 例如 ConnectionStarted 的 payload 是裸 UUID 字符串
                payload = TextNode.valueOf(body);
            }
            // 550 是逐字文本流，数量多，只记录事件号避免刷屏
            if (event != 550) {
                InterviewLog.event(null, "voice_event", "event", event,
                        "payload", body.length() > 200 ? body.substring(0, 200) : body);
            }
            Map<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("type", "voice.event");
            envelope.put("event", event);
            envelope.put("payload", payload);
            forwardRaw(envelope);
        }

        private void forwardJson(Map<String, Object> envelope) {
            forwardRaw(envelope);
        }

        private void forwardRaw(Object envelope) {
            try {
                onEvent.accept(objectMapper.writeValueAsString(envelope));
            } catch (Exception exception) {
                InterviewLog.error(null, "voice_forward_failed", exception);
            }
        }

        private byte[] merge(List<ByteBuffer> parts) {
            int total = 0;
            for (ByteBuffer part : parts) {
                total += part.remaining();
            }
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

        private byte[] gunzip(byte[] data) throws Exception {
            if (data.length < 2 || (data[0] & 0xff) != 0x1f || (data[1] & 0xff) != 0x8b) {
                return data;
            }
            try (GZIPInputStream input = new GZIPInputStream(new ByteArrayInputStream(data))) {
                return input.readAllBytes();
            }
        }
    }

    /** 连接级事件不带 sessionId，其余都是 Session 级。 */
    private static boolean isSessionLevel(int event) {
        return event >= 0 && !(event == EVENT_START_CONNECTION || event == EVENT_FINISH_CONNECTION
                || (event >= 50 && event <= 52));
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
}
