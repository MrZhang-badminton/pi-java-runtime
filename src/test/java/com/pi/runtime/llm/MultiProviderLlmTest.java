package com.pi.runtime.llm;

import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MultiProviderLlmTest {

    @Test
    void modelRegistryResolvesBuiltInCustomAndFallbackModels() {
        ModelRegistry registry = ModelRegistry.defaults();

        ModelSpec claude = registry.resolve("anthropic/claude-sonnet-4-20250514", null, null);
        assertEquals(ApiProtocol.ANTHROPIC_MESSAGES, claude.protocol());
        assertEquals("ANTHROPIC_API_KEY", claude.apiKeyEnvVar());
        assertTrue(claude.supportsCacheControl());

        ModelSpec gemini = registry.resolve("gemini-2.5-flash", null, null);
        assertEquals("google", gemini.provider());
        assertEquals(ApiProtocol.GOOGLE_GENERATIVE_AI, gemini.protocol());

        ModelSpec customAnthropic = registry.resolve("anthropic/claude-custom-preview", null, null);
        assertEquals("anthropic", customAnthropic.provider());
        assertEquals(ApiProtocol.ANTHROPIC_MESSAGES, customAnthropic.protocol());
        assertEquals("claude-custom-preview", customAnthropic.id());

        ModelSpec inferredDeepSeek = registry.resolve("my-deepseek-v9", null, "https://api.deepseek.com/v1");
        assertEquals("deepseek", inferredDeepSeek.provider());
        assertEquals(ApiProtocol.OPENAI_COMPLETIONS, inferredDeepSeek.protocol());
        assertEquals("https://api.deepseek.com/v1", inferredDeepSeek.baseUrl());
    }

    @Test
    @SuppressWarnings("unchecked")
    void anthropicAdapterBuildsCacheControlAndMergesToolResults() {
        AnthropicMessagesAdapter adapter = new AnthropicMessagesAdapter();
        ModelSpec claude = ModelRegistry.defaults().resolve("anthropic/claude-sonnet-4-20250514", null, null);

        List<AgentMessage> history = List.of(
                AgentMessage.user("inspect files"),
                AgentMessage.assistant("", List.of(
                        new AgentMessage.ToolCall("call_1", "read_file", Map.of("path", "a.txt")),
                        new AgentMessage.ToolCall("call_2", "read_file", Map.of("path", "b.txt"))
                ), AgentMessage.StopReason.TOOL_USE, null),
                AgentMessage.toolResult("call_1", "read_file", "A", false),
                AgentMessage.toolResult("call_2", "read_file", "B", false)
        );
        List<LlmClient.ToolSpec> tools = List.of(
                new LlmClient.ToolSpec("read_file", "Read file", Map.of("type", "object"))
        );

        Map<String, Object> cachedBody = adapter.buildRequestBody(
                claude, new LlmClient.LlmRequest(claude.id(), "Be concise.", history, tools, 2048, false));
        List<Map<String, Object>> sysCached = (List<Map<String, Object>>) cachedBody.get("system");
        assertTrue(sysCached.get(0).containsKey("cache_control"));

        List<Map<String, Object>> msgs = (List<Map<String, Object>>) cachedBody.get("messages");
        // user + assistant + merged single user message containing 2 tool_result blocks
        assertEquals(3, msgs.size());
        assertEquals("user", msgs.get(2).get("role"));
        List<Map<String, Object>> toolResultBlocks = (List<Map<String, Object>>) msgs.get(2).get("content");
        assertEquals(2, toolResultBlocks.size());
        assertEquals("tool_result", toolResultBlocks.get(0).get("type"));
        assertEquals("tool_result", toolResultBlocks.get(1).get("type"));

        Map<String, Object> noCacheBody = adapter.buildRequestBody(
                claude, new LlmClient.LlmRequest(claude.id(), "Summarize", history, tools, 2048, true));
        List<Map<String, Object>> sysNoCache = (List<Map<String, Object>>) noCacheBody.get("system");
        assertFalse(sysNoCache.get(0).containsKey("cache_control"));
    }

    @Test
    void anthropicAdapterParsesStreamingTextToolUseAndCacheUsage() throws Exception {
        AnthropicMessagesAdapter adapter = new AnthropicMessagesAdapter();
        String sse = """
                event: message_start
                data: {"type":"message_start","message":{"usage":{"input_tokens":100,"cache_read_input_tokens":50,"cache_creation_input_tokens":20}}}

                event: content_block_start
                data: {"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Let me "}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"check."}}

                event: content_block_start
                data: {"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"toolu_123","name":"read_file","input":{}}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"{\\"path\\":"}}

                event: content_block_delta
                data: {"type":"content_block_delta","index":1,"delta":{"type":"input_json_delta","partial_json":"\\"pom.xml\\"}"}}

                event: message_delta
                data: {"type":"message_delta","delta":{"stop_reason":"tool_use"},"usage":{"output_tokens":35}}

                event: message_stop
                data: {"type":"message_stop"}
                """;

        List<String> deltas = new ArrayList<>();
        AgentMessage msg = adapter.parseSseStream(
                new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
                deltas::add,
                new CancelToken());

        assertEquals("Let me check.", msg.getText());
        assertEquals(List.of("Let me ", "check."), deltas);
        assertEquals(AgentMessage.StopReason.TOOL_USE, msg.getStopReason());
        assertEquals(1, msg.getToolCalls().size());
        assertEquals("toolu_123", msg.getToolCalls().get(0).id());
        assertEquals("read_file", msg.getToolCalls().get(0).name());
        assertEquals("pom.xml", msg.getToolCalls().get(0).arguments().get("path"));
        assertNotNull(msg.getUsage());
        assertEquals(100, msg.getUsage().inputTokens());
        assertEquals(35, msg.getUsage().outputTokens());
        assertEquals(50, msg.getUsage().cacheReadTokens());
        assertEquals(20, msg.getUsage().cacheWriteTokens());
        assertEquals(205, msg.getUsage().totalTokens());
    }

    @Test
    void googleGeminiAdapterParsesStreamingTextFunctionCallAndUsage() throws Exception {
        GoogleGeminiAdapter adapter = new GoogleGeminiAdapter();
        String sse = """
                data: {"candidates":[{"content":{"role":"model","parts":[{"text":"Reading "}]}}]}

                data: {"candidates":[{"content":{"role":"model","parts":[{"text":"file..."},{"functionCall":{"name":"read_file","args":{"path":"README.md"}}}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":80,"candidatesTokenCount":25,"cachedContentTokenCount":10,"totalTokenCount":105}}
                """;

        List<String> deltas = new ArrayList<>();
        AgentMessage msg = adapter.parseSseStream(
                new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
                deltas::add,
                new CancelToken());

        assertEquals("Reading file...", msg.getText());
        assertEquals(List.of("Reading ", "file..."), deltas);
        assertEquals(AgentMessage.StopReason.TOOL_USE, msg.getStopReason());
        assertEquals(1, msg.getToolCalls().size());
        assertEquals("read_file", msg.getToolCalls().get(0).name());
        assertEquals("README.md", msg.getToolCalls().get(0).arguments().get("path"));
        assertNotNull(msg.getUsage());
        assertEquals(105, msg.getUsage().totalTokens());
        assertEquals(10, msg.getUsage().cacheReadTokens());
    }

    @Test
    void multiProviderRouterDispatchesByProtocolAndRetriesTransientErrors() {
        AtomicInteger anthropicAttempts = new AtomicInteger(0);
        AtomicInteger googleAttempts = new AtomicInteger(0);

        MultiProviderLlmClient router = new MultiProviderLlmClient(
                ModelRegistry.defaults(),
                spec -> "key-for-" + spec.provider(),
                null,
                null,
                new RetryPolicy(3, 5, 20)
        );

        router.registerAdapter(new ProviderAdapter() {
            @Override
            public ApiProtocol protocol() {
                return ApiProtocol.ANTHROPIC_MESSAGES;
            }

            @Override
            public AgentMessage stream(ModelSpec model, String apiKey, LlmClient.LlmRequest req,
                                       Consumer<String> onTextDelta, CancelToken cancelToken) {
                assertEquals("key-for-anthropic", apiKey);
                int n = anthropicAttempts.incrementAndGet();
                if (n < 3) {
                    return AgentMessage.assistantError(AgentMessage.StopReason.ERROR, "HTTP 429: rate_limit");
                }
                return AgentMessage.assistant("ok-from-claude", List.of(), AgentMessage.StopReason.STOP, null);
            }
        });

        router.registerAdapter(new ProviderAdapter() {
            @Override
            public ApiProtocol protocol() {
                return ApiProtocol.GOOGLE_GENERATIVE_AI;
            }

            @Override
            public AgentMessage stream(ModelSpec model, String apiKey, LlmClient.LlmRequest req,
                                       Consumer<String> onTextDelta, CancelToken cancelToken) {
                assertEquals("key-for-google", apiKey);
                googleAttempts.incrementAndGet();
                return AgentMessage.assistantError(AgentMessage.StopReason.ERROR, "HTTP 400: invalid argument");
            }
        });

        AgentMessage claudeResp = router.stream(
                new LlmClient.LlmRequest("anthropic/claude-sonnet-4-20250514", "", List.of(AgentMessage.user("hi")), List.of(), 1024, false),
                s -> {},
                new CancelToken());
        assertEquals(AgentMessage.StopReason.STOP, claudeResp.getStopReason());
        assertEquals("ok-from-claude", claudeResp.getText());
        assertEquals(3, anthropicAttempts.get());

        // 400 error should NOT be retried
        AgentMessage geminiResp = router.stream(
                new LlmClient.LlmRequest("google/gemini-2.5-flash", "", List.of(AgentMessage.user("hi")), List.of(), 1024, false),
                s -> {},
                new CancelToken());
        assertEquals(AgentMessage.StopReason.ERROR, geminiResp.getStopReason());
        assertEquals(1, googleAttempts.get());
    }
}
