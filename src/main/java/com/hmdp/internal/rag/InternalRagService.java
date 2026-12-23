package com.hmdp.internal.rag;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmdp.entity.Blog;
import com.hmdp.entity.RagFaq;
import com.hmdp.entity.Shop;
import com.hmdp.internal.api.InternalApiException;
import com.hmdp.internal.api.InternalErrorCode;
import com.hmdp.internal.dto.RagDocDto;
import com.hmdp.internal.dto.RagDocPage;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.mapper.RagDocumentMapper;
import com.hmdp.mapper.RagFaqMapper;
import com.hmdp.mapper.ShopMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * RAG 批量取数（M5-02）。
 *
 * 只读、分页、按更新时间增量；把业务字段拼成稳定可读的正文，
 * 切分与向量化全部在 Python 侧，Java 不感知 token 与向量。
 */
@Service
public class InternalRagService {

    public static final String DOC_SHOP = "shop";
    public static final String DOC_BLOG = "blog";
    public static final String DOC_COMMENT = "comment";
    public static final String DOC_FAQ = "faq";
    public static final List<String> DOC_TYPES = Collections.unmodifiableList(
            java.util.Arrays.asList(DOC_SHOP, DOC_BLOG, DOC_COMMENT, DOC_FAQ));

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    private static final int MAX_PAGE_SIZE = 200;
    private static final int MAX_COMMENTS_PER_SHOP = 100;

    @Value("${hmdp.rag.city:上海}")
    private String city;

    @Resource
    private ShopMapper shopMapper;

    @Resource
    private BlogMapper blogMapper;

    @Resource
    private RagFaqMapper ragFaqMapper;

    @Resource
    private RagDocumentMapper ragDocumentMapper;

    public RagDocPage docs(String docType, String updatedAfter, int page, int size) {
        String type = normalizeType(docType);
        if (page < 1) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "page 必须 >= 1");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT,
                    "size 必须在 1-" + MAX_PAGE_SIZE + " 之间");
        }
        LocalDateTime after = parseUpdatedAfter(updatedAfter);
        switch (type) {
            case DOC_SHOP:
                return shops(after, page, size);
            case DOC_BLOG:
                return blogs(after, page, size);
            case DOC_COMMENT:
                return comments(after, page, size);
            case DOC_FAQ:
                return faqs(after, page, size);
            default:
                throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "不支持的 docType");
        }
    }

    /**
     * 单文档读取：增量同步按 sourceId 拉取，避免为了一个变更翻遍全表。
     * 返回 null 表示源文档已不存在（Python 按删除处理）。
     */
    public RagDocDto doc(String docType, Long sourceId) {
        String type = normalizeType(docType);
        if (sourceId == null || sourceId <= 0) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "sourceId 必须为正整数");
        }
        switch (type) {
            case DOC_SHOP: {
                Shop shop = shopMapper.selectById(sourceId);
                if (shop == null) {
                    return null;
                }
                RagDocDto doc = base(DOC_SHOP, shop.getId(), shop.getUpdateTime());
                doc.setContent(shopContent(shop));
                Map<String, Object> meta = doc.getMeta();
                meta.put("title", shop.getName());
                meta.put("shop_id", shop.getId());
                meta.put("type_id", shop.getTypeId());
                meta.put("city", city);
                meta.put("area", shop.getArea());
                meta.put("avg_price", shop.getAvgPrice());
                meta.put("score", shop.getScore() == null ? null : shop.getScore() / 10.0);
                return doc;
            }
            case DOC_BLOG: {
                Blog blog = blogMapper.selectById(sourceId);
                if (blog == null) {
                    return null;
                }
                RagDocDto doc = base(DOC_BLOG, blog.getId(), blog.getUpdateTime());
                Long shopId = blog.getShopId();
                String shopName = shopNames(Collections.singletonList(shopId)).get(shopId);
                doc.setContent(blogContent(blog, shopName));
                Map<String, Object> meta = doc.getMeta();
                meta.put("title", blog.getTitle());
                meta.put("blog_id", blog.getId());
                meta.put("user_id", blog.getUserId());
                meta.put("shop_id", blog.getShopId());
                meta.put("publish_time", iso(blog.getCreateTime()));
                meta.put("liked", blog.getLiked());
                return doc;
            }
            case DOC_COMMENT: {
                RagDocumentMapper.CommentGroupRow group = ragDocumentMapper.selectCommentGroup(sourceId);
                if (group == null) {
                    return null;
                }
                List<RagDocumentMapper.CommentRow> rows =
                        ragDocumentMapper.selectCommentsByShops(Collections.singletonList(sourceId));
                if (rows.size() > MAX_COMMENTS_PER_SHOP) {
                    rows = rows.subList(0, MAX_COMMENTS_PER_SHOP);
                }
                RagDocDto doc = base(DOC_COMMENT, sourceId, group.getUpdatedAt());
                String shopName = shopNames(Collections.singletonList(sourceId)).get(sourceId);
                doc.setContent(commentContent(sourceId, shopName, rows));
                Map<String, Object> meta = doc.getMeta();
                meta.put("title", shopLabel(sourceId, shopName) + "的用户评价");
                meta.put("shop_id", sourceId);
                meta.put("comment_count", group.getTotalComments());
                meta.put("sampled_count", rows.size());
                meta.put("city", city);
                return doc;
            }
            case DOC_FAQ: {
                RagFaq faq = ragFaqMapper.selectById(sourceId);
                if (faq == null || faq.getStatus() == null || faq.getStatus() != 1) {
                    return null;
                }
                RagDocDto doc = base(DOC_FAQ, faq.getId(), faq.getUpdatedAt());
                doc.setContent(faqContent(faq));
                doc.getMeta().put("title", faq.getQuestion());
                doc.getMeta().put("category", faq.getCategory());
                return doc;
            }
            default:
                return null;
        }
    }

    private RagDocPage shops(LocalDateTime after, int page, int size) {
        QueryWrapper<Shop> wrapper = new QueryWrapper<>();
        if (after != null) {
            wrapper.ge("update_time", after);
        }
        wrapper.orderByAsc("id");
        Page<Shop> result = shopMapper.selectPage(new Page<>(page, size), wrapper);
        List<RagDocDto> items = new ArrayList<>();
        for (Shop shop : result.getRecords()) {
            RagDocDto doc = base(DOC_SHOP, shop.getId(), shop.getUpdateTime());
            doc.setContent(shopContent(shop));
            Map<String, Object> meta = doc.getMeta();
            meta.put("title", shop.getName());
            meta.put("shop_id", shop.getId());
            meta.put("type_id", shop.getTypeId());
            meta.put("city", city);
            meta.put("area", shop.getArea());
            meta.put("avg_price", shop.getAvgPrice());
            meta.put("score", shop.getScore() == null ? null : shop.getScore() / 10.0);
            items.add(doc);
        }
        return RagDocPage.of(items, page, size, result.getTotal());
    }

    private RagDocPage blogs(LocalDateTime after, int page, int size) {
        QueryWrapper<Blog> wrapper = new QueryWrapper<>();
        if (after != null) {
            wrapper.ge("update_time", after);
        }
        wrapper.orderByAsc("id");
        Page<Blog> result = blogMapper.selectPage(new Page<>(page, size), wrapper);
        List<RagDocDto> items = new ArrayList<>();
        Map<Long, String> shopNames = shopNames(result.getRecords().stream()
                .map(Blog::getShopId).collect(Collectors.toList()));
        for (Blog blog : result.getRecords()) {
            RagDocDto doc = base(DOC_BLOG, blog.getId(), blog.getUpdateTime());
            doc.setContent(blogContent(blog, shopNames.get(blog.getShopId())));
            Map<String, Object> meta = doc.getMeta();
            meta.put("title", blog.getTitle());
            meta.put("blog_id", blog.getId());
            meta.put("user_id", blog.getUserId());
            meta.put("shop_id", blog.getShopId());
            meta.put("publish_time", iso(blog.getCreateTime()));
            meta.put("liked", blog.getLiked());
            items.add(doc);
        }
        return RagDocPage.of(items, page, size, result.getTotal());
    }

    private RagDocPage comments(LocalDateTime after, int page, int size) {
        long total = ragDocumentMapper.countCommentGroups(after);
        int offset = (page - 1) * size;
        List<RagDocumentMapper.CommentGroupRow> groups =
                ragDocumentMapper.selectCommentGroups(after, size, offset);
        if (groups.isEmpty()) {
            return RagDocPage.of(Collections.emptyList(), page, size, total);
        }
        List<Long> shopIds = groups.stream()
                .map(RagDocumentMapper.CommentGroupRow::getShopId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .collect(Collectors.toList());
        Map<Long, List<RagDocumentMapper.CommentRow>> byShop = ragDocumentMapper
                .selectCommentsByShops(shopIds)
                .stream()
                .collect(Collectors.groupingBy(RagDocumentMapper.CommentRow::getShopId));
        Map<Long, String> shopNames = shopNames(shopIds);

        List<RagDocDto> items = new ArrayList<>();
        for (RagDocumentMapper.CommentGroupRow group : groups) {
            List<RagDocumentMapper.CommentRow> rows =
                    byShop.getOrDefault(group.getShopId(), Collections.emptyList());
            if (rows.size() > MAX_COMMENTS_PER_SHOP) {
                rows = rows.subList(0, MAX_COMMENTS_PER_SHOP);
            }
            RagDocDto doc = base(DOC_COMMENT, group.getShopId(), group.getUpdatedAt());
            String shopName = shopNames.get(group.getShopId());
            doc.setContent(commentContent(group.getShopId(), shopName, rows));
            Map<String, Object> meta = doc.getMeta();
            meta.put("title", shopLabel(group.getShopId(), shopName) + "的用户评价");
            meta.put("shop_id", group.getShopId());
            meta.put("comment_count", group.getTotalComments());
            meta.put("sampled_count", rows.size());
            meta.put("city", city);
            items.add(doc);
        }
        return RagDocPage.of(items, page, size, total);
    }

    private RagDocPage faqs(LocalDateTime after, int page, int size) {
        QueryWrapper<RagFaq> wrapper = new QueryWrapper<>();
        wrapper.eq("status", 1);
        if (after != null) {
            wrapper.ge("updated_at", after);
        }
        wrapper.orderByAsc("id");
        Page<RagFaq> result = ragFaqMapper.selectPage(new Page<>(page, size), wrapper);
        List<RagDocDto> items = new ArrayList<>();
        for (RagFaq faq : result.getRecords()) {
            RagDocDto doc = base(DOC_FAQ, faq.getId(), faq.getUpdatedAt());
            doc.setContent(faqContent(faq));
            doc.getMeta().put("title", faq.getQuestion());
            doc.getMeta().put("category", faq.getCategory());
            items.add(doc);
        }
        return RagDocPage.of(items, page, size, result.getTotal());
    }

    private RagDocDto base(String docType, Long sourceId, LocalDateTime updatedAt) {
        RagDocDto doc = new RagDocDto();
        doc.setDocType(docType);
        doc.setSourceId(sourceId);
        doc.setDeleted(false);
        doc.setUpdatedAt(iso(updatedAt));
        long version = updatedAt == null ? 1L
                : updatedAt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
        doc.setVersion(version);
        return doc;
    }

    private String shopContent(Shop shop) {
        StringBuilder text = new StringBuilder();
        text.append("店铺：").append(nullSafe(shop.getName())).append('\n');
        text.append("商圈：").append(nullSafe(shop.getArea()))
                .append("；地址：").append(nullSafe(shop.getAddress())).append('\n');
        text.append("人均：").append(shop.getAvgPrice() == null ? "未知" : shop.getAvgPrice() + " 元")
                .append("；评分：").append(shop.getScore() == null ? "未知" : shop.getScore() / 10.0)
                .append('\n');
        text.append("营业时间：").append(nullSafe(shop.getOpenHours())).append('\n');
        text.append("销量：").append(shop.getSold() == null ? 0 : shop.getSold())
                .append("；评价数：").append(shop.getComments() == null ? 0 : shop.getComments());
        return text.toString();
    }

    /** 用户按店名提问，评价和探店文档必须带店名，只写 ID 时关键词和向量检索都匹配不到。 */
    private Map<Long, String> shopNames(List<Long> shopIds) {
        List<Long> ids = shopIds.stream().filter(java.util.Objects::nonNull).distinct()
                .collect(Collectors.toList());
        if (ids.isEmpty()) {
            return Collections.emptyMap();
        }
        return shopMapper.selectBatchIds(ids).stream()
                .filter(shop -> shop.getName() != null)
                .collect(Collectors.toMap(Shop::getId, Shop::getName));
    }

    private String shopLabel(Long shopId, String shopName) {
        return shopName == null ? "ID " + shopId : shopName + "（ID " + shopId + "）";
    }

    private String blogContent(Blog blog, String shopName) {
        StringBuilder text = new StringBuilder();
        text.append("探店标题：").append(nullSafe(blog.getTitle())).append('\n');
        text.append("关联店铺：").append(blog.getShopId() == null ? "未知" : shopLabel(blog.getShopId(), shopName))
                .append("；点赞：").append(blog.getLiked() == null ? 0 : blog.getLiked()).append('\n');
        text.append("正文：").append(nullSafe(blog.getContent()));
        return text.toString();
    }

    private String commentContent(Long shopId, String shopName, List<RagDocumentMapper.CommentRow> rows) {
        StringBuilder text = new StringBuilder();
        text.append("店铺：").append(shopLabel(shopId, shopName)).append("的用户评价：\n");
        int index = 1;
        for (RagDocumentMapper.CommentRow row : rows) {
            if (row.getContent() == null || row.getContent().trim().isEmpty()) {
                continue;
            }
            text.append('-').append(' ').append(index++).append(". ")
                    .append(row.getContent().trim())
                    .append("（赞 ").append(row.getLiked() == null ? 0 : row.getLiked()).append("）")
                    .append('\n');
        }
        if (index == 1) {
            text.append("暂无有效评价。");
        }
        return text.toString();
    }

    private String faqContent(RagFaq faq) {
        return "问题：" + nullSafe(faq.getQuestion()) + "\n"
                + "答案：" + nullSafe(faq.getAnswer()) + "\n"
                + "分类：" + nullSafe(faq.getCategory());
    }

    private String normalizeType(String docType) {
        if (docType == null || docType.trim().isEmpty()) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT, "docType 不能为空");
        }
        String type = docType.trim().toLowerCase();
        if (!DOC_TYPES.contains(type)) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT,
                    "docType 只支持 " + String.join("/", DOC_TYPES));
        }
        return type;
    }

    private LocalDateTime parseUpdatedAfter(String updatedAfter) {
        if (updatedAfter == null || updatedAfter.trim().isEmpty()) {
            return null;
        }
        try {
            return LocalDateTime.parse(updatedAfter.trim(), ISO);
        } catch (DateTimeParseException e) {
            throw new InternalApiException(InternalErrorCode.INVALID_ARGUMENT,
                    "updatedAfter 必须是 ISO-8601 时间，例如 2026-11-24T10:00:00");
        }
    }

    private String iso(LocalDateTime time) {
        return time == null ? null : time.format(ISO);
    }

    private String nullSafe(String value) {
        return value == null ? "" : value;
    }

    /** 源数据与索引状态计数：验收脚本据此区分“源库没数据”和“查询/索引坏了”。 */
    public Map<String, Object> sourceCounts() {
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("shop", shopMapper.selectCount(null));
        counts.put("blog", blogMapper.selectCount(null));
        counts.put("commentGroups", ragDocumentMapper.countCommentGroups(null));
        counts.put("faq", ragFaqMapper.selectCount(new QueryWrapper<RagFaq>().eq("status", 1)));
        Map<String, Object> indexed = new LinkedHashMap<>();
        for (String type : DOC_TYPES) {
            indexed.put(type, ragDocumentMapper.selectCount(
                    new QueryWrapper<com.hmdp.entity.RagDocument>()
                            .eq("doc_type", type)
                            .eq("status", 1)));
        }
        counts.put("indexed", indexed);
        return counts;
    }

    /** 供管理端/测试查看索引状态（M5-11 排障）。 */
    public List<Map<String, Object>> status(String docType, int limit) {
        QueryWrapper<com.hmdp.entity.RagDocument> wrapper = new QueryWrapper<>();
        if (docType != null && !docType.trim().isEmpty()) {
            wrapper.eq("doc_type", normalizeType(docType));
        }
        wrapper.orderByDesc("updated_at").last("LIMIT " + Math.max(1, Math.min(limit, 200)));
        return ragDocumentMapper.selectList(wrapper).stream().map(doc -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("docType", doc.getDocType());
            row.put("sourceId", doc.getSourceId());
            row.put("contentHash", doc.getContentHash());
            row.put("version", doc.getVersion());
            row.put("chunkCount", doc.getChunkCount());
            row.put("status", doc.getStatus());
            row.put("updatedAt", iso(doc.getUpdatedAt()));
            return row;
        }).collect(Collectors.toList());
    }
}
