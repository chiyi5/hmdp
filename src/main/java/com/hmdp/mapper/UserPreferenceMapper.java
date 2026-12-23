package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.UserPreference;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface UserPreferenceMapper extends BaseMapper<UserPreference> {

    @Select("SELECT * FROM tb_user_preference WHERE user_id = #{userId} "
            + "ORDER BY weight DESC, updated_at DESC LIMIT #{limit}")
    List<UserPreference> findTop(@Param("userId") Long userId, @Param("limit") int limit);

    @Select("SELECT * FROM tb_user_preference WHERE user_id = #{userId}")
    List<UserPreference> findAllByUser(@Param("userId") Long userId);

    @Select("SELECT * FROM tb_user_preference WHERE user_id = #{userId} AND tag = #{tag} LIMIT 1")
    UserPreference findByUserAndTag(@Param("userId") Long userId, @Param("tag") String tag);

    @Delete("DELETE FROM tb_user_preference WHERE user_id = #{userId}")
    int deleteByUser(@Param("userId") Long userId);
}
