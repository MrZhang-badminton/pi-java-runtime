package com.pi.runtime.cli;

import com.pi.runtime.core.AgentSession;
import com.pi.runtime.llm.ModelRegistry;
import com.pi.runtime.llm.ModelSpec;
import com.pi.runtime.model.AgentEvent;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.session.SessionEntry;

import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * 控制台事件流与信息渲染器（对应 Pi 原版 modes/interactive/ 的终端渲染层）。
 *
 * 专注于把标准 {@link AgentEvent}、会话树与模型目录格式化输出到标准输出，
 * 不包含任何业务逻辑与持久化操作。
 *
 * @author pi-java-runtime
 */
public class ConsoleRenderer implements Consumer<AgentEvent> {

    private static final int TOOL_PREVIEW_MAX_LEN = 120;
    private static final int TREE_PREVIEW_MAX_LEN = 50;

    /** 标记当前流式输出是否处于 [thinking] 思考块内，用于在切回正文时打印 [answer] 分隔 */
    private boolean inReasoningBlock = false;

    /**
     * 消费单条 AgentEvent 并渲染到控制台。
     *
     * @param event 标准事件
     */
    @Override
    public void accept(AgentEvent event) {
        switch (event.getType()) {
            case REASONING_UPDATE:
                if (!inReasoningBlock) {
                    System.out.print("\n[thinking] ");
                    inReasoningBlock = true;
                }
                System.out.print(event.getTextDelta());
                break;
            case MESSAGE_UPDATE:
                if (inReasoningBlock) {
                    System.out.print("\n[answer] ");
                    inReasoningBlock = false;
                }
                System.out.print(event.getTextDelta());
                break;
            case MESSAGE_END:
                inReasoningBlock = false;
                if (event.getMessage() != null && event.getMessage().getRole() == AgentMessage.Role.ASSISTANT) {
                    System.out.println();
                }
                break;
            case TOOL_EXECUTION_START:
                inReasoningBlock = false;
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
     * 打印交互模式启动欢迎信息。
     *
     * @param model       当前生效的模型元数据
     * @param session     会话实例
     * @param workspace   工作区目录
     * @param sessionFile 会话文件路径
     */
    public void printInteractiveBanner(ModelSpec model, AgentSession session, Path workspace, Path sessionFile) {
        System.out.println("=== Pi Java Core Runtime ===");
        System.out.println("Model: " + model.qualifiedId() + " [" + model.getProtocol()
                + "] | BaseURL: " + model.getBaseUrl() + " | ContextWindow: " + session.getContextWindow());
        System.out.println("Workspace: " + workspace.toAbsolutePath());
        System.out.println("Session: " + sessionFile + " (loaded " + session.getMessages().size() + " context msgs)");
        System.out.println("Commands: /models | /model <provider/id> | /abort | /steer <msg> "
                + "| /followup <msg> | /compact | /tree | /branch <id> | /exit\n");
    }

    /**
     * 打印单次执行模式（--once）标题头。
     *
     * @param model  当前模型元数据
     * @param prompt 用户输入
     */
    public void printOneShotHeader(ModelSpec model, String prompt) {
        System.out.println("=== Pi Java Core Runtime (One-Shot) ===");
        System.out.println("Model: " + model.qualifiedId() + " [" + model.getProtocol()
                + "] | BaseURL: " + model.getBaseUrl());
        System.out.println("User: " + prompt + "\n");
    }

    /**
     * 打印缺少 API Key 时的接入配置提示。
     *
     * @param activeModel 当前目标模型元数据
     */
    public void printMissingApiKeyHelp(ModelSpec activeModel) {
        System.out.println("[Pi-Java] 未检测到 " + activeModel.getApiKeyEnvVar()
                + " 或 PI_API_KEY（可配置环境变量或项目根目录 .env）。");
        System.out.println("  • 离线体验完整机制: mvn exec:java -Dexec.args=\"--demo\"");
        System.out.println("  • DeepSeek:  DEEPSEEK_API_KEY=sk-xxx PI_MODEL=deepseek/deepseek-chat mvn exec:java");
        System.out.println("  • Anthropic: ANTHROPIC_API_KEY=sk-ant-xxx PI_MODEL=anthropic/claude-sonnet-4-20250514 mvn exec:java");
        System.out.println("  • Gemini:    GEMINI_API_KEY=AIza-xxx PI_MODEL=google/gemini-2.5-flash mvn exec:java");
    }

    /**
     * 打印当前会话树的所有节点，并用 '*' 标记活跃叶子。
     *
     * @param session 会话实例
     */
    public void printTree(AgentSession session) {
        System.out.println("--- Session Tree (activeLeaf=" + session.getActiveLeafId() + ") ---");
        for (SessionEntry e : session.getAllSessionEntries()) {
            String marker = e.getId().equals(session.getActiveLeafId()) ? " *" : "";
            String desc = e.getType() == SessionEntry.Type.COMPACTION
                    ? "COMPACTION (retained=" + e.getRetainedTail().size() + ")"
                    : e.getMessage().getRole() + ": " + preview(e.getMessage().getText());
            System.out.printf("  [%s] parent=%-8s | %s%s%n",
                    e.getId(), e.getParentId() == null ? "ROOT" : e.getParentId(), desc, marker);
        }
    }

    /**
     * 打印内置多厂商模型目录，并以 '*' 标出当前正在使用的模型。
     *
     * @param registry          模型注册表
     * @param activeQualifiedId 当前模型规范标识
     */
    public void printModels(ModelRegistry registry, String activeQualifiedId) {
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

    private static String preview(String text) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replace("\n", " ");
        return oneLine.length() > TREE_PREVIEW_MAX_LEN
                ? oneLine.substring(0, TREE_PREVIEW_MAX_LEN) + "..."
                : oneLine;
    }
}
