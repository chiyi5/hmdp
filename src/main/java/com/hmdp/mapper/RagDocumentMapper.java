package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.RagDocument;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

public interface RagDocumentMapper extends BaseMapper<RagDocument> {

    @Select("SELECT * FROM tb_rag_document WHERE doc_type = #{docType} AND source_id = #{sourceId}")
    RagDocument selectByTypeSource(@Param("docType") String docType, @Param("sourceId") Long sourceId);

    /**
     * 评论按店铺聚合的分页键：返回每个店铺最近一条评论时间与评论数。
     * 只取正常状态（status=0）的评论。
     */
    @Select("<script>"
            + "SELECT b.shop_id AS shopId, MAX(COALESCE(c.update_time, c.create_time)) AS updatedAt, "
            + "COUNT(*) AS totalComments "
            + "FROM tb_blog_comments c JOIN tb_blog b ON c.blog_id = b.id "
            + "WHERE COALESCE(c.status, 0) = 0 "
            + "<if test='after != null'>AND COALESCE(c.update_time, c.create_time) &gt; #{after} </if>"
            + "GROUP BY b.shop_id "
            + "ORDER BY MAX(COALESCE(c.update_time, c.create_time)) ASC, b.shop_id ASC "
            + "LIMIT #{limit} OFFSET #{offset}"
            + "</script>")
    List<CommentGroupRow> selectCommentGroups(@Param("after") LocalDateTime after,
                                              @Param("limit") int limit,
                                              @Param("offset") int offset);

    @Select("<script>"
            + "SELECT COUNT(DISTINCT b.shop_id) FROM tb_blog_comments c JOIN tb_blog b ON c.blog_id = b.id "
            + "WHERE COALESCE(c.status, 0) = 0 "
            + "<if test='after != null'>AND COALESCE(c.update_time, c.create_time) &gt; #{after} </if>"
            + "</script>")
    long countCommentGroups(@Param("after") LocalDateTime after);

    @Select("SELECT b.shop_id AS shopId, MAX(COALESCE(c.update_time, c.create_time)) AS updatedAt, "
            + "COUNT(*) AS totalComments "
            + "FROM tb_blog_comments c JOIN tb_blog b ON c.blog_id = b.id "
            + "WHERE COALESCE(c.status, 0) = 0 AND b.shop_id = #{shopId} GROUP BY b.shop_id")
    CommentGroupRow selectCommentGroup(@Param("shopId") Long shopId);

    @Select("<script>"
            + "SELECT c.id AS id, b.shop_id AS shopId, c.content AS content, c.liked AS liked, "
            + "c.create_time AS createTime "
            + "FROM tb_blog_comments c JOIN tb_blog b ON c.blog_id = b.id "
            + "WHERE COALESCE(c.status, 0) = 0 AND b.shop_id IN "
            + "<foreach collection='shopIds' item='shopId' open='(' separator=',' close=')'>#{shopId}</foreach> "
            + "ORDER BY c.create_time DESC"
            + "</script>")
    List<CommentRow> selectCommentsByShops(@Param("shopIds") List<Long> shopIds);

    /** 评论聚合行 */
    class CommentGroupRow {
        private Long shopId;
        private LocalDateTime updatedAt;
        private Integer totalComments;

        public Long getShopId() {
            return shopId;
        }

        public void setShopId(Long shopId) {
            this.shopId = shopId;
        }

        public LocalDateTime getUpdatedAt() {
            return updatedAt;
        }

        public void setUpdatedAt(LocalDateTime updatedAt) {
            this.updatedAt = updatedAt;
        }

        public Integer getTotalComments() {
            return totalComments;
        }

        public void setTotalComments(Integer totalComments) {
            this.totalComments = totalComments;
        }
    }

    /** 评论明细行 */
    class CommentRow {
        private Long id;
        private Long shopId;
        private String content;
        private Integer liked;
        private LocalDateTime createTime;

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public Long getShopId() {
            return shopId;
        }

        public void setShopId(Long shopId) {
            this.shopId = shopId;
        }

        public String getContent() {
            return content;
        }

        public void setContent(String content) {
            this.content = content;
        }

        public Integer getLiked() {
            return liked;
        }

        public void setLiked(Integer liked) {
            this.liked = liked;
        }

        public LocalDateTime getCreateTime() {
            return createTime;
        }

        public void setCreateTime(LocalDateTime createTime) {
            this.createTime = createTime;
        }
    }
}
