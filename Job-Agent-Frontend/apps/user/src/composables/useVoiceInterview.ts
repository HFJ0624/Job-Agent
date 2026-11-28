import { onBeforeUnmount, ref } from "vue";
import { getVoiceInfo } from "../api/interviewVoice";

/**
 * 功能: 端到端语音对话的浏览器侧实现。
 *
 * 负责：
 * 1) 连后端 WS，并转发 start/stop/cancel；
 * 2) 麦克风 PCM16k 分片（20ms/640 字节）上行；
 * 3) 模型 PCM 24k 音频下行播放；
 * 4) 字幕（如果上游下发 transcript 事件）。
 */

type WsEvent = { type?: string; [key: string]: any };

export function useVoiceInterview() {
  const connected = ref(false);
  const state = ref<"idle" | "connecting" | "talking" | "speaking">("idle");
  const level = ref(0);
  const transcript = ref("");
  const lastEvent = ref("");
  const error = ref("");
  const micOn = ref(false);
  /** 最近收到的事件类型，排错用（只看最后 6 个）。 */
  const eventLog = ref<string[]>([]);

  let ws: WebSocket | null = null;
  let micStream: MediaStream | null = null;
  let audioCtx: AudioContext | null = null;
  let processor: ScriptProcessorNode | null = null;
  let analyser: AnalyserNode | null = null;
  let playCtx: AudioContext | null = null;
  const playQueue: AudioBuffer[] = [];
  let playing = false;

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
      ws.binaryType = "arraybuffer";
      ws.onmessage = event => {
        // 二进制帧：直接按 PCM16/24k 播放（部分版本音频走 binary）
        if (event.data instanceof ArrayBuffer) {
          playPcmBytes(new Uint8Array(event.data));
          return;
        }
        try {
          handleEvent(JSON.parse(event.data as string) as WsEvent);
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

  function handleEvent(message: WsEvent) {
    const type = message.type || "";
    lastEvent.value = type;
    eventLog.value = [...eventLog.value.slice(-5), type || "(empty)"];
    // 上行事件名可能随版本变化：凡是带音频字段的都播放
    const audio = message.audio || message.delta || message.data;
    if (type.includes("audio") && typeof audio === "string" && audio) {
      playPcm(audio);
      state.value = "speaking";
      return;
    }
    if (type.includes("transcript") || type.includes("text")) {
      const text = message.text || message.transcript || message.content || "";
      if (text) {
        transcript.value = text;
      }
      return;
    }
    if (type === "error" || type.includes("failed")) {
      error.value = message.message || "语音服务返回错误";
    }
  }

  /** 麦克风：48000 采样 → 降采样到 16k → Int16 → base64。 */
  async function startMic() {
    if (micOn.value) return;
    try {
      micStream = await navigator.mediaDevices.getUserMedia({ audio: true });
      audioCtx = new AudioContext();
      const source = audioCtx.createMediaStreamSource(micStream);
      analyser = audioCtx.createAnalyser();
      analyser.fftSize = 512;
      source.connect(analyser);

      processor = audioCtx.createScriptProcessor(2048, 1, 1);
      const ratio = audioCtx.sampleRate / 16000;
      processor.onaudioprocess = event => {
        const input = event.inputBuffer.getChannelData(0);
        // 音量：给头像用
        let sum = 0;
        for (let i = 0; i < input.length; i++) sum += input[i] * input[i];
        level.value = Math.min(100, Math.round(Math.sqrt(sum / input.length) * 400));
        // 降采样
        const length = Math.floor(input.length / ratio);
        const pcm = new Int16Array(length);
        for (let i = 0; i < length; i++) {
          const sample = input[Math.floor(i * ratio)];
          pcm[i] = Math.max(-1, Math.min(1, sample)) * 0x7fff;
        }
        sendPcm(pcm);
      };
      source.connect(processor);
      processor.connect(audioCtx.destination);
      micOn.value = true;
    } catch (exception) {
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

  /** 播放 base64 PCM s16le 24k。 */
  function playPcm(base64: string) {
    try {
      const binary = atob(base64);
      const bytes = new Uint8Array(binary.length);
      for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
      playPcmBytes(bytes);
    } catch {
      // 格式不符时忽略
    }
  }

  /** 播放裸 PCM 字节。 */
  function playPcmBytes(bytes: Uint8Array) {
    try {
      if (!playCtx) playCtx = new AudioContext({ sampleRate: 24000 });
      const pcm = new Int16Array(bytes.buffer);
      const buffer = playCtx.createBuffer(1, pcm.length, 24000);
      const channel = buffer.getChannelData(0);
      for (let i = 0; i < pcm.length; i++) channel[i] = pcm[i] / 0x8000;
      playQueue.push(buffer);
      if (!playing) drainQueue();
    } catch {
      // 音频格式不符时忽略，避免整场中断
    }
  }

  function drainQueue() {
    if (!playCtx || !playQueue.length) {
      playing = false;
      state.value = micOn.value ? "talking" : "idle";
      return;
    }
    playing = true;
    const buffer = playQueue.shift()!;
    const source = playCtx.createBufferSource();
    source.buffer = buffer;
    source.connect(playCtx.destination);
    source.onended = drainQueue;
    source.start();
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

  /** 打断模型说话。 */
  /** 手动让面试官开口（开场事件被忽略时重试）。 */
  function greet() {
    ws?.send(JSON.stringify({ type: "greet" }));
  }

  function interrupt() {
    playQueue.length = 0;
    playing = false;
    state.value = "talking";
    ws?.send(JSON.stringify({ type: "cancel" }));
    if (playCtx) {
      playCtx.close().catch(() => undefined);
      playCtx = null;
    }
  }

  function end() {
    stopMic();
    ws?.close();
    ws = null;
    connected.value = false;
    state.value = "idle";
    playQueue.length = 0;
    playCtx?.close().catch(() => undefined);
    playCtx = null;
  }

  onBeforeUnmount(end);

  return { connected, state, level, transcript, lastEvent, eventLog, error, micOn, start, stopMic, resumeMic, greet, interrupt, end };
}
