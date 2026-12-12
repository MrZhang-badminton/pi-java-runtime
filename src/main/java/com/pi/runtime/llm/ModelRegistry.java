package com.pi.runtime.llm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Multi-provider model catalog and resolver (mirrors Pi's packages/ai models.ts / model-catalog.ts).
 * Supports built-in defaults across OpenAI, DeepSeek, Anthropic, Google Gemini, Qwen, and Ollama,
 * plus runtime registration and custom provider fallback.
 */
public class ModelRegistry {

    public record ProviderDefaults(
            String provider,
            ApiProtocol protocol,
            String baseUrl,
            String apiKeyEnvVar,
            int defaultContextWindow,
            int defaultMaxOutputTokens,
            boolean supportsCacheControl
    ) {}

    private final Map<String, ProviderDefaults> providerDefaults = new LinkedHashMap<>();
    private final Map<String, ModelSpec> byQualifiedId = new LinkedHashMap<>();
    private final Map<String, ModelSpec> byShortId = new LinkedHashMap<>();

    public ModelRegistry() {
        registerDefaultProviders();
        registerDefaultModels();
    }

    public static ModelRegistry defaults() {
        return new ModelRegistry();
    }

    private void registerDefaultProviders() {
        registerProvider(new ProviderDefaults(
                "openai", ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.openai.com/v1", "OPENAI_API_KEY", 128000, 16384, false));
        registerProvider(new ProviderDefaults(
                "deepseek", ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.deepseek.com/v1", "DEEPSEEK_API_KEY", 128000, 8192, false));
        registerProvider(new ProviderDefaults(
                "anthropic", ApiProtocol.ANTHROPIC_MESSAGES,
                "https://api.anthropic.com", "ANTHROPIC_API_KEY", 200000, 8192, true));
        registerProvider(new ProviderDefaults(
                "google", ApiProtocol.GOOGLE_GENERATIVE_AI,
                "https://generativelanguage.googleapis.com", "GEMINI_API_KEY", 1048576, 8192, false));
        registerProvider(new ProviderDefaults(
                "qwen", ApiProtocol.OPENAI_COMPLETIONS,
                "https://dashscope.aliyuncs.com/compatible-mode/v1", "DASHSCOPE_API_KEY", 131072, 8192, false));
        registerProvider(new ProviderDefaults(
                "ollama", ApiProtocol.OPENAI_COMPLETIONS,
                "http://localhost:11434/v1", "", 65536, 4096, false));
    }

    private void registerDefaultModels() {
        // OpenAI
        register(new ModelSpec("gpt-4o", "openai", ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.openai.com/v1", "OPENAI_API_KEY", 128000, 16384, false, false));
        register(new ModelSpec("gpt-4o-mini", "openai", ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.openai.com/v1", "OPENAI_API_KEY", 128000, 16384, false, false));
        register(new ModelSpec("gpt-4.1", "openai", ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.openai.com/v1", "OPENAI_API_KEY", 1047576, 32768, false, false));
        register(new ModelSpec("o3-mini", "openai", ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.openai.com/v1", "OPENAI_API_KEY", 200000, 100000, false, true));

        // DeepSeek
        register(new ModelSpec("deepseek-chat", "deepseek", ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.deepseek.com/v1", "DEEPSEEK_API_KEY", 128000, 8192, false, false));
        register(new ModelSpec("deepseek-reasoner", "deepseek", ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.deepseek.com/v1", "DEEPSEEK_API_KEY", 128000, 8192, false, true));
        register(new ModelSpec("deepseek-v4-flash", "deepseek", ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.deepseek.com/v1", "DEEPSEEK_API_KEY", 1000000, 8192, false, false));

        // Anthropic Claude
        register(new ModelSpec("claude-sonnet-4-20250514", "anthropic", ApiProtocol.ANTHROPIC_MESSAGES,
                "https://api.anthropic.com", "ANTHROPIC_API_KEY", 200000, 8192, true, true));
        register(new ModelSpec("claude-3-7-sonnet-20250219", "anthropic", ApiProtocol.ANTHROPIC_MESSAGES,
                "https://api.anthropic.com", "ANTHROPIC_API_KEY", 200000, 8192, true, true));
        register(new ModelSpec("claude-3-5-haiku-20241022", "anthropic", ApiProtocol.ANTHROPIC_MESSAGES,
                "https://api.anthropic.com", "ANTHROPIC_API_KEY", 200000, 8192, true, false));

        // Google Gemini
        register(new ModelSpec("gemini-2.5-pro", "google", ApiProtocol.GOOGLE_GENERATIVE_AI,
                "https://generativelanguage.googleapis.com", "GEMINI_API_KEY", 1048576, 65536, false, true));
        register(new ModelSpec("gemini-2.5-flash", "google", ApiProtocol.GOOGLE_GENERATIVE_AI,
                "https://generativelanguage.googleapis.com", "GEMINI_API_KEY", 1048576, 65536, false, true));

        // Qwen (DashScope OpenAI-compatible)
        register(new ModelSpec("qwen-max", "qwen", ApiProtocol.OPENAI_COMPLETIONS,
                "https://dashscope.aliyuncs.com/compatible-mode/v1", "DASHSCOPE_API_KEY", 131072, 8192, false, false));
        register(new ModelSpec("qwen-plus", "qwen", ApiProtocol.OPENAI_COMPLETIONS,
                "https://dashscope.aliyuncs.com/compatible-mode/v1", "DASHSCOPE_API_KEY", 131072, 8192, false, false));

        // Ollama local
        register(new ModelSpec("qwen2.5-coder:7b", "ollama", ApiProtocol.OPENAI_COMPLETIONS,
                "http://localhost:11434/v1", "", 32768, 4096, false, false));
    }

    public void registerProvider(ProviderDefaults defaults) {
        providerDefaults.put(defaults.provider().toLowerCase(Locale.ROOT), defaults);
    }

    public void register(ModelSpec spec) {
        String qKey = spec.qualifiedId().toLowerCase(Locale.ROOT);
        byQualifiedId.put(qKey, spec);
        byShortId.putIfAbsent(spec.id().toLowerCase(Locale.ROOT), spec);
    }

    public Optional<ProviderDefaults> findProvider(String provider) {
        if (provider == null || provider.isBlank()) {
            return Optional.empty();
        }
        return Optional.ofNullable(providerDefaults.get(provider.trim().toLowerCase(Locale.ROOT)));
    }

    /**
     * Find a registered model by either "provider/modelId" or short "modelId".
     */
    public Optional<ModelSpec> find(String modelRef) {
        if (modelRef == null || modelRef.isBlank()) {
            return Optional.empty();
        }
        String key = modelRef.trim().toLowerCase(Locale.ROOT);
        ModelSpec exact = byQualifiedId.get(key);
        if (exact != null) {
            return Optional.of(exact);
        }
        return Optional.ofNullable(byShortId.get(key));
    }

    /**
     * Resolve a model reference with optional explicit provider and baseUrl overrides.
     * Supports:
     * 1. Registered "provider/modelId" or short "modelId"
     * 2. Unregistered "provider/customModel" using that provider's protocol and default baseUrl
     * 3. Unregistered short "customModel" using fallbackProvider (or "openai") + baseUrlOverride
     */
    public ModelSpec resolve(String modelRef, String fallbackProvider, String baseUrlOverride) {
        String raw = modelRef == null ? "" : modelRef.trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("Model reference must not be blank");
        }

        String explicitProvider = null;
        String modelId = raw;
        int slash = raw.indexOf('/');
        if (slash > 0 && slash < raw.length() - 1) {
            explicitProvider = raw.substring(0, slash).trim().toLowerCase(Locale.ROOT);
            modelId = raw.substring(slash + 1).trim();
        }

        ModelSpec resolved;
        if (explicitProvider != null) {
            final String providerKey = explicitProvider;
            Optional<ModelSpec> exact = find(providerKey + "/" + modelId);
            if (exact.isPresent()) {
                resolved = exact.get();
            } else {
                ProviderDefaults pd = findProvider(providerKey)
                        .orElseThrow(() -> new IllegalArgumentException("Unknown provider: " + providerKey));
                resolved = new ModelSpec(
                        modelId,
                        pd.provider(),
                        pd.protocol(),
                        pd.baseUrl(),
                        pd.apiKeyEnvVar(),
                        pd.defaultContextWindow(),
                        pd.defaultMaxOutputTokens(),
                        pd.supportsCacheControl(),
                        false
                );
            }
        } else {
            String normalizedFallback = (fallbackProvider == null || fallbackProvider.isBlank())
                    ? null
                    : fallbackProvider.trim().toLowerCase(Locale.ROOT);

            Optional<ModelSpec> byFallback = normalizedFallback == null
                    ? Optional.empty()
                    : find(normalizedFallback + "/" + modelId);

            if (byFallback.isPresent()) {
                resolved = byFallback.get();
            } else if (normalizedFallback == null && find(modelId).isPresent()) {
                resolved = find(modelId).get();
            } else {
                String targetProvider = normalizedFallback != null ? normalizedFallback : inferProviderFromBaseUrl(baseUrlOverride);
                ProviderDefaults pd = findProvider(targetProvider)
                        .orElseGet(() -> providerDefaults.get("openai"));
                resolved = new ModelSpec(
                        modelId,
                        pd.provider(),
                        pd.protocol(),
                        pd.baseUrl(),
                        pd.apiKeyEnvVar(),
                        pd.defaultContextWindow(),
                        pd.defaultMaxOutputTokens(),
                        pd.supportsCacheControl(),
                        false
                );
            }
        }

        if (baseUrlOverride != null && !baseUrlOverride.isBlank()) {
            resolved = resolved.withBaseUrl(baseUrlOverride.trim());
        }
        return resolved;
    }

    private String inferProviderFromBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "openai";
        }
        String lower = baseUrl.toLowerCase(Locale.ROOT);
        if (lower.contains("anthropic")) return "anthropic";
        if (lower.contains("generativelanguage.googleapis.com") || lower.contains("gemini")) return "google";
        if (lower.contains("deepseek")) return "deepseek";
        if (lower.contains("dashscope")) return "qwen";
        if (lower.contains("localhost:11434") || lower.contains("127.0.0.1:11434")) return "ollama";
        return "openai";
    }

    public List<ModelSpec> listModels() {
        return new ArrayList<>(byQualifiedId.values());
    }

    public List<ProviderDefaults> listProviders() {
        return new ArrayList<>(providerDefaults.values());
    }
}
