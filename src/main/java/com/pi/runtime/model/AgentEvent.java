package com.pi.runtime.model;

/**
 * AgentLoop 向外发射的标准事件模型（对应 Pi 原版 AgentEvent）。
 *
 * 【设计要点】
 * 内核循环只负责发射标准事件，不直接打印控制台、不直接写磁盘，
 * 从而与 CLI、TUI、Web SSE 推送以及会话持久化彻底解耦。
 *
 * @author pi-java-runtime
 */
public final class AgentEvent {

    /** 事件类型枚举 */
    public enum Type {
        /** 一次 Agent.prompt() 整体开始 */
        AGENT_START,
        /** 单轮 LLM 交互开始 */
        TURN_START,
        /** 一条消息（用户输入 / 助手流式回复 / 工具结果）开始 */
        MESSAGE_START,
        /** 助手流式思考/推理过程增量更新（DeepSeek reasoning_content / Claude thinking） */
        REASONING_UPDATE,
        /** 助手流式文本增量更新 */
        MESSAGE_UPDATE,
        /** 一条消息完整结束（外层订阅者通常在此落盘） */
        MESSAGE_END,
        /** 单个工具开始执行 */
        TOOL_EXECUTION_START,
        /** 单个工具执行结束 */
        TOOL_EXECUTION_END,
        /** 单轮 LLM + 工具交互结束 */
        TURN_END,
        /** 一次 Agent.prompt() 整体结束 */
        AGENT_END,
        /** 上下文压缩完成 */
        COMPACTION_DONE
    }

    private final Type type;
    private final AgentMessage message;
    private final String textDelta;
    private final String toolCallId;
    private final String toolName;
    private final String detail;

    /**
     * 构造事件对象。
     *
     * @param type       事件类型
     * @param message    关联的完整消息（可为 null）
     * @param textDelta  流式文本增量（仅 MESSAGE_UPDATE 有值）
     * @param toolCallId 工具调用 ID（工具事件有值）
     * @param toolName   工具名称（工具事件有值）
     * @param detail     补充详情或摘要文本
     */
    public AgentEvent(
            Type type,
            AgentMessage message,
            String textDelta,
            String toolCallId,
            String toolName,
            String detail
    ) {
        this.type = type;
        this.message = message;
        this.textDelta = textDelta;
        this.toolCallId = toolCallId;
        this.toolName = toolName;
        this.detail = detail;
    }

    public Type getType() {
        return type;
    }

    public AgentMessage getMessage() {
        return message;
    }

    public String getTextDelta() {
        return textDelta;
    }

    public String getToolCallId() {
        return toolCallId;
    }

    public String getToolName() {
        return toolName;
    }

    public String getDetail() {
        return detail;
    }

    /** 构造无附加负载的生命周期事件（如 AGENT_START / TURN_START）。 */
    public static AgentEvent simple(Type type) {
        return new AgentEvent(type, null, null, null, null, null);
    }

    /** 构造携带完整消息对象的事件（如 MESSAGE_START / MESSAGE_END）。 */
    public static AgentEvent message(Type type, AgentMessage message) {
        return new AgentEvent(type, message, null, null, null, null);
    }

    /** 构造流式文本增量事件（MESSAGE_UPDATE）。 */
    public static AgentEvent delta(String textDelta) {
        return new AgentEvent(Type.MESSAGE_UPDATE, null, textDelta, null, null, null);
    }

    /** 构造流式思考/推理增量事件（REASONING_UPDATE）。 */
    public static AgentEvent reasoningDelta(String reasoningDelta) {
        return new AgentEvent(Type.REASONING_UPDATE, null, reasoningDelta, null, null, null);
    }

    /** 构造工具启停事件（TOOL_EXECUTION_START / TOOL_EXECUTION_END）。 */
    public static AgentEvent tool(Type type, String toolCallId, String toolName, String detail) {
        return new AgentEvent(type, null, null, toolCallId, toolName, detail);
    }

    /** 构造携带提示信息的通用事件（如 COMPACTION_DONE）。 */
    public static AgentEvent info(Type type, String detail) {
        return new AgentEvent(type, null, null, null, null, detail);
    }
}
