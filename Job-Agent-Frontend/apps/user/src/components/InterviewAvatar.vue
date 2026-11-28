<script setup lang="ts">
import { computed } from "vue";

/**
 * 功能: AI 面试官形象（豆包通话风格的光球 + 表情）。
 *
 * 四种状态驱动不同动效：
 * - idle：缓慢呼吸
 * - speaking：声波环扩散 + 嘴型动画
 * - listening：随麦克风音量缩放 + 嘴型跟随
 * - thinking：光球旋转加速 + 三点跳动
 */
const props = defineProps<{
  state: "idle" | "speaking" | "listening" | "thinking";
  /** 麦克风音量 0-100，仅 listening 使用。 */
  level?: number;
}>();

const mouthScale = computed(() => {
  if (props.state === "listening") {
    return 0.35 + Math.min(1, (props.level ?? 0) / 60) * 1.1;
  }
  return 1;
});

const label = computed(() => {
  switch (props.state) {
    case "speaking":
      return "面试官正在说";
    case "listening":
      return "正在听你说";
    case "thinking":
      return "思考中";
    default:
      return "AI 面试官";
  }
});
</script>

<template>
  <div class="avatar-wrap" :class="state" :style="{ '--level': String(level ?? 0) }">
    <!-- 声波环：说话时扩散 -->
    <span class="ripple ripple-1" />
    <span class="ripple ripple-2" />

    <div class="orb">
      <div class="orb-inner">
        <div class="face">
          <span class="eye" />
          <span class="eye" />
          <span class="mouth" :style="{ transform: `scaleY(${mouthScale})` }" />
        </div>
      </div>
      <div class="shine" />
    </div>

    <!-- 聆听时的音量条 -->
    <div v-if="state === 'listening'" class="level-bars">
      <span
        v-for="n in 5"
        :key="n"
        :style="{ height: `${6 + Math.min(26, (level ?? 0) * (0.4 + n * 0.12))}px` }"
      />
    </div>

    <!-- 思考中的三个点 -->
    <div v-if="state === 'thinking'" class="dots">
      <span /><span /><span />
    </div>

    <p class="avatar-label">{{ label }}</p>
  </div>
</template>

<style scoped>
.avatar-wrap {
  position: relative;
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
  padding: 18px 0 6px;
}

.orb {
  position: relative;
  width: 168px;
  height: 168px;
  border-radius: 50%;
  background: conic-gradient(from 200deg, #60a5fa, #818cf8, #22d3ee, #60a5fa);
  padding: 6px;
  box-shadow: 0 18px 50px rgba(59, 130, 246, 0.28);
  transition: transform 0.6s ease;
  animation: breathe 4s ease-in-out infinite;
}

.orb-inner {
  width: 100%;
  height: 100%;
  border-radius: 50%;
  background: radial-gradient(circle at 35% 28%, #ffffff 0%, #e0f2fe 38%, #c7d2fe 100%);
  display: grid;
  place-items: center;
  overflow: hidden;
}

.face {
  display: flex;
  align-items: center;
  gap: 26px;
  transform: translateY(4px);
}

.eye {
  width: 12px;
  height: 12px;
  border-radius: 50%;
  background: #1e3a8a;
  animation: blink 5s infinite;
}

.mouth {
  position: absolute;
  left: 50%;
  bottom: 46px;
  width: 26px;
  height: 10px;
  margin-left: -13px;
  border-radius: 0 0 14px 14px;
  background: #1e3a8a;
  transform-origin: center top;
  transition: transform 0.08s linear;
}

.shine {
  position: absolute;
  top: 18px;
  left: 26px;
  width: 46px;
  height: 26px;
  border-radius: 50%;
  background: rgba(255, 255, 255, 0.55);
  filter: blur(6px);
  pointer-events: none;
}

/* 说话：光球轻微放大 + 波纹扩散 */
.avatar-wrap.speaking .orb {
  animation: speakPulse 0.9s ease-in-out infinite;
}

.ripple {
  position: absolute;
  top: 18px;
  width: 168px;
  height: 168px;
  border-radius: 50%;
  border: 2px solid rgba(96, 165, 250, 0.45);
  opacity: 0;
}

.avatar-wrap.speaking .ripple-1 {
  animation: ripple 1.6s ease-out infinite;
}

.avatar-wrap.speaking .ripple-2 {
  animation: ripple 1.6s ease-out 0.5s infinite;
}

/* 聆听：随音量缩放 */
.avatar-wrap.listening .orb {
  animation: none;
  transform: scale(calc(1 + var(--level, 0) * 0.0012));
}

.level-bars {
  display: flex;
  align-items: flex-end;
  gap: 6px;
  height: 32px;
}

.level-bars span {
  width: 6px;
  border-radius: 999px;
  background: linear-gradient(180deg, #60a5fa, #818cf8);
  transition: height 0.1s linear;
}

.dots {
  display: flex;
  gap: 6px;
}

.dots span {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #93c5fd;
  animation: jump 1.1s infinite;
}

.dots span:nth-child(2) {
  animation-delay: 0.15s;
}

.dots span:nth-child(3) {
  animation-delay: 0.3s;
}

.avatar-label {
  margin: 0;
  font-size: 13px;
  color: #6b7280;
  letter-spacing: 0.02em;
}

.avatar-wrap.thinking .orb {
  animation: spin 3s linear infinite;
}

@keyframes breathe {
  0%, 100% { transform: scale(1); }
  50% { transform: scale(1.03); }
}

@keyframes speakPulse {
  0%, 100% { transform: scale(1); }
  50% { transform: scale(1.06); }
}

@keyframes ripple {
  0% { transform: scale(1); opacity: 0.55; }
  100% { transform: scale(1.45); opacity: 0; }
}

@keyframes blink {
  0%, 92%, 100% { transform: scaleY(1); }
  95% { transform: scaleY(0.1); }
}

@keyframes jump {
  0%, 100% { transform: translateY(0); opacity: 0.6; }
  50% { transform: translateY(-6px); opacity: 1; }
}

@keyframes spin {
  from { transform: rotate(0deg); }
  to { transform: rotate(360deg); }
}
</style>
