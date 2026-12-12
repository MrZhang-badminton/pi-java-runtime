package com.pi.runtime.llm;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.TypeReference;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Google Gemini 原生 Generative Language API SSE 流式适配器
 * （/v1beta/models/{model}:streamGenerateContent?alt=sse，对应 Pi 原版 google-generative-ai.ts）。
 *
 * 【学习重点：Gemini 协议与 OpenAI/Anthropic 的核心差异】
 * 1. 模型名拼在 URL 路径里而非请求体 JSON 中，鉴权通过请求头 "x-goog-api-key" 传递；
 * 2. 助手角色名是 "model" 而非 "assistant"，每条消息的内容统一包在 "parts" 数组中；
 * 3. 工具调用通过 "functionCall"（无需分片拼 JSON，每次完整给出 args 对象）与 "functionResponse" 交互。
 *
 * @author pi-java-runtime
 */
public class GoogleGeminiAdapter implements ProviderAdapter {

    private static final int HTTP_ERROR_THRESHOLD = 400;
    private static final String SSE_DATA_PREFIX = "data:";
    private static final String SSE_DONE_MARKER = "[DONE]";
    private static final int READ_BUFFER_SIZE = 4096;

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
        return stream(model, apiKey, request, onTextDelta, null, cancelToken);
    }

    /**
     * 向 Gemini streamGenerateContent 端点发起流式请求并解析 SSE 响应（支持 thought 思考块）。
     */
    @Override
    public AgentMessage stream(
            ModelSpec model,
            String apiKey,
            LlmClient.LlmRequest request,
            Consumer<String> onTextDelta,
            Consumer<String> onReasoningDelta,
            CancelToken cancelToken
    ) {
        if (cancelToken != null && cancelToken.isCancelled()) {
            return AgentMessage.assistantError(AgentMessage.StopReason.ABORTED, "Cancelled before request");
        }

        try {
            Map<String, Object> body = buildRequestBody(model, request);
            String jsonBody = JSON.toJSONString(body);

            String endpoint = buildStreamEndpoint(model.getBaseUrl(), model.getId());
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofMinutes(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            if (apiKey != null && !apiKey.trim().isEmpty()) {
                reqBuilder.header("x-goog-api-key", apiKey);
            }

            HttpResponse<InputStream> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());

            if (response.statusCode() >= HTTP_ERROR_THRESHOLD) {
                String errBody = readStreamAsUtf8(response.body());
                return AgentMessage.assistantError(
                        AgentMessage.StopReason.ERROR,
                        "HTTP " + response.statusCode() + ": " + errBody);
            }

            final InputStream stream = response.body();
            if (cancelToken != null) {
                cancelToken.onCancel(new Runnable() {
                    @Override
                    public void run() {
                        closeQuietly(stream);
                    }
                });
            }

            return parseSseStream(stream, onTextDelta, onReasoningDelta, cancelToken);
        } catch (Exception e) {
            if (cancelToken != null && cancelToken.isCancelled()) {
                return AgentMessage.assistantError(AgentMessage.StopReason.ABORTED, "Request aborted by user");
            }
            return AgentMessage.assistantError(AgentMessage.StopReason.ERROR, e.getMessage());
        }
    }

    /** 拼装 Gemini 流式 SSE 端点 URL（必须带 ?alt=sse 才会返回标准 SSE 行流）。 */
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

    /**
     * 将内部统一请求转换为 Gemini generateContent 请求体（systemInstruction + contents + functionDeclarations）。
     *
     * @param model   模型元数据
     * @param request 统一请求对象
     * @return 请求体 Map
     */
    Map<String, Object> buildRequestBody(ModelSpec model, LlmClient.LlmRequest request) {
        Map<String, Object> body = new LinkedHashMap<String, Object>(4);

        if (request.getSystemPrompt() != null && !request.getSystemPrompt().trim().isEmpty()) {
            Map<String, Object> textPart = Collections.<String, Object>singletonMap("text", request.getSystemPrompt());
            body.put("systemInstruction", Collections.<String, Object>singletonMap("parts", Collections.singletonList(textPart)));
        }

        List<Map<String, Object>> contents = new ArrayList<Map<String, Object>>(request.getMessages().size());
        for (AgentMessage msg : request.getMessages()) {
            switch (msg.getRole()) {
                case USER: {
                    Map<String, Object> part = Collections.<String, Object>singletonMap("text", msg.getText() == null ? "" : msg.getText());
                    contents.add(buildContentMessage("user", Collections.singletonList(part)));
                    break;
                }
                case COMPACTION_SUMMARY: {
                    String summaryText = "[Conversation Summary Checkpoint]\n" + (msg.getText() == null ? "" : msg.getText());
                    Map<String, Object> part = Collections.<String, Object>singletonMap("text", summaryText);
                    contents.add(buildContentMessage("user", Collections.singletonList(part)));
                    break;
                }
                case TOOL_RESULT: {
                    // Gemini 工具结果用 functionResponse 包装，并按函数名（name）与上轮 functionCall 对应
                    Map<String, Object> respPayload = new LinkedHashMap<String, Object>(2);
                    respPayload.put("output", msg.getText() == null ? "" : msg.getText());
                    respPayload.put("isError", Boolean.valueOf(msg.isError()));

                    Map<String, Object> fnResp = new LinkedHashMap<String, Object>(2);
                    fnResp.put("name", msg.getToolName() == null ? "tool" : msg.getToolName());
                    fnResp.put("response", respPayload);

                    Map<String, Object> part = Collections.<String, Object>singletonMap("functionResponse", fnResp);
                    contents.add(buildContentMessage("user", Collections.singletonList(part)));
                    break;
                }
                case ASSISTANT: {
                    List<Map<String, Object>> parts = new ArrayList<Map<String, Object>>();
                    if (msg.getText() != null && !msg.getText().isEmpty()) {
                        parts.add(Collections.<String, Object>singletonMap("text", msg.getText()));
                    }
                    for (AgentMessage.ToolCall tc : msg.getToolCalls()) {
                        Map<String, Object> fnCall = new LinkedHashMap<String, Object>(2);
                        fnCall.put("name", tc.getName());
                        fnCall.put("args", tc.getArguments() == null ? Collections.<String, Object>emptyMap() : tc.getArguments());
                        parts.add(Collections.<String, Object>singletonMap("functionCall", fnCall));
                    }
                    if (!parts.isEmpty()) {
                        contents.add(buildContentMessage("model", parts));
                    }
                    break;
                }
                default:
                    break;
            }
        }
        body.put("contents", contents);

        if (!request.getTools().isEmpty()) {
            List<Map<String, Object>> decls = new ArrayList<Map<String, Object>>(request.getTools().size());
            for (LlmClient.ToolSpec spec : request.getTools()) {
                Map<String, Object> decl = new LinkedHashMap<String, Object>(4);
                decl.put("name", spec.getName());
                decl.put("description", spec.getDescription());
                decl.put("parameters", spec.getParametersSchema());
                decls.add(decl);
            }
            Map<String, Object> toolWrapper = Collections.<String, Object>singletonMap("functionDeclarations", decls);
            body.put("tools", Collections.singletonList(toolWrapper));
        }

        int maxTokens = request.getMaxTokens() > 0
                ? Math.min(request.getMaxTokens(), model.getMaxOutputTokens())
                : model.getMaxOutputTokens();
        body.put("generationConfig", Collections.<String, Object>singletonMap("maxOutputTokens", Integer.valueOf(maxTokens)));
        return body;
    }

    private Map<String, Object> buildContentMessage(String role, List<Map<String, Object>> parts) {
        Map<String, Object> item = new LinkedHashMap<String, Object>(2);
        item.put("role", role);
        item.put("parts", parts);
        return item;
    }

    /**
     * 逐行解析 Gemini SSE 响应（兼容不传思考回调的旧签名）。
     */
    AgentMessage parseSseStream(
            InputStream stream,
            Consumer<String> onTextDelta,
            CancelToken cancelToken
    ) throws Exception {
        return parseSseStream(stream, onTextDelta, null, cancelToken);
    }

    /**
     * 逐行解析 Gemini SSE 响应，提取正文增量、thought 思考块、functionCall 与 usageMetadata。
     *
     * @param stream           HTTP 响应流
     * @param onTextDelta      正文文本增量回调
     * @param onReasoningDelta 思考过程增量回调（可为 null）
     * @param cancelToken      取消令牌
     * @return 完整助手消息
     * @throws Exception IO 或 JSON 解析异常
     */
    AgentMessage parseSseStream(
            InputStream stream,
            Consumer<String> onTextDelta,
            Consumer<String> onReasoningDelta,
            CancelToken cancelToken
    ) throws Exception {
        StringBuilder textBuilder = new StringBuilder();
        StringBuilder reasoningBuilder = new StringBuilder();
        List<AgentMessage.ToolCall> toolCalls = new ArrayList<AgentMessage.ToolCall>();
        String finishReasonRaw = null;
        AgentMessage.Usage usage = null;
        // Gemini 部分版本不返回 toolCall id，用本地递增序号兜底生成唯一 id
        int callSeq = 0;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (cancelToken != null && cancelToken.isCancelled()) {
                    return AgentMessage.assistantError(AgentMessage.StopReason.ABORTED, "Stream aborted by user");
                }
                if (!line.startsWith(SSE_DATA_PREFIX)) {
                    continue;
                }
                String payload = line.substring(SSE_DATA_PREFIX.length()).trim();
                if (payload.isEmpty() || SSE_DONE_MARKER.equals(payload)) {
                    continue;
                }

                JSONObject root = JSON.parseObject(payload);
                if (root == null) {
                    continue;
                }

                // 每个 chunk 都可能携带最新累计的 usageMetadata，直接覆盖取最终值即可
                JSONObject u = root.getJSONObject("usageMetadata");
                if (u != null) {
                    int prompt = u.getIntValue("promptTokenCount", 0);
                    int output = u.getIntValue("candidatesTokenCount", 0);
                    int cached = u.getIntValue("cachedContentTokenCount", 0);
                    int total = u.getIntValue("totalTokenCount", prompt + output);
                    usage = new AgentMessage.Usage(prompt, output, cached, 0, total);
                }

                JSONArray candidates = root.getJSONArray("candidates");
                if (candidates != null && !candidates.isEmpty()) {
                    JSONObject cand = candidates.getJSONObject(0);
                    if (cand == null) {
                        continue;
                    }
                    if (cand.getString("finishReason") != null) {
                        finishReasonRaw = cand.getString("finishReason");
                    }
                    JSONObject contentObj = cand.getJSONObject("content");
                    JSONArray parts = contentObj != null ? contentObj.getJSONArray("parts") : null;
                    if (parts != null) {
                        for (int i = 0; i < parts.size(); i++) {
                            JSONObject part = parts.getJSONObject(i);
                            if (part == null) {
                                continue;
                            }
                            String delta = part.getString("text");
                            boolean isThought = Boolean.TRUE.equals(part.getBoolean("thought"));
                            if (delta != null && !delta.isEmpty()) {
                                if (isThought) {
                                    // Gemini 思考模型的 thought=true 文本归入思考流，不混入最终正文
                                    reasoningBuilder.append(delta);
                                    if (onReasoningDelta != null) {
                                        onReasoningDelta.accept(delta);
                                    }
                                } else {
                                    textBuilder.append(delta);
                                    if (onTextDelta != null) {
                                        onTextDelta.accept(delta);
                                    }
                                }
                            }
                            JSONObject fc = part.getJSONObject("functionCall");
                            if (fc != null) {
                                String name = fc.getString("name");
                                if (name == null) {
                                    name = "";
                                }
                                JSONObject argsObj = fc.getJSONObject("args");
                                Map<String, Object> args = argsObj != null
                                        ? argsObj.to(new TypeReference<Map<String, Object>>() {})
                                        : Collections.<String, Object>emptyMap();
                                String fcId = fc.getString("id");
                                String id = fcId != null ? fcId : ("gemini_call_" + (++callSeq));
                                toolCalls.add(new AgentMessage.ToolCall(id, name, args));
                            }
                        }
                    }
                }
            }
        }

        AgentMessage.StopReason stopReason = mapFinishReason(finishReasonRaw, !toolCalls.isEmpty());
        return AgentMessage.assistant(
                textBuilder.toString(), reasoningBuilder.toString(), toolCalls, stopReason, usage);
    }

    /** 将 Gemini finishReason（MAX_TOKENS / STOP）映射为内部统一 {@link AgentMessage.StopReason}。 */
    private static AgentMessage.StopReason mapFinishReason(String raw, boolean hasToolCalls) {
        if ("MAX_TOKENS".equals(raw)) {
            return AgentMessage.StopReason.LENGTH;
        }
        if (hasToolCalls) {
            return AgentMessage.StopReason.TOOL_USE;
        }
        return AgentMessage.StopReason.STOP;
    }

    private static String readStreamAsUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[READ_BUFFER_SIZE];
        int len;
        while ((len = in.read(buffer)) != -1) {
            out.write(buffer, 0, len);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // 取消阶段关闭流可能抛出已关闭异常，属于预期行为
        }
    }
}
