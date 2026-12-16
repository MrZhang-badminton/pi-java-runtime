# 03、Java版与Pi原版能力对照

## 摘要

两版都用双层循环驱动工具调用和排队消息。
工具并发、队列消费和压缩记录的实现不同。
本篇只对照本地源码，不判断线上模型的可用性。
先看[同一批工具的执行顺序](#1同一批工具如何执行)，再查会话和模型差异。

> 对照日期为 2026-12-17。Java 链接指向本项目，TypeScript 链接指向同一工作区的 `repos/pi`，基准提交为 `368e013de`。行号包含本地注释。单独克隆 Java 仓库时，可在 Pi 仓库的 `packages/` 下按对应文件名和方法名查找。

## 目录

- [1、同一批工具如何执行](#1同一批工具如何执行)　比较串并行、结果顺序、插话和终止条件。
- [2、同一段历史如何压缩和恢复](#2同一段历史如何压缩和恢复)　比较触发条件、压缩节点和分支重建。
- [3、模型协议和工具有哪些差异](#3模型协议和工具有哪些差异)　核对协议适配、缓存、工具和扩展接口。
- [4、哪些行为已有验证](#4哪些行为已有验证)　区分可重复测试、源码对照和未验证的能力。

---

## 1、同一批工具如何执行

**先看一个容易误判的场景。** 模型一次返回 A、B 两个工具调用，执行 A 时用户发来“换个方向”。在两版的正常路径中，Steering 都要等这批工具处理完，才会进入下一次请求。它无法阻止 B。原版还可能在 A 结束前就启动 B。

```text
Java 串行示例
执行 A（收到插话）→ 执行 B → 写回 A、B 的结果 → 注入插话 → 再调模型

Pi 并行示例
启动 A、B → B 先完成 → A 后完成 → 按 A、B 顺序写回 → 注入插话 → 再调模型
```

| 行为 | Java 版 | Pi 本地原版 |
|---|---|---|
| 调度工具 | [逐个执行](../src/main/java/com/pi/runtime/core/AgentLoop.java#L350)，再把本批结果写入上下文 | [默认并行](../../../repos/pi/packages/agent/src/agent-loop.ts#L428)。全局指定串行或任一工具要求串行，则整批串行。并行时按[调用顺序回填](../../../repos/pi/packages/agent/src/agent-loop.ts#L551) |
| 消费队列 | [每次排空队列](../src/main/java/com/pi/runtime/core/Agent.java#L364)。进入循环先取 Steering，轮末再取，内层正常结束才取 Follow-up | [轮末轮询](../../../repos/pi/packages/agent/src/agent-loop.ts#L266)时机相近。两类队列[默认每次取一条](../../../repos/pi/packages/agent/src/agent.ts#L232)，也能配置为全部取出 |
| 输出被截断 | [LENGTH 且有工具调用](../src/main/java/com/pi/runtime/core/AgentLoop.java#L337)时整批跳过，按调用 ID 生成错误结果 | [length 分支](../../../repos/pi/packages/agent/src/agent-loop.ts#L218)同样拒绝整批。两版均将 `error` 和 `aborted` 单独处理 |
| 步数与重复调用 | [默认限制](../src/main/java/com/pi/runtime/core/Agent.java#L32)为每次 `executeLoop` 最多 20 步，主循环每次请求的默认输出预算为 4096 Token，适配器还会按模型上限取较小值。同一签名第 3 次起返回拦截结果 | [runLoop](../../../repos/pi/packages/agent/src/agent-loop.ts#L157) 没有这组固定限制。应用可用 [shouldStopAfterTurn](../../../repos/pi/packages/agent/src/agent-loop.ts#L255) 在轮末停止运行 |
| 工具主动结束 | [是否继续](../src/main/java/com/pi/runtime/core/AgentLoop.java#L389)取决于有无工具结果和待注入消息，工具返回值没有批次终止字段 | [shouldTerminateToolBatch](../../../repos/pi/packages/agent/src/agent-loop.ts#L595) 要求非空批次的所有已完成结果均声明 `terminate: true`，才跳过工具触发的自动续跑。待处理消息仍可能让循环继续 |
| 扩展时机 | 支持[请求前变换上下文](../src/main/java/com/pi/runtime/core/AgentLoop.java#L419)和[复用历史续跑](../src/main/java/com/pi/runtime/core/AgentLoop.java#L224) | 还有 [convertToLlm](../../../repos/pi/packages/agent/src/agent-loop.ts#L303)、[prepareNextTurn](../../../repos/pi/packages/agent/src/agent-loop.ts#L239) 和工具执行前后钩子 |

**计数看整个运行。** 假设 A 和 B 表示两个不同的调用签名，模型依次请求 `A → B → A → A`。当前 Java 实现实际执行前三项，最后一项已是第三次 A，会被拦截。中间插入 B 不清零，调用 ID 改变也不清零。依据是 [toolCallCounts 的更新逻辑](../src/main/java/com/pi/runtime/core/AgentLoop.java#L355)和[签名算法](../src/main/java/com/pi/runtime/core/AgentLoop.java#L444)。类注释中的“连续重复”与实现有出入。

## 2、同一段历史如何压缩和恢复

**两版都让模型看到摘要和近期原文，但定位原文的方法不同。** 假设分支依次写入旧历史 H、近期消息 R、压缩记录 C 和新消息 N。重建后理想顺序是 `摘要 C → R → N`。Java 把 R 存进 C，Pi 的会话管理器从历史路径中重新找到 R。

| 对照点 | Java 版 | Pi 本地原版 |
|---|---|---|
| 触发压缩 | [shouldCompact](../src/main/java/com/pi/runtime/compaction/ContextCompactor.java#L324) 从窗口扣除预留量和缓冲量，最低阈值为 0 | [coding-agent 的 shouldCompact](../../../repos/pi/packages/coding-agent/src/core/compaction/compaction.ts#L235) 在启用压缩时用窗口减预留量 |
| 选择原文起点 | [findCutPoint](../src/main/java/com/pi/runtime/compaction/ContextCompactor.java#L390) 在消息列表中选择切点，排除 `TOOL_RESULT`，允许在同一用户轮次的助手消息处切分 | [findCutPoint](../../../repos/pi/packages/coding-agent/src/core/compaction/compaction.ts#L403) 在会话条目上处理可见消息和元数据，也支持轮次内切分 |
| 保存压缩结果 | [appendCompaction](../src/main/java/com/pi/runtime/session/TreeSessionManager.java#L81) 保存摘要、压缩前用量、文件清单和 `retainedTail` | [buildContextEntries](../../../repos/pi/packages/coding-agent/src/core/session-manager.ts#L420) 按 `firstKeptEntryId` 定位保留起点，读取当前路径上的原文 |
| 切换分支 | [branchFrom](../src/main/java/com/pi/runtime/session/TreeSessionManager.java#L124) 修改内存叶子，新消息以该节点为父节点。重开时默认选文件最后一条记录 | 除切换叶子外，还可用 [branchWithSummary](../../../repos/pi/packages/coding-agent/src/core/session-manager.ts#L1395) 把离开分支的摘要带到新分支 |
| 溢出续跑 | [promptWithOverflowRecovery](../src/main/java/com/pi/runtime/core/Agent.java#L213) 识别溢出，清除错误尾部，压缩成功后调用 `continueRun` | [AgentSession 的压缩检查](../../../repos/pi/packages/coding-agent/src/core/agent-session.ts#L1972) 与[续跑入口](../../../repos/pi/packages/agent/src/agent-loop.ts#L121)分开处理 |

这里对照的是 Pi 的 `coding-agent` 会话路径。`packages/agent/src/harness` 另有[状态归约器](../../../repos/pi/packages/agent/src/harness/reducer.ts#L506)，需要执行记录等恢复输入。Java 的两类条目 `MESSAGE` 与 `COMPACTION` 只描述消息历史及摘要，不能直接重建工具执行进度。

**恢复边界。** 如果一次写操作已完成，进程却在持久化结果前退出，磁盘上可能只剩调用请求。重新加载会话无法判断操作是否生效。接入有外部副作用的业务工具时，需要另行设计操作标识、幂等处理和结果查询。

## 3、模型协议和工具有哪些差异

**Java 版内置 6 个厂商配置、3 种协议适配器和 6 个本地工具。** 厂商与协议没有一一对应关系。例如 DeepSeek 与 Qwen 都走 OpenAI Chat Completions 适配器。各厂商配置名见 [00 的模型表](00、快速开始与学习路线.md#3按需接入真实模型)。

| 关注点 | Java 版实现与验证 | Pi 对应入口 |
|---|---|---|
| 模型路由 | [ModelRegistry](../src/main/java/com/pi/runtime/llm/ModelRegistry.java) 解析模型，[MultiProviderLlmClient](../src/main/java/com/pi/runtime/llm/MultiProviderLlmClient.java#L165) 按协议分发。默认注册 OpenAI、Anthropic、Gemini 三类适配器 | [streamSimple](../../../repos/pi/packages/ai/src/compat.ts#L275)、[协议实现目录](../../../repos/pi/packages/ai/src/api/) |
| 流式消息 | 适配器把文本增量、厂商提供的推理增量、工具参数和用量转换为统一数据。可用[三协议测试](../src/test/java/com/pi/runtime/llm/MultiProviderLlmTest.java#L244)检查解析 | [统一消息类型](../../../repos/pi/packages/ai/src/types.ts)、[请求前消息转换](../../../repos/pi/packages/ai/src/api/transform-messages.ts#L163) |
| 提示缓存 | Java 的 [Anthropic 适配器](../src/main/java/com/pi/runtime/llm/AnthropicMessagesAdapter.java#L163) 同时检查模型能力与 `disableCache`，决定是否追加 `cache_control`。不能推断其他协议也有相同效果 | [Anthropic 协议实现](../../../repos/pi/packages/ai/src/api/anthropic-messages.ts) |
| 本地工具 | [默认注册表](../src/main/java/com/pi/runtime/tool/BuiltInTools.java#L67) 包含 `read_file`、`write_file`、`edit_file`、`grep_search`、`list_dir`、`run_bash`。读文件、搜索结果和命令输出走 8000 字符截断逻辑 | [工具目录](../../../repos/pi/packages/coding-agent/src/core/tools/)还包含 `find` 等实现。主循环支持 [beforeToolCall](../../../repos/pi/packages/agent/src/agent-loop.ts#L632) 和 [afterToolCall](../../../repos/pi/packages/agent/src/agent-loop.ts#L737) |
| 交互与扩展 | [InteractiveShell](../src/main/java/com/pi/runtime/cli/InteractiveShell.java) 提供命令行交互，模型切换和分支操作由会话层执行 | [扩展机制](../../../repos/pi/packages/coding-agent/docs/extensions.md)、[Skills](../../../repos/pi/packages/coding-agent/docs/skills.md)、[RPC](../../../repos/pi/packages/coding-agent/docs/rpc.md) 属于原版的其他能力 |

## 4、哪些行为已有验证

**Java 测试能复现本仓库的行为。原版对照依据本地 TypeScript 源码和测试断言。** 下表列出可重复检查的入口，代码变动后可优先复查对应行。

| 问题 | 依据 | 能验证到哪一步 |
|---|---|---|
| 插话是否阻止同批剩余工具？ | [Java 队列测试](../src/test/java/com/pi/runtime/AgentLoopTest.java#L95)、[Pi 双工具测试](../../../repos/pi/packages/agent/test/agent-loop.test.ts#L761) | Java 仓库用例覆盖插话和跟进顺序，Pi 用例还断言两个工具都执行后才注入插话 |
| 错误能否回到模型？ | [Java 天气测试](../src/test/java/com/pi/runtime/AgentLoopTest.java#L65)、[截断变更实验](02、Agent运行时Debug指南.md#5用离线流式响应和变更实验自测) | 可检查错误内容和请求顺序，无法据此判断真实模型的纠错率 |
| 压缩后保留了什么？ | [切点测试](../src/test/java/com/pi/runtime/ContextCompactorTest.java#L26)、[会话测试](../src/test/java/com/pi/runtime/core/AgentSessionTest.java#L76)、[树形存储测试](../src/test/java/com/pi/runtime/TreeSessionManagerTest.java#L47) | 可验证调用对边界、文件快照、摘要与近期消息顺序，无法保证摘要无损 |
| 真实模型是否可用？ | [模型路由测试](../src/test/java/com/pi/runtime/llm/MultiProviderLlmTest.java#L166) 使用替身适配器 | 验证路由和重试分支。远程鉴权、模型可用性与实际流式延迟需要单独联调 |

**补充验证（2026-12-17）。** 另用临时用例检查了同批两个工具的结果先于插话、两条插话一起出队、交替调用时按签名累计。还用本机 SSE 模拟服务连续运行两次 `--once`，确认第二次请求带有第一轮历史，再在交互模式中检查 `/tree`、`/branch` 和 `/model`。这些临时检查未计入 Maven 测试总数。

回到[学习路线](00、快速开始与学习路线.md)，或打开[架构导读](01、项目架构与源码导读.md)复习一条完整的请求链路。
