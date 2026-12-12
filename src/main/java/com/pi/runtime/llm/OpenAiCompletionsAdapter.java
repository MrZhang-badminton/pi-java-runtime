package com.pi.runtime.llm;

import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;

import java.util.function.Consumer;

/**
 * Adapter for OpenAI-compatible /chat/completions wire protocol
 * (shared by OpenAI, DeepSeek, Qwen DashScope, Ollama, OpenRouter, etc.).
 */
public class OpenAiCompletionsAdapter implements ProviderAdapter {

    @Override
    public ApiProtocol protocol() {
        return ApiProtocol.OPENAI_COMPLETIONS;
    }

    @Override
    public AgentMessage stream(
            ModelSpec model,
            String apiKey,
            LlmClient.LlmRequest request,
            Consumer<String> onTextDelta,
            CancelToken cancelToken
    ) {
        LlmClient.LlmRequest normalized = new LlmClient.LlmRequest(
                model.id(),
                request.systemPrompt(),
                request.messages(),
                request.tools(),
                request.maxTokens() > 0 ? Math.min(request.maxTokens(), model.maxOutputTokens()) : model.maxOutputTokens(),
                request.disableCache()
        );
        OpenAiCompatibleLlmClient client = new OpenAiCompatibleLlmClient(model.baseUrl(), apiKey);
        return client.stream(normalized, onTextDelta, cancelToken);
    }
}
