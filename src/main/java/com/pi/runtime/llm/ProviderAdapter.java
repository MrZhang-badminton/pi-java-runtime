package com.pi.runtime.llm;

import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;

import java.util.function.Consumer;

/**
 * Protocol-level adapter contract (mirrors Pi's packages/ai/src/api/* providers).
 * Each implementation handles one wire protocol (OpenAI Completions, Anthropic Messages, Google Gemini, etc.).
 */
public interface ProviderAdapter {

    ApiProtocol protocol();

    AgentMessage stream(
            ModelSpec model,
            String apiKey,
            LlmClient.LlmRequest request,
            Consumer<String> onTextDelta,
            CancelToken cancelToken
    );
}
