package com.job.bootstrap.application.interview.realtime;

/**
 * 功能: 流式 ASR 会话抽象。
 *
 * <p>把火山二进制协议藏在实现里，编排层只关心"开始、写音频、结束、收到文字"。</p>
 */
public interface StreamingAsrSession {

    /** 回调：中间结果（边说边出字）。 */
    interface Listener {
        void onPartial(String text);
        void onFinal(String text);
        void onError(String message);
    }

    /** 建立连接并发送首包配置。 */
    void start();

    /** 写入一段 PCM（16k/16bit/单声道）。 */
    void write(byte[] pcm);

    /** 结束：发送负序号包，等待最终结果。 */
    void finish();

    /** 立即关闭（用户取消/断线）。 */
    void close();
}
