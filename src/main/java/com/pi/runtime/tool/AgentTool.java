package com.pi.runtime.tool;

import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.CancelToken;

import java.util.Map;

/**
 * Tool contract mirroring Pi's AgentTool.
 */
public interface AgentTool {
    String name();

    String description();

    Map<String, Object> parametersSchema();

    /**
     * Validate parameters before execution; return null if valid, or a clear error message
     * so the runtime can feed it back to the LLM for self-correction.
     */
    default String validate(Map<String, Object> args) {
        return null;
    }

    String execute(Map<String, Object> args, CancelToken cancelToken) throws Exception;

    default LlmClient.ToolSpec toSpec() {
        return new LlmClient.ToolSpec(name(), description(), parametersSchema());
    }
}
