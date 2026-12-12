package com.pi.runtime.cli;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * CLI 运行配置加载器（对应 Pi 原版 packages/coding-agent/src/config.ts）。
 *
 * 统一按「系统环境变量 > 项目根目录 .env > 代码默认值」的优先级加载配置，
 * 避免入口类混杂文件 IO 与字符串解析细节。
 *
 * @author pi-java-runtime
 */
public final class PiConfig {

    private static final String DEFAULT_MODEL = "gpt-4o-mini";
    private static final String DEFAULT_SESSION_RELATIVE_PATH = ".pi-java/session.jsonl";

    private final Map<String, String> dotEnv;
    private final String provider;
    private final String baseUrlOverride;
    private final String modelRef;
    private final String contextWindowRaw;
    private final Path workspace;
    private final Path sessionFile;

    private PiConfig(
            Map<String, String> dotEnv,
            String provider,
            String baseUrlOverride,
            String modelRef,
            String contextWindowRaw,
            Path workspace
    ) {
        this.dotEnv = Collections.unmodifiableMap(dotEnv);
        this.provider = provider;
        this.baseUrlOverride = baseUrlOverride;
        this.modelRef = modelRef;
        this.contextWindowRaw = contextWindowRaw;
        this.workspace = workspace;
        this.sessionFile = workspace.resolve(DEFAULT_SESSION_RELATIVE_PATH);
    }

    /**
     * 从指定 .env 路径与当前系统环境变量加载运行配置。
     *
     * @param dotEnvPath .env 文件路径（文件不存在时自动退化为仅读环境变量）
     * @return 不可变配置对象
     */
    public static PiConfig load(Path dotEnvPath) {
        Map<String, String> dotEnv = loadDotEnv(dotEnvPath);
        String provider = configValue(dotEnv, "PI_PROVIDER", "");
        String baseUrlOverride = configValue(dotEnv, "PI_BASE_URL", "");
        String modelRef = configValue(dotEnv, "PI_MODEL", DEFAULT_MODEL);
        String contextWindowRaw = configValue(dotEnv, "PI_CONTEXT_WINDOW", "");
        Path workspace = Paths.get(configValue(dotEnv, "PI_WORKSPACE", System.getProperty("user.dir")));
        return new PiConfig(dotEnv, provider, baseUrlOverride, modelRef, contextWindowRaw, workspace);
    }

    public Map<String, String> getDotEnv() {
        return dotEnv;
    }

    public String getProvider() {
        return provider;
    }

    public String getBaseUrlOverride() {
        return baseUrlOverride;
    }

    public String getModelRef() {
        return modelRef;
    }

    public Path getWorkspace() {
        return workspace;
    }

    public Path getSessionFile() {
        return sessionFile;
    }

    /**
     * 解析最终上下文窗口大小：若用户显式配置了 PI_CONTEXT_WINDOW 则优先使用，否则采用模型默认值。
     *
     * @param modelDefaultWindow 模型元数据中的默认上下文窗口
     * @return 生效的上下文窗口大小
     */
    public int resolveContextWindow(int modelDefaultWindow) {
        if (contextWindowRaw == null || contextWindowRaw.trim().isEmpty()) {
            return modelDefaultWindow;
        }
        return Integer.parseInt(contextWindowRaw.trim());
    }

    /** 解析 .env 配置文件（支持 # 注释及单/双引号包裹值）。 */
    private static Map<String, String> loadDotEnv(Path path) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        if (path == null || !Files.isRegularFile(path)) {
            return map;
        }
        try {
            List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
            for (String rawLine : lines) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                if ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))) {
                    v = v.substring(1, v.length() - 1);
                }
                map.put(k, v);
            }
        } catch (Exception ignored) {
            // 读取 .env 失败时回退到系统环境变量与默认值
        }
        return map;
    }

    /** 按「系统环境变量 > .env 文件 > 默认值」顺序读取单项配置。 */
    private static String configValue(Map<String, String> dotEnv, String key, String fallback) {
        String env = System.getenv(key);
        if (env != null && !env.trim().isEmpty()) {
            return env;
        }
        String fileVal = dotEnv.get(key);
        return (fileVal != null && !fileVal.trim().isEmpty()) ? fileVal : fallback;
    }
}
