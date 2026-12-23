package com.hmdp.agent;

import com.hmdp.entity.AgentMessage;
import com.hmdp.entity.AgentSession;
import com.hmdp.mapper.AgentMessageMapper;
import com.hmdp.mapper.AgentSessionMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgentSessionServiceTest {

    @Mock
    private AgentSessionMapper sessionMapper;

    @Mock
    private AgentMessageMapper messageMapper;

    @InjectMocks
    private AgentSessionService service;

    @Test
    void createsSessionWhenIdMissing() {
        when(sessionMapper.insert(any(AgentSession.class))).thenReturn(1);

        AgentSession session = service.ensureSession(1L, null,
                "这是一个很长很长的问题，用来验证会话标题会被截断到三十个字符以内");

        assertTrue(session.getSessionId().startsWith("s-"));
        assertEquals(1L, session.getUserId());
        assertTrue(session.getTitle().length() <= 30);
        assertEquals(1, session.getStatus());
    }

    @Test
    void rejectsOtherUsersSession() {
        AgentSession session = new AgentSession().setSessionId("s-1").setUserId(2L);
        when(sessionMapper.selectOne(any())).thenReturn(session);

        assertThrows(AgentForbiddenException.class, () -> service.ensureSession(1L, "s-1", "hi"));
        assertThrows(AgentForbiddenException.class, () -> service.history(1L, "s-1", 10));
    }

    @Test
    void missingSessionIsForbiddenNotLeaked() {
        when(sessionMapper.selectOne(any())).thenReturn(null);
        assertThrows(AgentForbiddenException.class, () -> service.ensureSession(1L, "s-404", "hi"));
    }

    @Test
    void savesAssistantMessageAndTouchesSession() {
        when(messageMapper.insert(any(AgentMessage.class))).thenReturn(1);

        AgentMessage message = service.saveAssistantMessage("m-1", "s-1", 1L,
                "回答", 10, 20);

        assertEquals("m-1", message.getMessageId());
        assertEquals("assistant", message.getRole());
        assertEquals(10, message.getTokenIn());
        verify(sessionMapper).update(any(AgentSession.class), any());
    }

    @Test
    void historyReturnsOwnedMessages() {
        AgentSession session = new AgentSession().setSessionId("s-1").setUserId(1L);
        when(sessionMapper.selectOne(any())).thenReturn(session);
        when(messageMapper.listBySession(eq("s-1"), anyInt()))
                .thenReturn(Collections.singletonList(new AgentMessage().setMessageId("m-1")));

        List<AgentMessage> messages = service.history(1L, "s-1", 10);
        assertEquals(1, messages.size());
    }

    @Test
    void listSessionsCapsAtFifty() {
        when(sessionMapper.listByUser(eq(1L), eq(50))).thenReturn(Collections.emptyList());
        assertTrue(service.listSessions(1L).isEmpty());
        ArgumentCaptor<Long> user = ArgumentCaptor.forClass(Long.class);
        verify(sessionMapper).listByUser(user.capture(), eq(50));
        assertEquals(1L, user.getValue());
    }
}
