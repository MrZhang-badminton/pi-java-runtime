package com.pi.runtime.llm;

import java.util.Objects;

/**
 * Model metadata descriptor (mirrors Pi's packages/ai Model interface).
 */
public record ModelSpec(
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
    public ModelSpec {
        Objects.requireNonNull(id, "id must not be null");
        Objects.requireNonNull(provider, "provider must not be null");
        Objects.requireNonNull(protocol, "protocol must not be null");
        Objects.requireNonNull(baseUrl, "baseUrl must not be null");
        if (contextWindow <= 0) {
            throw new IllegalArgumentException("contextWindow must be positive");
        }
        if (maxOutputTokens <= 0) {
            throw new IllegalArgumentException("maxOutputTokens must be positive");
        }
    }

    /** Canonical identifier in "provider/modelId" format, e.g. "anthropic/claude-sonnet-4-20250514". */
    public String qualifiedId() {
        return provider + "/" + id;
    }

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
