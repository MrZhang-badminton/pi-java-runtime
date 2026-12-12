package com.pi.runtime;

import com.pi.runtime.compaction.ContextCompactor;
import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import com.pi.runtime.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ContextCompactorTest {

    @Test
    void testCutPointNeverSplitsToolCallAndToolResult() {
        // Turn 1: user -> assistant(toolCall) -> toolResult -> assistant
        List<AgentMessage> msgs = List.of(
                AgentMessage.user("u1 ".repeat(30)),
                AgentMessage.assistant("a1", List.of(new AgentMessage.ToolCall("tc1", "read_file", Map.of("path", "a.java"))),
                        AgentMessage.StopReason.TOOL_USE, null),
                AgentMessage.toolResult("tc1", "read_file", "big file content ".repeat(40), false),
                AgentMessage.assistant("final answer 1", List.of(), AgentMessage.StopReason.STOP, null)
        );

        // Request a small keepRecentTokens that lands in the middle of toolResult (index 2)
        ContextCompactor.CutPoint cut = ContextCompactor.findCutPoint(msgs, 50);
        // Must NEVER cut on TOOL_RESULT (index 2)
        assertNotEquals(AgentMessage.Role.TOOL_RESULT, msgs.get(cut.firstKeptIndex()).getRole());
    }

    @Test
    void testSplitTurnDualSummaryAndDeterministicFileOps() {
        // One oversized turn: user -> assistant(read a.java) -> toolResult -> assistant(write b.java) -> toolResult -> assistant
        List<SessionEntry> entries = List.of(
                SessionEntry.messageEntry(null, AgentMessage.user("Refactor module A " + "x".repeat(200))),
                SessionEntry.messageEntry(null, AgentMessage.assistant("reading",
                        List.of(new AgentMessage.ToolCall("tc1", "read_file", Map.of("path", "src/A.java"))),
                        AgentMessage.StopReason.TOOL_USE, null)),
                SessionEntry.messageEntry(null, AgentMessage.toolResult("tc1", "read_file", "code ".repeat(80), false)),
                SessionEntry.messageEntry(null, AgentMessage.assistant("writing",
                        List.of(new AgentMessage.ToolCall("tc2", "write_file", Map.of("path", "src/B.java", "content", "ok"))),
                        AgentMessage.StopReason.TOOL_USE, null)),
                SessionEntry.messageEntry(null, AgentMessage.toolResult("tc2", "write_file", "Wrote 2 chars", false)),
                SessionEntry.messageEntry(null, AgentMessage.assistant("Done refactoring.", List.of(), AgentMessage.StopReason.STOP, null))
        );

        ContextCompactor.Settings settings = new ContextCompactor.Settings(true, 100, 40);
        ContextCompactor.Preparation prep = ContextCompactor.prepareCompaction(entries, settings);
        assertNotNull(prep);
        assertTrue(prep.isSplitTurn(), "Single oversized turn should trigger Split Turn");
        assertTrue(prep.readFiles().contains("src/A.java"), "File ops must be deterministically extracted");

        LlmClient mockSummarizer = (req, onDelta, ct) -> {
            assertTrue(req.disableCache(), "Compaction LLM call must disable prompt cache writes");
            return AgentMessage.assistant("## Summary\nCondensed content.", List.of(), AgentMessage.StopReason.STOP, null);
        };

        ContextCompactor.CompactResult res = ContextCompactor.compact(prep, mockSummarizer, "mock", 100, new CancelToken());
        assertTrue(res.summary().contains("Turn Context (split turn)"));
        assertTrue(res.summary().contains("src/A.java"));
    }

    @Test
    void testHybridTokenEstimationUsesProviderUsagePlusTrailing() {
        List<AgentMessage> msgs = List.of(
                AgentMessage.user("hi"),
                AgentMessage.assistant("hello", List.of(), AgentMessage.StopReason.STOP,
                        new AgentMessage.Usage(1000, 200, 0, 0, 1200)),
                AgentMessage.user("12345678") // 8 chars -> 2 tokens
        );
        assertEquals(1202, ContextCompactor.estimateContextTokens(msgs));
    }
}
