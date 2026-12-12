package com.pi.runtime.llm;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Native Anthropic Messages API (/v1/messages) SSE streaming adapter
 * (mirrors Pi's packages/ai/src/api/anthropic-messages.ts).
 * Supports streaming text, tool_use/tool_result blocks, prompt caching (respecting disableCache),
 * and full cache_read / cache_creation token usage reporting.
 */
public class AnthropicMessagesAdapter implements ProviderAdapter {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ANTHROPIC_VERSION = "2023-06-01";

    private final HttpClient httpClient;

    public AnthropicMessagesAdapter() {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .build();
    }

    @Override
    public ApiProtocol protocol() {
        return ApiProtocol.ANTHROPIC_MESSAGES;
    }

    @Override
    public AgentMessage stream(
            ModelSpec model,
            String apiKey,
            LlmClient.LlmRequest request,
            Consumer<String> onTextDelta,
            CancelToken cancelToken
    ) {
        if (cancelToken != null && cancelToken.isCancelled()) {
            return AgentMessage.assistantError(AgentMessage.StopReason.ABORTED, "Cancelled before request");
        }

        try {
            Map<String, Object> body = buildRequestBody(model, request);
            String jsonBody = MAPPER.writeValueAsString(body);

            String endpoint = normalizeMessagesEndpoint(model.baseUrl());
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofMinutes(3))
                    .header("Content-Type", "application/json")
                    .header("anthropic-version", ANTHROPIC_VERSION)
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            if (apiKey != null && !apiKey.isBlank()) {
                reqBuilder.header("x-api-key", apiKey);
            }

            HttpResponse<InputStream> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());

            if (response.statusCode() >= 400) {
                String errBody = new String(response.body().readAllBytes(), StandardCharsets.UTF_8);
                return AgentMessage.assistantError(
                        AgentMessage.StopReason.ERROR,
                        "HTTP " + response.statusCode() + ": " + errBody);
            }

            InputStream stream = response.body();
            if (cancelToken != null) {
                cancelToken.onCancel(() -> {
                    try {
                        stream.close();
                    } catch (Exception ignored) {
                    }
                });
            }

            return parseSseStream(stream, onTextDelta, cancelToken);
        } catch (Exception e) {
            if (cancelToken != null && cancelToken.isCancelled()) {
                return AgentMessage.assistantError(AgentMessage.StopReason.ABORTED, "Request aborted by user");
            }
            return AgentMessage.assistantError(AgentMessage.StopReason.ERROR, e.getMessage());
        }
    }

    static String normalizeMessagesEndpoint(String baseUrl) {
        String trimmed = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        if (trimmed.endsWith("/v1/messages")) {
            return trimmed;
        }
        if (trimmed.endsWith("/v1")) {
            return trimmed + "/messages";
        }
        return trimmed + "/v1/messages";
    }

    Map<String, Object> buildRequestBody(ModelSpec model, LlmClient.LlmRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model.id());
        int maxTokens = request.maxTokens() > 0
                ? Math.min(request.maxTokens(), model.maxOutputTokens())
                : model.maxOutputTokens();
        body.put("max_tokens", maxTokens);
        body.put("stream", true);

        boolean enableCache = model.supportsCacheControl() && !request.disableCache();

        if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
            Map<String, Object> sysBlock = new LinkedHashMap<>();
            sysBlock.put("type", "text");
            sysBlock.put("text", request.systemPrompt());
            if (enableCache) {
                sysBlock.put("cache_control", Map.of("type", "ephemeral"));
            }
            body.put("system", List.of(sysBlock));
        }

        List<Map<String, Object>> apiMessages = convertMessages(request.messages());
        body.put("messages", apiMessages);

        if (request.tools() != null && !request.tools().isEmpty()) {
            List<Map<String, Object>> tools = new ArrayList<>();
            for (int i = 0; i < request.tools().size(); i++) {
                LlmClient.ToolSpec spec = request.tools().get(i);
                Map<String, Object> toolObj = new LinkedHashMap<>();
                toolObj.put("name", spec.name());
                toolObj.put("description", spec.description());
                toolObj.put("input_schema", spec.parametersSchema());
                if (enableCache && i == request.tools().size() - 1) {
                    toolObj.put("cache_control", Map.of("type", "ephemeral"));
                }
                tools.add(toolObj);
            }
            body.put("tools", tools);
        }
        return body;
    }

    /**
     * Converts unified AgentMessages into Anthropic's strict alternating user/assistant messages.
     * Consecutive TOOL_RESULT messages are merged into a single user message with tool_result blocks.
     */
    private List<Map<String, Object>> convertMessages(List<AgentMessage> messages) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (AgentMessage msg : messages) {
            switch (msg.getRole()) {
                case USER -> appendUserBlock(result, Map.of("type", "text", "text", msg.getText() == null ? "" : msg.getText()));
                case COMPACTION_SUMMARY -> appendUserBlock(result, Map.of(
                        "type", "text",
                        "text", "[Conversation Summary Checkpoint]\n" + (msg.getText() == null ? "" : msg.getText())
                ));
                case TOOL_RESULT -> {
                    Map<String, Object> block = new LinkedHashMap<>();
                    block.put("type", "tool_result");
                    block.put("tool_use_id", msg.getToolCallId());
                    block.put("content", msg.getText() == null ? "" : msg.getText());
                    if (msg.isError()) {
                        block.put("is_error", true);
                    }
                    appendUserBlock(result, block);
                }
                case ASSISTANT -> {
                    List<Map<String, Object>> blocks = new ArrayList<>();
                    if (msg.getText() != null && !msg.getText().isEmpty()) {
                        blocks.add(Map.of("type", "text", "text", msg.getText()));
                    }
                    for (AgentMessage.ToolCall tc : msg.getToolCalls()) {
                        Map<String, Object> toolUse = new LinkedHashMap<>();
                        toolUse.put("type", "tool_use");
                        toolUse.put("id", tc.id());
                        toolUse.put("name", tc.name());
                        toolUse.put("input", tc.arguments() == null ? Map.of() : tc.arguments());
                        blocks.add(toolUse);
                    }
                    if (!blocks.isEmpty()) {
                        Map<String, Object> assistantMsg = new LinkedHashMap<>();
                        assistantMsg.put("role", "assistant");
                        assistantMsg.put("content", blocks);
                        result.add(assistantMsg);
                    }
                }
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private void appendUserBlock(List<Map<String, Object>> messages, Map<String, Object> block) {
        if (!messages.isEmpty() && "user".equals(messages.get(messages.size() - 1).get("role"))) {
            List<Map<String, Object>> existing = (List<Map<String, Object>>) messages.get(messages.size() - 1).get("content");
            existing.add(block);
        } else {
            List<Map<String, Object>> blocks = new ArrayList<>();
            blocks.add(block);
            Map<String, Object> userMsg = new LinkedHashMap<>();
            userMsg.put("role", "user");
            userMsg.put("content", blocks);
            messages.add(userMsg);
        }
    }

    AgentMessage parseSseStream(
            InputStream stream,
            Consumer<String> onTextDelta,
            CancelToken cancelToken
    ) throws Exception {
        StringBuilder textBuilder = new StringBuilder();
        Map<Integer, ToolCallAccumulator> toolAccumulators = new TreeMap<>();
        String stopReasonRaw = null;
        int inputTokens = 0;
        int outputTokens = 0;
        int cacheReadTokens = 0;
        int cacheWriteTokens = 0;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (cancelToken != null && cancelToken.isCancelled()) {
                    return AgentMessage.assistantError(AgentMessage.StopReason.ABORTED, "Stream aborted by user");
                }
                if (!line.startsWith("data:")) {
                    continue;
                }
                String payload = line.substring(5).trim();
                if (payload.isEmpty() || "[DONE]".equals(payload)) {
                    continue;
                }

                JsonNode root = MAPPER.readTree(payload);
                String type = root.path("type").asText("");
                switch (type) {
                    case "message_start" -> {
                        JsonNode u = root.path("message").path("usage");
                        if (u.isObject()) {
                            inputTokens = u.path("input_tokens").asInt(inputTokens);
                            cacheReadTokens = u.path("cache_read_input_tokens").asInt(cacheReadTokens);
                            cacheWriteTokens = u.path("cache_creation_input_tokens").asInt(cacheWriteTokens);
                        }
                    }
                    case "content_block_start" -> {
                        int idx = root.path("index").asInt(0);
                        JsonNode cb = root.path("content_block");
                        if ("tool_use".equals(cb.path("type").asText())) {
                            ToolCallAccumulator acc = new ToolCallAccumulator();
                            acc.id = cb.path("id").asText("toolu_" + idx);
                            acc.name = cb.path("name").asText("");
                            toolAccumulators.put(idx, acc);
                        }
                    }
                    case "content_block_delta" -> {
                        int idx = root.path("index").asInt(0);
                        JsonNode delta = root.path("delta");
                        String deltaType = delta.path("type").asText("");
                        if ("text_delta".equals(deltaType)) {
                            String deltaText = delta.path("text").asText("");
                            if (!deltaText.isEmpty()) {
                                textBuilder.append(deltaText);
                                if (onTextDelta != null) {
                                    onTextDelta.accept(deltaText);
                                }
                            }
                        } else if ("input_json_delta".equals(deltaType)) {
                            ToolCallAccumulator acc = toolAccumulators.get(idx);
                            if (acc != null) {
                                acc.argumentsJson.append(delta.path("partial_json").asText(""));
                            }
                        }
                    }
                    case "message_delta" -> {
                        JsonNode delta = root.path("delta");
                        if (delta.hasNonNull("stop_reason")) {
                            stopReasonRaw = delta.get("stop_reason").asText();
                        }
                        JsonNode u = root.path("usage");
                        if (u.isObject() && u.has("output_tokens")) {
                            outputTokens = u.path("output_tokens").asInt(outputTokens);
                        }
                    }
                    case "error" -> {
                        String msg = root.path("error").path("message").asText(payload);
                        return AgentMessage.assistantError(AgentMessage.StopReason.ERROR, "Anthropic error: " + msg);
                    }
                    default -> {
                        // content_block_stop, message_stop, ping
                    }
                }
            }
        }

        List<AgentMessage.ToolCall> toolCalls = new ArrayList<>();
        for (ToolCallAccumulator acc : toolAccumulators.values()) {
            Map<String, Object> args = parseArguments(acc.argumentsJson.toString());
            toolCalls.add(new AgentMessage.ToolCall(acc.id, acc.name, args));
        }

        AgentMessage.StopReason stopReason = mapStopReason(stopReasonRaw, !toolCalls.isEmpty());
        int total = inputTokens + outputTokens + cacheReadTokens + cacheWriteTokens;
        AgentMessage.Usage usage = total > 0
                ? new AgentMessage.Usage(inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, total)
                : null;
        return AgentMessage.assistant(textBuilder.toString(), toolCalls, stopReason, usage);
    }

    private static Map<String, Object> parseArguments(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return Map.of();
        }
        try {
            return MAPPER.readValue(rawJson, new TypeReference<>() {});
        } catch (Exception e) {
            return Map.of("_raw_malformed_json", rawJson);
        }
    }

    private static AgentMessage.StopReason mapStopReason(String raw, boolean hasToolCalls) {
        if ("max_tokens".equals(raw)) {
            return AgentMessage.StopReason.LENGTH;
        }
        if ("tool_use".equals(raw) || hasToolCalls) {
            return AgentMessage.StopReason.TOOL_USE;
        }
        return AgentMessage.StopReason.STOP;
    }

    private static final class ToolCallAccumulator {
        String id;
        String name;
        final StringBuilder argumentsJson = new StringBuilder();
    }
}
