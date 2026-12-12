package com.pi.runtime.compaction;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 第四层上下文治理：压缩后关键文件状态重注入（State Re-injection，参考 Claude Code createPostCompactFileAttachments）。
 *
 * 【学习重点】
 * 历史消息被压缩成一段文本摘要后，模型最容易“忘记”正在修改的文件精确行内容，导致下一轮不得不重新 read_file。
 * 本类在压缩完成后，从工作区重新读取最近改过/读过的少量核心文件最新快照（带严格字符预算上限），
 * 以 &lt;active-files-snapshot&gt; 块附在摘要末尾，让模型无缝接续当前工作台状态。
 *
 * @author pi-java-runtime
 */
public final class PostCompactReinjector {

    /** 每次压缩后最多重注入的活跃文件数量 */
    private static final int DEFAULT_MAX_FILES = 3;
    /** 单个文件快照最大字符数 */
    private static final int DEFAULT_MAX_CHARS_PER_FILE = 2000;
    /** 全部文件快照合计最大字符数 */
    private static final int DEFAULT_MAX_TOTAL_CHARS = 5000;
    /** 二进制探测前 N 字节 */
    private static final int BINARY_PROBE_BYTES = 512;

    private PostCompactReinjector() {
    }

    /**
     * 读取最近活跃文件（优先 modifiedFiles，其次 readFiles）的最新内容快照并格式化为 XML 块。
     *
     * @param workspaceRoot 工作区根目录（为 null 时跳过重注入，返回空字符串）
     * @param modifiedFiles 压缩期间提取的已修改文件相对路径列表
     * @param readFiles     压缩期间提取的已读取文件相对路径列表
     * @return 格式化后的 &lt;active-files-snapshot&gt; 块；无可注入文件时返回空字符串
     */
    public static String buildActiveFilesSnapshot(
            Path workspaceRoot,
            List<String> modifiedFiles,
            List<String> readFiles
    ) {
        return buildActiveFilesSnapshot(
                workspaceRoot, modifiedFiles, readFiles,
                DEFAULT_MAX_FILES, DEFAULT_MAX_CHARS_PER_FILE, DEFAULT_MAX_TOTAL_CHARS);
    }

    /**
     * 使用自定义预算构建压缩后活跃文件快照。
     *
     * @param workspaceRoot   工作区根目录
     * @param modifiedFiles   已修改文件列表
     * @param readFiles       已读取文件列表
     * @param maxFiles        最多注入文件数
     * @param maxCharsPerFile 单文件最大字符数
     * @param maxTotalChars   总快照最大字符数
     * @return 格式化快照块
     */
    public static String buildActiveFilesSnapshot(
            Path workspaceRoot,
            List<String> modifiedFiles,
            List<String> readFiles,
            int maxFiles,
            int maxCharsPerFile,
            int maxTotalChars
    ) {
        if (workspaceRoot == null || maxFiles <= 0 || maxTotalChars <= 0) {
            return "";
        }

        // 按“最近修改 > 最近读取”的优先级倒序选出候选路径并去重
        Set<String> candidates = new LinkedHashSet<String>();
        addReversed(candidates, modifiedFiles);
        addReversed(candidates, readFiles);
        if (candidates.isEmpty()) {
            return "";
        }

        Path normalizedRoot = workspaceRoot.toAbsolutePath().normalize();
        StringBuilder sb = new StringBuilder();
        int includedFiles = 0;
        int totalChars = 0;

        for (String relPath : candidates) {
            if (includedFiles >= maxFiles || totalChars >= maxTotalChars) {
                break;
            }
            if (relPath == null || relPath.trim().isEmpty()) {
                continue;
            }
            Path resolved = normalizedRoot.resolve(relPath).normalize();
            // 严格沙箱校验：拒绝任何试图逃逸出工作区根目录的路径
            if (!resolved.startsWith(normalizedRoot) || !Files.isRegularFile(resolved)) {
                continue;
            }

            String content = readTextSafely(resolved);
            if (content == null || content.isEmpty()) {
                continue;
            }

            int remainingBudget = maxTotalChars - totalChars;
            int allowed = Math.min(maxCharsPerFile, remainingBudget);
            if (allowed <= 0) {
                break;
            }

            String snippet = content.length() > allowed
                    ? content.substring(0, allowed) + "\n...[truncated]"
                    : content;

            if (includedFiles == 0) {
                sb.append("\n\n<active-files-snapshot>\n");
            }
            sb.append("<file path=\"").append(relPath).append("\">\n")
                    .append(snippet)
                    .append("\n</file>\n");
            includedFiles++;
            totalChars += snippet.length();
        }

        if (includedFiles == 0) {
            return "";
        }
        sb.append("</active-files-snapshot>");
        return sb.toString();
    }

    /** 倒序加入候选集合，使最近操作的文件优先被选中。 */
    private static void addReversed(Set<String> target, List<String> source) {
        if (source == null || source.isEmpty()) {
            return;
        }
        List<String> copy = new ArrayList<String>(source);
        for (int i = copy.size() - 1; i >= 0; i--) {
            target.add(copy.get(i));
        }
    }

    /** 读取 UTF-8 文本文件，遇到二进制文件或 IO 异常时返回 null。 */
    private static String readTextSafely(Path file) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            int probeLimit = Math.min(bytes.length, BINARY_PROBE_BYTES);
            for (int i = 0; i < probeLimit; i++) {
                if (bytes[i] == 0) {
                    return null;
                }
            }
            return new String(bytes, StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            // 文件在压缩瞬间被删除或无权限时跳过，不影响主压缩流程
            return null;
        }
    }
}
