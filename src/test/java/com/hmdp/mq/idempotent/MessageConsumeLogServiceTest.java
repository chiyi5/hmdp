package com.hmdp.mq.idempotent;

import com.hmdp.mapper.MessageConsumeLogMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MessageConsumeLogServiceTest {

    @Mock
    private MessageConsumeLogMapper mapper;

    @InjectMocks
    private MessageConsumeLogService service;

    @Test
    void firstInsertReturnsTrue() {
        when(mapper.insert("event-1", "group-1")).thenReturn(1);
        assertTrue(service.tryInsert("event-1", "group-1"));
    }

    @Test
    void duplicateInsertReturnsFalse() {
        when(mapper.insert("event-1", "group-1"))
                .thenThrow(new DuplicateKeyException("PRIMARY"));
        assertFalse(service.tryInsert("event-1", "group-1"));
    }

    @Test
    void existsChecksCompositeKey() {
        when(mapper.count("event-1", "group-1")).thenReturn(1);
        assertTrue(service.exists("event-1", "group-1"));
        assertFalse(service.exists(null, "group-1"));
    }
}
