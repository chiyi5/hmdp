package com.hmdp.service;

import com.hmdp.entity.Blog;
import com.baomidou.mybatisplus.extension.service.IService;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmdp.dto.Result;
import java.util.List;

/**
 * <p>
 *  服务类
 * </p>
 *
 * @author 虎哥
 * @since 2021-12-22
 */
public interface IBlogService extends IService<Blog> {

    Result likeBlog(Long id);

    Result favoriteBlog(Long id);

    /** 填充作者昵称/头像与当前用户是否已点赞。 */
    void fillBlogMeta(List<Blog> records);

    /** 热门博客分页查询。 */
    Page<Blog> queryHotBlog(Integer current);
}
