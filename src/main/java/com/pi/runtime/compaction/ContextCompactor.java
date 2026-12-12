package com.pi.runtime.compaction;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import com.pi.runtime.session.SessionEntry;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 上下文自动压缩引擎（对应 Pi 的 packages/agent/src/harness/compaction/compaction.ts）。
 *
 * 【学习重点：为什么它比简单的滑动窗口强得多？】
 * 1. 混合 Token 估算：优先用厂商返回的真实 usage.totalTokens，再加上其后新增消息的 chars/4 估算。
 * 2. 安全切点（findCutPoint）：合法切点严格排除 TOOL_RESULT，保证 (assistant toolCall, toolResult)
 *    永不被拦腰拆散（拆散会直接触发模型 API 400 报错）。
 * 3. Split Turn 容错：如果单个超长轮次就超过 keepRecentTokens，会被从中间切开；此时单独用
 *    TURN_PREFIX_PROMPT 总结被切掉的当前轮前半段，拼在总摘要后，避免保留的后半截失去原始诉求。
 * 4. 增量滚动压缩：历史上已压缩过时，直接复用上次的 previousSummary + retainedTail，不重扫远古消息。
 * 5. 代码硬提取文件清单：不赌大模型记得住改过哪些文件，靠代码确定性提取 read_file/write_file 路径并硬拼在摘要末尾。
 * 6. 摘要请求禁用缓存写入（disableCache=true）：一次性总结不写 Prompt Cache，省钱且不污染主会话缓存。
 */
public class ContextCompactor {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public record Settings(boolean enabled, int reserveTokens, int keepRecentTokens) {
        public static Settings defaults() {
            return new Settings(true, 16384, 20000);
        }
    }

    public record CutPoint(int firstKeptIndex, int turnStartIndex, boolean isSplitTurn) {}

    public record Preparation(
            List<AgentMessage> messagesToSummarize,
            List<AgentMessage> turnPrefixMessages,
            List<AgentMessage> retainedTail,
            boolean isSplitTurn,
            int tokensBefore,
            String previousSummary,
            List<String> readFiles,
            List<String> modifiedFiles
    ) {}

    public record CompactResult(
            String summary,
            int tokensBefore,
            List<AgentMessage> retainedTail,
            List<String> readFiles,
            List<String> modifiedFiles
    ) {}

    private static final String SUMMARIZATION_SYSTEM_PROMPT =
            "You are a context summarization assistant. Produce ONLY the structured checkpoint summary. "
                    + "Do NOT continue the conversation.";

    private static final String SUMMARIZATION_PROMPT = """
            Summarize the conversation above into this EXACT structured format:
            ## Goal
            ## Constraints & Preferences
            ## Progress (Done / In Progress / Blocked)
            ## Key Decisions
            ## Next Steps
            ## Critical Context
            Preserve exact file paths, function names, and error messages.""";

    private static final String UPDATE_SUMMARIZATION_PROMPT = """
            Update the existing summary inside <previous-summary> with the NEW conversation messages above.
            Preserve previous decisions/paths, move completed items to Done, and keep the EXACT 6-section format.""";

    private static final String TURN_PREFIX_PROMPT = """
            This is the PREFIX of an oversized turn whose recent suffix is kept intact.
            Summarize concisely so the model understands the retained suffix:
            ## Original Request
            ## Early Progress
            ## Context for Suffix""";

    public static int estimateTokens(AgentMessage msg) {
        int chars = 0;
        if (msg.getText() != null) {
            chars += msg.getText().length();
        }
        for (AgentMessage.ToolCall tc : msg.getToolCalls()) {
            chars += tc.name().length();
            try {
                chars += MAPPER.writeValueAsString(tc.arguments()).length();
            } catch (Exception ignored) {
            }
        }
        return (int) Math.ceil(chars / 4.0);
    }

    /** Mirrors Pi's estimateContextTokens: real provider usage + trailing heuristic. */
    public static int estimateContextTokens(List<AgentMessage> messages) {
        int lastUsageIdx = -1;
        int usageTokens = 0;
        for (int i = messages.size() - 1; i >= 0; i--) {
            AgentMessage m = messages.get(i);
            if (m.getRole() == AgentMessage.Role.ASSISTANT
                    && m.getStopReason() != AgentMessage.StopReason.ABORTED
                    && m.getStopReason() != AgentMessage.StopReason.ERROR
                    && m.getUsage() != null
                    && m.getUsage().effectiveTotal() > 0) {
                lastUsageIdx = i;
                usageTokens = m.getUsage().effectiveTotal();
                break;
            }
        }
        int trailing = 0;
        for (int i = lastUsageIdx + 1; i < messages.size(); i++) {
            trailing += estimateTokens(messages.get(i));
        }
        return usageTokens + trailing;
    }

    public static boolean shouldCompact(int contextTokens, int contextWindow, Settings settings) {
        return settings.enabled() && contextTokens > contextWindow - settings.reserveTokens();
    }

    /**
     * 找合法切点：明确排除 TOOL_RESULT！
     * 原因：切点含义是 "从该下标开始保留"，如果切在 TOOL_RESULT 上，前面对应的 assistant(toolCall) 就被裁掉了，
     * 导致发给模型时出现孤立的 tool 消息而直接 400 报错。
     */
    public static List<Integer> findValidCutPoints(List<AgentMessage> messages) {
        List<Integer> points = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).getRole() != AgentMessage.Role.TOOL_RESULT) {
                points.add(i);
            }
        }
        return points;
    }

    public static CutPoint findCutPoint(List<AgentMessage> messages, int keepRecentTokens) {
        List<Integer> valid = findValidCutPoints(messages);
        if (valid.isEmpty()) {
            return new CutPoint(0, -1, false);
        }

        int accumulated = 0;
        int cutIndex = valid.get(0);
        for (int i = messages.size() - 1; i >= 0; i--) {
            accumulated += estimateTokens(messages.get(i));
            if (accumulated >= keepRecentTokens) {
                for (int c : valid) {
                    if (c >= i) {
                        cutIndex = c;
                        break;
                    }
                }
                break;
            }
        }

        // 判断是否发生了 Split Turn：如果切点不是 USER 消息开头，说明切在了一个超长轮次的中间
        boolean isUserStart = messages.get(cutIndex).getRole() == AgentMessage.Role.USER;
        int turnStart = -1;
        if (!isUserStart) {
            // 往前找这个超长轮次的起点（最近的 USER 消息），[turnStart, cutIndex) 就是待单独压缩的 turnPrefix
            for (int i = cutIndex; i >= 0; i--) {
                if (messages.get(i).getRole() == AgentMessage.Role.USER) {
                    turnStart = i;
                    break;
                }
            }
        }
        return new CutPoint(cutIndex, turnStart, !isUserStart && turnStart != -1);
    }

    public static Preparation prepareCompaction(List<SessionEntry> pathEntries, Settings settings) {
        if (pathEntries.isEmpty() || pathEntries.get(pathEntries.size() - 1).getType() == SessionEntry.Type.COMPACTION) {
            return null;
        }

        int prevCompIdx = -1;
        for (int i = pathEntries.size() - 1; i >= 0; i--) {
            if (pathEntries.get(i).getType() == SessionEntry.Type.COMPACTION) {
                prevCompIdx = i;
                break;
            }
        }

        String previousSummary = null;
        Set<String> readFiles = new LinkedHashSet<>();
        Set<String> modifiedFiles = new LinkedHashSet<>();
        List<AgentMessage> compactable = new ArrayList<>();

        if (prevCompIdx >= 0) {
            SessionEntry prev = pathEntries.get(prevCompIdx);
            previousSummary = prev.getSummary();
            readFiles.addAll(prev.getReadFiles());
            modifiedFiles.addAll(prev.getModifiedFiles());
            compactable.addAll(prev.getRetainedTail());
            for (int i = prevCompIdx + 1; i < pathEntries.size(); i++) {
                SessionEntry e = pathEntries.get(i);
                if (e.getType() == SessionEntry.Type.MESSAGE && e.getMessage() != null) {
                    compactable.add(e.getMessage());
                }
            }
        } else {
            for (SessionEntry e : pathEntries) {
                if (e.getType() == SessionEntry.Type.MESSAGE && e.getMessage() != null) {
                    compactable.add(e.getMessage());
                }
            }
        }

        if (compactable.isEmpty()) {
            return null;
        }

        List<AgentMessage> currentContext = new ArrayList<>();
        if (previousSummary != null) {
            currentContext.add(AgentMessage.compactionSummary(previousSummary));
        }
        currentContext.addAll(compactable);
        int tokensBefore = estimateContextTokens(currentContext);

        CutPoint cut = findCutPoint(compactable, settings.keepRecentTokens());
        int historyEnd = cut.isSplitTurn() ? cut.turnStartIndex() : cut.firstKeptIndex();

        List<AgentMessage> toSummarize = new ArrayList<>(compactable.subList(0, historyEnd));
        List<AgentMessage> turnPrefix = cut.isSplitTurn()
                ? new ArrayList<>(compactable.subList(cut.turnStartIndex(), cut.firstKeptIndex()))
                : List.of();
        List<AgentMessage> retainedTail = new ArrayList<>(compactable.subList(cut.firstKeptIndex(), compactable.size()));

        extractFileOps(toSummarize, readFiles, modifiedFiles);
        extractFileOps(turnPrefix, readFiles, modifiedFiles);

        return new Preparation(
                toSummarize,
                turnPrefix,
                retainedTail,
                cut.isSplitTurn(),
                tokensBefore,
                previousSummary,
                new ArrayList<>(readFiles),
                new ArrayList<>(modifiedFiles)
        );
    }

    public static CompactResult compact(
            Preparation prep,
            LlmClient llmClient,
            String model,
            int reserveTokens,
            CancelToken cancelToken
    ) {
        int maxSummaryTokens = Math.max(512, (int) (0.8 * reserveTokens));
        String summary;

        if (prep.isSplitTurn() && !prep.turnPrefixMessages().isEmpty()) {
            String historyText = prep.messagesToSummarize().isEmpty()
                    ? "No prior history."
                    : callSummarizer(llmClient, model, prep.messagesToSummarize(), prep.previousSummary(), maxSummaryTokens, cancelToken);
            String prefixText = callTurnPrefixSummarizer(llmClient, model, prep.turnPrefixMessages(), maxSummaryTokens, cancelToken);
            summary = historyText + "\n\n---\n\n**Turn Context (split turn):**\n\n" + prefixText;
        } else {
            summary = callSummarizer(llmClient, model, prep.messagesToSummarize(), prep.previousSummary(), maxSummaryTokens, cancelToken);
        }

        // Deterministic file list appended by code (never rely solely on LLM memory)
        summary += formatFileOps(prep.readFiles(), prep.modifiedFiles());

        return new CompactResult(summary, prep.tokensBefore(), prep.retainedTail(), prep.readFiles(), prep.modifiedFiles());
    }

    private static String callSummarizer(
            LlmClient llmClient,
            String model,
            List<AgentMessage> messages,
            String previousSummary,
            int maxTokens,
            CancelToken cancelToken
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("<conversation>\n").append(serializeConversation(messages)).append("\n</conversation>\n\n");
        if (previousSummary != null && !previousSummary.isBlank()) {
            sb.append("<previous-summary>\n").append(previousSummary).append("\n</previous-summary>\n\n");
            sb.append(UPDATE_SUMMARIZATION_PROMPT);
        } else {
            sb.append(SUMMARIZATION_PROMPT);
        }
        LlmClient.LlmRequest req = new LlmClient.LlmRequest(
                model, SUMMARIZATION_SYSTEM_PROMPT, List.of(AgentMessage.user(sb.toString())), List.of(), maxTokens, true);
        AgentMessage resp = llmClient.stream(req, null, cancelToken);
        if (resp.getStopReason() == AgentMessage.StopReason.ERROR || resp.getStopReason() == AgentMessage.StopReason.ABORTED) {
            throw new RuntimeException("Compaction summarization failed: " + resp.getErrorMessage());
        }
        return resp.getText();
    }

    private static String callTurnPrefixSummarizer(
            LlmClient llmClient,
            String model,
            List<AgentMessage> prefixMessages,
            int maxTokens,
            CancelToken cancelToken
    ) {
        String prompt = "<turn-prefix>\n" + serializeConversation(prefixMessages) + "\n</turn-prefix>\n\n" + TURN_PREFIX_PROMPT;
        LlmClient.LlmRequest req = new LlmClient.LlmRequest(
                model, SUMMARIZATION_SYSTEM_PROMPT, List.of(AgentMessage.user(prompt)), List.of(), maxTokens, true);
        AgentMessage resp = llmClient.stream(req, null, cancelToken);
        if (resp.getStopReason() == AgentMessage.StopReason.ERROR || resp.getStopReason() == AgentMessage.StopReason.ABORTED) {
            throw new RuntimeException("Turn-prefix summarization failed: " + resp.getErrorMessage());
        }
        return resp.getText();
    }

    private static String serializeConversation(List<AgentMessage> messages) {
        StringBuilder sb = new StringBuilder();
        for (AgentMessage m : messages) {
            sb.append("[").append(m.getRole()).append("] ");
            if (m.getText() != null && !m.getText().isBlank()) {
                sb.append(m.getText());
            }
            for (AgentMessage.ToolCall tc : m.getToolCalls()) {
                sb.append(" <toolCall name=\"").append(tc.name()).append("\" args=\"").append(tc.arguments()).append("\"/>");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    private static void extractFileOps(List<AgentMessage> messages, Set<String> readFiles, Set<String> modifiedFiles) {
        for (AgentMessage m : messages) {
            if (m.getRole() != AgentMessage.Role.ASSISTANT) continue;
            for (AgentMessage.ToolCall tc : m.getToolCalls()) {
                Map<String, Object> args = tc.arguments();
                if (args == null) continue;
                Object pathObj = args.get("path");
                if (!(pathObj instanceof String path) || path.isBlank()) continue;
                if ("read_file".equals(tc.name())) {
                    readFiles.add(path);
                } else if ("write_file".equals(tc.name())) {
                    modifiedFiles.add(path);
                }
            }
        }
    }

    private static String formatFileOps(List<String> readFiles, List<String> modifiedFiles) {
        if (readFiles.isEmpty() && modifiedFiles.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("\n\n<file-operations>\n");
        if (!readFiles.isEmpty()) {
            sb.append("Read: ").append(String.join(", ", readFiles)).append("\n");
        }
        if (!modifiedFiles.isEmpty()) {
            sb.append("Modified: ").append(String.join(", ", modifiedFiles)).append("\n");
        }
        sb.append("</file-operations>");
        return sb.toString();
    }
}
