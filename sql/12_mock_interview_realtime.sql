-- =============================================================
-- ⚠️ 已废弃（2026-11-30）：该脚本服务于早期的「ASR+TTS+自研编排」方案，
--    对应代码已删除。turn 表与 MOCK_INTERVIEW_INTERVIEWER 提示词当前不再被使用；
--    若已执行过，可保留（无害），无需回滚。
-- =============================================================
-- =============================================================
-- 12_mock_interview_realtime.sql
-- AI 模拟面试（实时语音版）所需的表结构、字段与面试官 Prompt
-- 执行：mysql -h 192.168.10.100 -u root -p job_agent < 12_mock_interview_realtime.sql
-- =============================================================

-- 1. 会话补字段：阶段、轮次、时长
ALTER TABLE mock_interview_session
    ADD COLUMN stage VARCHAR(32) NULL COMMENT 'INTRO/PROJECT/INTERNSHIP/BEHAVIOR/FUNDAMENTAL/CLOSING' AFTER status,
    ADD COLUMN turn_count INT DEFAULT 0 COMMENT '问答轮次' AFTER stage,
    ADD COLUMN duration_sec INT DEFAULT 0 COMMENT '面试时长（秒）' AFTER turn_count;

-- 2. 逐轮对话表（只存过程，不存分数）
CREATE TABLE IF NOT EXISTS mock_interview_turn (
    id BIGINT PRIMARY KEY AUTO_INCREMENT,
    session_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    turn_no INT NOT NULL COMMENT '第几轮，从 1 开始',
    stage VARCHAR(32) NOT NULL COMMENT '本轮所处阶段',
    question_id BIGINT NULL COMMENT '题库题目 ID，追问时为空',
    question_text VARCHAR(1000) NOT NULL COMMENT '面试官本轮说的话',
    answer_text TEXT NULL COMMENT 'ASR 转写结果',
    audio_url VARCHAR(512) NULL COMMENT '用户录音地址（MinIO）',
    answer_ms INT DEFAULT 0 COMMENT '回答耗时（毫秒）',
    created_at DATETIME DEFAULT CURRENT_TIMESTAMP,
    KEY idx_session (session_id, turn_no)
) COMMENT '模拟面试逐轮对话';

-- 3. 面试官 Prompt 模板
INSERT INTO ai_prompt_template
    (prompt_code, scene_code, prompt_name, status, is_deleted, create_time, update_time)
SELECT 'MOCK_INTERVIEW_INTERVIEWER', 'MOCK_INTERVIEW_INTERVIEWER', 'AI 面试官实时追问', 'ACTIVE', 0, NOW(), NOW()
WHERE NOT EXISTS (
    SELECT 1 FROM ai_prompt_template WHERE prompt_code = 'MOCK_INTERVIEW_INTERVIEWER'
);

-- 4. 面试官 Prompt 正文 v1（已发布）
INSERT INTO ai_prompt_version
    (template_id, version_no, title, content, variables_json, status, gray_percent, publish_time, create_time, update_time, is_deleted)
SELECT t.id, 'v1',
       '面试官追问 v1',
       '你是求职者的模拟面试官，风格专业、简洁、不寒暄。\n当前阶段：{{currentStage}}（阶段目标：{{stageGoal}}）\n候选人简历画像：{{resumeProfileJson}}\n本轮候选题目：{{questionText}}\n已问过的问题：{{askedQuestionsJson}}\n候选人刚才的回答：{{lastAnswer}}\n\n请判断下一步动作，并只输出 JSON：\n{"action":"FOLLOW_UP|NEXT_QUESTION|NEXT_STAGE|END",\n "reply":"对候选人说的下一句话（可直接朗读，40 字内）",\n "reason":"内部判断理由，不会展示给候选人"}\n\n规则：\n1. 回答空泛、缺细节、有矛盾时优先 FOLLOW_UP，且同一题最多追问 2 次；\n2. 回答完整则 NEXT_QUESTION；本阶段题目问完则 NEXT_STAGE；\n3. 不要重复已问过的问题；\n4. reply 只能有一句话，不要一次问多个问题；\n5. 不要给分数、不要点评（点评在结束后统一生成）。',
       '["currentStage","stageGoal","resumeProfileJson","questionText","askedQuestionsJson","lastAnswer"]',
       'PUBLISHED', 100, NOW(), NOW(), NOW(), 0
FROM ai_prompt_template t
WHERE t.prompt_code = 'MOCK_INTERVIEW_INTERVIEWER'
  AND NOT EXISTS (
      SELECT 1 FROM ai_prompt_version v WHERE v.template_id = t.id
  );

-- 5. 校验
SELECT t.prompt_code, t.status, v.version_no, v.status AS version_status
FROM ai_prompt_template t
LEFT JOIN ai_prompt_version v ON v.template_id = t.id
WHERE t.prompt_code = 'MOCK_INTERVIEW_INTERVIEWER';
