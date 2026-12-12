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
import java.nio.file.Paths;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Scanner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Pi Java Core Runtime 极简命令行入口。
 *
 * 【支持能力】
 * 1. 多厂商真实流式大模型（OpenAI / DeepSeek / Anthropic / Google Gemini / Qwen / Ollama）；
 * 2. 异步工作线程执行：Agent 运行期间主线程可随时输入 /abort、/steer、/followup；
 * 3. 运行期命令：/models、/model、/compact、/tree、/branch、/exit；
 * 4. --demo 离线演示模式与 --once 单次执行模式。
 *
 * @author pi-java-runtime
 */
public final class PiCliApp {

    private static final String DEFAULT_SYSTEM_PROMPT =
            "You are Pi-Java, a concise coding agent. Use the provided tools "
                    + "(read_file, write_file, edit_file, grep_search, list_dir, run_bash) "
                    + "to inspect and edit the workspace accurately. Prefer edit_file over write_file for targeted changes.";

    /** Context Overflow 自动压缩续跑最大重试次数 */
    private static final int MAX_OVERFLOW_RECOVERY_RETRIES = 2;

    private static final String CMD_STEER_PREFIX = "/steer ";
    private static final String CMD_FOLLOWUP_PREFIX = "/followup ";
    private static final String CMD_BRANCH_PREFIX = "/branch ";
    private static final String CMD_MODEL_PREFIX = "/model ";
    private static final int TOOL_PREVIEW_MAX_LEN = 120;
    private static final int TREE_PREVIEW_MAX_LEN = 50;
    private static final int WORKER_QUEUE_CAPACITY = 16;

    private PiCliApp() {
    }

    /**
     * 程序入口。
     *
     * @param args 命令行参数（支持 --demo 或 --once "&lt;prompt&gt;"）
     * @throws Exception 初始化或运行期异常
     */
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

        // 1. 加载 .env 与环境变量配置（系统环境变量 > .env > 默认值）
        Map<String, String> dotEnv = loadDotEnv(Paths.get(".env"));
        String provider = configValue(dotEnv, "PI_PROVIDER", "");
        String baseUrlOverride = configValue(dotEnv, "PI_BASE_URL", "");
        String modelRef = configValue(dotEnv, "PI_MODEL", "gpt-4o-mini");
        String contextWindowStr = configValue(dotEnv, "PI_CONTEXT_WINDOW", "");
        Path workspace = Paths.get(configValue(dotEnv, "PI_WORKSPACE", System.getProperty("user.dir")));
        Path sessionFile = workspace.resolve(".pi-java/session.jsonl");

        // 2. 初始化多厂商模型注册表与统一路由客户端
        ModelRegistry modelRegistry = ModelRegistry.defaults();
        final MultiProviderLlmClient llmClient = new MultiProviderLlmClient(
                modelRegistry,
                MultiProviderLlmClient.defaultApiKeyResolver(dotEnv),
                provider,
                baseUrlOverride,
                RetryPolicy.defaults()
        );
        ModelSpec activeModel = llmClient.resolveModel(modelRef);
        String apiKey = llmClient.resolveApiKey(activeModel);
        final int[] contextWindowHolder = new int[] {
                contextWindowStr.trim().isEmpty()
                        ? activeModel.getContextWindow()
                        : Integer.parseInt(contextWindowStr.trim())
        };

        // 需要鉴权的厂商未配 Key 时给出清晰指引并退出（本地 Ollama 无需 Key）
        if (!activeModel.getApiKeyEnvVar().trim().isEmpty() && apiKey.trim().isEmpty()) {
            System.out.println("[Pi-Java] 未检测到 " + activeModel.getApiKeyEnvVar()
                    + " 或 PI_API_KEY（可配置环境变量或项目根目录 .env）。");
            System.out.println("  • 离线体验完整机制: mvn exec:java -Dexec.args=\"--demo\"");
            System.out.println("  • DeepSeek:  DEEPSEEK_API_KEY=sk-xxx PI_MODEL=deepseek/deepseek-chat mvn exec:java");
            System.out.println("  • Anthropic: ANTHROPIC_API_KEY=sk-ant-xxx PI_MODEL=anthropic/claude-sonnet-4-20250514 mvn exec:java");
            System.out.println("  • Gemini:    GEMINI_API_KEY=AIza-xxx PI_MODEL=google/gemini-2.5-flash mvn exec:java");
            return;
        }

        // 3. 装配工具集、树形会话管理器与有状态 Agent
        ToolRegistry tools = BuiltInTools.createDefault(workspace);
        final TreeSessionManager sessionManager = new TreeSessionManager(sessionFile);
        final ContextCompactor.Settings compactionSettings = ContextCompactor.Settings.defaults();

        final Agent agent = new Agent(llmClient, tools, activeModel.qualifiedId(), DEFAULT_SYSTEM_PROMPT);
        agent.replaceMessages(sessionManager.buildContextMessages());

        // 标记当前助手输出是否处于思考流阶段，用于控制 [thinking] / [answer] 分隔提示
        final boolean[] inReasoningBlock = new boolean[] {false};

        // 订阅 AgentEvent 事件流：统一负责控制台流式渲染（含思考过程）与 MESSAGE_END 落盘
        agent.subscribe(new Consumer<AgentEvent>() {
            @Override
            public void accept(AgentEvent event) {
                handleEvent(event, sessionManager, inReasoningBlock);
            }
        });

        final java.util.function.Supplier<Boolean> overflowCompactor = new java.util.function.Supplier<Boolean>() {
            @Override
            public Boolean get() {
                System.out.println("\n[overflow-recovery] 检测到上下文窗口溢出，正在自动压缩并续跑...");
                return Boolean.valueOf(
                        runManualCompaction(sessionManager, agent, llmClient, agent.getModel(), compactionSettings));
            }
        };

        if (oncePrompt != null) {
            System.out.println("=== Pi Java Core Runtime (One-Shot) ===");
            System.out.println("Model: " + activeModel.qualifiedId() + " [" + activeModel.getProtocol()
                    + "] | BaseURL: " + activeModel.getBaseUrl());
            System.out.println("User: " + oncePrompt + "\n");
            agent.promptWithOverflowRecovery(oncePrompt, overflowCompactor, MAX_OVERFLOW_RECOVERY_RETRIES);
            return;
        }

        System.out.println("=== Pi Java Core Runtime ===");
        System.out.println("Model: " + activeModel.qualifiedId() + " [" + activeModel.getProtocol()
                + "] | BaseURL: " + activeModel.getBaseUrl() + " | ContextWindow: " + contextWindowHolder[0]);
        System.out.println("Workspace: " + workspace.toAbsolutePath());
        System.out.println("Session: " + sessionFile + " (loaded " + agent.getMessages().size() + " context msgs)");
        System.out.println("Commands: /models | /model <provider/id> | /abort | /steer <msg> "
                + "| /followup <msg> | /compact | /tree | /branch <id> | /exit\n");

        // 遵循阿里巴巴 Java 开发规范：手动创建有界队列 ThreadPoolExecutor，禁止使用 Executors 快捷方法
        ExecutorService worker = createAgentWorkerExecutor();

        try (Scanner scanner = new Scanner(System.in)) {
            while (true) {
                if (!agent.isRunning()) {
                    System.out.print("\npi> ");
                }
                if (!scanner.hasNextLine()) {
                    break;
                }
                final String line = scanner.nextLine().trim();
                if (line.isEmpty()) {
                    continue;
                }

                if ("/exit".equals(line) || "/quit".equals(line)) {
                    agent.abort();
                    break;
                }
                if ("/abort".equals(line)) {
                    agent.abort();
                    System.out.println("\n[cancel] 已发送取消信号。");
                    continue;
                }
                if (line.startsWith(CMD_STEER_PREFIX)) {
                    String msg = line.substring(CMD_STEER_PREFIX.length()).trim();
                    agent.steer(msg);
                    System.out.println("[steer] 已注入中途纠偏消息: " + msg);
                    continue;
                }
                if (line.startsWith(CMD_FOLLOWUP_PREFIX)) {
                    String msg = line.substring(CMD_FOLLOWUP_PREFIX.length()).trim();
                    agent.followUp(msg);
                    System.out.println("[followup] 已加入排队续跑消息: " + msg);
                    continue;
                }
                if ("/tree".equals(line)) {
                    printTree(sessionManager);
                    continue;
                }
                if (line.startsWith(CMD_BRANCH_PREFIX)) {
                    if (agent.isRunning()) {
                        System.out.println("[branch] 请先等待当前任务完成或 /abort。");
                        continue;
                    }
                    String targetId = line.substring(CMD_BRANCH_PREFIX.length()).trim();
                    sessionManager.branchFrom(targetId);
                    agent.replaceMessages(sessionManager.buildContextMessages());
                    System.out.println("[branch] 已切换至历史节点 " + targetId
                            + "，当前上下文消息数=" + agent.getMessages().size());
                    continue;
                }
                if ("/models".equals(line)) {
                    printModels(modelRegistry, agent.getModel());
                    continue;
                }
                if (line.startsWith(CMD_MODEL_PREFIX)) {
                    if (agent.isRunning()) {
                        System.out.println("[model] 请先等待当前任务完成或 /abort。");
                        continue;
                    }
                    String targetRef = line.substring(CMD_MODEL_PREFIX.length()).trim();
                    try {
                        ModelSpec next = llmClient.resolveModel(targetRef);
                        agent.setModel(next.qualifiedId());
                        contextWindowHolder[0] = next.getContextWindow();
                        System.out.println("[model] 已切换模型为 " + next.qualifiedId()
                                + " [" + next.getProtocol() + "] (baseUrl=" + next.getBaseUrl()
                                + ", contextWindow=" + next.getContextWindow() + ")");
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

                // 异步提交给单工作线程执行，解放主线程持续监听 /abort、/steer 等交互命令
                worker.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            agent.promptWithOverflowRecovery(line, overflowCompactor, MAX_OVERFLOW_RECOVERY_RETRIES);
                            // 每轮对话结束后自动检查上下文水位线，超阈值即触发自动压缩
                            int tokens = ContextCompactor.estimateContextTokens(agent.getMessages());
                            if (ContextCompactor.shouldCompact(tokens, contextWindowHolder[0], compactionSettings)) {
                                System.out.println("\n[auto-compact] 上下文估算 " + tokens + " tokens 超阈值，开始自动压缩...");
                                runManualCompaction(
                                        sessionManager, agent, llmClient, agent.getModel(), compactionSettings);
                            }
                        } catch (Exception e) {
                            System.err.println("\n[error] " + e.getMessage());
                        } finally {
                            System.out.print("\npi> ");
                        }
                    }
                });
            }
        } finally {
            worker.shutdownNow();
        }
    }

    /** 创建显式命名、有界队列的单工作线程池（符合阿里巴巴开发规范）。 */
    private static ExecutorService createAgentWorkerExecutor() {
        return new ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<Runnable>(WORKER_QUEUE_CAPACITY),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "pi-agent-worker");
                        t.setDaemon(true);
                        return t;
                    }
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
    }

    /** 订阅事件统一处理：区分思考过程流与正文流输出，并在 MESSAGE_END 时落盘到树形会话文件。 */
    private static void handleEvent(
            AgentEvent event,
            TreeSessionManager sessionManager,
            boolean[] inReasoningBlock
    ) {
        switch (event.getType()) {
            case REASONING_UPDATE:
                if (!inReasoningBlock[0]) {
                    System.out.print("\n[thinking] ");
                    inReasoningBlock[0] = true;
                }
                System.out.print(event.getTextDelta());
                break;
            case MESSAGE_UPDATE:
                if (inReasoningBlock[0]) {
                    System.out.print("\n[answer] ");
                    inReasoningBlock[0] = false;
                }
                System.out.print(event.getTextDelta());
                break;
            case MESSAGE_END:
                inReasoningBlock[0] = false;
                if (event.getMessage() != null) {
                    // 上下文溢出产生的临时 ERROR 消息不落盘，避免污染会话树
                    if (!ContextCompactor.isContextOverflowError(event.getMessage())) {
                        sessionManager.appendMessage(event.getMessage());
                    }
                    if (event.getMessage().getRole() == AgentMessage.Role.ASSISTANT) {
                        System.out.println();
                    }
                }
                break;
            case TOOL_EXECUTION_START:
                inReasoningBlock[0] = false;
                System.out.println("\n[tool▶] " + event.getToolName() + " (" + event.getDetail() + ")");
                break;
            case TOOL_EXECUTION_END:
                String preview = event.getDetail() == null ? "" : event.getDetail().replace("\n", " ");
                if (preview.length() > TOOL_PREVIEW_MAX_LEN) {
                    preview = preview.substring(0, TOOL_PREVIEW_MAX_LEN) + "...";
                }
                System.out.println("[tool✔] " + event.getToolName() + " => " + preview);
                break;
            case COMPACTION_DONE:
                System.out.println("\n[compact✔] " + event.getDetail());
                break;
            default:
                break;
        }
    }

    /**
     * 执行上下文压缩、写入 COMPACTION 节点并刷新内存上下文。
     *
     * @return true 表示压缩成功，false 表示当前无可压缩内容
     */
    private static boolean runManualCompaction(
            TreeSessionManager sessionManager,
            Agent agent,
            LlmClient llmClient,
            String model,
            ContextCompactor.Settings settings
    ) {
        ContextCompactor.Preparation prep =
                ContextCompactor.prepareCompaction(sessionManager.getActivePath(), settings);
        if (prep == null) {
            System.out.println("[compact] 当前无可压缩内容。");
            return false;
        }
        ContextCompactor.CompactResult res = ContextCompactor.compact(
                prep, llmClient, model, settings.getReserveTokens(), new CancelToken());
        sessionManager.appendCompaction(
                res.getSummary(),
                res.getTokensBefore(),
                res.getRetainedTail(),
                res.getReadFiles(),
                res.getModifiedFiles());
        agent.replaceMessages(sessionManager.buildContextMessages());
        agent.emit(AgentEvent.info(
                AgentEvent.Type.COMPACTION_DONE,
                "tokensBefore=" + res.getTokensBefore()
                        + ", retainedTail=" + res.getRetainedTail().size()
                        + ", readFiles=" + res.getReadFiles()
                        + ", modifiedFiles=" + res.getModifiedFiles()));
        return true;
    }

    /** 打印当前会话树的所有节点与活跃叶子标记。 */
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
        if (text == null) {
            return "";
        }
        String oneLine = text.replace("\n", " ");
        return oneLine.length() > TREE_PREVIEW_MAX_LEN
                ? oneLine.substring(0, TREE_PREVIEW_MAX_LEN) + "..."
                : oneLine;
    }

    /** 离线脚本演示模式：无需 API Key，完整演示工具报错自纠错、上下文压缩与树形会话。 */
    private static void runOfflineDemo() throws Exception {
        System.out.println("=== Pi Java Core Runtime — Offline Demo ===");
        final AtomicInteger callSeq = new AtomicInteger(0);
        LlmClient scriptedLlm = new LlmClient() {
            @Override
            public AgentMessage stream(LlmRequest req, Consumer<String> onDelta, CancelToken cancelToken) {
                // 压缩摘要请求（disableCache == true）
                if (req.isDisableCache()) {
                    return AgentMessage.assistant(
                            "## Goal\nInspect pom.xml.\n## Progress\n### Done\n- [x] Read pom.xml",
                            Collections.<AgentMessage.ToolCall>emptyList(),
                            AgentMessage.StopReason.STOP,
                            null);
                }
                int n = callSeq.incrementAndGet();
                if (n == 1) {
                    // 故意漏传 'path' 参数，演示 ToolRegistry 校验失败回灌给模型自纠错
                    return AgentMessage.assistant(
                            "我先读取 pom.xml 看看项目配置。",
                            Collections.singletonList(new AgentMessage.ToolCall(
                                    "tc-1", "read_file", Collections.<String, Object>emptyMap())),
                            AgentMessage.StopReason.TOOL_USE,
                            new AgentMessage.Usage(100, 30, 0, 0, 130));
                }
                if (n == 2) {
                    // 模型观察到 ERROR 后补全参数重试
                    return AgentMessage.assistant(
                            "参数缺了 path，我补上 pom.xml 重试。",
                            Collections.singletonList(new AgentMessage.ToolCall(
                                    "tc-2", "read_file", Collections.<String, Object>singletonMap("path", "pom.xml"))),
                            AgentMessage.StopReason.TOOL_USE,
                            new AgentMessage.Usage(200, 40, 100, 0, 340));
                }
                String answer = "已读完 pom.xml：这是基于 Java 的 pi-java-runtime 工程，仅依赖 Fastjson2 和 JUnit 5。";
                if (onDelta != null) {
                    for (int i = 0; i < answer.length(); i++) {
                        onDelta.accept(String.valueOf(answer.charAt(i)));
                    }
                }
                return AgentMessage.assistant(
                        answer,
                        Collections.<AgentMessage.ToolCall>emptyList(),
                        AgentMessage.StopReason.STOP,
                        new AgentMessage.Usage(400, 50, 200, 0, 650));
            }
        };

        Path workspace = Paths.get(System.getProperty("user.dir"));
        ToolRegistry tools = BuiltInTools.createDefault(workspace);
        final TreeSessionManager sessionManager = new TreeSessionManager(null);
        Agent agent = new Agent(scriptedLlm, tools, "demo-model", DEFAULT_SYSTEM_PROMPT);
        final boolean[] demoReasoning = new boolean[] {false};
        agent.subscribe(new Consumer<AgentEvent>() {
            @Override
            public void accept(AgentEvent ev) {
                handleEvent(ev, sessionManager, demoReasoning);
            }
        });

        System.out.println("User: 帮我看看这个项目的 pom.xml\n");
        agent.prompt("帮我看看这个项目的 pom.xml");

        System.out.println("\n--- 触发一次上下文压缩（演示代码自动提取 readFiles）---");
        ContextCompactor.Settings smallSettings = new ContextCompactor.Settings(true, 100, 30);
        runManualCompaction(sessionManager, agent, scriptedLlm, "demo-model", smallSettings);
        printTree(sessionManager);
    }

    /** 打印当前内置模型目录，并以 '*' 标出正在使用的模型。 */
    private static void printModels(ModelRegistry registry, String activeQualifiedId) {
        System.out.println("\n=== Built-in Model Catalog ===");
        for (ModelSpec spec : registry.listModels()) {
            String marker = spec.qualifiedId().equalsIgnoreCase(activeQualifiedId) ? " *" : "  ";
            System.out.printf("%s %-38s [%-20s] ctx=%-8d env=%s%n",
                    marker,
                    spec.qualifiedId(),
                    spec.getProtocol(),
                    Integer.valueOf(spec.getContextWindow()),
                    spec.getApiKeyEnvVar().trim().isEmpty() ? "(none)" : spec.getApiKeyEnvVar());
        }
    }

    /** 解析项目根目录的 .env 配置文件（支持 # 注释与单/双引号值）。 */
    private static Map<String, String> loadDotEnv(Path path) {
        Map<String, String> map = new LinkedHashMap<String, String>();
        if (!Files.isRegularFile(path)) {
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

    /** 按「系统环境变量 > .env 文件 > 代码默认值」顺序读取配置值。 */
    private static String configValue(Map<String, String> dotEnv, String key, String fallback) {
        String env = System.getenv(key);
        if (env != null && !env.trim().isEmpty()) {
            return env;
        }
        String fileVal = dotEnv.get(key);
        return (fileVal != null && !fileVal.trim().isEmpty()) ? fileVal : fallback;
    }
}
