package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.AgentSession;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface AgentSessionMapper extends BaseMapper<AgentSession> {

    @Select("SELECT * FROM tb_agent_session WHERE user_id = #{userId} AND status = 1 "
            + "ORDER BY updated_at DESC LIMIT #{limit}")
    List<AgentSession> listByUser(@Param("userId") Long userId, @Param("limit") int limit);
}
