package com.pi.runtime.compaction;

import com.pi.runtime.model.AgentMessage;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MicroCompactorTest {

    @Test
    void clearsOldLargeToolResultsWhileProtectingRecentOnesAndOriginals() {
        String bigOldOutput = repeat("line of log\n", 80);
        String bigRecentOutput = repeat("recent output\n", 80);

        AgentMessage oldToolRes = AgentMessage.toolResult("tc-1", "run_bash", bigOldOutput, false);
        AgentMessage recentToolRes = AgentMessage.toolResult("tc-2", "run_bash", bigRecentOutput, false);

        List<AgentMessage> messages = Arrays.asList(
                AgentMessage.user("run tests"),
                AgentMessage.assistant("", Collections.singletonList(
                        new AgentMessage.ToolCall("tc-1", "run_bash", Collections.<String, Object>singletonMap("command", "ls"))),
                        AgentMessage.StopReason.TOOL_USE, null),
                oldToolRes,
                AgentMessage.assistant("", Collections.singletonList(
                        new AgentMessage.ToolCall("tc-2", "run_bash", Collections.<String, Object>singletonMap("command", "pwd"))),
                        AgentMessage.StopReason.TOOL_USE, null),
                recentToolRes
        );

        // 仅保留最近 1 条工具结果原文
        MicroCompactor.Result res = MicroCompactor.compact(messages, new MicroCompactor.Settings(true, 1, 200));

        assertEquals(1, res.getClearedCount());
        assertTrue(res.getEstimatedTokensFreed() > 100);
        assertTrue(res.getMessages().get(2).getText().contains("[Old tool result cleared: run_bash"));
        assertEquals(bigRecentOutput, res.getMessages().get(4).getText());
        // 原始 AgentMessage 绝不被原地修改（无损历史）
        assertEquals(bigOldOutput, oldToolRes.getText());
    }

    @Test
    void deduplicatesEarlierReadFileOnSamePath() {
        String v1 = repeat("old version content ", 40);
        String v2 = repeat("new version content ", 40);

        List<AgentMessage> messages = Arrays.asList(
                AgentMessage.user("inspect App.java"),
                AgentMessage.assistant("", Collections.singletonList(
                        new AgentMessage.ToolCall("tc-1", "read_file", Collections.<String, Object>singletonMap("path", "App.java"))),
                        AgentMessage.StopReason.TOOL_USE, null),
                AgentMessage.toolResult("tc-1", "read_file", v1, false),
                AgentMessage.assistant("", Collections.singletonList(
                        new AgentMessage.ToolCall("tc-2", "read_file", Collections.<String, Object>singletonMap("path", "App.java"))),
                        AgentMessage.StopReason.TOOL_USE, null),
                AgentMessage.toolResult("tc-2", "read_file", v2, false)
        );

        // 即使 keepRecentToolResults=5 覆盖了两条，早期重复读同一文件的 v1 也应被折叠去重
        MicroCompactor.Result res = MicroCompactor.compact(messages, new MicroCompactor.Settings(true, 5, 200));
        assertEquals(1, res.getClearedCount());
        assertTrue(res.getMessages().get(2).getText().contains("superseded by a newer read"));
        assertEquals(v2, res.getMessages().get(4).getText());
    }

    private static String repeat(String unit, int times) {
        StringBuilder sb = new StringBuilder(unit.length() * times);
        for (int i = 0; i < times; i++) {
            sb.append(unit);
        }
        return sb.toString();
    }
}
