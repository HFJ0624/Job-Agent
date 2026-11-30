package com.job.agent.model.observability;

import com.job.enums.AgentObservationErrorCategory;
import com.job.enums.AgentObservationEventType;
import com.job.enums.AgentObservationStatus;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 作者: hfj
 * 功能: Agent 统一观测事件写入参数
 * 日期: 2026/6/22
 */
@Data
@Builder
public class AgentObservationRecord {

    /** 链路追踪ID，整条对话/任务链路唯一标识 */
    private String traceId;

    /** 跨度ID，当前这一次观测事件的span标识 */
    private String spanId;

    /** 父跨度ID，用于构建调用层级关系，根节点为空 */
    private String parentSpanId;

    /** 用户ID */
    private Long userId;

    /** 会话ID，一次用户对话的唯一编号 */
    private Long conversationId;

    /** Agent任务规划ID，对应一套执行计划 */
    private Long planId;

    /** 步骤ID，当前plan下的单个执行步骤编号 */
    private Long stepId;

    /** 场景编码，区分业务场景，如rag、chat、tool_call等 */
    private String sceneCode;

    /** 意图编码，识别到的用户意图标识 */
    private String intentCode;

    /** 观测事件类型，枚举：如LLM调用、工具调用、计划生成、结果返回等 */
    private AgentObservationEventType eventType;

    /** 事件名称，可读事件描述名 */
    private String eventName;

    /** 事件状态枚举：成功/失败/超时等 */
    private AgentObservationStatus status;

    /** 错误分类枚举，区分是模型错误、工具错误、业务错误等 */
    private AgentObservationErrorCategory errorCategory;

    /** 错误码，标准化错误标识 */
    private String errorCode;

    /** 错误信息，原始异常文案 */
    private String errorMsg;

    /** 模型编码，调用的大模型标识，如gpt-4o、qwen等 */
    private String modelCode;

    /** 工具名称，当前调用的工具名（函数名） */
    private String toolName;

    /** 输入token数（prompt） */
    private Integer inputTokens;

    /** 输出token数（completion） */
    private Integer outputTokens;

    /** 总token数 = input + output */
    private Integer totalTokens;

    /** 本次事件总消耗费用 */
    private BigDecimal totalCost;

    /** 耗时，单位毫秒 */
    private Long durationMs;

    /** 请求快照，原始请求报文/参数，用于排查问题 */
    private Object requestSnapshot;

    /** 响应快照，原始返回结果，用于排查问题 */
    private Object responseSnapshot;
}
