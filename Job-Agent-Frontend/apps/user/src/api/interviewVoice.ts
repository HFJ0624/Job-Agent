import { request } from "./request";

/**
 * 功能: 端到端语音面试接口。
 *
 * 说明：浏览器只连后端 /ws/interview/voice，火山 Key 不下发。
 */

export interface VoiceInfo {
  path: string;
  token: string;
  resumeId: number;
  sampleRate: number;
  /** 每包字节数（20ms / 16k / 16bit = 640）。 */
  frameBytes: number;
}

export function getVoiceInfo(resumeId: number | string) {
  return request<VoiceInfo>(`/front/interview/voice/${resumeId}/info`);
}
