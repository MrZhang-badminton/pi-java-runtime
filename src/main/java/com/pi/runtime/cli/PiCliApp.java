package com.pi.runtime.cli;

import com.pi.runtime.compaction.ContextCompactor;
import com.pi.runtime.core.Agent;
import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.llm.ModelRegistry;
import com.pi.runtime.llm.ModelSpec;
import com.pi.runtime.llm.MultiProviderLlmClient;
import com.pi.runtime.llm.RetryPolicy;
import com.pi.runtime.model.AgentEvent;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import com.pi.runtime.session.SessionEntry;
import com.pi.runtime.session.TreeSessionManager;
import com.pi.runtime.tool.BuiltInTools;
import com.pi.runtime.tool.ToolRegistry;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Minimal runnable CLI for Pi Java Core Runtime.
 * Supports:
 * - Real OpenAI-compatible LLM streaming (env: PI_API_KEY, PI_BASE_URL, PI_MODEL)
 * - Async execution so user can type /abort, /steer <msg>, /followup <msg> WHILE the agent is running
 * - /compact, /tree, /branch <id>, /exit
 * - `--demo` mode: runs an offline scripted multi-tool + compaction + branching demo without an API key
 */
public class PiCliApp {

    private static final String DEFAULT_SYSTEM_PROMPT =
            "You are Pi-Java, a concise coding agent. Use the provided tools (read_file, write_file, list_dir, run_bash) "
                    + "to inspect the workspace and answer accurately.";

    public static void main(String[] args) throws Exception {
        String oncePrompt = null;
        for (int i = 0; i < args.length; i++) {
            if ("--demo".equals(args[i])) {
                runOfflineDemo();
                return;
            }
            if ("--once".equals(args[i]) && i + 1 < args.length) {
                oncePrompt = args[++i];
            }
        }

        Map<String, String> dotEnv = loadDotEnv(Path.of(".env"));
        String provider = configValue(dotEnv, "PI_PROVIDER", "");
        String baseUrlOverride = configValue(dotEnv, "PI_BASE_URL", "");
        String modelRef = configValue(dotEnv, "PI_MODEL", "gpt-4o-mini");
        String contextWindowStr = configValue(dotEnv, "PI_CONTEXT_WINDOW", "");
        Path workspace = Path.of(configValue(dotEnv, "PI_WORKSPACE", System.getProperty("user.dir")));
        Path sessionFile = workspace.resolve(".pi-java/session.jsonl");

        ModelRegistry modelRegistry = ModelRegistry.defaults();
        MultiProviderLlmClient llmClient = new MultiProviderLlmClient(
                modelRegistry,
                MultiProviderLlmClient.defaultApiKeyResolver(dotEnv),
                provider,
                baseUrlOverride,
                RetryPolicy.defaults()
        );
        ModelSpec activeModel = llmClient.resolveModel(modelRef);
        String apiKey = llmClient.resolveApiKey(activeModel);
        final int[] contextWindowHolder = {
                contextWindowStr.isBlank() ? activeModel.contextWindow() : Integer.parseInt(contextWindowStr)
        };

        if (!activeModel.apiKeyEnvVar().isBlank() && apiKey.isBlank()) {
            System.out.println("[Pi-Java] 未检测到 " + activeModel.apiKeyEnvVar()
                    + " 或 PI_API_KEY（可配置环境变量或项目根目录 .env）。");
            System.out.println("  • 离线体验完整机制: mvn exec:java -Dexec.args=\"--demo\"");
            System.out.println("  • DeepSeek:  DEEPSEEK_API_KEY=sk-xxx PI_MODEL=deepseek/deepseek-chat mvn exec:java");
            System.out.println("  • Anthropic: ANTHROPIC_API_KEY=sk-ant-xxx PI_MODEL=anthropic/claude-sonnet-4-20250514 mvn exec:java");
            System.out.println("  • Gemini:    GEMINI_API_KEY=AIza-xxx PI_MODEL=google/gemini-2.5-flash mvn exec:java");
            return;
        }

        ToolRegistry tools = BuiltInTools.createDefault(workspace);
        TreeSessionManager sessionManager = new TreeSessionManager(sessionFile);
        ContextCompactor.Settings compactionSettings = ContextCompactor.Settings.defaults();

        Agent agent = new Agent(llmClient, tools, activeModel.qualifiedId(), DEFAULT_SYSTEM_PROMPT);
        agent.replaceMessages(sessionManager.buildContextMessages());

        // Subscribe to AgentEvent stream: render to console + persist on MESSAGE_END
        agent.subscribe(event -> handleEvent(event, sessionManager));

        if (oncePrompt != null) {
            System.out.println("=== Pi Java Core Runtime (One-Shot) ===");
            System.out.println("Model: " + activeModel.qualifiedId() + " [" + activeModel.protocol()
                    + "] | BaseURL: " + activeModel.baseUrl());
            System.out.println("User: " + oncePrompt + "\n");
            agent.prompt(oncePrompt);
            return;
        }

        System.out.println("=== Pi Java Core Runtime ===");
        System.out.println("Model: " + activeModel.qualifiedId() + " [" + activeModel.protocol()
                + "] | BaseURL: " + activeModel.baseUrl() + " | ContextWindow: " + contextWindowHolder[0]);
        System.out.println("Workspace: " + workspace.toAbsolutePath());
        System.out.println("Session: " + sessionFile + " (loaded " + agent.getMessages().size() + " context msgs)");
        System.out.println("Commands: /models | /model <provider/id> | /abort | /steer <msg> | /followup <msg> | /compact | /tree | /branch <id> | /exit\n");

        ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "pi-agent-worker");
            t.setDaemon(true);
            return t;
        });

        try (Scanner scanner = new Scanner(System.in)) {
            while (true) {
                if (!agent.isRunning()) {
                    System.out.print("\npi> ");
                }
                if (!scanner.hasNextLine()) break;
                String line = scanner.nextLine().trim();
                if (line.isEmpty()) continue;

                if ("/exit".equals(line) || "/quit".equals(line)) {
                    agent.abort();
                    break;
                }
                if ("/abort".equals(line)) {
                    agent.abort();
                    System.out.println("\n[cancel] 已发送取消信号。");
                    continue;
                }
                if (line.startsWith("/steer ")) {
                    String msg = line.substring(7).trim();
                    agent.steer(msg);
                    System.out.println("[steer] 已注入中途纠偏消息: " + msg);
                    continue;
                }
                if (line.startsWith("/followup ")) {
                    String msg = line.substring(10).trim();
                    agent.followUp(msg);
                    System.out.println("[followup] 已加入排队续跑消息: " + msg);
                    continue;
                }
                if ("/tree".equals(line)) {
                    printTree(sessionManager);
                    continue;
                }
                if (line.startsWith("/branch ")) {
                    if (agent.isRunning()) {
                        System.out.println("[branch] 请先等待当前任务完成或 /abort。");
                        continue;
                    }
                    String targetId = line.substring(8).trim();
                    sessionManager.branchFrom(targetId);
                    agent.replaceMessages(sessionManager.buildContextMessages());
                    System.out.println("[branch] 已切换至历史节点 " + targetId + "，当前上下文消息数=" + agent.getMessages().size());
                    continue;
                }
                if ("/models".equals(line)) {
                    printModels(modelRegistry, agent.getModel());
                    continue;
                }
                if (line.startsWith("/model ")) {
                    if (agent.isRunning()) {
                        System.out.println("[model] 请先等待当前任务完成或 /abort。");
                        continue;
                    }
                    String targetRef = line.substring(7).trim();
                    try {
                        ModelSpec next = llmClient.resolveModel(targetRef);
                        agent.setModel(next.qualifiedId());
                        contextWindowHolder[0] = next.contextWindow();
                        System.out.println("[model] 已切换模型为 " + next.qualifiedId()
                                + " [" + next.protocol() + "] (baseUrl=" + next.baseUrl()
                                + ", contextWindow=" + next.contextWindow() + ")");
                    } catch (Exception e) {
                        System.out.println("[model] 切换失败: " + e.getMessage());
                    }
                    continue;
                }
                if ("/compact".equals(line)) {
                    if (agent.isRunning()) {
                        System.out.println("[compact] 请先等待当前任务完成。");
                        continue;
                    }
                    runManualCompaction(sessionManager, agent, llmClient, agent.getModel(), compactionSettings);
                    continue;
                }

                if (agent.isRunning()) {
                    System.out.println("[busy] Agent 正在运行。请使用 /steer <消息> 插话、/followup <消息> 排队、或 /abort 打断。");
                    continue;
                }

                worker.submit(() -> {
                    try {
                        agent.prompt(line);
                        // Auto-compaction check after turn completes
                        int tokens = ContextCompactor.estimateContextTokens(agent.getMessages());
                        if (ContextCompactor.shouldCompact(tokens, contextWindowHolder[0], compactionSettings)) {
                            System.out.println("\n[auto-compact] 上下文估算 " + tokens + " tokens 超阈值，开始自动压缩...");
                            runManualCompaction(sessionManager, agent, llmClient, agent.getModel(), compactionSettings);
                        }
                    } catch (Exception e) {
                        System.err.println("\n[error] " + e.getMessage());
                    } finally {
                        System.out.print("\npi> ");
                    }
                });
            }
        } finally {
            worker.shutdownNow();
        }
    }

    private static void handleEvent(AgentEvent event, TreeSessionManager sessionManager) {
        switch (event.type()) {
            case MESSAGE_UPDATE -> System.out.print(event.textDelta());
            case MESSAGE_END -> {
                if (event.message() != null) {
                    sessionManager.appendMessage(event.message());
                    if (event.message().getRole() == AgentMessage.Role.ASSISTANT) {
                        System.out.println();
                    }
                }
            }
            case TOOL_EXECUTION_START ->
                    System.out.println("\n[tool▶] " + event.toolName() + " (" + event.detail() + ")");
            case TOOL_EXECUTION_END -> {
                String preview = event.detail() == null ? "" : event.detail().replace("\n", " ");
                if (preview.length() > 120) preview = preview.substring(0, 120) + "...";
                System.out.println("[tool✔] " + event.toolName() + " => " + preview);
            }
            case COMPACTION_DONE -> System.out.println("\n[compact✔] " + event.detail());
            default -> {}
        }
    }

    private static void runManualCompaction(
            TreeSessionManager sessionManager,
            Agent agent,
            LlmClient llmClient,
            String model,
            ContextCompactor.Settings settings
    ) {
        ContextCompactor.Preparation prep = ContextCompactor.prepareCompaction(sessionManager.getActivePath(), settings);
        if (prep == null) {
            System.out.println("[compact] 当前无可压缩内容。");
            return;
        }
        ContextCompactor.CompactResult res = ContextCompactor.compact(
                prep, llmClient, model, settings.reserveTokens(), new CancelToken());
        sessionManager.appendCompaction(
                res.summary(), res.tokensBefore(), res.retainedTail(), res.readFiles(), res.modifiedFiles());
        agent.replaceMessages(sessionManager.buildContextMessages());
        agent.emit(AgentEvent.info(AgentEvent.Type.COMPACTION_DONE,
                "tokensBefore=" + res.tokensBefore() + ", retainedTail=" + res.retainedTail().size()
                        + ", readFiles=" + res.readFiles() + ", modifiedFiles=" + res.modifiedFiles()));
    }

    private static void printTree(TreeSessionManager sessionManager) {
        System.out.println("--- Session Tree (activeLeaf=" + sessionManager.getActiveLeafId() + ") ---");
        for (SessionEntry e : sessionManager.getAllEntries()) {
            String marker = e.getId().equals(sessionManager.getActiveLeafId()) ? " *" : "";
            String desc = e.getType() == SessionEntry.Type.COMPACTION
                    ? "COMPACTION (retained=" + e.getRetainedTail().size() + ")"
                    : e.getMessage().getRole() + ": " + preview(e.getMessage().getText());
            System.out.printf("  [%s] parent=%-8s | %s%s%n",
                    e.getId(), e.getParentId() == null ? "ROOT" : e.getParentId(), desc, marker);
        }
    }

    private static String preview(String text) {
        if (text == null) return "";
        String oneLine = text.replace("\n", " ");
        return oneLine.length() > 50 ? oneLine.substring(0, 50) + "..." : oneLine;
    }

    /** Offline scripted demo: proves Tool Loop + Error Self-Correction + Compaction + Tree Session work end-to-end. */
    private static void runOfflineDemo() throws Exception {
        System.out.println("=== Pi Java Core Runtime — Offline Demo ===");
        AtomicInteger callSeq = new AtomicInteger(0);
        LlmClient scriptedLlm = (req, onDelta, cancelToken) -> {
            // Compaction summarization call
            if (req.disableCache()) {
                return AgentMessage.assistant(
                        "## Goal\nInspect pom.xml.\n## Progress\n### Done\n- [x] Read pom.xml",
                        List.of(), AgentMessage.StopReason.STOP, null);
            }
            int n = callSeq.incrementAndGet();
            if (n == 1) {
                // Intentionally omit 'path' to demonstrate parameter validation + self-correction!
                return AgentMessage.assistant(
                        "我先读取 pom.xml 看看项目配置。",
                        List.of(new AgentMessage.ToolCall("tc-1", "read_file", Map.of())),
                        AgentMessage.StopReason.TOOL_USE,
                        new AgentMessage.Usage(100, 30, 0, 0, 130));
            }
            if (n == 2) {
                // Model observes ERROR and self-corrects with valid path!
                return AgentMessage.assistant(
                        "参数缺了 path，我补上 pom.xml 重试。",
                        List.of(new AgentMessage.ToolCall("tc-2", "read_file", Map.of("path", "pom.xml"))),
                        AgentMessage.StopReason.TOOL_USE,
                        new AgentMessage.Usage(200, 40, 100, 0, 340));
            }
            String answer = "已读完 pom.xml：这是基于 Java 21 的 pi-java-runtime 工程，仅依赖 Jackson 和 JUnit 5。";
            if (onDelta != null) {
                for (String ch : answer.split("")) {
                    onDelta.accept(ch);
                }
            }
            return AgentMessage.assistant(answer, List.of(), AgentMessage.StopReason.STOP,
                    new AgentMessage.Usage(400, 50, 200, 0, 650));
        };

        Path workspace = Path.of(System.getProperty("user.dir"));
        ToolRegistry tools = BuiltInTools.createDefault(workspace);
        TreeSessionManager sessionManager = new TreeSessionManager(null); // in-memory for demo
        Agent agent = new Agent(scriptedLlm, tools, "demo-model", DEFAULT_SYSTEM_PROMPT);
        agent.subscribe(ev -> handleEvent(ev, sessionManager));

        System.out.println("User: 帮我看看这个项目的 pom.xml\n");
        agent.prompt("帮我看看这个项目的 pom.xml");

        System.out.println("\n--- 触发一次上下文压缩（演示代码自动提取 readFiles）---");
        ContextCompactor.Settings smallSettings = new ContextCompactor.Settings(true, 100, 30);
        runManualCompaction(sessionManager, agent, scriptedLlm, "demo-model", smallSettings);
        printTree(sessionManager);
    }

    private static void printModels(ModelRegistry registry, String activeQualifiedId) {
        System.out.println("\n=== Built-in Model Catalog ===");
        for (ModelSpec spec : registry.listModels()) {
            String marker = spec.qualifiedId().equalsIgnoreCase(activeQualifiedId) ? " *" : "  ";
            System.out.printf("%s %-38s [%-20s] ctx=%-8d env=%s%n",
                    marker,
                    spec.qualifiedId(),
                    spec.protocol(),
                    spec.contextWindow(),
                    spec.apiKeyEnvVar().isBlank() ? "(none)" : spec.apiKeyEnvVar());
        }
    }

    private static Map<String, String> loadDotEnv(Path path) {
        Map<String, String> map = new LinkedHashMap<>();
        if (!Files.isRegularFile(path)) {
            return map;
        }
        try {
            for (String rawLine : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String k = line.substring(0, eq).trim();
                String v = line.substring(eq + 1).trim();
                if ((v.startsWith("\"") && v.endsWith("\"")) || (v.startsWith("'") && v.endsWith("'"))) {
                    v = v.substring(1, v.length() - 1);
                }
                map.put(k, v);
            }
        } catch (Exception ignored) {
        }
        return map;
    }

    private static String configValue(Map<String, String> dotEnv, String key, String fallback) {
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) return env;
        String fileVal = dotEnv.get(key);
        return (fileVal != null && !fileVal.isBlank()) ? fileVal : fallback;
    }
}
