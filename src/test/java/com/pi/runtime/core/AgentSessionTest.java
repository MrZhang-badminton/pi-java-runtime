package com.pi.runtime.core;

import com.pi.runtime.compaction.ContextCompactor;
import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.session.TreeSessionManager;
import com.pi.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentSessionTest {

    @Test
    void sessionPersistsMessagesSupportsBranchingAndCompaction(@TempDir Path tempDir) throws Exception {
        Path sessionFile = tempDir.resolve("session.jsonl");
        TreeSessionManager sessionManager = new TreeSessionManager(sessionFile);
        final AtomicInteger callCount = new AtomicInteger(0);

        LlmClient mockLlm = (req, onDelta, ct) -> {
            if (req.isDisableCache()) {
                return AgentMessage.assistant(
                        "## Goal\nSummary checkpoint.",
                        Collections.<AgentMessage.ToolCall>emptyList(),
                        AgentMessage.StopReason.STOP,
                        null);
            }
            int n = callCount.incrementAndGet();
            return AgentMessage.assistant(
                    "reply-" + n,
                    Collections.<AgentMessage.ToolCall>emptyList(),
                    AgentMessage.StopReason.STOP,
                    new AgentMessage.Usage(20, 10, 0, 0, 30));
        };

        AgentSession session = new AgentSession(
                mockLlm,
                new ToolRegistry(),
                sessionManager,
                new ContextCompactor.Settings(true, 100, 10),
                "mock-model",
                "sys",
                128000
        );

        session.prompt("turn 1");
        String leafAfterTurn1 = session.getActiveLeafId();
        session.prompt("turn 2a");
        assertEquals(4, session.getMessages().size());

        // 切回第一轮结束节点开分支
        int countAfterBranch = session.branchFrom(leafAfterTurn1);
        assertEquals(2, countAfterBranch);
        session.prompt("turn 2b");
        List<AgentMessage> msgs = session.getMessages();
        assertEquals("turn 2b", msgs.get(2).getText());
        assertEquals("reply-3", msgs.get(3).getText());

        // 手动压缩后上下文首条应为 COMPACTION_SUMMARY
        assertTrue(session.compact());
        assertEquals(AgentMessage.Role.COMPACTION_SUMMARY, session.getMessages().get(0).getRole());
    }
}
