package com.pi.runtime.llm;

import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Multi-provider LLM router implementing {@link LlmClient}
 * (mirrors Pi's packages/ai streamSimple + provider routing + retryAssistantCall).
 *
 * Responsibilities:
 * 1. Resolve model references ("provider/model" or short "model") via {@link ModelRegistry}.
 * 2. Resolve provider-specific API keys dynamically (explicit override > env/dotEnv lookup).
 * 3. Dispatch to the matching wire {@link ProviderAdapter} by {@link ApiProtocol}.
 * 4. Apply {@link RetryPolicy} exponential backoff on transient failures while honoring {@link CancelToken}.
 */
public class MultiProviderLlmClient implements LlmClient {

    private final ModelRegistry registry;
    private final Map<ApiProtocol, ProviderAdapter> adapters = new EnumMap<>(ApiProtocol.class);
    private final Function<ModelSpec, String> apiKeyResolver;
    private final String defaultProvider;
    private final String baseUrlOverride;
    private final RetryPolicy retryPolicy;

    public MultiProviderLlmClient(
            ModelRegistry registry,
            Function<ModelSpec, String> apiKeyResolver,
            String defaultProvider,
            String baseUrlOverride,
            RetryPolicy retryPolicy
    ) {
        this.registry = registry == null ? ModelRegistry.defaults() : registry;
        this.apiKeyResolver = apiKeyResolver == null ? (spec -> "") : apiKeyResolver;
        this.defaultProvider = defaultProvider;
        this.baseUrlOverride = baseUrlOverride;
        this.retryPolicy = retryPolicy == null ? RetryPolicy.defaults() : retryPolicy;

        registerAdapter(new OpenAiCompletionsAdapter());
        registerAdapter(new AnthropicMessagesAdapter());
        registerAdapter(new GoogleGeminiAdapter());
    }

    public MultiProviderLlmClient registerAdapter(ProviderAdapter adapter) {
        adapters.put(adapter.protocol(), adapter);
        return this;
    }

    public ModelRegistry getRegistry() {
        return registry;
    }

    public ModelSpec resolveModel(String modelRef) {
        return registry.resolve(modelRef, defaultProvider, baseUrlOverride);
    }

    public String resolveApiKey(ModelSpec spec) {
        String key = apiKeyResolver.apply(spec);
        return key == null ? "" : key;
    }

    /**
     * Standard API key lookup helper:
     * provider-specific env var (e.g. ANTHROPIC_API_KEY) > PI_API_KEY > OPENAI_API_KEY.
     */
    public static Function<ModelSpec, String> defaultApiKeyResolver(Map<String, String> dotEnv) {
        return spec -> {
            String providerEnv = spec.apiKeyEnvVar();
            if (providerEnv != null && !providerEnv.isBlank()) {
                String val = lookupConfig(dotEnv, providerEnv);
                if (!val.isBlank()) {
                    return val;
                }
            }
            String piKey = lookupConfig(dotEnv, "PI_API_KEY");
            if (!piKey.isBlank()) {
                return piKey;
            }
            if ("openai".equals(spec.provider().toLowerCase(Locale.ROOT))) {
                return lookupConfig(dotEnv, "OPENAI_API_KEY");
            }
            return "";
        };
    }

    private static String lookupConfig(Map<String, String> dotEnv, String key) {
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        if (dotEnv != null) {
            String fileVal = dotEnv.get(key);
            if (fileVal != null && !fileVal.isBlank()) {
                return fileVal.trim();
            }
        }
        return "";
    }

    @Override
    public AgentMessage stream(LlmRequest request, Consumer<String> onTextDelta, CancelToken cancelToken) {
        ModelSpec spec = resolveModel(request.model());
        ProviderAdapter adapter = adapters.get(spec.protocol());
        if (adapter == null) {
            return AgentMessage.assistantError(
                    AgentMessage.StopReason.ERROR,
                    "No ProviderAdapter registered for protocol: " + spec.protocol());
        }

        String apiKey = resolveApiKey(spec);
        AgentMessage lastResponse = null;

        for (int attempt = 1; attempt <= retryPolicy.maxAttempts(); attempt++) {
            if (cancelToken != null && cancelToken.isCancelled()) {
                return AgentMessage.assistantError(AgentMessage.StopReason.ABORTED, "Cancelled before attempt " + attempt);
            }

            lastResponse = adapter.stream(spec, apiKey, request, onTextDelta, cancelToken);
            if (!retryPolicy.isRetryable(lastResponse) || attempt == retryPolicy.maxAttempts()) {
                return lastResponse;
            }

            long delayMs = retryPolicy.backoffMsForAttempt(attempt);
            if (!retryPolicy.sleepInterruptibly(delayMs, cancelToken)) {
                return AgentMessage.assistantError(AgentMessage.StopReason.ABORTED, "Cancelled during retry backoff");
            }
        }

        return lastResponse != null
                ? lastResponse
                : AgentMessage.assistantError(AgentMessage.StopReason.ERROR, "Unknown error in MultiProviderLlmClient");
    }
}
