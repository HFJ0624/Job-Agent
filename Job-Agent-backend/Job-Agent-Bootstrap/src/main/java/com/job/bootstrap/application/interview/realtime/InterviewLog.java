package com.job.bootstrap.application.interview.realtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * 功能: 面试链路的结构化日志。
 *
 * <p>统一格式：[interview] session=xx event=xx key=value ...
 * 排查时按 session 过滤即可还原整场面试，不用在几万行日志里翻。</p>
 */
public final class InterviewLog {

    private static final Logger log = LoggerFactory.getLogger("INTERVIEW");
    public static final String SESSION_KEY = "interviewSessionId";

    private InterviewLog() {
    }

    /** 正常事件。 */
    public static void event(Long sessionId, String event, Object... kv) {
        withSession(sessionId, () -> log.info("[interview] event={} {}", event, pairs(kv)));
    }

    /** 需要关注但不阻断：TTS 失败、ASR 超时等。 */
    public static void warn(Long sessionId, String event, Object... kv) {
        withSession(sessionId, () -> log.warn("[interview] event={} {}", event, pairs(kv)));
    }

    /** 异常：必须带堆栈。 */
    public static void error(Long sessionId, String event, Throwable error, Object... kv) {
        withSession(sessionId, () -> log.error("[interview] event={} {}", event, pairs(kv), error));
    }

    private static String pairs(Object... kv) {
        if (kv == null || kv.length == 0) {
            return "";
        }
        StringBuilder builder = new StringBuilder();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            builder.append(kv[i]).append('=').append(kv[i + 1]).append(' ');
        }
        return builder.toString().trim();
    }

    private static void withSession(Long sessionId, Runnable action) {
        String previous = MDC.get(SESSION_KEY);
        if (sessionId != null) {
            MDC.put(SESSION_KEY, String.valueOf(sessionId));
        }
        try {
            action.run();
        } finally {
            if (previous == null) {
                MDC.remove(SESSION_KEY);
            } else {
                MDC.put(SESSION_KEY, previous);
            }
        }
    }
}
