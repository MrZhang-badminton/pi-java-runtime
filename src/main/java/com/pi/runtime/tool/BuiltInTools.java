package com.pi.runtime.tool;

import com.pi.runtime.model.CancelToken;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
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

    private BuiltInTools() {
    }

    /**
     * 创建包含全部 4 个内置工具的默认工具注册表。
     *
     * @param workspaceRoot 工作区根目录（所有文件读写与命令执行均被限制在此目录内）
     * @return 已注册默认工具的 ToolRegistry
     */
    public static ToolRegistry createDefault(Path workspaceRoot) {
        Path normalizedRoot = workspaceRoot.toAbsolutePath().normalize();
        ToolRegistry registry = new ToolRegistry();
        registry.register(readFileTool(normalizedRoot));
        registry.register(writeFileTool(normalizedRoot));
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
