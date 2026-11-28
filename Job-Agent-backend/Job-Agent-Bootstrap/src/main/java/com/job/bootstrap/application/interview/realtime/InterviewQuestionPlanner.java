package com.job.bootstrap.application.interview.realtime;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.job.bootstrap.infrastructure.persistence.interview.mapper.MockInterviewQuestionMapper;
import com.job.common.entity.interview.MockInterviewQuestion;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;

/** 功能: 装载会话题目，并映射到面试阶段。 */
@Component
@RequiredArgsConstructor
public class InterviewQuestionPlanner {

    private final MockInterviewQuestionMapper questionMapper;

    public List<InterviewSessionState.QuestionItem> load(Long sessionId) {
        List<MockInterviewQuestion> questions = questionMapper.selectList(
                new LambdaQueryWrapper<MockInterviewQuestion>()
                        .eq(MockInterviewQuestion::getSessionId, sessionId)
                        .orderByAsc(MockInterviewQuestion::getSortNo));
        return questions.stream()
                .sorted(Comparator.comparing(MockInterviewQuestion::getSortNo,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .map(question -> {
                    InterviewSessionState.QuestionItem item = new InterviewSessionState.QuestionItem();
                    item.setId(question.getId());
                    item.setType(question.getQuestionType());
                    // 题库里可能带 "134. " 这类序号，读出来很别扭，展示前去掉
                    item.setContent(stripIndex(question.getQuestionContent()));
                    return item;
                })
                .toList();
    }

    /** 去掉题目前的数字序号，如 "134. "、"12、"、"7) "。 */
    private String stripIndex(String content) {
        return content == null ? "" : content.replaceFirst("^\\s*\\d{1,3}\\s*[.、)）]\\s*", "");
    }

    /** 题目类型 → 阶段。 */
    public String stageOf(String questionType) {
        if (questionType == null) {
            return "TECH";
        }
        return switch (questionType.toUpperCase()) {
            case "SELF_INTRO", "INTRO" -> "INTRO";
            case "PROJECT" -> "PROJECT";
            case "INTERNSHIP", "WORK" -> "INTERNSHIP";
            case "BEHAVIOR", "HR" -> "BEHAVIOR";
            case "CLOSING" -> "CLOSING";
            default -> "TECH";
        };
    }
}
