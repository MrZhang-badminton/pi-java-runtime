package com.pi.runtime.tool;

import com.pi.runtime.model.CancelToken;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 四个内置 Coding Agent 基础工具（对应 Pi 原版核心工具集）：
 * read_file、write_file、list_dir、run_bash（含工作区路径沙箱、输出截断与子进程取消强杀）。
 *
 * @author pi-java-runtime
 */
public final class BuiltInTools {

    /** 单个工具输出允许返回给模型的最大字符数，防止超大文件或日志撑爆上下文窗口 */
    private static final int MAX_OUTPUT_CHARS = 8000;
    /** run_bash 命令执行超时上限（秒） */
    private static final long BASH_TIMEOUT_SECONDS = 30L;
    private static final int READ_BUFFER_SIZE = 4096;
    /** grep_search 默认返回的最大命中行数 */
    private static final int DEFAULT_GREP_MAX_RESULTS = 50;
    /** grep_search 允许配置的最大命中行数上限 */
    private static final int MAX_GREP_RESULTS_LIMIT = 200;
    /** grep_search 单行预览最大字符数 */
    private static final int MAX_GREP_LINE_CHARS = 240;
    /** 二进制文件探测采样字节数 */
    private static final int BINARY_PROBE_BYTES = 512;
    /** grep_search 递归遍历时自动跳过的常见非源码目录 */
    private static final Set<String> GREP_IGNORED_DIRS = Collections.unmodifiableSet(
            new HashSet<String>(Arrays.asList(".git", "target", "node_modules", ".idea", ".pi-java", "build", "dist")));

    private BuiltInTools() {
    }

    /**
     * 创建包含全部 6 个内置工具的默认工具注册表
     * （read_file / write_file / edit_file / grep_search / list_dir / run_bash）。
     *
     * @param workspaceRoot 工作区根目录（所有文件读写与命令执行均被限制在此目录内）
     * @return 已注册默认工具的 ToolRegistry
     */
    public static ToolRegistry createDefault(Path workspaceRoot) {
        Path normalizedRoot = workspaceRoot.toAbsolutePath().normalize();
        ToolRegistry registry = new ToolRegistry();
        registry.register(readFileTool(normalizedRoot));
        registry.register(writeFileTool(normalizedRoot));
        registry.register(editFileTool(normalizedRoot));
        registry.register(grepSearchTool(normalizedRoot));
        registry.register(listDirTool(normalizedRoot));
        registry.register(runBashTool(normalizedRoot));
        return registry;
    }

    /**
     * 路径沙箱校验：将相对路径解析到工作区内并规范化，拒绝 "../../" 目录逃逸攻击。
     */
    private static Path resolveSafePath(Path root, String relativePath) {
        Path resolved = root.resolve(relativePath).normalize();
        if (!resolved.startsWith(root)) {
            throw new IllegalArgumentException("Path escapes workspace root: " + relativePath);
        }
        return resolved;
    }

    /** 对过长的工具输出做截断保护，并附带被截断字符数提示。 */
    private static String truncate(String text) {
        if (text == null) {
            return "";
        }
        if (text.length() <= MAX_OUTPUT_CHARS) {
            return text;
        }
        return text.substring(0, MAX_OUTPUT_CHARS)
                + "\n...[truncated " + (text.length() - MAX_OUTPUT_CHARS) + " chars]";
    }

    /**
     * 构造 read_file 工具：读取工作区内 UTF-8 文本文件内容。
     *
     * @param root 规范化后的工作区根目录
     * @return AgentTool 实例
     */
    public static AgentTool readFileTool(final Path root) {
        return new AgentTool() {
            @Override
            public String name() {
                return "read_file";
            }

            @Override
            public String description() {
                return "Read UTF-8 text content of a file inside the workspace. Use for inspecting source code or docs.";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                Map<String, Object> props = new LinkedHashMap<String, Object>(2);
                props.put("path", stringProperty("Relative file path"));
                return objectSchema(props, Collections.singletonList("path"));
            }

            @Override
            public String validate(Map<String, Object> args) {
                Object p = args.get("path");
                if (!(p instanceof String) || ((String) p).trim().isEmpty()) {
                    return "Missing required non-empty string field 'path'";
                }
                return null;
            }

            @Override
            public String execute(Map<String, Object> args, CancelToken cancelToken) throws IOException {
                Path target = resolveSafePath(root, (String) args.get("path"));
                if (!Files.isRegularFile(target)) {
                    throw new IOException("File not found: " + args.get("path"));
                }
                byte[] bytes = Files.readAllBytes(target);
                return truncate(new String(bytes, StandardCharsets.UTF_8));
            }
        };
    }

    /**
     * 构造 write_file 工具：在工作区内创建或覆写 UTF-8 文本文件（自动创建父目录）。
     *
     * @param root 规范化后的工作区根目录
     * @return AgentTool 实例
     */
    public static AgentTool writeFileTool(final Path root) {
        return new AgentTool() {
            @Override
            public String name() {
                return "write_file";
            }

            @Override
            public String description() {
                return "Create or overwrite a UTF-8 file inside the workspace.";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                Map<String, Object> props = new LinkedHashMap<String, Object>(4);
                props.put("path", stringProperty("Relative file path"));
                props.put("content", stringProperty("Full file content"));
                return objectSchema(props, Arrays.asList("path", "content"));
            }

            @Override
            public String validate(Map<String, Object> args) {
                Object p = args.get("path");
                if (!(p instanceof String) || ((String) p).trim().isEmpty()) {
                    return "Missing required string field 'path'";
                }
                if (!(args.get("content") instanceof String)) {
                    return "Missing required string field 'content'";
                }
                return null;
            }

            @Override
            public String execute(Map<String, Object> args, CancelToken cancelToken) throws IOException {
                Path target = resolveSafePath(root, (String) args.get("path"));
                if (target.getParent() != null) {
                    Files.createDirectories(target.getParent());
                }
                String content = (String) args.get("content");
                Files.write(target, content.getBytes(StandardCharsets.UTF_8));
                return "Wrote " + content.length() + " chars to " + args.get("path");
            }
        };
    }

    /**
     * 构造 edit_file 工具：对工作区内已有文件进行精确局部文本替换（对应 Pi 原版 edit 工具）。
     *
     * 【安全设计】
     * 默认要求 old_text 在文件中唯一命中（出现 0 次或多次均拒绝修改并给出明确提示），
     * 防止模型凭模糊片段误改其他位置；确实需要批量替换时可显式传入 replace_all=true。
     *
     * @param root 规范化后的工作区根目录
     * @return AgentTool 实例
     */
    public static AgentTool editFileTool(final Path root) {
        return new AgentTool() {
            @Override
            public String name() {
                return "edit_file";
            }

            @Override
            public String description() {
                return "Replace exact text inside an existing UTF-8 file in the workspace. "
                        + "Prefer this over write_file for targeted edits. Fails if old_text is not found or matches multiple times unless replace_all=true.";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                Map<String, Object> props = new LinkedHashMap<String, Object>(8);
                props.put("path", stringProperty("Relative file path"));
                props.put("old_text", stringProperty("Exact existing text to replace"));
                props.put("new_text", stringProperty("Replacement text (may be empty to delete)"));
                props.put("replace_all", booleanProperty("Replace all occurrences when true (default false)"));
                return objectSchema(props, Arrays.asList("path", "old_text", "new_text"));
            }

            @Override
            public String validate(Map<String, Object> args) {
                Object p = args.get("path");
                if (!(p instanceof String) || ((String) p).trim().isEmpty()) {
                    return "Missing required non-empty string field 'path'";
                }
                Object oldText = args.get("old_text");
                if (!(oldText instanceof String) || ((String) oldText).isEmpty()) {
                    return "Missing required non-empty string field 'old_text'";
                }
                if (!(args.get("new_text") instanceof String)) {
                    return "Missing required string field 'new_text'";
                }
                return null;
            }

            @Override
            public String execute(Map<String, Object> args, CancelToken cancelToken) throws IOException {
                String relPath = (String) args.get("path");
                String oldText = (String) args.get("old_text");
                String newText = (String) args.get("new_text");
                boolean replaceAll = Boolean.TRUE.equals(args.get("replace_all"));

                Path target = resolveSafePath(root, relPath);
                if (!Files.isRegularFile(target)) {
                    throw new IOException("File not found: " + relPath);
                }

                // 统计 old_text 精确出现次数：
                // 0 次 -> 说明模型记错了文件内容，提示其先用 read_file 核对；
                // >1 次且未显式 replace_all=true -> 拒绝模糊替换，防止误改同名片段
                String original = new String(Files.readAllBytes(target), StandardCharsets.UTF_8);
                int occurrences = countOccurrences(original, oldText);
                if (occurrences == 0) {
                    throw new IllegalArgumentException(
                            "old_text not found in '" + relPath + "'. Use read_file to inspect exact content first.");
                }
                if (occurrences > 1 && !replaceAll) {
                    throw new IllegalArgumentException(
                            "old_text matched " + occurrences + " times in '" + relPath
                                    + "'. Provide more surrounding context for a unique match or pass replace_all=true.");
                }

                // 执行精确字面量替换（不用 String.replaceFirst，避免 old_text/new_text 含正则元字符 $ 或 \ 被误解析）
                String updated;
                int replacedCount;
                if (replaceAll) {
                    updated = original.replace(oldText, newText);
                    replacedCount = occurrences;
                } else {
                    int idx = original.indexOf(oldText);
                    updated = original.substring(0, idx) + newText + original.substring(idx + oldText.length());
                    replacedCount = 1;
                }

                Files.write(target, updated.getBytes(StandardCharsets.UTF_8));
                return "Edited '" + relPath + "': replaced " + replacedCount + " occurrence(s) ("
                        + original.length() + " -> " + updated.length() + " chars).";
            }
        };
    }

    /**
     * 构造 grep_search 工具：在工作区内按正则表达式递归搜索文本内容（对应 Pi 原版 grep 工具）。
     *
     * 【性能与安全设计】
     * 自动跳过 .git / target / node_modules 等非源码目录及二进制文件，
     * 返回标准 "relativePath:lineNumber: line" 格式，支持 ignore_case 与 max_results 限流。
     *
     * @param root 规范化后的工作区根目录
     * @return AgentTool 实例
     */
    public static AgentTool grepSearchTool(final Path root) {
        return new AgentTool() {
            @Override
            public String name() {
                return "grep_search";
            }

            @Override
            public String description() {
                return "Search file contents in the workspace using a regular expression. "
                        + "Returns matching lines in 'path:line: content' format.";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                Map<String, Object> props = new LinkedHashMap<String, Object>(8);
                props.put("pattern", stringProperty("Regular expression pattern to search for"));
                props.put("path", stringProperty("Optional relative file or directory path (default '.')"));
                props.put("ignore_case", booleanProperty("Case-insensitive search when true (default false)"));
                props.put("max_results", integerProperty("Maximum matching lines to return (default 50, max 200)"));
                return objectSchema(props, Collections.singletonList("pattern"));
            }

            @Override
            public String validate(Map<String, Object> args) {
                Object pattern = args.get("pattern");
                if (!(pattern instanceof String) || ((String) pattern).isEmpty()) {
                    return "Missing required non-empty string field 'pattern'";
                }
                return null;
            }

            @Override
            public String execute(Map<String, Object> args, final CancelToken cancelToken) throws IOException {
                String patternText = (String) args.get("pattern");
                Object rawPath = args.get("path");
                String relPath = (rawPath instanceof String && !((String) rawPath).trim().isEmpty())
                        ? (String) rawPath
                        : ".";
                boolean ignoreCase = Boolean.TRUE.equals(args.get("ignore_case"));
                final int maxResults = resolveMaxResults(args.get("max_results"));

                int flags = ignoreCase ? Pattern.CASE_INSENSITIVE : 0;
                final Pattern compiled;
                try {
                    compiled = Pattern.compile(patternText, flags);
                } catch (PatternSyntaxException e) {
                    throw new IllegalArgumentException("Invalid regex pattern: " + e.getMessage());
                }

                Path startPath = resolveSafePath(root, relPath);
                if (!Files.exists(startPath)) {
                    throw new IOException("Path not found: " + relPath);
                }

                final List<String> matches = new ArrayList<String>();
                final boolean[] truncated = new boolean[] {false};

                if (Files.isRegularFile(startPath)) {
                    searchSingleFile(root, startPath, compiled, maxResults, matches, truncated);
                } else {
                    Files.walkFileTree(startPath, new SimpleFileVisitor<Path>() {
                        @Override
                        public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                            if (cancelToken != null && cancelToken.isCancelled()) {
                                return FileVisitResult.TERMINATE;
                            }
                            if (!dir.equals(startPath)) {
                                String dirName = dir.getFileName() == null ? "" : dir.getFileName().toString();
                                if (GREP_IGNORED_DIRS.contains(dirName)) {
                                    return FileVisitResult.SKIP_SUBTREE;
                                }
                            }
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                            if (cancelToken != null && cancelToken.isCancelled()) {
                                return FileVisitResult.TERMINATE;
                            }
                            searchSingleFile(root, file, compiled, maxResults, matches, truncated);
                            return truncated[0] ? FileVisitResult.TERMINATE : FileVisitResult.CONTINUE;
                        }
                    });
                }

                if (matches.isEmpty()) {
                    return "No matches found for pattern: " + patternText;
                }
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < matches.size(); i++) {
                    if (i > 0) {
                        sb.append("\n");
                    }
                    sb.append(matches.get(i));
                }
                if (truncated[0]) {
                    sb.append("\n...[reached max_results=").append(maxResults).append("]");
                }
                return truncate(sb.toString());
            }
        };
    }

    /** 统计子串在文本中的非重叠出现次数。 */
    private static int countOccurrences(String text, String target) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(target, idx)) != -1) {
            count++;
            idx += target.length();
        }
        return count;
    }

    /** 解析并限幅 grep_search 的 max_results 参数。 */
    private static int resolveMaxResults(Object raw) {
        if (raw instanceof Number) {
            int val = ((Number) raw).intValue();
            if (val > 0) {
                return Math.min(val, MAX_GREP_RESULTS_LIMIT);
            }
        }
        return DEFAULT_GREP_MAX_RESULTS;
    }

    /** 在单个文本文件中逐行匹配正则，跳过二进制文件与不可读文件。 */
    private static void searchSingleFile(
            Path root,
            Path file,
            Pattern pattern,
            int maxResults,
            List<String> matches,
            boolean[] truncated
    ) {
        try {
            byte[] bytes = Files.readAllBytes(file);
            // 探测前 512 字节是否含 NUL 字节，快速过滤图片、jar、class 等二进制文件
            if (isLikelyBinary(bytes)) {
                return;
            }
            String content = new String(bytes, StandardCharsets.UTF_8);
            // 统一转为 POSIX 斜杠路径，避免 Windows/macOS 路径展示不一致
            String rel = root.relativize(file).toString().replace('\\', '/');
            String[] lines = content.split("\r?\n", -1);
            for (int i = 0; i < lines.length; i++) {
                Matcher m = pattern.matcher(lines[i]);
                if (m.find()) {
                    // 达到 max_results 上限立刻标记截断并提前停止扫描，控制返回 Token 量
                    if (matches.size() >= maxResults) {
                        truncated[0] = true;
                        return;
                    }
                    String lineText = lines[i];
                    if (lineText.length() > MAX_GREP_LINE_CHARS) {
                        lineText = lineText.substring(0, MAX_GREP_LINE_CHARS) + "...";
                    }
                    matches.add(rel + ":" + (i + 1) + ": " + lineText);
                }
            }
        } catch (IOException ignored) {
            // 个别无权限或临时消失的文件直接跳过，不中断整棵目录树搜索
        }
    }

    /** 探测前 512 字节是否含 NUL 字节，快速过滤二进制文件。 */
    private static boolean isLikelyBinary(byte[] bytes) {
        int limit = Math.min(bytes.length, BINARY_PROBE_BYTES);
        for (int i = 0; i < limit; i++) {
            if (bytes[i] == 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 构造 list_dir 工具：列出工作区内指定相对目录的子文件与子目录。
     *
     * @param root 规范化后的工作区根目录
     * @return AgentTool 实例
     */
    public static AgentTool listDirTool(final Path root) {
        return new AgentTool() {
            @Override
            public String name() {
                return "list_dir";
            }

            @Override
            public String description() {
                return "List files and directories under a relative path (defaults to workspace root '.').";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                Map<String, Object> props = new LinkedHashMap<String, Object>(2);
                props.put("path", stringProperty("Relative directory path"));
                return objectSchema(props, null);
            }

            @Override
            public String execute(Map<String, Object> args, CancelToken cancelToken) throws IOException {
                Object rawPath = args.get("path");
                String rel = (rawPath instanceof String && !((String) rawPath).trim().isEmpty())
                        ? (String) rawPath
                        : ".";
                Path dir = resolveSafePath(root, rel);
                if (!Files.isDirectory(dir)) {
                    throw new IOException("Not a directory: " + rel);
                }
                try (Stream<Path> stream = Files.list(dir)) {
                    return stream.sorted()
                            .map(p -> p.getFileName().toString() + (Files.isDirectory(p) ? "/" : ""))
                            .collect(Collectors.joining("\n"));
                }
            }
        };
    }

    /**
     * 构造 run_bash 工具：在工作区内执行 Shell 命令，支持 30 秒超时熔断与 CancelToken 强杀子进程树。
     *
     * @param root 规范化后的工作区根目录
     * @return AgentTool 实例
     */
    public static AgentTool runBashTool(final Path root) {
        return new AgentTool() {
            @Override
            public String name() {
                return "run_bash";
            }

            @Override
            public String description() {
                return "Execute a shell command inside the workspace with 30s timeout and cancellation support.";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                Map<String, Object> props = new LinkedHashMap<String, Object>(2);
                props.put("command", stringProperty("Shell command to run"));
                return objectSchema(props, Collections.singletonList("command"));
            }

            @Override
            public String validate(Map<String, Object> args) {
                Object c = args.get("command");
                if (!(c instanceof String) || ((String) c).trim().isEmpty()) {
                    return "Missing required non-empty string field 'command'";
                }
                return null;
            }

            @Override
            public String execute(Map<String, Object> args, CancelToken cancelToken) throws Exception {
                String cmd = (String) args.get("command");
                ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", cmd);
                pb.directory(root.toFile());
                // 将 stderr 合并到 stdout，避免缓冲区阻塞且方便模型一次看到完整报错
                pb.redirectErrorStream(true);
                final Process process = pb.start();

                // 绑定取消令牌：用户 /abort 时先杀后代进程树再杀父进程，防止留下孤儿进程
                if (cancelToken != null) {
                    cancelToken.onCancel(new Runnable() {
                        @Override
                        public void run() {
                            destroyProcessTree(process);
                        }
                    });
                }

                boolean finished = process.waitFor(BASH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                if (!finished) {
                    destroyProcessTree(process);
                    throw new RuntimeException("Command timed out after " + BASH_TIMEOUT_SECONDS + "s");
                }
                if (cancelToken != null && cancelToken.isCancelled()) {
                    throw new RuntimeException("Command cancelled by user");
                }
                String out = readAllUtf8(process.getInputStream());
                return "exit_code=" + process.exitValue() + "\n" + truncate(out);
            }
        };
    }

    /** 强杀子进程及其所有后代进程。 */
    private static void destroyProcessTree(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    private static Map<String, Object> stringProperty(String description) {
        Map<String, Object> prop = new LinkedHashMap<String, Object>(2);
        prop.put("type", "string");
        prop.put("description", description);
        return prop;
    }

    private static Map<String, Object> booleanProperty(String description) {
        Map<String, Object> prop = new LinkedHashMap<String, Object>(2);
        prop.put("type", "boolean");
        prop.put("description", description);
        return prop;
    }

    private static Map<String, Object> integerProperty(String description) {
        Map<String, Object> prop = new LinkedHashMap<String, Object>(2);
        prop.put("type", "integer");
        prop.put("description", description);
        return prop;
    }

    private static Map<String, Object> objectSchema(Map<String, Object> properties, java.util.List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<String, Object>(4);
        schema.put("type", "object");
        schema.put("properties", properties);
        if (required != null && !required.isEmpty()) {
            schema.put("required", required);
        }
        return schema;
    }

    private static String readAllUtf8(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[READ_BUFFER_SIZE];
        int len;
        while ((len = in.read(buffer)) != -1) {
            out.write(buffer, 0, len);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
