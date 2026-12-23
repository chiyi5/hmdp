package com.hmdp.internal.rag;

import com.hmdp.entity.RagDocument;
import com.hmdp.internal.api.InternalApiException;
import com.hmdp.internal.dto.RagDocStatusRequest;
import com.hmdp.mapper.RagDocumentMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RagDocumentStatusServiceTest {

    @Mock
    private RagDocumentMapper mapper;

    @InjectMocks
    private RagDocumentStatusService service;

    @Test
    void insertsNewDocumentStatus() {
        when(mapper.selectByTypeSource("shop", 12L)).thenReturn(null);
        int changed = service.upsert(Collections.singletonList(item("shop", 12L, 1)));
        assertEquals(1, changed);
        verify(mapper).insert(any(RagDocument.class));
        verify(mapper, never()).updateById(any());
    }

    @Test
    void updatesExistingStatusIdempotently() {
        when(mapper.selectByTypeSource("shop", 12L))
                .thenReturn(new RagDocument().setId(1L).setDocType("shop").setSourceId(12L));
        int changed = service.upsert(Arrays.asList(item("shop", 12L, 1), item("shop", 12L, 1)));
        assertEquals(2, changed);
        verify(mapper, never()).insert(any(RagDocument.class));
        verify(mapper, org.mockito.Mockito.times(2)).update(
                org.mockito.ArgumentMatchers.isNull(),
                any(com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper.class));
    }

    @Test
    void rejectsUnknownDocTypeAndBadHash() {
        RagDocStatusRequest badType = item("video", 12L, 1);
        assertThrows(InternalApiException.class,
                () -> service.upsert(Collections.singletonList(badType)));

        RagDocStatusRequest badHash = item("shop", 12L, 1);
        badHash.setContentHash("short");
        assertThrows(InternalApiException.class,
                () -> service.upsert(Collections.singletonList(badHash)));
    }

    @Test
    void rejectsInvalidStatusAndChunkCount() {
        RagDocStatusRequest badStatus = item("shop", 12L, 1);
        badStatus.setStatus(2);
        assertThrows(InternalApiException.class,
                () -> service.upsert(Collections.singletonList(badStatus)));

        RagDocStatusRequest badChunks = item("shop", 12L, 1);
        badChunks.setChunkCount(-1);
        assertThrows(InternalApiException.class,
                () -> service.upsert(Collections.singletonList(badChunks)));
    }

    private RagDocStatusRequest item(String docType, Long sourceId, int status) {
        RagDocStatusRequest request = new RagDocStatusRequest();
        request.setDocType(docType);
        request.setSourceId(sourceId);
        request.setContentHash("a".repeat(64));
        request.setVersion(1000L);
        request.setChunkCount(1);
        request.setStatus(status);
        return request;
    }
}
