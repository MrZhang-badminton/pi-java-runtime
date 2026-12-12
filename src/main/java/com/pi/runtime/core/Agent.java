package com.pi.runtime.core;

import com.pi.runtime.compaction.ContextCompactor;
import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentEvent;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import com.pi.runtime.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 有状态 Agent 门面类（对应 Pi 原版 packages/agent/src/agent.ts）。
 *
 * 【学习重点】
 * 负责维护单会话上下文消息列表、steering（中途插话）队列、followUp（排队续跑）队列、
 * 运行态互斥保护、CancelToken 生命周期以及事件订阅分发，并把真正的多轮执行委托给 {@link AgentLoop}。
 *
 * @author pi-java-runtime
 */
public class Agent {

    /** 默认单次 prompt 允许的最大 LLM 调用步数 */
    private static final int DEFAULT_MAX_STEPS = 20;
    /** 默认单次回复最大 Token 数 */
    private static final int DEFAULT_MAX_TOKENS_PER_CALL = 4096;
    /** 默认死循环熔断阈值（相同工具+参数连续重复次数） */
    private static final int DEFAULT_MAX_IDENTICAL_TOOL_CALLS = 3;

    private final AgentLoop loop;
    /** 使用 volatile 保证 CLI 主线程通过 /model 切换模型后，工作线程立即可见 */
    private volatile String model;
    private final String systemPrompt;
    private final int maxSteps;
    private final int maxTokensPerCall;

    /** 当前活跃分支的完整上下文消息 */
    private final List<AgentMessage> messages = new ArrayList<AgentMessage>();
    /** 中途插话队列：Agent 运行期间可并发入队，内层循环每轮优先消费 */
    private final Queue<AgentMessage> steeringQueue = new ConcurrentLinkedQueue<AgentMessage>();
    /** 排队续跑队列：仅当内层循环准备结束时，由外层循环捞出续跑 */
    private final Queue<AgentMessage> followUpQueue = new ConcurrentLinkedQueue<AgentMessage>();
    /** 事件订阅者列表：使用 CopyOnWriteArrayList 保证遍历发射事件时线程安全 */
    private final List<Consumer<AgentEvent>> listeners = new CopyOnWriteArrayList<Consumer<AgentEvent>>();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile CancelToken activeCancelToken;
    /** 每次调 LLM 前的上下文变换钩子（供上层 AgentSession 挂载 Micro-Compact 与轮中 Auto-Compact） */
    private volatile AgentLoop.ContextTransformer contextTransformer = AgentLoop.IDENTITY_TRANSFORMER;

    /**
     * 使用默认步数与 Token 上限构造 Agent。
     *
     * @param llmClient    大模型流式客户端
     * @param toolRegistry 工具注册表
     * @param model        初始模型标识
     * @param systemPrompt 系统提示词
     */
    public Agent(LlmClient llmClient, ToolRegistry toolRegistry, String model, String systemPrompt) {
        this(llmClient, toolRegistry, model, systemPrompt, DEFAULT_MAX_STEPS, DEFAULT_MAX_TOKENS_PER_CALL);
    }

    /**
     * 构造可自定义步数与单次输出上限的 Agent。
     *
     * @param llmClient        大模型流式客户端
     * @param toolRegistry     工具注册表
     * @param model            初始模型标识
     * @param systemPrompt     系统提示词
     * @param maxSteps         最大循环步数
     * @param maxTokensPerCall 单次 LLM 调用最大输出 token 数
     */
    public Agent(
            LlmClient llmClient,
            ToolRegistry toolRegistry,
            String model,
            String systemPrompt,
            int maxSteps,
            int maxTokensPerCall
    ) {
        this.loop = new AgentLoop(llmClient, toolRegistry);
        this.model = model;
        this.systemPrompt = systemPrompt;
        this.maxSteps = maxSteps;
        this.maxTokensPerCall = maxTokensPerCall;
    }

    /**
     * 订阅 Agent 运行期间发射的所有标准事件。
     *
     * @param listener 事件消费回调
     * @return 取消订阅的 Runnable 句柄
     */
    public Runnable subscribe(final Consumer<AgentEvent> listener) {
        listeners.add(listener);
        return new Runnable() {
            @Override
            public void run() {
                listeners.remove(listener);
            }
        };
    }

    /**
     * 发起一次单条文本对话请求（阻塞直到本轮及所有排队 follow-up 完成或被打断）。
     *
     * @param userText 用户输入文本
     * @return 本次运行期间新产生的所有消息列表
     */
    public List<AgentMessage> prompt(String userText) {
        return prompt(Collections.singletonList(AgentMessage.user(userText)));
    }

    /**
     * 发起一次多消息输入请求，通过 CAS 保证同一时刻只有一个 prompt 在运行。
     *
     * 【单步 Debug 要点】
     * 1. running.compareAndSet(false, true) 防止并发重入：运行中若用户想插话或排队，应走 steer()/followUp()；
     * 2. 每次运行都新建独立的 CancelToken，避免上一次取消信号污染本次运行；
     * 3. finally 块里必须清空 activeCancelToken 并复位 running=false，保证异常退出后 Agent 仍可继续对话。
     *
     * @param inputMessages 输入消息列表
     * @return 本次运行期间新产生的所有消息列表
     */
    public List<AgentMessage> prompt(List<AgentMessage> inputMessages) {
        // 互斥检查：同一 Agent 实例同一时刻只允许一个主循环在跑，防止 contextMessages 被并发写乱
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException(
                    "Agent is already processing a prompt. Use steer() or followUp() to queue messages, or abort().");
        }
        // 为本次运行创建全新取消令牌，并暴露给 abort() 方法供主线程随时触发
        CancelToken token = new CancelToken();
        this.activeCancelToken = token;
        try {
            // 把当前模型、步数预算、并发队列排空函数与轮间上下文变换钩子打包成不可变 Config
            AgentLoop.Config config = new AgentLoop.Config(
                    model,
                    systemPrompt,
                    maxSteps,
                    maxTokensPerCall,
                    DEFAULT_MAX_IDENTICAL_TOOL_CALLS,
                    () -> drainQueue(steeringQueue),
                    () -> drainQueue(followUpQueue),
                    contextTransformer
            );
            return loop.run(messages, inputMessages, config, token, this::emit);
        } finally {
            // 无论正常结束、报错还是被打断，都释放运行态锁与令牌引用
            this.activeCancelToken = null;
            running.set(false);
        }
    }

    /**
     * 从当前上下文直接续跑（不重复追加用户输入，对应 Pi 原版 agentLoopContinue）。
     *
     * 【适用场景】
     * 当 prompt() 在第 N 步工具循环中途因为 Context Overflow 报错退出后：
     * 外层先清理末尾 ERROR 消息、执行压缩并 replaceMessages()，然后调用本方法从断点（USER 或 TOOL_RESULT）继续跑。
     *
     * @return 本次续跑期间新产生的消息列表
     */
    public List<AgentMessage> continueRun() {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException(
                    "Agent is already processing a prompt. Use steer() or followUp() to queue messages, or abort().");
        }
        CancelToken token = new CancelToken();
        this.activeCancelToken = token;
        try {
            AgentLoop.Config config = new AgentLoop.Config(
                    model,
                    systemPrompt,
                    maxSteps,
                    maxTokensPerCall,
                    DEFAULT_MAX_IDENTICAL_TOOL_CALLS,
                    () -> drainQueue(steeringQueue),
                    () -> drainQueue(followUpQueue),
                    contextTransformer
            );
            // 与 prompt() 的唯一区别：走 loop.runContinue()，直接复用当前 messages 而不追加新 USER 消息
            return loop.runContinue(messages, config, token, this::emit);
        } finally {
            this.activeCancelToken = null;
            running.set(false);
        }
    }

    /**
     * 带 Context Overflow 自动压缩续跑能力的对话入口（对应 Pi 原版溢出恢复闭环）。
     *
     * 【完整恢复流程】
     * 1. 先正常执行 prompt(userText)；
     * 2. 若返回结果的最后一条消息命中 ContextCompactor.isContextOverflowError()：
     *    a) removeTrailingErrorMessage()：把内存中失败的 ERROR 助手消息删掉，让上下文退回到合法的 USER 或 TOOL_RESULT；
     *    b) compactAndReload.get()：回调 AgentSession 触发压缩（写入 COMPACTION 节点并 replaceMessages 刷新内存）；
     *    c) continueRun()：带着压缩后的精简上下文，从刚才中断的断点无缝接着推理；
     * 3. 最多重试 maxRecoveryRetries 次（默认 2 次），防止极端超长单条消息导致无限压缩死循环。
     *
     * @param userText           用户输入文本
     * @param compactAndReload   触发压缩并调用 replaceMessages 刷新上下文的回调，返回 true 表示压缩成功可续跑
     * @param maxRecoveryRetries 最大溢出恢复重试次数（建议 1~2）
     * @return 最终一次执行产出的消息列表
     */
    public List<AgentMessage> promptWithOverflowRecovery(
            String userText,
            Supplier<Boolean> compactAndReload,
            int maxRecoveryRetries
    ) {
        // 第 1 步：正常发起本轮对话（内部可能执行多步工具调用）
        List<AgentMessage> produced = prompt(userText);
        if (compactAndReload == null || maxRecoveryRetries <= 0) {
            return produced;
        }
        // 第 2 步：若因上下文溢出提前中断，则进入有限次数的“清脏尾 -> 压缩 -> 续跑”恢复循环
        for (int attempt = 1; attempt <= maxRecoveryRetries; attempt++) {
            AgentMessage last = produced.isEmpty() ? null : produced.get(produced.size() - 1);
            // 正常结束、用户 /abort、或 401/403 等非溢出错误，直接返回不触发压缩
            if (!ContextCompactor.isContextOverflowError(last)) {
                return produced;
            }
            // 移除因溢出失败的尾部 ERROR 助手消息：
            // 不移除会导致 continueRun() 校验报错 "Cannot continue from ASSISTANT message"，且破坏角色交替顺序
            removeTrailingErrorMessage();
            // 回调外层 AgentSession 执行压缩、落盘 COMPACTION 节点并刷新内存上下文
            Boolean compacted = compactAndReload.get();
            if (!Boolean.TRUE.equals(compacted)) {
                // 若无可压缩内容（例如单条消息本身已超限），立刻放弃恢复避免空转
                return produced;
            }
            // 第 3 步：从断点（USER 或上一步的 TOOL_RESULT）无缝续跑，不重复追加用户提问
            produced = continueRun();
        }
        return produced;
    }

    /**
     * 若当前上下文最后一条是 ERROR 状态的助手消息则将其移除（用于溢出恢复前清理脏尾）。
     *
     * 注意：AgentSession 的落盘监听器已跳过溢出 ERROR 消息，因此这里只清理内存列表即可让内存与磁盘树末尾重新对齐。
     *
     * @return true 表示确实移除了末尾错误消息
     */
    public boolean removeTrailingErrorMessage() {
        if (running.get() || messages.isEmpty()) {
            return false;
        }
        AgentMessage last = messages.get(messages.size() - 1);
        if (last.getRole() == AgentMessage.Role.ASSISTANT
                && last.getStopReason() == AgentMessage.StopReason.ERROR) {
            messages.remove(messages.size() - 1);
            return true;
        }
        return false;
    }

    /**
     * 注入中途纠偏消息：会在下一轮内层循环调用 LLM 之前立即追加到上下文。
     *
     * @param text 纠偏指令文本
     */
    public void steer(String text) {
        steeringQueue.add(AgentMessage.user(text));
    }

    /**
     * 加入排队续跑消息：等当前任务彻底收工后，由外层循环自动拉起继续执行。
     *
     * @param text 后续任务文本
     */
    public void followUp(String text) {
        followUpQueue.add(AgentMessage.user(text));
    }

    /**
     * 协作式打断当前运行中的任务（级联关闭 HTTP 流并强杀正在运行的子进程）。
     */
    public void abort() {
        CancelToken token = this.activeCancelToken;
        if (token != null) {
            token.cancel();
        }
    }

    /**
     * 设置轮间上下文变换钩子（在每次 LLM 调用前触发，对齐 Pi 原版 transformContext）。
     *
     * @param contextTransformer 上下文变换器（传 null 时恢复默认透传）
     */
    public void setContextTransformer(AgentLoop.ContextTransformer contextTransformer) {
        this.contextTransformer = contextTransformer == null
                ? AgentLoop.IDENTITY_TRANSFORMER
                : contextTransformer;
    }

    public String getModel() {
        return model;
    }

    /**
     * 动态切换当前使用的模型（下一次 prompt 时生效）。
     *
     * @param newModel 新的模型标识（如 "anthropic/claude-sonnet-4-20250514"）
     */
    public void setModel(String newModel) {
        if (newModel == null || newModel.trim().isEmpty()) {
            throw new IllegalArgumentException("Model must not be blank");
        }
        this.model = newModel.trim();
    }

    public boolean isRunning() {
        return running.get();
    }

    /**
     * 返回当前上下文消息的只读快照，防止外部直接修改内部列表。
     *
     * @return 不可变消息列表副本
     */
    public List<AgentMessage> getMessages() {
        return Collections.unmodifiableList(new ArrayList<AgentMessage>(messages));
    }

    /**
     * 整体替换上下文消息（用于启动恢复会话、手动/自动压缩后刷新上下文，或分支切换）。
     *
     * @param newMessages 新的上下文消息列表
     */
    public void replaceMessages(List<AgentMessage> newMessages) {
        if (running.get()) {
            throw new IllegalStateException("Cannot replace messages while agent is running");
        }
        messages.clear();
        if (newMessages != null) {
            messages.addAll(newMessages);
        }
    }

    /**
     * 向所有订阅者广播一个标准事件（隔离单个监听器异常，避免影响主循环）。
     *
     * @param event 事件对象
     */
    public void emit(AgentEvent event) {
        for (Consumer<AgentEvent> listener : listeners) {
            try {
                listener.accept(event);
            } catch (Exception ignored) {
                // 单个 UI/日志订阅者异常不应中断 Agent 主循环
            }
        }
    }

    /** 一次性排空并发队列中的全部消息并返回列表。 */
    private List<AgentMessage> drainQueue(Queue<AgentMessage> queue) {
        List<AgentMessage> drained = new ArrayList<AgentMessage>();
        AgentMessage m;
        while ((m = queue.poll()) != null) {
            drained.add(m);
        }
        return drained;
    }
}
