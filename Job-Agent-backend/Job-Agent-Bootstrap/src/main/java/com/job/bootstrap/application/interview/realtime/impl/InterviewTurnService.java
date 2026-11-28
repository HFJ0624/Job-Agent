package com.job.bootstrap.application.interview.realtime.impl;

import com.job.bootstrap.application.interview.realtime.InterviewSessionState;
import com.job.bootstrap.infrastructure.persistence.interview.mapper.MockInterviewTurnMapper;
import com.job.common.entity.interview.MockInterviewTurn;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 作者:hfj
 * 功能:记录每一轮"面试官问 + 用户答"，供结束后批量评分。
 * 日期: 2026/11/28 15:49
 */
@Service
@RequiredArgsConstructor
public class InterviewTurnService {

    private final MockInterviewTurnMapper turnMapper;

    /**
     * 追加一轮问答。
     *
     * @param state       当前会话状态
     * @param question    面试官这一轮说的话
     * @param answer      ASR 文本（可为空，表示用户没答上来）
     * @param audioUrl   录音地址（可为空）
     * @param answerMs   回答耗时
     */
    public void append(InterviewSessionState state, String question, String answer,
                       String audioUrl, int answerMs) {
        int turnNo = state.getAsked().size() + 1;
        state.getAsked().add(question);

        MockInterviewTurn turn = new MockInterviewTurn();
        turn.setSessionId(state.getSessionId());
        turn.setUserId(state.getUserId());
        turn.setTurnNo(turnNo);
        turn.setStage(state.getStage());
        turn.setQuestionText(question);
        turn.setAnswerText(answer);
        turn.setAudioUrl(audioUrl);
        turn.setAnswerMs(answerMs);
        turnMapper.insert(turn);
    }
}
