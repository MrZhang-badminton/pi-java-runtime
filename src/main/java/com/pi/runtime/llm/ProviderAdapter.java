package com.pi.runtime.llm;

import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;

import java.util.function.Consumer;

/**
 * 协议级适配器契约（策略模式，对应 Pi 原版 packages/ai/src/api/*）。
 *
 * 每个实现类只负责一种底层线协议（OpenAI Completions / Anthropic Messages / Google Gemini），
 * 将统一请求 {@link LlmClient.LlmRequest} 翻译成对应厂商的 HTTP/SSE 报文，
 * 再把流式响应还原为内部标准 {@link AgentMessage}。
 */
public interface ProviderAdapter {

    /** 声明该适配器负责处理的线协议类型，用于路由器注册与分发。 */
    ApiProtocol protocol();

    /**
     * 发起一次流式大模型调用。
     *
     * @param model       已解析的模型元数据（含真实 modelId、baseUrl、maxOutputTokens 等）
     * @param apiKey      已解析的当前厂商 API Key（本地模型可为空）
     * @param request     上层传入的统一请求对象
     * @param onTextDelta 每收到一段流式文本增量时的回调（用于实时打印或推送前端）
     * @param cancelToken 协作式取消令牌，取消时应尽快关闭底层 HTTP 输入流并返回 ABORTED
     * @return 完整的助手消息（包含最终文本、工具调用列表、stopReason 与 token usage）
     */
    AgentMessage stream(
            ModelSpec model,
            String apiKey,
            LlmClient.LlmRequest request,
            Consumer<String> onTextDelta,
            CancelToken cancelToken
    );

    /**
     * 发起一次支持思考过程增量的流式调用（默认回退到 5 参 stream）。
     *
     * @param model            已解析的模型元数据
     * @param apiKey           当前厂商 API Key
     * @param request          统一请求对象
     * @param onTextDelta      正文文本增量回调
     * @param onReasoningDelta 思考/推理过程增量回调（可为 null）
     * @param cancelToken      协作式取消令牌
     * @return 完整的助手消息
     */
    default AgentMessage stream(
            ModelSpec model,
            String apiKey,
            LlmClient.LlmRequest request,
            Consumer<String> onTextDelta,
            Consumer<String> onReasoningDelta,
            CancelToken cancelToken
    ) {
        return stream(model, apiKey, request, onTextDelta, cancelToken);
    }
}
