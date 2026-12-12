# pi-java-runtime

基于 Pi（`repos/pi`）核心 Agent Runtime 用 **Java 21** 重写的极简可运行版本，零框架黑盒（仅依赖 Jackson + JUnit 5，流式请求直接用 Java 21 原生 `HttpClient`），专为后端工程师单步 Debug 与研究 Agent 运行时内核打造。

## Pi TypeScript ↔ Java 文件对照

| Pi 原版路径（`repos/pi/`） | 本工程 Java 实现 | 核心机制 |
| :--- | :--- | :--- |
| `packages/agent/src/agent-loop.ts` | `core/AgentLoop.java` | 双层主循环（内层 `toolCall + steering` / 外层 `followUp`）、截断保护、死循环熔断、事件发射 |
| `packages/agent/src/agent.ts` | `core/Agent.java` | 有状态封装、`prompt()` / `steer()` / `followUp()` / `abort()`、订阅机制 |
| `packages/agent/src/harness/compaction/compaction.ts` | `compaction/ContextCompactor.java` | 混合 Token 估算、避开 `TOOL_RESULT` 安全切点、`Split Turn` 双摘要、代码硬提取文件清单、增量压缩 |
| `packages/coding-agent/src/core/session-manager.ts` | `session/TreeSessionManager.java` | 追加写树形 JSONL（`id / parentId`）、`CompactionEntry + retainedTail` 上下文重建、`branchFrom()` 分支 |
| `packages/ai/src/compat.ts` | `llm/OpenAiCompatibleLlmClient.java` | 原生 SSE 流式客户端（兼容 OpenAI / DeepSeek / Qwen / Ollama），支持 `CancelToken` 秒断流 |
| `packages/coding-agent/src/core/tools/` | `tool/BuiltInTools.java` + `ToolRegistry.java` | `read_file` / `write_file` / `list_dir` / `run_bash`（含进程树强杀与参数报错回灌自纠错） |

## 快速运行

### 1. 运行全部单测（无需 API Key）

```bash
cd pi-java-runtime
mvn test
```

### 2. 离线演示模式（无需 API Key，完整演示工具报错自纠错 + 压缩 + 树形会话）

```bash
mvn exec:java -Dexec.args="--demo"
```

### 3. 接真实大模型运行（支持任意 OpenAI 兼容接口）

```bash
PI_API_KEY=sk-xxx \
PI_BASE_URL=https://api.deepseek.com/v1 \
PI_MODEL=deepseek-chat \
mvn exec:java
```

运行中可用交互命令：
- `/abort`：随时打断正在流式输出或执行中的 `bash` 命令
- `/steer <内容>`：Agent 运行中途实时插话纠偏
- `/followup <内容>`：排队等当前任务收工后自动续跑
- `/compact`：手动触发上下文压缩
- `/tree` / `/branch <id>`：查看会话树并从历史任意节点开分支

## IDEA 单步调试推荐断点

1. `AgentLoop.java` 的 `run()`：观察外层 `followUp` 与内层 `toolCall + steering` 双循环。
2. `ToolRegistry.java` 的 `executeSafely()`：观察参数校验失败如何转成可读 `ERROR` 回灌模型自纠错。
3. `ContextCompactor.java` 的 `findCutPoint()` 与 `prepareCompaction()`：观察切点如何避开 `TOOL_RESULT` 以及 `isSplitTurn` 如何触发。
