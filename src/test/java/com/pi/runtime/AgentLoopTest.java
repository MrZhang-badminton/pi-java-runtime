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
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AgentLoopTest {

    @Test
    void testToolSelfCorrectionAndMultiTurnLoop() {
        ToolRegistry tools = new ToolRegistry();
        tools.register(new AgentTool() {
            @Override public String name() { return "get_weather"; }
            @Override public String description() { return "Get weather by city"; }
            @Override public Map<String, Object> parametersSchema() { return Map.of(); }
            @Override public String validate(Map<String, Object> args) {
                return args.containsKey("city") ? null : "Missing required field 'city'";
            }
            @Override public String execute(Map<String, Object> args, CancelToken ct) {
                return args.get("city") + ": Sunny 22C";
            }
        });

        AtomicInteger calls = new AtomicInteger(0);
        LlmClient mockLlm = (req, onDelta, ct) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                // Missing required parameter -> ToolRegistry feeds ERROR back to model
                return AgentMessage.assistant("", List.of(new AgentMessage.ToolCall("tc-1", "get_weather", Map.of())),
                        AgentMessage.StopReason.TOOL_USE, null);
            }
            if (n == 2) {
                // Verify previous message is the ERROR tool result
                AgentMessage last = req.messages().get(req.messages().size() - 1);
                assertTrue(last.isError());
                assertTrue(last.getText().contains("Missing required field 'city'"));
                return AgentMessage.assistant("", List.of(new AgentMessage.ToolCall("tc-2", "get_weather", Map.of("city", "Shanghai"))),
                        AgentMessage.StopReason.TOOL_USE, null);
            }
            return AgentMessage.assistant("Shanghai is Sunny 22C.", List.of(), AgentMessage.StopReason.STOP, null);
        };

        Agent agent = new Agent(mockLlm, tools, "mock", "sys");
        List<AgentEvent.Type> eventTypes = new ArrayList<>();
        agent.subscribe(e -> eventTypes.add(e.type()));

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
            @Override public String name() { return "step"; }
            @Override public String description() { return "step"; }
            @Override public Map<String, Object> parametersSchema() { return Map.of(); }
            @Override public String execute(Map<String, Object> args, CancelToken ct) { return "ok"; }
        });

        Agent[] holder = new Agent[1];
        AtomicInteger calls = new AtomicInteger(0);
        LlmClient mockLlm = (req, onDelta, ct) -> {
            int n = calls.incrementAndGet();
            if (n == 1) {
                // Enqueue both a steering message (inner loop) and a followUp message (outer loop)
                holder[0].steer("STEER_NOW");
                holder[0].followUp("FOLLOWUP_LATER");
                return AgentMessage.assistant("working", List.of(new AgentMessage.ToolCall("tc-1", "step", Map.of())),
                        AgentMessage.StopReason.TOOL_USE, null);
            }
            if (n == 2) {
                // Inner loop must have injected STEER_NOW before FOLLOWUP_LATER
                boolean hasSteer = req.messages().stream().anyMatch(m -> "STEER_NOW".equals(m.getText()));
                boolean hasFollowUp = req.messages().stream().anyMatch(m -> "FOLLOWUP_LATER".equals(m.getText()));
                assertTrue(hasSteer, "Steering message should be injected immediately in inner loop");
                assertFalse(hasFollowUp, "FollowUp must wait until inner loop finishes");
                return AgentMessage.assistant("inner done", List.of(), AgentMessage.StopReason.STOP, null);
            }
            // Third call triggered by outer loop draining FOLLOWUP_LATER
            boolean hasFollowUp = req.messages().stream().anyMatch(m -> "FOLLOWUP_LATER".equals(m.getText()));
            assertTrue(hasFollowUp);
            return AgentMessage.assistant("all done", List.of(), AgentMessage.StopReason.STOP, null);
        };

        holder[0] = new Agent(mockLlm, tools, "mock", "sys");
        List<AgentMessage> msgs = holder[0].prompt("start");
        assertEquals(3, calls.get());
        assertEquals("all done", msgs.get(msgs.size() - 1).getText());
    }

    @Test
    void testAbortCancellationStopsLoop() {
        ToolRegistry tools = new ToolRegistry();
        Agent[] holder = new Agent[1];
        LlmClient mockLlm = (req, onDelta, ct) -> {
            holder[0].abort(); // Simulate user pressing /abort mid-stream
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
            @Override public String name() { return "ping"; }
            @Override public String description() { return "ping"; }
            @Override public Map<String, Object> parametersSchema() { return Map.of(); }
            @Override public String execute(Map<String, Object> args, CancelToken ct) { return "pong"; }
        });

        AtomicInteger calls = new AtomicInteger(0);
        LlmClient mockLlm = (req, onDelta, ct) -> {
            int n = calls.incrementAndGet();
            if (n <= 3) {
                return AgentMessage.assistant("", List.of(new AgentMessage.ToolCall("tc-" + n, "ping", Map.of("x", 1))),
                        AgentMessage.StopReason.TOOL_USE, null);
            }
            // 3rd identical call should have received Loop guard error
            AgentMessage last = req.messages().get(req.messages().size() - 1);
            assertTrue(last.isError());
            assertTrue(last.getText().contains("Loop guard triggered"));
            return AgentMessage.assistant("stopped after loop guard", List.of(), AgentMessage.StopReason.STOP, null);
        };

        Agent agent = new Agent(mockLlm, tools, "mock", "sys");
        List<AgentMessage> msgs = agent.prompt("loop test");
        assertEquals("stopped after loop guard", msgs.get(msgs.size() - 1).getText());
    }
}
