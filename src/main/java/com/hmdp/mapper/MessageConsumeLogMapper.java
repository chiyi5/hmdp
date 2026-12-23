package com.hmdp.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 幂等日志 DAO。
 * 不用 MyBatis-Plus BaseMapper：这里只有复合主键的插入与存在性判断，手写 SQL 更直观。
 */
@Mapper
public interface MessageConsumeLogMapper {

    @Insert("INSERT INTO tb_message_consume_log(event_id, consumer_group) "
            + "VALUES(#{eventId}, #{consumerGroup})")
    int insert(@Param("eventId") String eventId, @Param("consumerGroup") String consumerGroup);

    @Select("SELECT COUNT(1) FROM tb_message_consume_log "
            + "WHERE event_id = #{eventId} AND consumer_group = #{consumerGroup}")
    int count(@Param("eventId") String eventId, @Param("consumerGroup") String consumerGroup);
}
