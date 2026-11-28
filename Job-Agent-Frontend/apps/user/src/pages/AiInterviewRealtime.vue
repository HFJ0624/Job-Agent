<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { ElMessage } from "element-plus";
import { listResumes } from "../api/resume";
import { pageFrontPositions } from "../api/job";
import { startRealtimeInterview } from "../api/interviewRealtime";
import { useInterviewSocket } from "../composables/useInterviewSocket";
import InterviewAvatar from "../components/InterviewAvatar.vue";
import type { PositionInfo, ResumeInfo } from "../api/types";

/**
 * 功能: AI 模拟面试（实时语音版）。
 *
 * 交互流程：选简历 → 开始 → 面试官朗读题目 → 点麦克风回答 → 自动断句提交
 * → 面试官追问或下一题 → 结束后面试官统一评分并出报告。
 */

const resumes = ref<ResumeInfo[]>([]);
const resumeId = ref<string>("");
const jobs = ref<PositionInfo[]>([]);
const jobId = ref<string>("");
const questionCount = ref(8);
const starting = ref(false);
const started = ref(false);
const sessionId = ref<number | null>(null);
const textAnswer = ref("");
const startError = ref("");
const showReport = ref(false);

const {
  connected,
  uiState,
  stage,
  question,
  index,
  total,
  asrText,
  report,
  error,
  recording,
  level,
  speaking,
  scoreProgress,
  transcript,
  connect,
  start,
  repeat,
  finish,
  startRecording,
  stopRecording,
  sendTextAnswer
} = useInterviewSocket();

/** 阶段中文名，用于顶部进度条。 */
const stageLabels: Record<string, string> = {
  INTRO: "自我介绍",
  PROJECT: "项目经历",
  INTERNSHIP: "实习/工作",
  BEHAVIOR: "行为面",
  TECH: "技术基础",
  FUNDAMENTAL: "八股",
  CLOSING: "反问收尾"
};

const stageList = ["INTRO", "PROJECT", "INTERNSHIP", "FUNDAMENTAL", "CLOSING"];

/** 头像状态：录音=聆听，TTS=说话，思考=thinking，其余 idle。 */
const avatarState = computed<"idle" | "speaking" | "listening" | "thinking">(() => {
  if (uiState.value === "THINKING" || uiState.value === "SCORING") return "thinking";
  if (recording.value) return "listening";
  if (speaking.value) return "speaking";
  return "idle";
});

const currentStageIndex = computed(() => {
  const key = stage.value === "TECH" ? "FUNDAMENTAL" : stage.value;
  const at = stageList.indexOf(key);
  return at < 0 ? 0 : at;
});

const progressPercent = computed(() =>
  total.value ? Math.round((index.value / total.value) * 100) : 0
);

const stateText = computed(() => {
  switch (uiState.value) {
    case "ASKING":
      return "面试官正在提问";
    case "WAITING":
      return recording.value ? "正在听你说…" : "点麦克风开始回答";
    case "THINKING":
      return "面试官正在思考";
    case "SCORING":
      return "正在生成评估报告";
    case "DONE":
      return "面试已结束";
    default:
      return connected.value ? "已连接" : "未连接";
  }
});

onMounted(async () => {
  try {
    resumes.value = await listResumes();
    if (resumes.value.length) {
      resumeId.value = resumes.value[0].id;
    }
    // 面试必须绑定一个已发布岗位：后端要按 JD 出题
    const page = await pageFrontPositions({ pageNo: 1, pageSize: 50 });
    jobs.value = page.records ?? [];
    if (jobs.value.length) {
      jobId.value = jobs.value[0].id;
    }
  } catch {
    // 未登录或无数据时保持为空，页面会提示
  }
});

async function begin() {
  startError.value = "";
  if (!resumeId.value) {
    ElMessage.warning("先选择一份简历");
    return;
  }
  if (!jobId.value) {
    ElMessage.warning("先选择一个目标岗位（后端要按 JD 出题）");
    return;
  }
  if (questionCount.value < 3) {
    questionCount.value = 3;
  }
  starting.value = true;
  try {
    const session = await startRealtimeInterview({
      resumeId: resumeId.value,
      jobId: jobId.value,
      questionCount: questionCount.value
    });
    sessionId.value = session.id;
    await connect(session.id);
    start();
    started.value = true;
    ElMessage.success("面试开始，面试官马上提问");
  } catch (exception) {
    const message = exception instanceof Error ? exception.message : "开始面试失败";
    startError.value = message;
    ElMessage.error(message);
  } finally {
    starting.value = false;
  }
}

function toggleMic() {
  if (recording.value) {
    stopRecording();
  } else {
    startRecording();
  }
}

function submitText() {
  if (!textAnswer.value.trim()) return;
  sendTextAnswer(textAnswer.value);
  textAnswer.value = "";
}

function endInterview() {
  finish();
  ElMessage.info("已结束，正在生成报告");
}

function openReport() {
  showReport.value = true;
}
</script>

<template>
  <div class="realtime-page">
    <header class="hero">
      <div>
        <h1>AI 模拟面试</h1>
        <p>面试官会读题、听你回答并追问；全部答完后统一评分，不再打断你。</p>
      </div>
      <el-tag v-if="connected" type="success" effect="light" round>实时连接中</el-tag>
    </header>

    <!-- 开始前 -->
    <section v-if="!started" class="start-card">
      <h2>准备开始</h2>
      <p class="muted">选择简历后，面试官会围绕简历与岗位提问，过程约 10–15 分钟。</p>
      <el-form label-width="90px" class="start-form">
        <el-form-item label="简历">
          <el-select v-model="resumeId" placeholder="选择简历" style="width: 100%">
            <el-option
              v-for="item in resumes"
              :key="item.id"
              :label="item.resumeName"
              :value="item.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="目标岗位">
          <el-select v-model="jobId" filterable placeholder="选择要面试的岗位" style="width: 100%">
            <el-option
              v-for="item in jobs"
              :key="item.id"
              :label="`${item.jobTitle}${item.companyName ? ' · ' + item.companyName : ''}`"
              :value="item.id"
            />
          </el-select>
        </el-form-item>
        <el-form-item label="题目数量">
          <el-input-number v-model="questionCount" :min="3" :max="15" />
        </el-form-item>
      </el-form>
      <el-alert v-if="startError" :title="startError" type="error" show-icon :closable="false" class="start-alert" />
      <el-button type="primary" size="large" :loading="starting" @click="begin">
        {{ starting ? "正在生成面试题（约 10–20 秒）…" : "开始面试" }}
      </el-button>
      <p v-if="!resumes.length" class="hint">还没有简历，先去「简历」页上传一份。</p>
      <p v-if="resumes.length && !jobs.length" class="hint">还没有可选岗位，先去「职位」页浏览岗位后再来面试。</p>
    </section>

    <!-- 面试中 -->
    <section v-else class="interview">
      <div class="stage-bar">
        <span
          v-for="(item, at) in stageList"
          :key="item"
          class="stage-chip"
          :class="{ active: at === currentStageIndex, done: at < currentStageIndex }"
        >
          {{ stageLabels[item] }}
        </span>
      </div>

      <div class="progress-row">
        <span>第 {{ index }} / {{ total }} 题</span>
        <el-progress :percentage="progressPercent" :show-text="false" :stroke-width="6" />
      </div>

      <InterviewAvatar :state="avatarState" :level="level" />

      <article class="question-card">
        <div class="question-meta">
          <el-tag effect="plain" round>{{ stageLabels[stage] || stage || "面试中" }}</el-tag>
          <span class="state">{{ stateText }}</span>
        </div>
        <p class="question-text">{{ question || "面试官正在准备第一题…" }}</p>
        <p v-if="asrText" class="asr">你说：{{ asrText }}</p>
      </article>

      <div class="mic-area">
        <button class="mic-button" :class="{ recording }" @click="toggleMic">
          <span class="mic-icon">{{ recording ? "◼" : "🎙" }}</span>
          <span>{{ recording ? "点击结束回答" : "点击开始回答" }}</span>
        </button>
        <div class="mic-actions">
          <!-- 用户明确结束本轮：立即提交刚录的音频 -->
          <el-button v-if="recording" type="primary" plain @click="stopRecording">我说完了</el-button>
          <el-button text @click="repeat">重听题目</el-button>
          <el-button v-if="speaking" text type="warning" @click="startRecording">打断并回答</el-button>
          <el-button text type="danger" @click="endInterview">结束面试</el-button>
        </div>
        <p class="muted small">停顿约 1.2 秒会自动提交这段回答；也可以点"结束回答"。</p>
      </div>

      <article class="fallback">
        <span>麦克风不可用？直接打字：</span>
        <el-input v-model="textAnswer" placeholder="输入你的回答" @keyup.enter="submitText" />
        <el-button @click="submitText">发送</el-button>
      </article>

      <div v-if="uiState === 'SCORING'" class="scoring">
        <p>正在逐题评分（{{ scoreProgress.done }} / {{ scoreProgress.total }}）…</p>
        <el-progress
          :percentage="scoreProgress.total ? Math.round((scoreProgress.done / scoreProgress.total) * 100) : 0"
        />
      </div>

      <el-button v-if="report" type="success" size="large" @click="openReport">查看评估报告</el-button>

      <article v-if="transcript.length" class="transcript">
        <h3>对话记录</h3>
        <div v-for="(item, at) in transcript" :key="at" class="turn">
          <p class="turn-q">Q{{ at + 1 }}：{{ item.question }}</p>
          <p class="turn-a">A：{{ item.answer }}</p>
        </div>
      </article>
    </section>

    <p v-if="error" class="error">{{ error }}</p>

    <!-- 报告 -->
    <el-drawer v-model="showReport" size="520px" title="面试评估报告">
      <template v-if="report">
        <div class="report-head">
          <strong>{{ Number(report.average || 0).toFixed(1) }}</strong>
          <span>综合得分</span>
        </div>
        <p class="report-summary">{{ report.overall }}</p>
        <div class="report-tags">
          <el-tag type="success" effect="light">最强：{{ report.best }}</el-tag>
          <el-tag type="danger" effect="light">最弱：{{ report.worst }}</el-tag>
        </div>
        <h3 class="report-subtitle">逐题点评</h3>
        <div v-for="item in report.items || []" :key="item.turnNo" class="report-item">
          <div class="report-item-head">
            <span>Q{{ item.turnNo }} · {{ item.question }}</span>
            <b>{{ item.score }}</b>
          </div>
          <p v-if="item.strengths" class="good">亮点：{{ item.strengths }}</p>
          <p v-if="item.problems" class="bad">问题：{{ item.problems }}</p>
          <p v-if="item.suggestions" class="tip">建议：{{ item.suggestions }}</p>
        </div>
      </template>
    </el-drawer>
  </div>
</template>

<style scoped>
.realtime-page {
  max-width: 900px;
  margin: 0 auto;
  padding: 24px 20px 60px;
}

.hero {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 16px;
  margin-bottom: 20px;
}

.hero h1 {
  margin: 0 0 6px;
  font-size: 26px;
}

.hero p {
  margin: 0;
  color: #6b7280;
}

.start-card,
.question-card,
.transcript,
.fallback,
.scoring {
  background: #fff;
  border: 1px solid #e9edf5;
  border-radius: 16px;
  padding: 20px;
  box-shadow: 0 8px 24px rgba(15, 23, 42, 0.05);
}

.start-card {
  max-width: 520px;
}

.start-form {
  margin: 16px 0;
}

.start-alert {
  margin-bottom: 12px;
}

.hint {
  color: #b45309;
  font-size: 13px;
  margin-top: 12px;
}

.stage-bar {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}

.stage-chip {
  padding: 6px 12px;
  border-radius: 999px;
  background: #f3f4f6;
  color: #6b7280;
  font-size: 12px;
}

.stage-chip.active {
  background: #eef4ff;
  color: #2563eb;
  font-weight: 600;
}

.stage-chip.done {
  background: #ecfdf5;
  color: #059669;
}

.progress-row {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 14px;
  color: #6b7280;
  font-size: 13px;
}

.progress-row :deep(.el-progress) {
  flex: 1;
}

.question-card {
  min-height: 180px;
}

.question-meta {
  display: flex;
  justify-content: center;
  gap: 12px;
  align-items: center;
  margin-bottom: 12px;
}

.state {
  font-size: 12px;
  color: #9aa3b2;
}

.question-text {
  font-size: 24px;
  text-align: center;
  line-height: 1.6;
  margin: 0 0 12px;
  color: #111827;
}

.asr {
  margin: 0;
  color: #2563eb;
  background: #f5f9ff;
  border-radius: 10px;
  padding: 8px 12px;
  font-size: 14px;
}

.mic-area {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  margin: 24px 0;
}

.mic-button {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 16px 34px;
  border: none;
  border-radius: 999px;
  background: linear-gradient(135deg, #3b82f6, #6366f1);
  color: #fff;
  font-size: 16px;
  cursor: pointer;
  transition: transform 0.15s ease, box-shadow 0.15s ease;
  box-shadow: 0 12px 28px rgba(59, 130, 246, 0.35);
}

.mic-button:hover {
  transform: translateY(-1px);
}

.mic-button.recording {
  background: linear-gradient(135deg, #ef4444, #f97316);
  box-shadow: 0 12px 28px rgba(239, 68, 68, 0.35);
}

.mic-icon {
  font-size: 20px;
}

.mic-actions {
  display: flex;
  gap: 4px;
}

.small {
  font-size: 12px;
}

.fallback {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 13px;
  color: #6b7280;
}

.scoring {
  margin-top: 16px;
}

.transcript {
  margin-top: 16px;
}

.turn {
  padding: 10px 0;
  border-bottom: 1px dashed #eef0f4;
}

.turn:last-child {
  border-bottom: none;
}

.turn-q {
  margin: 0 0 4px;
  font-size: 14px;
  color: #374151;
}

.turn-a {
  margin: 0;
  font-size: 14px;
  color: #6b7280;
}

.error {
  margin-top: 16px;
  color: #dc2626;
  font-size: 13px;
}

.report-head {
  display: flex;
  align-items: baseline;
  gap: 10px;
  margin-bottom: 8px;
}

.report-head strong {
  font-size: 40px;
  color: #2563eb;
}

.report-summary {
  color: #374151;
  line-height: 1.8;
}

.report-tags {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin: 12px 0;
}

.report-subtitle {
  margin: 18px 0 8px;
  font-size: 14px;
}

.report-item {
  border-top: 1px solid #f1f3f7;
  padding: 12px 0;
}

.report-item-head {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  font-size: 13px;
  color: #111827;
}

.report-item-head b {
  color: #2563eb;
}

.good {
  color: #059669;
  font-size: 13px;
  margin: 6px 0 0;
}

.bad {
  color: #dc2626;
  font-size: 13px;
  margin: 4px 0 0;
}

.tip {
  color: #6b7280;
  font-size: 13px;
  margin: 4px 0 0;
}
</style>
