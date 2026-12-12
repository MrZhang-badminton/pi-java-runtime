package com.pi.runtime.core;

import com.pi.runtime.compaction.ContextCompactor;
import com.pi.runtime.compaction.MicroCompactor;
import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.session.TreeSessionManager;
import com.pi.runtime.tool.BuiltInTools;
import com.pi.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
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

    @Test
    void midTurnTransformTriggersAutoCompactAndReinjectsActiveFileSnapshot(@TempDir Path tempDir) throws Exception {
        Path demoFile = tempDir.resolve("Notes.txt");
        Files.write(demoFile, "IMPORTANT_SNAPSHOT_LINE=42\n".getBytes(StandardCharsets.UTF_8));
        TreeSessionManager sessionManager = new TreeSessionManager(tempDir.resolve("session.jsonl"));

        final AtomicInteger normalCalls = new AtomicInteger(0);
        final AtomicInteger summaryCalls = new AtomicInteger(0);

        LlmClient mockLlm = (req, onDelta, ct) -> {
            if (req.isDisableCache()) {
                summaryCalls.incrementAndGet();
                return AgentMessage.assistant(
                        "<analysis>draft</analysis><summary>## Goal\nChecked Notes.txt.</summary>",
                        Collections.<AgentMessage.ToolCall>emptyList(),
                        AgentMessage.StopReason.STOP,
                        null);
            }
            int n = normalCalls.incrementAndGet();
            if (n == 1) {
                // 第 1 步读取 Notes.txt
                return AgentMessage.assistant(
                        "reading notes",
                        Collections.singletonList(new AgentMessage.ToolCall(
                                "tc-1", "read_file", Collections.<String, Object>singletonMap("path", "Notes.txt"))),
                        AgentMessage.StopReason.TOOL_USE,
                        new AgentMessage.Usage(200, 50, 0, 0, 250));
            }
            if (n == 2) {
                // 第 2 步发起另一个工具调用，并返回高 usage，触发第 3 步前的轮中 Auto-Compact
                // 此时第 1 步的 read_file(Notes.txt) 落入待压缩历史，压缩后应自动重注入 Notes.txt 快照
                return AgentMessage.assistant(
                        "checking dir after reading notes",
                        Collections.singletonList(new AgentMessage.ToolCall(
                                "tc-2", "list_dir", Collections.<String, Object>emptyMap())),
                        AgentMessage.StopReason.TOOL_USE,
                        new AgentMessage.Usage(800, 100, 0, 0, 900));
            }
            // 第 3 步进入 LLM 时，应已经由 transformContext 完成轮中压缩并重注入 Notes.txt 最新快照
            AgentMessage firstMsg = req.getMessages().get(0);
            assertEquals(AgentMessage.Role.COMPACTION_SUMMARY, firstMsg.getRole());
            assertTrue(firstMsg.getText().contains("<active-files-snapshot>"));
            assertTrue(firstMsg.getText().contains("IMPORTANT_SNAPSHOT_LINE=42"));
            return AgentMessage.assistant(
                    "all verified",
                    Collections.<AgentMessage.ToolCall>emptyList(),
                    AgentMessage.StopReason.STOP,
                    new AgentMessage.Usage(100, 20, 0, 0, 120));
        };

        AgentSession session = new AgentSession(
                mockLlm,
                BuiltInTools.createDefault(tempDir),
                sessionManager,
                new ContextCompactor.Settings(true, 100, 20, 100),
                MicroCompactor.Settings.defaults(),
                "mock-model",
                "sys",
                1000,
                tempDir
        );

        session.prompt("check Notes.txt");
        assertEquals(3, normalCalls.get());
        assertEquals(1, summaryCalls.get());
        assertEquals(0, session.getConsecutiveAutoCompactFailures());
    }

    @Test
    void circuitBreakerStopsAutoCompactionAfterThreeConsecutiveFailures(@TempDir Path tempDir) throws Exception {
        TreeSessionManager sessionManager = new TreeSessionManager(tempDir.resolve("session.jsonl"));
        final AtomicInteger summaryAttempts = new AtomicInteger(0);

        LlmClient failingSummarizerLlm = (req, onDelta, ct) -> {
            if (req.isDisableCache()) {
                summaryAttempts.incrementAndGet();
                return AgentMessage.assistantError(AgentMessage.StopReason.ERROR, "HTTP 500: summarizer down");
            }
            return AgentMessage.assistant(
                    "ok",
                    Collections.<AgentMessage.ToolCall>emptyList(),
                    AgentMessage.StopReason.STOP,
                    new AgentMessage.Usage(900, 50, 0, 0, 950));
        };

        AgentSession session = new AgentSession(
                failingSummarizerLlm,
                new ToolRegistry(),
                sessionManager,
                new ContextCompactor.Settings(true, 100, 10, 100),
                MicroCompactor.Settings.defaults(),
                "mock-model",
                "sys",
                1000,
                null
        );

        // 先跑 1 轮种下高 usage，后续 4 轮都会触发轮前预检，但连续失败 3 次后第 4 次应被熔断拦截
        session.prompt("p1");
        session.prompt("p2");
        session.prompt("p3");
        session.prompt("p4");
        session.prompt("p5");

        assertEquals(3, session.getConsecutiveAutoCompactFailures());
        assertEquals(3, summaryAttempts.get());
    }
}
