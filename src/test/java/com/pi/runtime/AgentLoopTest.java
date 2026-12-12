package com.pi.runtime;

import com.pi.runtime.core.Agent;
import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentEvent;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import com.pi.runtime.tool.AgentTool;
import com.pi.runtime.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentLoopTest {

    @Test
    void testToolSelfCorrectionAndMultiTurnLoop() {
        ToolRegistry tools = new ToolRegistry();
        tools.register(new AgentTool() {
            @Override
            public String name() {
                return "get_weather";
            }

            @Override
            public String description() {
                return "Get weather by city";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                return Collections.emptyMap();
            }

            @Override
            public String validate(Map<String, Object> args) {
                return args.containsKey("city") ? null : "Missing required field 'city'";
            }

            @Override
            public String execute(Map<String, Object> args, CancelToken ct) {
                return args.get("city") + ": Sunny 22C";
            }
        });

        AtomicInteger calls = new AtomicInteger(0);
        LlmClient mockLlm = (req, onDelta, ct) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                return AgentMessage.assistant(
                        "",
                        Collections.singletonList(new AgentMessage.ToolCall(
                                "tc-1", "get_weather", Collections.<String, Object>emptyMap())),
                        AgentMessage.StopReason.TOOL_USE,
                        null);
            }
            if (n == 2) {
                AgentMessage last = req.getMessages().get(req.getMessages().size() - 1);
                assertTrue(last.isError());
                assertTrue(last.getText().contains("Missing required field 'city'"));
                return AgentMessage.assistant(
                        "",
                        Collections.singletonList(new AgentMessage.ToolCall(
                                "tc-2", "get_weather", Collections.<String, Object>singletonMap("city", "Shanghai"))),
                        AgentMessage.StopReason.TOOL_USE,
                        null);
            }
            return AgentMessage.assistant(
                    "Shanghai is Sunny 22C.",
                    Collections.<AgentMessage.ToolCall>emptyList(),
                    AgentMessage.StopReason.STOP,
                    null);
        };

        Agent agent = new Agent(mockLlm, tools, "mock", "sys");
        List<AgentEvent.Type> eventTypes = new ArrayList<AgentEvent.Type>();
        agent.subscribe(e -> eventTypes.add(e.getType()));

        List<AgentMessage> produced = agent.prompt("今天天气怎么样");
        assertEquals(3, calls.get());
        assertEquals("Shanghai is Sunny 22C.", produced.get(produced.size() - 1).getText());
        assertEquals(AgentEvent.Type.AGENT_START, eventTypes.get(0));
        assertEquals(AgentEvent.Type.AGENT_END, eventTypes.get(eventTypes.size() - 1));
    }

    @Test
    void testSteeringAndFollowUpDualLoop() {
        ToolRegistry tools = new ToolRegistry();
        tools.register(new AgentTool() {
            @Override
            public String name() {
                return "step";
            }

            @Override
            public String description() {
                return "step";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                return Collections.emptyMap();
            }

            @Override
            public String execute(Map<String, Object> args, CancelToken ct) {
                return "ok";
            }
        });

        final Agent[] holder = new Agent[1];
        AtomicInteger calls = new AtomicInteger(0);
        LlmClient mockLlm = (req, onDelta, ct) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                holder[0].steer("STEER_NOW");
                holder[0].followUp("FOLLOWUP_LATER");
                return AgentMessage.assistant(
                        "working",
                        Collections.singletonList(new AgentMessage.ToolCall(
                                "tc-1", "step", Collections.<String, Object>emptyMap())),
                        AgentMessage.StopReason.TOOL_USE,
                        null);
            }
            if (n == 2) {
                boolean hasSteer = req.getMessages().stream().anyMatch(m -> "STEER_NOW".equals(m.getText()));
                boolean hasFollowUp = req.getMessages().stream().anyMatch(m -> "FOLLOWUP_LATER".equals(m.getText()));
                assertTrue(hasSteer, "Steering message should be injected immediately in inner loop");
                assertFalse(hasFollowUp, "FollowUp must wait until inner loop finishes");
                return AgentMessage.assistant(
                        "inner done",
                        Collections.<AgentMessage.ToolCall>emptyList(),
                        AgentMessage.StopReason.STOP,
                        null);
            }
            boolean hasFollowUp = req.getMessages().stream().anyMatch(m -> "FOLLOWUP_LATER".equals(m.getText()));
            assertTrue(hasFollowUp);
            return AgentMessage.assistant(
                    "all done",
                    Collections.<AgentMessage.ToolCall>emptyList(),
                    AgentMessage.StopReason.STOP,
                    null);
        };

        holder[0] = new Agent(mockLlm, tools, "mock", "sys");
        List<AgentMessage> msgs = holder[0].prompt("start");
        assertEquals(3, calls.get());
        assertEquals("all done", msgs.get(msgs.size() - 1).getText());
    }

    @Test
    void testAbortCancellationStopsLoop() {
        ToolRegistry tools = new ToolRegistry();
        final Agent[] holder = new Agent[1];
        LlmClient mockLlm = (req, onDelta, ct) -> {
            holder[0].abort();
            assertTrue(ct.isCancelled());
            return AgentMessage.assistantError(AgentMessage.StopReason.ABORTED, "aborted");
        };

        holder[0] = new Agent(mockLlm, tools, "mock", "sys");
        List<AgentMessage> msgs = holder[0].prompt("hello");
        assertEquals(AgentMessage.StopReason.ABORTED, msgs.get(msgs.size() - 1).getStopReason());
    }

    @Test
    void testDuplicateToolCallLoopGuard() {
        ToolRegistry tools = new ToolRegistry();
        tools.register(new AgentTool() {
            @Override
            public String name() {
                return "ping";
            }

            @Override
            public String description() {
                return "ping";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                return Collections.emptyMap();
            }

            @Override
            public String execute(Map<String, Object> args, CancelToken ct) {
                return "pong";
            }
        });

        AtomicInteger calls = new AtomicInteger(0);
        LlmClient mockLlm = (req, onDelta, ct) -> {
            int n = calls.incrementAndGet();
            if (n <= 3) {
                return AgentMessage.assistant(
                        "",
                        Collections.singletonList(new AgentMessage.ToolCall(
                                "tc-" + n, "ping", Collections.<String, Object>singletonMap("x", Integer.valueOf(1)))),
                        AgentMessage.StopReason.TOOL_USE,
                        null);
            }
            AgentMessage last = req.getMessages().get(req.getMessages().size() - 1);
            assertTrue(last.isError());
            assertTrue(last.getText().contains("Loop guard triggered"));
            return AgentMessage.assistant(
                    "stopped after loop guard",
                    Collections.<AgentMessage.ToolCall>emptyList(),
                    AgentMessage.StopReason.STOP,
                    null);
        };

        Agent agent = new Agent(mockLlm, tools, "mock", "sys");
        List<AgentMessage> msgs = agent.prompt("loop test");
        assertEquals("stopped after loop guard", msgs.get(msgs.size() - 1).getText());
    }

    @Test
    void testContextOverflowAutoCompactionAndContinueRun() {
        ToolRegistry tools = new ToolRegistry();
        AtomicInteger llmCalls = new AtomicInteger(0);
        AtomicInteger compactCalls = new AtomicInteger(0);

        LlmClient mockLlm = (req, onDelta, ct) -> {
            int n = llmCalls.incrementAndGet();
            if (n == 1) {
                return AgentMessage.assistantError(
                        AgentMessage.StopReason.ERROR,
                        "HTTP 400: This model's maximum context length is 128000 tokens (context_length_exceeded)");
            }
            // 续跑时应能看到压缩摘要 + 原用户提问（且用户提问不被重复追加）
            assertEquals(2, req.getMessages().size());
            assertEquals(AgentMessage.Role.COMPACTION_SUMMARY, req.getMessages().get(0).getRole());
            assertEquals("fix the bug", req.getMessages().get(1).getText());
            return AgentMessage.assistant(
                    "recovered after compaction",
                    Collections.<AgentMessage.ToolCall>emptyList(),
                    AgentMessage.StopReason.STOP,
                    null);
        };

        final Agent agent = new Agent(mockLlm, tools, "mock", "sys");
        List<AgentMessage> result = agent.promptWithOverflowRecovery("fix the bug", () -> {
            compactCalls.incrementAndGet();
            // 模拟压缩后用摘要 + 原用户提问重建上下文
            List<AgentMessage> compacted = new ArrayList<AgentMessage>();
            compacted.add(AgentMessage.compactionSummary("## Goal\nCompacted history"));
            compacted.addAll(agent.getMessages());
            agent.replaceMessages(compacted);
            return Boolean.TRUE;
        }, 2);

        assertEquals(2, llmCalls.get());
        assertEquals(1, compactCalls.get());
        assertEquals("recovered after compaction", result.get(result.size() - 1).getText());
    }
}
