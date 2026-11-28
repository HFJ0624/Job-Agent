package com.job.common.entity.interview;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.util.Date;

/** 功能: 模拟面试逐轮对话（只存过程，不存分数）。 */
@Data
@TableName("mock_interview_turn")
public class MockInterviewTurn {

    @TableId(type = IdType.AUTO)
    private Long id;
    private Long sessionId;
    private Long userId;
    private Integer turnNo;
    private String stage;
    private Long questionId;
    private String questionText;
    private String answerText;
    private String audioUrl;
    private Integer answerMs;
    private Date createdAt;
}
