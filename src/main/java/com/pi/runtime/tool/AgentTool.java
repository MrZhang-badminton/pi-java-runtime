package com.pi.runtime.tool;

import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.CancelToken;

import java.util.Map;

/**
 * Coding Agent 工具接口契约（对应 Pi 原版 AgentTool）。
 *
 * @author pi-java-runtime
 */
public interface AgentTool {

    /**
     * 工具唯一名称（与大模型 function calling 名称一致）。
     *
     * @return 工具名
     */
    String name();

    /**
     * 工具用途描述（作为 Prompt 传给大模型，指导模型何时使用）。
     *
     * @return 描述文本
     */
    String description();

    /**
     * JSON Schema 格式的参数定义。
     *
     * @return 参数 Schema Map
     */
    Map<String, Object> parametersSchema();

    /**
     * 执行前参数校验：校验通过返回 null；失败则返回可读错误提示，
     * 由 {@link ToolRegistry} 包装为 TOOL_RESULT 回灌给模型自纠错。
     *
     * @param args 模型传入的参数 Map
     * @return 校验失败提示，通过返回 null
     */
    default String validate(Map<String, Object> args) {
        return null;
    }

    /**
     * 执行具体工具逻辑。
     *
     * @param args        已通过校验的参数 Map
     * @param cancelToken 协作式取消令牌（耗时操作如子进程应监听取消）
     * @return 返回给大模型的文本观察结果
     * @throws Exception 执行失败时抛出，由 ToolRegistry 捕获并转为可读错误回灌
     */
    String execute(Map<String, Object> args, CancelToken cancelToken) throws Exception;

    /**
     * 转换为发送给大模型的 {@link LlmClient.ToolSpec} 描述对象。
     *
     * @return ToolSpec
     */
    default LlmClient.ToolSpec toSpec() {
        return new LlmClient.ToolSpec(name(), description(), parametersSchema());
    }
}
