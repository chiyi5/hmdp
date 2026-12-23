package com.hmdp.service.impl;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.hmdp.dto.Result;
import com.hmdp.dto.UserDTO;
import com.hmdp.entity.Blog;
import com.hmdp.entity.User;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.profile.UserBehaviorPublisher;
import com.hmdp.service.IBlogService;
import com.hmdp.service.IUserService;
import com.hmdp.utils.SystemConstants;
import com.hmdp.utils.UserHolder;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.Arrays;
import java.util.List;

import static com.hmdp.utils.RedisConstants.BLOG_FAVORITE_KEY;
import static com.hmdp.utils.RedisConstants.BLOG_LIKED_COUNT_KEY;
import static com.hmdp.utils.RedisConstants.BLOG_LIKED_KEY;

/**
 * 探店博客服务：点赞/收藏使用 Redis SET 记忆状态，Lua 脚本原子完成
 * 「判断 -> 更新SET -> 更新计数器」，避免高并发下的状态不一致。
 */
@Service
public class BlogServiceImpl extends ServiceImpl<BlogMapper, Blog> implements IBlogService {

    @Resource
    private StringRedisTemplate stringRedisTemplate;
    @Resource
    private IUserService userService;
    @Resource
    private UserBehaviorPublisher userBehaviorPublisher;

    /** 点赞切换原子脚本：返回 1 点赞，-1 取消 */
    private static final RedisScript<Long> LIKE_TOGGLE_SCRIPT = new DefaultRedisScript<>(
            "local likedKey = KEYS[1]\n" +
            "local countKey = KEYS[2]\n" +
            "local userId = ARGV[1]\n" +
            "if (redis.call('sismember', likedKey, userId) == 1) then\n" +
            "  redis.call('srem', likedKey, userId)\n" +
            "  redis.call('decr', countKey)\n" +
            "  return -1\n" +
            "else\n" +
            "  redis.call('sadd', likedKey, userId)\n" +
            "  redis.call('incr', countKey)\n" +
            "  return 1\n" +
            "end",
            Long.class);

    /** 收藏切换原子脚本：返回 1 收藏，0 取消 */
    private static final RedisScript<Long> FAVORITE_TOGGLE_SCRIPT = new DefaultRedisScript<>(
            "if (redis.call('sismember', KEYS[1], ARGV[1]) == 1) then\n" +
            "  redis.call('srem', KEYS[1], ARGV[1])\n" +
            "  return 0\n" +
            "else\n" +
            "  redis.call('sadd', KEYS[1], ARGV[1])\n" +
            "  return 1\n" +
            "end",
            Long.class);

    @Override
    public Result likeBlog(Long id) {
        UserDTO user = UserHolder.getUser();
        if (user == null) {
            return Result.fail("请先登录");
        }
        Long userId = user.getId();
        Long op = stringRedisTemplate.execute(
                LIKE_TOGGLE_SCRIPT,
                Arrays.asList(BLOG_LIKED_KEY + id, BLOG_LIKED_COUNT_KEY + id),
                String.valueOf(userId));
        if (op != null && op > 0) {
            update().setSql("liked = liked + 1").eq("id", id).update();
        } else if (op != null) {
            update().setSql("liked = liked - 1").eq("id", id).update();
        }
        Blog blog = getById(id);
        if (op != null && op > 0 && blog != null && userBehaviorPublisher != null) {
            userBehaviorPublisher.blogLiked(userId, blog);
        }
        return Result.ok(blog == null ? null : blog.getLiked());
    }

    @Override
    public Result favoriteBlog(Long id) {
        UserDTO user = UserHolder.getUser();
        if (user == null) {
            return Result.fail("请先登录");
        }
        Long op = stringRedisTemplate.execute(
                FAVORITE_TOGGLE_SCRIPT,
                Arrays.asList(BLOG_FAVORITE_KEY + id),
                String.valueOf(user.getId()));
        boolean favorited = op != null && op > 0;
        if (favorited && userBehaviorPublisher != null) {
            Blog blog = getById(id);
            if (blog != null) {
                userBehaviorPublisher.blogFavorited(user.getId(), blog);
            }
        }
        return Result.ok(favorited);
    }

    /** 填充查询结果：作者昵称、头像，以及当前用户是否已点赞。 */
    public void fillBlogMeta(List<Blog> records) {
        UserDTO current = UserHolder.getUser();
        for (Blog blog : records) {
            User user = userService.getById(blog.getUserId());
            if (user != null) {
                blog.setName(user.getNickName());
                blog.setIcon(user.getIcon());
            }
            blog.setIsLike(current != null && Boolean.TRUE.equals(
                    stringRedisTemplate.opsForSet().isMember(BLOG_LIKED_KEY + blog.getId(), String.valueOf(current.getId()))));
        }
    }

    public Page<Blog> queryHotBlog(Integer current) {
        Page<Blog> page = query().orderByDesc("liked")
                .page(new Page<>(current, SystemConstants.MAX_PAGE_SIZE));
        fillBlogMeta(page.getRecords());
        return page;
    }
}
