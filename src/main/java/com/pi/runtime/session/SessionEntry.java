package com.pi.runtime.session;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.pi.runtime.model.AgentMessage;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * 树形会话持久化节点（对应 Pi 原版 Entry：id + parentId + MESSAGE / COMPACTION）。
 *
 * @author pi-java-runtime
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class SessionEntry {

    /** 截断 UUID 生成短节点 ID 的长度 */
    private static final int SHORT_ID_LENGTH = 8;

    /** 节点类型枚举 */
    public enum Type {
        /** 普通对话消息节点 */
        MESSAGE,
        /** 上下文压缩检查点节点（保存摘要与保留尾部，不删旧历史） */
        COMPACTION
    }

    private String id;
    private String parentId;
    private Type type;
    private long timestamp;

    /** MESSAGE 节点载荷 */
    private AgentMessage message;

    /** COMPACTION 节点载荷 */
    private String summary;
    private int tokensBefore;
    private List<AgentMessage> retainedTail;
    private List<String> readFiles;
    private List<String> modifiedFiles;

    public SessionEntry() {
    }

    /**
     * 构造一条普通消息节点。
     *
     * @param parentId 父节点 ID（根节点为 null）
     * @param message  对话消息
     * @return 新建的 SessionEntry
     */
    public static SessionEntry messageEntry(String parentId, AgentMessage message) {
        SessionEntry e = new SessionEntry();
        e.id = UUID.randomUUID().toString().substring(0, SHORT_ID_LENGTH);
        e.parentId = parentId;
        e.type = Type.MESSAGE;
        e.timestamp = System.currentTimeMillis();
        e.message = message;
        return e;
    }

    /**
     * 构造一条上下文压缩检查点节点。
     *
     * @param parentId      父节点 ID
     * @param summary       结构化历史摘要
     * @param tokensBefore  压缩前估算 Token 数
     * @param retainedTail  原文保留的近期尾部消息
     * @param readFiles     代码硬提取的已读文件列表
     * @param modifiedFiles 代码硬提取的已改文件列表
     * @return 新建的 SessionEntry
     */
    public static SessionEntry compactionEntry(
            String parentId,
            String summary,
            int tokensBefore,
            List<AgentMessage> retainedTail,
            List<String> readFiles,
            List<String> modifiedFiles
    ) {
        SessionEntry e = new SessionEntry();
        e.id = UUID.randomUUID().toString().substring(0, SHORT_ID_LENGTH);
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

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getParentId() {
        return parentId;
    }

    public void setParentId(String parentId) {
        this.parentId = parentId;
    }

    public Type getType() {
        return type;
    }

    public void setType(Type type) {
        this.type = type;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(long timestamp) {
        this.timestamp = timestamp;
    }

    public AgentMessage getMessage() {
        return message;
    }

    public void setMessage(AgentMessage message) {
        this.message = message;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public int getTokensBefore() {
        return tokensBefore;
    }

    public void setTokensBefore(int tokensBefore) {
        this.tokensBefore = tokensBefore;
    }

    public List<AgentMessage> getRetainedTail() {
        return retainedTail == null ? Collections.<AgentMessage>emptyList() : retainedTail;
    }

    public void setRetainedTail(List<AgentMessage> retainedTail) {
        this.retainedTail = retainedTail;
    }

    public List<String> getReadFiles() {
        return readFiles == null ? Collections.<String>emptyList() : readFiles;
    }

    public void setReadFiles(List<String> readFiles) {
        this.readFiles = readFiles;
    }

    public List<String> getModifiedFiles() {
        return modifiedFiles == null ? Collections.<String>emptyList() : modifiedFiles;
    }

    public void setModifiedFiles(List<String> modifiedFiles) {
        this.modifiedFiles = modifiedFiles;
    }
}
