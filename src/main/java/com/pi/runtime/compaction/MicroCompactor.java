package com.pi.runtime.compaction;

import com.pi.runtime.model.AgentMessage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 第一层上下文治理：零成本 Micro-Compact（Observation Masking，参考 Claude Code microCompact.ts）。
 *
 * 【学习重点：为什么先做 Micro-Compact 再做全量摘要？】
 * 1. 零 LLM 调用成本、毫秒级完成：不发网络请求、不阻塞用户；
 * 2. 精准清理最大头：Coding Agent 上下文里 70%~80% 的 Token 来自早期工具输出（大文件内容、bash 日志、grep 列表）；
 * 3. 同文件重复读去重：如果模型先后读了 3 次同一个文件，前 2 次的旧输出直接折叠，避免陈旧快照干扰模型；
 * 4. 非破坏性视图裁剪：只返回用于本次发往 LLM 的新消息列表，绝不修改原始 AgentMessage 与磁盘 session.jsonl。
 *
 * @author pi-java-runtime
 */
public final class MicroCompactor {

    /** 默认保留最近几条 TOOL_RESULT 原文不做折叠 */
    private static final int DEFAULT_KEEP_RECENT_TOOL_RESULTS = 3;
    /** 仅当旧工具输出长度达到该阈值（字符数）时才值得折叠 */
    private static final int DEFAULT_MIN_CHARS_TO_CLEAR = 500;
    /** 允许被 Micro-Compact 清理输出的工具白名单（对应 Claude Code COMPACTABLE_TOOLS） */
    private static final Set<String> COMPACTABLE_TOOLS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(
                    "read_file", "run_bash", "grep_search", "list_dir", "edit_file", "write_file")));

    private MicroCompactor() {
    }

    /** Micro-Compact 策略配置。 */
    public static final class Settings {
        private final boolean enabled;
        private final int keepRecentToolResults;
        private final int minCharsToClear;

        public Settings(boolean enabled, int keepRecentToolResults, int minCharsToClear) {
            this.enabled = enabled;
            this.keepRecentToolResults = Math.max(0, keepRecentToolResults);
            this.minCharsToClear = Math.max(0, minCharsToClear);
        }

        /** 默认配置：开启微裁剪，保留最近 3 条工具结果原文，仅折叠 >= 500 字符的旧输出。 */
        public static Settings defaults() {
            return new Settings(true, DEFAULT_KEEP_RECENT_TOOL_RESULTS, DEFAULT_MIN_CHARS_TO_CLEAR);
        }

        public boolean isEnabled() {
            return enabled;
        }

        public int getKeepRecentToolResults() {
            return keepRecentToolResults;
        }

        public int getMinCharsToClear() {
            return minCharsToClear;
        }
    }

    /** Micro-Compact 执行结果。 */
    public static final class Result {
        private final List<AgentMessage> messages;
        private final int clearedCount;
        private final int estimatedTokensFreed;

        public Result(List<AgentMessage> messages, int clearedCount, int estimatedTokensFreed) {
            this.messages = messages;
            this.clearedCount = clearedCount;
            this.estimatedTokensFreed = estimatedTokensFreed;
        }

        public List<AgentMessage> getMessages() {
            return messages;
        }

        public int getClearedCount() {
            return clearedCount;
        }

        public int getEstimatedTokensFreed() {
            return estimatedTokensFreed;
        }
    }

    /**
     * 对消息列表执行非破坏性 Micro-Compact：返回用于本次发往 LLM 的新列表，不修改入参消息对象。
     *
     * @param messages 原始上下文消息列表
     * @param settings 微裁剪配置
     * @return 微裁剪结果（含新消息列表、清理条数与估算释放 Token 数）
     */
    public static Result compact(List<AgentMessage> messages, Settings settings) {
        if (messages == null || messages.isEmpty() || settings == null || !settings.isEnabled()) {
            return new Result(messages == null ? Collections.<AgentMessage>emptyList() : messages, 0, 0);
        }

        // 1. 扫描所有 ASSISTANT 的 toolCalls，建立 toolCallId -> 文件路径 映射（用于识别重复 read_file）
        Map<String, String> readPathByCallId = new HashMap<String, String>(16);
        for (AgentMessage msg : messages) {
            if (msg.getRole() != AgentMessage.Role.ASSISTANT) {
                continue;
            }
            for (AgentMessage.ToolCall tc : msg.getToolCalls()) {
                if ("read_file".equals(tc.getName()) && tc.getArguments() != null) {
                    Object pathObj = tc.getArguments().get("path");
                    if (pathObj instanceof String && !((String) pathObj).trim().isEmpty()) {
                        readPathByCallId.put(tc.getId(), ((String) pathObj).trim());
                    }
                }
            }
        }

        // 2. 收集所有 TOOL_RESULT 的下标，并记录每个文件路径最后一次 read_file 的下标
        List<Integer> toolResultIndices = new ArrayList<Integer>();
        Map<String, Integer> latestReadIndexByPath = new HashMap<String, Integer>(16);
        for (int i = 0; i < messages.size(); i++) {
            AgentMessage msg = messages.get(i);
            if (msg.getRole() == AgentMessage.Role.TOOL_RESULT) {
                toolResultIndices.add(Integer.valueOf(i));
                String readPath = readPathByCallId.get(msg.getToolCallId());
                if (readPath != null && !msg.isError()) {
                    latestReadIndexByPath.put(readPath, Integer.valueOf(i));
                }
            }
        }

        if (toolResultIndices.isEmpty()) {
            return new Result(messages, 0, 0);
        }

        // 计算需要保护原文的最近 N 条 TOOL_RESULT 起始下标边界
        int keepStartPos = Math.max(0, toolResultIndices.size() - settings.getKeepRecentToolResults());
        int protectedMinIndex = keepStartPos < toolResultIndices.size()
                ? toolResultIndices.get(keepStartPos).intValue()
                : Integer.MAX_VALUE;

        // 3. 构造新消息列表，对命中规则的旧 TOOL_RESULT 替换为紧凑占位符
        List<AgentMessage> result = new ArrayList<AgentMessage>(messages.size());
        int clearedCount = 0;
        int tokensFreed = 0;

        for (int i = 0; i < messages.size(); i++) {
            AgentMessage msg = messages.get(i);
            if (msg.getRole() != AgentMessage.Role.TOOL_RESULT || msg.isError()) {
                result.add(msg);
                continue;
            }

            String toolName = msg.getToolName() == null ? "" : msg.getToolName();
            String text = msg.getText() == null ? "" : msg.getText();
            String readPath = readPathByCallId.get(msg.getToolCallId());
            Integer latestIdx = readPath != null ? latestReadIndexByPath.get(readPath) : null;

            // 规则 A：同一路径在后面又被 read_file 读过，早期的旧版本输出直接折叠去重
            boolean supersededRead = (latestIdx != null && i < latestIdx.intValue()
                    && text.length() >= settings.getMinCharsToClear());
            // 规则 B：在保护窗口之外、属于可清理工具且体积达到阈值的陈旧工具输出
            boolean oldLargeResult = (i < protectedMinIndex
                    && COMPACTABLE_TOOLS.contains(toolName)
                    && text.length() >= settings.getMinCharsToClear());

            if (supersededRead || oldLargeResult) {
                String placeholder = supersededRead
                        ? "[Old read_file result cleared: '" + readPath + "' (" + text.length()
                        + " chars, superseded by a newer read)]"
                        : "[Old tool result cleared: " + toolName + " (" + text.length() + " chars)]";
                AgentMessage masked = AgentMessage.toolResult(msg.getToolCallId(), toolName, placeholder, false);
                int beforeTokens = ContextCompactor.estimateTokens(msg);
                int afterTokens = ContextCompactor.estimateTokens(masked);
                if (beforeTokens > afterTokens) {
                    tokensFreed += (beforeTokens - afterTokens);
                }
                clearedCount++;
                result.add(masked);
            } else {
                result.add(msg);
            }
        }

        return new Result(result, clearedCount, tokensFreed);
    }
}
