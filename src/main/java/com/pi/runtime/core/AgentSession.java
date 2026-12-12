package com.pi.runtime.core;

import com.pi.runtime.compaction.ContextCompactor;
import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.llm.ModelRegistry;
import com.pi.runtime.llm.ModelSpec;
import com.pi.runtime.llm.MultiProviderLlmClient;
import com.pi.runtime.model.AgentEvent;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import com.pi.runtime.session.SessionEntry;
import com.pi.runtime.session.TreeSessionManager;
import com.pi.runtime.tool.ToolRegistry;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 会话级业务编排层（对应 Pi 原版 packages/coding-agent/src/core/agent-session.ts）。
 *
 * 【设计要点】
 * 把原本散落在 CLI 里的“有状态编排逻辑”统一收口到业务内核层，与控制台 I/O 彻底解耦：
 * 1. 粘合 Agent、TreeSessionManager、ContextCompactor 与 LlmClient；
 * 2. 自动订阅 MESSAGE_END 将有效消息追加落盘（跳过上下文溢出产生的临时 ERROR 消息）；
 * 3. 内置 Context Overflow 自动压缩无缝续跑 + 轮后水位线自动压缩；
 * 4. 统一提供 switchModel()、branchFrom()、compact()、steer()、followUp()、abort() 等领域操作，
 *    未来接入 Spring Boot / HTTP / WebSocket 服务时可直接复用本类。
 *
 * @author pi-java-runtime
 */
public class AgentSession {

    /** 上下文溢出后自动压缩续跑的最大尝试次数 */
    private static final int DEFAULT_MAX_OVERFLOW_RETRIES = 2;

    private final Agent agent;
    private final LlmClient llmClient;
    private final TreeSessionManager sessionManager;
    private final ContextCompactor.Settings compactionSettings;
    private volatile int contextWindow;

    /**
     * 构造会话编排实例，自动从树形会话恢复历史上下文并挂载消息落盘监听器。
     *
     * @param llmClient          大模型客户端（生产环境为 MultiProviderLlmClient，单测/演示可传 Mock）
     * @param tools              工具注册表
     * @param sessionManager     树形会话管理器
     * @param compactionSettings 上下文压缩配置
     * @param initialModel       初始模型标识（如 "deepseek/deepseek-chat"）
     * @param systemPrompt       系统提示词
     * @param contextWindow      当前模型上下文窗口大小（tokens）
     */
    public AgentSession(
            LlmClient llmClient,
            ToolRegistry tools,
            TreeSessionManager sessionManager,
            ContextCompactor.Settings compactionSettings,
            String initialModel,
            String systemPrompt,
            int contextWindow
    ) {
        this.llmClient = llmClient;
        this.sessionManager = sessionManager;
        this.compactionSettings = compactionSettings == null
                ? ContextCompactor.Settings.defaults()
                : compactionSettings;
        this.contextWindow = contextWindow;
        this.agent = new Agent(llmClient, tools, initialModel, systemPrompt);

        // 启动时从树形会话重建活跃分支上下文
        this.agent.replaceMessages(sessionManager.buildContextMessages());

        // 自动监听 MESSAGE_END 并将非溢出错误消息持久化到 JSONL 树
        this.agent.subscribe(new Consumer<AgentEvent>() {
            @Override
            public void accept(AgentEvent event) {
                if (event.getType() == AgentEvent.Type.MESSAGE_END && event.getMessage() != null) {
                    if (!ContextCompactor.isContextOverflowError(event.getMessage())) {
                        sessionManager.appendMessage(event.getMessage());
                    }
                }
            }
        });
    }

    /**
     * 订阅会话事件流（供 CLI 渲染器或 Web SSE 推送层接入）。
     *
     * @param listener 事件监听器
     * @return 取消订阅句柄
     */
    public Runnable subscribe(Consumer<AgentEvent> listener) {
        return agent.subscribe(listener);
    }

    /**
     * 发起一轮完整对话：内置 Context Overflow 应急压缩续跑 + 轮后水位线自动压缩。
     *
     * @param userText 用户输入文本
     * @return 本轮产生的消息列表
     */
    public List<AgentMessage> prompt(String userText) {
        List<AgentMessage> produced = agent.promptWithOverflowRecovery(
                userText,
                new Supplier<Boolean>() {
                    @Override
                    public Boolean get() {
                        agent.emit(AgentEvent.info(
                                AgentEvent.Type.COMPACTION_DONE,
                                "检测到上下文窗口溢出，正在自动压缩并无缝续跑..."));
                        return Boolean.valueOf(compact(compactionSettings));
                    }
                },
                DEFAULT_MAX_OVERFLOW_RETRIES
        );

        // 每轮正常结束后检查 Token 水位线，超过安全阈值则主动执行预防性压缩
        int estimatedTokens = ContextCompactor.estimateContextTokens(agent.getMessages());
        if (ContextCompactor.shouldCompact(estimatedTokens, contextWindow, compactionSettings)) {
            agent.emit(AgentEvent.info(
                    AgentEvent.Type.COMPACTION_DONE,
                    "上下文估算 " + estimatedTokens + " tokens 超过阈值，触发自动压缩..."));
            compact(compactionSettings);
        }
        return produced;
    }

    /**
     * 使用当前会话默认压缩配置执行一次手动上下文压缩。
     *
     * @return true 表示压缩完成，false 表示当前无可压缩内容
     */
    public boolean compact() {
        return compact(this.compactionSettings);
    }

    /**
     * 使用指定配置执行上下文压缩：追加 COMPACTION 节点并刷新 Agent 内存上下文。
     *
     * @param settings 压缩配置
     * @return true 表示压缩完成，false 表示当前无可压缩内容
     */
    public boolean compact(ContextCompactor.Settings settings) {
        if (agent.isRunning()) {
            throw new IllegalStateException("Cannot compact while agent is running");
        }
        ContextCompactor.Preparation prep =
                ContextCompactor.prepareCompaction(sessionManager.getActivePath(), settings);
        if (prep == null) {
            return false;
        }
        ContextCompactor.CompactResult res = ContextCompactor.compact(
                prep, llmClient, agent.getModel(), settings.getReserveTokens(), new CancelToken());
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

    /**
     * 切换活跃分支到指定历史节点并同步重建 Agent 上下文。
     *
     * @param entryId 历史会话节点 ID
     * @return 切换后当前分支的上下文消息数量
     */
    public int branchFrom(String entryId) {
        if (agent.isRunning()) {
            throw new IllegalStateException("Cannot branch while agent is running");
        }
        sessionManager.branchFrom(entryId);
        agent.replaceMessages(sessionManager.buildContextMessages());
        return agent.getMessages().size();
    }

    /**
     * 运行期无损切换模型，并同步更新自动压缩的 contextWindow 阈值。
     *
     * @param modelRef 目标模型标识（如 "anthropic/claude-sonnet-4-20250514"）
     * @return 解析后的新模型元数据
     */
    public ModelSpec switchModel(String modelRef) {
        if (agent.isRunning()) {
            throw new IllegalStateException("Cannot switch model while agent is running");
        }
        if (!(llmClient instanceof MultiProviderLlmClient)) {
            throw new IllegalStateException("Current LlmClient does not support dynamic model switching");
        }
        ModelSpec next = ((MultiProviderLlmClient) llmClient).resolveModel(modelRef);
        agent.setModel(next.qualifiedId());
        this.contextWindow = next.getContextWindow();
        return next;
    }

    /** 注入中途纠偏消息（内层循环优先消费）。 */
    public void steer(String text) {
        agent.steer(text);
    }

    /** 加入排队续跑消息（外层循环在当前任务完成后消费）。 */
    public void followUp(String text) {
        agent.followUp(text);
    }

    /** 协作式打断当前运行中的任务。 */
    public void abort() {
        agent.abort();
    }

    public boolean isRunning() {
        return agent.isRunning();
    }

    public String getCurrentModel() {
        return agent.getModel();
    }

    public int getContextWindow() {
        return contextWindow;
    }

    public List<AgentMessage> getMessages() {
        return agent.getMessages();
    }

    public String getActiveLeafId() {
        return sessionManager.getActiveLeafId();
    }

    public List<SessionEntry> getAllSessionEntries() {
        return sessionManager.getAllEntries();
    }

    /** 获取底层模型注册表（若当前使用多厂商路由客户端）。 */
    public ModelRegistry getModelRegistry() {
        if (llmClient instanceof MultiProviderLlmClient) {
            return ((MultiProviderLlmClient) llmClient).getRegistry();
        }
        return ModelRegistry.defaults();
    }
}
