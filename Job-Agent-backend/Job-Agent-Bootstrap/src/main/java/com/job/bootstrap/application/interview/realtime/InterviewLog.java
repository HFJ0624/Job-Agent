package com.job.bootstrap.application.interview.realtime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** 功能: 面试链路结构化日志（写入 logs/interview.log）。 */
public final class InterviewLog {

    private static final Logger log = LoggerFactory.getLogger("INTERVIEW");
    public static final String SESSION_KEY = "interviewSessionId";

    private InterviewLog() {
    }

    public static void event(Long sessionId, String event, Object... kv) {
        withSession(sessionId, () -> log.info("[interview] event={} {}", event, pairs(kv)));
    }

    public static void warn(Long sessionId, String event, Object... kv) {
        withSession(sessionId, () -> log.warn("[interview] event={} {}", event, pairs(kv)));
    }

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
