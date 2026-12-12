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
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * OpenAI 兼容 /chat/completions 协议的原生 SSE 流式适配器
 * （OpenAI、DeepSeek、Qwen DashScope、Ollama、OpenRouter 等均共用此适配器）。
 * 对应 Pi 原版 packages/ai/src/api/openai-completions.ts。
 *
 * 【学习重点】
 * 1. 零第三方 LLM SDK，直接构造标准 JSON 请求体并逐行解析 SSE 文本流；
 * 2. 工具调用在流式响应中按 index 分片到达，需用 ToolCallAccumulator 按下标拼接完整参数 JSON；
 * 3. CancelToken 取消时直接 close() 响应流，立刻打断阻塞在 readLine() 的线程。
 *
 * @author pi-java-runtime
 */
public class OpenAiCompletionsAdapter implements ProviderAdapter {

    private static final int HTTP_ERROR_THRESHOLD = 400;
    private static final String SSE_DATA_PREFIX = "data:";
    private static final String SSE_DONE_MARKER = "[DONE]";
    private static final int READ_BUFFER_SIZE = 4096;

    /** 复用同一个 HttpClient 实例，共享连接池与线程池，避免每次请求重复建连。 */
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
        return stream(model, apiKey, request, onTextDelta, null, cancelToken);
    }

    /**
     * 向 OpenAI 兼容接口发起流式 POST /chat/completions 请求并解析 SSE 响应（支持 reasoning_content 思考流）。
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

            // 规范化 URL：兼容用户配置末尾带 '/' 或已包含 '/chat/completions' 的情况
            String baseUrl = model.getBaseUrl().endsWith("/")
                    ? model.getBaseUrl().substring(0, model.getBaseUrl().length() - 1)
                    : model.getBaseUrl();
            String endpoint = baseUrl.endsWith("/chat/completions") ? baseUrl : baseUrl + "/chat/completions";

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofMinutes(3))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
            if (apiKey != null && !apiKey.trim().isEmpty()) {
                reqBuilder.header("Authorization", "Bearer " + apiKey);
            }

            // 以 InputStream 形式接收响应，实现真正的边到边读（SSE 流式）
            HttpResponse<InputStream> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofInputStream());

            // 4xx/5xx 非流式错误：读出错误体后包装为 ERROR 消息，交由上层 RetryPolicy 决定是否重试
            if (response.statusCode() >= HTTP_ERROR_THRESHOLD) {
                String errBody = readStreamAsUtf8(response.body());
                return AgentMessage.assistantError(
                        AgentMessage.StopReason.ERROR,
                        "HTTP " + response.statusCode() + ": " + errBody);
            }

            final InputStream stream = response.body();
            // 注册取消回调：用户在任意时刻输入 /abort，立即关闭底层流，强行唤醒阻塞中的 readLine()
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

    /**
     * 将内部统一请求组装为 OpenAI /chat/completions JSON 请求体。
     * 注意：model 字段使用 model.getId()（不含 "deepseek/" 这类本地厂商前缀）。
     *
     * @param model   已解析的模型元数据
     * @param request 统一请求对象
     * @return 可直接序列化为 JSON 的请求体 Map
     */
    Map<String, Object> buildRequestBody(ModelSpec model, LlmClient.LlmRequest request) {
        Map<String, Object> body = new LinkedHashMap<String, Object>(8);
        body.put("model", model.getId());
        body.put("stream", Boolean.TRUE);
        // 显式要求流式末尾返回 usage 字段，供 ContextCompactor 做真实 Token 估算
        body.put("stream_options", Collections.<String, Object>singletonMap("include_usage", Boolean.TRUE));

        // 取请求值与模型硬上限的较小值，防止超出上游 max_tokens 报 400
        int maxTokens = request.getMaxTokens() > 0
                ? Math.min(request.getMaxTokens(), model.getMaxOutputTokens())
                : model.getMaxOutputTokens();
        if (maxTokens > 0) {
            body.put("max_tokens", Integer.valueOf(maxTokens));
        }

        // OpenAI 协议把 systemPrompt 放在 messages 数组的第一条（role="system"）
        List<Map<String, Object>> apiMessages = new ArrayList<Map<String, Object>>(request.getMessages().size() + 1);
        if (request.getSystemPrompt() != null && !request.getSystemPrompt().trim().isEmpty()) {
            Map<String, Object> sysMsg = new LinkedHashMap<String, Object>(2);
            sysMsg.put("role", "system");
            sysMsg.put("content", request.getSystemPrompt());
            apiMessages.add(sysMsg);
        }
        for (AgentMessage msg : request.getMessages()) {
            apiMessages.add(toApiMessage(msg));
        }
        body.put("messages", apiMessages);

        // 转换工具 Schema 为 OpenAI function calling 格式
        if (!request.getTools().isEmpty()) {
            List<Map<String, Object>> tools = new ArrayList<Map<String, Object>>(request.getTools().size());
            for (LlmClient.ToolSpec spec : request.getTools()) {
                Map<String, Object> fn = new LinkedHashMap<String, Object>(4);
                fn.put("name", spec.getName());
                fn.put("description", spec.getDescription());
                fn.put("parameters", spec.getParametersSchema());

                Map<String, Object> toolObj = new LinkedHashMap<String, Object>(2);
                toolObj.put("type", "function");
                toolObj.put("function", fn);
                tools.add(toolObj);
            }
            body.put("tools", tools);
        }
        return body;
    }

    /** 将单条内部 {@link AgentMessage} 映射为 OpenAI messages 数组中的 JSON 对象。 */
    private Map<String, Object> toApiMessage(AgentMessage msg) {
        Map<String, Object> map = new LinkedHashMap<String, Object>(4);
        switch (msg.getRole()) {
            case USER:
                map.put("role", "user");
                map.put("content", msg.getText());
                break;
            case COMPACTION_SUMMARY:
                // 压缩摘要在协议层作为 user 消息注入，并用 XML 标签包裹以区分普通用户提问
                map.put("role", "user");
                map.put("content", "<compaction-summary>\n" + msg.getText() + "\n</compaction-summary>");
                break;
            case ASSISTANT:
                map.put("role", "assistant");
                map.put("content", msg.getText());
                if (!msg.getToolCalls().isEmpty()) {
                    List<Map<String, Object>> tcs = new ArrayList<Map<String, Object>>(msg.getToolCalls().size());
                    for (AgentMessage.ToolCall tc : msg.getToolCalls()) {
                        String argsJson;
                        try {
                            argsJson = JSON.toJSONString(tc.getArguments());
                        } catch (Exception e) {
                            argsJson = "{}";
                        }
                        Map<String, Object> fnObj = new LinkedHashMap<String, Object>(2);
                        fnObj.put("name", tc.getName());
                        fnObj.put("arguments", argsJson);

                        Map<String, Object> tcObj = new LinkedHashMap<String, Object>(4);
                        tcObj.put("id", tc.getId());
                        tcObj.put("type", "function");
                        tcObj.put("function", fnObj);
                        tcs.add(tcObj);
                    }
                    map.put("tool_calls", tcs);
                }
                break;
            case TOOL_RESULT:
                // OpenAI 协议要求每条工具结果单独占一条 role="tool" 消息，并用 tool_call_id 配对
                map.put("role", "tool");
                map.put("tool_call_id", msg.getToolCallId());
                map.put("content", msg.getText());
                break;
            default:
                map.put("role", "user");
                map.put("content", msg.getText());
                break;
        }
        return map;
    }

    /** 用于在 SSE 分片到达期间按 index 累加单个 tool_call 的 id、name 与参数 JSON 片段。 */
    private static final class ToolCallAccumulator {
        private String id = "";
        private String name = "";
        private final StringBuilder args = new StringBuilder();
    }

    /**
     * 逐行读取 OpenAI SSE 响应流（兼容不传思考回调的旧签名）。
     */
    AgentMessage parseSseStream(InputStream stream, Consumer<String> onTextDelta, CancelToken cancelToken)
            throws Exception {
        return parseSseStream(stream, onTextDelta, null, cancelToken);
    }

    /**
     * 逐行读取 OpenAI SSE 响应流，实时回调正文与思考增量（DeepSeek reasoning_content / OpenRouter reasoning），
     * 并在流结束后拼装完整的 {@link AgentMessage}。
     *
     * @param stream           HTTP 响应输入流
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
        StringBuilder fullText = new StringBuilder();
        StringBuilder reasoningText = new StringBuilder();
        // 使用 TreeMap 保证最终 toolCalls 列表按上游返回的 index 升序排列
        Map<Integer, ToolCallAccumulator> toolAccumulators = new TreeMap<Integer, ToolCallAccumulator>();
        AgentMessage.StopReason stopReason = AgentMessage.StopReason.STOP;
        AgentMessage.Usage usage = null;

        try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (cancelToken != null && cancelToken.isCancelled()) {
                    return AgentMessage.assistantError(AgentMessage.StopReason.ABORTED, "Stream aborted");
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

                // 解析 Token 用量（通常出现在流式最后一条 choices 为空的 chunk 中）
                JSONObject usageNode = root.getJSONObject("usage");
                if (usageNode != null) {
                    int prompt = usageNode.getIntValue("prompt_tokens", 0);
                    int completion = usageNode.getIntValue("completion_tokens", 0);
                    int total = usageNode.getIntValue("total_tokens", prompt + completion);
                    JSONObject promptDetails = usageNode.getJSONObject("prompt_tokens_details");
                    int cached = promptDetails != null ? promptDetails.getIntValue("cached_tokens", 0) : 0;
                    usage = new AgentMessage.Usage(prompt - cached, completion, cached, 0, total);
                }

                JSONArray choices = root.getJSONArray("choices");
                if (choices == null || choices.isEmpty()) {
                    continue;
                }
                JSONObject choice = choices.getJSONObject(0);
                if (choice == null) {
                    continue;
                }
                String finishReason = choice.getString("finish_reason");
                if (finishReason != null) {
                    stopReason = mapFinishReason(finishReason);
                }

                JSONObject delta = choice.getJSONObject("delta");
                if (delta == null) {
                    continue;
                }

                // 1. 思考/推理增量（DeepSeek-R1/reasoner 使用 reasoning_content，部分代理使用 reasoning）
                String reasoningPiece = delta.getString("reasoning_content");
                if (reasoningPiece == null) {
                    reasoningPiece = delta.getString("reasoning");
                }
                if (reasoningPiece != null && !reasoningPiece.isEmpty()) {
                    reasoningText.append(reasoningPiece);
                    if (onReasoningDelta != null) {
                        onReasoningDelta.accept(reasoningPiece);
                    }
                }

                // 2. 增量正文文本：累加并实时回调给 CLI 打印
                String piece = delta.getString("content");
                if (piece != null) {
                    fullText.append(piece);
                    if (onTextDelta != null) {
                        onTextDelta.accept(piece);
                    }
                }

                // 3. 增量工具调用：按 index 分别拼接 id、函数名与 JSON 参数片段
                JSONArray deltaTools = delta.getJSONArray("tool_calls");
                if (deltaTools != null) {
                    for (int i = 0; i < deltaTools.size(); i++) {
                        JSONObject tcNode = deltaTools.getJSONObject(i);
                        if (tcNode == null) {
                            continue;
                        }
                        int idx = tcNode.getIntValue("index", 0);
                        Integer key = Integer.valueOf(idx);
                        ToolCallAccumulator acc = toolAccumulators.get(key);
                        if (acc == null) {
                            acc = new ToolCallAccumulator();
                            toolAccumulators.put(key, acc);
                        }
                        String tcId = tcNode.getString("id");
                        if (tcId != null) {
                            acc.id = tcId;
                        }
                        JSONObject fn = tcNode.getJSONObject("function");
                        if (fn != null) {
                            String fnName = fn.getString("name");
                            if (fnName != null) {
                                acc.name += fnName;
                            }
                            String fnArgs = fn.getString("arguments");
                            if (fnArgs != null) {
                                acc.args.append(fnArgs);
                            }
                        }
                    }
                }
            }
        }

        // 流结束：将累加好的参数 JSON 字符串解析为 Map（若残缺则保留原始文本供 ToolRegistry 报错回灌）
        List<AgentMessage.ToolCall> toolCalls = new ArrayList<AgentMessage.ToolCall>(toolAccumulators.size());
        for (ToolCallAccumulator acc : toolAccumulators.values()) {
            Map<String, Object> parsedArgs = Collections.emptyMap();
            String rawArgs = acc.args.toString().trim();
            if (!rawArgs.isEmpty()) {
                try {
                    Map<String, Object> parsed = JSON.parseObject(rawArgs, new TypeReference<Map<String, Object>>() {});
                    parsedArgs = parsed != null ? parsed : Collections.<String, Object>emptyMap();
                } catch (Exception e) {
                    Map<String, Object> fallback = new LinkedHashMap<String, Object>(2);
                    fallback.put("_raw", rawArgs);
                    fallback.put("_parseError", e.getMessage());
                    parsedArgs = fallback;
                }
            }
            toolCalls.add(new AgentMessage.ToolCall(acc.id, acc.name, parsedArgs));
        }

        // 部分兼容实现发了 tool_calls 但 finish_reason 仍给 "stop"，此处做兜底修正
        if (!toolCalls.isEmpty() && stopReason == AgentMessage.StopReason.STOP) {
            stopReason = AgentMessage.StopReason.TOOL_USE;
        }
        return AgentMessage.assistant(fullText.toString(), reasoningText.toString(), toolCalls, stopReason, usage);
    }

    /** 将 OpenAI finish_reason 字符串映射为内部统一 {@link AgentMessage.StopReason}。 */
    private AgentMessage.StopReason mapFinishReason(String reason) {
        if ("tool_calls".equals(reason)) {
            return AgentMessage.StopReason.TOOL_USE;
        }
        if ("length".equals(reason)) {
            return AgentMessage.StopReason.LENGTH;
        }
        return AgentMessage.StopReason.STOP;
    }

    /** 使用 JDK 8 兼容方式将输入流全部读为 UTF-8 字符串。 */
    private static String readStreamAsUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[READ_BUFFER_SIZE];
        int len;
        while ((len = in.read(buffer)) != -1) {
            out.write(buffer, 0, len);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** 静默关闭流（用于取消回调中安全释放底层连接）。 */
    private static void closeQuietly(InputStream stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
            // 取消阶段关闭流可能抛出已关闭异常，属于预期行为
        }
    }
}
