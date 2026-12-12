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
import java.util.function.Consumer;

/**
 * Native Google Gemini Generative Language API SSE streaming adapter
 * (/v1beta/models/{model}:streamGenerateContent?alt=sse, mirrors Pi's google-generative-ai.ts).
 */
public class GoogleGeminiAdapter implements ProviderAdapter {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final HttpClient httpClient;

    public GoogleGeminiAdapter() {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .build();
    }

    @Override
    public ApiProtocol protocol() {
        return ApiProtocol.GOOGLE_GENERATIVE_AI;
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

            String endpoint = buildStreamEndpoint(model.baseUrl(), model.id());
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofMinutes(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            if (apiKey != null && !apiKey.isBlank()) {
                reqBuilder.header("x-goog-api-key", apiKey);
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

    static String buildStreamEndpoint(String baseUrl, String modelId) {
        String trimmed = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        if (trimmed.contains(":streamGenerateContent")) {
            return trimmed;
        }
        if (trimmed.endsWith("/v1beta")) {
            return trimmed + "/models/" + modelId + ":streamGenerateContent?alt=sse";
        }
        return trimmed + "/v1beta/models/" + modelId + ":streamGenerateContent?alt=sse";
    }

    Map<String, Object> buildRequestBody(ModelSpec model, LlmClient.LlmRequest request) {
        Map<String, Object> body = new LinkedHashMap<>();

        if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
            body.put("systemInstruction", Map.of(
                    "parts", List.of(Map.of("text", request.systemPrompt()))
            ));
        }

        List<Map<String, Object>> contents = new ArrayList<>();
        for (AgentMessage msg : request.messages()) {
            switch (msg.getRole()) {
                case USER -> contents.add(Map.of(
                        "role", "user",
                        "parts", List.of(Map.of("text", msg.getText() == null ? "" : msg.getText()))
                ));
                case COMPACTION_SUMMARY -> contents.add(Map.of(
                        "role", "user",
                        "parts", List.of(Map.of(
                                "text", "[Conversation Summary Checkpoint]\n" + (msg.getText() == null ? "" : msg.getText())
                        ))
                ));
                case TOOL_RESULT -> {
                    Map<String, Object> fnResp = new LinkedHashMap<>();
                    fnResp.put("name", msg.getToolName() == null ? "tool" : msg.getToolName());
                    fnResp.put("response", Map.of(
                            "output", msg.getText() == null ? "" : msg.getText(),
                            "isError", msg.isError()
                    ));
                    contents.add(Map.of(
                            "role", "user",
                            "parts", List.of(Map.of("functionResponse", fnResp))
                    ));
                }
                case ASSISTANT -> {
                    List<Map<String, Object>> parts = new ArrayList<>();
                    if (msg.getText() != null && !msg.getText().isEmpty()) {
                        parts.add(Map.of("text", msg.getText()));
                    }
                    for (AgentMessage.ToolCall tc : msg.getToolCalls()) {
                        Map<String, Object> fnCall = new LinkedHashMap<>();
                        fnCall.put("name", tc.name());
                        fnCall.put("args", tc.arguments() == null ? Map.of() : tc.arguments());
                        parts.add(Map.of("functionCall", fnCall));
                    }
                    if (!parts.isEmpty()) {
                        contents.add(Map.of("role", "model", "parts", parts));
                    }
                }
            }
        }
        body.put("contents", contents);

        if (request.tools() != null && !request.tools().isEmpty()) {
            List<Map<String, Object>> decls = new ArrayList<>();
            for (LlmClient.ToolSpec spec : request.tools()) {
                Map<String, Object> decl = new LinkedHashMap<>();
                decl.put("name", spec.name());
                decl.put("description", spec.description());
                decl.put("parameters", spec.parametersSchema());
                decls.add(decl);
            }
            body.put("tools", List.of(Map.of("functionDeclarations", decls)));
        }

        int maxTokens = request.maxTokens() > 0
                ? Math.min(request.maxTokens(), model.maxOutputTokens())
                : model.maxOutputTokens();
        body.put("generationConfig", Map.of("maxOutputTokens", maxTokens));
        return body;
    }

    AgentMessage parseSseStream(
            InputStream stream,
            Consumer<String> onTextDelta,
            CancelToken cancelToken
    ) throws Exception {
        StringBuilder textBuilder = new StringBuilder();
        List<AgentMessage.ToolCall> toolCalls = new ArrayList<>();
        String finishReasonRaw = null;
        AgentMessage.Usage usage = null;
        int callSeq = 0;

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
                JsonNode u = root.path("usageMetadata");
                if (u.isObject()) {
                    int prompt = u.path("promptTokenCount").asInt(0);
                    int output = u.path("candidatesTokenCount").asInt(0);
                    int cached = u.path("cachedContentTokenCount").asInt(0);
                    int total = u.path("totalTokenCount").asInt(prompt + output);
                    usage = new AgentMessage.Usage(prompt, output, cached, 0, total);
                }

                JsonNode candidates = root.path("candidates");
                if (candidates.isArray() && !candidates.isEmpty()) {
                    JsonNode cand = candidates.get(0);
                    if (cand.hasNonNull("finishReason")) {
                        finishReasonRaw = cand.get("finishReason").asText();
                    }
                    JsonNode parts = cand.path("content").path("parts");
                    if (parts.isArray()) {
                        for (JsonNode part : parts) {
                            if (part.hasNonNull("text")) {
                                String delta = part.get("text").asText();
                                if (!delta.isEmpty()) {
                                    textBuilder.append(delta);
                                    if (onTextDelta != null) {
                                        onTextDelta.accept(delta);
                                    }
                                }
                            }
                            if (part.hasNonNull("functionCall")) {
                                JsonNode fc = part.get("functionCall");
                                String name = fc.path("name").asText("");
                                Map<String, Object> args = fc.has("args")
                                        ? MAPPER.convertValue(fc.get("args"), new TypeReference<>() {})
                                        : Map.of();
                                String id = fc.hasNonNull("id") ? fc.get("id").asText() : ("gemini_call_" + (++callSeq));
                                toolCalls.add(new AgentMessage.ToolCall(id, name, args));
                            }
                        }
                    }
                }
            }
        }

        AgentMessage.StopReason stopReason = mapFinishReason(finishReasonRaw, !toolCalls.isEmpty());
        return AgentMessage.assistant(textBuilder.toString(), toolCalls, stopReason, usage);
    }

    private static AgentMessage.StopReason mapFinishReason(String raw, boolean hasToolCalls) {
        if ("MAX_TOKENS".equals(raw)) {
            return AgentMessage.StopReason.LENGTH;
        }
        if (hasToolCalls) {
            return AgentMessage.StopReason.TOOL_USE;
        }
        return AgentMessage.StopReason.STOP;
    }
}
