# AI 模拟面试 · 端到端实时语音（当前实现）

> 更新：2026-11-30　状态：**已联调通过**（真实火山服务，非模拟）
> 取代 `MOCK_INTERVIEW_REALTIME.md` 中的「流式 ASR + TTS + 自研编排」方案（该方案代码已删除）。

---

## 1. 效果

- 进入页面点「开始语音对话」，**面试官先开口**：「好的，请先做个自我介绍。」
- 之后围绕你的简历提问；你直接说话回答，可随时打断。
- 页面实时显示「面试官」和「你」两行文字，头像随状态变化（说话 / 聆听 / 思考）。

## 2. 链路

```
浏览器(麦克风 PCM 16k) ──WS──▶ 后端 /ws/interview/voice ──WS──▶ 火山 /api/v3/realtime/dialogue
       ◀── 音频(PCM 24k) + 文本事件 ◀───────────────────────────┘
```

| 文件 | 职责 |
|---|---|
| `application/interview/realtime/RealtimeVoiceClient` | 火山二进制协议：建连、开场、音频上行、下行解析 |
| `application/interview/realtime/InterviewVoiceWsHandler` | 浏览器 WS 入口：鉴权后转发；`start` 时拼「人设 + 简历摘要」 |
| `application/interview/realtime/InterviewVoiceHandshakeInterceptor` | token + 简历归属校验 |
| `application/interview/realtime/RealtimeVoiceProperties` | 端点、Key、音色、人设、开场白 |
| `api/front/interview/InterviewVoiceController` | 下发 WS 连接参数（Key 只留在后端） |
| 前端 `composables/useVoiceInterview.ts` | 采集降采样、上行、音频无缝排程播放、事件分发 |
| 前端 `pages/AiInterviewRealtime.vue` | 通话式界面（路由 `/ai-interview-realtime`） |

## 3. 协议要点（官方文档 + 实测）

**帧**：`header(4B) + optional + payloadSize(4B) + payload`

- `header[0]=0x11`；`header[1]=(messageType<<4)|flags`；`header[2]=(序列化<<4)|压缩`；`header[3]=0`
- `flags` 含 `0b0100` → optional 里有 `event(4B)`；Session 级事件再带 `sessionIdSize + sessionId`
- 连接级事件（1 / 2 / 50 / 51 / 52）**不带** sessionId

| 方向 | 事件 | 号 | payload |
|---|---|---|---|
| 上行 | StartConnection | 1 | `{}` |
| 上行 | StartSession | 100 | `{dialog:{bot_name,system_role,speaking_style,extra:{model}}, tts:{speaker,audio_config}}` |
| 上行 | TaskRequest（音频） | 200 | 二进制 PCM，Raw |
| 上行 | **ChatTextQuery**（让模型开口） | 501 | `{content:"..."}` |
| 上行 | ClientInterrupt（打断） | 515 | `{}` |
| 上行 | FinishSession / FinishConnection | 102 / 2 | `{}` |
| 下行 | ConnectionStarted / SessionStarted | 50 / 150 | `{}` / `{dialog_id}` |
| 下行 | ChatResponse（面试官逐字文本） | 550 | `{content}` |
| 下行 | TTSResponse（音频） | 352 | PCM s16le / 24k |
| 下行 | ASRResponse（你说的话） | 451 | 文本 |
| 下行 | Usage / SessionFailed / DialogCommonError | 154 / 153 / 599 | — |

**关键结论**

1. `tts.audio_config.format` 必须设 `pcm_s16le`，否则默认回 OGG/Opus，浏览器无法直接播；
2. **模型不会主动说话**：收到 `SessionStarted(150)` 后发 `ChatTextQuery(501)`，模型才会先开口；
3. `dialog.extra.model` 必传，当前用 `1.2.1.1`（O2.0）。

## 4. 两个曾浪费大量时间的坑（引以为戒）

| 坑 | 现象 | 根因 |
|---|---|---|
| **JDK WebSocket 不 `request(1)`** | 永远只收到服务端第一条消息 | 覆盖 `onBinary` 后必须调用 `ws.request(1)`，否则不再投递 |
| **Key 混用** | 401 / 无响应 | `ark-` 开头是火山方舟 Key，豆包语音要在**语音控制台 → API Key 管理**单独创建 |

另外：WebSocket 消息可能分片到达，必须攒到 `last=true` 再解析。

## 5. 配置

```yaml
job:
  interview:
    voice:
      enabled: true
      endpoint: wss://openspeech.bytedance.com/api/v3/realtime/dialogue
      resource-id: volc.speech.dialog
      api-key: ${VOLC_VOICE_API_KEY:}      # 本地写在 application-local.yml（已被 .gitignore）
      voice: zh_female_vv_jupiter_bigtts
```

## 6. 排错

- 页面底部「事件轨迹」：正常应为 `50 → 150 → 553 → 550… → 352 音频`
- `logs/interview.log`：
  - `voice_greeting_sent` + `voice_first_audio` → 链路通
  - `voice_server_error code=… body=…` → 火山返回的错误原文
  - `voice_connect_failed` → 鉴权或网络

## 7. 已知限制

- 「暂停说话」期间后端改发静音保活（否则服务端判空闲超时）；
- 暂无面试报告/评分（原批量评分随旧方案删除），需要时可基于 550/451 文本落库后重做；
- 用户说话时麦克风会持续上行，建议戴耳机避免回声被识别。
