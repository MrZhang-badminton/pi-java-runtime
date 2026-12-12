# 能力清单与Pi原版逻辑对齐说明

## 摘要

`pi-java-runtime` 已实现 6 项核心能力，已落地模块的内部逻辑与原版 Pi 高度对齐。本文聚焦模型配置、现有能力与核心算法对齐度，不覆盖原版 Pi 的 TUI、插件及多厂商协议细节。配置修改见第 1 节，能力全貌见第 2 节，逻辑对齐与差异见第 3、4 节。建议先看 [3、与原版 Pi 的核心逻辑对齐度](#3与原版-pi-的核心逻辑对齐度)。

> 对照基准：本项目路径 `projects/pi-java-runtime`，原版 Pi 源码路径 `repos/pi`。文档内容均基于当前代码实测核对。

## 目录

- [1、模型配置与运行入口](#1模型配置与运行入口) — 模型配置位置、读取优先级及 CLI 启动方式。
- [2、当前已具备的 6 项核心能力](#2当前已具备的-6-项核心能力) — 主循环、流式接入、工具、压缩、会话与 CLI 能力清单。
- [3、与原版 Pi 的核心逻辑对齐度](#3与原版-pi-的核心逻辑对齐度) — 已实现 4 大模块的逐项逻辑对齐与 3 处细微差异。
- [4、相比原版 Pi 刻意精简的外围能力](#4相比原版-pi-刻意精简的外围能力) — 原版生产级外围能力与当前 Java 精简版的边界对照。

---

## 1、模型配置与运行入口

模型配置集中在根目录 `.env` 文件与 `PiCliApp.java` 中，读取优先级严格为 **系统环境变量 > `.env` 文件 > 代码默认值**。

### 1.1 配置文件与支持参数

项目根目录 `.env` 负责提供默认运行参数，支持以下 4 个核心配置项：

| 配置项 | 默认值（代码兜底） | 说明 |
| :--- | :--- | :--- |
| `PI_API_KEY` | 兜底读 `OPENAI_API_KEY` | 大模型 API Key，未配置时提示退出 |
| `PI_BASE_URL` | `https://api.openai.com/v1` | OpenAI 兼容接口地址（如 DeepSeek、Qwen、Ollama） |
| `PI_MODEL` | `gpt-4o-mini` | 目标模型名称 |
| `PI_CONTEXT_WINDOW` | `128000` | 上下文窗口大小，用于触发自动压缩判定 |

### 1.2 代码读取与请求组装位置

配置读取与 HTTP 调用分离在两个类中，链路清晰且无框架黑盒：

- **配置加载**：`src/main/java/com/pi/runtime/cli/PiCliApp.java`（`main()` 与 `configValue()`）解析 `.env` 与环境变量，并初始化 `OpenAiCompatibleLlmClient` 和 `Agent`。
- **请求组装**：`src/main/java/com/pi/runtime/llm/OpenAiCompatibleLlmClient.java`（`buildRequestBody()`）将 `model`、`messages`、`tools` 与 `stream=true` 写入 `/chat/completions` 请求体。
- **临时覆盖**：启动时可直接用环境变量覆盖 `.env`：

```bash
PI_API_KEY=sk-xxx PI_BASE_URL=https://api.deepseek.com/v1 PI_MODEL=deepseek-chat mvn exec:java
```

---

## 2、当前已具备的 6 项核心能力

本项目基于 Java 21 零框架实现（仅依赖 Jackson、JUnit 5 与原生 `HttpClient`），已覆盖 Coding Agent 从对话循环到会话持久化的完整最小闭环。

1. **双层 Agent 主循环与运行控制**（`core/Agent.java`、`core/AgentLoop.java`）
   - 内层循环驱动 `LLM -> 工具执行 -> 回灌观察 -> 中途插话（/steer）`；外层循环在当前任务收工后消费 `follow-up` 排队任务（`/followup`）。
   - 基于 `model/CancelToken.java` 实现协作式取消（`/abort`），可随时中断流式 HTTP 与运行中的子进程。
   - 内置步数上限熔断（默认 20 步）、死循环拦截（相同工具+参数连续 3 次）与 `stopReason == LENGTH` 截断保护。
   - 通过 `subscribe(AgentEvent)` 向外发射标准事件流，内核与 UI/存储完全解耦。
2. **原生 SSE 流式大模型接入**（`llm/OpenAiCompatibleLlmClient.java`）
   - 兼容任意 OpenAI `/chat/completions` 接口，支持 SSE 流式文本输出、Tool Calling 增量解析、Token `usage` 回传以及 `CancelToken` 断流。
3. **内置 Coding 工具集与自纠错机制**（`tool/BuiltInTools.java`、`tool/ToolRegistry.java`）
   - 提供 4 个核心工具：`read_file`、`write_file`、`list_dir`、`run_bash`。
   - 路径解析强制限制在工作区根目录内，防止目录逃逸；工具输出超过 8000 字符自动截断。
   - 参数校验失败或执行抛异常不会崩溃，而是包装为可读 `ERROR` 回灌模型实现自纠错；`run_bash` 取消时强杀子进程树。
4. **上下文自动/手动压缩引擎**（`compaction/ContextCompactor.java`）
   - 混合 Token 估算（优先采用真实 `usage.totalTokens` + 后续消息 `chars/4`），每轮结束超阈值自动压缩，也支持 `/compact` 手动触发。
   - 切点严格避开 `TOOL_RESULT`、支持超长单轮 `Split Turn` 双摘要、支持多次压缩增量更新，并由代码确定性提取已读/已改文件清单附在摘要末尾。
5. **树形会话持久化与历史分支**（`session/TreeSessionManager.java`）
   - 以追加写 JSONL（默认 `.pi-java/session.jsonl`）持久化对话，每条记录带 `id` 与 `parentId` 构成提交树。
   - 压缩时不删旧记录，而是追加 `COMPACTION` 节点；支持 `/tree` 查看会话树、`/branch <id>` 回到历史任意节点开新分支。
6. **CLI 交互、离线演示与单元测试**（`cli/PiCliApp.java`、`src/test/`）
   - 支持异步交互模式（运行中可用 `/abort`、`/steer`、`/followup`、`/compact`、`/tree`、`/branch`、`/exit`）、单次模式（`--once`）及免 API Key 离线演示（`--demo`）。
   - 包含 `AgentLoopTest`、`ContextCompactorTest`、`TreeSessionManagerTest` 三套核心单测。

---

## 3、与原版 Pi 的核心逻辑对齐度

就 Java 版已实现的 4 大核心模块而言，内部算法、数据结构与边界条件均与原版 `repos/pi` 高度对齐，仅存在 3 处细微实现差异。

### 3.1 高度对齐的 4 大核心模块

| 核心模块 | Java 实现 | 原版 Pi 对应文件 | 对齐的核心逻辑 |
| :--- | :--- | :--- | :--- |
| **双层主循环** | `core/AgentLoop.java` | `packages/agent/src/agent-loop.ts` | 外层 `follow-up` + 内层 `toolCall / steering` 双循环、`stopReason == LENGTH` 整批跳过工具、标准事件生命周期顺序 |
| **上下文压缩** | `compaction/ContextCompactor.java` | `packages/agent/src/harness/compaction/compaction.ts` | 混合 Token 估算、`findValidCutPoints` 排除 `TOOL_RESULT`、`findCutPoint` 倒序累加与 `isSplitTurn` 向前定位 `USER`、增量复用 `previousSummary + retainedTail`、6 段式摘要 Prompt 与代码硬提取文件清单 |
| **树形会话** | `session/TreeSessionManager.java` | `packages/coding-agent/src/core/session-manager.ts` | 追加写 JSONL、`id/parentId` 树形拓扑、追加 `COMPACTION` 节点、`buildContextMessages()` 从最后一条压缩节点重建上下文、`branchFrom()` 分支切换 |
| **工具与取消** | `tool/ToolRegistry.java`、`model/CancelToken.java` | `packages/coding-agent/src/core/tools/` | 参数校验/异常转 `toolResult` 回灌自纠错、取消令牌级联中止 HTTP 流与子进程 |

### 3.2 已实现模块中的 3 处细微差异

以下 3 处差异属于教学保护或单协议简化，不影响主干机制理解：

1. **内置硬熔断护栏**：`AgentLoop.java` 直接内置了 `maxSteps`（20 步）与 `maxIdenticalToolCalls`（相同调用连续 3 次拦截）；原版 `agent-loop.ts` 不硬编码这两项，而是交由外层 `shouldStopAfterTurn` 等钩子控制。
2. **多工具串行执行**：Java 版对一轮内的多个 `toolCalls` 按顺序串行执行；原版支持并行/串行策略，且支持在多工具执行间隙响应 `steering`。
3. **`disableCache` 标记未在传输层生效**：`ContextCompactor.java` 照原版意图传入了 `disableCache = true`，但 `OpenAiCompatibleLlmClient.java` 走通用 `/chat/completions` 协议，未将该字段写入请求体（原版在 Anthropic 等厂商适配器中生效）。

---

## 4、相比原版 Pi 刻意精简的外围能力

为保持零框架与单步调试可读性，Java 版主动裁剪了原版 Pi 的生产级外围生态；如需扩展至生产可用，可按此表逐项补齐。

| 维度 | 原版 Pi（`repos/pi`） | Java 版（`pi-java-runtime`） |
| :--- | :--- | :--- |
| **主循环扩展点** | 支持 `transformContext`、`convertToLlm`、`prepareNextTurn`（动态切模型/思考深度）、`shouldStopAfterTurn`、`agentLoopContinue` 续跑 | 去掉了钩子与续跑入口，上下文直接发给 LLM |
| **工具生态** | 支持 `edit` 局部替换、`grep`/`find`、工具流式输出（`onUpdate`）与 `beforeToolCall/afterToolCall` 钩子 | 仅保留 4 个基础工具，无局部 `edit` 与工具钩子 |
| **模型协议适配** | `@earendil-works/pi-ai` 独立多厂商适配层（Anthropic、OpenAI、Gemini、Bedrock 等），含 Thinking/Reasoning、Prompt Cache、指数退避重试 | 单一 OpenAI `/chat/completions` 流式客户端，无自动重试与 Reasoning 块 |
| **会话与溢出恢复** | 支持 `branch_summary` 分支摘要、多 Session 管理、标签书签，以及 Context Overflow 报错后自动压缩续跑 | 单文件 JSONL，仅 `MESSAGE` / `COMPACTION` 两类节点，仅在每轮结束后同步检查压缩 |
| **交互与扩展系统** | 完整 TUI 界面、RPC/SDK 模式、Extension 插件、Skills 与自定义命令 | 极简 `Scanner` 命令行交互 |
