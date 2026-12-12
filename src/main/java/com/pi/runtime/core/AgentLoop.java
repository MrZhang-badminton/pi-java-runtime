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

        /**
         * 构造主循环配置。
         *
         * @param model                 模型标识
         * @param systemPrompt          系统提示词
         * @param maxSteps              单次 run 最大 LLM 步数上限
         * @param maxTokensPerCall      单次 LLM 最大输出 token
         * @param maxIdenticalToolCalls 相同工具+参数连续重复拦截阈值
         * @param pollSteering          拉取中途插话消息的函数
         * @param pollFollowUp          拉取排队续跑消息的函数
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
            this.model = model;
            this.systemPrompt = systemPrompt;
            this.maxSteps = maxSteps;
            this.maxTokensPerCall = maxTokensPerCall;
            this.maxIdenticalToolCalls = maxIdenticalToolCalls;
            this.pollSteering = pollSteering == null ? Collections::emptyList : pollSteering;
            this.pollFollowUp = pollFollowUp == null ? Collections::emptyList : pollFollowUp;
        }

        /** 创建默认配置（20 步上限、4096 maxTokens、相同调用 3 次熔断、无插话队列）。 */
        public static Config defaults(String model, String systemPrompt) {
            return new Config(
                    model,
                    systemPrompt,
                    DEFAULT_MAX_STEPS,
                    DEFAULT_MAX_TOKENS_PER_CALL,
                    DEFAULT_MAX_IDENTICAL_TOOL_CALLS,
                    Collections::emptyList,
                    Collections::emptyList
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

    /** run() 与 runContinue() 共享的双层核心循环实现。 */
    private List<AgentMessage> executeLoop(
            List<AgentMessage> contextMessages,
            List<AgentMessage> newMessages,
            Config config,
            CancelToken cancelToken,
            Consumer<AgentEvent> emit
    ) {

        boolean firstTurn = true;
        int steps = 0;
        Map<String, Integer> toolCallCounts = new HashMap<String, Integer>(16);
        List<AgentMessage> pendingMessages = new ArrayList<AgentMessage>(config.getPollSteering().get());

        // 外层循环：处理 follow-up 排队消息；只有内层循环准备收工时，才检查外层队列。
        while (true) {
            boolean hasMoreToolCalls = true;

            // 内层循环：驱动 "调 LLM → 执行工具 → 回填观察 → 下一轮"，同时每轮优先响应 steering 中途插话。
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

                // 模型报错或被用户中途打断：直接结束本次运行，由外层决定是否重试或压缩
                if (assistantMsg.getStopReason() == AgentMessage.StopReason.ERROR
                        || assistantMsg.getStopReason() == AgentMessage.StopReason.ABORTED) {
                    emit.accept(AgentEvent.simple(AgentEvent.Type.TURN_END));
                    emit.accept(AgentEvent.simple(AgentEvent.Type.AGENT_END));
                    return newMessages;
                }

                // 检查模型是否发起了工具调用；若无 toolCalls，本轮内层循环结束
                List<AgentMessage.ToolCall> toolCalls = assistantMsg.getToolCalls();
                hasMoreToolCalls = false;

                if (!toolCalls.isEmpty()) {
                    List<AgentMessage> toolResults = new ArrayList<AgentMessage>(toolCalls.size());
                    if (assistantMsg.getStopReason() == AgentMessage.StopReason.LENGTH) {
                        // 【截断保护】输出因达到 max_tokens 被截断时，工具参数可能不完整，绝不执行，直接回灌错误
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
                            String sig = toolSignature(tc);
                            Integer prev = toolCallCounts.get(sig);
                            int count = (prev == null ? 0 : prev.intValue()) + 1;
                            toolCallCounts.put(sig, Integer.valueOf(count));

                            emit.accept(AgentEvent.tool(
                                    AgentEvent.Type.TOOL_EXECUTION_START, tc.getId(), tc.getName(), sig));
                            AgentMessage result;
                            if (count >= config.getMaxIdenticalToolCalls()) {
                                result = AgentMessage.toolResult(
                                        tc.getId(),
                                        tc.getName(),
                                        "ERROR: Loop guard triggered — identical call '" + tc.getName()
                                                + "' repeated " + count
                                                + " times. Try a different approach or summarize blockers.",
                                        true);
                            } else {
                                result = toolRegistry.executeSafely(tc, cancelToken);
                            }
                            emit.accept(AgentEvent.tool(
                                    AgentEvent.Type.TOOL_EXECUTION_END, tc.getId(), tc.getName(), result.getText()));
                            toolResults.add(result);
                        }
                    }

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

    /** 构造统一 LlmRequest 并发起一次流式调用，实时发射 MESSAGE_START / MESSAGE_UPDATE / MESSAGE_END。 */
    private AgentMessage streamAssistantResponse(
            List<AgentMessage> contextMessages,
            Config config,
            CancelToken cancelToken,
            Consumer<AgentEvent> emit
    ) {
        LlmClient.LlmRequest req = new LlmClient.LlmRequest(
                config.getModel(),
                config.getSystemPrompt(),
                new ArrayList<AgentMessage>(contextMessages),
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
