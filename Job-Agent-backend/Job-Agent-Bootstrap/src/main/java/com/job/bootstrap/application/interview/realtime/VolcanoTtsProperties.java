package com.job.bootstrap.application.interview.realtime;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 功能: 火山 TTS 配置。
 *
 * <p>两种鉴权二选一：
 * 1) API Key（新版 TTS2.0，走 /api/v3/tts/unidirectional）；
 * 2) appId + token（旧版 v1，走 /api/v1/tts）。
 * 有 apiKey 时优先走新版。</p>
 */
@Data
@ConfigurationProperties(prefix = "job.tts.volcengine")
public class VolcanoTtsProperties {

    private boolean enabled = false;

    /** 新版：API Key 与资源 ID（seed-tts-2.0）。 */
    private String apiKey;
    private String resourceId = "seed-tts-2.0";
    private String v3Endpoint = "https://openspeech.bytedance.com/api/v3/tts/unidirectional";

    /** 旧版：v1 接口与凭据。 */
    private String endpoint = "https://openspeech.bytedance.com/api/v1/tts";
    private String appId;
    private String token;
    private String cluster = "volcano_tts";

    /** 音色。 */
    private String voiceType = "BV700_streaming";
}
