package com.pi.runtime.tool;

import com.pi.runtime.model.CancelToken;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Four built-in Coding Agent tools mirroring Pi's core tools:
 * read_file, write_file, list_dir, run_bash (with CancelToken subprocess kill & output truncation).
 */
public final class BuiltInTools {
    private static final int MAX_OUTPUT_CHARS = 8000;

    private BuiltInTools() {}

    public static ToolRegistry createDefault(Path workspaceRoot) {
        Path normalizedRoot = workspaceRoot.toAbsolutePath().normalize();
        ToolRegistry registry = new ToolRegistry();
        registry.register(readFileTool(normalizedRoot));
        registry.register(writeFileTool(normalizedRoot));
        registry.register(listDirTool(normalizedRoot));
        registry.register(runBashTool(normalizedRoot));
        return registry;
    }

    private static Path resolveSafePath(Path root, String relativePath) {
        Path resolved = root.resolve(relativePath).normalize();
        if (!resolved.startsWith(root)) {
            throw new IllegalArgumentException("Path escapes workspace root: " + relativePath);
        }
        return resolved;
    }

    private static String truncate(String text) {
        if (text == null || text.length() <= MAX_OUTPUT_CHARS) {
            return text == null ? "" : text;
        }
        return text.substring(0, MAX_OUTPUT_CHARS)
                + "\n...[truncated " + (text.length() - MAX_OUTPUT_CHARS) + " chars]";
    }

    public static AgentTool readFileTool(Path root) {
        return new AgentTool() {
            @Override
            public String name() { return "read_file"; }

            @Override
            public String description() {
                return "Read UTF-8 text content of a file inside the workspace. Use for inspecting source code or docs.";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                return Map.of(
                        "type", "object",
                        "properties", Map.of("path", Map.of("type", "string", "description", "Relative file path")),
                        "required", List.of("path")
                );
            }

            @Override
            public String validate(Map<String, Object> args) {
                Object p = args.get("path");
                if (!(p instanceof String s) || s.isBlank()) {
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
                return truncate(Files.readString(target, StandardCharsets.UTF_8));
            }
        };
    }

    public static AgentTool writeFileTool(Path root) {
        return new AgentTool() {
            @Override
            public String name() { return "write_file"; }

            @Override
            public String description() {
                return "Create or overwrite a UTF-8 file inside the workspace.";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                return Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "path", Map.of("type", "string", "description", "Relative file path"),
                                "content", Map.of("type", "string", "description", "Full file content")
                        ),
                        "required", List.of("path", "content")
                );
            }

            @Override
            public String validate(Map<String, Object> args) {
                if (!(args.get("path") instanceof String p) || p.isBlank()) {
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
                Files.writeString(target, content, StandardCharsets.UTF_8);
                return "Wrote " + content.length() + " chars to " + args.get("path");
            }
        };
    }

    public static AgentTool listDirTool(Path root) {
        return new AgentTool() {
            @Override
            public String name() { return "list_dir"; }

            @Override
            public String description() {
                return "List files and directories under a relative path (defaults to workspace root '.').";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                return Map.of(
                        "type", "object",
                        "properties", Map.of("path", Map.of("type", "string", "description", "Relative directory path"))
                );
            }

            @Override
            public String execute(Map<String, Object> args, CancelToken cancelToken) throws IOException {
                String rel = args.get("path") instanceof String s && !s.isBlank() ? s : ".";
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

    public static AgentTool runBashTool(Path root) {
        return new AgentTool() {
            @Override
            public String name() { return "run_bash"; }

            @Override
            public String description() {
                return "Execute a shell command inside the workspace with 30s timeout and cancellation support.";
            }

            @Override
            public Map<String, Object> parametersSchema() {
                return Map.of(
                        "type", "object",
                        "properties", Map.of("command", Map.of("type", "string", "description", "Shell command to run")),
                        "required", List.of("command")
                );
            }

            @Override
            public String validate(Map<String, Object> args) {
                if (!(args.get("command") instanceof String c) || c.isBlank()) {
                    return "Missing required non-empty string field 'command'";
                }
                return null;
            }

            @Override
            public String execute(Map<String, Object> args, CancelToken cancelToken) throws Exception {
                String cmd = (String) args.get("command");
                ProcessBuilder pb = new ProcessBuilder("/bin/sh", "-c", cmd);
                pb.directory(root.toFile());
                pb.redirectErrorStream(true);
                Process process = pb.start();

                if (cancelToken != null) {
                    cancelToken.onCancel(() -> {
                        process.descendants().forEach(ProcessHandle::destroyForcibly);
                        process.destroyForcibly();
                    });
                }

                boolean finished = process.waitFor(30, TimeUnit.SECONDS);
                if (!finished) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                    throw new RuntimeException("Command timed out after 30s");
                }
                if (cancelToken != null && cancelToken.isCancelled()) {
                    throw new RuntimeException("Command cancelled by user");
                }
                String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                return "exit_code=" + process.exitValue() + "\n" + truncate(out);
            }
        };
    }
}
