package com.hmdp.internal.rag;

import com.hmdp.entity.Blog;
import com.hmdp.entity.BlogComments;
import com.hmdp.internal.api.InternalApiException;
import com.hmdp.mapper.BlogCommentsMapper;
import com.hmdp.mapper.BlogMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RagVerificationServiceTest {

    @Mock
    private BlogMapper blogMapper;
    @Mock
    private BlogCommentsMapper blogCommentsMapper;
    @Mock
    private ContentChangePublisher contentChangePublisher;

    @InjectMocks
    private RagVerificationService service;

    @Test
    void createCommentInsertsAndPublishesContentChange() {
        Blog blog = new Blog().setId(7L).setShopId(12L);
        when(blogMapper.selectList(any())).thenReturn(Collections.singletonList(blog));
        doAnswer(invocation -> {
            BlogComments comment = invocation.getArgument(0);
            comment.setId(99L);
            return 1;
        }).when(blogCommentsMapper).insert(any(BlogComments.class));

        Map<String, Object> result = service.createComment("M5-verification-comment");

        assertEquals(99L, result.get("commentId"));
        assertEquals(12L, result.get("shopId"));
        verify(contentChangePublisher).publish(InternalRagService.DOC_COMMENT, 12L, "UPSERT");
    }

    @Test
    void createCommentWithoutBlogIsRejected() {
        when(blogMapper.selectList(any())).thenReturn(Collections.emptyList());
        assertThrows(InternalApiException.class, () -> service.createComment("x"));
    }

    @Test
    void deleteMissingCommentIsNoop() {
        when(blogCommentsMapper.selectById(99L)).thenReturn(null);
        Map<String, Object> result = service.deleteComment(99L);
        assertEquals(false, result.get("deleted"));
    }
}
