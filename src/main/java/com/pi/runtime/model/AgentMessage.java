package com.pi.runtime.model;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Unified message model mirroring Pi's AgentMessage (user / assistant / toolResult / compactionSummary).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class AgentMessage {

    public enum Role {
        USER,
        ASSISTANT,
        TOOL_RESULT,
        COMPACTION_SUMMARY
    }

    public enum StopReason {
        STOP,
        TOOL_USE,
        LENGTH,
        ABORTED,
        ERROR
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ToolCall(String id, String name, Map<String, Object> arguments) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Usage(int inputTokens, int outputTokens, int cacheReadTokens, int cacheWriteTokens, int totalTokens) {
        public int effectiveTotal() {
            return totalTokens > 0 ? totalTokens : inputTokens + outputTokens + cacheReadTokens + cacheWriteTokens;
        }
    }

    private Role role;
    private String text;
    private List<ToolCall> toolCalls;
    private String toolCallId;
    private String toolName;
    private boolean isError;
    private StopReason stopReason;
    private String errorMessage;
    private Usage usage;
    private long timestamp;

    public AgentMessage() {
        this.timestamp = System.currentTimeMillis();
    }

    public static AgentMessage user(String text) {
        AgentMessage m = new AgentMessage();
        m.role = Role.USER;
        m.text = text;
        return m;
    }

    public static AgentMessage assistant(String text, List<ToolCall> toolCalls, StopReason stopReason, Usage usage) {
        AgentMessage m = new AgentMessage();
        m.role = Role.ASSISTANT;
        m.text = text == null ? "" : text;
        m.toolCalls = toolCalls == null ? new ArrayList<>() : new ArrayList<>(toolCalls);
        m.stopReason = stopReason == null ? StopReason.STOP : stopReason;
        m.usage = usage;
        return m;
    }

    public static AgentMessage assistantError(StopReason reason, String errorMessage) {
        AgentMessage m = new AgentMessage();
        m.role = Role.ASSISTANT;
        m.text = "";
        m.toolCalls = new ArrayList<>();
        m.stopReason = reason;
        m.errorMessage = errorMessage;
        return m;
    }

    public static AgentMessage toolResult(String toolCallId, String toolName, String output, boolean isError) {
        AgentMessage m = new AgentMessage();
        m.role = Role.TOOL_RESULT;
        m.toolCallId = toolCallId;
        m.toolName = toolName;
        m.text = output == null ? "" : output;
        m.isError = isError;
        return m;
    }

    public static AgentMessage compactionSummary(String summary) {
        AgentMessage m = new AgentMessage();
        m.role = Role.COMPACTION_SUMMARY;
        m.text = summary;
        return m;
    }

    public Role getRole() { return role; }
    public void setRole(Role role) { this.role = role; }
    public String getText() { return text; }
    public void setText(String text) { this.text = text; }
    public List<ToolCall> getToolCalls() { return toolCalls == null ? List.of() : toolCalls; }
    public void setToolCalls(List<ToolCall> toolCalls) { this.toolCalls = toolCalls; }
    public String getToolCallId() { return toolCallId; }
    public void setToolCallId(String toolCallId) { this.toolCallId = toolCallId; }
    public String getToolName() { return toolName; }
    public void setToolName(String toolName) { this.toolName = toolName; }
    public boolean isError() { return isError; }
    public void setError(boolean error) { isError = error; }
    public StopReason getStopReason() { return stopReason; }
    public void setStopReason(StopReason stopReason) { this.stopReason = stopReason; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public Usage getUsage() { return usage; }
    public void setUsage(Usage usage) { this.usage = usage; }
    public long getTimestamp() { return timestamp; }
    public void setTimestamp(long timestamp) { this.timestamp = timestamp; }
}
