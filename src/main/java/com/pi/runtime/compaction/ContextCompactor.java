package com.pi.runtime.compaction;

import com.alibaba.fastjson2.JSON;
import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import com.pi.runtime.session.SessionEntry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 上下文自动压缩引擎（对应 Pi 原版 packages/agent/src/harness/compaction/compaction.ts）。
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
 *
 * @author pi-java-runtime
 */
public final class ContextCompactor {

    private static final int DEFAULT_RESERVE_TOKENS = 16384;
    /** 触发自动压缩的前置缓冲 Token 数（参考 Claude Code AUTOCOMPACT_BUFFER_TOKENS = 13000） */
    private static final int DEFAULT_BUFFER_TOKENS = 13000;
    private static final int DEFAULT_KEEP_RECENT_TOKENS = 20000;
    private static final double CHARS_PER_TOKEN = 4.0D;
    private static final int MIN_SUMMARY_TOKENS = 512;
    private static final double SUMMARY_RESERVE_RATIO = 0.8D;
    /** 摘要请求本身报 Prompt Too Long 时的最大“剥洋葱”重试次数（参考 Claude Code CC-1180） */
    private static final int MAX_PTL_RETRIES = 3;
    /** 每次 PTL 剥洋葱丢弃最旧消息的比例（20%） */
    private static final double PTL_DROP_RATIO = 0.2D;
    private static final String ANALYSIS_OPEN_TAG = "<analysis>";
    private static final String ANALYSIS_CLOSE_TAG = "</analysis>";
    private static final String SUMMARY_OPEN_TAG = "<summary>";
    private static final String SUMMARY_CLOSE_TAG = "</summary>";

    private static final String SUMMARIZATION_SYSTEM_PROMPT =
            "You are a context summarization assistant. Do NOT call any tools and do NOT continue the conversation. "
                    + "First think briefly inside <analysis>...</analysis>, then output ONLY the final checkpoint inside <summary>...</summary>.";

    private static final String SUMMARIZATION_PROMPT =
            "Summarize the conversation above into this EXACT structured format inside <summary>...</summary>:\n"
                    + "## Goal\n"
                    + "## Constraints & Preferences\n"
                    + "## Progress (Done / In Progress / Blocked)\n"
                    + "## Key Decisions\n"
                    + "## Next Steps\n"
                    + "## Critical Context\n"
                    + "Preserve exact file paths, function names, and error messages.";

    private static final String UPDATE_SUMMARIZATION_PROMPT =
            "Update the existing summary inside <previous-summary> with the NEW conversation messages above.\n"
                    + "Output the updated checkpoint inside <summary>...</summary>. "
                    + "Preserve previous decisions/paths, move completed items to Done, and keep the EXACT 6-section format.";

    private static final String TURN_PREFIX_PROMPT =
            "This is the PREFIX of an oversized turn whose recent suffix is kept intact.\n"
                    + "Summarize concisely so the model understands the retained suffix:\n"
                    + "## Original Request\n"
                    + "## Early Progress\n"
                    + "## Context for Suffix";

    private ContextCompactor() {
    }

    /** 压缩策略参数配置。 */
    public static final class Settings {
        private final boolean enabled;
        private final int reserveTokens;
        private final int keepRecentTokens;
        private final int bufferTokens;

        /** 兼容 3 参构造（bufferTokens 默认为 0，便于单测精确控制阈值）。 */
        public Settings(boolean enabled, int reserveTokens, int keepRecentTokens) {
            this(enabled, reserveTokens, keepRecentTokens, 0);
        }

        /**
         * 构造完整压缩配置（含有效窗口缓冲 bufferTokens）。
         *
         * @param enabled          是否启用自动压缩
         * @param reserveTokens    为摘要输出预留的 Token 空间
         * @param keepRecentTokens 压缩后原文保留的近期 Token 预算
         * @param bufferTokens     提前触发自动压缩的安全缓冲 Token 数
         */
        public Settings(boolean enabled, int reserveTokens, int keepRecentTokens, int bufferTokens) {
            this.enabled = enabled;
            this.reserveTokens = Math.max(0, reserveTokens);
            this.keepRecentTokens = Math.max(0, keepRecentTokens);
            this.bufferTokens = Math.max(0, bufferTokens);
        }

        /** 默认配置：开启压缩、预留 16384 tokens、缓冲 13000 tokens、保留近期 20000 tokens 原文。 */
        public static Settings defaults() {
            return new Settings(true, DEFAULT_RESERVE_TOKENS, DEFAULT_KEEP_RECENT_TOKENS, DEFAULT_BUFFER_TOKENS);
        }

        public boolean isEnabled() {
            return enabled;
        }

        public int getReserveTokens() {
            return reserveTokens;
        }

        public int getKeepRecentTokens() {
            return keepRecentTokens;
        }

        public int getBufferTokens() {
            return bufferTokens;
        }
    }

    /** 切点计算结果。 */
    public static final class CutPoint {
        private final int firstKeptIndex;
        private final int turnStartIndex;
        private final boolean splitTurn;

        public CutPoint(int firstKeptIndex, int turnStartIndex, boolean splitTurn) {
            this.firstKeptIndex = firstKeptIndex;
            this.turnStartIndex = turnStartIndex;
            this.splitTurn = splitTurn;
        }

        public int getFirstKeptIndex() {
            return firstKeptIndex;
        }

        public int getTurnStartIndex() {
            return turnStartIndex;
        }

        public boolean isSplitTurn() {
            return splitTurn;
        }
    }

    /** 压缩准备阶段产出（纯内存确定性计算，尚未调用 LLM）。 */
    public static final class Preparation {
        private final List<AgentMessage> messagesToSummarize;
        private final List<AgentMessage> turnPrefixMessages;
        private final List<AgentMessage> retainedTail;
        private final boolean splitTurn;
        private final int tokensBefore;
        private final String previousSummary;
        private final List<String> readFiles;
        private final List<String> modifiedFiles;

        public Preparation(
                List<AgentMessage> messagesToSummarize,
                List<AgentMessage> turnPrefixMessages,
                List<AgentMessage> retainedTail,
                boolean splitTurn,
                int tokensBefore,
                String previousSummary,
                List<String> readFiles,
                List<String> modifiedFiles
        ) {
            this.messagesToSummarize = messagesToSummarize;
            this.turnPrefixMessages = turnPrefixMessages;
            this.retainedTail = retainedTail;
            this.splitTurn = splitTurn;
            this.tokensBefore = tokensBefore;
            this.previousSummary = previousSummary;
            this.readFiles = readFiles;
            this.modifiedFiles = modifiedFiles;
        }

        public List<AgentMessage> getMessagesToSummarize() {
            return messagesToSummarize;
        }

        public List<AgentMessage> getTurnPrefixMessages() {
            return turnPrefixMessages;
        }

        public List<AgentMessage> getRetainedTail() {
            return retainedTail;
        }

        public boolean isSplitTurn() {
            return splitTurn;
        }

        public int getTokensBefore() {
            return tokensBefore;
        }

        public String getPreviousSummary() {
            return previousSummary;
        }

        public List<String> getReadFiles() {
            return readFiles;
        }

        public List<String> getModifiedFiles() {
            return modifiedFiles;
        }
    }

    /** 压缩执行阶段产出（已生成最终摘要并拼好文件清单）。 */
    public static final class CompactResult {
        private final String summary;
        private final int tokensBefore;
        private final List<AgentMessage> retainedTail;
        private final List<String> readFiles;
        private final List<String> modifiedFiles;

        public CompactResult(
                String summary,
                int tokensBefore,
                List<AgentMessage> retainedTail,
                List<String> readFiles,
                List<String> modifiedFiles
        ) {
            this.summary = summary;
            this.tokensBefore = tokensBefore;
            this.retainedTail = retainedTail;
            this.readFiles = readFiles;
            this.modifiedFiles = modifiedFiles;
        }

        public String getSummary() {
            return summary;
        }

        public int getTokensBefore() {
            return tokensBefore;
        }

        public List<AgentMessage> getRetainedTail() {
            return retainedTail;
        }

        public List<String> getReadFiles() {
            return readFiles;
        }

        public List<String> getModifiedFiles() {
            return modifiedFiles;
        }
    }

    /**
     * 按 chars/4 启发式估算单条消息的 Token 数。
     *
     * @param msg 消息对象
     * @return 估算 Token 数
     */
    public static int estimateTokens(AgentMessage msg) {
        int chars = 0;
        if (msg.getText() != null) {
            chars += msg.getText().length();
        }
        for (AgentMessage.ToolCall tc : msg.getToolCalls()) {
            chars += tc.getName().length();
            try {
                chars += JSON.toJSONString(tc.getArguments()).length();
            } catch (Exception ignored) {
                // 估算阶段忽略偶发序列化失败，不影响主流程
            }
        }
        return (int) Math.ceil(chars / CHARS_PER_TOKEN);
    }

    /**
     * 混合估算当前上下文总 Token 数（对应 Pi 原版 estimateContextTokens）：
     * 从后往前找最后一条有效 ASSISTANT 回复的真实 usage，再加上其后所有消息的启发式估算。
     *
     * @param messages 当前上下文消息列表
     * @return 估算总 Token 数
     */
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

    /**
     * 判断当前上下文是否已超过触发自动压缩的安全水位线。
     * 有效阈值 = contextWindow - reserveTokens - bufferTokens（参考 Claude Code 有效窗口双扣减设计）。
     *
     * @param contextTokens 当前估算 Token 数
     * @param contextWindow 模型上下文窗口大小
     * @param settings      压缩配置
     * @return true 表示需要触发压缩
     */
    public static boolean shouldCompact(int contextTokens, int contextWindow, Settings settings) {
        if (settings == null || !settings.isEnabled()) {
            return false;
        }
        int effectiveLimit = Math.max(0, contextWindow - settings.getReserveTokens() - settings.getBufferTokens());
        return contextTokens > effectiveLimit;
    }

    /**
     * 判断上游模型返回的错误是否属于“上下文窗口溢出（Context Overflow）”。
     * 覆盖 OpenAI / DeepSeek / Anthropic / Google Gemini 等主流厂商的典型溢出错误文案，
     * 供 Agent 自动触发应急压缩并无缝续跑（对应 Pi 原版 overflow auto-compaction recovery）。
     *
     * @param message 模型返回的助手消息
     * @return true 表示上下文溢出错误
     */
    public static boolean isContextOverflowError(AgentMessage message) {
        if (message == null || message.getStopReason() != AgentMessage.StopReason.ERROR) {
            return false;
        }
        String err = message.getErrorMessage();
        if (err == null || err.trim().isEmpty()) {
            return false;
        }
        String lower = err.toLowerCase(Locale.ROOT);
        return lower.contains("context_length_exceeded")
                || lower.contains("maximum context length")
                || lower.contains("prompt is too long")
                || lower.contains("exceed context limit")
                || lower.contains("exceeds the maximum number of tokens")
                || lower.contains("token count exceeds")
                || lower.contains("too many tokens")
                || lower.contains("request too large")
                || lower.contains("context window");
    }

    /**
     * 找合法切点：明确排除 TOOL_RESULT！
     * 原因：切点含义是 "从该下标开始保留"，如果切在 TOOL_RESULT 上，前面对应的 assistant(toolCall) 就被裁掉了，
     * 导致发给模型时出现孤立的 tool 消息而直接 400 报错。
     *
     * @param messages 待切分消息列表
     * @return 所有合法切点下标
     */
    public static List<Integer> findValidCutPoints(List<AgentMessage> messages) {
        List<Integer> points = new ArrayList<Integer>();
        for (int i = 0; i < messages.size(); i++) {
            if (messages.get(i).getRole() != AgentMessage.Role.TOOL_RESULT) {
                points.add(Integer.valueOf(i));
            }
        }
        return points;
    }

    /**
     * 倒序累加近期消息 Token，计算最优安全切点并判断是否发生 Split Turn。
     *
     * 【图解切分后的三段区间】
     * - 正常切分（切点正好在某个 USER 消息开头，isSplitTurn = false）：
     *   [0, firstKeptIndex)  -> toSummarize（交给 LLM 压缩成 6 段式历史摘要）
     *   [firstKeptIndex, N)  -> retainedTail（原文保留在最新上下文中）
     * - 超长单轮切分（切点落在某个超长轮次中间的 ASSISTANT 上，isSplitTurn = true）：
     *   [0, turnStartIndex)              -> toSummarize（更早的完整历史）
     *   [turnStartIndex, firstKeptIndex) -> turnPrefix（被切掉的当前轮前半段，用 TURN_PREFIX_PROMPT 单独总结）
     *   [firstKeptIndex, N)              -> retainedTail（保留的当前轮后半段原文）
     *
     * @param messages         可压缩消息列表
     * @param keepRecentTokens 期望原文保留的近期 Token 预算
     * @return 切点计算结果
     */
    public static CutPoint findCutPoint(List<AgentMessage> messages, int keepRecentTokens) {
        List<Integer> valid = findValidCutPoints(messages);
        if (valid.isEmpty()) {
            return new CutPoint(0, -1, false);
        }

        int accumulated = 0;
        int cutIndex = valid.get(0).intValue();
        // 从最新消息往前倒序累加估算 Token，一旦满足 keepRecentTokens 预算，向后找最近的合法切点（非 TOOL_RESULT）
        for (int i = messages.size() - 1; i >= 0; i--) {
            accumulated += estimateTokens(messages.get(i));
            if (accumulated >= keepRecentTokens) {
                for (Integer c : valid) {
                    if (c.intValue() >= i) {
                        cutIndex = c.intValue();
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

    /**
     * 第一阶段（纯计算）：基于当前活跃分支路径，切分出待总结历史、Split Turn 前缀、保留尾部及文件操作清单。
     *
     * @param pathEntries 当前活跃分支的会话节点列表
     * @param settings    压缩配置
     * @return 压缩准备对象；若无可压缩内容则返回 null
     */
    public static Preparation prepareCompaction(List<SessionEntry> pathEntries, Settings settings) {
        if (pathEntries.isEmpty()
                || pathEntries.get(pathEntries.size() - 1).getType() == SessionEntry.Type.COMPACTION) {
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
        Set<String> readFiles = new LinkedHashSet<String>();
        Set<String> modifiedFiles = new LinkedHashSet<String>();
        List<AgentMessage> compactable = new ArrayList<AgentMessage>();

        if (prevCompIdx >= 0) {
            // 增量滚动压缩：复用上一次的摘要、文件清单与 retainedTail，不重复扫描远古消息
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

        List<AgentMessage> currentContext = new ArrayList<AgentMessage>(compactable.size() + 1);
        if (previousSummary != null) {
            currentContext.add(AgentMessage.compactionSummary(previousSummary));
        }
        currentContext.addAll(compactable);
        int tokensBefore = estimateContextTokens(currentContext);

        CutPoint cut = findCutPoint(compactable, settings.getKeepRecentTokens());
        int historyEnd = cut.isSplitTurn() ? cut.getTurnStartIndex() : cut.getFirstKeptIndex();

        List<AgentMessage> toSummarize = new ArrayList<AgentMessage>(compactable.subList(0, historyEnd));
        List<AgentMessage> turnPrefix = cut.isSplitTurn()
                ? new ArrayList<AgentMessage>(compactable.subList(cut.getTurnStartIndex(), cut.getFirstKeptIndex()))
                : Collections.<AgentMessage>emptyList();
        List<AgentMessage> retainedTail = new ArrayList<AgentMessage>(
                compactable.subList(cut.getFirstKeptIndex(), compactable.size()));

        // 由代码确定性提取待压缩历史中读写过的文件路径
        extractFileOps(toSummarize, readFiles, modifiedFiles);
        extractFileOps(turnPrefix, readFiles, modifiedFiles);

        return new Preparation(
                toSummarize,
                turnPrefix,
                retainedTail,
                cut.isSplitTurn(),
                tokensBefore,
                previousSummary,
                new ArrayList<String>(readFiles),
                new ArrayList<String>(modifiedFiles)
        );
    }

    /**
     * 第二阶段（调用 LLM）：执行结构化摘要（含 Split Turn 双摘要）并硬拼接文件操作清单。
     *
     * @param prep          第一阶段准备结果
     * @param llmClient     大模型客户端
     * @param model         摘要使用的模型标识
     * @param reserveTokens 预留 Token 空间
     * @param cancelToken   协作式取消令牌
     * @return 压缩结果
     */
    public static CompactResult compact(
            Preparation prep,
            LlmClient llmClient,
            String model,
            int reserveTokens,
            CancelToken cancelToken
    ) {
        int maxSummaryTokens = Math.max(MIN_SUMMARY_TOKENS, (int) (SUMMARY_RESERVE_RATIO * reserveTokens));
        String summary;

        if (prep.isSplitTurn() && !prep.getTurnPrefixMessages().isEmpty()) {
            String historyText = prep.getMessagesToSummarize().isEmpty()
                    ? "No prior history."
                    : callSummarizer(
                            llmClient, model, prep.getMessagesToSummarize(),
                            prep.getPreviousSummary(), maxSummaryTokens, cancelToken);
            String prefixText = callTurnPrefixSummarizer(
                    llmClient, model, prep.getTurnPrefixMessages(), maxSummaryTokens, cancelToken);
            summary = historyText + "\n\n---\n\n**Turn Context (split turn):**\n\n" + prefixText;
        } else {
            summary = callSummarizer(
                    llmClient, model, prep.getMessagesToSummarize(),
                    prep.getPreviousSummary(), maxSummaryTokens, cancelToken);
        }

        // 代码硬提取的文件清单直接拼在摘要末尾，不赌大模型记忆力
        summary += formatFileOps(prep.getReadFiles(), prep.getModifiedFiles());

        return new CompactResult(
                summary,
                prep.getTokensBefore(),
                prep.getRetainedTail(),
                prep.getReadFiles(),
                prep.getModifiedFiles()
        );
    }

    /**
     * 调用 LLM 生成（或增量更新）6 段式历史摘要；
     * 内置两项 Claude Code 增强机制：
     * 1. PTL 剥洋葱降级：若摘要请求本身报 Context Overflow，按安全切点每次剥离最旧 20% 消息重试（最多 3 次）；
     * 2. 草稿剥离：自动剥离模型输出的 &lt;analysis&gt; 思考草稿，只保留 &lt;summary&gt; 高密度正文。
     */
    private static String callSummarizer(
            LlmClient llmClient,
            String model,
            List<AgentMessage> messages,
            String previousSummary,
            int maxTokens,
            CancelToken cancelToken
    ) {
        List<AgentMessage> candidate = new ArrayList<AgentMessage>(messages);
        for (int ptlAttempt = 0; ptlAttempt <= MAX_PTL_RETRIES; ptlAttempt++) {
            StringBuilder sb = new StringBuilder();
            sb.append("<conversation>\n").append(serializeConversation(candidate)).append("\n</conversation>\n\n");
            if (previousSummary != null && !previousSummary.trim().isEmpty()) {
                sb.append("<previous-summary>\n").append(previousSummary).append("\n</previous-summary>\n\n");
                sb.append(UPDATE_SUMMARIZATION_PROMPT);
            } else {
                sb.append(SUMMARIZATION_PROMPT);
            }
            LlmClient.LlmRequest req = new LlmClient.LlmRequest(
                    model,
                    SUMMARIZATION_SYSTEM_PROMPT,
                    Collections.singletonList(AgentMessage.user(sb.toString())),
                    Collections.<LlmClient.ToolSpec>emptyList(),
                    maxTokens,
                    true
            );
            AgentMessage resp = llmClient.stream(req, null, cancelToken);
            if (resp.getStopReason() != AgentMessage.StopReason.ERROR
                    && resp.getStopReason() != AgentMessage.StopReason.ABORTED) {
                return stripAnalysisScratchpad(resp.getText());
            }
            // 若摘要请求本身因 Prompt Too Long 失败且仍有剥洋葱额度，丢弃最旧 20% 后重试
            if (isContextOverflowError(resp) && ptlAttempt < MAX_PTL_RETRIES) {
                List<AgentMessage> trimmed = truncateHeadForPtlRetry(candidate);
                if (trimmed != null && trimmed.size() < candidate.size()) {
                    candidate = trimmed;
                    continue;
                }
            }
            throw new RuntimeException("Compaction summarization failed: " + resp.getErrorMessage());
        }
        throw new RuntimeException("Compaction summarization failed after PTL retries.");
    }

    /**
     * PTL（Prompt Too Long）剥洋葱降级：按安全切点（绝不切在 TOOL_RESULT 上）丢弃最旧的约 20% 消息。
     *
     * @param messages 待摘要消息列表
     * @return 截断头部后的子列表；若已无法继续安全截断则返回 null
     */
    static List<AgentMessage> truncateHeadForPtlRetry(List<AgentMessage> messages) {
        if (messages == null || messages.size() <= 1) {
            return null;
        }
        int targetDrop = Math.max(1, (int) Math.ceil(messages.size() * PTL_DROP_RATIO));
        List<Integer> validCuts = findValidCutPoints(messages);
        int chosenCut = -1;
        for (Integer cut : validCuts) {
            if (cut.intValue() >= targetDrop && cut.intValue() < messages.size()) {
                chosenCut = cut.intValue();
                break;
            }
        }
        if (chosenCut <= 0) {
            return null;
        }
        return new ArrayList<AgentMessage>(messages.subList(chosenCut, messages.size()));
    }

    /**
     * 剥离摘要回复中的 &lt;analysis&gt;...&lt;/analysis&gt; 思考草稿，优先提取 &lt;summary&gt;...&lt;/summary&gt; 正文
     * （参考 Claude Code prompt.ts，避免草稿占用后续每轮上下文窗口）。
     *
     * @param raw 模型原始输出文本
     * @return 清理后的纯摘要正文
     */
    public static String stripAnalysisScratchpad(String raw) {
        if (raw == null) {
            return "";
        }
        String cleaned = raw;
        // 1. 移除 <analysis>...</analysis> 草稿块
        int aStart = cleaned.indexOf(ANALYSIS_OPEN_TAG);
        int aEnd = cleaned.indexOf(ANALYSIS_CLOSE_TAG);
        if (aStart >= 0 && aEnd > aStart) {
            cleaned = (cleaned.substring(0, aStart) + cleaned.substring(aEnd + ANALYSIS_CLOSE_TAG.length())).trim();
        }
        // 2. 若包含 <summary>...</summary> 标签，则提取标签内部内容
        int sStart = cleaned.indexOf(SUMMARY_OPEN_TAG);
        int sEnd = cleaned.indexOf(SUMMARY_CLOSE_TAG);
        if (sStart >= 0 && sEnd > sStart) {
            return cleaned.substring(sStart + SUMMARY_OPEN_TAG.length(), sEnd).trim();
        }
        return cleaned.trim();
    }

    /** 调用 LLM 单独总结 Split Turn 被切掉的当前轮前半段。 */
    private static String callTurnPrefixSummarizer(
            LlmClient llmClient,
            String model,
            List<AgentMessage> prefixMessages,
            int maxTokens,
            CancelToken cancelToken
    ) {
        String prompt = "<turn-prefix>\n" + serializeConversation(prefixMessages) + "\n</turn-prefix>\n\n"
                + TURN_PREFIX_PROMPT;
        LlmClient.LlmRequest req = new LlmClient.LlmRequest(
                model,
                SUMMARIZATION_SYSTEM_PROMPT,
                Collections.singletonList(AgentMessage.user(prompt)),
                Collections.<LlmClient.ToolSpec>emptyList(),
                maxTokens,
                true
        );
        AgentMessage resp = llmClient.stream(req, null, cancelToken);
        if (resp.getStopReason() == AgentMessage.StopReason.ERROR
                || resp.getStopReason() == AgentMessage.StopReason.ABORTED) {
            throw new RuntimeException("Turn-prefix summarization failed: " + resp.getErrorMessage());
        }
        return resp.getText();
    }

    /** 将消息列表序列化为紧凑纯文本，供摘要模型阅读。 */
    private static String serializeConversation(List<AgentMessage> messages) {
        StringBuilder sb = new StringBuilder();
        for (AgentMessage m : messages) {
            sb.append("[").append(m.getRole()).append("] ");
            if (m.getText() != null && !m.getText().trim().isEmpty()) {
                sb.append(m.getText());
            }
            for (AgentMessage.ToolCall tc : m.getToolCalls()) {
                sb.append(" <toolCall name=\"")
                        .append(tc.getName())
                        .append("\" args=\"")
                        .append(tc.getArguments())
                        .append("\"/>");
            }
            sb.append("\n");
        }
        return sb.toString();
    }

    /** 确定性扫描助手发出的 read_file / write_file 工具调用，提取文件路径集合。 */
    private static void extractFileOps(List<AgentMessage> messages, Set<String> readFiles, Set<String> modifiedFiles) {
        for (AgentMessage m : messages) {
            if (m.getRole() != AgentMessage.Role.ASSISTANT) {
                continue;
            }
            for (AgentMessage.ToolCall tc : m.getToolCalls()) {
                Map<String, Object> args = tc.getArguments();
                if (args == null) {
                    continue;
                }
                Object pathObj = args.get("path");
                if (!(pathObj instanceof String)) {
                    continue;
                }
                String path = (String) pathObj;
                if (path.trim().isEmpty()) {
                    continue;
                }
                if ("read_file".equals(tc.getName())) {
                    readFiles.add(path);
                } else if ("write_file".equals(tc.getName()) || "edit_file".equals(tc.getName())) {
                    modifiedFiles.add(path);
                }
            }
        }
    }

    /** 将已读/已改文件清单格式化为固定 XML 块附加到摘要末尾。 */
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
