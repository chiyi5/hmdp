package com.hmdp.mapper;

import com.hmdp.entity.OutboxMessage;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;
import java.util.List;

@Mapper
public interface OutboxMapper {

    @Insert("INSERT IGNORE INTO tb_outbox(event_id, topic, tag, payload, status, retry_count) "
            + "VALUES(#{eventId}, #{topic}, #{tag}, #{payload}, 0, 0)")
    int insertIgnore(OutboxMessage message);

    @Select("SELECT * FROM tb_outbox WHERE status = 0 "
            + "AND (next_retry_at IS NULL OR next_retry_at <= NOW()) "
            + "ORDER BY id LIMIT #{limit}")
    List<OutboxMessage> findPending(@Param("limit") int limit);

    @Update("UPDATE tb_outbox SET status = 1 WHERE id = #{id} AND status = 0")
    int markSent(@Param("id") Long id);

    @Update("UPDATE tb_outbox SET status = #{status}, retry_count = retry_count + 1, "
            + "next_retry_at = #{nextRetryAt} WHERE id = #{id} AND status = 0")
    int scheduleRetry(@Param("id") Long id,
                      @Param("status") int status,
                      @Param("nextRetryAt") LocalDateTime nextRetryAt);

    @Select("SELECT COUNT(1) FROM tb_outbox WHERE status = 0")
    long countPending();

    @Select("SELECT * FROM tb_outbox WHERE event_id = #{eventId}")
    OutboxMessage findByEventId(@Param("eventId") String eventId);
}
