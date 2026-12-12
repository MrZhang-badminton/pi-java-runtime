package com.pi.runtime.tool;

import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Registry and safe executor for AgentTools.
 * Converts missing tool / validation / execution errors into readable TOOL_RESULT messages
 * so the LLM can observe the error and self-correct on the next turn.
 */
public class ToolRegistry {
    private final Map<String, AgentTool> tools = new LinkedHashMap<>();

    public void register(AgentTool tool) {
        tools.put(tool.name(), tool);
    }

    public AgentTool get(String name) {
        return tools.get(name);
    }

    public List<LlmClient.ToolSpec> specs() {
        List<LlmClient.ToolSpec> list = new ArrayList<>();
        for (AgentTool tool : tools.values()) {
            list.add(tool.toSpec());
        }
        return list;
    }

    public AgentMessage executeSafely(AgentMessage.ToolCall call, CancelToken cancelToken) {
        if (cancelToken != null && cancelToken.isCancelled()) {
            return AgentMessage.toolResult(call.id(), call.name(), "ERROR: Tool execution cancelled by user.", true);
        }

        AgentTool tool = tools.get(call.name());
        if (tool == null) {
            return AgentMessage.toolResult(
                    call.id(),
                    call.name(),
                    "ERROR: Unknown tool '" + call.name() + "'. Available tools: " + tools.keySet(),
                    true);
        }

        Map<String, Object> args = call.arguments() == null ? Map.of() : call.arguments();
        if (args.containsKey("_parseError")) {
            return AgentMessage.toolResult(
                    call.id(),
                    call.name(),
                    "ERROR: Invalid JSON arguments (" + args.get("_parseError") + "). Please fix the JSON format and retry.",
                    true);
        }

        String validationError = tool.validate(args);
        if (validationError != null) {
            return AgentMessage.toolResult(
                    call.id(),
                    call.name(),
                    "ERROR: Invalid parameters for tool '" + call.name() + "': " + validationError + ". Please correct and retry.",
                    true);
        }

        try {
            String output = tool.execute(args, cancelToken);
            return AgentMessage.toolResult(call.id(), call.name(), output, false);
        } catch (Exception e) {
            return AgentMessage.toolResult(
                    call.id(),
                    call.name(),
                    "ERROR: Tool '" + call.name() + "' failed: " + e.getMessage(),
                    true);
        }
    }
}
