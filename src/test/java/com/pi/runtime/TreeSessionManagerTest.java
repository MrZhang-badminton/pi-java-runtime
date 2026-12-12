package com.pi.runtime;

import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.session.SessionEntry;
import com.pi.runtime.session.TreeSessionManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class TreeSessionManagerTest {

    @Test
    void testJsonlPersistenceReloadAndBranching(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("session.jsonl");
        TreeSessionManager sm = new TreeSessionManager(file);

        SessionEntry e1 = sm.appendMessage(AgentMessage.user("turn 1"));
        SessionEntry e2 = sm.appendMessage(AgentMessage.assistant(
                "reply 1",
                Collections.<AgentMessage.ToolCall>emptyList(),
                AgentMessage.StopReason.STOP,
                null));
        sm.appendMessage(AgentMessage.user("turn 2a"));

        sm.branchFrom(e2.getId());
        sm.appendMessage(AgentMessage.user("turn 2b"));

        List<AgentMessage> branchMsgs = sm.buildContextMessages();
        assertEquals(3, branchMsgs.size());
        assertEquals("turn 1", branchMsgs.get(0).getText());
        assertEquals("reply 1", branchMsgs.get(1).getText());
        assertEquals("turn 2b", branchMsgs.get(2).getText());

        TreeSessionManager reloaded = new TreeSessionManager(file);
        assertEquals(3, reloaded.buildContextMessages().size());
        assertEquals("turn 2b", reloaded.buildContextMessages().get(2).getText());
        assertNotNull(e1.getId());
    }

    @Test
    void testCompactionEntryRebuildsContextWithRetainedTail() throws Exception {
        TreeSessionManager sm = new TreeSessionManager(null);
        sm.appendMessage(AgentMessage.user("old 1"));
        sm.appendMessage(AgentMessage.assistant(
                "old reply 1",
                Collections.<AgentMessage.ToolCall>emptyList(),
                AgentMessage.StopReason.STOP,
                null));

        AgentMessage tailMsg = AgentMessage.user("recent tail");
        sm.appendCompaction(
                "## Goal\nKeep going",
                5000,
                Collections.singletonList(tailMsg),
                Collections.singletonList("a.java"),
                Collections.singletonList("b.java"));
        sm.appendMessage(AgentMessage.user("new turn"));

        List<AgentMessage> ctx = sm.buildContextMessages();
        assertEquals(3, ctx.size());
        assertEquals(AgentMessage.Role.COMPACTION_SUMMARY, ctx.get(0).getRole());
        assertEquals("recent tail", ctx.get(1).getText());
        assertEquals("new turn", ctx.get(2).getText());
    }
}
