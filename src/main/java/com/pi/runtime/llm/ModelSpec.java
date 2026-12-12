package com.pi.runtime.llm;

import java.util.Objects;

/**
 * 单个模型的静态元数据描述（对应 Pi 原版 packages/ai 的 Model 接口）。
 *
 * 【学习重点】
 * 统一收口模型的能力边界与接入参数：压缩引擎可读取 contextWindow，
 * 协议适配器可读取 baseUrl、maxOutputTokens 与 supportsCacheControl，避免业务代码硬编码。
 *
 * @author pi-java-runtime
 */
public final class ModelSpec {
    /** 发给上游 API 请求体里的真实模型名（如 "claude-sonnet-4-20250514"） */
    private final String id;
    /** 所属厂商标识（如 "openai" / "deepseek" / "anthropic" / "google"） */
    private final String provider;
    /** 底层线协议类型，用于 MultiProviderLlmClient 路由到对应 ProviderAdapter */
    private final ApiProtocol protocol;
    /** 接口根地址（支持通过 PI_BASE_URL 覆盖为代理地址） */
    private final String baseUrl;
    /** 该厂商默认读取的 API Key 环境变量名（本地 Ollama 为空字符串） */
    private final String apiKeyEnvVar;
    /** 模型上下文窗口大小（tokens），用于自动压缩阈值判定 */
    private final int contextWindow;
    /** 单次回复允许的最大输出 token 上限 */
    private final int maxOutputTokens;
    /** 是否支持请求级 Prompt Cache 标记（目前仅 Anthropic 原生协议支持） */
    private final boolean supportsCacheControl;
    /** 是否为推理/思考型模型 */
    private final boolean supportsReasoning;

    /**
     * 构造不可变的模型元数据对象。
     *
     * @param id                   真实模型 ID
     * @param provider             厂商标识
     * @param protocol             底层线协议
     * @param baseUrl              接口根地址
     * @param apiKeyEnvVar         默认 API Key 环境变量名
     * @param contextWindow        上下文窗口大小（必须 > 0）
     * @param maxOutputTokens      最大输出 token 数（必须 > 0）
     * @param supportsCacheControl 是否支持 Prompt Cache 控制
     * @param supportsReasoning    是否为推理模型
     */
    public ModelSpec(
            String id,
            String provider,
            ApiProtocol protocol,
            String baseUrl,
            String apiKeyEnvVar,
            int contextWindow,
            int maxOutputTokens,
            boolean supportsCacheControl,
            boolean supportsReasoning
    ) {
        // 构造阶段做前置校验，避免非法配置流到运行期发 HTTP 时才报错
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.provider = Objects.requireNonNull(provider, "provider must not be null");
        this.protocol = Objects.requireNonNull(protocol, "protocol must not be null");
        this.baseUrl = Objects.requireNonNull(baseUrl, "baseUrl must not be null");
        this.apiKeyEnvVar = apiKeyEnvVar == null ? "" : apiKeyEnvVar;
        if (contextWindow <= 0) {
            throw new IllegalArgumentException("contextWindow must be positive");
        }
        if (maxOutputTokens <= 0) {
            throw new IllegalArgumentException("maxOutputTokens must be positive");
        }
        this.contextWindow = contextWindow;
        this.maxOutputTokens = maxOutputTokens;
        this.supportsCacheControl = supportsCacheControl;
        this.supportsReasoning = supportsReasoning;
    }

    public String getId() {
        return id;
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

    public int getContextWindow() {
        return contextWindow;
    }

    public int getMaxOutputTokens() {
        return maxOutputTokens;
    }

    public boolean isSupportsCacheControl() {
        return supportsCacheControl;
    }

    public boolean isSupportsReasoning() {
        return supportsReasoning;
    }

    /**
     * 返回带厂商前缀的规范唯一标识，格式为 "provider/modelId"。
     * 用于注册表唯一索引，避免不同厂商出现同名模型时冲突。
     *
     * @return 规范唯一标识
     */
    public String qualifiedId() {
        return provider + "/" + id;
    }

    /**
     * 不可变拷贝：仅替换 baseUrl（常用于接入中转代理或自建网关）。
     *
     * @param newBaseUrl 新的接口根地址
     * @return 替换后的新 ModelSpec 实例
     */
    public ModelSpec withBaseUrl(String newBaseUrl) {
        return new ModelSpec(
                id,
                provider,
                protocol,
                newBaseUrl,
                apiKeyEnvVar,
                contextWindow,
                maxOutputTokens,
                supportsCacheControl,
                supportsReasoning
        );
    }

    /**
     * 不可变拷贝：仅覆盖上下文窗口大小。
     *
     * @param newContextWindow 新的上下文窗口大小
     * @return 替换后的新 ModelSpec 实例
     */
    public ModelSpec withContextWindow(int newContextWindow) {
        return new ModelSpec(
                id,
                provider,
                protocol,
                baseUrl,
                apiKeyEnvVar,
                newContextWindow,
                maxOutputTokens,
                supportsCacheControl,
                supportsReasoning
        );
    }
}
