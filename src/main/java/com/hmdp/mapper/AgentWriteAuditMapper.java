package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.AgentWriteAudit;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

public interface AgentWriteAuditMapper extends BaseMapper<AgentWriteAudit> {

    @Select("SELECT * FROM tb_agent_write_audit WHERE trace_id = #{traceId} "
            + "ORDER BY created_at ASC LIMIT #{limit}")
    List<AgentWriteAudit> findByTraceId(@Param("traceId") String traceId, @Param("limit") int limit);

    @Select("SELECT * FROM tb_agent_write_audit WHERE action_id = #{actionId} "
            + "ORDER BY created_at ASC LIMIT #{limit}")
    List<AgentWriteAudit> findByActionId(@Param("actionId") String actionId, @Param("limit") int limit);

    @Select("SELECT * FROM tb_agent_write_audit WHERE action_id = #{actionId} AND tool = #{tool} LIMIT 1")
    AgentWriteAudit findByActionAndTool(@Param("actionId") String actionId, @Param("tool") String tool);

    @Delete("DELETE FROM tb_agent_write_audit WHERE created_at < #{cutoff}")
    int deleteOlderThan(@Param("cutoff") LocalDateTime cutoff);
}
