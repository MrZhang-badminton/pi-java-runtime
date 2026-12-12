package com.pi.runtime.tool;

import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具注册中心与安全执行器（对应 Pi 原版工具调度封装）。
 *
 * 【学习重点】
 * 工具不存在、JSON 参数残缺、参数校验失败或执行期抛异常，都不会让 Agent 进程崩溃，
 * 而是统一转成可读的 ERROR TOOL_RESULT 回灌给模型，让模型在下一轮自动纠偏重试。
 *
 * @author pi-java-runtime
 */
public class ToolRegistry {

    private static final String KEY_PARSE_ERROR = "_parseError";

    private final Map<String, AgentTool> tools = new LinkedHashMap<String, AgentTool>(8);

    /**
     * 注册一个工具实例（按工具名覆盖）。
     *
     * @param tool 工具实例
     */
    public void register(AgentTool tool) {
        tools.put(tool.name(), tool);
    }

    /**
     * 按工具名获取已注册工具。
     *
     * @param name 工具名
     * @return 工具实例（未注册返回 null）
     */
    public AgentTool get(String name) {
        return tools.get(name);
    }

    /**
     * 导出所有已注册工具的 Schema 列表，用于拼装大模型请求。
     *
     * @return ToolSpec 列表
     */
    public List<LlmClient.ToolSpec> specs() {
        List<LlmClient.ToolSpec> list = new ArrayList<LlmClient.ToolSpec>(tools.size());
        for (AgentTool tool : tools.values()) {
            list.add(tool.toSpec());
        }
        return list;
    }

    /**
     * 安全执行单次工具调用，将所有可预期错误统一包装为 {@link AgentMessage.Role#TOOL_RESULT}。
     *
     * @param call        模型发起的工具调用请求
     * @param cancelToken 协作式取消令牌
     * @return 工具执行结果消息
     */
    public AgentMessage executeSafely(AgentMessage.ToolCall call, CancelToken cancelToken) {
        if (cancelToken != null && cancelToken.isCancelled()) {
            return AgentMessage.toolResult(
                    call.getId(), call.getName(), "ERROR: Tool execution cancelled by user.", true);
        }

        AgentTool tool = tools.get(call.getName());
        if (tool == null) {
            return AgentMessage.toolResult(
                    call.getId(),
                    call.getName(),
                    "ERROR: Unknown tool '" + call.getName() + "'. Available tools: " + tools.keySet(),
                    true);
        }

        Map<String, Object> args = call.getArguments() == null
                ? Collections.<String, Object>emptyMap()
                : call.getArguments();
        // 如果 SSE 流解析工具参数 JSON 失败，直接提示模型修复 JSON 格式并重试
        if (args.containsKey(KEY_PARSE_ERROR)) {
            return AgentMessage.toolResult(
                    call.getId(),
                    call.getName(),
                    "ERROR: Invalid JSON arguments (" + args.get(KEY_PARSE_ERROR)
                            + "). Please fix the JSON format and retry.",
                    true);
        }

        // 执行前参数校验：缺失必填参数或类型不对时直接回灌可读错误
        String validationError = tool.validate(args);
        if (validationError != null) {
            return AgentMessage.toolResult(
                    call.getId(),
                    call.getName(),
                    "ERROR: Invalid parameters for tool '" + call.getName()
                            + "': " + validationError + ". Please correct and retry.",
                    true);
        }

        try {
            String output = tool.execute(args, cancelToken);
            return AgentMessage.toolResult(call.getId(), call.getName(), output, false);
        } catch (Exception e) {
            return AgentMessage.toolResult(
                    call.getId(),
                    call.getName(),
                    "ERROR: Tool '" + call.getName() + "' failed: " + e.getMessage(),
                    true);
        }
    }
}
