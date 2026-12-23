package com.hmdp.internal.rag;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.hmdp.entity.Blog;
import com.hmdp.entity.RagFaq;
import com.hmdp.entity.Shop;
import com.hmdp.internal.api.InternalApiException;
import com.hmdp.internal.dto.RagDocDto;
import com.hmdp.internal.dto.RagDocPage;
import com.hmdp.mapper.BlogMapper;
import com.hmdp.mapper.RagDocumentMapper;
import com.hmdp.mapper.RagFaqMapper;
import com.hmdp.mapper.ShopMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InternalRagServiceTest {

    @Mock
    private ShopMapper shopMapper;
    @Mock
    private BlogMapper blogMapper;
    @Mock
    private RagFaqMapper ragFaqMapper;
    @Mock
    private RagDocumentMapper ragDocumentMapper;

    @InjectMocks
    private InternalRagService service;

    @Test
    void shopDocsContainSearchableFieldsAndMetadata() {
        ReflectionTestUtils.setField(service, "city", "上海");
        Shop shop = new Shop()
                .setId(12L)
                .setName("蜀香园")
                .setTypeId(3L)
                .setArea("陆家嘴")
                .setAddress("某路 1 号")
                .setAvgPrice(88L)
                .setScore(48)
                .setOpenHours("10:00-22:00")
                .setSold(100)
                .setComments(20)
                .setUpdateTime(LocalDateTime.of(2026, 11, 24, 10, 0));
        Page<Shop> page = new Page<>(1, 10);
        page.setRecords(Collections.singletonList(shop));
        page.setTotal(1);
        when(shopMapper.selectPage(any(), any())).thenReturn(page);

        RagDocPage result = service.docs("shop", null, 1, 10);

        assertEquals(1, result.getItems().size());
        assertFalse(result.isHasMore());
        RagDocDto doc = result.getItems().get(0);
        assertEquals("shop", doc.getDocType());
        assertEquals(12L, doc.getSourceId());
        assertEquals("2026-11-24T10:00:00", doc.getUpdatedAt());
        assertTrue(doc.getContent().contains("蜀香园"));
        assertTrue(doc.getContent().contains("人均：88 元"));
        assertEquals("上海", doc.getMeta().get("city"));
        assertEquals(4.8, doc.getMeta().get("score"));
    }

    @Test
    void faqDocsUseQuestionAsTitle() {
        RagFaq faq = new RagFaq()
                .setId(4L)
                .setQuestion("券怎么用？")
                .setAnswer("结算时选择可用券。")
                .setCategory("voucher")
                .setStatus(1)
                .setUpdatedAt(LocalDateTime.of(2026, 11, 24, 9, 0));
        Page<RagFaq> page = new Page<>(1, 10);
        page.setRecords(Collections.singletonList(faq));
        page.setTotal(1);
        when(ragFaqMapper.selectPage(any(), any())).thenReturn(page);

        RagDocPage result = service.docs("faq", null, 1, 10);
        assertEquals("券怎么用？", result.getItems().get(0).getMeta().get("title"));
        assertEquals("voucher", result.getItems().get(0).getMeta().get("category"));
    }

    @Test
    void rejectsUnknownTypeAndBadPaging() {
        assertThrows(InternalApiException.class, () -> service.docs("video", null, 1, 10));
        assertThrows(InternalApiException.class, () -> service.docs("shop", null, 0, 10));
        assertThrows(InternalApiException.class, () -> service.docs("shop", null, 1, 201));
        assertThrows(InternalApiException.class,
                () -> service.docs("shop", "not-a-time", 1, 10));
    }

    @Test
    void singleDocReturnsNullWhenSourceMissing() {
        when(shopMapper.selectById(99L)).thenReturn(null);
        assertEquals(null, service.doc("shop", 99L));
    }

    @Test
    void commentDocsCarryShopNameSoUsersCanSearchByName() {
        when(ragDocumentMapper.selectCommentGroup(12L)).thenReturn(group(12L));
        when(ragDocumentMapper.selectCommentGroups(any(), anyInt(), anyInt()))
                .thenReturn(Collections.singletonList(group(12L)));
        when(ragDocumentMapper.countCommentGroups(any())).thenReturn(1L);
        when(ragDocumentMapper.selectCommentsByShops(any())).thenReturn(Collections.singletonList(comment(12L)));
        when(shopMapper.selectBatchIds(any()))
                .thenReturn(Collections.singletonList(new Shop().setId(12L).setName("蜀香园")));

        for (RagDocDto doc : new RagDocDto[]{
                service.docs("comment", null, 1, 10).getItems().get(0), service.doc("comment", 12L)}) {
            assertTrue(doc.getContent().startsWith("店铺：蜀香园（ID 12）的用户评价："));
            assertTrue(doc.getContent().contains("水煮鱼量大味足"));
            assertEquals("蜀香园（ID 12）的用户评价", doc.getMeta().get("title"));
        }
    }

    @Test
    void commentDocFallsBackToIdWhenShopMissing() {
        when(ragDocumentMapper.selectCommentGroup(12L)).thenReturn(group(12L));
        when(ragDocumentMapper.selectCommentsByShops(any())).thenReturn(Collections.singletonList(comment(12L)));
        when(shopMapper.selectBatchIds(any())).thenReturn(Collections.emptyList());

        assertTrue(service.doc("comment", 12L).getContent().startsWith("店铺：ID 12的用户评价："));
    }

    @Test
    void blogDocsCarryShopNameAndTolerateMissingShopId() {
        Blog linked = new Blog().setId(1L).setShopId(12L).setTitle("周末探店").setContent("值得再来");
        Blog orphan = new Blog().setId(2L).setTitle("随笔").setContent("无店铺");
        Page<Blog> page = new Page<>(1, 10);
        page.setRecords(Arrays.asList(linked, orphan));
        page.setTotal(2);
        when(blogMapper.selectPage(any(), any())).thenReturn(page);
        when(blogMapper.selectById(2L)).thenReturn(orphan);
        when(shopMapper.selectBatchIds(any()))
                .thenReturn(Collections.singletonList(new Shop().setId(12L).setName("蜀香园")));

        RagDocPage result = service.docs("blog", null, 1, 10);

        assertTrue(result.getItems().get(0).getContent().contains("关联店铺：蜀香园（ID 12）"));
        assertTrue(result.getItems().get(1).getContent().contains("关联店铺：未知"));
        assertTrue(service.doc("blog", 2L).getContent().contains("关联店铺：未知"));
    }

    private RagDocumentMapper.CommentGroupRow group(Long shopId) {
        RagDocumentMapper.CommentGroupRow row = new RagDocumentMapper.CommentGroupRow();
        row.setShopId(shopId);
        row.setTotalComments(1);
        row.setUpdatedAt(LocalDateTime.of(2026, 11, 24, 10, 0));
        return row;
    }

    private RagDocumentMapper.CommentRow comment(Long shopId) {
        RagDocumentMapper.CommentRow row = new RagDocumentMapper.CommentRow();
        row.setShopId(shopId);
        row.setContent("水煮鱼量大味足");
        row.setLiked(3);
        return row;
    }
}
