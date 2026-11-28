package com.job.bootstrap.application.interview.realtime;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 功能: 端到端实时语音配置。
 *
 * <p>默认按 Seeduplex 3.0（X-Api-Key）接入；若改回 2.0，把 endpoint 换成
 * /api/v3/realtime/dialogue，并在代码里补 App-ID/Access-Key 两个 header。</p>
 */
@Data
@ConfigurationProperties(prefix = "job.interview.voice")
public class RealtimeVoiceProperties {

    private boolean enabled = false;

    /** 2.0 端到端地址（账号开通的产品）。 */
    private String endpoint = "wss://openspeech.bytedance.com/api/v3/realtime/dialogue";
    /** 2.0 固定资源 ID。 */
    private String resourceId = "volc.speech.dialog";

    /** 语音服务 API Key（不是方舟 ark- key）。 */
    private String apiKey;

    /** 模型版本，3.0 固定 1.2.6.1。 */
    private String model = "O";

    /** 音色 ID（S2S 音色列表里选一个）。 */
    private String voice = "zh_female_vv_uranus_bigtts";

    /** 输入音频：pcm / 16000。 */
    private String inputFormat = "pcm";
    private int inputRate = 16000;

    /** 输出音频：pcm_s16le / 24000（前端按 Int16 播放）。 */
    private String outputFormat = "pcm_s16le";
    private int outputRate = 24000;

    /** 面试官人设前缀，后面会拼接简历摘要。 */
    private String persona = """
            你是一位资深技术面试官，正在进行一场模拟面试。
            规则：
            1. 先让候选人做 1 分钟自我介绍，然后围绕简历里的项目、实习经历提问；
            2. 一次只问一个问题，等候选人回答完再继续；
            3. 回答空泛时追问细节（你负责什么、怎么做的、结果如何），最多追问两次；
            4. 不要给分数、不要点评，语气专业、简洁；
            5. 候选人说“说完了/下一题”时，直接进入下一个问题。
            """;
}
