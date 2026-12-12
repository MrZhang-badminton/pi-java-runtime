package com.pi.runtime.llm;

import com.alibaba.fastjson2.JSON;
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
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * Anthropic 原生 Messages API（/v1/messages）SSE 流式适配器
 * （对应 Pi 原版 packages/ai/src/api/anthropic-messages.ts）。
 *
 * 【学习重点：Anthropic 协议与 OpenAI 的 4 个核心差异】
 * 1. 鉴权头不同：使用 "x-api-key" + "anthropic-version"，而非 Bearer Token；
 * 2. 严格交替角色：messages 必须严格 user / assistant 交替，连续多条 TOOL_RESULT 必须合并为同一条 user 消息内的多个 tool_result block；
 * 3. Prompt Caching：支持在 system 块和最后一个 tool 定义上打 cache_control={"type":"ephemeral"}，
 *    当 ContextCompactor 传入 disableCache=true 时关闭缓存写入，避免一次性摘要污染主会话缓存；
 * 4. Token 统计分两次给：input_tokens / cache_* 在流开头的 message_start 中给，output_tokens 在流末尾的 message_delta 中给。
 *
 * @author pi-java-runtime
 */
public class AnthropicMessagesAdapter implements ProviderAdapter {

    private static final String ANTHROPIC_VERSION = "2023-06-01";
    private static final int HTTP_ERROR_THRESHOLD = 400;
    private static final String SSE_DATA_PREFIX = "data:";
    private static final String SSE_DONE_MARKER = "[DONE]";
    private static final int READ_BUFFER_SIZE = 4096;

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
        return stream(model, apiKey, request, onTextDelta, null, cancelToken);
    }

    /**
     * 向 Anthropic /v1/messages 发起流式请求并解析 SSE 事件流（支持 thinking_delta 思考流）。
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

            String endpoint = normalizeMessagesEndpoint(model.getBaseUrl());
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofMinutes(3))
                    .header("Content-Type", "application/json")
                    .header("anthropic-version", ANTHROPIC_VERSION)
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            if (apiKey != null && !apiKey.trim().isEmpty()) {
                reqBuilder.header("x-api-key", apiKey);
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

    /** 规范化 Anthropic 接口地址，兼容传根域名、带 /v1 或已完整带 /v1/messages 三种写法。 */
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

    /**
     * 构建 Anthropic /v1/messages 请求体。
     * 注意：max_tokens 在 Anthropic 协议里是必填字段；cache_control 由模型能力与 request.isDisableCache() 共同决定。
     *
     * @param model   模型元数据
     * @param request 统一请求对象
     * @return 请求体 Map
     */
    Map<String, Object> buildRequestBody(ModelSpec model, LlmClient.LlmRequest request) {
        Map<String, Object> body = new LinkedHashMap<String, Object>(8);
        body.put("model", model.getId());
        int maxTokens = request.getMaxTokens() > 0
                ? Math.min(request.getMaxTokens(), model.getMaxOutputTokens())
                : model.getMaxOutputTokens();
        body.put("max_tokens", Integer.valueOf(maxTokens));
        body.put("stream", Boolean.TRUE);

        // 只有模型支持缓存且调用方未禁用缓存（如普通对话轮）时才打 ephemeral 缓存断点
        boolean enableCache = model.isSupportsCacheControl() && !request.isDisableCache();

        // Anthropic 把 system prompt 放在顶层 system 字段，而非 messages[0]
        if (request.getSystemPrompt() != null && !request.getSystemPrompt().trim().isEmpty()) {
            Map<String, Object> sysBlock = new LinkedHashMap<String, Object>(4);
            sysBlock.put("type", "text");
            sysBlock.put("text", request.getSystemPrompt());
            if (enableCache) {
                sysBlock.put("cache_control", Collections.<String, Object>singletonMap("type", "ephemeral"));
            }
            body.put("system", Collections.singletonList(sysBlock));
        }

        List<Map<String, Object>> apiMessages = convertMessages(request.getMessages());
        body.put("messages", apiMessages);

        // Anthropic 工具参数字段名为 input_schema（OpenAI 叫 parameters）
        if (!request.getTools().isEmpty()) {
            int toolCount = request.getTools().size();
            List<Map<String, Object>> tools = new ArrayList<Map<String, Object>>(toolCount);
            for (int i = 0; i < toolCount; i++) {
                LlmClient.ToolSpec spec = request.getTools().get(i);
                Map<String, Object> toolObj = new LinkedHashMap<String, Object>(4);
                toolObj.put("name", spec.getName());
                toolObj.put("description", spec.getDescription());
                toolObj.put("input_schema", spec.getParametersSchema());
                // 在最后一个工具上打缓存断点，即可把整段工具定义纳入 Prompt Cache
                if (enableCache && i == toolCount - 1) {
                    toolObj.put("cache_control", Collections.<String, Object>singletonMap("type", "ephemeral"));
                }
                tools.add(toolObj);
            }
            body.put("tools", tools);
        }
        return body;
    }

    /**
     * 将内部消息列表转换为 Anthropic 要求的严格交替 user/assistant 消息序列。
     * 关键：一轮内产生的多条 TOOL_RESULT 会被自动合并进同一条 user 消息的 content 数组中。
     */
    private List<Map<String, Object>> convertMessages(List<AgentMessage> messages) {
        List<Map<String, Object>> result = new ArrayList<Map<String, Object>>(messages.size());
        for (AgentMessage msg : messages) {
            switch (msg.getRole()) {
                case USER: {
                    Map<String, Object> block = new LinkedHashMap<String, Object>(2);
                    block.put("type", "text");
                    block.put("text", msg.getText() == null ? "" : msg.getText());
                    appendUserBlock(result, block);
                    break;
                }
                case COMPACTION_SUMMARY: {
                    Map<String, Object> block = new LinkedHashMap<String, Object>(2);
                    block.put("type", "text");
                    block.put("text", "[Conversation Summary Checkpoint]\n" + (msg.getText() == null ? "" : msg.getText()));
                    appendUserBlock(result, block);
                    break;
                }
                case TOOL_RESULT: {
                    Map<String, Object> block = new LinkedHashMap<String, Object>(4);
                    block.put("type", "tool_result");
                    block.put("tool_use_id", msg.getToolCallId());
                    block.put("content", msg.getText() == null ? "" : msg.getText());
                    if (msg.isError()) {
                        block.put("is_error", Boolean.TRUE);
                    }
                    appendUserBlock(result, block);
                    break;
                }
                case ASSISTANT: {
                    List<Map<String, Object>> blocks = new ArrayList<Map<String, Object>>();
                    if (msg.getText() != null && !msg.getText().isEmpty()) {
                        Map<String, Object> textBlock = new LinkedHashMap<String, Object>(2);
                        textBlock.put("type", "text");
                        textBlock.put("text", msg.getText());
                        blocks.add(textBlock);
                    }
                    for (AgentMessage.ToolCall tc : msg.getToolCalls()) {
                        Map<String, Object> toolUse = new LinkedHashMap<String, Object>(4);
                        toolUse.put("type", "tool_use");
                        toolUse.put("id", tc.getId());
                        toolUse.put("name", tc.getName());
                        toolUse.put("input", tc.getArguments() == null ? Collections.<String, Object>emptyMap() : tc.getArguments());
                        blocks.add(toolUse);
                    }
                    if (!blocks.isEmpty()) {
                        Map<String, Object> assistantMsg = new LinkedHashMap<String, Object>(2);
                        assistantMsg.put("role", "assistant");
                        assistantMsg.put("content", blocks);
                        result.add(assistantMsg);
                    }
                    break;
                }
                default:
                    break;
            }
        }
        return result;
    }

    /**
     * 向消息列表追加一个 user content block：
     * 如果上一条已经是 user，则直接合并进它的 content 数组，避免出现连续两条 user 触发 Anthropic 400 报错。
     */
    @SuppressWarnings("unchecked")
    private void appendUserBlock(List<Map<String, Object>> messages, Map<String, Object> block) {
        if (!messages.isEmpty() && "user".equals(messages.get(messages.size() - 1).get("role"))) {
            List<Map<String, Object>> existing =
                    (List<Map<String, Object>>) messages.get(messages.size() - 1).get("content");
            existing.add(block);
        } else {
            List<Map<String, Object>> blocks = new ArrayList<Map<String, Object>>(2);
            blocks.add(block);
            Map<String, Object> userMsg = new LinkedHashMap<String, Object>(2);
            userMsg.put("role", "user");
            userMsg.put("content", blocks);
            messages.add(userMsg);
        }
    }

    /**
     * 解析 Anthropic SSE 事件流（兼容不传思考回调的旧签名）。
     */
    AgentMessage parseSseStream(
            InputStream stream,
            Consumer<String> onTextDelta,
            CancelToken cancelToken
    ) throws Exception {
        return parseSseStream(stream, onTextDelta, null, cancelToken);
    }

    /**
     * 解析 Anthropic SSE 事件流（message_start -> content_block_start/delta/stop -> message_delta -> message_stop），
     * 支持 text_delta、thinking_delta 与 input_json_delta。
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
        Map<Integer, ToolCallAccumulator> toolAccumulators = new TreeMap<Integer, ToolCallAccumulator>();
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
                String type = root.getString("type");
                if ("message_start".equals(type)) {
                    // 输入侧 Token（含缓存命中/写入）在流开始时一次性下发
                    JSONObject messageObj = root.getJSONObject("message");
                    JSONObject u = messageObj != null ? messageObj.getJSONObject("usage") : null;
                    if (u != null) {
                        inputTokens = u.getIntValue("input_tokens", inputTokens);
                        cacheReadTokens = u.getIntValue("cache_read_input_tokens", cacheReadTokens);
                        cacheWriteTokens = u.getIntValue("cache_creation_input_tokens", cacheWriteTokens);
                    }
                } else if ("content_block_start".equals(type)) {
                    // 每个新内容块都有唯一 index；若类型是 tool_use，先记录 id 与 name
                    int idx = root.getIntValue("index", 0);
                    JSONObject cb = root.getJSONObject("content_block");
                    if (cb != null && "tool_use".equals(cb.getString("type"))) {
                        ToolCallAccumulator acc = new ToolCallAccumulator();
                        String idVal = cb.getString("id");
                        acc.id = idVal != null ? idVal : ("toolu_" + idx);
                        String nameVal = cb.getString("name");
                        acc.name = nameVal != null ? nameVal : "";
                        toolAccumulators.put(Integer.valueOf(idx), acc);
                    }
                } else if ("content_block_delta".equals(type)) {
                    int idx = root.getIntValue("index", 0);
                    JSONObject delta = root.getJSONObject("delta");
                    if (delta == null) {
                        continue;
                    }
                    String deltaType = delta.getString("type");
                    if ("text_delta".equals(deltaType)) {
                        String deltaText = delta.getString("text");
                        if (deltaText != null && !deltaText.isEmpty()) {
                            textBuilder.append(deltaText);
                            if (onTextDelta != null) {
                                onTextDelta.accept(deltaText);
                            }
                        }
                    } else if ("thinking_delta".equals(deltaType)) {
                        // Claude Extended Thinking 的思考块增量
                        String thinkingText = delta.getString("thinking");
                        if (thinkingText != null && !thinkingText.isEmpty()) {
                            reasoningBuilder.append(thinkingText);
                            if (onReasoningDelta != null) {
                                onReasoningDelta.accept(thinkingText);
                            }
                        }
                    } else if ("input_json_delta".equals(deltaType)) {
                        // 工具调用的 JSON 参数通过 partial_json 分片流式下发，按 index 拼接
                        ToolCallAccumulator acc = toolAccumulators.get(Integer.valueOf(idx));
                        String partial = delta.getString("partial_json");
                        if (acc != null && partial != null) {
                            acc.argumentsJson.append(partial);
                        }
                    }
                } else if ("message_delta".equals(type)) {
                    // 流结束前下发最终 stop_reason 与累计 output_tokens
                    JSONObject delta = root.getJSONObject("delta");
                    if (delta != null && delta.getString("stop_reason") != null) {
                        stopReasonRaw = delta.getString("stop_reason");
                    }
                    JSONObject u = root.getJSONObject("usage");
                    if (u != null && u.containsKey("output_tokens")) {
                        outputTokens = u.getIntValue("output_tokens", outputTokens);
                    }
                } else if ("error".equals(type)) {
                    // 流中错误事件（如 overloaded_error）直接包装为 ERROR 返回，交由 RetryPolicy 判断是否重试
                    JSONObject errObj = root.getJSONObject("error");
                    String msg = (errObj != null && errObj.getString("message") != null)
                            ? errObj.getString("message")
                            : payload;
                    return AgentMessage.assistantError(AgentMessage.StopReason.ERROR, "Anthropic error: " + msg);
                }
            }
        }

        List<AgentMessage.ToolCall> toolCalls = new ArrayList<AgentMessage.ToolCall>(toolAccumulators.size());
        for (ToolCallAccumulator acc : toolAccumulators.values()) {
            Map<String, Object> args = parseArguments(acc.argumentsJson.toString());
            toolCalls.add(new AgentMessage.ToolCall(acc.id, acc.name, args));
        }

        AgentMessage.StopReason stopReason = mapStopReason(stopReasonRaw, !toolCalls.isEmpty());
        int total = inputTokens + outputTokens + cacheReadTokens + cacheWriteTokens;
        AgentMessage.Usage usage = total > 0
                ? new AgentMessage.Usage(inputTokens, outputTokens, cacheReadTokens, cacheWriteTokens, total)
                : null;
        return AgentMessage.assistant(
                textBuilder.toString(), reasoningBuilder.toString(), toolCalls, stopReason, usage);
    }

    /** 将拼接完成的工具参数 JSON 反序列化为 Map；若因截断导致 JSON 残缺，保留原始文本便于排查。 */
    private static Map<String, Object> parseArguments(String rawJson) {
        if (rawJson == null || rawJson.trim().isEmpty()) {
            return Collections.emptyMap();
        }
        try {
            Map<String, Object> parsed = JSON.parseObject(rawJson, new TypeReference<Map<String, Object>>() {});
            return parsed != null ? parsed : Collections.<String, Object>emptyMap();
        } catch (Exception e) {
            return Collections.<String, Object>singletonMap("_raw_malformed_json", rawJson);
        }
    }

    /** 将 Anthropic stop_reason（max_tokens / tool_use / end_turn）映射为内部统一枚举。 */
    private static AgentMessage.StopReason mapStopReason(String raw, boolean hasToolCalls) {
        if ("max_tokens".equals(raw)) {
            return AgentMessage.StopReason.LENGTH;
        }
        if ("tool_use".equals(raw) || hasToolCalls) {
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

    private static final class ToolCallAccumulator {
        private String id;
        private String name;
        private final StringBuilder argumentsJson = new StringBuilder();
    }
}
