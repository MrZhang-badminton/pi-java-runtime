package com.pi.runtime.session;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pi.runtime.model.AgentMessage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 追加写树形会话管理器（对应 Pi 原版 packages/coding-agent/src/core/session-manager.ts）。
 *
 * 【学习重点】
 * 1. 每条记录带 id + parentId，像 Git commit 一样组成一棵树，持久化为追加写 JSONL 文件；
 * 2. 压缩上下文时不删旧记录，而是追加一条 COMPACTION 节点（存 summary + retainedTail）；
 * 3. 重建上下文（buildContextMessages）时，从当前分支路径里最后一条 COMPACTION 节点出发拼接，实现无损回溯与秒级分支（branchFrom）。
 *
 * @author pi-java-runtime
 */
public class TreeSessionManager {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path jsonlFile;
    private final Map<String, SessionEntry> entriesById = new LinkedHashMap<String, SessionEntry>();
    private String activeLeafId;

    /**
     * 构造树形会话管理器；若磁盘上已存在 jsonlFile，则自动加载历史节点并定位到末尾叶子。
     *
     * @param jsonlFile 持久化文件路径（传 null 时退化为纯内存模式，供 --demo 与单测使用）
     * @throws IOException 读取已有会话文件失败时抛出
     */
    public TreeSessionManager(Path jsonlFile) throws IOException {
        this.jsonlFile = jsonlFile;
        if (jsonlFile != null && Files.exists(jsonlFile)) {
            loadFromDisk();
        }
    }

    /** 逐行读取 JSONL 文件重建内存树索引。 */
    private void loadFromDisk() throws IOException {
        List<String> lines = Files.readAllLines(jsonlFile, StandardCharsets.UTF_8);
        for (String line : lines) {
            if (line == null || line.trim().isEmpty()) {
                continue;
            }
            SessionEntry entry = MAPPER.readValue(line, SessionEntry.class);
            entriesById.put(entry.getId(), entry);
            activeLeafId = entry.getId();
        }
    }

    /**
     * 在当前活跃叶子节点下追加一条普通消息并立即落盘。
     *
     * @param message 对话消息
     * @return 新建的 SessionEntry
     */
    public SessionEntry appendMessage(AgentMessage message) {
        SessionEntry entry = SessionEntry.messageEntry(activeLeafId, message);
        persist(entry);
        return entry;
    }

    /**
     * 在当前活跃叶子节点下追加一条压缩检查点节点并立即落盘。
     *
     * @param summary       摘要正文
     * @param tokensBefore  压缩前估算 Token 数
     * @param retainedTail  保留的近期尾部消息
     * @param readFiles     已读文件清单
     * @param modifiedFiles 已改文件清单
     * @return 新建的 SessionEntry
     */
    public SessionEntry appendCompaction(
            String summary,
            int tokensBefore,
            List<AgentMessage> retainedTail,
            List<String> readFiles,
            List<String> modifiedFiles
    ) {
        SessionEntry entry = SessionEntry.compactionEntry(
                activeLeafId, summary, tokensBefore, retainedTail, readFiles, modifiedFiles);
        persist(entry);
        return entry;
    }

    /** 写入内存索引并以 APPEND 模式追加一行 JSON 到磁盘文件。 */
    private void persist(SessionEntry entry) {
        entriesById.put(entry.getId(), entry);
        activeLeafId = entry.getId();
        if (jsonlFile != null) {
            try {
                if (jsonlFile.getParent() != null) {
                    Files.createDirectories(jsonlFile.getParent());
                }
                String json = MAPPER.writeValueAsString(entry) + "\n";
                Files.write(
                        jsonlFile,
                        json.getBytes(StandardCharsets.UTF_8),
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new RuntimeException("Failed to persist session entry", e);
            }
        }
    }

    /**
     * 将当前活跃叶子指针切换到任意历史节点，从而在不破坏原分支的情况下开启新分支。
     *
     * @param entryId 目标历史节点 ID
     */
    public void branchFrom(String entryId) {
        if (!entriesById.containsKey(entryId)) {
            throw new IllegalArgumentException("Session entry not found: " + entryId);
        }
        this.activeLeafId = entryId;
    }

    public String getActiveLeafId() {
        return activeLeafId;
    }

    /** 返回树中全部节点的只读快照（按写入顺序）。 */
    public List<SessionEntry> getAllEntries() {
        return Collections.unmodifiableList(new ArrayList<SessionEntry>(entriesById.values()));
    }

    /**
     * 从 activeLeafId 沿 parentId 指针一路回溯到根节点，再反转为“从根到叶”的活跃分支路径。
     *
     * @return 当前活跃分支的有序节点列表
     */
    public List<SessionEntry> getActivePath() {
        List<SessionEntry> path = new ArrayList<SessionEntry>();
        String cur = activeLeafId;
        while (cur != null) {
            SessionEntry entry = entriesById.get(cur);
            if (entry == null) {
                break;
            }
            path.add(entry);
            cur = entry.getParentId();
        }
        Collections.reverse(path);
        return path;
    }

    /**
     * 从当前活跃分支重建发给大模型的上下文消息列表（对应 Pi 原版 buildSessionContext）：
     * 若路径上存在 COMPACTION 节点，则直接从最后一个 COMPACTION 的 summary + retainedTail 起步，
     * 再拼上其后新增的普通消息，跳过远古已被压缩的历史记录。
     *
     * @return 可直接喂给 Agent 的上下文消息列表
     */
    public List<AgentMessage> buildContextMessages() {
        List<SessionEntry> path = getActivePath();
        int lastCompactionIdx = -1;
        for (int i = path.size() - 1; i >= 0; i--) {
            if (path.get(i).getType() == SessionEntry.Type.COMPACTION) {
                lastCompactionIdx = i;
                break;
            }
        }

        List<AgentMessage> result = new ArrayList<AgentMessage>();
        int start = 0;
        if (lastCompactionIdx >= 0) {
            SessionEntry comp = path.get(lastCompactionIdx);
            result.add(AgentMessage.compactionSummary(comp.getSummary()));
            result.addAll(comp.getRetainedTail());
            start = lastCompactionIdx + 1;
        }
        for (int i = start; i < path.size(); i++) {
            SessionEntry e = path.get(i);
            if (e.getType() == SessionEntry.Type.MESSAGE && e.getMessage() != null) {
                result.add(e.getMessage());
            }
        }
        return result;
    }
}
