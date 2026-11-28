package com.job.bootstrap.infrastructure.persistence.interview.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.job.common.entity.interview.MockInterviewTurn;
import org.apache.ibatis.annotations.Mapper;

/** 功能: 面试轮次 Mapper。 */
@Mapper
public interface MockInterviewTurnMapper extends BaseMapper<MockInterviewTurn> {
}
