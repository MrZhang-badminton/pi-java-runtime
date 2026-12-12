package com.pi.runtime.model;

/**
 * Standard event stream emitted by AgentLoop (mirrors Pi's AgentEvent).
 * Decouples core loop from CLI/TUI rendering, persistence, and telemetry.
 */
public record AgentEvent(
        Type type,
        AgentMessage message,
        String textDelta,
        String toolCallId,
        String toolName,
        String detail
) {
    public enum Type {
        AGENT_START,
        TURN_START,
        MESSAGE_START,
        MESSAGE_UPDATE,
        MESSAGE_END,
        TOOL_EXECUTION_START,
        TOOL_EXECUTION_END,
        TURN_END,
        AGENT_END,
        COMPACTION_DONE
    }

    public static AgentEvent simple(Type type) {
        return new AgentEvent(type, null, null, null, null, null);
    }

    public static AgentEvent message(Type type, AgentMessage message) {
        return new AgentEvent(type, message, null, null, null, null);
    }

    public static AgentEvent delta(String textDelta) {
        return new AgentEvent(Type.MESSAGE_UPDATE, null, textDelta, null, null, null);
    }

    public static AgentEvent tool(Type type, String toolCallId, String toolName, String detail) {
        return new AgentEvent(type, null, null, toolCallId, toolName, detail);
    }

    public static AgentEvent info(Type type, String detail) {
        return new AgentEvent(type, null, null, null, null, detail);
    }
}
