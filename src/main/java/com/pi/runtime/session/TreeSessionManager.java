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
 * 追加写树形会话管理器（对应 Pi 的 packages/coding-agent/src/core/session-manager.ts）。
 *
 * 【学习重点】
 * 1. 每条记录带 id + parentId，像 Git commit 一样组成一棵树，持久化为追加写 JSONL 文件；
 * 2. 压缩上下文时不删旧记录，而是追加一条 COMPACTION 节点（存 summary + retainedTail）；
 * 3. 重建上下文（buildContextMessages）时，从当前分支路径里最后一条 COMPACTION 节点出发拼接，实现无损回溯与秒级分支（branchFrom）。
 */
public class TreeSessionManager {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final Path jsonlFile;
    private final Map<String, SessionEntry> entriesById = new LinkedHashMap<>();
    private String activeLeafId;

    public TreeSessionManager(Path jsonlFile) throws IOException {
        this.jsonlFile = jsonlFile;
        if (jsonlFile != null && Files.exists(jsonlFile)) {
            loadFromDisk();
        }
    }

    private void loadFromDisk() throws IOException {
        List<String> lines = Files.readAllLines(jsonlFile, StandardCharsets.UTF_8);
        for (String line : lines) {
            if (line.isBlank()) continue;
            SessionEntry entry = MAPPER.readValue(line, SessionEntry.class);
            entriesById.put(entry.getId(), entry);
            activeLeafId = entry.getId();
        }
    }

    public SessionEntry appendMessage(AgentMessage message) {
        SessionEntry entry = SessionEntry.messageEntry(activeLeafId, message);
        persist(entry);
        return entry;
    }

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

    private void persist(SessionEntry entry) {
        entriesById.put(entry.getId(), entry);
        activeLeafId = entry.getId();
        if (jsonlFile != null) {
            try {
                if (jsonlFile.getParent() != null) {
                    Files.createDirectories(jsonlFile.getParent());
                }
                String json = MAPPER.writeValueAsString(entry) + "\n";
                Files.writeString(
                        jsonlFile,
                        json,
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.APPEND);
            } catch (IOException e) {
                throw new RuntimeException("Failed to persist session entry", e);
            }
        }
    }

    /** Switch active leaf to any historical entry to fork a new conversation branch. */
    public void branchFrom(String entryId) {
        if (!entriesById.containsKey(entryId)) {
            throw new IllegalArgumentException("Session entry not found: " + entryId);
        }
        this.activeLeafId = entryId;
    }

    public String getActiveLeafId() {
        return activeLeafId;
    }

    public List<SessionEntry> getAllEntries() {
        return List.copyOf(entriesById.values());
    }

    /** Walk parentId pointers from activeLeafId back to root. */
    public List<SessionEntry> getActivePath() {
        List<SessionEntry> path = new ArrayList<>();
        String cur = activeLeafId;
        while (cur != null) {
            SessionEntry entry = entriesById.get(cur);
            if (entry == null) break;
            path.add(entry);
            cur = entry.getParentId();
        }
        Collections.reverse(path);
        return path;
    }

    /**
     * Rebuild active LLM context messages from the active path.
     * Mirrors Pi's buildSessionContext: starts from the latest COMPACTION entry's
     * summary + retainedTail, then appends any messages after it.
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

        List<AgentMessage> result = new ArrayList<>();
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
