package com.pi.runtime.cli;

import com.pi.runtime.compaction.ContextCompactor;
import com.pi.runtime.compaction.MicroCompactor;
import com.pi.runtime.core.AgentSession;
import com.pi.runtime.llm.ModelRegistry;
import com.pi.runtime.llm.ModelSpec;
import com.pi.runtime.llm.MultiProviderLlmClient;
import com.pi.runtime.llm.RetryPolicy;
import com.pi.runtime.session.TreeSessionManager;
import com.pi.runtime.tool.BuiltInTools;
import com.pi.runtime.tool.ToolRegistry;

import java.nio.file.Paths;

/**
 * Pi Java Core Runtime 极简启动入口（对应 Pi 原版 packages/coding-agent/src/cli.ts）。
 *
 * 【设计要点】
 * 本类只做“参数解析 -> 配置加载 -> 依赖装配 -> 启动模式分发”四件事，不包含任何业务逻辑或渲染细节：
 * - 配置加载交由 {@link PiConfig}；
 * - 会话编排（落盘、压缩、溢出恢复、分支/模型切换）交由 {@link AgentSession}；
 * - 终端渲染与交互循环交由 {@link ConsoleRenderer} 和 {@link InteractiveShell}；
 * - 离线演示交由 {@link OfflineDemoRunner}。
 *
 * @author pi-java-runtime
 */
public final class PiCliApp {

    private static final String DEFAULT_SYSTEM_PROMPT =
            "You are Pi-Java, a concise coding agent. Use the provided tools "
                    + "(read_file, write_file, edit_file, grep_search, list_dir, run_bash) "
                    + "to inspect and edit the workspace accurately. Prefer edit_file over write_file for targeted changes.";

    private PiCliApp() {
    }

    /**
     * 程序启动入口。
     *
     * @param args 命令行参数（支持 --demo 或 --once "&lt;prompt&gt;"）
     * @throws Exception 初始化或运行异常
     */
    public static void main(String[] args) throws Exception {
        String oncePrompt = null;
        for (int i = 0; i < args.length; i++) {
            if ("--demo".equals(args[i])) {
                OfflineDemoRunner.run(DEFAULT_SYSTEM_PROMPT);
                return;
            }
            if ("--once".equals(args[i]) && i + 1 < args.length) {
                oncePrompt = args[++i];
            }
        }

        // 1. 加载配置与初始化多厂商路由客户端
        PiConfig config = PiConfig.load(Paths.get(".env"));
        MultiProviderLlmClient llmClient = new MultiProviderLlmClient(
                ModelRegistry.defaults(),
                MultiProviderLlmClient.defaultApiKeyResolver(config.getDotEnv()),
                config.getProvider(),
                config.getBaseUrlOverride(),
                RetryPolicy.defaults()
        );
        ModelSpec activeModel = llmClient.resolveModel(config.getModelRef());
        ConsoleRenderer renderer = new ConsoleRenderer();

        // 2. 鉴权前置检查（本地 Ollama 的 apiKeyEnvVar 为空，免 Key 直连）
        if (!activeModel.getApiKeyEnvVar().trim().isEmpty()
                && llmClient.resolveApiKey(activeModel).trim().isEmpty()) {
            renderer.printMissingApiKeyHelp(activeModel);
            return;
        }

        // 3. 装配核心会话编排层并订阅控制台渲染器
        ToolRegistry tools = BuiltInTools.createDefault(config.getWorkspace());
        TreeSessionManager sessionManager = new TreeSessionManager(config.getSessionFile());
        AgentSession session = new AgentSession(
                llmClient,
                tools,
                sessionManager,
                ContextCompactor.Settings.defaults(),
                MicroCompactor.Settings.defaults(),
                activeModel.qualifiedId(),
                DEFAULT_SYSTEM_PROMPT,
                config.resolveContextWindow(activeModel.getContextWindow()),
                config.getWorkspace()
        );
        session.subscribe(renderer);

        // 4. 按启动参数进入单次执行模式或交互式 REPL
        if (oncePrompt != null) {
            renderer.printOneShotHeader(activeModel, oncePrompt);
            session.prompt(oncePrompt);
            return;
        }
        renderer.printInteractiveBanner(activeModel, session, config.getWorkspace(), config.getSessionFile());
        new InteractiveShell(session, renderer).run();
    }
}
