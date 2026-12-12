package com.pi.runtime.cli;

import com.pi.runtime.compaction.ContextCompactor;
import com.pi.runtime.core.AgentSession;
import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import com.pi.runtime.session.TreeSessionManager;
import com.pi.runtime.tool.BuiltInTools;
import com.pi.runtime.tool.ToolRegistry;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * 离线脚本演示运行器（--demo 模式）：无需 API Key，完整演示工具报错自纠错、思考流、上下文压缩与树形会话。
 * 独立拆出以保持 {@link PiCliApp} 主入口简洁纯粹。
 *
 * @author pi-java-runtime
 */
public final class OfflineDemoRunner {

    private static final int DEMO_CONTEXT_WINDOW = 100000;
    private static final int DEMO_RESERVE_TOKENS = 100;
    private static final int DEMO_KEEP_RECENT_TOKENS = 30;

    private OfflineDemoRunner() {
    }

    /**
     * 执行离线演示闭环。
     *
     * @param systemPrompt 系统提示词
     * @throws Exception 初始化异常
     */
    public static void run(String systemPrompt) throws Exception {
        System.out.println("=== Pi Java Core Runtime — Offline Demo ===");
        final AtomicInteger callSeq = new AtomicInteger(0);

        LlmClient scriptedLlm = new LlmClient() {
            @Override
            public AgentMessage stream(LlmRequest req, Consumer<String> onDelta, CancelToken cancelToken) {
                return stream(req, onDelta, null, cancelToken);
            }

            @Override
            public AgentMessage stream(
                    LlmRequest req,
                    Consumer<String> onDelta,
                    Consumer<String> onReasoningDelta,
                    CancelToken cancelToken
            ) {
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
                String thought = "已拿到 pom.xml 内容，整理出依赖摘要即可。";
                if (onReasoningDelta != null) {
                    onReasoningDelta.accept(thought);
                }
                String answer = "已读完 pom.xml：这是基于 Java 的 pi-java-runtime 工程，仅依赖 Fastjson2 和 JUnit 5。";
                if (onDelta != null) {
                    for (int i = 0; i < answer.length(); i++) {
                        onDelta.accept(String.valueOf(answer.charAt(i)));
                    }
                }
                return AgentMessage.assistant(
                        answer,
                        thought,
                        Collections.<AgentMessage.ToolCall>emptyList(),
                        AgentMessage.StopReason.STOP,
                        new AgentMessage.Usage(400, 50, 200, 0, 650));
            }
        };

        Path workspace = Paths.get(System.getProperty("user.dir"));
        ToolRegistry tools = BuiltInTools.createDefault(workspace);
        TreeSessionManager sessionManager = new TreeSessionManager(null);
        AgentSession session = new AgentSession(
                scriptedLlm,
                tools,
                sessionManager,
                ContextCompactor.Settings.defaults(),
                "demo-model",
                systemPrompt,
                DEMO_CONTEXT_WINDOW
        );
        ConsoleRenderer renderer = new ConsoleRenderer();
        session.subscribe(renderer);

        System.out.println("User: 帮我看看这个项目的 pom.xml\n");
        session.prompt("帮我看看这个项目的 pom.xml");

        System.out.println("\n--- 触发一次上下文压缩（演示代码自动提取 readFiles）---");
        ContextCompactor.Settings smallSettings =
                new ContextCompactor.Settings(true, DEMO_RESERVE_TOKENS, DEMO_KEEP_RECENT_TOKENS);
        session.compact(smallSettings);
        renderer.printTree(session);
    }
}
