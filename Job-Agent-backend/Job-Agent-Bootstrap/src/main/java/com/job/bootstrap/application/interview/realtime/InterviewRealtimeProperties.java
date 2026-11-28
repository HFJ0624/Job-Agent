package com.job.bootstrap.application.interview.realtime;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 功能: 实时模拟面试配置。 */
@Data
@ConfigurationProperties(prefix = "job.interview.realtime")
public class InterviewRealtimeProperties {

    /** 总开关。 */
    private boolean enabled = false;
    /** 单题回答上限（秒）。 */
    private int maxAnswerSeconds = 180;
    /** 静音判定（毫秒），前端 VAD 使用。 */
    private int silenceMs = 1200;
    /** 同一题最多追问次数。 */
    private int maxFollowUps = 2;
    /** 批量评分并发度。 */
    private int scoringConcurrency = 3;
}
