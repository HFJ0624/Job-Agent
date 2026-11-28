import { onBeforeUnmount, ref } from "vue";
import { getRealtimeInfo } from "../api/interviewRealtime";

/**
 * 功能: 实时面试的 WS 客户端。
 *
 * 负责四件事：
 * 1) 连接 /ws/interview 并收发协议消息；
 * 2) 麦克风录音 + VAD 静音自动结束；
 * 3) TTS 音频排队播放（可被打断）；
 * 4) 暴露状态给页面渲染。
 */

type WsMessage = { type: string; [key: string]: any };

export type InterviewUiState = "IDLE" | "CONNECTING" | "ASKING" | "WAITING" | "THINKING" | "SCORING" | "DONE";

export function useInterviewSocket() {
  const connected = ref(false);
  const uiState = ref<InterviewUiState>("IDLE");
  const stage = ref("");
  const question = ref("");
  const index = ref(0);
  const total = ref(0);
  const asrText = ref("");
  const report = ref<Record<string, any> | null>(null);
  const error = ref("");
  const recording = ref(false);
  /** 麦克风音量 0-100，驱动头像动效。 */
  const level = ref(0);
  const speaking = ref(false);
  const scoreProgress = ref({ done: 0, total: 0 });
  const transcript = ref<{ question: string; answer: string }[]>([]);

  let ws: WebSocket | null = null;
  let mediaRecorder: MediaRecorder | null = null;
  let mediaStream: MediaStream | null = null;
  let audioContext: AudioContext | null = null;
  let vadTimer: number | null = null;
  let maxAnswerTimer: number | null = null;
  let silenceMs = 1200;
  let maxAnswerSeconds = 180;
  let lastVoiceAt = 0;
  let heardVoice = false;

  /** 播放队列：按顺序播放，barge-in 时整体清空。 */
  const audioQueue: HTMLAudioElement[] = [];
  let playing: HTMLAudioElement | null = null;

  function wsUrl(path: string, token: string, sessionId: number) {
    const protocol = window.location.protocol === "https:" ? "wss" : "ws";
    return `${protocol}://${window.location.host}${path}?token=${encodeURIComponent(token)}&sessionId=${sessionId}`;
  }

  /** 建立连接；返回的 Promise 在握手成功后 resolve，页面可安全地 start()。 */
  async function connect(sessionId: number): Promise<void> {
    error.value = "";
    uiState.value = "CONNECTING";
    const info = await getRealtimeInfo(sessionId);
    silenceMs = info.silenceMs;
    maxAnswerSeconds = info.maxAnswerSeconds;

    return new Promise<void>((resolve, reject) => {
      let settled = false;
      ws = new WebSocket(wsUrl(info.path, info.token, info.sessionId));
      // 8 秒内没握手成功就当作失败，避免页面一直"连接中"
      const timer = window.setTimeout(() => {
        if (!settled) {
          settled = true;
          error.value = "连接超时：请确认后端已启动、WebSocket 未被代理拦截";
          reject(new Error(error.value));
        }
      }, 8000);
      ws.onopen = () => {
        settled = true;
        clearTimeout(timer);
        connected.value = true;
        resolve();
      };
      ws.onerror = () => {
        error.value = "连接失败，请刷新页面重试";
        reject(new Error(error.value));
      };
      ws.onclose = event => {
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          error.value = `连接被拒绝（code=${event.code}）：可能是登录态失效或该会话不属于当前用户`;
          reject(new Error(error.value));
          return;
        }
        connected.value = false;
        stopRecording();
        stopAudio();
        if (uiState.value !== "DONE") {
          uiState.value = "IDLE";
        }
      };
      ws.onmessage = event => handleMessage(JSON.parse(event.data) as WsMessage);
    });
  }

  function handleMessage(message: WsMessage) {
    switch (message.type) {
      case "ready":
        break;
      case "state":
        uiState.value = message.state as InterviewUiState;
        if (message.state === "WAITING") {
          speaking.value = false;
        }
        break;
      case "question":
        stage.value = message.stage || "";
        question.value = message.text || "";
        index.value = message.index || 0;
        total.value = message.total || 0;
        asrText.value = "";
        break;
      case "asr":
        asrText.value = message.text || "";
        if (message.final && message.text) {
          transcript.value.push({ question: question.value, answer: message.text });
        }
        break;
      case "tts":
        if (message.final) {
          speaking.value = false;
          break;
        }
        speaking.value = true;
        enqueueAudio(message.audio);
        break;
      case "score_progress":
        uiState.value = "SCORING";
        scoreProgress.value = { done: message.done || 0, total: message.total || 0 };
        break;
      case "report":
        report.value = message.report || null;
        uiState.value = "DONE";
        break;
      case "error":
        error.value = message.message || "服务异常";
        break;
      default:
        break;
    }
  }

  function send(payload: Record<string, unknown>) {
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify(payload));
    }
  }

  /** 开始面试：后端装载题目并朗读第一题。 */
  function start() {
    send({ type: "start" });
  }

  /** 重听当前题目。 */
  function repeat() {
    send({ type: "repeat" });
  }

  /** 提前结束并触发批量评分。 */
  function finish() {
    stopRecording();
    send({ type: "finish" });
  }

  /** 打断朗读。 */
  function bargeIn() {
    stopAudio();
    speaking.value = false;
    send({ type: "barge_in" });
  }

  /** 开始一段回答录音。 */
  async function startRecording() {
    if (recording.value) return;
    error.value = "";
    try {
      mediaStream = await navigator.mediaDevices.getUserMedia({ audio: true });
      mediaRecorder = new MediaRecorder(mediaStream, { mimeType: "audio/webm" });
      const chunks: Blob[] = [];
      mediaRecorder.ondataavailable = event => {
        if (event.data.size > 0) chunks.push(event.data);
      };
      mediaRecorder.onstop = async () => {
        const blob = new Blob(chunks, { type: "audio/webm" });
        const base64 = await blobToBase64(blob);
        const ms = Math.max(0, Date.now() - startedAt);
        send({ type: "audio_end", audio: base64, mime: "audio/webm", ms });
      };
      mediaRecorder.start();
      recording.value = true;
      startedAt = Date.now();
      heardVoice = false;
      lastVoiceAt = Date.now();
      watchSilence();
      maxAnswerTimer = window.setTimeout(() => stopRecording(), maxAnswerSeconds * 1000);
    } catch (exception) {
      error.value = "无法使用麦克风，请检查浏览器权限";
      recording.value = false;
    }
  }

  let startedAt = 0;

  /** VAD：检测到说话后，静音超过阈值就自动结束。 */
  function watchSilence() {
    if (!mediaStream) return;
    audioContext = new AudioContext();
    const source = audioContext.createMediaStreamSource(mediaStream);
    const analyser = audioContext.createAnalyser();
    analyser.fftSize = 512;
    source.connect(analyser);
    const buffer = new Uint8Array(analyser.frequencyBinCount);

    vadTimer = window.setInterval(() => {
      analyser.getByteFrequencyData(buffer);
      const average = buffer.reduce((sum, value) => sum + value, 0) / buffer.length;
      const now = Date.now();
      level.value = Math.min(100, Math.round((average / 255) * 300));
      if (average > 18) {
        heardVoice = true;
        lastVoiceAt = now;
      } else if (heardVoice && now - lastVoiceAt > silenceMs) {
        stopRecording();
      }
    }, 100);
  }

  /** 结束录音（手动点"答完了"或 VAD 触发）。 */
  function stopRecording() {
    if (vadTimer) {
      clearInterval(vadTimer);
      vadTimer = null;
    }
    if (maxAnswerTimer) {
      clearTimeout(maxAnswerTimer);
      maxAnswerTimer = null;
    }
    if (mediaRecorder && mediaRecorder.state !== "inactive") {
      mediaRecorder.stop();
    }
    mediaRecorder = null;
    mediaStream?.getTracks().forEach(track => track.stop());
    mediaStream = null;
    audioContext?.close().catch(() => undefined);
    audioContext = null;
    recording.value = false;
    level.value = 0;
  }

  /** 文字作答（麦克风不可用时的降级）。 */
  function sendTextAnswer(text: string) {
    if (!text.trim()) return;
    send({ type: "text_answer", text: text.trim() });
    transcript.value.push({ question: question.value, answer: text.trim() });
  }

  function blobToBase64(blob: Blob) {
    return new Promise<string>((resolve, reject) => {
      const reader = new FileReader();
      reader.onload = () => resolve(String(reader.result).split(",")[1] || "");
      reader.onerror = reject;
      reader.readAsDataURL(blob);
    });
  }

  function enqueueAudio(base64: string) {
    if (!base64) return;
    const audio = new Audio(`data:audio/mp3;base64,${base64}`);
    audioQueue.push(audio);
    if (!playing) {
      playNext();
    }
  }

  function playNext() {
    const audio = audioQueue.shift();
    if (!audio) {
      playing = null;
      return;
    }
    playing = audio;
    audio.onended = playNext;
    audio.onerror = playNext;
    audio.play().catch(() => playNext());
  }

  function stopAudio() {
    audioQueue.length = 0;
    if (playing) {
      playing.pause();
      playing.src = "";
      playing = null;
    }
  }

  function close() {
    stopRecording();
    stopAudio();
    ws?.close();
    ws = null;
  }

  onBeforeUnmount(close);

  return {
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
    bargeIn,
    startRecording,
    stopRecording,
    sendTextAnswer,
    close
  };
}
