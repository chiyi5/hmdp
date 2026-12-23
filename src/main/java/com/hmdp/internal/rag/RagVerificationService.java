package com.hmdp.internal.rag;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hmdp.entity.Blog;
import com.hmdp.entity.BlogComments;
import com.hmdp.internal.api.InternalApiException;
import com.hmdp.internal.api.InternalErrorCode;
import com.hmdp.mapper.BlogCommentsMapper;
import com.hmdp.mapper.BlogMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * RAG 验收辅助（仅管理端）。
 *
 * 原项目没有评论写接口，若本地库没有评论数据，就无法端到端验证“评论变更 → 索引”链路。
 * 这里提供受 ADMIN_TOKEN 保护的临时评论创建/删除，供 verify-m5.ps1 取证后清理；
 * 不参与用户业务，也不在普通请求路径上暴露。
 */
@Slf4j
@Service
public class RagVerificationService {

    @Resource
    private BlogMapper blogMapper;

    @Resource
    private BlogCommentsMapper blogCommentsMapper;

    @Resource
    private ContentChangePublisher contentChangePublisher;

    public Map<String, Object> createComment(String marker) {
        List<Blog> blogs = blogMapper.selectList(new QueryWrapper<Blog>()
                .isNotNull("shop_id")
                .orderByAsc("id")
                .last("LIMIT 1"));
        if (blogs.isEmpty()) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT,
                    "没有可用于验证的博客（tb_blog 无 shop_id）");
        }
        Blog blog = blogs.get(0);
        LocalDateTime now = LocalDateTime.now();
        BlogComments comment = new BlogComments()
                .setUserId(1L)
                .setBlogId(blog.getId())
                .setParentId(0L)
                .setAnswerId(0L)
                .setContent(marker == null || marker.trim().isEmpty()
                        ? "M5 验收评论：招牌菜味道不错" : marker.trim())
                .setLiked(0)
                .setStatus(false)
                .setCreateTime(now)
                .setUpdateTime(now);
        blogCommentsMapper.insert(comment);
        contentChangePublisher.publish(InternalRagService.DOC_COMMENT, blog.getShopId(), "UPSERT");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("commentId", comment.getId());
        result.put("blogId", blog.getId());
        result.put("shopId", blog.getShopId());
        log.info("RAG 验收评论已创建 commentId={} shopId={}", comment.getId(), blog.getShopId());
        return result;
    }

    public Map<String, Object> deleteComment(Long commentId) {
        BlogComments comment = blogCommentsMapper.selectById(commentId);
        Map<String, Object> result = new LinkedHashMap<>();
        if (comment == null) {
            result.put("deleted", false);
            return result;
        }
        Blog blog = blogMapper.selectById(comment.getBlogId());
        blogCommentsMapper.deleteById(commentId);
        if (blog != null && blog.getShopId() != null) {
            // 重新索引该店铺的评论聚合；若已无评论，Python 会按 404 删除对应向量
            contentChangePublisher.publish(InternalRagService.DOC_COMMENT, blog.getShopId(), "UPSERT");
        }
        result.put("deleted", true);
        result.put("commentId", commentId);
        result.put("shopId", blog == null ? null : blog.getShopId());
        log.info("RAG 验收评论已删除 commentId={}", commentId);
        return result;
    }
}
