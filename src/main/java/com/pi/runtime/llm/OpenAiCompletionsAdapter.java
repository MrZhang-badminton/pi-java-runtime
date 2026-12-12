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
 * Native OpenAI-compatible /chat/completions SSE streaming adapter
 * (shared by OpenAI, DeepSeek, Qwen DashScope, Ollama, OpenRouter, etc.).
 * Mirrors Pi's packages/ai/src/api/openai-completions.ts.
 */
public class OpenAiCompletionsAdapter implements ProviderAdapter {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpClient httpClient;

    public OpenAiCompletionsAdapter() {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .build();
    }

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
        if (cancelToken != null && cancelToken.isCancelled()) {
            return AgentMessage.assistantError(AgentMessage.StopReason.ABORTED, "Cancelled before request");
        }

        try {
            Map<String, Object> body = buildRequestBody(model, request);
            String jsonBody = MAPPER.writeValueAsString(body);

            String baseUrl = model.baseUrl().endsWith("/")
                    ? model.baseUrl().substring(0, model.baseUrl().length() - 1)
                    : model.baseUrl();
            String endpoint = baseUrl.endsWith("/chat/completions") ? baseUrl : baseUrl + "/chat/completions";

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofMinutes(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            if (apiKey != null && !apiKey.isBlank()) {
                reqBuilder.header("Authorization", "Bearer " + apiKey);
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

    Map<String, Object> buildRequestBody(ModelSpec model, LlmClient.LlmRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model.id());
        body.put("stream", true);
        body.put("stream_options", Map.of("include_usage", true));

        int maxTokens = request.maxTokens() > 0
                ? Math.min(request.maxTokens(), model.maxOutputTokens())
                : model.maxOutputTokens();
        if (maxTokens > 0) {
            body.put("max_tokens", maxTokens);
        }

        List<Map<String, Object>> apiMessages = new ArrayList<>();
        if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
            apiMessages.add(Map.of("role", "system", "content", request.systemPrompt()));
        }
        for (AgentMessage msg : request.messages()) {
            apiMessages.add(toApiMessage(msg));
        }
        body.put("messages", apiMessages);

        if (request.tools() != null && !request.tools().isEmpty()) {
            List<Map<String, Object>> tools = new ArrayList<>();
            for (LlmClient.ToolSpec spec : request.tools()) {
                tools.add(Map.of(
                        "type", "function",
                        "function", Map.of(
                                "name", spec.name(),
                                "description", spec.description(),
                                "parameters", spec.parametersSchema()
                        )
                ));
            }
            body.put("tools", tools);
        }
        return body;
    }

    private Map<String, Object> toApiMessage(AgentMessage msg) {
        Map<String, Object> map = new LinkedHashMap<>();
        switch (msg.getRole()) {
            case USER -> {
                map.put("role", "user");
                map.put("content", msg.getText());
            }
            case COMPACTION_SUMMARY -> {
                map.put("role", "user");
                map.put("content", "<compaction-summary>\n" + msg.getText() + "\n</compaction-summary>");
            }
            case ASSISTANT -> {
                map.put("role", "assistant");
                map.put("content", msg.getText());
                if (!msg.getToolCalls().isEmpty()) {
                    List<Map<String, Object>> tcs = new ArrayList<>();
                    for (AgentMessage.ToolCall tc : msg.getToolCalls()) {
                        String argsJson;
                        try {
                            argsJson = MAPPER.writeValueAsString(tc.arguments());
                        } catch (Exception e) {
                            argsJson = "{}";
                        }
                        tcs.add(Map.of(
                                "id", tc.id(),
                                "type", "function",
                                "function", Map.of("name", tc.name(), "arguments", argsJson)
                        ));
                    }
                    map.put("tool_calls", tcs);
                }
            }
            case TOOL_RESULT -> {
                map.put("role", "tool");
                map.put("tool_call_id", msg.getToolCallId());
                map.put("content", msg.getText());
            }
        }
        return map;
    }

    private static class ToolCallAccumulator {
        String id = "";
        String name = "";
        final StringBuilder args = new StringBuilder();
    }

    AgentMessage parseSseStream(InputStream stream, Consumer<String> onTextDelta, CancelToken cancelToken)
            throws Exception {
        StringBuilder fullText = new StringBuilder();
        Map<Integer, ToolCallAccumulator> toolAccumulators = new TreeMap<>();
        AgentMessage.StopReason stopReason = AgentMessage.StopReason.STOP;
        AgentMessage.Usage usage = null;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (cancelToken != null && cancelToken.isCancelled()) {
                    return AgentMessage.assistantError(AgentMessage.StopReason.ABORTED, "Stream aborted");
                }
                if (!line.startsWith("data:")) {
                    continue;
                }
                String payload = line.substring(5).trim();
                if (payload.isEmpty() || "[DONE]".equals(payload)) {
                    continue;
                }

                JsonNode root = MAPPER.readTree(payload);
                JsonNode usageNode = root.get("usage");
                if (usageNode != null && !usageNode.isNull()) {
                    int prompt = usageNode.path("prompt_tokens").asInt(0);
                    int completion = usageNode.path("completion_tokens").asInt(0);
                    int total = usageNode.path("total_tokens").asInt(prompt + completion);
                    int cached = usageNode.path("prompt_tokens_details").path("cached_tokens").asInt(0);
                    usage = new AgentMessage.Usage(prompt - cached, completion, cached, 0, total);
                }

                JsonNode choices = root.get("choices");
                if (choices == null || !choices.isArray() || choices.isEmpty()) {
                    continue;
                }
                JsonNode choice = choices.get(0);
                JsonNode finishReason = choice.get("finish_reason");
                if (finishReason != null && !finishReason.isNull()) {
                    stopReason = mapFinishReason(finishReason.asText());
                }

                JsonNode delta = choice.get("delta");
                if (delta == null || delta.isNull()) {
                    continue;
                }
                JsonNode content = delta.get("content");
                if (content != null && !content.isNull()) {
                    String piece = content.asText();
                    fullText.append(piece);
                    if (onTextDelta != null) {
                        onTextDelta.accept(piece);
                    }
                }
                JsonNode deltaTools = delta.get("tool_calls");
                if (deltaTools != null && deltaTools.isArray()) {
                    for (JsonNode tcNode : deltaTools) {
                        int idx = tcNode.path("index").asInt(0);
                        ToolCallAccumulator acc = toolAccumulators.computeIfAbsent(idx, k -> new ToolCallAccumulator());
                        if (tcNode.hasNonNull("id")) {
                            acc.id = tcNode.get("id").asText();
                        }
                        JsonNode fn = tcNode.get("function");
                        if (fn != null) {
                            if (fn.hasNonNull("name")) {
                                acc.name += fn.get("name").asText();
                            }
                            if (fn.hasNonNull("arguments")) {
                                acc.args.append(fn.get("arguments").asText());
                            }
                        }
                    }
                }
            }
        }

        List<AgentMessage.ToolCall> toolCalls = new ArrayList<>();
        for (ToolCallAccumulator acc : toolAccumulators.values()) {
            Map<String, Object> parsedArgs = Map.of();
            String rawArgs = acc.args.toString().trim();
            if (!rawArgs.isEmpty()) {
                try {
                    parsedArgs = MAPPER.readValue(rawArgs, new TypeReference<>() {});
                } catch (Exception e) {
                    parsedArgs = Map.of("_raw", rawArgs, "_parseError", e.getMessage());
                }
            }
            toolCalls.add(new AgentMessage.ToolCall(acc.id, acc.name, parsedArgs));
        }

        if (!toolCalls.isEmpty() && stopReason == AgentMessage.StopReason.STOP) {
            stopReason = AgentMessage.StopReason.TOOL_USE;
        }
        return AgentMessage.assistant(fullText.toString(), toolCalls, stopReason, usage);
    }

    private AgentMessage.StopReason mapFinishReason(String reason) {
        return switch (reason) {
            case "tool_calls" -> AgentMessage.StopReason.TOOL_USE;
            case "length" -> AgentMessage.StopReason.LENGTH;
            default -> AgentMessage.StopReason.STOP;
        };
    }
}
