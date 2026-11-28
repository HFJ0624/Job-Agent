package com.job.bootstrap.application.interview.realtime.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.job.agent.model.gateway.AiModelGatewayService;
import com.job.bootstrap.application.interview.realtime.InterviewRealtimeProperties;
import com.job.bootstrap.infrastructure.persistence.interview.mapper.MockInterviewTurnMapper;
import com.job.common.entity.interview.MockInterviewTurn;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/**
 * 功能: 面试结束后的批量评分。
 *
 * <p>为什么结束后统一评分：对话过程中评分会拖慢每轮响应，且 rubric 不敢写长；
 * 结束后可以每题并发、rubric 完整，还能重跑。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InterviewBatchScoringService {

    private static final String SCENE_EVALUATE = "MOCK_INTERVIEW_ANSWER_EVALUATE";

    private final MockInterviewTurnMapper turnMapper;
    private final AiModelGatewayService gateway;
    private final InterviewRealtimeProperties properties;
    private final ObjectMapper objectMapper;

    /**
     * 批量评分。
     *
     * @param onProgress 进度回调（done, total），用于 WS 推送
     * @return 汇总结果
     */
    public Summary score(Long sessionId, Long userId, BiConsumer<Integer, Integer> onProgress) {
        List<MockInterviewTurn> turns = turnMapper.selectList(
                new LambdaQueryWrapper<MockInterviewTurn>()
                        .eq(MockInterviewTurn::getSessionId, sessionId)
                        .orderByAsc(MockInterviewTurn::getTurnNo));

        List<MockInterviewTurn> answered = turns.stream()
                .filter(turn -> turn.getAnswerText() != null && !turn.getAnswerText().isBlank())
                .toList();

        List<ItemScore> items = new ArrayList<>();
        AtomicInteger done = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(
                Math.max(1, properties.getScoringConcurrency()));
        try {
            List<CompletableFuture<Void>> futures = answered.stream()
                    .map(turn -> CompletableFuture.runAsync(() -> {
                        ItemScore score = scoreOne(turn, userId);
                        synchronized (items) {
                            items.add(score);
                        }
                        onProgress.accept(done.incrementAndGet(), answered.size());
                    }, executor))
                    .toList();
            futures.forEach(CompletableFuture::join);
        } finally {
            executor.shutdown();
        }

        return summarize(items);
    }

    /** 单题评分：题目 + 回答 + 评分维度，输出 JSON。 */
    private ItemScore scoreOne(MockInterviewTurn turn, Long userId) {
        try {
            Map<String, Object> variables = new LinkedHashMap<>();
            variables.put("question", turn.getQuestionText());
            variables.put("question_content", turn.getQuestionText());
            variables.put("userAnswer", turn.getAnswerText());
            variables.put("user_answer", turn.getAnswerText());
            variables.put("jsonFormat", "只输出 JSON：{score:0-100, level, strengths, problems, suggestions}");
            String response = gateway.chat(SCENE_EVALUATE, variables, turn.getAnswerText(), userId,
                    "interview-score-" + turn.getId());
            JsonNode json = objectMapper.readTree(response.replace("```json", "").replace("```", "").trim());
            ItemScore score = new ItemScore();
            score.turnNo = turn.getTurnNo();
            score.question = turn.getQuestionText();
            score.answer = turn.getAnswerText();
            score.score = json.path("score").asInt(60);
            score.level = json.path("level").asText("");
            score.strengths = json.path("strengths").asText("");
            score.problems = json.path("problems").asText("");
            score.suggestions = json.path("suggestions").asText("");
            return score;
        } catch (Exception exception) {
            log.warn("单题评分失败 turn={}：{}", turn.getTurnNo(), exception.getMessage());
            ItemScore fallback = new ItemScore();
            fallback.turnNo = turn.getTurnNo();
            fallback.question = turn.getQuestionText();
            fallback.answer = turn.getAnswerText();
            fallback.score = 60;
            fallback.problems = "评分服务异常，已按默认分记录";
            return fallback;
        }
    }

    /** 汇总：均分 + 强弱项 + 一句总评。 */
    private Summary summarize(List<ItemScore> items) {
        Summary summary = new Summary();
        summary.items = items;
        if (items.isEmpty()) {
            summary.average = 0;
            summary.overall = "本次没有有效回答，无法评分。";
            return summary;
        }
        int total = items.stream().mapToInt(item -> item.score).sum();
        summary.average = BigDecimal.valueOf(total)
                .divide(BigDecimal.valueOf(items.size()), 1, RoundingMode.HALF_UP)
                .doubleValue();
        summary.best = items.stream().max((a, b) -> Integer.compare(a.score, b.score))
                .map(item -> item.question).orElse("");
        summary.worst = items.stream().min((a, b) -> Integer.compare(a.score, b.score))
                .map(item -> item.question).orElse("");
        summary.overall = "本次共 " + items.size() + " 题，平均 " + summary.average
                + " 分；表现最好的是「" + summary.best + "」，最需要补强的是「" + summary.worst + "」。";
        return summary;
    }

    /** 单题结果。 */
    public static class ItemScore {
        public int turnNo;
        public String question;
        public String answer;
        public int score;
        public String level;
        public String strengths;
        public String problems;
        public String suggestions;
    }

    /** 汇总结果。 */
    public static class Summary {
        public double average;
        public String overall;
        public String best;
        public String worst;
        public List<ItemScore> items = new ArrayList<>();
    }
}
