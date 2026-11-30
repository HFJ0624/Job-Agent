> ⚠️ **本文档已被取代（2026-11-30）**：文中的「流式 ASR + TTS + 自研编排」方案及对应代码已删除。
> 当前实现是**火山端到端实时语音大模型**方案，见 [`MOCK_INTERVIEW_VOICE.md`](./MOCK_INTERVIEW_VOICE.md)。
> 下文仅作为历史设计记录保留。

# AI 模拟面试 · 实时语音对话（方案 B）完整实现

> 目标：面试官主动读题 → 等用户说话 → 实时转写 → LLM 决定追问或下一题 → 全部答完后统一评分。
>
> 本文件是**后端完整代码**（带注释）。请按"文件清单"逐个新建，代码可直接粘贴。
> 前端代码已生成在 `Job-Agent-Frontend/apps/user/src`，见第 12 节。

---

## 0. 文件清单（按顺序创建）

| # | 文件 | 作用 |
|---|---|---|
| 1 | `sql/12_mock_interview_realtime.sql` | 建 turn 表、session 加字段、面试官 Prompt 种子 |
| 2 | `application-dev.yml`（追加） | ASR/TTS/实时面试配置 |
| 3 | `application/interview/realtime/InterviewRealtimeProperties.java` | 配置映射 |
| 4 | `application/interview/realtime/InterviewProtocol.java` | WS 消息类型与常量 |
| 5 | `application/interview/realtime/InterviewSessionState.java` | 单次面试的内存态 |
| 6 | `application/interview/realtime/InterviewQuestionPlanner.java` | 装载题目（题库 + RAG 补充） |
| 7 | `application/interview/realtime/InterviewTurnService.java` | 落库每轮问答 |
| 8 | `application/interview/realtime/VolcanoTtsClient.java` | 火山 TTS HTTP 客户端 |
| 9 | `application/interview/realtime/InterviewOrchestrator.java` | 状态机 + 追问决策 |
| 10 | `application/interview/realtime/InterviewWsHandler.java` | WS 连接与消息分发 |
| 11 | `config/WebSocketConfig.java` | 注册 `/ws/interview` |
| 12 | `api/front/interview/InterviewRealtimeController.java` | 开始/结束/查报告 |
| 13 | `entity/interview/MockInterviewTurn.java` + `mapper` | 轮次表 |
| 14 | `dto/interview/InterviewRealtimeStartDTO.java` | 启动参数 |
| 15 | 单测 3 个 | 状态机 / TTS 分句 / 批量评分 |

> 包名以现有结构为准：`com.job.bootstrap.application.interview.realtime`。

---

## 1. SQL

```sql
-- 12_mock_interview_realtime.sql

-- 1.1 会话补字段：当前阶段、轮次、时长
ALTER TABLE mock_interview_session
    ADD COLUMN stage VARCHAR(32) NULL COMMENT 'INTRO/PROJECT/INTERNSHIP/FUNDAMENTAL/CLOSING' AFTER status,
    ADD COLUMN turn_count INT DEFAULT 0 COMMENT '问答轮次' AFTER stage,
    ADD COLUMN duration_sec INT DEFAULT 0 COMMENT '面试时长（秒）' AFTER turn_count;

-- 1.2 轮次表：只存"对话过程"，不存分数（评分在结束后批量做）
CREATE TABLE IF NOT EXISTS mock_interview_turn (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    session_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    turn_no INT NOT NULL COMMENT '第几轮，从 1 开始',
    stage VARCHAR(32) NOT NULL COMMENT '本轮所处阶段',
    question_id BIGINT NULL COMMENT '关联题库题目 ID，追问时为空',
    question_text VARCHAR(1000) NOT NULL COMMENT '面试官本轮说的话',
    answer_text TEXT NULL COMMENT 'ASR 转写结果',
    audio_url VARCHAR(512) NULL COMMENT '用户录音（MinIO），可为空',
    answer_ms INT DEFAULT 0 COMMENT '回答耗时',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    KEY idx_session (session_id, turn_no)
) COMMENT '模拟面试逐轮对话';

-- 1.3 面试官 Prompt（新增场景，供实时追问使用）
INSERT INTO ai_prompt_template (prompt_code, scene_code, prompt_name, status, is_deleted, create_time, update_time)
SELECT 'MOCK_INTERVIEW_INTERVIEWER', 'MOCK_INTERVIEW_INTERVIEWER', 'AI 面试官实时追问', 'ACTIVE', 0, NOW(), NOW()
WHERE NOT EXISTS (SELECT 1 FROM ai_prompt_template WHERE prompt_code = 'MOCK_INTERVIEW_INTERVIEWER');
```

Prompt 正文（在 Prompt 管理页新建 v1 并发布，正文如下）：

```
你是求职者的模拟面试官，风格专业、简洁、不寒暄。
当前阶段：{{currentStage}}（阶段目标：{{stageGoal}}）
候选人简历画像：{{resumeProfileJson}}
本轮候选题目：{{questionText}}
已问过的问题：{{askedQuestionsJson}}
候选人刚才的回答：{{lastAnswer}}

请判断下一步动作，并只输出 JSON：
{"action":"FOLLOW_UP|NEXT_QUESTION|NEXT_STAGE|END",
 "reply":"对候选人说的下一句话（可直接朗读，40 字内）",
 "reason":"内部判断理由，不会展示给候选人"}

规则：
1. 回答空泛、缺细节、有矛盾时优先 FOLLOW_UP，且同一题最多追问 2 次；
2. 回答完整则 NEXT_QUESTION；本阶段题目问完则 NEXT_STAGE；
3. 不要重复已问过的问题；
4. reply 只能有一句话，不要一次问多个问题；
5. 不要给分数、不要点评（点评在结束后统一生成）。
```

---

## 2. 配置（`application-dev.yml` 追加）

```yaml
job:
  interview:
    realtime:
      enabled: true
      # 单题回答上限，超时自动进入下一题
      max-answer-seconds: 180
      # 静音多久判定"说完了"（前端也用这个值）
      silence-ms: 1200
      # 同一题最多追问次数
      max-follow-ups: 2
      # 批量评分并发度
      scoring-concurrency: 3
      # 面试官音色（火山）
      tts-voice-type: BV700_streaming
  tts:
    volcengine:
      enabled: true
      endpoint: https://openspeech.bytedance.com/api/v1/tts
      app-id: ${VOLC_TTS_APP_ID:}
      token: ${VOLC_TTS_TOKEN:}
      cluster: volcano_tts
```

> ASR 复用现有 `job.asr.volcengine.*`，不需要新配置。

---

## 3. 配置映射类

```java
package com.job.bootstrap.application.interview.realtime;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 功能: 实时模拟面试配置。
 */
@Data
@ConfigurationProperties(prefix = "job.interview.realtime")
public class InterviewRealtimeProperties {

    /** 总开关：关闭后 WS 直接拒绝连接。 */
    private boolean enabled = false;

    /** 单题回答上限（秒），超时由前端自动提交。 */
    private int maxAnswerSeconds = 180;

    /** 静音判定（毫秒），前端 VAD 使用。 */
    private int silenceMs = 1200;

    /** 同一题最多追问次数，防止死循环。 */
    private int maxFollowUps = 2;

    /** 批量评分并发度。 */
    private int scoringConcurrency = 3;

    /** 火山 TTS 音色。 */
    private String ttsVoiceType = "BV700_streaming";
}
```

```java
package com.job.bootstrap.application.interview.realtime;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 功能: 火山 TTS 配置（HTTP 版）。
 */
@Data
@ConfigurationProperties(prefix = "job.tts.volcengine")
public class VolcanoTtsProperties {

    private boolean enabled = false;
    private String endpoint = "https://openspeech.bytedance.com/api/v1/tts";
    private String appId;
    private String token;
    private String cluster = "volcano_tts";
    private String voiceType = "BV700_streaming";
}
```

---

## 4. WS 协议常量

```java
package com.job.bootstrap.application.interview.realtime;

/**
 * 功能: 面试 WS 协议。前后端各字段必须一致。
 *
 * <p>客户端 → 服务端：
 * <ul>
 *   <li>{"type":"start"} 开始面试</li>
 *   <li>{"type":"audio_end","audio":"base64","mime":"audio/webm","ms":3200} 一段回答结束</li>
 *   <li>{"type":"text_answer","text":"..."} 文字作答（降级）</li>
 *   <li>{"type":"repeat"} 再读一遍当前题目</li>
 *   <li>{"type":"barge_in"} 打断朗读</li>
 *   <li>{"type":"finish"} 提前结束并评分</li>
 * </ul>
 *
 * <p>服务端 → 客户端：
 * <ul>
 *   <li>{"type":"ready","sessionId":1}</li>
 *   <li>{"type":"state","state":"ASKING|WAITING|THINKING|SCORING"}</li>
 *   <li>{"type":"question","stage":"INTRO","text":"...","index":1,"total":8}</li>
 *   <li>{"type":"asr","text":"...","final":true}</li>
 *   <li>{"type":"tts","seq":1,"audio":"base64","final":false}</li>
 *   <li>{"type":"score_progress","done":3,"total":8}</li>
 *   <li>{"type":"report","report":{...}}</li>
 *   <li>{"type":"error","message":"..."}</li>
 * </ul>
 */
public final class InterviewProtocol {

    private InterviewProtocol() {
    }

    // client -> server
    public static final String C_START = "start";
    public static final String C_AUDIO_END = "audio_end";
    public static final String C_TEXT_ANSWER = "text_answer";
    public static final String C_REPEAT = "repeat";
    public static final String C_BARGE_IN = "barge_in";
    public static final String C_FINISH = "finish";

    // server -> client
    public static final String S_READY = "ready";
    public static final String S_STATE = "state";
    public static final String S_QUESTION = "question";
    public static final String S_ASR = "asr";
    public static final String S_TTS = "tts";
    public static final String S_SCORE_PROGRESS = "score_progress";
    public static final String S_REPORT = "report";
    public static final String S_ERROR = "error";

    // 状态
    public static final String STATE_ASKING = "ASKING";
    public static final String STATE_WAITING = "WAITING";
    public static final String STATE_THINKING = "THINKING";
    public static final String STATE_SCORING = "SCORING";
}
```

---

## 5. 单次面试的内存态

```java
package com.job.bootstrap.application.interview.realtime;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 功能: 一次面试连接的运行时状态（不落库，落库的是 turn 表）。
 */
@Data
public class InterviewSessionState {

    private Long userId;
    private Long sessionId;
    /** 阶段：INTRO/PROJECT/INTERNSHIP/FUNDAMENTAL/CLOSING。 */
    private String stage = "INTRO";
    /** 题目列表（按 sortNo 排序）。 */
    private List<QuestionItem> questions = new ArrayList<>();
    /** 当前题目下标。 */
    private int index = 0;
    /** 当前题已追问次数。 */
    private int followUps = 0;
    /** 当前题目文本（追问时会被替换为追问句）。 */
    private String currentQuestion;
    /** 已问过的问题（用于 Prompt 去重）。 */
    private List<String> asked = new ArrayList<>();
    /** 是否已结束，防止重复评分。 */
    private boolean finished = false;

    /** 题目条目：只保留编排需要的字段。 */
    @Data
    public static class QuestionItem {
        private Long id;
        private String type;
        private String content;
        private String standardAnswer;
    }
}
```

---

## 6. 题目装载（题库 + 阶段映射）

```java
package com.job.bootstrap.application.interview.realtime;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.job.bootstrap.infrastructure.persistence.interview.mapper.MockInterviewQuestionMapper;
import com.job.common.entity.interview.MockInterviewQuestion;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;

/**
 * 功能: 把会话已有的题目装载成编排器可用的列表，并映射到面试阶段。
 *
 * <p>题目本身由现有 startAiInterview 生成（含题库 + 简历维度），
 * 这里不重复造题，只做"阶段归类"和排序；后续如果要用 RAG 动态补题，
 * 在 {@link #supplementByRag} 里接 RagRetrievalService 即可。</p>
 */
@Component
@RequiredArgsConstructor
public class InterviewQuestionPlanner {

    private final MockInterviewQuestionMapper questionMapper;

    /**
     * 装载某场面试的全部题目。
     */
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
                    item.setContent(question.getQuestionContent());
                    item.setStandardAnswer(question.getStandardAnswer());
                    return item;
                })
                .toList();
    }

    /**
     * 题目类型 → 面试阶段。
     *
     * <p>常见类型：SELF_INTRO/PROJECT/INTERNSHIP/TECH/BEHAVIOR/CLOSING，
     * 识别不了统一归 TECH，避免编排器无阶段可用。</p>
     */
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
```

> 说明：现有 `MockInterviewQuestionMapper` 已存在；若字段名不同（`questionType/questionContent/sortNo`），以实体为准调整。
> RAG 动态补题属于增强项，先不接，避免一次改动过大。

---

## 7. 轮次落库

```java
package com.job.bootstrap.application.interview.realtime;

import com.job.bootstrap.infrastructure.persistence.interview.mapper.MockInterviewTurnMapper;
import com.job.common.entity.interview.MockInterviewTurn;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * 功能: 记录每一轮"面试官问 + 用户答"，供结束后批量评分。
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
```

实体与 Mapper：

```java
package com.job.common.entity.interview;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 功能: 模拟面试逐轮对话（只存过程，不存分数）。 */
@Data
@TableName("mock_interview_turn")
public class MockInterviewTurn {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long sessionId;
    private Long userId;
    private Integer turnNo;
    private String stage;
    private Long questionId;
    private String questionText;
    private String answerText;
    private String audioUrl;
    private Integer answerMs;
    private Date createdAt;
}
```

```java
package com.job.bootstrap.infrastructure.persistence.interview.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.job.common.entity.interview.MockInterviewTurn;
import org.apache.ibatis.annotations.Mapper;

/** 功能: 面试轮次 Mapper。 */
@Mapper
public interface MockInterviewTurnMapper extends BaseMapper<MockInterviewTurn> {
}
```

---

## 8. 火山 TTS 客户端（HTTP v1）

```java
package com.job.bootstrap.application.interview.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 功能: 火山引擎 TTS（HTTP v1），返回 base64 音频。
 *
 * <p>为什么用 HTTP 而不是 WS：HTTP 一问一答、实现简单；分句调用即可实现"边合成边播放"。
 * 若要更低延迟，后续可换成流式 TTS 协议，调用方接口不变。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class VolcanoTtsClient {

    private final VolcanoTtsProperties properties;
    private final ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    /**
     * 合成一句话。
     *
     * @param text 待朗读文本（建议 ≤ 120 字，长文本先分句）
     * @return base64 音频；失败返回 null（调用方降级为纯文字）
     */
    public String synthesize(String text) {
        if (!properties.isEnabled() || text == null || text.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> app = Map.of(
                    "appid", properties.getAppId(),
                    "token", properties.getToken(),
                    "cluster", properties.getCluster());
            Map<String, Object> user = Map.of("uid", "job-agent");
            Map<String, Object> audio = new LinkedHashMap<>();
            audio.put("voice_type", properties.getVoiceType());
            audio.put("encoding", "mp3");
            audio.put("speed_ratio", 1.0);
            Map<String, Object> request = new LinkedHashMap<>();
            request.put("reqid", UUID.randomUUID().toString());
            request.put("text", text);
            request.put("operation", "query");

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("app", app);
            body.put("user", user);
            body.put("audio", audio);
            body.put("request", request);

            HttpRequest httpRequest = HttpRequest.newBuilder(URI.create(properties.getEndpoint()))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    // 火山要求 Authorization: Bearer;{token}（分号是协议要求）
                    .header("Authorization", "Bearer;" + properties.getToken())
                    .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                    .build();

            HttpResponse<String> response = httpClient.send(httpRequest,
                    HttpResponse.BodyHandlers.ofString());
            JsonNode json = objectMapper.readTree(response.body());
            if (json.path("code").asInt(-1) != 3000) {
                log.warn("TTS 合成失败 code={} message={}", json.path("code").asInt(),
                        json.path("message").asText());
                return null;
            }
            return json.path("data").asText(null);
        } catch (Exception exception) {
            log.warn("TTS 调用异常，降级为纯文字：{}", exception.getMessage());
            return null;
        }
    }
}
```

---

## 9. 编排器（状态机 + LLM 追问）

```java
package com.job.bootstrap.application.interview.realtime;

import com.job.agent.model.gateway.AiModelGatewayService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 功能: 面试官编排器。
 *
 * <p>职责边界：决定"问什么、追问还是下一题、什么时候结束"；
 * 不做评分（评分在 {@link InterviewBatchScoringService}）。</p>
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

    /**
     * 开始面试：装载题目并返回第一题。
     */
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

    /**
     * 处理一轮回答，返回下一句要说的话。
     *
     * @param answer 用户回答（ASR 文本）
     */
    public String onAnswer(InterviewSessionState state, String answer) {
        String current = state.getCurrentQuestion();
        turnService.append(state, current, answer, null, 0);

        String action = decide(state, answer);
        switch (action) {
            case "FOLLOW_UP" -> {
                state.setFollowUps(state.getFollowUps() + 1);
                state.setCurrentQuestion(buildFollowUp(state, answer));
            }
            case "NEXT_STAGE" -> {
                advanceTo(state, state.getIndex() + 1);
                // 阶段切换由题目类型自然决定，这里只做下标推进
            }
            case "END" -> {
                state.setFinished(true);
                state.setCurrentQuestion("今天的面试就到这里。正在为你生成评估报告，请稍等。");
            }
            default -> advanceTo(state, state.getIndex() + 1);
        }
        return state.getCurrentQuestion();
    }

    /** 进入下一题；越界则结束。 */
    private void advanceTo(InterviewSessionState state, int nextIndex) {
        if (nextIndex >= state.getQuestions().size()) {
            state.setFinished(true);
            state.setCurrentQuestion("今天的面试就到这里。正在为你生成评估报告，请稍等。");
            return;
        }
        state.setIndex(nextIndex);
        state.setFollowUps(0);
        InterviewSessionState.QuestionItem item = state.getQuestions().get(nextIndex);
        state.setStage(planner.stageOf(item.getType()));
        state.setCurrentQuestion(item.getContent());
    }

    /** 让模型判断下一步动作；异常时退化为"下一题"。 */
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
            variables.put("lastAnswer", answer == null ? "" : answer);
            String response = gateway.chat(SCENE_INTERVIEWER, variables, answer, state.getUserId(),
                    "interview-" + state.getSessionId() + "-" + state.getIndex());
            JsonNode json = objectMapper.readTree(stripFence(response));
            String action = json.path("action").asText("NEXT_QUESTION");
            String reply = json.path("reply").asText("");
            if (StringUtils.hasText(reply) && "FOLLOW_UP".equals(action)) {
                state.setCurrentQuestion(reply);
            }
            return action;
        } catch (Exception exception) {
            log.warn("面试官决策失败，退化为下一题：{}", exception.getMessage());
            return state.getIndex() + 1 >= state.getQuestions().size() ? "END" : "NEXT_QUESTION";
        }
    }

    /** 追问兜底句：模型没给 reply 时用它。 */
    private String buildFollowUp(InterviewSessionState state, String answer) {
        if (StringUtils.hasText(state.getCurrentQuestion())) {
            return state.getCurrentQuestion();
        }
        return "能再具体一点吗？比如你负责的部分和最终结果。";
    }

    /** 阶段目标，给 Prompt 用。 */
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

    /** 去掉模型可能带的 ```json 包裹。 */
    private String stripFence(String text) {
        if (text == null) {
            return "{}";
        }
        return text.replace("```json", "").replace("```", "").trim();
    }
}
```

---

## 10. 批量评分（全部答完后统一打分）

```java
package com.job.bootstrap.application.interview.realtime;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.job.agent.model.gateway.AiModelGatewayService;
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
```

---

## 11. WS 处理器 + 注册 + REST 入口

```java
package com.job.bootstrap.application.interview.realtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.job.bootstrap.application.user.service.SpeechRecognitionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 功能: 面试 WS 入口。
 *
 * <p>连接参数：/ws/interview?token=xxx&sessionId=1
 * 连接建立时校验 token 与 session 归属，后续消息都复用这个身份。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InterviewWsHandler extends TextWebSocketHandler {

    private final InterviewOrchestrator orchestrator;
    private final SpeechRecognitionService speechRecognitionService;
    private final VolcanoTtsClient ttsClient;
    private final InterviewBatchScoringService scoringService;
    private final InterviewRealtimeProperties properties;
    private final ObjectMapper objectMapper;

    /** 每个连接一个状态，断线即释放；会话数据在库里可续。 */
    private final Map<String, InterviewSessionState> states = new ConcurrentHashMap<>();

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        Long userId = (Long) session.getAttributes().get("userId");
        Long sessionId = (Long) session.getAttributes().get("sessionId");
        InterviewSessionState state = new InterviewSessionState();
        state.setUserId(userId);
        state.setSessionId(sessionId);
        states.put(session.getId(), state);
        send(session, Map.of("type", InterviewProtocol.S_READY, "sessionId", sessionId));
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        InterviewSessionState state = states.get(session.getId());
        if (state == null) {
            return;
        }
        JsonNode node = objectMapper.readTree(message.getPayload());
        String type = node.path("type").asText();
        switch (type) {
            case InterviewProtocol.C_START -> onStart(session, state);
            case InterviewProtocol.C_AUDIO_END -> onAudio(session, state, node);
            case InterviewProtocol.C_TEXT_ANSWER -> onAnswer(session, state, node.path("text").asText(""));
            case InterviewProtocol.C_REPEAT -> speak(session, state.getCurrentQuestion());
            case InterviewProtocol.C_BARGE_IN -> sendState(session, InterviewProtocol.STATE_WAITING);
            case InterviewProtocol.C_FINISH -> onFinish(session, state);
            default -> { }
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        states.remove(session.getId());
    }

    /** 开始：装载题目并朗读第一题。 */
    private void onStart(WebSocketSession session, InterviewSessionState state) throws Exception {
        InterviewSessionState started = orchestrator.start(state.getUserId(), state.getSessionId());
        state.setQuestions(started.getQuestions());
        state.setStage(started.getStage());
        state.setCurrentQuestion(started.getCurrentQuestion());
        state.setIndex(started.getIndex());
        state.setFinished(started.isFinished());

        sendQuestion(session, state);
        speak(session, state.getCurrentQuestion());
    }

    /** 一段录音结束：ASR → 编排 → 下一句。 */
    private void onAudio(WebSocketSession session, InterviewSessionState state, JsonNode node) throws Exception {
        String base64 = node.path("audio").asText("");
        String mime = node.path("mime").asText("audio/webm");
        if (base64.isBlank()) {
            sendState(session, InterviewProtocol.STATE_WAITING);
            return;
        }
        sendState(session, InterviewProtocol.STATE_THINKING);
        SpeechRecognitionService.SpeechRecognitionResult result =
                speechRecognitionService.recognize(Base64.getDecoder().decode(base64), mime, "answer.webm");
        String text = result.success() ? result.text() : "";
        send(session, Map.of("type", InterviewProtocol.S_ASR, "text", text, "final", true));
        onAnswer(session, state, text);
    }

    /** 文本回答（ASR 失败时的降级路径）。 */
    private void onAnswer(WebSocketSession session, InterviewSessionState state, String answer) throws Exception {
        String next = orchestrator.onAnswer(state, answer);
        if (state.isFinished()) {
            onFinish(session, state);
            return;
        }
        sendQuestion(session, state);
        speak(session, next);
    }

    /** 结束：批量评分并推送报告。 */
    private void onFinish(WebSocketSession session, InterviewSessionState state) throws Exception {
        if (state.isFinished() && state.getAsked().isEmpty()) {
            return;
        }
        sendState(session, InterviewProtocol.STATE_SCORING);
        InterviewBatchScoringService.Summary summary = scoringService.score(
                state.getSessionId(), state.getUserId(),
                (done, total) -> {
                    try {
                        send(session, Map.of("type", InterviewProtocol.S_SCORE_PROGRESS,
                                "done", done, "total", total));
                    } catch (Exception ignored) {
                        // 客户端可能已断开，评分继续
                    }
                });
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("average", summary.average);
        report.put("overall", summary.overall);
        report.put("best", summary.best);
        report.put("worst", summary.worst);
        report.put("items", summary.items);
        send(session, Map.of("type", InterviewProtocol.S_REPORT, "report", report));
        state.setFinished(true);
    }

    /** 推送题目元信息。 */
    private void sendQuestion(WebSocketSession session, InterviewSessionState state) throws Exception {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", InterviewProtocol.S_QUESTION);
        payload.put("stage", state.getStage());
        payload.put("text", state.getCurrentQuestion());
        payload.put("index", state.getIndex() + 1);
        payload.put("total", state.getQuestions().size());
        send(session, payload);
        sendState(session, InterviewProtocol.STATE_ASKING);
    }

    /** 朗读 + 推送音频分片（按句切，降低首包延迟）。 */
    private void speak(WebSocketSession session, String text) throws Exception {
        sendState(session, InterviewProtocol.STATE_WAITING);
        if (text == null || text.isBlank()) {
            return;
        }
        String[] sentences = text.split("(?<=[。！？；!?;])");
        int seq = 0;
        for (String sentence : sentences) {
            if (sentence.isBlank()) {
                continue;
            }
            String audio = ttsClient.synthesize(sentence.trim());
            if (audio == null) {
                continue;
            }
            send(session, Map.of("type", InterviewProtocol.S_TTS, "seq", ++seq,
                    "audio", audio, "final", false));
        }
        send(session, Map.of("type", InterviewProtocol.S_TTS, "seq", seq + 1, "audio", "", "final", true));
    }

    private void sendState(WebSocketSession session, String state) throws Exception {
        send(session, Map.of("type", InterviewProtocol.S_STATE, "state", state));
    }

    private void send(WebSocketSession session, Map<String, Object> payload) throws Exception {
        if (session.isOpen()) {
            session.sendMessage(new TextMessage(objectMapper.writeValueAsString(payload)));
        }
    }
}
```

```java
package com.job.bootstrap.config;

import com.job.bootstrap.application.interview.realtime.InterviewRealtimeProperties;
import com.job.bootstrap.application.interview.realtime.InterviewWsHandler;
import com.job.bootstrap.application.interview.realtime.VolcanoTtsProperties;
import com.job.bootstrap.application.interview.realtime.InterviewWsHandshakeInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

/**
 * 功能: 注册面试 WebSocket。
 */
@Configuration
@EnableWebSocket
@RequiredArgsConstructor
@EnableConfigurationProperties({InterviewRealtimeProperties.class, VolcanoTtsProperties.class})
public class WebSocketConfig implements WebSocketConfigurer {

    private final InterviewWsHandler interviewWsHandler;
    private final InterviewWsHandshakeInterceptor handshakeInterceptor;

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(interviewWsHandler, "/ws/interview")
                .addInterceptors(handshakeInterceptor)
                .setAllowedOriginPatterns("*");
    }
}
```

握手拦截器（鉴权 + 归属校验）：

```java
package com.job.bootstrap.application.interview.realtime;

import cn.dev33.satoken.stp.StpUtil;
import com.job.bootstrap.application.interview.service.MockInterviewService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.Map;

/**
 * 功能: WS 握手鉴权。
 *
 * <p>浏览器 WS 不能自定义 Header，token 只能放 query：
 * /ws/interview?token=xxx&sessionId=1</p>
 */
@Component
@RequiredArgsConstructor
public class InterviewWsHandshakeInterceptor implements HandshakeInterceptor {

    private final MockInterviewService mockInterviewService;

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        var params = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams();
        String token = params.getFirst("token");
        String sessionIdText = params.getFirst("sessionId");
        if (token == null || sessionIdText == null) {
            return false;
        }
        Object loginId = StpUtil.getLoginIdByToken(token);
        if (loginId == null) {
            return false;
        }
        Long userId = Long.valueOf(String.valueOf(loginId));
        Long sessionId = Long.valueOf(sessionIdText);
        // 归属校验：不属于当前用户直接拒绝
        mockInterviewService.getSessionDetail(userId, sessionId);
        attributes.put("userId", userId);
        attributes.put("sessionId", sessionId);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }
}
```

REST 入口（开始会话 + 结束兜底）：

```java
package com.job.bootstrap.api.front.interview;

import com.job.bootstrap.application.interview.realtime.InterviewRealtimeProperties;
import com.job.bootstrap.application.interview.service.MockInterviewService;
import com.job.common.dto.interview.AiInterviewStartDTO;
import com.job.common.entity.base.Result;
import com.job.common.entity.base.ResultCodeEnum;
import com.job.common.vo.interview.MockInterviewSessionVO;
import cn.dev33.satoken.stp.StpUtil;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 功能: 实时模拟面试 REST 入口（WS 只负责对话，建会话仍走 REST）。
 */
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
        MockInterviewSessionVO session = mockInterviewService.startAiInterview(userId, dto);
        return Result.build(session, ResultCodeEnum.SUCCESS);
    }

    /** 返回前端建立 WS 所需的参数。 */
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
    @lombok.Data
    public static class RealtimeInfo {
        private Long sessionId;
        private String path;
        private String token;
        private int silenceMs;
        private int maxAnswerSeconds;
    }
}
```

---

## 12. 前端（已在仓库生成）

| 文件 | 说明 |
|---|---|
| `apps/user/src/api/interviewRealtime.ts` | 开始面试、获取 WS 参数 |
| `apps/user/src/composables/useInterviewSocket.ts` | WS 连接、录音、VAD、TTS 播放队列、打断 |
| `apps/user/src/pages/AiInterviewRealtime.vue` | 页面：简历选择、开始、字幕、麦克风、进度、报告 |
| `apps/user/src/main.ts` | 新增路由 `/ai-interview-realtime` |
| `apps/user/vite.config.ts` | 新增 `/ws` 代理（`ws: true`） |

页面功能：

- 顶部：阶段进度（自我介绍 → 项目 → 实习 → 八股 → 收尾）；
- 中部：当前问题（大字）+ 实时字幕；
- 底部：麦克风按钮（点击开始/结束一段回答）、"答完了"、重听题目；
- 结束：右侧抽屉展示报告（均分、逐题点评）。

---

## 13. 联调步骤

```bash
# 1. 执行 SQL
mysql -h 192.168.10.100 -u root -p job_agent < sql/12_mock_interview_realtime.sql

# 2. 配环境变量
VOLC_TTS_APP_ID=xxx VOLC_TTS_TOKEN=yyy

# 3. 启动后端（确认 ASR/TTS 都 enabled）
mvn -pl Job-Agent-Bootstrap -am clean package -DskipTests
java -jar Job-Agent-Bootstrap/target/Job-Agent-Bootstrap-1.0-SNAPSHOT.jar

# 4. 前端
cd Job-Agent-Frontend/apps/user && npm run dev
```

验收清单：

- [ ] 进入页面能选简历、点开始；
- [ ] 面试官朗读第一题，读完进入"等待回答"；
- [ ] 说话时出字幕，停顿 1.2s 自动结束本轮；
- [ ] 追问不超过 2 次，然后进入下一题；
- [ ] 点"结束面试"后进度条推进，最终出报告；
- [ ] TTS 失败时仍能用文字继续（降级）；
- [ ] 刷新页面后，历史会话仍能在"模拟面试记录"里看到（turn 已落库）。

---

## 14. 风险与已知限制

| 风险 | 说明 / 对策 |
|---|---|
| ASR 是整段识别 | 不是流式，首字延迟约 0.5–1.5s；接口已隔离在 `SpeechRecognitionService`，以后可换流式实现 |
| TTS 按句调用 | 每句一次 HTTP，长回答会有多次请求；句子一般 ≤ 40 字，延迟可接受 |
| 打断 | 当前是"停止播放 + 丢弃后续 TTS 分片"，LLM 生成无法真正取消（阻塞调用）；要真取消需换流式生成 |
| 评分依赖 Prompt 变量 | `MOCK_INTERVIEW_ANSWER_EVALUATE` 的变量名必须与现有模板一致（question/userAnswer/jsonFormat） |
| 会话续跑 | WS 断开后状态丢失，只能重新开始；turn 数据保留，可用于补评分 |
| 成本 | 每题一次评分 + 每轮一次追问决策；10 题约 12–15 次模型调用 |
```
