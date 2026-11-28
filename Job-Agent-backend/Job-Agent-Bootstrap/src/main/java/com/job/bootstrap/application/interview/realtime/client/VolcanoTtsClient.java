package com.job.bootstrap.application.interview.realtime.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.job.bootstrap.application.interview.realtime.InterviewLog;
import com.job.bootstrap.application.interview.realtime.VolcanoTtsProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 作者:hfj
 * 功能:
 * 日期: 2026/11/28 15:53
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VolcanoTtsClient {

    private final VolcanoTtsProperties properties;
    private final ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    /**
     * 合成一句话。
     *
     * @param text 待朗读文本（建议 ≤ 120 字，长文本先分句）
     * @return base64 音频；失败返回 null（调用方降级为纯文字）
     */
    public String synthesize(String text) {
        if (!properties.isEnabled() || text == null || text.isBlank()) {
            return null;
        }
        // 方舟 Key（ark- 开头）不能用于豆包语音，提前拦住并给出明确原因
        if (properties.getApiKey() != null && properties.getApiKey().startsWith("ark-")) {
            InterviewLog.warn(null, "tts_key_invalid", "reason", "ark_key_not_supported_for_speech");
            return null;
        }
        // 新版 TTS2.0：有 apiKey 就走 v3（X-Api-Key），否则走旧版 v1（appid/token）
        if (properties.getApiKey() != null && !properties.getApiKey().isBlank()) {
            return synthesizeV3(text);
        }
        try {
            Map<String, Object> app = Map.of(
                    "appid", properties.getAppId(),
                    "token", properties.getToken(),
                    "cluster", properties.getCluster());
            Map<String, Object> user = Map.of("uid", "job-agent");
            Map<String, Object> audio = new LinkedHashMap<>();
            audio.put("voice_type", properties.getVoiceType());
            audio.put("encoding", "mp3");
            audio.put("speed_ratio", 1.0);
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("reqid", UUID.randomUUID().toString());
            request.put("text", text);
            request.put("operation", "query");

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("app", app);
            body.put("user", user);
            body.put("audio", audio);
            body.put("request", request);

            HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(properties.getEndpoint()))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    // 火山要求 Authorization: Bearer;{token}（分号是协议要求）
                    .header("Authorization", "Bearer;" + properties.getToken())
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();

            HttpResponse<String> response = httpClient.send(httpRequest,
                    HttpResponse.BodyHandlers.ofString());
            JsonNode json = objectMapper.readTree(response.body());
            if (json.path("code").asInt(-1) != 3000) {
                log.warn("TTS 合成失败 code={} message={}", json.path("code").asInt(),
                        json.path("message").asText());
                return null;
            }
            return json.path("data").asText(null);
        } catch (Exception exception) {
            log.warn("TTS 调用异常，降级为纯文字：{}", exception.getMessage());
            return null;
        }
    }

    /**
     * 新版 TTS2.0：X-Api-Key + X-Api-Resource-Id。
     *
     * <p>返回体是 JSON 行（可能多段），取第一段非空 data 即可。
     * 具体字段以控制台「API 接入」示例为准，如有差异改 header/字段名。</p>
     */
    private String synthesizeV3(String text) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("user", Map.of("uid", "job-agent"));
            body.put("req_params", Map.of(
                    "text", text,
                    "speaker", properties.getVoiceType(),
                    "audio_params", Map.of("format", "mp3", "sample_rate", 24000)));

            HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(properties.getV3Endpoint()))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("X-Api-Key", properties.getApiKey())
                    .header("X-Api-Resource-Id", properties.getResourceId())
                    .header("X-Api-Request-Id", UUID.randomUUID().toString())
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();

            HttpResponse<byte[]> response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                String bodyPreview = new String(response.body());
                InterviewLog.warn(null, "tts_http_failed", "status", response.statusCode(),
                        "body", bodyPreview.substring(0, Math.min(200, bodyPreview.length())));
                return null;
            }
            String textBody = new String(response.body());
            for (String line : textBody.split("\n")) {
                if (!line.contains("\"data\"")) {
                    continue;
                }
                JsonNode json = objectMapper.readTree(line);
                String data = json.path("data").asText("");
                if (!data.isBlank()) {
                    return data;
                }
            }
            return null;
        } catch (Exception exception) {
            InterviewLog.error(null, "tts_v3_exception", exception);
            return null;
        }
    }
}
