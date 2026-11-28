package com.job.bootstrap.application.interview.realtime;

/** 功能: 面试 WS 协议常量（前后端必须一致）。 */
public final class InterviewProtocol {

    private InterviewProtocol() {
    }

    // 客户端 -> 服务端
    public static final String C_START = "start";
    public static final String C_AUDIO_START = "audio_start";
    public static final String C_AUDIO_CHUNK = "audio_chunk";
    public static final String C_AUDIO_END = "audio_end";
    public static final String C_TEXT_ANSWER = "text_answer";
    public static final String C_REPEAT = "repeat";
    public static final String C_BARGE_IN = "barge_in";
    public static final String C_FINISH = "finish";

    // 服务端 -> 客户端
    public static final String S_READY = "ready";
    public static final String S_STATE = "state";
    public static final String S_QUESTION = "question";
    public static final String S_ASR = "asr";
    public static final String S_TTS = "tts";
    public static final String S_SCORE_PROGRESS = "score_progress";
    public static final String S_REPORT = "report";
    public static final String S_ERROR = "error";

    public static final String STATE_ASKING = "ASKING";
    public static final String STATE_WAITING = "WAITING";
    public static final String STATE_THINKING = "THINKING";
    public static final String STATE_SCORING = "SCORING";
}
