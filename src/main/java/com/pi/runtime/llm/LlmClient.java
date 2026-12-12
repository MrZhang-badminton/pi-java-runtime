package com.pi.runtime.llm;

import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Minimal LLM streaming abstraction (mirrors packages/ai streamSimple).
 */
public interface LlmClient {

    record ToolSpec(String name, String description, Map<String, Object> parametersSchema) {}

    record LlmRequest(
            String model,
            String systemPrompt,
            List<AgentMessage> messages,
            List<ToolSpec> tools,
            int maxTokens,
            boolean disableCache
    ) {}

    AgentMessage stream(LlmRequest request, Consumer<String> onTextDelta, CancelToken cancelToken);
}
