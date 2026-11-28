package com.job.bootstrap.api.front.interview;

import cn.dev33.satoken.stp.StpUtil;
import com.job.bootstrap.application.interview.realtime.InterviewRealtimeProperties;
import com.job.bootstrap.application.interview.service.MockInterviewService;
import com.job.common.dto.interview.AiInterviewStartDTO;
import com.job.common.entity.base.Result;
import com.job.common.entity.base.ResultCodeEnum;
import com.job.common.vo.interview.MockInterviewSessionVO;
import jakarta.validation.Valid;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 功能: 实时模拟面试 REST 入口（建会话 + 下发 WS 参数）。 */
@RestController
@RequestMapping("/front/interview/realtime")
@RequiredArgsConstructor
public class InterviewRealtimeController {

    private final MockInterviewService mockInterviewService;
    private final InterviewRealtimeProperties properties;

    /** 开始：复用现有 AI 面试建会话与出题逻辑。 */
    @PostMapping("/start")
    public Result<MockInterviewSessionVO> start(@Valid @RequestBody AiInterviewStartDTO dto) {
        Long userId = StpUtil.getLoginIdAsLong();
        return Result.build(mockInterviewService.startAiInterview(userId, dto), ResultCodeEnum.SUCCESS);
    }

    /** 前端建立 WS 所需的参数。 */
    @GetMapping("/{sessionId}/rt-info")
    public Result<RealtimeInfo> rtInfo(@PathVariable Long sessionId) {
        Long userId = StpUtil.getLoginIdAsLong();
        mockInterviewService.getSessionDetail(userId, sessionId);
        RealtimeInfo info = new RealtimeInfo();
        info.setSessionId(sessionId);
        info.setPath("/ws/interview");
        info.setToken(StpUtil.getTokenValue());
        info.setSilenceMs(properties.getSilenceMs());
        info.setMaxAnswerSeconds(properties.getMaxAnswerSeconds());
        return Result.build(info, ResultCodeEnum.SUCCESS);
    }

    /** WS 连接参数。 */
    @Data
    public static class RealtimeInfo {
        private Long sessionId;
        private String path;
        private String token;
        private int silenceMs;
        private int maxAnswerSeconds;
    }
}
