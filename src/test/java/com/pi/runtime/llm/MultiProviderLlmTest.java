package com.pi.runtime.llm;

import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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
        assertEquals(ApiProtocol.ANTHROPIC_MESSAGES, claude.getProtocol());
        assertEquals("ANTHROPIC_API_KEY", claude.getApiKeyEnvVar());
        assertTrue(claude.isSupportsCacheControl());

        ModelSpec gemini = registry.resolve("gemini-2.5-flash", null, null);
        assertEquals("google", gemini.getProvider());
        assertEquals(ApiProtocol.GOOGLE_GENERATIVE_AI, gemini.getProtocol());

        ModelSpec customAnthropic = registry.resolve("anthropic/claude-custom-preview", null, null);
        assertEquals("anthropic", customAnthropic.getProvider());
        assertEquals(ApiProtocol.ANTHROPIC_MESSAGES, customAnthropic.getProtocol());
        assertEquals("claude-custom-preview", customAnthropic.getId());

        ModelSpec inferredDeepSeek = registry.resolve("my-deepseek-v9", null, "https://api.deepseek.com/v1");
        assertEquals("deepseek", inferredDeepSeek.getProvider());
        assertEquals(ApiProtocol.OPENAI_COMPLETIONS, inferredDeepSeek.getProtocol());
        assertEquals("https://api.deepseek.com/v1", inferredDeepSeek.getBaseUrl());
    }

    @Test
    @SuppressWarnings("unchecked")
    void anthropicAdapterBuildsCacheControlAndMergesToolResults() {
        AnthropicMessagesAdapter adapter = new AnthropicMessagesAdapter();
        ModelSpec claude = ModelRegistry.defaults().resolve("anthropic/claude-sonnet-4-20250514", null, null);

        List<AgentMessage> history = Arrays.asList(
                AgentMessage.user("inspect files"),
                AgentMessage.assistant(
                        "",
                        Arrays.asList(
                                new AgentMessage.ToolCall(
                                        "call_1", "read_file", Collections.<String, Object>singletonMap("path", "a.txt")),
                                new AgentMessage.ToolCall(
                                        "call_2", "read_file", Collections.<String, Object>singletonMap("path", "b.txt"))
                        ),
                        AgentMessage.StopReason.TOOL_USE,
                        null),
                AgentMessage.toolResult("call_1", "read_file", "A", false),
                AgentMessage.toolResult("call_2", "read_file", "B", false)
        );
        List<LlmClient.ToolSpec> tools = Collections.singletonList(
                new LlmClient.ToolSpec("read_file", "Read file", Collections.<String, Object>singletonMap("type", "object"))
        );

        Map<String, Object> cachedBody = adapter.buildRequestBody(
                claude, new LlmClient.LlmRequest(claude.getId(), "Be concise.", history, tools, 2048, false));
        List<Map<String, Object>> sysCached = (List<Map<String, Object>>) cachedBody.get("system");
        assertTrue(sysCached.get(0).containsKey("cache_control"));

        List<Map<String, Object>> msgs = (List<Map<String, Object>>) cachedBody.get("messages");
        assertEquals(3, msgs.size());
        assertEquals("user", msgs.get(2).get("role"));
        List<Map<String, Object>> toolResultBlocks = (List<Map<String, Object>>) msgs.get(2).get("content");
        assertEquals(2, toolResultBlocks.size());
        assertEquals("tool_result", toolResultBlocks.get(0).get("type"));
        assertEquals("tool_result", toolResultBlocks.get(1).get("type"));

        Map<String, Object> noCacheBody = adapter.buildRequestBody(
                claude, new LlmClient.LlmRequest(claude.getId(), "Summarize", history, tools, 2048, true));
        List<Map<String, Object>> sysNoCache = (List<Map<String, Object>>) noCacheBody.get("system");
        assertFalse(sysNoCache.get(0).containsKey("cache_control"));
    }

    @Test
    void anthropicAdapterParsesStreamingTextToolUseAndCacheUsage() throws Exception {
        AnthropicMessagesAdapter adapter = new AnthropicMessagesAdapter();
        String sse = "event: message_start\n"
                + "data: {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":100,"
                + "\"cache_read_input_tokens\":50,\"cache_creation_input_tokens\":20}}}\n\n"
                + "event: content_block_start\n"
                + "data: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"Let me \"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"check.\"}}\n\n"
                + "event: content_block_start\n"
                + "data: {\"type\":\"content_block_start\",\"index\":1,\"content_block\":{\"type\":\"tool_use\","
                + "\"id\":\"toolu_123\",\"name\":\"read_file\",\"input\":{}}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\","
                + "\"partial_json\":\"{\\\"path\\\":\"}}\n\n"
                + "event: content_block_delta\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"input_json_delta\","
                + "\"partial_json\":\"\\\"pom.xml\\\"}\"}}\n\n"
                + "event: message_delta\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"},\"usage\":{\"output_tokens\":35}}\n\n"
                + "event: message_stop\n"
                + "data: {\"type\":\"message_stop\"}\n";

        List<String> deltas = new ArrayList<String>();
        AgentMessage msg = adapter.parseSseStream(
                new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
                deltas::add,
                new CancelToken());

        assertEquals("Let me check.", msg.getText());
        assertEquals(Arrays.asList("Let me ", "check."), deltas);
        assertEquals(AgentMessage.StopReason.TOOL_USE, msg.getStopReason());
        assertEquals(1, msg.getToolCalls().size());
        assertEquals("toolu_123", msg.getToolCalls().get(0).getId());
        assertEquals("read_file", msg.getToolCalls().get(0).getName());
        assertEquals("pom.xml", msg.getToolCalls().get(0).getArguments().get("path"));
        assertNotNull(msg.getUsage());
        assertEquals(100, msg.getUsage().getInputTokens());
        assertEquals(35, msg.getUsage().getOutputTokens());
        assertEquals(50, msg.getUsage().getCacheReadTokens());
        assertEquals(20, msg.getUsage().getCacheWriteTokens());
        assertEquals(205, msg.getUsage().getTotalTokens());
    }

    @Test
    void googleGeminiAdapterParsesStreamingTextFunctionCallAndUsage() throws Exception {
        GoogleGeminiAdapter adapter = new GoogleGeminiAdapter();
        String sse = "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"Reading \"}]}}]}\n\n"
                + "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"file...\"},"
                + "{\"functionCall\":{\"name\":\"read_file\",\"args\":{\"path\":\"README.md\"}}}]},"
                + "\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":80,"
                + "\"candidatesTokenCount\":25,\"cachedContentTokenCount\":10,\"totalTokenCount\":105}}\n";

        List<String> deltas = new ArrayList<String>();
        AgentMessage msg = adapter.parseSseStream(
                new ByteArrayInputStream(sse.getBytes(StandardCharsets.UTF_8)),
                deltas::add,
                new CancelToken());

        assertEquals("Reading file...", msg.getText());
        assertEquals(Arrays.asList("Reading ", "file..."), deltas);
        assertEquals(AgentMessage.StopReason.TOOL_USE, msg.getStopReason());
        assertEquals(1, msg.getToolCalls().size());
        assertEquals("read_file", msg.getToolCalls().get(0).getName());
        assertEquals("README.md", msg.getToolCalls().get(0).getArguments().get("path"));
        assertNotNull(msg.getUsage());
        assertEquals(105, msg.getUsage().getTotalTokens());
        assertEquals(10, msg.getUsage().getCacheReadTokens());
    }

    @Test
    void multiProviderRouterDispatchesByProtocolAndRetriesTransientErrors() {
        final AtomicInteger anthropicAttempts = new AtomicInteger(0);
        final AtomicInteger googleAttempts = new AtomicInteger(0);

        MultiProviderLlmClient router = new MultiProviderLlmClient(
                ModelRegistry.defaults(),
                spec -> "key-for-" + spec.getProvider(),
                null,
                null,
                new RetryPolicy(3, 5L, 20L)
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
                return AgentMessage.assistant(
                        "ok-from-claude",
                        Collections.<AgentMessage.ToolCall>emptyList(),
                        AgentMessage.StopReason.STOP,
                        null);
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
                new LlmClient.LlmRequest(
                        "anthropic/claude-sonnet-4-20250514",
                        "",
                        Collections.singletonList(AgentMessage.user("hi")),
                        Collections.<LlmClient.ToolSpec>emptyList(),
                        1024,
                        false),
                s -> {},
                new CancelToken());
        assertEquals(AgentMessage.StopReason.STOP, claudeResp.getStopReason());
        assertEquals("ok-from-claude", claudeResp.getText());
        assertEquals(3, anthropicAttempts.get());

        AgentMessage geminiResp = router.stream(
                new LlmClient.LlmRequest(
                        "google/gemini-2.5-flash",
                        "",
                        Collections.singletonList(AgentMessage.user("hi")),
                        Collections.<LlmClient.ToolSpec>emptyList(),
                        1024,
                        false),
                s -> {},
                new CancelToken());
        assertEquals(AgentMessage.StopReason.ERROR, geminiResp.getStopReason());
        assertEquals(1, googleAttempts.get());
    }

    @Test
    void adaptersParseReasoningStreamsAcrossDeepSeekAnthropicAndGemini() throws Exception {
        // 1. OpenAI / DeepSeek reasoning_content
        OpenAiCompletionsAdapter openAi = new OpenAiCompletionsAdapter();
        String deepSeekSse = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"step 1, \"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"step 2.\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"Final answer.\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n";
        List<String> dsReasoning = new ArrayList<String>();
        List<String> dsText = new ArrayList<String>();
        AgentMessage dsMsg = openAi.parseSseStream(
                new ByteArrayInputStream(deepSeekSse.getBytes(StandardCharsets.UTF_8)),
                dsText::add,
                dsReasoning::add,
                new CancelToken());
        assertEquals("step 1, step 2.", dsMsg.getReasoningText());
        assertEquals("Final answer.", dsMsg.getText());
        assertEquals(Arrays.asList("step 1, ", "step 2."), dsReasoning);
        assertEquals(Collections.singletonList("Final answer."), dsText);

        // 2. Anthropic thinking_delta
        AnthropicMessagesAdapter anthropic = new AnthropicMessagesAdapter();
        String claudeSse = "data: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"thinking_delta\",\"thinking\":\"analyzing...\"}}\n\n"
                + "data: {\"type\":\"content_block_delta\",\"index\":1,\"delta\":{\"type\":\"text_delta\",\"text\":\"Done.\"}}\n\n"
                + "data: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":10}}\n";
        List<String> claudeReasoning = new ArrayList<String>();
        AgentMessage claudeMsg = anthropic.parseSseStream(
                new ByteArrayInputStream(claudeSse.getBytes(StandardCharsets.UTF_8)),
                null,
                claudeReasoning::add,
                new CancelToken());
        assertEquals("analyzing...", claudeMsg.getReasoningText());
        assertEquals("Done.", claudeMsg.getText());
        assertEquals(Collections.singletonList("analyzing..."), claudeReasoning);

        // 3. Gemini thought=true
        GoogleGeminiAdapter gemini = new GoogleGeminiAdapter();
        String geminiSse = "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"internal thought\",\"thought\":true},{\"text\":\"visible reply\"}]},\"finishReason\":\"STOP\"}]}\n";
        List<String> geminiReasoning = new ArrayList<String>();
        AgentMessage geminiMsg = gemini.parseSseStream(
                new ByteArrayInputStream(geminiSse.getBytes(StandardCharsets.UTF_8)),
                null,
                geminiReasoning::add,
                new CancelToken());
        assertEquals("internal thought", geminiMsg.getReasoningText());
        assertEquals("visible reply", geminiMsg.getText());
        assertEquals(Collections.singletonList("internal thought"), geminiReasoning);
    }
}
