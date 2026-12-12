package com.pi.runtime.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 协议无关的统一对话消息模型（对应 Pi 原版 AgentMessage）。
 *
 * 【设计要点】
 * 内部会话历史、压缩引擎与树形存储统一只认这一种消息格式，
 * 仅在真正发 HTTP 请求时由各厂商 ProviderAdapter 翻译成 OpenAI / Anthropic / Gemini 报文，
 * 因此支持在同一段对话里随时无缝切换不同厂商模型。
 *
 * @author pi-java-runtime
 */
public class AgentMessage {

    /** 消息角色枚举 */
    public enum Role {
        /** 用户输入消息 */
        USER,
        /** 大模型助手回复（可能附带 toolCalls） */
        ASSISTANT,
        /** 本地工具执行结果回灌 */
        TOOL_RESULT,
        /** 上下文压缩生成的历史摘要检查点 */
        COMPACTION_SUMMARY
    }

    /** 助手回复结束原因枚举 */
    public enum StopReason {
        /** 正常说完停止 */
        STOP,
        /** 模型发起了工具调用，等待工具结果 */
        TOOL_USE,
        /** 触达 max_tokens 被截断（AgentLoop 会触发截断保护，拒绝执行残缺工具调用） */
        LENGTH,
        /** 被用户 CancelToken 主动打断 */
        ABORTED,
        /** 调用上游接口或解析时发生错误 */
        ERROR
    }

    /**
     * 助手消息中携带的单个工具调用请求。
     * 提供无参构造与标准 getter/setter，保证 Fastjson2 序列化/反序列化完全兼容。
     */
    public static class ToolCall {
        private String id;
        private String name;
        private Map<String, Object> arguments;

        public ToolCall() {
        }

        public ToolCall(String id, String name, Map<String, Object> arguments) {
            this.id = id;
            this.name = name;
            this.arguments = arguments;
        }

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public Map<String, Object> getArguments() {
            return arguments;
        }

        public void setArguments(Map<String, Object> arguments) {
            this.arguments = arguments;
        }
    }

    /**
     * 单次大模型调用的 Token 消耗统计（供 ContextCompactor 做真实 Token 估算）。
     */
    public static class Usage {
        private int inputTokens;
        private int outputTokens;
        private int cacheReadTokens;
        private int cacheWriteTokens;
        private int totalTokens;

        public Usage() {
        }

        public Usage(int inputTokens, int outputTokens, int cacheReadTokens, int cacheWriteTokens, int totalTokens) {
            this.inputTokens = inputTokens;
            this.outputTokens = outputTokens;
            this.cacheReadTokens = cacheReadTokens;
            this.cacheWriteTokens = cacheWriteTokens;
            this.totalTokens = totalTokens;
        }

        /**
         * 获取有效总 Token 数：优先返回上游直接给出的 totalTokens，否则按分项求和。
         *
         * @return 有效总 Token 数
         */
        public int effectiveTotal() {
            return totalTokens > 0 ? totalTokens : inputTokens + outputTokens + cacheReadTokens + cacheWriteTokens;
        }

        public int getInputTokens() {
            return inputTokens;
        }

        public void setInputTokens(int inputTokens) {
            this.inputTokens = inputTokens;
        }

        public int getOutputTokens() {
            return outputTokens;
        }

        public void setOutputTokens(int outputTokens) {
            this.outputTokens = outputTokens;
        }

        public int getCacheReadTokens() {
            return cacheReadTokens;
        }

        public void setCacheReadTokens(int cacheReadTokens) {
            this.cacheReadTokens = cacheReadTokens;
        }

        public int getCacheWriteTokens() {
            return cacheWriteTokens;
        }

        public void setCacheWriteTokens(int cacheWriteTokens) {
            this.cacheWriteTokens = cacheWriteTokens;
        }

        public int getTotalTokens() {
            return totalTokens;
        }

        public void setTotalTokens(int totalTokens) {
            this.totalTokens = totalTokens;
        }
    }

    private Role role;
    private String text;
    /** 思考/推理过程文本（DeepSeek reasoning_content / Claude thinking / Gemini thought） */
    private String reasoningText;
    private List<ToolCall> toolCalls;
    private String toolCallId;
    private String toolName;
    private boolean error;
    private StopReason stopReason;
    private String errorMessage;
    private Usage usage;
    private long timestamp;

    public AgentMessage() {
        this.timestamp = System.currentTimeMillis();
    }

    /** 构造一条用户输入消息。 */
    public static AgentMessage user(String text) {
        AgentMessage m = new AgentMessage();
        m.role = Role.USER;
        m.text = text;
        return m;
    }

    /** 构造一条助手回复消息（不含思考过程）。 */
    public static AgentMessage assistant(String text, List<ToolCall> toolCalls, StopReason stopReason, Usage usage) {
        return assistant(text, null, toolCalls, stopReason, usage);
    }

    /** 构造一条助手回复消息（可附带思考/推理过程文本）。 */
    public static AgentMessage assistant(
            String text,
            String reasoningText,
            List<ToolCall> toolCalls,
            StopReason stopReason,
            Usage usage
    ) {
        AgentMessage m = new AgentMessage();
        m.role = Role.ASSISTANT;
        m.text = text == null ? "" : text;
        m.reasoningText = (reasoningText == null || reasoningText.isEmpty()) ? null : reasoningText;
        m.toolCalls = toolCalls == null ? new ArrayList<ToolCall>() : new ArrayList<ToolCall>(toolCalls);
        m.stopReason = stopReason == null ? StopReason.STOP : stopReason;
        m.usage = usage;
        return m;
    }

    /** 构造一条表示异常或用户打断的助手消息。 */
    public static AgentMessage assistantError(StopReason reason, String errorMessage) {
        AgentMessage m = new AgentMessage();
        m.role = Role.ASSISTANT;
        m.text = "";
        m.toolCalls = new ArrayList<ToolCall>();
        m.stopReason = reason;
        m.errorMessage = errorMessage;
        return m;
    }

    /** 构造一条工具执行结果消息。 */
    public static AgentMessage toolResult(String toolCallId, String toolName, String output, boolean error) {
        AgentMessage m = new AgentMessage();
        m.role = Role.TOOL_RESULT;
        m.toolCallId = toolCallId;
        m.toolName = toolName;
        m.text = output == null ? "" : output;
        m.error = error;
        return m;
    }

    /** 构造一条上下文压缩摘要消息。 */
    public static AgentMessage compactionSummary(String summary) {
        AgentMessage m = new AgentMessage();
        m.role = Role.COMPACTION_SUMMARY;
        m.text = summary;
        return m;
    }

    public Role getRole() {
        return role;
    }

    public void setRole(Role role) {
        this.role = role;
    }

    public String getText() {
        return text;
    }

    public void setText(String text) {
        this.text = text;
    }

    public String getReasoningText() {
        return reasoningText;
    }

    public void setReasoningText(String reasoningText) {
        this.reasoningText = reasoningText;
    }

    public List<ToolCall> getToolCalls() {
        return toolCalls == null ? Collections.<ToolCall>emptyList() : toolCalls;
    }

    public void setToolCalls(List<ToolCall> toolCalls) {
        this.toolCalls = toolCalls;
    }

    public String getToolCallId() {
        return toolCallId;
    }

    public void setToolCallId(String toolCallId) {
        this.toolCallId = toolCallId;
    }

    public String getToolName() {
        return toolName;
    }

    public void setToolName(String toolName) {
        this.toolName = toolName;
    }

    public boolean isError() {
        return error;
    }

    public void setError(boolean error) {
        this.error = error;
    }

    public StopReason getStopReason() {
        return stopReason;
    }

    public void setStopReason(StopReason stopReason) {
        this.stopReason = stopReason;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }

    public Usage getUsage() {
        return usage;
    }

    public void setUsage(Usage usage) {
        this.usage = usage;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(long timestamp) {
        this.timestamp = timestamp;
    }
}
