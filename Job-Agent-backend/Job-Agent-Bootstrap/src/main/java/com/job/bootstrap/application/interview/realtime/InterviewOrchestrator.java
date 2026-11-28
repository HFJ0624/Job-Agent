package com.job.bootstrap.application.interview.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.job.agent.model.gateway.AiModelGatewayService;
import com.job.bootstrap.application.interview.realtime.impl.InterviewTurnService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 功能: 面试官编排器（状态机 + LLM 追问）。
 *
 * <p>只决定"问什么/追问/换题/结束"，不做评分。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InterviewOrchestrator {

    private static final String SCENE_INTERVIEWER = "MOCK_INTERVIEW_INTERVIEWER";

    private final InterviewQuestionPlanner planner;
    private final InterviewTurnService turnService;
    private final AiModelGatewayService gateway;
    private final InterviewRealtimeProperties properties;
    private final ObjectMapper objectMapper;

    /** 开始面试：装载题目并返回第一题。 */
    public InterviewSessionState start(Long userId, Long sessionId) {
        InterviewSessionState state = new InterviewSessionState();
        state.setUserId(userId);
        state.setSessionId(sessionId);
        state.setQuestions(planner.load(sessionId));
        if (state.getQuestions().isEmpty()) {
            state.setFinished(true);
            state.setCurrentQuestion("本次面试没有可用题目，请先在后台配置题库。");
            return state;
        }
        advanceTo(state, 0);
        return state;
    }

    /** 处理一轮回答，返回下一句要说的话。 */
    public String onAnswer(InterviewSessionState state, String answer) {
        String current = state.getCurrentQuestion();
        turnService.append(state, current, answer, null, 0);

        if (answer == null || answer.isBlank()) {
            // 没听清：同一题重问一次，不消耗追问次数
            return "我没有听清，可以再说一遍吗？";
        }
        // 用户明确说"说完了/下一题"：不再让模型判断，直接进入下一题
        if (isEndMarker(answer)) {
            advanceTo(state, state.getIndex() + 1);
            return state.getCurrentQuestion();
        }

        String action = decide(state, answer);
        switch (action) {
            case "FOLLOW_UP" -> {
                state.setFollowUps(state.getFollowUps() + 1);
            }
            case "END" -> {
                state.setFinished(true);
                state.setCurrentQuestion("今天的面试就到这里。正在生成评估报告，请稍等。");
            }
            case "NEXT_STAGE", "NEXT_QUESTION" -> advanceTo(state, state.getIndex() + 1);
            default -> advanceTo(state, state.getIndex() + 1);
        }
        return state.getCurrentQuestion();
    }

    /** 进入下一题；越界则结束。 */
    private void advanceTo(InterviewSessionState state, int nextIndex) {
        if (nextIndex >= state.getQuestions().size()) {
            state.setFinished(true);
            state.setCurrentQuestion("今天的面试就到这里。正在生成评估报告，请稍等。");
            return;
        }
        state.setIndex(nextIndex);
        state.setFollowUps(0);
        InterviewSessionState.QuestionItem item = state.getQuestions().get(nextIndex);
        state.setStage(planner.stageOf(item.getType()));
        state.setCurrentQuestion(item.getContent());
    }

    /** 让模型决定动作；模型给的 reply 会作为追问句。 */
    private String decide(InterviewSessionState state, String answer) {
        if (state.getFollowUps() >= properties.getMaxFollowUps()) {
            return state.getIndex() + 1 >= state.getQuestions().size() ? "END" : "NEXT_QUESTION";
        }
        try {
            Map<String, Object> variables = new LinkedHashMap<>();
            variables.put("currentStage", state.getStage());
            variables.put("stageGoal", stageGoal(state.getStage()));
            variables.put("resumeProfileJson", "{}");
            variables.put("questionText", state.getCurrentQuestion());
            variables.put("askedQuestionsJson", objectMapper.writeValueAsString(state.getAsked()));
            variables.put("lastAnswer", answer);
            String response = gateway.chat(SCENE_INTERVIEWER, variables, answer, state.getUserId(),
                    "interview-" + state.getSessionId() + "-" + state.getIndex());
            JsonNode json = objectMapper.readTree(stripFence(response));
            String action = json.path("action").asText("NEXT_QUESTION");
            String reply = json.path("reply").asText("");
            if ("FOLLOW_UP".equals(action) && StringUtils.hasText(reply)) {
                state.setCurrentQuestion(reply);
            }
            return action;
        } catch (Exception exception) {
            log.warn("面试官决策失败，退化为下一题：{}", exception.getMessage());
            return state.getIndex() + 1 >= state.getQuestions().size() ? "END" : "NEXT_QUESTION";
        }
    }

    /** 判断是否是"我说完了"这类结束语（去掉标记后几乎没有实质内容）。 */
    private boolean isEndMarker(String answer) {
        String cleaned = answer.replaceAll("说完了|回答完毕|回答完了|下一题|结束回答|可以了", "").trim();
        return cleaned.length() <= 2;
    }

    private String stageGoal(String stage) {
        return switch (stage) {
            case "INTRO" -> "让候选人做自我介绍，抓简历主线";
            case "PROJECT" -> "验证项目真实性与个人贡献";
            case "INTERNSHIP" -> "了解工作场景、协作与结果";
            case "BEHAVIOR" -> "考察沟通与冲突处理";
            case "CLOSING" -> "收尾并给候选人反问机会";
            default -> "考察技术基础与深度";
        };
    }

    private String stripFence(String text) {
        return text == null ? "{}" : text.replace("```json", "").replace("```", "").trim();
    }
}
