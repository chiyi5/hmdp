package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.AgentToolAudit;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

public interface AgentToolAuditMapper extends BaseMapper<AgentToolAudit> {

    @Select("SELECT * FROM tb_agent_tool_audit WHERE trace_id = #{traceId} "
            + "ORDER BY created_at ASC LIMIT #{limit}")
    List<AgentToolAudit> findByTraceId(@Param("traceId") String traceId, @Param("limit") int limit);

    @Select("SELECT * FROM tb_agent_tool_audit WHERE action_id = #{actionId} "
            + "ORDER BY created_at ASC LIMIT #{limit}")
    List<AgentToolAudit> findByActionId(@Param("actionId") String actionId, @Param("limit") int limit);

    @Delete("DELETE FROM tb_agent_tool_audit WHERE created_at < #{cutoff}")
    int deleteOlderThan(@Param("cutoff") LocalDateTime cutoff);
}
