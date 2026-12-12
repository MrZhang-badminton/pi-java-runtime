package com.pi.runtime.session;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pi.runtime.model.AgentMessage;

import java.util.List;
import java.util.UUID;

/**
 * Tree-structured session entry mirroring Pi's Entry (id + parentId + MESSAGE / COMPACTION).
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SessionEntry {

    public enum Type {
        MESSAGE,
        COMPACTION
    }

    private String id;
    private String parentId;
    private Type type;
    private long timestamp;

    // For MESSAGE entries
    private AgentMessage message;

    // For COMPACTION entries
    private String summary;
    private int tokensBefore;
    private List<AgentMessage> retainedTail;
    private List<String> readFiles;
    private List<String> modifiedFiles;

    public SessionEntry() {}

    public static SessionEntry messageEntry(String parentId, AgentMessage message) {
        SessionEntry e = new SessionEntry();
        e.id = UUID.randomUUID().toString().substring(0, 8);
        e.parentId = parentId;
        e.type = Type.MESSAGE;
        e.timestamp = System.currentTimeMillis();
        e.message = message;
        return e;
    }

    public static SessionEntry compactionEntry(
            String parentId,
            String summary,
            int tokensBefore,
            List<AgentMessage> retainedTail,
            List<String> readFiles,
            List<String> modifiedFiles
    ) {
        SessionEntry e = new SessionEntry();
        e.id = UUID.randomUUID().toString().substring(0, 8);
        e.parentId = parentId;
        e.type = Type.COMPACTION;
        e.timestamp = System.currentTimeMillis();
        e.summary = summary;
        e.tokensBefore = tokensBefore;
        e.retainedTail = retainedTail;
        e.readFiles = readFiles;
        e.modifiedFiles = modifiedFiles;
        return e;
    }

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }
    public String getParentId() { return parentId; }
    public void setParentId(String parentId) { this.parentId = parentId; }
    public Type getType() { return type; }
    public void setType(Type type) { this.type = type; }
    public long getTimestamp() { return timestamp; }
    public void setTimestamp(long timestamp) { this.timestamp = timestamp; }
    public AgentMessage getMessage() { return message; }
    public void setMessage(AgentMessage message) { this.message = message; }
    public String getSummary() { return summary; }
    public void setSummary(String summary) { this.summary = summary; }
    public int getTokensBefore() { return tokensBefore; }
    public void setTokensBefore(int tokensBefore) { this.tokensBefore = tokensBefore; }
    public List<AgentMessage> getRetainedTail() { return retainedTail == null ? List.of() : retainedTail; }
    public void setRetainedTail(List<AgentMessage> retainedTail) { this.retainedTail = retainedTail; }
    public List<String> getReadFiles() { return readFiles == null ? List.of() : readFiles; }
    public void setReadFiles(List<String> readFiles) { this.readFiles = readFiles; }
    public List<String> getModifiedFiles() { return modifiedFiles == null ? List.of() : modifiedFiles; }
    public void setModifiedFiles(List<String> modifiedFiles) { this.modifiedFiles = modifiedFiles; }
}
