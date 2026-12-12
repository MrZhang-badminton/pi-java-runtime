package com.pi.runtime.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentEvent;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import com.pi.runtime.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Agent 执行主循环内核（对应 Pi 的 packages/agent/src/agent-loop.ts）。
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
 */
public class AgentLoop {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record Config(
            String model,
            String systemPrompt,
            int maxSteps,
            int maxTokensPerCall,
            int maxIdenticalToolCalls,
            Supplier<List<AgentMessage>> pollSteering,
            Supplier<List<AgentMessage>> pollFollowUp
    ) {
        public static Config defaults(String model, String systemPrompt) {
            return new Config(model, systemPrompt, 20, 4096, 3, List::of, List::of);
        }
    }

    private final LlmClient llmClient;
    private final ToolRegistry toolRegistry;

    public AgentLoop(LlmClient llmClient, ToolRegistry toolRegistry) {
        this.llmClient = llmClient;
        this.toolRegistry = toolRegistry;
    }

    public List<AgentMessage> run(
            List<AgentMessage> contextMessages,
            List<AgentMessage> promptMessages,
            Config config,
            CancelToken cancelToken,
            Consumer<AgentEvent> emit
    ) {
        List<AgentMessage> newMessages = new ArrayList<>();
        emit.accept(AgentEvent.simple(AgentEvent.Type.AGENT_START));
        emit.accept(AgentEvent.simple(AgentEvent.Type.TURN_START));

        for (AgentMessage prompt : promptMessages) {
            emit.accept(AgentEvent.message(AgentEvent.Type.MESSAGE_START, prompt));
            emit.accept(AgentEvent.message(AgentEvent.Type.MESSAGE_END, prompt));
            contextMessages.add(prompt);
            newMessages.add(prompt);
        }

        boolean firstTurn = true;
        int steps = 0;
        Map<String, Integer> toolCallCounts = new HashMap<>();
        List<AgentMessage> pendingMessages = new ArrayList<>(config.pollSteering().get());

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
                if (steps >= config.maxSteps()) {
                    AgentMessage limitMsg = AgentMessage.assistant(
                            "[Loop Guard] Reached maxSteps (" + config.maxSteps() + "). Stopping safely.",
                            List.of(),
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
                    List<AgentMessage> toolResults = new ArrayList<>();
                    if (assistantMsg.getStopReason() == AgentMessage.StopReason.LENGTH) {
                        // 【截断保护】输出因达到 max_tokens 被截断时，工具参数可能不完整，绝不执行，直接回灌错误
                        for (AgentMessage.ToolCall tc : toolCalls) {
                            AgentMessage errResult = AgentMessage.toolResult(
                                    tc.id(),
                                    tc.name(),
                                    "ERROR: Model output was truncated (stopReason=length). Tool call skipped to avoid partial arguments.",
                                    true);
                            toolResults.add(errResult);
                        }
                    } else {
                        for (AgentMessage.ToolCall tc : toolCalls) {
                            if (cancelToken != null && cancelToken.isCancelled()) {
                                break;
                            }
                            String sig = toolSignature(tc);
                            int count = toolCallCounts.merge(sig, 1, Integer::sum);

                            emit.accept(AgentEvent.tool(AgentEvent.Type.TOOL_EXECUTION_START, tc.id(), tc.name(), sig));
                            AgentMessage result;
                            if (count >= config.maxIdenticalToolCalls()) {
                                result = AgentMessage.toolResult(
                                        tc.id(),
                                        tc.name(),
                                        "ERROR: Loop guard triggered — identical call '" + tc.name()
                                                + "' repeated " + count + " times. Try a different approach or summarize blockers.",
                                        true);
                            } else {
                                result = toolRegistry.executeSafely(tc, cancelToken);
                            }
                            emit.accept(AgentEvent.tool(AgentEvent.Type.TOOL_EXECUTION_END, tc.id(), tc.name(), result.getText()));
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
                pendingMessages.addAll(config.pollSteering().get());
            }

            // 内层循环收工后，才检查外层 follow-up 队列；有排队任务则继续跑下一轮
            List<AgentMessage> followUps = config.pollFollowUp().get();
            if (!followUps.isEmpty()) {
                pendingMessages.addAll(followUps);
                continue;
            }
            break;
        }

        emit.accept(AgentEvent.simple(AgentEvent.Type.AGENT_END));
        return newMessages;
    }

    private AgentMessage streamAssistantResponse(
            List<AgentMessage> contextMessages,
            Config config,
            CancelToken cancelToken,
            Consumer<AgentEvent> emit
    ) {
        LlmClient.LlmRequest req = new LlmClient.LlmRequest(
                config.model(),
                config.systemPrompt(),
                List.copyOf(contextMessages),
                toolRegistry.specs(),
                config.maxTokensPerCall(),
                false
        );

        emit.accept(AgentEvent.simple(AgentEvent.Type.MESSAGE_START));
        AgentMessage response = llmClient.stream(req, delta -> emit.accept(AgentEvent.delta(delta)), cancelToken);
        emit.accept(AgentEvent.message(AgentEvent.Type.MESSAGE_END, response));
        return response;
    }

    private String toolSignature(AgentMessage.ToolCall tc) {
        try {
            Map<String, Object> sorted = tc.arguments() == null ? Map.of() : new TreeMap<>(tc.arguments());
            return tc.name() + ":" + MAPPER.writeValueAsString(sorted);
        } catch (Exception e) {
            return tc.name() + ":" + String.valueOf(tc.arguments());
        }
    }
}
