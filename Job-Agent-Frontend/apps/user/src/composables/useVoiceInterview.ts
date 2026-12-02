import { onBeforeUnmount, ref } from "vue";
import { getVoiceInfo } from "../api/interviewVoice";

/**
 * 功能: 端到端语音面试的浏览器侧实现。
 *
 * 链路：浏览器(麦克风 PCM16k) → 后端 /ws/interview/voice → 火山端到端语音模型 → 浏览器(播放 PCM24k)。
 *
 * 后端统一把火山事件包成：
 *   {type:"voice.event", event:<事件号>, payload:{...}}   文本事件
 *   {type:"response.audio.binary", audio:"<base64 PCM>"}   音频帧（352 TTSResponse）
 *   {type:"error", message:"..."}                          错误
 *
 * 关键事件号（官方文档）：
 *   150 SessionStarted / 451 ASRResponse（你说的话）/ 550 ChatResponse（面试官逐字文本）
 *   352 TTSResponse（音频）/ 559 ChatEnded / 153 SessionFailed / 599 DialogCommonError
 */

type WsEvent = { type?: string; event?: number; payload?: any; audio?: string; message?: string };

export function useVoiceInterview() {
  const connected = ref(false);
  const state = ref<"idle" | "connecting" | "talking" | "speaking">("idle");
  const level = ref(0);
  /** 面试官说的话（550 逐字流累加）。 */
  const transcript = ref("");
  /** 你说的话（ASR 识别结果）。 */
  const userText = ref("");
  const lastEvent = ref("");
  /** 最近事件轨迹，排错用。 */
  const eventLog = ref<string[]>([]);
  const error = ref("");
  const micOn = ref(false);
  const audioFrames = ref(0);

  let ws: WebSocket | null = null;
  let micStream: MediaStream | null = null;
  let audioCtx: AudioContext | null = null;
  let processor: ScriptProcessorNode | null = null;
  let analyser: AnalyserNode | null = null;
  let playCtx: AudioContext | null = null;
  let playQueue: AudioBuffer[] = [];
  let activeSources: AudioBufferSourceNode[] = [];
  let nextTime = 0;
  let endTimer: number | null = null;

  async function start(resumeId: number) {
    error.value = "";
    state.value = "connecting";
    const info = await getVoiceInfo(resumeId);
    const protocol = location.protocol === "https:" ? "wss" : "ws";
    const url = `${protocol}://${location.host}${info.path}?token=${encodeURIComponent(info.token)}&resumeId=${info.resumeId}`;

    return new Promise<void>((resolve, reject) => {
      let settled = false;
      ws = new WebSocket(url);
      const timer = window.setTimeout(() => {
        if (!settled) {
          error.value = "连接超时：确认后端已重启、/ws 代理已生效";
          reject(new Error(error.value));
        }
      }, 8000);

      ws.onopen = () => {
        settled = true;
        clearTimeout(timer);
        connected.value = true;
        ws?.send(JSON.stringify({ type: "start" }));
        startMic();
        state.value = "talking";
        resolve();
      };
      ws.onmessage = event => {
        if (typeof event.data !== "string") return;
        try {
          handleEvent(JSON.parse(event.data) as WsEvent);
        } catch {
          // 非 JSON 帧忽略，避免整场中断
        }
      };
      ws.onerror = () => {
        if (!settled) {
          settled = true;
          clearTimeout(timer);
          error.value = "连接失败：可能是登录态失效或简历不属于当前用户";
          reject(new Error(error.value));
        }
      };
      ws.onclose = () => {
        connected.value = false;
        stopMic();
      };
    });
  }

  /** 麦克风：浏览器采样率 → 降采样到 16k → Int16 → base64 上行。 */
  async function startMic() {
    if (micOn.value) return;
    try {
      micStream = await navigator.mediaDevices.getUserMedia({ audio: true });
      audioCtx = new AudioContext();
      const source = audioCtx.createMediaStreamSource(micStream);
      analyser = audioCtx.createAnalyser();
      analyser.fftSize = 512;
      source.connect(analyser);

      // 1024 采样点 ≈ 21ms（48k），降采样后约 680 字节，贴近官方建议的 20ms/640B 一包
      processor = audioCtx.createScriptProcessor(1024, 1, 1);
      const ratio = audioCtx.sampleRate / 16000;
      processor.onaudioprocess = event => {
        const input = event.inputBuffer.getChannelData(0);
        let sum = 0;
        for (let i = 0; i < input.length; i++) sum += input[i] * input[i];
        level.value = Math.min(100, Math.round(Math.sqrt(sum / input.length) * 400));
        const length = Math.floor(input.length / ratio);
        const pcm = new Int16Array(length);
        for (let i = 0; i < length; i++) {
          pcm[i] = Math.max(-1, Math.min(1, input[Math.floor(i * ratio)])) * 0x7fff;
        }
        sendPcm(pcm);
      };
      source.connect(processor);
      processor.connect(audioCtx.destination);
      micOn.value = true;
    } catch {
      error.value = "无法使用麦克风：请允许浏览器权限，或检查是否被其他程序占用";
    }
  }

  function sendPcm(pcm: Int16Array) {
    if (!ws || ws.readyState !== WebSocket.OPEN) return;
    const bytes = new Uint8Array(pcm.buffer);
    let binary = "";
    for (let i = 0; i < bytes.length; i += 0x8000) {
      binary += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
    }
    ws.send(JSON.stringify({ type: "audio", audio: btoa(binary) }));
  }

  function record(name: string) {
    lastEvent.value = name;
    eventLog.value = [...eventLog.value.slice(-7), name];
  }

  function handleEvent(message: WsEvent) {
    const type = message.type || "";
    if (type === "response.audio.binary") {
      audioFrames.value += 1;
      record("352 音频");
      playPcm(message.audio || "");
      return;
    }
    if (type === "error") {
      record("error");
      error.value = message.message || "语音服务返回错误";
      return;
    }
    if (type !== "voice.event") return;

    const event = Number(message.event);
    const payload = message.payload || {};
    const text = pickText(payload);

    switch (event) {
      case 550: // ChatResponse：面试官逐字文本
        if (typeof payload.content === "string") {
          transcript.value += payload.content;
          record("550 面试官文本");
        }
        break;
      case 451: // ASRResponse：你说的话（整句替换）
      case 450:
        if (text) {
          userText.value = text;
          record("451 你的识别");
        }
        break;
      case 459:
        record("459 识别结束");
        break;
      case 350:
        record("350 开始播报");
        break;
      case 559:
        record("559 回答结束");
        break;
      case 150:
        record("150 会话已建立");
        break;
      case 50:
        record("50 连接已建立");
        break;
      case 154:
        record("154 用量");
        break;
      case 153: // SessionFailed
      case 51:
      case 599:
        error.value = `语音服务异常（事件 ${event}）：${text || JSON.stringify(payload)}`;
        record(`${event} 异常`);
        break;
      default:
        record(`${event}`);
    }
  }

  /** 不同事件的文本字段名不一致，逐个尝试。 */
  function pickText(payload: Record<string, any>): string {
    for (const key of ["text", "result", "content", "message"]) {
      const value = payload?.[key];
      if (typeof value === "string" && value) return value;
    }
    return "";
  }

  // ===== 播放：按时间轴无缝排程，避免一段一段播出现卡顿 =====

  function ensurePlayContext() {
    if (!playCtx) playCtx = new AudioContext({ sampleRate: 24000 });
    if (playCtx.state === "suspended") playCtx.resume().catch(() => undefined);
    return playCtx;
  }

  function playPcm(base64: string) {
    if (!base64) return;
    try {
      const binary = atob(base64);
      const bytes = new Uint8Array(binary.length);
      for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
      const pcm = new Int16Array(bytes.buffer, 0, Math.floor(bytes.length / 2));
      const ctx = ensurePlayContext();
      const buffer = ctx.createBuffer(1, pcm.length, 24000);
      const channel = buffer.getChannelData(0);
      for (let i = 0; i < pcm.length; i++) channel[i] = pcm[i] / 0x8000;
      playQueue.push(buffer);
      schedule();
    } catch {
      // 格式不符时忽略这一帧，避免整场中断
    }
  }

  function schedule() {
    const ctx = ensurePlayContext();
    while (playQueue.length) {
      const buffer = playQueue.shift()!;
      const at = Math.max(ctx.currentTime + 0.03, nextTime);
      const source = ctx.createBufferSource();
      source.buffer = buffer;
      source.connect(ctx.destination);
      source.start(at);
      activeSources.push(source);
      source.onended = () => {
        activeSources = activeSources.filter(item => item !== source);
      };
      nextTime = at + buffer.duration;
    }
    state.value = "speaking";
    if (endTimer) clearTimeout(endTimer);
    const remain = Math.max(60, (nextTime - ctx.currentTime) * 1000 + 80);
    endTimer = window.setTimeout(() => {
      // 队列排空且时间轴走完，才认为面试官说完了
      if (!playQueue.length && nextTime - ctx.currentTime <= 0.08) {
        state.value = micOn.value ? "talking" : "idle";
      }
    }, remain);
  }

  function stopPlayback() {
    for (const source of activeSources) {
      try {
        source.onended = null;
        source.stop();
      } catch {
        // 已结束的音源忽略
      }
    }
    activeSources = [];
    playQueue = [];
    nextTime = 0;
    if (endTimer) clearTimeout(endTimer);
  }

  function stopMic() {
    processor?.disconnect();
    processor = null;
    analyser = null;
    micStream?.getTracks().forEach(track => track.stop());
    micStream = null;
    audioCtx?.close().catch(() => undefined);
    audioCtx = null;
    micOn.value = false;
    level.value = 0;
    if (ws && ws.readyState === WebSocket.OPEN) {
      ws.send(JSON.stringify({ type: "stop" }));
    }
  }

  function resumeMic() {
    startMic();
    ws?.send(JSON.stringify({ type: "unmute" }));
  }

  /** 手动让面试官开口（后端发 ChatTextQuery）。 */
  function greet() {
    ws?.send(JSON.stringify({ type: "greet" }));
  }

  /** 打断面试官说话。 */
  function interrupt() {
    stopPlayback();
    state.value = micOn.value ? "talking" : "idle";
    ws?.send(JSON.stringify({ type: "cancel" }));
  }

  function end() {
    stopMic();
    stopPlayback();
    ws?.close();
    ws = null;
    connected.value = false;
    state.value = "idle";
    playCtx?.close().catch(() => undefined);
    playCtx = null;
  }

  onBeforeUnmount(end);

  return {
    connected,
    state,
    level,
    transcript,
    userText,
    lastEvent,
    eventLog,
    error,
    micOn,
    audioFrames,
    start,
    stopMic,
    resumeMic,
    greet,
    interrupt,
    end
  };
}
