package com.hmdp.mapper;

import com.hmdp.entity.MqAdminAudit;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface MqAdminAuditMapper {

    @Insert("INSERT INTO tb_mq_admin_audit(action, consumer_group, event_id, message_id, operator, trace_id, result) "
            + "VALUES(#{action}, #{consumerGroup}, #{eventId}, #{messageId}, #{operator}, #{traceId}, #{result})")
    int insert(MqAdminAudit audit);

    @Select("SELECT * FROM tb_mq_admin_audit WHERE consumer_group = #{group} ORDER BY id DESC LIMIT #{limit}")
    List<MqAdminAudit> findRecent(@Param("group") String group, @Param("limit") int limit);
}
