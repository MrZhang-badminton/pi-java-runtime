package com.pi.runtime.llm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 多厂商模型目录与解析中心（对应 Pi 原版 packages/ai 的 models.ts / model-catalog.ts）。
 *
 * 【学习重点】
 * 1. 双层索引：同时维护 "provider/modelId" 精确索引和短名 "modelId" 索引，兼顾无歧义与书写简便。
 * 2. 三级解析兜底（见 resolve()）：即使厂商发布了最新模型、未写入内置目录，只要带厂商前缀或配置了 baseUrl，
 *    也能按 ProviderDefaults 自动装配出合法的 ModelSpec，无需改代码发版。
 *
 * @author pi-java-runtime
 */
public class ModelRegistry {

    private static final String PROVIDER_OPENAI = "openai";
    private static final String PROVIDER_DEEPSEEK = "deepseek";
    private static final String PROVIDER_ANTHROPIC = "anthropic";
    private static final String PROVIDER_GOOGLE = "google";
    private static final String PROVIDER_QWEN = "qwen";
    private static final String PROVIDER_OLLAMA = "ollama";

    /**
     * 厂商级默认模板：当某个模型未在内置目录中登记时，按该模板兜底构造 ModelSpec。
     */
    public static final class ProviderDefaults {
        private final String provider;
        private final ApiProtocol protocol;
        private final String baseUrl;
        private final String apiKeyEnvVar;
        private final int defaultContextWindow;
        private final int defaultMaxOutputTokens;
        private final boolean supportsCacheControl;

        /**
         * 构造厂商级默认配置。
         *
         * @param provider               厂商标识
         * @param protocol               默认线协议
         * @param baseUrl                默认接口根地址
         * @param apiKeyEnvVar           默认 API Key 环境变量名
         * @param defaultContextWindow   默认上下文窗口
         * @param defaultMaxOutputTokens 默认最大输出 token 数
         * @param supportsCacheControl   是否支持 Prompt Cache 控制
         */
        public ProviderDefaults(
                String provider,
                ApiProtocol protocol,
                String baseUrl,
                String apiKeyEnvVar,
                int defaultContextWindow,
                int defaultMaxOutputTokens,
                boolean supportsCacheControl
        ) {
            this.provider = provider;
            this.protocol = protocol;
            this.baseUrl = baseUrl;
            this.apiKeyEnvVar = apiKeyEnvVar;
            this.defaultContextWindow = defaultContextWindow;
            this.defaultMaxOutputTokens = defaultMaxOutputTokens;
            this.supportsCacheControl = supportsCacheControl;
        }

        public String getProvider() {
            return provider;
        }

        public ApiProtocol getProtocol() {
            return protocol;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public String getApiKeyEnvVar() {
            return apiKeyEnvVar;
        }

        public int getDefaultContextWindow() {
            return defaultContextWindow;
        }

        public int getDefaultMaxOutputTokens() {
            return defaultMaxOutputTokens;
        }

        public boolean isSupportsCacheControl() {
            return supportsCacheControl;
        }
    }

    /** 厂商名（小写） -> 厂商默认配置 */
    private final Map<String, ProviderDefaults> providerDefaults = new LinkedHashMap<String, ProviderDefaults>(16);
    /** "provider/modelId"（小写） -> 模型元数据 */
    private final Map<String, ModelSpec> byQualifiedId = new LinkedHashMap<String, ModelSpec>(32);
    /** "modelId"（小写） -> 模型元数据（先注册者优先，用于短名快捷查找） */
    private final Map<String, ModelSpec> byShortId = new LinkedHashMap<String, ModelSpec>(32);

    public ModelRegistry() {
        registerDefaultProviders();
        registerDefaultModels();
    }

    /**
     * 创建包含 6 大内置厂商及常用模型的默认注册表实例。
     *
     * @return 默认模型注册表
     */
    public static ModelRegistry defaults() {
        return new ModelRegistry();
    }

    /** 注册内置 6 大厂商的默认协议、Endpoint 与环境变量名。 */
    private void registerDefaultProviders() {
        registerProvider(new ProviderDefaults(
                PROVIDER_OPENAI, ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.openai.com/v1", "OPENAI_API_KEY", 128000, 16384, false));
        registerProvider(new ProviderDefaults(
                PROVIDER_DEEPSEEK, ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.deepseek.com/v1", "DEEPSEEK_API_KEY", 128000, 8192, false));
        registerProvider(new ProviderDefaults(
                PROVIDER_ANTHROPIC, ApiProtocol.ANTHROPIC_MESSAGES,
                "https://api.anthropic.com", "ANTHROPIC_API_KEY", 200000, 8192, true));
        registerProvider(new ProviderDefaults(
                PROVIDER_GOOGLE, ApiProtocol.GOOGLE_GENERATIVE_AI,
                "https://generativelanguage.googleapis.com", "GEMINI_API_KEY", 1048576, 8192, false));
        registerProvider(new ProviderDefaults(
                PROVIDER_QWEN, ApiProtocol.OPENAI_COMPLETIONS,
                "https://dashscope.aliyuncs.com/compatible-mode/v1", "DASHSCOPE_API_KEY", 131072, 8192, false));
        // 本地 Ollama 无需 API Key，因此 apiKeyEnvVar 留空
        registerProvider(new ProviderDefaults(
                PROVIDER_OLLAMA, ApiProtocol.OPENAI_COMPLETIONS,
                "http://localhost:11434/v1", "", 65536, 4096, false));
    }

    /** 注册各厂商常用内置模型的精确元数据（上下文窗口、最大输出、是否支持缓存/推理）。 */
    private void registerDefaultModels() {
        // OpenAI
        register(new ModelSpec("gpt-4o", PROVIDER_OPENAI, ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.openai.com/v1", "OPENAI_API_KEY", 128000, 16384, false, false));
        register(new ModelSpec("gpt-4o-mini", PROVIDER_OPENAI, ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.openai.com/v1", "OPENAI_API_KEY", 128000, 16384, false, false));
        register(new ModelSpec("gpt-4.1", PROVIDER_OPENAI, ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.openai.com/v1", "OPENAI_API_KEY", 1047576, 32768, false, false));
        register(new ModelSpec("o3-mini", PROVIDER_OPENAI, ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.openai.com/v1", "OPENAI_API_KEY", 200000, 100000, false, true));

        // DeepSeek
        register(new ModelSpec("deepseek-chat", PROVIDER_DEEPSEEK, ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.deepseek.com/v1", "DEEPSEEK_API_KEY", 128000, 8192, false, false));
        register(new ModelSpec("deepseek-reasoner", PROVIDER_DEEPSEEK, ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.deepseek.com/v1", "DEEPSEEK_API_KEY", 128000, 8192, false, true));
        register(new ModelSpec("deepseek-v4-flash", PROVIDER_DEEPSEEK, ApiProtocol.OPENAI_COMPLETIONS,
                "https://api.deepseek.com/v1", "DEEPSEEK_API_KEY", 1000000, 8192, false, false));

        // Anthropic Claude（原生支持 Prompt Cache）
        register(new ModelSpec("claude-sonnet-4-20250514", PROVIDER_ANTHROPIC, ApiProtocol.ANTHROPIC_MESSAGES,
                "https://api.anthropic.com", "ANTHROPIC_API_KEY", 200000, 8192, true, true));
        register(new ModelSpec("claude-3-7-sonnet-20250219", PROVIDER_ANTHROPIC, ApiProtocol.ANTHROPIC_MESSAGES,
                "https://api.anthropic.com", "ANTHROPIC_API_KEY", 200000, 8192, true, true));
        register(new ModelSpec("claude-3-5-haiku-20241022", PROVIDER_ANTHROPIC, ApiProtocol.ANTHROPIC_MESSAGES,
                "https://api.anthropic.com", "ANTHROPIC_API_KEY", 200000, 8192, true, false));

        // Google Gemini（百万级上下文窗口）
        register(new ModelSpec("gemini-2.5-pro", PROVIDER_GOOGLE, ApiProtocol.GOOGLE_GENERATIVE_AI,
                "https://generativelanguage.googleapis.com", "GEMINI_API_KEY", 1048576, 65536, false, true));
        register(new ModelSpec("gemini-2.5-flash", PROVIDER_GOOGLE, ApiProtocol.GOOGLE_GENERATIVE_AI,
                "https://generativelanguage.googleapis.com", "GEMINI_API_KEY", 1048576, 65536, false, true));

        // Qwen (DashScope OpenAI 兼容模式)
        register(new ModelSpec("qwen-max", PROVIDER_QWEN, ApiProtocol.OPENAI_COMPLETIONS,
                "https://dashscope.aliyuncs.com/compatible-mode/v1", "DASHSCOPE_API_KEY", 131072, 8192, false, false));
        register(new ModelSpec("qwen-plus", PROVIDER_QWEN, ApiProtocol.OPENAI_COMPLETIONS,
                "https://dashscope.aliyuncs.com/compatible-mode/v1", "DASHSCOPE_API_KEY", 131072, 8192, false, false));

        // Ollama 本地模型
        register(new ModelSpec("qwen2.5-coder:7b", PROVIDER_OLLAMA, ApiProtocol.OPENAI_COMPLETIONS,
                "http://localhost:11434/v1", "", 32768, 4096, false, false));
    }

    /**
     * 注册或覆盖一个厂商的默认模板（扩展新 OpenAI 兼容厂商只需调此方法）。
     *
     * @param defaults 厂商默认配置
     */
    public void registerProvider(ProviderDefaults defaults) {
        providerDefaults.put(defaults.getProvider().toLowerCase(Locale.ROOT), defaults);
    }

    /**
     * 注册一个具体模型，同时写入全限定名索引和短名索引。
     *
     * @param spec 模型元数据
     */
    public void register(ModelSpec spec) {
        String qKey = spec.qualifiedId().toLowerCase(Locale.ROOT);
        byQualifiedId.put(qKey, spec);
        // 短名索引使用 putIfAbsent，防止后注册的同名模型覆盖先注册的默认模型
        byShortId.putIfAbsent(spec.getId().toLowerCase(Locale.ROOT), spec);
    }

    /**
     * 按厂商名查找默认配置（大小写不敏感）。
     *
     * @param provider 厂商名
     * @return 匹配的默认配置
     */
    public Optional<ProviderDefaults> findProvider(String provider) {
        if (isBlank(provider)) {
            return Optional.empty();
        }
        return Optional.ofNullable(providerDefaults.get(provider.trim().toLowerCase(Locale.ROOT)));
    }

    /**
     * 按 "provider/modelId" 或短名 "modelId" 精确查找已注册模型。
     *
     * @param modelRef 模型引用字符串
     * @return 匹配的模型元数据
     */
    public Optional<ModelSpec> find(String modelRef) {
        if (isBlank(modelRef)) {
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
     * 将用户传入的模型标识解析为可直接用于发请求的完整 {@link ModelSpec}。
     *
     * 解析优先级：
     * 1. 带斜杠前缀（如 "anthropic/claude-xxx"）：优先查已注册模型，未注册则按该厂商的 ProviderDefaults 构造；
     * 2. 不带前缀（如 "deepseek-chat"）：
     *    - 若指定了 fallbackProvider（如 PI_PROVIDER），优先查 "fallbackProvider/modelId"；
     *    - 否则查短名索引；
     *    - 仍未命中则根据 fallbackProvider 或 baseUrlOverride 关键词推断厂商并兜底构造；
     * 3. 若传入了非空 baseUrlOverride，则覆盖最终结果的 baseUrl（适配代理/网关）。
     *
     * @param modelRef         模型标识（支持 "provider/modelId" 或短名）
     * @param fallbackProvider 可选的默认厂商名（可为 null）
     * @param baseUrlOverride  可选的接口根地址覆盖值（可为 null）
     * @return 解析后的完整模型元数据
     */
    public ModelSpec resolve(String modelRef, String fallbackProvider, String baseUrlOverride) {
        String raw = modelRef == null ? "" : modelRef.trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("Model reference must not be blank");
        }

        // 拆分 "provider/modelId"（注意 Ollama 模型名可能含冒号，只按第一个 '/' 拆）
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
                // 未登记的新模型：按厂商默认模板动态生成 ModelSpec
                ProviderDefaults pd = findProvider(providerKey)
                        .orElseThrow(() -> new IllegalArgumentException("Unknown provider: " + providerKey));
                resolved = buildFromDefaults(modelId, pd);
            }
        } else {
            String normalizedFallback = isBlank(fallbackProvider)
                    ? null
                    : fallbackProvider.trim().toLowerCase(Locale.ROOT);

            Optional<ModelSpec> byFallback = normalizedFallback == null
                    ? Optional.<ModelSpec>empty()
                    : find(normalizedFallback + "/" + modelId);

            if (byFallback.isPresent()) {
                resolved = byFallback.get();
            } else if (normalizedFallback == null && find(modelId).isPresent()) {
                resolved = find(modelId).get();
            } else {
                // 既没命中注册表，也未写厂商前缀：用 fallbackProvider 或从 baseUrl 猜厂商
                String targetProvider = normalizedFallback != null
                        ? normalizedFallback
                        : inferProviderFromBaseUrl(baseUrlOverride);
                ProviderDefaults pd = findProvider(targetProvider)
                        .orElseGet(() -> providerDefaults.get(PROVIDER_OPENAI));
                resolved = buildFromDefaults(modelId, pd);
            }
        }

        // 若用户通过 PI_BASE_URL 指定了中转代理地址，统一覆盖默认 Endpoint
        if (!isBlank(baseUrlOverride)) {
            resolved = resolved.withBaseUrl(baseUrlOverride.trim());
        }
        return resolved;
    }

    /** 根据厂商默认模板构造未登记模型的兜底 ModelSpec。 */
    private ModelSpec buildFromDefaults(String modelId, ProviderDefaults pd) {
        return new ModelSpec(
                modelId,
                pd.getProvider(),
                pd.getProtocol(),
                pd.getBaseUrl(),
                pd.getApiKeyEnvVar(),
                pd.getDefaultContextWindow(),
                pd.getDefaultMaxOutputTokens(),
                pd.isSupportsCacheControl(),
                false
        );
    }

    /** 根据 baseUrl 中的域名关键字启发式推断厂商（兼容只配 PI_BASE_URL + 自定义模型名的旧用法）。 */
    private String inferProviderFromBaseUrl(String baseUrl) {
        if (isBlank(baseUrl)) {
            return PROVIDER_OPENAI;
        }
        String lower = baseUrl.toLowerCase(Locale.ROOT);
        if (lower.contains(PROVIDER_ANTHROPIC)) {
            return PROVIDER_ANTHROPIC;
        }
        if (lower.contains("generativelanguage.googleapis.com") || lower.contains("gemini")) {
            return PROVIDER_GOOGLE;
        }
        if (lower.contains(PROVIDER_DEEPSEEK)) {
            return PROVIDER_DEEPSEEK;
        }
        if (lower.contains("dashscope")) {
            return PROVIDER_QWEN;
        }
        if (lower.contains("localhost:11434") || lower.contains("127.0.0.1:11434")) {
            return PROVIDER_OLLAMA;
        }
        return PROVIDER_OPENAI;
    }

    /**
     * 返回当前所有已注册模型的列表快照（用于 CLI `/models` 展示）。
     *
     * @return 模型列表
     */
    public List<ModelSpec> listModels() {
        return new ArrayList<ModelSpec>(byQualifiedId.values());
    }

    /**
     * 返回当前所有已注册厂商默认配置的列表快照。
     *
     * @return 厂商配置列表
     */
    public List<ProviderDefaults> listProviders() {
        return new ArrayList<ProviderDefaults>(providerDefaults.values());
    }

    private static boolean isBlank(String text) {
        return text == null || text.trim().isEmpty();
    }
}
