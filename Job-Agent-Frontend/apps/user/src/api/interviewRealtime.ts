import { request } from "./request";
import type { MockInterviewSessionInfo } from "./types";

/**
 * 功能: 实时模拟面试的 REST 接口。
 *
 * 说明：对话走 WebSocket，只有"建会话/拿连接参数"走 HTTP。
 */

export interface RealtimeInfo {
  sessionId: number;
  /** WS 路径，后端固定 /ws/interview。 */
  path: string;
  /** Sa-Token，浏览器 WS 不能带 Header，只能放 query。 */
  token: string;
  /** 静音判定毫秒，前端 VAD 使用。 */
  silenceMs: number;
  /** 单题回答上限秒数。 */
  maxAnswerSeconds: number;
}

/** 开始一场实时面试（复用后端 AI 出题）。 */
export function startRealtimeInterview(data: {
  resumeId: number | string;
  jobId?: number | string;
  questionCount?: number;
}) {
  return request<MockInterviewSessionInfo>("/front/interview/realtime/start", {
    method: "POST",
    body: JSON.stringify(data)
  });
}

/** 获取建立 WS 所需的 token 与参数。 */
export function getRealtimeInfo(sessionId: number | string) {
  return request<RealtimeInfo>(`/front/interview/realtime/${sessionId}/rt-info`);
}
