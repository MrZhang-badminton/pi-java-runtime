package com.pi.runtime.llm;

/**
 * Wire-level LLM API protocols (mirrors Pi's packages/ai Api union).
 * Separating protocol from vendor/provider allows many vendors (OpenAI, DeepSeek, Qwen, Ollama, etc.)
 * to share a single protocol adapter while supporting native Anthropic and Google Gemini APIs.
 */
public enum ApiProtocol {
    OPENAI_COMPLETIONS,
    ANTHROPIC_MESSAGES,
    GOOGLE_GENERATIVE_AI
}
