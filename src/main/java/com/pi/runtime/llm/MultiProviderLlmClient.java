package com.pi.runtime.llm;

import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 多厂商模型统一路由门面（实现 {@link LlmClient}，对应 Pi 原版 packages/ai 的 streamSimple 路由层）。
 *
 * 【核心职责】
 * 1. 通过 {@link ModelRegistry} 将 "provider/model" 或短名解析为完整的 {@link ModelSpec}；
 * 2. 动态解析当前厂商对应的 API Key（支持单进程内同时配置多家厂商 Key 并随时切模型）；
 * 3. 按 {@link ApiProtocol} 从 EnumMap 分发到对应 {@link ProviderAdapter}；
 * 4. 叠加 {@link RetryPolicy} 指数退避重试，并在整个链路尊重 {@link CancelToken}。
 *
 * @author pi-java-runtime
 */
public class MultiProviderLlmClient implements LlmClient {

    private static final String ENV_PI_API_KEY = "PI_API_KEY";
    private static final String ENV_OPENAI_API_KEY = "OPENAI_API_KEY";
    private static final String PROVIDER_OPENAI = "openai";

    private final ModelRegistry registry;
    /** 协议枚举 -> 协议适配器，使用 EnumMap 保证 O(1) 路由查找 */
    private final Map<ApiProtocol, ProviderAdapter> adapters = new EnumMap<ApiProtocol, ProviderAdapter>(ApiProtocol.class);
    private final Function<ModelSpec, String> apiKeyResolver;
    private final String defaultProvider;
    private final String baseUrlOverride;
    private final RetryPolicy retryPolicy;

    /**
     * 构造多厂商路由客户端，并默认注册 OpenAI、Anthropic、Google Gemini 三套协议适配器。
     *
     * @param registry        模型注册表（为 null 时使用默认内置注册表）
     * @param apiKeyResolver  按模型元数据动态解析 API Key 的函数
     * @param defaultProvider 未显式指定厂商前缀时的默认厂商（可为 null）
     * @param baseUrlOverride 全局接口地址覆盖值（可为 null）
     * @param retryPolicy     瞬时错误重试策略（为 null 时使用默认策略）
     */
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

        // 默认挂载 3 套主流线协议适配器，外部也可调用 registerAdapter 替换或扩展
        registerAdapter(new OpenAiCompletionsAdapter());
        registerAdapter(new AnthropicMessagesAdapter());
        registerAdapter(new GoogleGeminiAdapter());
    }

    /**
     * 注册或替换指定线协议的适配器（便于扩展新协议或在单元测试中注入 Mock 适配器）。
     *
     * @param adapter 协议适配器实例
     * @return 当前路由器实例（支持链式调用）
     */
    public MultiProviderLlmClient registerAdapter(ProviderAdapter adapter) {
        adapters.put(adapter.protocol(), adapter);
        return this;
    }

    public ModelRegistry getRegistry() {
        return registry;
    }

    /**
     * 解析模型标识为完整的 {@link ModelSpec}。
     *
     * @param modelRef 模型引用（如 "anthropic/claude-sonnet-4-20250514" 或 "deepseek-chat"）
     * @return 模型元数据
     */
    public ModelSpec resolveModel(String modelRef) {
        return registry.resolve(modelRef, defaultProvider, baseUrlOverride);
    }

    /**
     * 动态解析指定模型对应的 API Key。
     *
     * @param spec 模型元数据
     * @return API Key（未配置时返回空字符串，不为 null）
     */
    public String resolveApiKey(ModelSpec spec) {
        String key = apiKeyResolver.apply(spec);
        return key == null ? "" : key;
    }

    /**
     * 构造标准的 API Key 查找器。
     * 查找优先级：厂商专属环境变量（如 ANTHROPIC_API_KEY） > PI_API_KEY > OPENAI_API_KEY（仅 openai 厂商）。
     * 每个键均按「系统环境变量 > .env 文件」的顺序取值。
     *
     * @param dotEnv 从项目根目录 .env 读取的键值对
     * @return API Key 解析函数
     */
    public static Function<ModelSpec, String> defaultApiKeyResolver(final Map<String, String> dotEnv) {
        return new Function<ModelSpec, String>() {
            @Override
            public String apply(ModelSpec spec) {
                String providerEnv = spec.getApiKeyEnvVar();
                if (providerEnv != null && !providerEnv.trim().isEmpty()) {
                    String val = lookupConfig(dotEnv, providerEnv);
                    if (!val.isEmpty()) {
                        return val;
                    }
                }
                String piKey = lookupConfig(dotEnv, ENV_PI_API_KEY);
                if (!piKey.isEmpty()) {
                    return piKey;
                }
                if (PROVIDER_OPENAI.equals(spec.getProvider().toLowerCase(Locale.ROOT))) {
                    return lookupConfig(dotEnv, ENV_OPENAI_API_KEY);
                }
                return "";
            }
        };
    }

    /** 按「系统环境变量 > .env 文件」顺序读取配置项。 */
    private static String lookupConfig(Map<String, String> dotEnv, String key) {
        String env = System.getenv(key);
        if (env != null && !env.trim().isEmpty()) {
            return env.trim();
        }
        if (dotEnv != null) {
            String fileVal = dotEnv.get(key);
            if (fileVal != null && !fileVal.trim().isEmpty()) {
                return fileVal.trim();
            }
        }
        return "";
    }

    /**
     * 统一流式调用入口（不传思考回调）。
     */
    @Override
    public AgentMessage stream(LlmRequest request, Consumer<String> onTextDelta, CancelToken cancelToken) {
        return stream(request, onTextDelta, null, cancelToken);
    }

    /**
     * 统一流式调用入口：解析模型 -> 路由协议适配器（透传思考过程回调） -> 带指数退避重试执行。
     */
    @Override
    public AgentMessage stream(
            LlmRequest request,
            Consumer<String> onTextDelta,
            Consumer<String> onReasoningDelta,
            CancelToken cancelToken
    ) {
        ModelSpec spec = resolveModel(request.getModel());
        ProviderAdapter adapter = adapters.get(spec.getProtocol());
        if (adapter == null) {
            return AgentMessage.assistantError(
                    AgentMessage.StopReason.ERROR,
                    "No ProviderAdapter registered for protocol: " + spec.getProtocol());
        }

        String apiKey = resolveApiKey(spec);
        AgentMessage lastResponse = null;

        for (int attempt = 1; attempt <= retryPolicy.getMaxAttempts(); attempt++) {
            if (cancelToken != null && cancelToken.isCancelled()) {
                return AgentMessage.assistantError(
                        AgentMessage.StopReason.ABORTED, "Cancelled before attempt " + attempt);
            }

            lastResponse = adapter.stream(spec, apiKey, request, onTextDelta, onReasoningDelta, cancelToken);
            // 成功、用户取消、确定性错误（如 400），或已达最大重试次数时直接返回
            if (!retryPolicy.isRetryable(lastResponse) || attempt == retryPolicy.getMaxAttempts()) {
                return lastResponse;
            }

            long delayMs = retryPolicy.backoffMsForAttempt(attempt);
            if (!retryPolicy.sleepInterruptibly(delayMs, cancelToken)) {
                return AgentMessage.assistantError(
                        AgentMessage.StopReason.ABORTED, "Cancelled during retry backoff");
            }
        }

        return lastResponse != null
                ? lastResponse
                : AgentMessage.assistantError(AgentMessage.StopReason.ERROR, "Unknown error in MultiProviderLlmClient");
    }
}
