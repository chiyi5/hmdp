package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.AgentMessage;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface AgentMessageMapper extends BaseMapper<AgentMessage> {

    @Select("SELECT * FROM tb_agent_message WHERE session_id = #{sessionId} "
            + "ORDER BY created_at ASC, id ASC LIMIT #{limit}")
    List<AgentMessage> listBySession(@Param("sessionId") String sessionId, @Param("limit") int limit);
}
