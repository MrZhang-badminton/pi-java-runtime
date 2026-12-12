package com.pi.runtime.tool;

import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuiltInToolsTest {

    @Test
    void editFileReplacesUniqueMatchAndRejectsAmbiguousMatch(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("Demo.java");
        Files.write(file, "foo\nbar\nfoo\n".getBytes(StandardCharsets.UTF_8));

        ToolRegistry registry = BuiltInTools.createDefault(tempDir);

        // 1. 唯一匹配 bar -> baz 成功
        Map<String, Object> uniqueArgs = new LinkedHashMap<String, Object>(4);
        uniqueArgs.put("path", "Demo.java");
        uniqueArgs.put("old_text", "bar");
        uniqueArgs.put("new_text", "baz");
        AgentMessage okRes = registry.executeSafely(
                new AgentMessage.ToolCall("tc-1", "edit_file", uniqueArgs), new CancelToken());
        assertFalse(okRes.isError());
        assertEquals("foo\nbaz\nfoo\n", new String(Files.readAllBytes(file), StandardCharsets.UTF_8));

        // 2. 多处匹配 foo 且未传 replace_all=true -> 拒绝模糊替换
        Map<String, Object> ambiguousArgs = new LinkedHashMap<String, Object>(4);
        ambiguousArgs.put("path", "Demo.java");
        ambiguousArgs.put("old_text", "foo");
        ambiguousArgs.put("new_text", "qux");
        AgentMessage errRes = registry.executeSafely(
                new AgentMessage.ToolCall("tc-2", "edit_file", ambiguousArgs), new CancelToken());
        assertTrue(errRes.isError());
        assertTrue(errRes.getText().contains("matched 2 times"));

        // 3. 显式传 replace_all=true -> 全部替换成功
        ambiguousArgs.put("replace_all", Boolean.TRUE);
        AgentMessage allRes = registry.executeSafely(
                new AgentMessage.ToolCall("tc-3", "edit_file", ambiguousArgs), new CancelToken());
        assertFalse(allRes.isError());
        assertEquals("qux\nbaz\nqux\n", new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
    }

    @Test
    void grepSearchMatchesRegexSkipsIgnoredDirsAndBinaryFiles(@TempDir Path tempDir) throws Exception {
        Path srcDir = tempDir.resolve("src");
        Path targetDir = tempDir.resolve("target");
        Files.createDirectories(srcDir);
        Files.createDirectories(targetDir);

        Files.write(srcDir.resolve("App.java"), "public class App {\n  // TODO fix bug\n}\n".getBytes(StandardCharsets.UTF_8));
        // target 目录应自动跳过
        Files.write(targetDir.resolve("Gen.java"), "// TODO ignored\n".getBytes(StandardCharsets.UTF_8));
        // 含 NUL 字节的二进制文件应自动跳过
        Files.write(srcDir.resolve("bin.dat"), new byte[] {0, 1, 2, 'T', 'O', 'D', 'O'});

        ToolRegistry registry = BuiltInTools.createDefault(tempDir);

        Map<String, Object> args = new LinkedHashMap<String, Object>(4);
        args.put("pattern", "todo\\s+fix");
        args.put("ignore_case", Boolean.TRUE);
        AgentMessage res = registry.executeSafely(
                new AgentMessage.ToolCall("tc-grep", "grep_search", args), new CancelToken());

        assertFalse(res.isError());
        assertTrue(res.getText().contains("src/App.java:2:"));
        assertFalse(res.getText().contains("target/Gen.java"));
        assertFalse(res.getText().contains("bin.dat"));
    }
}
