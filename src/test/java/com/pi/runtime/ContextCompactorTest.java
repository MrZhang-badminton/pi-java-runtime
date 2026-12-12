package com.pi.runtime;

import com.pi.runtime.compaction.ContextCompactor;
import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import com.pi.runtime.session.SessionEntry;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContextCompactorTest {

    @Test
    void testCutPointNeverSplitsToolCallAndToolResult() {
        List<AgentMessage> msgs = Arrays.asList(
                AgentMessage.user(repeat("u1 ", 30)),
                AgentMessage.assistant(
                        "a1",
                        Collections.singletonList(new AgentMessage.ToolCall(
                                "tc1", "read_file", Collections.<String, Object>singletonMap("path", "a.java"))),
                        AgentMessage.StopReason.TOOL_USE,
                        null),
                AgentMessage.toolResult("tc1", "read_file", repeat("big file content ", 40), false),
                AgentMessage.assistant(
                        "final answer 1",
                        Collections.<AgentMessage.ToolCall>emptyList(),
                        AgentMessage.StopReason.STOP,
                        null)
        );

        ContextCompactor.CutPoint cut = ContextCompactor.findCutPoint(msgs, 50);
        assertNotEquals(AgentMessage.Role.TOOL_RESULT, msgs.get(cut.getFirstKeptIndex()).getRole());
    }

    @Test
    void testSplitTurnDualSummaryAndDeterministicFileOps() {
        Map<String, Object> writeArgs = new LinkedHashMap<String, Object>(2);
        writeArgs.put("path", "src/B.java");
        writeArgs.put("content", "ok");

        List<SessionEntry> entries = Arrays.asList(
                SessionEntry.messageEntry(null, AgentMessage.user("Refactor module A " + repeat("x", 200))),
                SessionEntry.messageEntry(null, AgentMessage.assistant(
                        "reading",
                        Collections.singletonList(new AgentMessage.ToolCall(
                                "tc1", "read_file", Collections.<String, Object>singletonMap("path", "src/A.java"))),
                        AgentMessage.StopReason.TOOL_USE,
                        null)),
                SessionEntry.messageEntry(null, AgentMessage.toolResult("tc1", "read_file", repeat("code ", 80), false)),
                SessionEntry.messageEntry(null, AgentMessage.assistant(
                        "writing",
                        Collections.singletonList(new AgentMessage.ToolCall("tc2", "write_file", writeArgs)),
                        AgentMessage.StopReason.TOOL_USE,
                        null)),
                SessionEntry.messageEntry(null, AgentMessage.toolResult("tc2", "write_file", "Wrote 2 chars", false)),
                SessionEntry.messageEntry(null, AgentMessage.assistant(
                        "Done refactoring.",
                        Collections.<AgentMessage.ToolCall>emptyList(),
                        AgentMessage.StopReason.STOP,
                        null))
        );

        ContextCompactor.Settings settings = new ContextCompactor.Settings(true, 100, 40);
        ContextCompactor.Preparation prep = ContextCompactor.prepareCompaction(entries, settings);
        assertNotNull(prep);
        assertTrue(prep.isSplitTurn(), "Single oversized turn should trigger Split Turn");
        assertTrue(prep.getReadFiles().contains("src/A.java"), "File ops must be deterministically extracted");

        LlmClient mockSummarizer = (req, onDelta, ct) -> {
            assertTrue(req.isDisableCache(), "Compaction LLM call must disable prompt cache writes");
            return AgentMessage.assistant(
                    "## Summary\nCondensed content.",
                    Collections.<AgentMessage.ToolCall>emptyList(),
                    AgentMessage.StopReason.STOP,
                    null);
        };

        ContextCompactor.CompactResult res =
                ContextCompactor.compact(prep, mockSummarizer, "mock", 100, new CancelToken());
        assertTrue(res.getSummary().contains("Turn Context (split turn)"));
        assertTrue(res.getSummary().contains("src/A.java"));
    }

    @Test
    void testHybridTokenEstimationUsesProviderUsagePlusTrailing() {
        List<AgentMessage> msgs = Arrays.asList(
                AgentMessage.user("hi"),
                AgentMessage.assistant(
                        "hello",
                        Collections.<AgentMessage.ToolCall>emptyList(),
                        AgentMessage.StopReason.STOP,
                        new AgentMessage.Usage(1000, 200, 0, 0, 1200)),
                AgentMessage.user("12345678")
        );
        assertEquals(1202, ContextCompactor.estimateContextTokens(msgs));
    }

    @Test
    void testAnalysisScratchpadStrippingAndBufferThreshold() {
        String raw = "<analysis>\nDraft thoughts that should not enter context.\n</analysis>\n"
                + "<summary>\n## Goal\nClean checkpoint.\n</summary>";
        String cleaned = ContextCompactor.stripAnalysisScratchpad(raw);
        assertEquals("## Goal\nClean checkpoint.", cleaned);
        assertFalse(cleaned.contains("Draft thoughts"));

        // 有效窗口 = 100000 - 16000 - 13000 = 71000
        ContextCompactor.Settings withBuffer = new ContextCompactor.Settings(true, 16000, 20000, 13000);
        assertFalse(ContextCompactor.shouldCompact(70000, 100000, withBuffer));
        assertTrue(ContextCompactor.shouldCompact(72000, 100000, withBuffer));
    }

    @Test
    void testPtlOnionPeelingRetriesWhenSummarizerOverflows() {
        List<SessionEntry> entries = Arrays.asList(
                SessionEntry.messageEntry(null, AgentMessage.user("turn 1 " + repeat("a", 80))),
                SessionEntry.messageEntry(null, AgentMessage.assistant("reply 1",
                        Collections.<AgentMessage.ToolCall>emptyList(), AgentMessage.StopReason.STOP, null)),
                SessionEntry.messageEntry(null, AgentMessage.user("turn 2 " + repeat("b", 80))),
                SessionEntry.messageEntry(null, AgentMessage.assistant("reply 2",
                        Collections.<AgentMessage.ToolCall>emptyList(), AgentMessage.StopReason.STOP, null)),
                SessionEntry.messageEntry(null, AgentMessage.user("turn 3 " + repeat("c", 80))),
                SessionEntry.messageEntry(null, AgentMessage.assistant("reply 3",
                        Collections.<AgentMessage.ToolCall>emptyList(), AgentMessage.StopReason.STOP, null))
        );

        ContextCompactor.Preparation prep = ContextCompactor.prepareCompaction(
                entries, new ContextCompactor.Settings(true, 100, 10));
        assertNotNull(prep);

        AtomicInteger summaryCalls = new AtomicInteger(0);
        LlmClient ptlThenOk = (req, onDelta, ct) -> {
            int n = summaryCalls.incrementAndGet();
            if (n == 1) {
                return AgentMessage.assistantError(AgentMessage.StopReason.ERROR, "HTTP 400: prompt is too long");
            }
            return AgentMessage.assistant(
                    "<analysis>peeled</analysis><summary>## Goal\nRecovered via PTL peel.</summary>",
                    Collections.<AgentMessage.ToolCall>emptyList(),
                    AgentMessage.StopReason.STOP,
                    null);
        };

        ContextCompactor.CompactResult res =
                ContextCompactor.compact(prep, ptlThenOk, "mock", 100, new CancelToken());
        assertEquals(2, summaryCalls.get());
        assertEquals("## Goal\nRecovered via PTL peel.", res.getSummary());
    }

    private static String repeat(String unit, int times) {
        StringBuilder sb = new StringBuilder(unit.length() * times);
        for (int i = 0; i < times; i++) {
            sb.append(unit);
        }
        return sb.toString();
    }
}
