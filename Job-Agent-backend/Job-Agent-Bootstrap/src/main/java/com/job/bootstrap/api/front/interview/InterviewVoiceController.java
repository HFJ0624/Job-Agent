package com.job.bootstrap.api.front.interview;

import cn.dev33.satoken.stp.StpUtil;
import com.job.bootstrap.application.interview.realtime.RealtimeVoiceProperties;
import com.job.bootstrap.application.resume.service.JobResumeService;
import com.job.common.entity.base.Result;
import com.job.common.entity.base.ResultCodeEnum;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 功能: 端到端语音面试 REST 入口（只下发连接参数，Key 留在后端）。 */
@RestController
@RequestMapping("/front/interview/voice")
@RequiredArgsConstructor
public class InterviewVoiceController {

    private final JobResumeService jobResumeService;
    private final RealtimeVoiceProperties properties;

    /** 建立 WS 所需参数。 */
    @GetMapping("/{resumeId}/info")
    public Result<VoiceInfo> info(@PathVariable Long resumeId) {
        Long userId = StpUtil.getLoginIdAsLong();
        jobResumeService.getUserResumeRequired(userId, resumeId);
        VoiceInfo info = new VoiceInfo();
        info.setPath("/ws/interview/voice");
        info.setToken(StpUtil.getTokenValue());
        info.setResumeId(resumeId);
        info.setSampleRate(properties.getInputRate());
        info.setFrameBytes(640);
        return Result.build(info, ResultCodeEnum.SUCCESS);
    }

    /** 连接参数。 */
    @Data
    public static class VoiceInfo {
        private String path;
        private String token;
        private Long resumeId;
        private int sampleRate;
        /** 每包字节数（20ms/16k/16bit = 640）。 */
        private int frameBytes;
    }
}
