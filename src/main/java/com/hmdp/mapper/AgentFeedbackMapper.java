package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.AgentFeedback;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface AgentFeedbackMapper extends BaseMapper<AgentFeedback> {

    @Select("SELECT * FROM tb_agent_feedback WHERE user_id = #{userId} AND message_id = #{messageId} LIMIT 1")
    AgentFeedback findByUserAndMessage(@Param("userId") Long userId, @Param("messageId") String messageId);

    @Delete("DELETE FROM tb_agent_feedback WHERE session_id = #{sessionId}")
    int deleteBySession(@Param("sessionId") String sessionId);
}
