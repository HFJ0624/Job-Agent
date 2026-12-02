<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { ElMessage } from "element-plus";
import { listResumes } from "../api/resume";
import { useVoiceInterview } from "../composables/useVoiceInterview";
import type { ResumeInfo } from "../api/types";
import InterviewAvatar from "../components/InterviewAvatar.vue";

/**
 * 功能: AI 模拟面试（端到端实时语音）。
 *
 * 交互：选简历 → 开始语音对话 → 面试官开口问简历相关的问题
 * → 你直接说话（可随时打断/暂停）→ 结束后关闭。
 */

const resumes = ref<ResumeInfo[]>([]);
const resumeId = ref("");
const starting = ref(false);
const started = ref(false);

const { connected, state, level, transcript, userText, lastEvent, eventLog, error, micOn, audioFrames, start, stopMic, resumeMic, greet, interrupt, end } =
  useVoiceInterview();

const avatarState = computed<"idle" | "speaking" | "listening" | "thinking">(() => {
  if (state.value === "speaking") return "speaking";
  if (state.value === "talking" && micOn.value) return "listening";
  if (state.value === "connecting") return "thinking";
  return "idle";
});

const statusText = computed(() => {
  if (!connected.value) return "未连接";
  if (state.value === "speaking") return "面试官正在说";
  if (micOn.value) return "正在听你说";
  return "麦克风未开启，点「继续说话」";
});

onMounted(async () => {
  try {
    resumes.value = await listResumes();
    if (resumes.value.length) resumeId.value = resumes.value[0].id;
  } catch {
    // 未登录或无简历时保持为空
  }
});

async function begin() {
  if (!resumeId.value) {
    ElMessage.warning("先选择一份简历");
    return;
  }
  starting.value = true;
  try {
    await start(Number(resumeId.value));
    started.value = true;
  } catch (exception) {
    ElMessage.error(exception instanceof Error ? exception.message : "开始失败");
  } finally {
    starting.value = false;
  }
}

function finish() {
  end();
  started.value = false;
  transcript.value = "";
  userText.value = "";
  ElMessage.info("本次面试已结束");
}
</script>

<template>
  <div class="voice-page">
    <header class="hero">
      <div>
        <h1>AI 模拟面试</h1>
        <p>面试官会先请你自我介绍，然后围绕简历里的项目和实习提问；你可以随时打断或暂停。</p>
      </div>
      <el-tag v-if="connected" type="success" effect="light" round>通话中</el-tag>
    </header>

    <!-- 开始前 -->
    <section v-if="!started" class="start-card">
      <h2>准备开始</h2>
      <p class="muted">选择简历后，面试官会先问候，然后从你的简历开始提问。</p>
      <el-form label-width="80px" class="start-form">
        <el-form-item label="简历">
          <el-select v-model="resumeId" placeholder="选择简历" style="width: 100%">
            <el-option v-for="item in resumes" :key="item.id" :label="item.resumeName" :value="item.id" />
          </el-select>
        </el-form-item>
      </el-form>

      <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" class="alert" />
      <el-button type="primary" size="large" :loading="starting" @click="begin">
        {{ starting ? "正在接通…" : "开始语音对话" }}
      </el-button>
      <p v-if="!resumes.length" class="hint">还没有简历，先去「简历」页上传一份。</p>
    </section>

    <!-- 通话中 -->
    <section v-else class="call">
      <InterviewAvatar :state="avatarState" :level="level" />
      <p class="status">{{ statusText }}</p>

      <article class="subtitle-card">
        <p v-if="!transcript && !userText" class="placeholder">正在接通面试官，它会先开口请你自我介绍…</p>
        <template v-else>
          <p v-if="transcript" class="line-ai"><span class="who">面试官</span>{{ transcript }}</p>
          <p v-if="userText" class="line-user"><span class="who">你</span>{{ userText }}</p>
        </template>
      </article>

      <el-alert v-if="error" :title="error" type="error" show-icon :closable="false" class="alert" />

      <div class="controls">
        <el-button v-if="micOn" @click="stopMic">暂停说话</el-button>
        <el-button v-else type="primary" @click="resumeMic">继续说话</el-button>
        <el-button @click="greet">让面试官开口</el-button>
        <el-button type="warning" plain @click="interrupt">打断</el-button>
        <el-button type="danger" plain @click="finish">结束面试</el-button>
      </div>

      <p class="debug">
        连接：{{ connected ? "已建立" : "已断开" }} · 音频帧：{{ audioFrames }} · 最近事件：{{ lastEvent || "无" }}
      </p>
      <p class="debug">事件轨迹：{{ eventLog.join(" → ") || "无" }}</p>
    </section>
  </div>
</template>

<style scoped>
.voice-page {
  max-width: 860px;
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
.subtitle-card {
  background: #fff;
  border: 1px solid #e9edf5;
  border-radius: 16px;
  padding: 22px;
  box-shadow: 0 8px 24px rgba(15, 23, 42, 0.05);
}

.start-card {
  max-width: 520px;
}

.start-form {
  margin: 16px 0;
}

.alert {
  margin-bottom: 12px;
}

.hint {
  margin-top: 12px;
  color: #b45309;
  font-size: 13px;
}

.call {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 14px;
}

.status {
  margin: 0;
  font-size: 13px;
  color: #6b7280;
}

.subtitle-card {
  width: 100%;
  min-height: 120px;
  display: flex;
  flex-direction: column;
  justify-content: center;
  font-size: 18px;
  line-height: 1.7;
  color: #111827;
}

.placeholder {
  color: #9aa3b2;
  font-size: 14px;
}

.subtitle-card p {
  margin: 6px 0;
  text-align: left;
}

.who {
  display: inline-block;
  min-width: 52px;
  margin-right: 10px;
  padding: 1px 8px;
  border-radius: 999px;
  font-size: 12px;
  text-align: center;
}

.line-ai {
  color: #111827;
}

.line-ai .who {
  background: #eef4ff;
  color: #2563eb;
}

.line-user {
  color: #6b7280;
  font-size: 15px;
}

.line-user .who {
  background: #f3f4f6;
  color: #6b7280;
}

.controls {
  display: flex;
  gap: 8px;
}

.debug {
  margin: 0;
  font-size: 12px;
  color: #b0b7c3;
}
</style>
