package com.job.bootstrap.application.interview.realtime;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 功能: 一次面试连接的运行时状态（落库的是 turn 表）。 */
@Data
public class InterviewSessionState {

    private Long userId;
    private Long sessionId;
    private String stage = "INTRO";
    private List<QuestionItem> questions = new ArrayList<>();
    private int index = 0;
    private int followUps = 0;
    private String currentQuestion = "";
    private List<String> asked = new ArrayList<>();
    private boolean finished = false;
    /** 当前轮流式 ASR 会话，可能为空（降级整段识别）。 */
    private StreamingAsrSession asrSession;

    /** 题目条目。 */
    @Data
    public static class QuestionItem {
        private Long id;
        private String type;
        private String content;
    }
}
