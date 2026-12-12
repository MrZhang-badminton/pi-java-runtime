package com.pi.runtime.llm;

import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 大模型流式调用统一抽象接口（对应 Pi 原版 packages/ai 的 streamSimple）。
 *
 * 【设计要点】
 * 上层 AgentLoop 与 ContextCompactor 只依赖此接口，完全不关心底层是 OpenAI、DeepSeek、
 * Anthropic 还是 Google Gemini，实现运行时与具体模型厂商彻底解耦。
 *
 * @author pi-java-runtime
 */
public interface LlmClient {

    /**
     * 传给大模型的工具定义元数据（Function Calling Schema）。
     */
    final class ToolSpec {
        private final String name;
        private final String description;
        private final Map<String, Object> parametersSchema;

        /**
         * 构造工具定义对象。
         *
         * @param name             工具名称（需与 ToolRegistry 注册名一致）
         * @param description      工具用途描述（给大模型阅读，决定何时调用）
         * @param parametersSchema JSON Schema 格式的参数定义
         */
        public ToolSpec(String name, String description, Map<String, Object> parametersSchema) {
            this.name = name;
            this.description = description;
            this.parametersSchema = parametersSchema == null
                    ? Collections.<String, Object>emptyMap()
                    : Collections.unmodifiableMap(parametersSchema);
        }

        public String getName() {
            return name;
        }

        public String getDescription() {
            return description;
        }

        public Map<String, Object> getParametersSchema() {
            return parametersSchema;
        }
    }

    /**
     * 一次流式大模型调用的统一入参对象。
     */
    final class LlmRequest {
        private final String model;
        private final String systemPrompt;
        private final List<AgentMessage> messages;
        private final List<ToolSpec> tools;
        private final int maxTokens;
        private final boolean disableCache;

        /**
         * 构造统一 LLM 请求对象。
         *
         * @param model        模型标识（支持 "provider/modelId" 或短名 "modelId"）
         * @param systemPrompt 系统提示词
         * @param messages     上下文消息列表（协议无关的统一 AgentMessage）
         * @param tools        本轮允许模型调用的工具列表
         * @param maxTokens    单次回复最大 token 数（<=0 时使用模型默认值）
         * @param disableCache 是否禁用 Prompt Cache 写入（上下文摘要场景传 true，避免污染主会话缓存）
         */
        public LlmRequest(
                String model,
                String systemPrompt,
                List<AgentMessage> messages,
                List<ToolSpec> tools,
                int maxTokens,
                boolean disableCache
        ) {
            this.model = model;
            this.systemPrompt = systemPrompt;
            this.messages = messages == null
                    ? Collections.<AgentMessage>emptyList()
                    : Collections.unmodifiableList(messages);
            this.tools = tools == null
                    ? Collections.<ToolSpec>emptyList()
                    : Collections.unmodifiableList(tools);
            this.maxTokens = maxTokens;
            this.disableCache = disableCache;
        }

        public String getModel() {
            return model;
        }

        public String getSystemPrompt() {
            return systemPrompt;
        }

        public List<AgentMessage> getMessages() {
            return messages;
        }

        public List<ToolSpec> getTools() {
            return tools;
        }

        public int getMaxTokens() {
            return maxTokens;
        }

        public boolean isDisableCache() {
            return disableCache;
        }
    }

    /**
     * 发起一次流式大模型请求（不区分思考过程）。
     *
     * @param request     统一请求参数
     * @param onTextDelta 每收到一段流式文本增量时的回调
     * @param cancelToken 协作式取消令牌
     * @return 完整的助手响应消息（包含文本、工具调用、结束原因及 token 统计）
     */
    AgentMessage stream(LlmRequest request, Consumer<String> onTextDelta, CancelToken cancelToken);

    /**
     * 发起一次支持流式思考过程回调的大模型请求（兼容 DeepSeek reasoning_content / Claude thinking / Gemini thought）。
     * 默认转发给 3 参 stream 方法，保持对既有 Lambda 与简单实现的完全兼容。
     *
     * @param request          统一请求参数
     * @param onTextDelta      正文文本增量回调
     * @param onReasoningDelta 思考/推理过程增量回调（可为 null）
     * @param cancelToken      协作式取消令牌
     * @return 完整的助手响应消息
     */
    default AgentMessage stream(
            LlmRequest request,
            Consumer<String> onTextDelta,
            Consumer<String> onReasoningDelta,
            CancelToken cancelToken
    ) {
        return stream(request, onTextDelta, cancelToken);
    }
}
