package com.pi.runtime.llm;

/**
 * 大模型底层线协议枚举（对应 Pi 原版 packages/ai 的 Api 联合类型）。
 *
 * 【设计要点】
 * 把“厂商（Provider，如 DeepSeek/Qwen/Ollama）”和“通信线协议（ApiProtocol）”拆开：
 * 市面上几十家厂商，底层 HTTP/SSE 线协议基本归属这几类。
 * 拆开后，新增任意 OpenAI 兼容厂商只需在 ModelRegistry 配一行元数据，无需写新的适配器代码。
 */
public enum ApiProtocol {
    /** OpenAI 兼容的 /chat/completions 流式协议（OpenAI / DeepSeek / Qwen / Ollama 等共用） */
    OPENAI_COMPLETIONS,
    /** Anthropic 原生 /v1/messages 流式协议（支持 content_block 分块与 cache_control 缓存控制） */
    ANTHROPIC_MESSAGES,
    /** Google Gemini 原生 :streamGenerateContent?alt=sse 流式协议 */
    GOOGLE_GENERATIVE_AI
}
