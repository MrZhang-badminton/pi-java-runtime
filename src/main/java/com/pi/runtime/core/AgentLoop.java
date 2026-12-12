package com.pi.runtime.core;

import com.alibaba.fastjson2.JSON;
import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentEvent;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import com.pi.runtime.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Agent 执行主循环内核（对应 Pi 原版 packages/agent/src/agent-loop.ts）。
 *
 * 【学习重点：完整保留了 Pi Runtime 的 5 个核心工程机制】
 * 1. 双层循环（Dual Loop）：
 *    - 外层 while：负责处理 follow-up（排队续跑消息），只有等当前任务彻底停下来才捞出来跑；
 *    - 内层 while：负责多轮 LLM 调用、工具执行，以及中途插话（steering）的实时注入。
 * 2. 截断保护（stopReason == LENGTH）：模型输出被 Token 上限截断时，工具参数 JSON 可能残缺，
 *    整批直接返回错误而不执行，防止用半截参数误操作。
 * 3. 死循环熔断（Loop Guard）：对 (toolName, 排序后的参数) 计数，相同调用连续重复达到阈值即报错拦截。
 * 4. 协作式取消（CancelToken）：每次调 LLM 与执工具前都检查取消标志，支持随时打断。
 * 5. 事件驱动解耦（emit）：内核只管抛标准事件，完全不关心外层是 CLI、TUI 还是 Web SSE，也不直接写磁盘。
 *
 * @author pi-java-runtime
 */
public class AgentLoop {

    private static final int DEFAULT_MAX_STEPS = 20;
    private static final int DEFAULT_MAX_TOKENS_PER_CALL = 4096;
    private static final int DEFAULT_MAX_IDENTICAL_TOOL_CALLS = 3;

    /**
     * 轮间上下文变换钩子（对应 Pi 原版 agent-loop.ts 的 config.transformContext）。
     *
     * 在每次调用大模型之前触发，上层（如 AgentSession）可在此挂载：
     * 1. 非破坏性视图裁剪（如 Micro-Compact，返回裁剪后的新列表而不改动原始 contextMessages）；
     * 2. 轮中全量压缩（落盘 COMPACTION 节点后，原地更新 contextMessages 并返回压缩后列表）。
     */
    public interface ContextTransformer {
        /**
         * 变换即将发往大模型的上下文消息列表。
         *
         * @param contextMessages 当前主循环持有的上下文列表
         * @param cancelToken     协作式取消令牌
         * @return 本次实际发给大模型的消息列表（不可为 null）
         */
        List<AgentMessage> transform(List<AgentMessage> contextMessages, CancelToken cancelToken);
    }

    /** 默认透传变换器：不做任何修改，直接返回原列表。 */
    public static final ContextTransformer IDENTITY_TRANSFORMER = new ContextTransformer() {
        @Override
        public List<AgentMessage> transform(List<AgentMessage> contextMessages, CancelToken cancelToken) {
            return contextMessages;
        }
    };

    /**
     * 主循环运行期配置对象（不可变）。
     */
    public static final class Config {
        private final String model;
        private final String systemPrompt;
        private final int maxSteps;
        private final int maxTokensPerCall;
        private final int maxIdenticalToolCalls;
        private final Supplier<List<AgentMessage>> pollSteering;
        private final Supplier<List<AgentMessage>> pollFollowUp;
        private final ContextTransformer transformContext;

        /**
         * 构造主循环配置（兼容不传 transformContext 的 7 参构造）。
         */
        public Config(
                String model,
                String systemPrompt,
                int maxSteps,
                int maxTokensPerCall,
                int maxIdenticalToolCalls,
                Supplier<List<AgentMessage>> pollSteering,
                Supplier<List<AgentMessage>> pollFollowUp
        ) {
            this(model, systemPrompt, maxSteps, maxTokensPerCall, maxIdenticalToolCalls,
                    pollSteering, pollFollowUp, IDENTITY_TRANSFORMER);
        }

        /**
         * 构造完整主循环配置（含轮间上下文变换钩子）。
         *
         * @param model                 模型标识
         * @param systemPrompt          系统提示词
         * @param maxSteps              单次 run 最大 LLM 步数上限
         * @param maxTokensPerCall      单次 LLM 最大输出 token
         * @param maxIdenticalToolCalls 相同工具+参数连续重复拦截阈值
         * @param pollSteering          拉取中途插话消息的函数
         * @param pollFollowUp          拉取排队续跑消息的函数
         * @param transformContext      每次调用 LLM 前的上下文变换钩子（可为 null，默认透传）
         */
        public Config(
                String model,
                String systemPrompt,
                int maxSteps,
                int maxTokensPerCall,
                int maxIdenticalToolCalls,
                Supplier<List<AgentMessage>> pollSteering,
                Supplier<List<AgentMessage>> pollFollowUp,
                ContextTransformer transformContext
        ) {
            this.model = model;
            this.systemPrompt = systemPrompt;
            this.maxSteps = maxSteps;
            this.maxTokensPerCall = maxTokensPerCall;
            this.maxIdenticalToolCalls = maxIdenticalToolCalls;
            this.pollSteering = pollSteering == null ? Collections::emptyList : pollSteering;
            this.pollFollowUp = pollFollowUp == null ? Collections::emptyList : pollFollowUp;
            this.transformContext = transformContext == null ? IDENTITY_TRANSFORMER : transformContext;
        }

        /** 创建默认配置（20 步上限、4096 maxTokens、相同调用 3 次熔断、无插话队列与透传钩子）。 */
        public static Config defaults(String model, String systemPrompt) {
            return new Config(
                    model,
                    systemPrompt,
                    DEFAULT_MAX_STEPS,
                    DEFAULT_MAX_TOKENS_PER_CALL,
                    DEFAULT_MAX_IDENTICAL_TOOL_CALLS,
                    Collections::emptyList,
                    Collections::emptyList,
                    IDENTITY_TRANSFORMER
            );
        }

        public String getModel() {
            return model;
        }

        public String getSystemPrompt() {
            return systemPrompt;
        }

        public int getMaxSteps() {
            return maxSteps;
        }

        public int getMaxTokensPerCall() {
            return maxTokensPerCall;
        }

        public int getMaxIdenticalToolCalls() {
            return maxIdenticalToolCalls;
        }

        public Supplier<List<AgentMessage>> getPollSteering() {
            return pollSteering;
        }

        public Supplier<List<AgentMessage>> getPollFollowUp() {
            return pollFollowUp;
        }

        public ContextTransformer getTransformContext() {
            return transformContext;
        }
    }

    private final LlmClient llmClient;
    private final ToolRegistry toolRegistry;

    public AgentLoop(LlmClient llmClient, ToolRegistry toolRegistry) {
        this.llmClient = llmClient;
        this.toolRegistry = toolRegistry;
    }

    /**
     * 执行双层主循环，驱动“大模型推理 -> 工具调用 -> 结果回灌 -> 插话/续跑”完整闭环。
     *
     * @param contextMessages 当前会话上下文（会被原地追加新消息）
     * @param promptMessages  本次用户输入消息
     * @param config          主循环配置
     * @param cancelToken     协作式取消令牌
     * @param emit            标准事件发射器
     * @return 本次 run 期间新产生的所有消息
     */
    public List<AgentMessage> run(
            List<AgentMessage> contextMessages,
            List<AgentMessage> promptMessages,
            Config config,
            CancelToken cancelToken,
            Consumer<AgentEvent> emit
    ) {
        List<AgentMessage> newMessages = new ArrayList<AgentMessage>();
        emit.accept(AgentEvent.simple(AgentEvent.Type.AGENT_START));
        emit.accept(AgentEvent.simple(AgentEvent.Type.TURN_START));

        for (AgentMessage prompt : promptMessages) {
            emit.accept(AgentEvent.message(AgentEvent.Type.MESSAGE_START, prompt));
            emit.accept(AgentEvent.message(AgentEvent.Type.MESSAGE_END, prompt));
            contextMessages.add(prompt);
            newMessages.add(prompt);
        }

        return executeLoop(contextMessages, newMessages, config, cancelToken, emit);
    }

    /**
     * 无缝续跑入口（对应 Pi 原版 packages/agent/src/agent-loop.ts 的 runAgentLoopContinue）：
     * 沿用已有上下文继续驱动主循环，不重复追加用户输入消息。
     * 典型场景：发生 Context Overflow 报错 -> 清理失败消息并压缩上下文 -> 调用本方法自动续跑。
     *
     * @param contextMessages 已就绪的上下文（末尾消息不能为 ASSISTANT）
     * @param config          主循环配置
     * @param cancelToken     协作式取消令牌
     * @param emit            标准事件发射器
     * @return 本次续跑期间新产生的所有消息
     */
    public List<AgentMessage> runContinue(
            List<AgentMessage> contextMessages,
            Config config,
            CancelToken cancelToken,
            Consumer<AgentEvent> emit
    ) {
        if (contextMessages == null || contextMessages.isEmpty()) {
            throw new IllegalStateException("Cannot continue: no messages in context");
        }
        AgentMessage last = contextMessages.get(contextMessages.size() - 1);
        if (last.getRole() == AgentMessage.Role.ASSISTANT) {
            throw new IllegalStateException("Cannot continue from ASSISTANT message");
        }

        List<AgentMessage> newMessages = new ArrayList<AgentMessage>();
        emit.accept(AgentEvent.simple(AgentEvent.Type.AGENT_START));
        emit.accept(AgentEvent.simple(AgentEvent.Type.TURN_START));

        return executeLoop(contextMessages, newMessages, config, cancelToken, emit);
    }

    /**
     * run() 与 runContinue() 共享的双层核心循环实现。
     *
     * 【重要设计边界】
     * 本方法故意不包含“上下文压缩”和“磁盘写 JSONL”逻辑：
     * - 落盘通过 emit(MESSAGE_END) 交给外层 AgentSession 订阅处理；
     * - 上下文溢出时本方法直接返回 ERROR，由外层 AgentSession 压缩后调 runContinue() 无缝续跑。
     */
    private List<AgentMessage> executeLoop(
            List<AgentMessage> contextMessages,
            List<AgentMessage> newMessages,
            Config config,
            CancelToken cancelToken,
            Consumer<AgentEvent> emit
    ) {
        // 入口 run()/runContinue() 已经发射过第一次 TURN_START，所以首轮循环不再重复发射
        boolean firstTurn = true;
        // 统计本次执行已消耗的 LLM 调用步数，用于 maxSteps 预算熔断
        int steps = 0;
        // 记录 "工具名:排序后参数JSON" 的累计出现次数，用于识别模型陷入重复调用死循环
        Map<String, Integer> toolCallCounts = new HashMap<String, Integer>(16);
        // 在首次调 LLM 前先捞一次 steering 队列（用户可能在任务刚启动时就已经插话）
        List<AgentMessage> pendingMessages = new ArrayList<AgentMessage>(config.getPollSteering().get());

        // ======================== 外层循环（Follow-Up 排队续跑） ========================
        // 只有内层循环认为当前任务彻底做完准备停下时，才会检查 follow-up 队列。
        while (true) {
            // 初始置为 true，确保至少进入一次内层循环发起 LLM 推理
            boolean hasMoreToolCalls = true;

            // ======================== 内层循环（多轮 ToolCall + Steering 实时插话） ========================
            // 只要上轮触发了工具调用，或者用户中途注入了 steering/follow-up 消息，就继续下一轮推理。
            while (hasMoreToolCalls || !pendingMessages.isEmpty()) {
                // 【安全检查 1】取消令牌：用户打断后立刻优雅退出，不再发起新的 LLM/工具调用
                if (cancelToken != null && cancelToken.isCancelled()) {
                    emit.accept(AgentEvent.simple(AgentEvent.Type.TURN_END));
                    emit.accept(AgentEvent.simple(AgentEvent.Type.AGENT_END));
                    return newMessages;
                }
                // 【安全检查 2】步数预算熔断：防止模型跑飞打穿 Token 费用
                if (steps >= config.getMaxSteps()) {
                    AgentMessage limitMsg = AgentMessage.assistant(
                            "[Loop Guard] Reached maxSteps (" + config.getMaxSteps() + "). Stopping safely.",
                            Collections.<AgentMessage.ToolCall>emptyList(),
                            AgentMessage.StopReason.STOP,
                            null);
                    emit.accept(AgentEvent.message(AgentEvent.Type.MESSAGE_START, limitMsg));
                    emit.accept(AgentEvent.message(AgentEvent.Type.MESSAGE_END, limitMsg));
                    contextMessages.add(limitMsg);
                    newMessages.add(limitMsg);
                    emit.accept(AgentEvent.simple(AgentEvent.Type.TURN_END));
                    emit.accept(AgentEvent.simple(AgentEvent.Type.AGENT_END));
                    return newMessages;
                }

                if (!firstTurn) {
                    emit.accept(AgentEvent.simple(AgentEvent.Type.TURN_START));
                } else {
                    firstTurn = false;
                }

                // 在发起本轮 LLM 调用前，把所有待注入的 steering / follow-up 消息追加到上下文
                if (!pendingMessages.isEmpty()) {
                    for (AgentMessage pending : pendingMessages) {
                        emit.accept(AgentEvent.message(AgentEvent.Type.MESSAGE_START, pending));
                        emit.accept(AgentEvent.message(AgentEvent.Type.MESSAGE_END, pending));
                        contextMessages.add(pending);
                        newMessages.add(pending);
                    }
                    pendingMessages.clear();
                }

                // 发起一次流式 LLM 调用（对应 Pi 的 streamAssistantResponse）
                steps++;
                AgentMessage assistantMsg = streamAssistantResponse(contextMessages, config, cancelToken, emit);
                contextMessages.add(assistantMsg);
                newMessages.add(assistantMsg);

                // 模型报错（含 Context Overflow）或被用户中途打断：直接结束本次运行，由外层决定是否压缩续跑
                if (assistantMsg.getStopReason() == AgentMessage.StopReason.ERROR
                        || assistantMsg.getStopReason() == AgentMessage.StopReason.ABORTED) {
                    emit.accept(AgentEvent.simple(AgentEvent.Type.TURN_END));
                    emit.accept(AgentEvent.simple(AgentEvent.Type.AGENT_END));
                    return newMessages;
                }

                // 检查模型是否发起了工具调用；若无 toolCalls，hasMoreToolCalls 保持 false，本轮内层循环即将收工
                List<AgentMessage.ToolCall> toolCalls = assistantMsg.getToolCalls();
                hasMoreToolCalls = false;

                if (!toolCalls.isEmpty()) {
                    List<AgentMessage> toolResults = new ArrayList<AgentMessage>(toolCalls.size());
                    if (assistantMsg.getStopReason() == AgentMessage.StopReason.LENGTH) {
                        // 【截断保护】输出因达到 max_tokens 被截断时，工具参数 JSON 可能只吐了一半，
                        // 整批拒绝执行并回灌 ERROR，防止用残缺参数误改文件或执行半截命令
                        for (AgentMessage.ToolCall tc : toolCalls) {
                            AgentMessage errResult = AgentMessage.toolResult(
                                    tc.getId(),
                                    tc.getName(),
                                    "ERROR: Model output was truncated (stopReason=length). "
                                            + "Tool call skipped to avoid partial arguments.",
                                    true);
                            toolResults.add(errResult);
                        }
                    } else {
                        for (AgentMessage.ToolCall tc : toolCalls) {
                            if (cancelToken != null && cancelToken.isCancelled()) {
                                break;
                            }
                            // 计算归一化签名（工具名 + 按键排序的参数 JSON），检测相同调用是否陷入死循环
                            String sig = toolSignature(tc);
                            Integer prev = toolCallCounts.get(sig);
                            int count = (prev == null ? 0 : prev.intValue()) + 1;
                            toolCallCounts.put(sig, Integer.valueOf(count));

                            emit.accept(AgentEvent.tool(
                                    AgentEvent.Type.TOOL_EXECUTION_START, tc.getId(), tc.getName(), sig));
                            AgentMessage result;
                            if (count >= config.getMaxIdenticalToolCalls()) {
                                // 触发死循环熔断：不真正执行，而是回灌清晰提示逼模型换思路或总结卡点
                                result = AgentMessage.toolResult(
                                        tc.getId(),
                                        tc.getName(),
                                        "ERROR: Loop guard triggered — identical call '" + tc.getName()
                                                + "' repeated " + count
                                                + " times. Try a different approach or summarize blockers.",
                                        true);
                            } else {
                                // 安全执行工具：缺失工具、参数校验失败或执行异常都会被包装成可读 ERROR 回灌模型
                                result = toolRegistry.executeSafely(tc, cancelToken);
                            }
                            emit.accept(AgentEvent.tool(
                                    AgentEvent.Type.TOOL_EXECUTION_END, tc.getId(), tc.getName(), result.getText()));
                            toolResults.add(result);
                        }
                    }

                    // 把本轮所有工具结果追加回上下文，供下一轮 LLM 观察结果后继续决策
                    for (AgentMessage result : toolResults) {
                        emit.accept(AgentEvent.message(AgentEvent.Type.MESSAGE_START, result));
                        emit.accept(AgentEvent.message(AgentEvent.Type.MESSAGE_END, result));
                        contextMessages.add(result);
                        newMessages.add(result);
                    }
                    hasMoreToolCalls = !toolResults.isEmpty();
                }

                emit.accept(AgentEvent.simple(AgentEvent.Type.TURN_END));

                // 每步 Model Turn 结束都检查一次 steering 队列：用户中途插话会立刻触发下一轮内层循环
                pendingMessages.addAll(config.getPollSteering().get());
            }

            // 内层循环收工后，才检查外层 follow-up 队列；有排队任务则继续跑下一轮
            List<AgentMessage> followUps = config.getPollFollowUp().get();
            if (!followUps.isEmpty()) {
                pendingMessages.addAll(followUps);
                continue;
            }
            break;
        }

        emit.accept(AgentEvent.simple(AgentEvent.Type.AGENT_END));
        return newMessages;
    }

    /** 构造统一 LlmRequest 并发起一次流式调用，调用前先过 transformContext 钩子。 */
    private AgentMessage streamAssistantResponse(
            List<AgentMessage> contextMessages,
            Config config,
            CancelToken cancelToken,
            Consumer<AgentEvent> emit
    ) {
        // 对应 Pi 原版 agent-loop.ts:297：每次发给大模型前先经过上层上下文治理钩子
        List<AgentMessage> llmMessages = config.getTransformContext().transform(contextMessages, cancelToken);
        if (llmMessages == null) {
            llmMessages = contextMessages;
        }

        LlmClient.LlmRequest req = new LlmClient.LlmRequest(
                config.getModel(),
                config.getSystemPrompt(),
                new ArrayList<AgentMessage>(llmMessages),
                toolRegistry.specs(),
                config.getMaxTokensPerCall(),
                false
        );

        emit.accept(AgentEvent.simple(AgentEvent.Type.MESSAGE_START));
        AgentMessage response = llmClient.stream(
                req,
                delta -> emit.accept(AgentEvent.delta(delta)),
                reasoning -> emit.accept(AgentEvent.reasoningDelta(reasoning)),
                cancelToken);
        emit.accept(AgentEvent.message(AgentEvent.Type.MESSAGE_END, response));
        return response;
    }

    /** 对工具名与按键排序后的参数 JSON 生成规范签名，用于死循环重复检测。 */
    private String toolSignature(AgentMessage.ToolCall tc) {
        try {
            Map<String, Object> sorted = tc.getArguments() == null
                    ? Collections.<String, Object>emptyMap()
                    : new TreeMap<String, Object>(tc.getArguments());
            return tc.getName() + ":" + JSON.toJSONString(sorted);
        } catch (Exception e) {
            return tc.getName() + ":" + String.valueOf(tc.getArguments());
        }
    }
}
